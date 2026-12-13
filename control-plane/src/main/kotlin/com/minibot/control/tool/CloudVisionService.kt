package com.minibot.control.tool

import com.minibot.control.container.ContainerFileService
import com.minibot.control.container.ContainerRootFileService
import com.minibot.control.model.ModelCallRequest
import com.minibot.control.model.ModelCapabilities
import com.minibot.control.model.ModelGateway
import com.minibot.control.model.ModelGatewayMessage
import com.minibot.control.model.ModelImage
import com.minibot.control.model.ModelService
import com.minibot.control.session.SessionRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * 云端识图：与本地 viewImage 同一套语义。
 *
 * 本地在聊天模型支持视觉时直接把图片附进上下文，否则调识图模型并把对话落盘，
 * 返回一个可继续追问的 vision_id。云端工具结果没法夹带图片块（OpenAI 兼容协议只允许
 * 用户消息带图），所以统一走"识图模型"这条路径：调用一次、拿到文字分析，再落盘会话。
 *
 * 会话文件放在 `volumes/<profileId>/home/.minibot/vision-sessions/<id>.json`，
 * 与本地 `~/.minibot/vision-sessions/` 同一位置、同一用途，容器重建也不会丢。
 */
class CloudVisionService(
    private val models: ModelService,
    private val gateway: ModelGateway,
    private val files: ContainerFileService?,
    private val rootFiles: ContainerRootFileService?,
    dataDir: Path,
) {
    private val logger = LoggerFactory.getLogger(CloudVisionService::class.java)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val volumesRoot = dataDir.resolve("volumes").toAbsolutePath().normalize()

    /** 一次识图的结果：要么拿到分析文字，要么带明确的失败原因。 */
    data class Outcome(
        val ok: Boolean,
        val content: String,
        val visionId: String? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
        /** true 表示没有可用视觉模型、退化成 OCR 文字提取。 */
        val ocrFallback: Boolean = false,
    )

    suspend fun ask(
        session: SessionRecord,
        paths: List<String>,
        prompt: String?,
        detail: String,
    ): Outcome {
        if (paths.isEmpty()) return fail("invalid_arguments", "images 不能为空")
        if (paths.size > MAX_IMAGES) return fail("too_many_images", "一次最多 $MAX_IMAGES 张图片")
        val images = mutableListOf<VisonImage>()
        for (raw in paths) {
            val loaded = load(raw, session)
                ?: return fail("image_unreadable", "无法读取图片：$raw（仅支持 JPEG/PNG/GIF/WebP，单张不超过 4MB）")
            images.add(loaded)
        }
        val binding = resolveVisionBinding(session)
        if (binding == null) {
            logger.info("vision unavailable session={} binding={}", session.id, session.modelBindingId)
            return fail("vision_unavailable", "当前容器还没有可用的视觉模型")
        }
        val id = UUID.randomUUID().toString().replace("-", "").take(8)
        val effectivePrompt = prompt?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_PROMPT
        val history = listOf(VisonTurn(role = "user", text = effectivePrompt, images = images.filter { detail != "low" }))
        return try {
            val reply = call(binding, session, listOf(userMessage(effectivePrompt, images)))
            save(session.profileId, id, history + VisonTurn(role = "assistant", text = reply))
            Outcome(ok = true, content = reply.ifBlank { EMPTY_REPLY }, visionId = id)
        } catch (error: Exception) {
            logger.warn("vision call failed session={} images={}", session.id, images.size, error)
            fail("vision_call_failed", error.message ?: "识图调用失败")
        }
    }

    suspend fun continueSession(session: SessionRecord, id: String, prompt: String?): Outcome {
        val text = prompt?.trim().orEmpty()
        if (text.isEmpty()) return fail("missing_prompt", "继续识图会话需要提供 prompt")
        val history = load(session.profileId, id)
            ?: return fail("session_not_found", "识图会话不存在或已过期：$id")
        val binding = resolveVisionBinding(session)
        if (binding == null) {
            logger.info("vision unavailable session={} id={} binding={}", session.id, id, session.modelBindingId)
            return fail("vision_unavailable", "当前容器还没有可用的视觉模型")
        }
        val messages = history.map { turn ->
            if (turn.images.isEmpty()) {
                ModelGatewayMessage(role = turn.role, content = turn.text)
            } else {
                userMessage(turn.text, turn.images)
            }
        } + ModelGatewayMessage(role = "user", content = text)
        return try {
            val reply = call(binding, session, messages)
            save(session.profileId, id, history + VisonTurn(role = "user", text = text) + VisonTurn(role = "assistant", text = reply))
            Outcome(ok = true, content = reply.ifBlank { EMPTY_REPLY }, visionId = id)
        } catch (error: Exception) {
            logger.warn("vision continue failed session={} id={}", session.id, id, error)
            fail("vision_call_failed", error.message ?: "识图调用失败")
        }
    }

    /** 供 OCR 兜底结果复用同一套返回结构。 */
    fun fallbackToOcr(reason: String, text: String, path: String): Outcome =
        Outcome(ok = true, content = text, ocrFallback = true, errorMessage = reason)

    private suspend fun call(
        binding: com.minibot.control.model.ResolvedModelBinding,
        session: SessionRecord,
        messages: List<ModelGatewayMessage>,
    ): String {
        val answer = StringBuilder()
        gateway.stream(
            binding = binding,
            request = ModelCallRequest(
                model = binding.definition.model,
                messages = messages,
                maxTokens = MAX_OUTPUT_TOKENS,
                tools = emptyList(),
                allowImages = true,
            ),
            onDelta = { delta -> answer.append(delta) },
        )
        return answer.toString().trim()
    }

    private fun userMessage(text: String, images: List<VisonImage>): ModelGatewayMessage =
        ModelGatewayMessage(
            role = "user",
            content = text,
            images = images.map { ModelImage(mimeType = it.mimeType, base64Data = it.base64) },
        )

    /** 视觉模型优先用会话当前绑定的，其次扫该容器其它可用绑定；都没有就返回 null 交给 OCR。 */
    private fun resolveVisionBinding(session: SessionRecord): com.minibot.control.model.ResolvedModelBinding? {
        val candidates = buildList {
            session.modelBindingId?.takeIf { it.isNotBlank() }?.let { add(it) }
            runCatching { models.listBindings(session.profileId) }
                .getOrNull()
                ?.filter { it.status == "ACTIVE" }
                ?.forEach { add(it.id) }
        }.distinct()
        var tentative: com.minibot.control.model.ResolvedModelBinding? = null
        for (id in candidates) {
            val resolved = runCatching { models.resolve(id, session.profileId) }.getOrNull() ?: continue
            if (ModelCapabilities.supportsVision(resolved.definition)) return resolved
            if (tentative == null) tentative = resolved
        }
        // 绑定的能力表可能没声明视觉（空列表很常见），此时拿会话自己的模型试一次：
        // 渠道真的不接受图片时这里会报错，调用方再降级到 OCR，用户不会卡在"看不了图"。
        return tentative
    }

    /** 按容器内路径读图：工作区内走工作区服务，工作区外走容器根文件服务。 */
    private fun load(raw: String, session: SessionRecord): VisonImage? {
        val path = raw.trim()
        if (path.isEmpty()) return null
        val bytes = runCatching {
            val workspaceRoot = session.workspacePath?.takeIf { it.startsWith("/workspace") } ?: "/workspace"
            when {
                path == workspaceRoot || path.startsWith("$workspaceRoot/") -> {
                    val workspaceId = session.workspaceId ?: return null
                    val relative = path.removePrefix("$workspaceRoot").trimStart('/')
                    files?.readBinary(session.profileId, workspaceId, relative) ?: return null
                }
                path.startsWith("/workspace/") -> {
                    val workspaceId = session.workspaceId ?: return null
                    files?.readBinary(session.profileId, workspaceId, path.removePrefix("/workspace/")) ?: return null
                }
                path.startsWith("/") -> rootFiles?.readBytes(session.profileId, path, MAX_IMAGE_BYTES) ?: return null
                else -> {
                    val workspaceId = session.workspaceId ?: return null
                    files?.readBinary(session.profileId, workspaceId, path) ?: return null
                }
            }
        }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
        val mime = sniffMime(bytes) ?: return null
        return VisonImage(mimeType = mime, base64 = java.util.Base64.getEncoder().encodeToString(bytes))
    }

    private fun sniffMime(bytes: ByteArray): String? {
        fun startsWith(vararg prefix: Int): Boolean =
            bytes.size >= prefix.size && prefix.indices.all { bytes[it].toInt() and 0xFF == prefix[it] }
        return when {
            startsWith(0xFF, 0xD8, 0xFF) -> "image/jpeg"
            startsWith(0x89, 0x50, 0x4E, 0x47) -> "image/png"
            startsWith(0x47, 0x49, 0x46) -> "image/gif"
            bytes.size > 12 && startsWith(0x52, 0x49, 0x46, 0x46) &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
            else -> null
        }
    }

    private fun sessionFile(profileId: String, id: String): Path =
        volumesRoot.resolve(profileId).resolve("home/.minibot/vision-sessions").resolve("$id.json")

    private fun save(profileId: String, id: String, turns: List<VisonTurn>) {
        val file = sessionFile(profileId, id)
        Files.createDirectories(file.parent)
        val temp = file.resolveSibling("$id.json.tmp")
        Files.writeString(temp, json.encodeToString(VisonSession.serializer(), VisonSession(id, turns)))
        Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        runCatching { Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--")) }
    }

    private fun load(profileId: String, id: String): List<VisonTurn>? {
        if (id.isBlank() || id.contains('/') || id.contains('.')) return null
        val file = sessionFile(profileId, id)
        if (!Files.exists(file)) return null
        return runCatching {
            json.decodeFromString(VisonSession.serializer(), Files.readString(file)).turns
        }.getOrNull()
    }

    private fun fail(code: String, message: String): Outcome =
        Outcome(ok = false, content = "", errorCode = code, errorMessage = message)

    private companion object {
        const val MAX_IMAGES = 5
        const val MAX_IMAGE_BYTES = 4L * 1024 * 1024
        const val MAX_OUTPUT_TOKENS = 2_048
        const val DEFAULT_PROMPT = "详细描述这张图片的内容；如果有界面、文字或报错，逐条列出关键信息。"
        const val EMPTY_REPLY = "（识图模型没有返回内容）"
    }
}

@Serializable
private data class VisonSession(val id: String, val turns: List<VisonTurn>)

@Serializable
private data class VisonTurn(
    val role: String,
    val text: String,
    val images: List<VisonImage> = emptyList(),
)

@Serializable
private data class VisonImage(val mimeType: String, val base64: String)
