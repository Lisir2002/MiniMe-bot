package com.minibot.control.plugin

import com.minibot.control.container.ContainerService
import com.minibot.control.container.DockerEngine
import com.minibot.control.container.StdioProcess
import com.minibot.control.container.VolumeManager
import com.minibot.control.model.ModelToolDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** 插件在设置页展示的摘要。 */
data class CloudPluginSummary(
    val pluginId: String,
    val name: String,
    val description: String,
    val version: String,
    val publisher: String,
    val license: String,
    val enabled: Boolean,
    val source: String,
    val installedAt: String,
    val toolCount: Int,
    val tools: List<CloudPluginToolSummary>,
    /** 声明了但云端不执行的贡献（界面、主题、Shizuku 等），设置页据此提示"仅本地可用"。 */
    val localOnly: List<String>,
    val running: Boolean,
    val lastError: String?,
)

data class CloudPluginToolSummary(
    val id: String,
    val name: String,
    val title: String,
    val description: String,
)

/** 插件工具调用结果：文本回给模型，[failed] 决定事件类型与错误码。 */
data class PluginToolOutcome(
    val text: String,
    val failed: Boolean = false,
    val errorCode: String? = null,
)

/**
 * 云端插件运行时。
 *
 * 每个 profile 的插件进程跑在该用户的容器里：同一份插件包同时是"文件"（挂在工作区旁边的
 * `.minibot/plugins`）和"进程"（容器内 node/python 直接执行），所以插件读写工作区、执行命令、
 * 联网都发生在容器内，语义与本地容器一致。控制面只负责解包、拉起进程、转发 host 调用。
 */
