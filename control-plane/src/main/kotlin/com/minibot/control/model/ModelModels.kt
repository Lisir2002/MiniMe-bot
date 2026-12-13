package com.minibot.control.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

enum class CredentialScope {
    LOCAL_APP,
    CLOUD_SERVER,
}

enum class CredentialStatus {
    UNASSIGNED,
    ACTIVE,
    INVALID,
    REVOKED,
}

enum class BindingStatus {
    ACTIVE,
    INACTIVE,
    ERROR,
}

@Serializable
data class CredentialSummary(
    val id: String,
    val scope: String,
    val provider: String,
    val baseUrl: String,
    val status: String,
    val hasSecret: Boolean,
    val keyVersion: Int,
    val createdAt: String,
)

data class ProviderCredential(
    val id: String,
    val scope: CredentialScope,
    val provider: String,
    val baseUrl: String,
    val encryptedSecret: ByteArray,
    val secretNonce: ByteArray,
    val keyVersion: Int,
    val status: CredentialStatus,
    val createdAt: String,
    val revokedAt: String?,
)

@Serializable
data class ModelDefinition(
    val id: String,
    val provider: String,
    val model: String,
    val displayName: String,
    val capabilitiesJson: String,
    val contextWindow: Int,
    val inputPrice: Double,
    val outputPrice: Double,
    val createdAt: String,
)

@Serializable
/**
 * 模型能力统一解析。
 *
 * capabilities_json 允许两种写法：`["vision","tools"]` 或
 * `{"vision":true,"tools":true}`。历史数据里后者也存在，所以两边都兼容。
 * 视觉能力名字在不同渠道不统一，这里集中归一，避免调用点各自判断。
 */
object ModelCapabilities {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val visionNames = setOf("vision", "image", "image_input", "imageinput", "multimodal", "visual")

    fun supportsVision(definition: ModelDefinition): Boolean = parse(definition).any { it in visionNames }

    fun parse(definition: ModelDefinition): Set<String> {
        val raw = definition.capabilitiesJson.trim()
        if (raw.isEmpty() || raw == "[]" || raw == "null") return emptySet()
        val element = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return emptySet()
        return when (element) {
            is kotlinx.serialization.json.JsonArray -> element.mapNotNull {
                it.jsonPrimitive.contentOrNull?.trim()?.lowercase()
            }.filter { it.isNotEmpty() }.toSet()
            is kotlinx.serialization.json.JsonObject -> element.entries
                .filter { (_, value) -> value.jsonPrimitive.contentOrNull?.toBooleanStrictOrNull() ?: true }
                .map { it.key.trim().lowercase() }
                .toSet()
            else -> emptySet()
        }
    }
}

@Serializable
data class ModelBinding(
    val id: String,
    val profileId: String,
    val modelDefinitionId: String,
    val credentialId: String,
    val status: String,
    val createdAt: String,
    val updatedAt: String,
)

data class ResolvedModelBinding(
    val binding: ModelBinding,
    val definition: ModelDefinition,
    val credential: ProviderCredential,
)

@Serializable
data class CreateCredentialRequest(
    val provider: String,
    val baseUrl: String,
    val secret: String,
    val displayName: String? = null,
)

@Serializable
data class CreateModelDefinitionRequest(
    val provider: String,
    val model: String,
    val displayName: String,
    val capabilities: List<String> = emptyList(),
    val contextWindow: Int = 32_768,
    val inputPrice: Double = 0.0,
    val outputPrice: Double = 0.0,
)

@Serializable
data class CreateModelBindingRequest(
    val profileId: String,
    val modelDefinitionId: String,
    val credentialId: String,
)

data class ModelImage(
    val mimeType: String,
    val base64Data: String,
)

data class ModelGatewayMessage(
    val role: String,
    val content: String,
    val toolCallId: String? = null,
    val name: String? = null,
    val toolCalls: List<ModelToolCall> = emptyList(),
    /** 用户消息里的图片，按 OpenAI 兼容格式内联为 data URL。 */
    val images: List<ModelImage> = emptyList(),
)

data class ModelToolDefinition(
    val name: String,
    val description: String,
    val parametersJson: String,
)

data class ModelToolCall(
    val id: String,
    val name: String,
    val arguments: String,
)

data class ModelCallRequest(
    val model: String,
    val messages: List<ModelGatewayMessage>,
    val maxTokens: Int = 4096,
    val tools: List<ModelToolDefinition> = emptyList(),
    /**
     * 明确允许把图片块发给渠道。识图这类"就是要发图"的场景用，
     * 不再受模型定义里是否声明了视觉能力限制；渠道不支持时由调用方降级。
     */
    val allowImages: Boolean = false,
)

data class ModelCallUsage(
    val inputTokens: Int?,
    val outputTokens: Int?,
    val latencyMs: Long,
    /** 首个输出片段到达的耗时；模型没有输出内容时为 null，此时算不出生成速度。 */
    val ttfbMs: Long? = null,
    /** 输入中命中服务端缓存的部分，渠道不报则为 null。 */
    val cachedInputTokens: Int? = null,
)

data class ModelCallResult(
    val text: String,
    val usage: ModelCallUsage,
    val finishReason: String?,
    val toolCalls: List<ModelToolCall> = emptyList(),
)

class ModelException(
    val code: String,
    message: String,
    val status: Int = 500,
) : RuntimeException(message)

/** 连通性预检结果；失败时走统一的 ErrorResponse，成功只回一个 ok。 */
@Serializable
data class ProbeModelBindingResponse(val ok: Boolean = true)
