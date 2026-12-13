package com.minibot.control.tool

import com.minibot.control.container.ContainerFileService
import com.minibot.control.session.SessionRecord
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import javax.imageio.ImageIO

data class SendFileRequest(val paths: List<String>, val names: List<String> = emptyList())
data class GenerateImageRequest(
    val prompt: String,
    val size: String = "1024x1024",
    val n: Int = 1,
    val outputPath: String? = null,
    /** low / medium / high / auto / standard / hd：与本地同一套取值，落到服务参数或提示词。 */
    val quality: String? = null,
    /** transparent / opaque / auto：transparent 会申请透明底并要求 png。 */
    val background: String? = null,
    /** 生图内容的审核强度，服务端不支持时按真值透传。 */
    val moderation: String? = null,
)

data class MediaOutcome(val text: String, val data: String)

/**
 * 云端文件发送与生图。文件只向模型返回元数据，正文由 App 走工作区文件接口读取；
 * 生图当前走无需密钥的公共图像接口，结果落进会话工作区后再作为文件行返回。
 */
class CloudMediaService(
    private val files: ContainerFileService?,
    private val imageClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(20))
        .build(),
) {
    fun sendFiles(session: SessionRecord, request: SendFileRequest): MediaOutcome {
        val service = files ?: throw ToolException("tool_runtime_unavailable", "文件服务未配置")
        val workspaceId = session.workspaceId ?: throw ToolException("workspace_unavailable", "会话没有绑定工作区")
        val paths = request.paths.map { it.trim() }.filter { it.isNotBlank() }
        if (paths.isEmpty()) throw ToolException("invalid_arguments", "paths 不能为空")
        if (paths.size > 20) throw ToolException("invalid_arguments", "一次最多发送 20 个文件")
        if (request.names.isNotEmpty() && request.names.size != paths.size) {
            throw ToolException("invalid_arguments", "names 数量必须与 paths 一致")
        }
        val rows = paths.mapIndexed { index, path ->
            val relative = workspaceRelative(session, path)
            val target = service.openFile(session.profileId, workspaceId, relative)
            val rawName = target.fileName.toString()
            val display = request.names.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() } ?: rawName
            val mime = mimeOf(rawName)
            buildJsonObject {
                put("path", relative)
                put("name", display)
                put("mime_type", mime)
                put("size_bytes", Files.size(target))
                put("is_image", mime.startsWith("image/"))
            }
        }
        val content = buildString {
            append("已发送 ${rows.size} 个文件：")
            rows.forEach { row ->
                append("\n- ")
                append(row["name"]?.let { (it as JsonPrimitive).content }.orEmpty())
                append("：")
                append(row["path"]?.let { (it as JsonPrimitive).content }.orEmpty())
            }
        }
        val data = buildJsonObject {
            put("content", content)
            put("files", JsonArray(rows))
            put("file_count", rows.size)
        }.toString()
        return MediaOutcome(content, data)
    }

    fun generateImage(session: SessionRecord, request: GenerateImageRequest): MediaOutcome {
        val service = files ?: throw ToolException("tool_runtime_unavailable", "文件服务未配置")
        val workspaceId = session.workspaceId ?: throw ToolException("workspace_unavailable", "会话没有绑定工作区")
        val prompt = request.prompt.trim()
        if (prompt.isEmpty()) throw ToolException("invalid_arguments", "prompt 不能为空")
        if (prompt.length > 4000) throw ToolException("invalid_arguments", "prompt 过长")
        val count = request.n.coerceIn(1, 4)
        val (width, height) = parseSize(request.size)
        val transparent = request.background?.lowercase() == "transparent"
        val base = workspaceRelative(
            session,
            request.outputPath?.takeIf { it.isNotBlank() }
                ?: "generated-images/${UUID.randomUUID()}",
        )
        val files = mutableListOf<kotlinx.serialization.json.JsonElement>()
        val lines = mutableListOf<String>()
        // 多张按顺序逐张生成：并发打同样的生图服务只会一起排队，串行还能让第一张先回到界面上。
        repeat(count) { index ->
            val suffix = if (count > 1) "-${index + 1}" else ""
            val relative = workspaceRelative(session, withSuffix(base, suffix))
            val bytes = downloadImage(prompt, width, height, transparent)
            val actual = imageDimensions(bytes) ?: (width to height)
            val mime = sniffMime(bytes)
            val ext = when {
                transparent -> "png"
                mime == "image/png" -> "png"
                else -> "jpg"
            }
            val finalRelative = if (relative.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg")) {
                relative
            } else "$relative.$ext"
            val written = service.writeBinary(session.profileId, workspaceId, finalRelative, bytes)
            val name = finalRelative.substringAfterLast('/')
            files.add(buildJsonObject {
                put("path", finalRelative)
                put("name", name)
                put("mime_type", mime)
                put("size_bytes", written)
                put("width", actual.first)
                put("height", actual.second)
                put("is_image", true)
            })
            lines.add("$finalRelative（${actual.first}x${actual.second}，${written} 字节）")
        }
        val content = "已生成 ${files.size} 张图片：" + lines.joinToString("；")
        val data = buildJsonObject {
            put("content", content)
            put("files", JsonArray(files))
            put("image_count", files.size)
            put("provider", "pollinations")
            request.quality?.let { put("quality", it) }
            request.background?.let { put("background", it) }
        }.toString()
        return MediaOutcome(content, data)
    }

    /** 多张输出时把序号插到扩展名之前：a.jpg → a-1.jpg；没有扩展名就直接追加。 */
    private fun withSuffix(path: String, suffix: String): String {
        val dot = path.lastIndexOf('.')
        val slash = path.lastIndexOf('/')
        return if (dot > slash && dot >= 0) path.substring(0, dot) + suffix + path.substring(dot) else path + suffix
    }

    private fun downloadImage(prompt: String, width: Int, height: Int, transparent: Boolean = false): ByteArray {
        val encoded = URLEncoder.encode(prompt, StandardCharsets.UTF_8)
        var lastStatus = 0
        var lastError = ""
        var retryAfter = 0L
        repeat(2) { attempt ->
            val suffix = if (attempt == 0) {
                "?width=$width&height=$height&nologo=true&transparent=$transparent&seed=${java.util.concurrent.ThreadLocalRandom.current().nextInt(1, Int.MAX_VALUE)}"
            } else {
                "?width=$width&height=$height&nologo=true&transparent=$transparent&model=flux&seed=${java.util.concurrent.ThreadLocalRandom.current().nextInt(1, Int.MAX_VALUE)}"
            }
            val request = HttpRequest.newBuilder(URI.create("https://image.pollinations.ai/prompt/$encoded$suffix"))
                .timeout(Duration.ofSeconds(60))
                .header("User-Agent", "Mini-AIBOT/1.0")
                .GET()
                .build()
            val response = imageClient.send(request, HttpResponse.BodyHandlers.ofByteArray())
            lastStatus = response.statusCode()
            if (response.statusCode() in 200..299) {
                val bytes = response.body()
                if (bytes != null && bytes.size >= 1024) return bytes
                lastError = "生图服务没有返回有效图片"
            } else {
                retryAfter = response.headers().firstValue("Retry-After").orElse("").toLongOrNull() ?: 0L
                lastError = "生图服务返回 HTTP ${response.statusCode()}"
            }
            if (attempt == 0) {
                val waitMs = when {
                    retryAfter > 0 -> (retryAfter + 2).coerceAtMost(45) * 1000
                    lastStatus == 503 || lastStatus == 429 -> 5_000L
                    else -> 2_000L
                }
                Thread.sleep(waitMs)
            }
        }
        throw ToolException("image_generation_failed", "$lastError（最后一次 HTTP $lastStatus）", 502)
    }

    private fun imageDimensions(bytes: ByteArray): Pair<Int, Int>? = runCatching {
        ImageIO.read(ByteArrayInputStream(bytes))?.let { it.width to it.height }
    }.getOrNull()

    private fun parseSize(raw: String): Pair<Int, Int> {
        val match = Regex("^(\\d{2,4})x(\\d{2,4})$").find(raw.trim())
            ?: return 1024 to 1024
        val w = match.groupValues[1].toIntOrNull()?.coerceIn(256, 2048) ?: 1024
        val h = match.groupValues[2].toIntOrNull()?.coerceIn(256, 2048) ?: 1024
        return w to h
    }

    private fun workspaceRelative(session: SessionRecord, raw: String): String {
        val root = (session.workspacePath ?: "/workspace").trimEnd('/')
        val path = raw.trim().removePrefix("~/")
        val value = when {
            path == "/workspace" || path == root -> ""
            path.startsWith("$root/") -> path.removePrefix("$root/")
            path.startsWith("/workspace/") -> path.removePrefix("/workspace/")
            path.startsWith("/") -> throw ToolException("invalid_path", "路径必须位于会话工作区")
            else -> path
        }
        if (value.split('/').any { it == ".." }) throw ToolException("invalid_path", "路径不能包含 ..")
        return value
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "pdf" -> "application/pdf"
        "txt", "md", "log" -> "text/plain"
        "json" -> "application/json"
        "csv" -> "text/csv"
        "html", "htm" -> "text/html"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

    private fun sniffMime(bytes: ByteArray): String = when {
        bytes.size > 4 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "image/png"
        bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
        else -> "image/jpeg"
    }
}
