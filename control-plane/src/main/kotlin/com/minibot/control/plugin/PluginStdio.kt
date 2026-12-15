package com.minibot.control.plugin

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 插件进程调用失败；[code] 是宿主与插件都能判断的稳定错误码。 */
open class PluginProcessException(val code: String, override val message: String) : Exception(message)

/**
 * 插件进程的 NDJSON JSON-RPC 通道，与本地容器同一套协议。
 *
 * 插件侧 SDK 读 stdin 的每一行 JSON：带 `id` 与 `method` 是请求，带 `id` 无 `method` 是响应，
 * 无 `id` 带 `method` 是通知。因此云端只要把管道接到容器里的进程，插件代码不需要任何改动。
 */
class PluginStdio(
    private val pluginId: String,
    private var output: OutputStream,
    private val onRequest: suspend (method: String, params: JsonObject) -> JsonElement,
    private val onNotification: (method: String, params: JsonObject) -> Unit = { _, _ -> },
    private val onClosed: () -> Unit = {},
    /** 允许调用方先建队列再接进程输出，避免进程刚起时的第一屏输出被丢掉。 */
    private val stdoutQueue: ChunkQueue = ChunkQueue(),
) : Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val idCounter = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    /** stdout 字节先入队再解析：docker 回调线程不能因为解析慢而被阻塞。 */
    private val stdoutStream = stdoutQueue.asInputStream()

    @Volatile
    private var closed = false

    @Volatile
    private var stderrTail: String = ""

    val isAlive: Boolean get() = !closed

    /** 由容器 stdout 回调调用：把原始字节塞进解析队列。 */
    fun feed(bytes: ByteArray) {
        if (closed || bytes.isEmpty()) return
        stdoutQueue.offer(bytes)
    }

    fun start() {
        scope.launch { readLoop() }
    }

    /** 记录 stderr 末尾若干行，启动失败时把原因带回给界面。 */
    fun appendStderr(text: String) {
        if (text.isBlank()) return
        val merged = (stderrTail + text).takeLast(STDERR_TAIL_CHARS)
        stderrTail = merged
    }

    fun stderrSnapshot(): String = stderrTail

    suspend fun request(method: String, params: JsonObject, timeoutMs: Long): JsonElement {
        if (closed) throw PluginProcessException("PLUGIN_EXITED", "[$pluginId] 插件进程已退出")
        val id = idCounter.incrementAndGet()
        val deferred = CompletableDeferred<JsonElement>()
        pending[id] = deferred
        try {
            writeLine(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    put("params", params)
                },
            )
            val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (result == null) {
                throw PluginProcessException("PLUGIN_TIMEOUT", "[$pluginId] $method 超时（${timeoutMs}ms）")
            }
            return result
        } finally {
            pending.remove(id)
        }
    }

    private suspend fun writeLine(obj: JsonObject) = writeMutex.withLock {
        if (closed) throw PluginProcessException("PLUGIN_EXITED", "[$pluginId] 插件进程已退出")
        withContext(Dispatchers.IO) {
            try {
                output.write(obj.toString().toByteArray(Charsets.UTF_8))
                output.write('\n'.code)
                output.flush()
            } catch (error: Exception) {
                throw PluginProcessException("PLUGIN_WRITE_FAILED", "[$pluginId] 写入插件 stdin 失败: ${error.message}")
            }
        }
    }

    private fun readLoop() {
        val reader = BoundedLineReader(stdoutStream, MAX_LINE_BYTES)
        try {
            while (true) {
                val read = reader.readLine()
                if (read is BoundedLineReader.Line.Eof) break
                if (read is BoundedLineReader.Line.Overlong) {
                    logger.warn("[{}] stdout 单行超过 {} 字节上限，已丢弃 {} 字节", pluginId, MAX_LINE_BYTES, read.bytes)
                    continue
                }
                val line = (read as BoundedLineReader.Line.Text).text
                if (line.isBlank()) continue
                val obj = runCatching { JSON.parseToJsonElement(line) as? JsonObject }.getOrNull()
                if (obj == null) {
                    logger.info("[{}] 跳过非 JSON 输出: {}", pluginId, line.take(LOG_PREVIEW))
                    continue
                }
                dispatch(obj)
            }
        } catch (error: Exception) {
            if (!closed) logger.warn("[{}] stdout 读循环异常结束: {}", pluginId, error.message)
        } finally {
            logger.info("[{}] 插件 stdout 已结束", pluginId)
            finish()
        }
    }

    private fun dispatch(obj: JsonObject) {
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull
        val idElement = obj["id"]
        when {
            method != null && idElement != null -> handlePeerRequest(idElement, method, obj)
            method != null -> {
                val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
                runCatching { onNotification(method, params) }
                    .onFailure { logger.warn("[{}] 处理通知 {} 失败", pluginId, method, it) }
            }

            idElement != null -> handleResponse(idElement, obj)
            else -> Unit
        }
    }

    private fun handlePeerRequest(idElement: JsonElement, method: String, obj: JsonObject) {
        val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
        scope.launch {
            val reply = try {
                Result.success(onRequest(method, params))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Result.failure(error)
            }
            reply.onSuccess { result ->
                runCatching {
                    writeLine(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", idElement)
                            put("result", result)
                        },
                    )
                }.onFailure { logger.warn("[{}] 回写 {} 响应失败", pluginId, method, it) }
            }.onFailure { error ->
                val code = (error as? PluginProcessException)?.code ?: "HOST_ERROR"
                runCatching {
                    writeLine(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", idElement)
                            put(
                                "error",
                                buildJsonObject {
                                    put("code", code)
                                    put("message", (error.message ?: error.javaClass.simpleName).take(2_000))
                                },
                            )
                        },
                    )
                }.onFailure { logger.warn("[{}] 回写 {} 错误失败", pluginId, method, it) }
            }
        }
    }

    private fun handleResponse(idElement: JsonElement, obj: JsonObject) {
        val id = (idElement as? JsonPrimitive)?.longOrNull ?: return
        val deferred = pending.remove(id) ?: return
        val error = obj["error"] as? JsonObject
        if (error != null) {
            val code = (error["code"] as? JsonPrimitive)?.contentOrNull ?: "PLUGIN_ERROR"
            val message = (error["message"] as? JsonPrimitive)?.contentOrNull ?: "插件返回错误"
            deferred.completeExceptionally(PluginProcessException(code, "[$pluginId] $message"))
            return
        }
        deferred.complete(obj["result"] ?: JsonNull)
    }

    private fun finish() {
        if (closed) return
        closed = true
        val error = PluginProcessException("PLUGIN_EXITED", "[$pluginId] 插件进程已退出")
        pending.keys.toList().forEach { id -> pending.remove(id)?.completeExceptionally(error) }
        stdoutQueue.close()
        runCatching { output.close() }
        runCatching { onClosed() }
        scope.cancel()
    }

    override fun close() {
        finish()
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(PluginStdio::class.java)
        const val MAX_LINE_BYTES = 4 * 1024 * 1024
        const val LOG_PREVIEW = 300
        const val STDERR_TAIL_CHARS = 4_000
        val JSON = Json { ignoreUnknownKeys = true; explicitNulls = false }
    }

    /** 按字节读一行并限制长度，超长整行丢弃，避免失控输出占满堆。 */
    internal class BoundedLineReader(private val input: InputStream, private val maxBytes: Int) {

        sealed interface Line {
            data class Text(val text: String) : Line
            data class Overlong(val bytes: Long) : Line
            data object Eof : Line
        }

        private val chunk = ByteArray(8 * 1024)
        private var chunkPos = 0
        private var chunkLen = 0
        private val buffer = ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))

        fun readLine(): Line {
            buffer.reset()
            while (true) {
                if (chunkPos >= chunkLen) {
                    val read = input.read(chunk)
                    if (read == -1) {
                        chunkPos = 0
                        chunkLen = 0
                        return if (buffer.size() == 0) Line.Eof else Line.Text(decode())
                    }
                    if (read == 0) continue
                    chunkPos = 0
                    chunkLen = read
                }
                val start = chunkPos
                var newlineIndex = -1
                for (i in start until chunkLen) {
                    if (chunk[i] == NEWLINE) {
                        newlineIndex = i
                        break
                    }
                }
                if (newlineIndex >= 0) {
                    val segmentLen = newlineIndex - start
                    chunkPos = newlineIndex + 1
                    val totalBytes = buffer.size().toLong() + segmentLen
                    if (totalBytes > maxBytes) return Line.Overlong(totalBytes)
                    if (buffer.size() == 0) {
                        return Line.Text(String(chunk, start, segmentLen, Charsets.UTF_8).trimEnd('\r'))
                    }
                    if (segmentLen > 0) buffer.write(chunk, start, segmentLen)
                    return Line.Text(decode())
                }
                val segmentLen = chunkLen - start
                chunkPos = chunkLen
                val totalBytes = buffer.size().toLong() + segmentLen
                if (totalBytes > maxBytes) return discardUntilNewline(totalBytes)
                if (segmentLen > 0) buffer.write(chunk, start, segmentLen)
            }
        }

        private fun discardUntilNewline(initial: Long): Line.Overlong {
            var discarded = initial
            while (true) {
                val read = input.read(chunk)
                if (read == -1) {
                    chunkPos = 0
                    chunkLen = 0
                    return Line.Overlong(discarded)
                }
                if (read == 0) continue
                for (i in 0 until read) {
                    if (chunk[i] == NEWLINE) {
                        discarded += i
                        chunkPos = i + 1
                        chunkLen = read
                        return Line.Overlong(discarded)
                    }
                }
                discarded += read
            }
        }

        private fun decode(): String = String(buffer.toByteArray(), Charsets.UTF_8).trimEnd('\r')

        private companion object {
            const val NEWLINE = '\n'.code.toByte()
        }
    }
}
/**
 * 按块转发的字节队列。
 *
 * 容器 stdout 回调发生在 docker 客户端的读线程上，那里不能做解析也不能长时间阻塞，
 * 所以先入队，再由独立的读循环消费。关闭时投递一个空块作为结束信号。
 */