class CloudPluginService(
    private val engine: DockerEngine,
    private val containers: ContainerService,
    private val volumes: VolumeManager,
    private val store: CloudPluginStore,
    private val host: CloudPluginHost,
    private val serverVersion: String,
) {
    private val logger = LoggerFactory.getLogger(CloudPluginService::class.java)
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    /** 运行中的插件进程：key 为 profileId|pluginId。 */
    private val running = ConcurrentHashMap<String, RuntimeEntry>()

    /** 同一插件的工具调用串行执行：插件不一定写得可重入，串行能把这类问题挡在门外。 */
    private val callLocks = ConcurrentHashMap<String, Mutex>()

    /** 每个容器的实际家目录：插件目录、HOME 环境变量都按它拼，容器换启动身份也不会错位。 */
    private val containerHomes = ConcurrentHashMap<String, String>()

    /** 清单解析与 schema 读取都按 (pluginId,version) 缓存，避免每次拼工具面都读盘。 */
    private val declarationCache = ConcurrentHashMap<String, CachedDeclaration>()

    private data class CachedDeclaration(
        val version: String,
        val manifest: PluginManifest,
        val tools: List<Pair<PluginToolDecl, String>>,
    )

    private class RuntimeEntry(
        val profileId: String,
        val pluginId: String,
        val version: String,
        val stdio: PluginStdio,
        val process: StdioProcess,
        val lastUsed: AtomicLong = AtomicLong(System.currentTimeMillis()),
    ) {
        val key: String get() = "$profileId|$pluginId"
    }

    fun list(profileId: String): List<CloudPluginSummary> =
        store.list(profileId).map { record ->
            val manifest = runCatching { record.manifest() }.getOrNull()
            val tools = manifest?.tools.orEmpty().map { tool ->
                CloudPluginToolSummary(
                    id = tool.id,
                    name = toolName(record.pluginId, tool.id),
                    title = tool.title.resolve(),
                    description = tool.description.resolve(),
                )
            }
            CloudPluginSummary(
                pluginId = record.pluginId,
                name = record.name,
                description = record.description,
                version = record.version,
                publisher = manifest?.publisher.orEmpty(),
                license = manifest?.license.orEmpty(),
                enabled = record.enabled,
                source = record.source,
                installedAt = record.installedAt,
                toolCount = tools.size,
                tools = tools,
                localOnly = manifest?.unsupportedContributions.orEmpty(),
                running = running.containsKey("$profileId|${record.pluginId}"),
                lastError = record.lastError,
            )
        }

    /**
     * 安装或升级：解包到临时目录、校验清单与包内文件、再整体换成正式目录。
     * 中途失败不会留下半个插件，旧版本继续可用。
     */
    fun install(profileId: String, zipBytes: ByteArray, source: String): CloudPluginSummary {
        if (zipBytes.isEmpty()) throw PluginProcessException("invalid_package", "插件包为空")
        if (zipBytes.size > MAX_PACKAGE_BYTES) {
            throw PluginProcessException("package_too_large", "插件包超过 ${MAX_PACKAGE_BYTES / 1024 / 1024}MB 上限")
        }
        val layout = volumes.ensure(profileId)
        val minibotHome = Path.of(layout.minibotHome)
        Files.createDirectories(PluginPaths.hostRoot(minibotHome))
        val staging = Files.createTempDirectory(PluginPaths.hostRoot(minibotHome), "incoming-")
        val extracted = try {
            PluginPackage.extract(zipBytes.inputStream(), staging)
        } catch (error: Exception) {
            deleteQuietly(staging)
            if (error is PluginProcessException) throw error
            if (error is PluginManifestException) throw PluginProcessException(error.code, error.message)
            throw PluginProcessException("invalid_package", "解包失败：${error.message}")
        }
        val manifest = extracted.manifest
        // 同 id 的老版本仍在跑就先停掉，避免新旧两份代码同时处理调用。
        stop(profileId, manifest.id)
        val target = PluginPaths.hostAppDir(minibotHome, manifest.id)
        val pluginDir = PluginPaths.hostDir(minibotHome, manifest.id)
        Files.createDirectories(pluginDir)
        if (Files.exists(target)) deleteQuietly(target)
        Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
        // 容器里的进程与控制面不是同一个 uid（容器 root 在宿主上映射成另一个号），
        // 解包出来的文件必须让容器侧能读、数据目录能写，否则插件一启动就因权限被打回。
        relaxPermissions(target)
        Files.createDirectories(PluginPaths.hostDataDir(minibotHome, manifest.id))
        relaxPermissions(PluginPaths.hostDataDir(minibotHome, manifest.id))
        Files.createDirectories(PluginPaths.hostLogFile(minibotHome, manifest.id).parent)

        val manifestJson = Files.readString(target.resolve(PluginManifestParser.FILE_NAME))
        val previous = store.find(profileId, manifest.id)
        val record = InstalledPlugin(
            pluginId = manifest.id,
            version = manifest.version,
            name = manifest.name.resolve(),
            description = manifest.description.resolve(),
            manifestJson = manifestJson,
            installDir = target.toString(),
            packageSha256 = PluginPackage.sha256(zipBytes),
            contentSha256 = extracted.contentSha256,
            enabled = previous?.enabled ?: true,
            source = source,
            installedAt = java.time.Instant.now().toString(),
            lastError = null,
        )
        store.upsert(profileId, record)
        declarationCache.remove("${manifest.id}@${manifest.version}")
        logger.info(
            "已安装云端插件 {} {} 到 profile {}（{} 个工具，{} 个文件）",
            manifest.id,
            manifest.version,
            profileId,
            manifest.tools.size,
            extracted.entryCount,
        )
        return list(profileId).first { it.pluginId == manifest.id }
    }

    fun setEnabled(profileId: String, pluginId: String, enabled: Boolean) {
        val record = store.find(profileId, pluginId)
            ?: throw PluginProcessException("plugin_not_found", "插件不存在：$pluginId")
        store.setEnabled(profileId, pluginId, enabled)
        if (!enabled) stop(profileId, pluginId)
    }

    fun uninstall(profileId: String, pluginId: String) {
        val record = store.find(profileId, pluginId) ?: return
        stop(profileId, pluginId)
        store.delete(profileId, pluginId)
        runCatching { deleteQuietly(Path.of(record.installDir)) }
        runCatching { deleteQuietly(Path.of(record.installDir).parent) }
        declarationCache.keys.removeAll { it.startsWith("$pluginId@") }
    }

    /** 模型可见的插件工具定义；只包含启用且有 runtime 的插件。 */
    fun definitions(profileId: String): List<ModelToolDefinition> {
        val records = store.list(profileId).filter { it.enabled && it.pluginId.isNotEmpty() }
        if (records.isEmpty()) return emptyList()
        return records.flatMap { record ->
            val declaration = declarationOf(profileId, record) ?: return@flatMap emptyList()
            declaration.tools.map { (tool, schema) ->
                ModelToolDefinition(
                    name = toolName(record.pluginId, tool.id),
                    description = buildString {
                        append(tool.description.resolve().ifBlank { tool.title.resolve() })
                        append("\n\n来自云端插件「").append(record.name).append("」")
                        if (declaration.manifest.tools.size > 1) append("（工具 ").append(tool.id).append("）")
                    },
                    parametersJson = schema,
                )
            }
        }
    }

    fun toolNames(profileId: String): Set<String> =
        definitions(profileId).map { it.name }.toSet()

    /**
     * 调用插件工具。返回的文本直接作为工具结果交给模型；失败时带上稳定错误码。
     */
    suspend fun invoke(
        profileId: String,
        workspacePath: String?,
        toolName: String,
        arguments: JsonObject,
        timeoutMs: Long = DEFAULT_TOOL_TIMEOUT_MS,
    ): PluginToolOutcome {
        val resolved = resolveTool(profileId, toolName)
            ?: return PluginToolOutcome(
                text = "找不到插件工具 $toolName，可能已被停用或卸载。",
                failed = true,
                errorCode = "plugin_tool_not_found",
            )
        val (record, tool, handler) = resolved
        val lock = callLocks.computeIfAbsent("$profileId|${record.pluginId}") { Mutex() }
        return lock.withLock {
            try {
                val stdio = ensureRunning(profileId, record, workspacePath)
                val result = stdio.request(
                    method = "tool.invoke",
                    params = buildJsonObject {
                        put("handler", handler)
                        put("args", arguments)
                    },
                    timeoutMs = timeoutMs,
                )
                PluginToolOutcome(text = renderResult(result))
            } catch (error: PluginProcessException) {
                if (error.code == "PLUGIN_EXITED" || error.code == "PLUGIN_TIMEOUT") {
                    stop(profileId, record.pluginId)
                }
                store.setLastError(profileId, record.pluginId, "${error.code}: ${error.message}".take(500))
                PluginToolOutcome(
                    text = "插件 ${record.name} 执行失败（${error.code}）：${error.message}",
                    failed = true,
                    errorCode = error.code.lowercase(),
                )
            } catch (error: Exception) {
                logger.warn("插件工具执行异常 {} / {}", record.pluginId, tool.id, error)
                PluginToolOutcome(
                    text = "插件 ${record.name} 执行异常：${error.message}",
                    failed = true,
                    errorCode = "plugin_runtime_failed",
                )
            }
        }
    }

    /** 进程退出或容器重启后重新拉起；成功返回可用的通道。 */
    private suspend fun ensureRunning(
        profileId: String,
        record: InstalledPlugin,
        workspacePath: String?,
    ): PluginStdio {
        val key = "$profileId|${record.pluginId}"
        running[key]?.let { entry ->
            if (entry.process.isRunning && entry.stdio.isAlive && entry.version == record.version) {
                entry.lastUsed.set(System.currentTimeMillis())
                return entry.stdio
            }
            stop(profileId, record.pluginId)
        }
        evictIfNeeded()
        val manifest = record.manifest()
        val runtime = manifest.runtime
            ?: throw PluginProcessException("runtime_missing", "插件 ${record.name} 没有声明 runtime")
        val binary = if (runtime.type == "python") "python3" else "node"
        val summary = containers.ensureRunning(profileId)
        val containerId = summary.instance.containerId
            ?: throw PluginProcessException("container_unavailable", "容器未运行，无法启动插件")
        val home = containerHome(containerId)
        val appDir = PluginPaths.containerAppDir(record.pluginId)

        val stderrBuffer = StringBuilder()
        // 队列先建好：进程刚起来就可能吐第一帧，不能让这帧落在 stdio 还没创建的空档里。
        val stdoutQueue = ChunkQueue()
        val process = try {
            engine.openStdioProcess(
                containerId = containerId,
                command = listOf(binary, "$appDir/${runtime.entry}"),
                environment = mapOf(
                    "HOME" to home,
                    "MINIBOT_PLUGIN_ID" to record.pluginId,
                    "MINIBOT_PLUGIN_VERSION" to record.version,
                    "MINIBOT_DATA_DIR" to PluginPaths.containerDataDir(record.pluginId),
                    "MINIBOT_WORKSPACE" to (workspacePath ?: PluginPaths.CONTAINER_WORKSPACE),
                    "MINIBOT_CLOUD" to "1",
                    "NODE_ENV" to "production",
                ),
                cwd = appDir,
                user = null,
                onStdout = { chunk -> stdoutQueue.offer(chunk) },
                onStderr = { chunk ->
                    val text = String(chunk, Charsets.UTF_8)
                    synchronized(stderrBuffer) {
                        stderrBuffer.append(text)
                        if (stderrBuffer.length > 8_000) stderrBuffer.delete(0, stderrBuffer.length - 8_000)
                    }
                    // stderr 落到插件自己的日志文件：进程崩了以后用户还能在设置页看到原因。
                    appendLog(profileId, record.pluginId, text)
                },
            )
        } catch (error: Exception) {
            throw PluginProcessException("PLUGIN_START_FAILED", "启动插件进程失败：${error.message}")
        }
        val stdio = PluginStdio(
            pluginId = record.pluginId,
            output = process.stdin,
            onRequest = { method, params ->
                host.dispatch(profileId, record.pluginId, workspacePath, method, params, home)
            },
            onNotification = { method, params -> onNotification(record.pluginId, method, params) },
            onClosed = {
                running.remove(key)
                logger.info("插件进程已退出：{}", record.pluginId)
            },
            stdoutQueue = stdoutQueue,
        )
        stdio.start()
        // 进程起不来（缺少 runtime、入口报错）会立刻断开 stdout，这里等一小会儿给出明确原因。
        val alive = withTimeoutOrNull(1_500) {
            while (process.isRunning && stdio.isAlive) kotlinx.coroutines.delay(200)
            true
        }
        if (alive != null && !process.isRunning) {
            val detail = synchronized(stderrBuffer) { stderrBuffer.toString() }.trim()
            runCatching { stdio.close() }
            runCatching { process.stop() }
            val hint = when {
                detail.isEmpty() -> "进程启动后立即退出"
                detail.contains("not found") -> "容器里没有 $binary，请先安装运行时"
                else -> detail.takeLast(600)
            }
            throw PluginProcessException("PLUGIN_START_FAILED", "插件 ${record.name} 启动失败：$hint")
        }
        val entry = RuntimeEntry(
            profileId = profileId,
            pluginId = record.pluginId,
            version = record.version,
            stdio = stdio,
            process = process,
        )
        running[key] = entry
        store.setLastError(profileId, record.pluginId, null)
        logger.info("插件进程已启动：{}（{}，容器 {}）", record.pluginId, binary, containerId.take(12))
        return stdio
    }

    fun stop(profileId: String, pluginId: String?) {
        val keys = running.keys.filter { key ->
            val parts = key.split('|')
            parts.firstOrNull() == profileId && (pluginId == null || parts.getOrNull(1) == pluginId)
        }
        keys.forEach { key ->
            running.remove(key)?.let { entry ->
                runCatching { entry.stdio.close() }
                runCatching { entry.process.stop() }
                logger.info("已停止插件进程：{}", entry.pluginId)
            }
        }
    }

    fun stopAll() {
        running.keys.toList().forEach { key ->
            running.remove(key)?.let { entry ->
                runCatching { entry.stdio.close() }
                runCatching { entry.process.stop() }
            }
        }
    }

    /** 只保留少量常驻进程：服务器内存有限，按最近使用淘汰。 */
    private fun evictIfNeeded() {
        while (running.size >= MAX_RUNNING_PROCESSES) {
            val oldest = running.entries.minByOrNull { it.value.lastUsed.get() } ?: return
            running.remove(oldest.key)?.let { entry ->
                runCatching { entry.stdio.close() }
                runCatching { entry.process.stop() }
                logger.info("插件进程数达上限，回收最久未用的 {}", entry.pluginId)
            }
        }
    }

    private fun onNotification(pluginId: String, method: String, params: JsonObject) {
        when (method) {
            "plugin.log" -> logger.info("[{}] {}", pluginId, params.toString().take(1_000))
            else -> logger.debug("[{}] 通知 {}", pluginId, method)
        }
    }

    /**
     * 读容器里的 HOME。缓存按容器 id 记，容器重建（新 id）才需要重新问一次。
     * 插件目录必须在宿主机和容器里指向同一份文件，因此这里不能靠猜。
     */
    private fun containerHome(containerId: String): String =
        containerHomes.getOrPut(containerId) {
            val output = ByteArrayOutputStream()
            val result = runCatching {
                engine.exec(
                    containerId = containerId,
                    command = "printf '%s' \"\$HOME\"",
                    cwd = null,
                    timeoutMs = 10_000,
                    user = null,
                ) { stream, chunk -> if (stream == "stdout") output.write(chunk) }
            }.getOrNull()
            val home = output.toString(Charsets.UTF_8).trim()
            if (result == null || result.exitCode != 0 || !home.startsWith("/")) {
                logger.warn("读取容器家目录失败，回退到 {}", PluginPaths.DEFAULT_CONTAINER_HOME)
                PluginPaths.DEFAULT_CONTAINER_HOME
            } else {
                home
            }
        }

    /** 插件在容器里的实际目录，供宿主机侧日志/排查对齐路径。 */
    fun containerPaths(profileId: String, pluginId: String): Map<String, String> {
        val containerId = runCatching { containers.get(profileId).instance.containerId }.getOrNull()
            ?: return emptyMap()
        return mapOf(
            "app" to PluginPaths.containerAppDir(pluginId),
            "data" to PluginPaths.containerDataDir(pluginId),
            "log" to PluginPaths.containerLogFile(pluginId),
        )
    }

    private data class Resolved(val record: InstalledPlugin, val tool: PluginToolDecl, val handler: String)

    private fun resolveTool(profileId: String, toolName: String): Resolved? {
        store.list(profileId).filter { it.enabled }.forEach { record ->
            val declaration = declarationOf(profileId, record) ?: return@forEach
            declaration.tools.forEach { (tool, _) ->
                if (toolName(record.pluginId, tool.id) == toolName) {
                    return Resolved(record, tool, tool.handler)
                }
            }
        }
        return null
    }

    private fun declarationOf(profileId: String, record: InstalledPlugin): CachedDeclaration? {
        val cacheKey = "${record.pluginId}@${record.version}"
        declarationCache[cacheKey]?.let { return it }
        val manifest = runCatching { record.manifest() }.getOrElse { error ->
            logger.warn("插件清单解析失败：{}", record.pluginId, error)
            store.setLastError(profileId, record.pluginId, "清单解析失败：${error.message}")
            return null
        }
        if (manifest.runtime == null) return null
        val tools = manifest.tools.mapNotNull { tool ->
            val schemaPath = Path.of(record.installDir).resolve(tool.inputSchemaPath)
            val schema = runCatching { PluginPackage.readSchema(schemaPath) }.getOrElse { error ->
                logger.warn("插件工具 schema 读取失败：{} / {}", record.pluginId, tool.id, error)
                null
            } ?: return@mapNotNull null
            tool to schema.toString()
        }
        val cached = CachedDeclaration(record.version, manifest, tools)
        declarationCache[cacheKey] = cached
        return cached
    }

    private fun toolName(pluginId: String, toolId: String): String = PluginToolNames.name(pluginId, toolId)

    private fun renderResult(result: JsonElement): String = when (result) {
        is JsonNull -> "(插件返回空结果)"
        is JsonPrimitive -> result.contentOrNull ?: result.toString()
        else -> json.encodeToString(JsonElement.serializer(), result)
    }

    /**
     * 插件日志：容器进程的 stderr 追加到宿主卷上的 plugin.log，单文件超过上限就重开一份。
     * 设置页只拉尾部若干字节，不需要把整份日志读进内存。
     */
    private fun appendLog(profileId: String, pluginId: String, text: String) {
        if (text.isBlank()) return
        runCatching {
            val home = Path.of(volumes.ensure(profileId).minibotHome)
            val file = PluginPaths.hostLogFile(home, pluginId)
            Files.createDirectories(file.parent)
            if (Files.exists(file) && Files.size(file) > MAX_LOG_BYTES) Files.deleteIfExists(file)
            Files.writeString(
                file,
                text,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND,
            )
            runCatching {
                Files.setPosixFilePermissions(
                    file,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-rw-"),
                )
            }
        }.onFailure { logger.debug("写插件日志失败 {}", pluginId, it) }
    }

    fun logTail(profileId: String, pluginId: String, maxBytes: Int = 64 * 1024): String {
        val home = runCatching { Path.of(volumes.ensure(profileId).minibotHome) }.getOrNull() ?: return ""
        val file = PluginPaths.hostLogFile(home, pluginId)
        if (!Files.exists(file)) return ""
        val size = runCatching { Files.size(file) }.getOrDefault(0L)
        val from = (size - maxBytes).coerceAtLeast(0L)
        return runCatching {
            java.io.RandomAccessFile(file.toFile(), "r").use { handle ->
                handle.seek(from)
                val buffer = ByteArray((size - from).toInt())
                handle.readFully(buffer)
                String(buffer, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    /**
     * 让容器侧的进程能读写这份插件目录。
     *
     * 控制面在宿主上以普通用户解包，容器进程是另一个 uid（userns-remap 后连 root 都不是同一个号），
     * 只按默认 0700 创建会让插件"启动即退出"。这里统一放开：目录 rwxrwxrwx、文件 rw-rw-rw-。
     */
    private fun relaxPermissions(path: Path) {
        if (!Files.exists(path)) return
        val dirPerms = java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx")
        val filePerms = java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-rw-")
        runCatching {
            Files.walk(path).use { walk ->
                walk.forEach { entry ->
                    runCatching {
                        Files.setPosixFilePermissions(
                            entry,
                            if (Files.isDirectory(entry)) dirPerms else filePerms,
                        )
                    }
                }
            }
        }.onFailure { logger.debug("调整插件目录权限失败 {}", path, it) }
    }

    private fun deleteQuietly(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { walk ->
            walk.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private companion object {
        const val MAX_PACKAGE_BYTES = 32L * 1024 * 1024
        const val MAX_RUNNING_PROCESSES = 4
        const val DEFAULT_TOOL_TIMEOUT_MS = 120_000L
        const val MAX_LOG_BYTES = 2L * 1024 * 1024
    }
}