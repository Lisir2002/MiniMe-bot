package com.minibot.control.container

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/**
 * 图片文字提取。
 *
 * 云端模型不一定具备视觉能力，附件上传后如果直接把 image_url 发过去，
 * 渠道会静默忽略图片，模型只能自己进容器装 OCR。这里在控制面先把图片
 * 转成文字，既给非视觉模型兜底，也给 viewImage 工具提供同一套实现。
 *
 * OCR 进程固定使用宿主机 tesseract，不接受模型传入的命令或语言参数；
 * 临时文件只存活一次调用，避免图片在其他工作区落盘。
 */
class ImageTextService(
    private val files: ContainerFileService?,
) {
    private val logger = LoggerFactory.getLogger(ImageTextService::class.java)
    private val cache = ConcurrentHashMap<String, ImageTextResult>()
    private val languages: String? by lazy { detectLanguages() }

    data class ImageTextResult(
        val text: String,
        val status: String,
        val message: String? = null,
    )

    suspend fun extract(
        profileId: String,
        workspaceId: String,
        path: String,
        sizeBytes: Long = 0,
    ): ImageTextResult {
        if (files == null) return ImageTextResult("", "unavailable", "控制面没有配置文件服务")
        if (path.isBlank()) return ImageTextResult("", "failed", "图片路径为空")
        val key = "$profileId/$workspaceId/$path/$sizeBytes"
        cache[key]?.let { return it }
        val result = withContext(Dispatchers.IO) { runOcr(profileId, workspaceId, path) }
        if (cache.size > MAX_CACHE_ENTRIES) cache.clear()
        cache[key] = result
        return result
    }

    private fun runOcr(profileId: String, workspaceId: String, path: String): ImageTextResult {
        val language = languages
            ?: return ImageTextResult("", "unavailable", "宿主机未安装 tesseract，图片无法转文字")
        val bytes = runCatching { files!!.readBinary(profileId, workspaceId, path) }.getOrElse { error ->
            return ImageTextResult("", "failed", "读取图片失败：${error.message.orEmpty()}")
        }
        if (bytes.size > MAX_IMAGE_BYTES) {
            return ImageTextResult("", "failed", "图片超过 ${MAX_IMAGE_BYTES / 1024 / 1024}MB，未做 OCR")
        }
        val suffix = path.substringAfterLast('.', "img").let { if (it.length <= 5) ".$it" else ".img" }
        val temp: Path = Files.createTempFile("minibot-ocr-", suffix)
        return try {
            Files.write(temp, bytes)
            val process = ProcessBuilder(
                "tesseract",
                temp.toAbsolutePath().toString(),
                "stdout",
                "-l",
                language,
                "--psm",
                "3",
            )
                .redirectErrorStream(false)
                .start()
            val finished = process.waitFor(OCR_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return ImageTextResult("", "failed", "OCR 超过 ${OCR_TIMEOUT_SECONDS} 秒")
            }
            val text = process.inputStream.bufferedReader().use { it.readText() }
                .replace("\u000c", "")
                .trim()
                .take(MAX_TEXT_CHARS)
            val error = process.errorStream.bufferedReader().use { it.readText() }.trim()
            if (process.exitValue() != 0 || text.isBlank()) {
                if (error.isNotBlank()) logger.warn("OCR failed for {}: {}", path, error.take(200))
                return ImageTextResult("", "empty", "未识别到文字")
            }
            ImageTextResult(text, "ok")
        } catch (error: Exception) {
            logger.warn("OCR failed for {}: {}", path, error.toString())
            ImageTextResult("", "failed", "OCR 失败：${error.message.orEmpty()}")
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    /** 首次调用探测一次语言包，中文缺失时退到英文，避免图片直接变成不可用。 */
    private fun detectLanguages(): String? {
        return runCatching {
            val process = ProcessBuilder("tesseract", "--list-langs")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor(5, TimeUnit.SECONDS)
            if (process.exitValue() != 0) return null
            when {
                output.lineSequence().any { it.trim() == "chi_sim" } -> "chi_sim+eng"
                output.lineSequence().any { it.trim() == "eng" } -> "eng"
                else -> null
            }
        }.getOrNull()
    }

    private companion object {
        const val MAX_IMAGE_BYTES = 30L * 1024 * 1024
        const val MAX_TEXT_CHARS = 24_000
        const val OCR_TIMEOUT_SECONDS = 25L
        const val MAX_CACHE_ENTRIES = 200
    }
}