class ChunkQueue {
    private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private val pendingBytes = java.util.concurrent.atomic.AtomicLong(0)
    private val highWaterMark = 16L * 1024 * 1024
    private var warned = false

    @Volatile
    private var closed = false

    val backlogBytes: Long get() = pendingBytes.get()

    fun offer(bytes: ByteArray) {
        if (closed || bytes.isEmpty()) return
        val total = pendingBytes.addAndGet(bytes.size.toLong())
        if (total > highWaterMark && !warned) {
            warned = true
            // 读循环通常立即跟上，只有插件在疯狂输出时才会积压到这个量级。
            java.util.logging.Logger.getLogger("ChunkQueue").warning("插件 stdout 积压 ${total} 字节，可能输出过快")
        }
        queue.offer(bytes)
    }

    fun close() {
        if (closed) return
        closed = true
        queue.offer(ByteArray(0))
    }

    fun asInputStream(): InputStream = object : InputStream() {
        private var current: ByteArray = ByteArray(0)
        private var offset = 0

        private fun advance(): Boolean {
            if (offset < current.size) return true
            val next = queue.take()
            if (next.isEmpty()) return false
            current = next
            offset = 0
            pendingBytes.addAndGet(-next.size.toLong())
            return true
        }

        override fun read(): Int {
            if (!advance()) return -1
            return current[offset++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!advance()) return -1
            val count = minOf(len, current.size - offset)
            System.arraycopy(current, offset, b, off, count)
            offset += count
            return count
        }

        override fun close() {
            // 队列生命周期由 PluginStdio 管理，这里不额外关流。
        }
    }
}
