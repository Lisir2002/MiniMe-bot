package com.minibot.control.plugin

import com.minibot.control.container.ContainerException
import com.minibot.control.container.ContainerRootFileService
import com.minibot.control.container.ContainerService
import com.minibot.control.container.DockerEngine
import com.minibot.control.tool.ToolCatalog
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * 插件进程能调用的宿主能力（云端版）。
 *
 * 与本地实现同一套 `host.*` 方法名和参数，只是实现换成"在用户容器里执行"：文件读写、命令、
 * 联网都发生在容器内，因此插件看到的路径、出口 IP 和工作区语义与它所在容器完全一致。
 * 手机独有能力（剪贴板、分享、浮层、Shizuku、通知、终端、会话）在云端没有对应物，
 * 统一回 METHOD_UNKNOWN 并说明原因——设置页会把这类插件标成"仅本地可用"。
 */
class CloudPluginHost(
    private val containers: ContainerService,
    private val engine: DockerEngine,
    private val rootFiles: ContainerRootFileService,
    private val store: CloudPluginStore,
    private val serverName: String,
    private val version: String,
) {
    private val logger = LoggerFactory.getLogger(CloudPluginHost::class.java)

    suspend fun dispatch(
        profileId: String,
        pluginId: String,
        workspacePath: String?,
        method: String,
        params: JsonObject,
        /** 容器里的真实家目录：插件的 ~ 必须和它自己的 HOME 一致。 */
        containerHome: String = PluginPaths.DEFAULT_CONTAINER_HOME,
    ): JsonElement {
        val name = method.removePrefix("host.")
        return when (name) {
            "fs.read" -> readFile(profileId, params)
            "fs.write" -> writeFile(profileId, params, append = false)
            "fs.append" -> writeFile(profileId, params, append = true)
            "fs.readBinary" -> readBinary(profileId, params)
            "fs.writeBinary" -> writeBinary(profileId, params, append = false)
            "fs.list" -> list(profileId, params)
            "fs.stat" -> stat(profileId, params)
            "fs.mkdir" -> {
                rootFiles.mkdir(profileId, required(params, "path"))
                ok()
            }

            "fs.delete" -> {
                rootFiles.delete(profileId, required(params, "path"))
                ok()
            }

            "fs.rename" -> rename(profileId, params)
            "fs.copy" -> copy(profileId, params)

            "bash" -> bash(profileId, workspacePath, params)
            "http.request" -> http(profileId, workspacePath, params)

            "log", "log.write" -> {
                val level = params.text("level") ?: "info"
                val message = params.text("message").orEmpty()
                val tag = params.text("tag")
                logToHost(pluginId, level, tag, message)
                ok()
            }

            "secrets.get" -> {
                val key = required(params, "key")
                store.getSecret(profileId, pluginId, key)?.let { JsonPrimitive(it) } ?: JsonPrimitive("")
            }

            "secrets.set" -> {
                store.putSecret(profileId, pluginId, required(params, "key"), required(params, "value"))
                ok()
            }

            "secrets.delete" -> {
                store.deleteSecret(profileId, pluginId, required(params, "key"))
                ok()
            }

            "secrets.list" -> {
                val keys = store.listSecretKeys(profileId, pluginId)
                buildJsonObject { put("keys", JsonArray(keys.map { JsonPrimitive(it) })) }
            }

            "app.info" -> buildJsonObject {
                put("id", "cloud")
                put("name", serverName)
                put("version", version)
                put("platform", "linux")
                put("mode", "cloud")
                put("home", containerHome)
                put("workspace", workspacePath ?: PluginPaths.CONTAINER_WORKSPACE)
            }

            "app.isForeground" -> JsonPrimitive(true)
            "tools.list" -> listTools(params)
            "mcp.status" -> buildJsonObject {
                put("enabled", false)
                put("servers", JsonArray(emptyList()))
            }
            else -> throw PluginProcessException(
                "METHOD_UNKNOWN",
                "云端插件暂不支持 $method（该能力只存在于手机端）",
            )
        }
    }

    private fun readFile(profileId: String, params: JsonObject): JsonElement {
        val path = required(params, "path")
        val content = rootFiles.read(profileId, path, MAX_READ_BYTES)
        return buildJsonObject {
            put("content", content.content)
            put("size", content.content.toByteArray(Charsets.UTF_8).size)
        }
    }

    private fun writeFile(profileId: String, params: JsonObject, append: Boolean): JsonElement {
        val path = required(params, "path")
        val content = required(params, "content")
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_WRITE_BYTES) {
            throw PluginProcessException("TOO_LARGE", "写入内容超过 ${MAX_WRITE_BYTES / 1024 / 1024}MB 上限")
        }
        rootFiles.writeBytes(profileId, path, bytes, append = append)
        return ok()
    }

    private fun readBinary(profileId: String, params: JsonObject): JsonElement {
        val path = required(params, "path")
        val bytes = rootFiles.readBytes(profileId, path, MAX_READ_BYTES)
        return buildJsonObject {
            put("base64", Base64.getEncoder().encodeToString(bytes))
            put("size", bytes.size)
        }
    }

    private fun writeBinary(profileId: String, params: JsonObject, append: Boolean): JsonElement {
        val path = required(params, "path")
        val raw = required(params, "base64")
        val bytes = runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
            ?: throw PluginProcessException("PARAM_INVALID", "base64 内容不合法")
        if (bytes.size > MAX_WRITE_BYTES) {
            throw PluginProcessException("TOO_LARGE", "写入内容超过 ${MAX_WRITE_BYTES / 1024 / 1024}MB 上限")
        }
        rootFiles.writeBytes(profileId, path, bytes, append = append)
        return ok()
    }

    private fun list(profileId: String, params: JsonObject): JsonElement {
        val path = params.text("path") ?: PluginPaths.CONTAINER_WORKSPACE
        val listing = rootFiles.list(profileId, path)
        return buildJsonObject {
            put("path", listing.path)
            put(
                "entries",
                buildJsonArray {
                    listing.entries.forEach { entry ->
                        add(
                            buildJsonObject {
                                put("name", entry.name)
                                put("type", if (entry.isDirectory) "directory" else "file")
                                put("size", entry.size)
                                put("mtime", entry.lastModified)
                            },
                        )
                    }
                },
            )
        }
    }

    private fun stat(profileId: String, params: JsonObject): JsonElement {
        val path = required(params, "path")
        val output = execSimple(
            profileId,
            "p=" + shellQuote(path) + "; [ -e \"\$p\" ] || exit 5; " +
                "if [ -d \"\$p\" ]; then t=directory; elif [ -L \"\$p\" ]; then t=link; else t=file; fi; " +
                "printf '%s\\t%s\\t%s\\n' \"\$t\" \"\$(stat -c %s \"\$p\" 2>/dev/null || echo 0)\" " +
                "\"\$(stat -c %Y \"\$p\" 2>/dev/null || echo 0)\"",
            "not_found",
        )
        val parts = output.trim().split('\t')
        return buildJsonObject {
            put("path", path)
            put("type", parts.getOrNull(0) ?: "unknown")
            put("size", parts.getOrNull(1)?.toLongOrNull() ?: 0L)
            put("mtime", (parts.getOrNull(2)?.toLongOrNull() ?: 0L) * 1000L)
        }
    }

    private fun rename(profileId: String, params: JsonObject): JsonElement {
        val from = required(params, "from")
        val to = required(params, "to")
        execSimple(
            profileId,
            "mkdir -p -- " + shellQuote(to.substringBeforeLast('/', "/").ifBlank { "/" }) +
                "; mv -- " + shellQuote(from) + " " + shellQuote(to),
            "rename_failed",
        )
        return ok()
    }

    private fun copy(profileId: String, params: JsonObject): JsonElement {
        val from = required(params, "from")
        val to = required(params, "to")
        val overwrite = (params["overwrite"] as? JsonPrimitive)?.booleanOrNull ?: false
        val parent = shellQuote(to.substringBeforeLast('/', "/").ifBlank { "/" })
        val guard = if (overwrite) "" else "if [ -e " + shellQuote(to) + " ]; then exit 7; fi; "
        execSimple(profileId, "mkdir -p -- $parent; $guard cp -R -- " + shellQuote(from) + " " + shellQuote(to), "copy_failed")
        return ok()
    }

    private suspend fun bash(profileId: String, workspacePath: String?, params: JsonObject): JsonElement {
        val command = required(params, "command")
        if (command.length > MAX_COMMAND_CHARS) {
            throw PluginProcessException("PARAM_INVALID", "命令过长")
        }
        val timeoutSeconds = (params["timeout"] as? JsonPrimitive)?.longOrNull ?: 30L
        val timeoutMs = timeoutSeconds.coerceIn(1L, 300L) * 1000L
        val summary = containers.ensureRunning(profileId)
        val containerId = summary.instance.containerId
            ?: throw PluginProcessException("CONTAINER_UNAVAILABLE", "容器未运行")
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = engine.exec(
            containerId = containerId,
            command = command,
            cwd = workspacePath ?: PluginPaths.CONTAINER_WORKSPACE,
            timeoutMs = timeoutMs,
            user = null,
        ) { stream, chunk ->
            val sink = if (stream == "stderr") stderr else stdout
            if (sink.size() < MAX_BASH_OUTPUT_BYTES) sink.write(chunk)
        }
        val text = stdout.toString(Charsets.UTF_8)
        val truncated = text.length > MAX_BASH_PREVIEW_CHARS
        return buildJsonObject {
            put("output", if (truncated) text.take(MAX_BASH_PREVIEW_CHARS) else text)
            put("stderr", stderr.toString(Charsets.UTF_8).take(8_000))
            put("exitCode", result.exitCode)
            put("truncated", truncated)
        }
    }

    /**
     * 联网请求在容器里执行：出口 IP、DNS 与代理配置都跟容器一致，控制面不替它出网。
     * 依赖镜像里的 curl；缺失时直接说明，而不是偷偷换成宿主网络。
     */
    private fun http(profileId: String, workspacePath: String?, params: JsonObject): JsonElement {
        val url = required(params, "url")
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw PluginProcessException("PARAM_INVALID", "只支持 http/https 地址")
        }
        val method = (params.text("method") ?: "GET").uppercase()
        if (method !in HTTP_METHODS) {
            throw PluginProcessException("PARAM_INVALID", "不支持的 HTTP 方法：$method")
        }
        val timeoutMs = ((params["timeoutMs"] as? JsonPrimitive)?.longOrNull ?: 30_000L)
            .coerceIn(1_000L, 120_000L)
        val requestHeaders = (params["headers"] as? JsonObject)?.entries.orEmpty()
        val body = params.text("body").orEmpty()
        val script = buildString {
            append("command -v curl >/dev/null 2>&1 || exit 9\n")
            append("tmp=\$(mktemp -d) || exit 1\n")
            append("trap 'rm -rf \"\$tmp\"' EXIT\n")
            if (body.isNotEmpty()) {
                append("printf '%s' ").append(shellQuote(Base64.getEncoder().encodeToString(body.toByteArray())))
                    .append(" | base64 -d > \"\$tmp/req\"\n")
            }
            append("code=\$(curl -sS -L --max-time ").append(timeoutMs / 1000).append(" -X ").append(method)
            requestHeaders.forEach { (key, value) ->
                val text = (value as? JsonPrimitive)?.contentOrNull ?: return@forEach
                append(" -H ").append(shellQuote("$key: $text"))
            }
            if (body.isNotEmpty()) append(" --data-binary @\"\$tmp/req\"")
            append(" -D \"\$tmp/head\" -o \"\$tmp/body\" -w '%{http_code}' ").append(shellQuote(url)).append(")\n")
            append("status=\$?\n")
            append("printf 'MINIBOT_STATUS:%s\\n' \"\$code\"\n")
            append("printf 'MINIBOT_EXIT:%s\\n' \"\$status\"\n")
            append("printf 'MINIBOT_HEAD:%s\\n' \"\$(base64 -w 0 < \"\$tmp/head\" | head -c 300000)\"\n")
            append("head -c ").append(MAX_HTTP_BODY_BYTES).append(" \"\$tmp/body\" > \"\$tmp/clip\" 2>/dev/null\n")
            append("printf 'MINIBOT_BODY:%s\\n' \"\$(base64 -w 0 < \"\$tmp/clip\" | head -c 6000000)\"\n")
        }
        val summary = containers.ensureRunning(profileId)
        val containerId = summary.instance.containerId
            ?: throw PluginProcessException("CONTAINER_UNAVAILABLE", "容器未运行")
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = engine.exec(
            containerId = containerId,
            command = script,
            cwd = workspacePath ?: PluginPaths.CONTAINER_WORKSPACE,
            timeoutMs = timeoutMs + 10_000L,
            user = null,
        ) { stream, chunk ->
            val sink = if (stream == "stderr") stderr else stdout
            if (sink.size() < 16 * 1024 * 1024) sink.write(chunk)
        }
        val text = stdout.toString(Charsets.UTF_8)
        if (result.exitCode == 9) {
            throw PluginProcessException("RUNTIME_MISSING", "容器里没有 curl，无法发起联网请求")
        }
        val status = markerLine(text, "MINIBOT_STATUS:")?.toIntOrNull() ?: 0
        val head = markerLine(text, "MINIBOT_HEAD:")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            ?.toString(Charsets.UTF_8)
            .orEmpty()
        val bodyBytes = markerLine(text, "MINIBOT_BODY:")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            ?: ByteArray(0)
        val responseHeaders = head.lineSequence()
            .drop(1)
            .filter { it.isNotBlank() && it.contains(':') }
            .map { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
            .filter { (key, _) -> key.isNotBlank() }
            .toMap()
        return buildJsonObject {
            put("status", status)
            put("headers", buildJsonObject { responseHeaders.forEach { (k, v) -> put(k, v) } })
            put("body", bodyBytes.toString(Charsets.UTF_8))
            put("url", url)
        }
    }

    private fun listTools(params: JsonObject): JsonElement {
        val includeSchema = (params["includeSchema"] as? JsonPrimitive)?.booleanOrNull ?: false
        val specs = ToolCatalog.specs()
        return buildJsonObject {
            put(
                "tools",
                buildJsonArray {
                    specs.forEach { spec ->
                        add(
                            buildJsonObject {
                                put("name", spec.name)
                                put("description", spec.description)
                                if (includeSchema) put("schema", spec.toJsonString())
                            },
                        )
                    }
                },
            )
        }
    }

    private fun logToHost(pluginId: String, level: String, tag: String?, message: String) {
        val line = "[{}] {}{}" to arrayOf(pluginId, if (tag.isNullOrBlank()) "" else "($tag) ", message.take(2_000))
        when (level.lowercase()) {
            "error" -> logger.error(line.first, *line.second)
            "warn", "warning" -> logger.warn(line.first, *line.second)
            "debug" -> logger.debug(line.first, *line.second)
            else -> logger.info(line.first, *line.second)
        }
    }

    private fun ok(): JsonObject = buildJsonObject { put("ok", true) }

    private fun required(params: JsonObject, key: String): String =
        params.text(key) ?: throw PluginProcessException("PARAM_INVALID", "缺少参数：$key")

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun execSimple(profileId: String, script: String, code: String): String {
        val summary = containers.ensureRunning(profileId)
        val containerId = summary.instance.containerId
            ?: throw PluginProcessException("CONTAINER_UNAVAILABLE", "容器未运行")
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = runCatching {
            engine.exec(containerId, script, "/", 30_000L) { stream, chunk ->
                val sink = if (stream == "stderr") stderr else stdout
                if (sink.size() < 4 * 1024 * 1024) sink.write(chunk)
            }
        }.getOrElse { error ->
            if (error is ContainerException) {
                throw PluginProcessException(error.error.code, error.error.message)
            }
            throw PluginProcessException("HOST_ERROR", error.message ?: code)
        }
        if (result.exitCode != 0) {
            val detail = stderr.toString(Charsets.UTF_8).trim().take(400)
            val errorCode = when (result.exitCode) {
                5 -> "NOT_FOUND"
                7 -> "ALREADY_EXISTS"
                else -> code.uppercase()
            }
            throw PluginProcessException(errorCode, detail.ifBlank { "容器内操作失败：$code" })
        }
        return stdout.toString(Charsets.UTF_8)
    }

    private fun markerLine(text: String, marker: String): String? =
        text.lineSequence().firstOrNull { it.startsWith(marker) }?.removePrefix(marker)?.trim()

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val MAX_READ_BYTES = 4L * 1024 * 1024
        const val MAX_WRITE_BYTES = 6L * 1024 * 1024
        const val MAX_COMMAND_CHARS = 32_768
        const val MAX_BASH_OUTPUT_BYTES = 4 * 1024 * 1024
        const val MAX_BASH_PREVIEW_CHARS = 200_000
        const val MAX_HTTP_BODY_BYTES = 4 * 1024 * 1024
        val HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
    }
}