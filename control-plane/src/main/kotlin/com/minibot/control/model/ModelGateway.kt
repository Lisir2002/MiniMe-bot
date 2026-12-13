package com.minibot.control.model

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.slf4j.LoggerFactory

class ModelGateway(
    private val models: ModelService,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val logger = LoggerFactory.getLogger(ModelGateway::class.java)
    private val httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        // 部分 OpenAI 兼容网关的 SSE 在 HTTP/2 长连接复用后会发 GOAWAY，
        // 表现为跑一段工具调用后突然 Model connection failed。SSE 固定走 HTTP/1.1 更稳。
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    suspend fun stream(
        binding: ResolvedModelBinding,
        request: ModelCallRequest,
        onDelta: suspend (String) -> Unit,
        /** 工具调用参数流式回调：工具名与累计参数文本，用于提前展示"正在准备"进度。 */
        onToolDelta: (suspend (name: String, argumentsSoFar: String) -> Unit)? = null,
    ): ModelCallResult {
        // 除明确走非 OpenAI 协议的 provider 外，其余一律按 OpenAI 兼容接口调用；
        // 自定义端点的 provider 名由用户自由填写，不能因此拒绝。
        if (binding.credential.provider in NON_OPENAI_PROVIDERS) {
            throw ModelException(
                "model_not_supported",
                "Provider ${binding.credential.provider} is not supported by this runtime",
                409,
            )
        }
        val secret = models.decryptCredential(binding.credential)
        var receivedAny = false
        var attempt = 0
        while (true) {
            try {
                return streamOnce(
                    binding = binding,
                    secret = secret,
                    request = request,
                    onDelta = { delta ->
                        receivedAny = true
                        onDelta(delta)
                    },
                    onToolDelta = onToolDelta,
                )
            } catch (error: ModelException) {
                val retryable = (error.status == 429 || error.status in 500..599) &&
                    error.code != "first_token_timeout"
                // 首字超时不做同上下文重试：重试只会让用户继续等，交给上层裁剪上下文后再试。
                if (!retryable || receivedAny || attempt >= MAX_RETRIES) throw error
                attempt++
                delay(RETRY_BASE_MS * (1L shl (attempt - 1)))
            } catch (error: java.io.IOException) {
                if (receivedAny || attempt >= MAX_RETRIES) {
                    logger.warn("Model stream connection failed after {} attempts: {}", attempt + 1, error.toString())
                    throw ModelException("network_error", "Model connection failed", 502)
                }
                attempt++
                delay(RETRY_BASE_MS * (1L shl (attempt - 1)))
            }
        }
    }

    /**
     * 连通性预检：用一次极小的非流式请求确认云端能否真正打到该绑定指向的地址。
     * 与正式调用共用同样的错误码，App 可以在建会话/切模型前就拦下不可达的配置。
     */
    suspend fun probe(binding: ResolvedModelBinding) {
        if (binding.credential.provider in NON_OPENAI_PROVIDERS) {
            throw ModelException(
                "model_not_supported",
                "Provider ${binding.credential.provider} is not supported by this runtime",
                409,
            )
        }
        val secret = models.decryptCredential(binding.credential)
        val body = buildJsonObject {
            put("model", binding.definition.model)
            put("stream", false)
            put("max_tokens", 1)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "ping")
                })
            })
        }.toString()
        withContext(Dispatchers.IO) {
            val request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint(binding.credential.baseUrl)))
                .timeout(Duration.ofSeconds(PROBE_TIMEOUT_SECONDS))
                .header("Authorization", "Bearer $secret")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
            val response = try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (error: java.io.IOException) {
                throw ModelException("network_error", "Model connection failed", 502)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ModelException("network_error", "Model connection failed", 502)
            }
            val status = response.statusCode()
            if (status !in 200..299) {
                throw when {
                    status == 401 || status == 403 ->
                        ModelException("auth_failed", "Model credential was rejected", 401)
                    status == 429 ->
                        ModelException("rate_limited", "Model provider rate limited the request", 429)
                    status == 400 ->
                        ModelException("provider_error", "Model provider rejected the request", 400)
                    else -> ModelException("provider_error", "Model provider returned HTTP $status", status)
                }
            }
        }
    }

    private suspend fun streamOnce(
        binding: ResolvedModelBinding,
        secret: String,
        request: ModelCallRequest,
        onDelta: suspend (String) -> Unit,
        onToolDelta: (suspend (name: String, argumentsSoFar: String) -> Unit)? = null,
    ): ModelCallResult = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val body = buildJsonObject {
            put("model", request.model)
            put("stream", true)
            put("max_tokens", request.maxTokens)
            put(
                "messages",
                buildJsonArray {
                    val includeImages = request.allowImages || ModelCapabilities.supportsVision(binding.definition)
                    request.messages.forEach { add(messageJson(it, includeImages)) }
                },
            )
            if (request.tools.isNotEmpty()) {
                put("tools", buildJsonArray { request.tools.forEach { add(toolJson(it)) } })
                put("tool_choice", "auto")
            }
        }.toString()

        val httpRequest = HttpRequest.newBuilder()
            .uri(URI.create(endpoint(binding.credential.baseUrl)))
            .timeout(Duration.ofSeconds(120))
            .header("Authorization", "Bearer $secret")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()

        val response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() !in 200..299) {
            val status = response.statusCode()
            val errorBody = response.body().use { input ->
                String(input.readNBytes(4_096), Charsets.UTF_8)
            }
            val contextTooLong = status == 413 ||
                errorBody.contains("context_length_exceeded", ignoreCase = true) ||
                errorBody.contains("maximum context length", ignoreCase = true) ||
                errorBody.contains("context too long", ignoreCase = true)
            throw when {
                contextTooLong -> ModelException("context_too_long", "The request exceeds the model context", 413)
                status == 401 || status == 403 -> ModelException("auth_failed", "Model credential was rejected", 401)
                status == 429 -> ModelException("rate_limited", "Model provider rate limited the request", 429)
                status == 400 -> ModelException("provider_error", "Model provider rejected the request", 400)
                else -> ModelException("provider_error", "Model provider returned HTTP $status", status)
            }
        }

        val text = StringBuilder()
        val toolBuffers = mutableListOf<ToolCallBuilder>()
        var inputTokens: Int? = null
        var outputTokens: Int? = null
        var cachedInputTokens: Int? = null
        var firstOutputAt: Long? = null
        var finishReason: String? = null
        val bodyStream = response.body()
        var firstTokenTimedOut = false
        // provider 在长上下文预填充时可能几十秒不吐第一个字节。这里不靠 HttpClient
        // 的整体超时（它管不到逐行读取），而是单独盯首字；超时后关闭流让 readLine 退出。
        val watchdog = launch(Dispatchers.IO) {
            delay(firstTokenTimeoutMs)
            if (firstOutputAt == null) {
                firstTokenTimedOut = true
                runCatching { bodyStream.close() }
            }
        }
        try {
        bodyStream.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = runCatching { reader.readLine() }.getOrElse { error ->
                    if (firstTokenTimedOut) throw ModelException(
                        "first_token_timeout",
                        "模型首字超时（${firstTokenTimeoutMs / 1000} 秒）",
                        504,
                    )
                    throw error
                } ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty()) continue
                if (payload == "[DONE]") break
                val chunk = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
                    ?: continue
                val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                val delta = choice?.get("delta") as? JsonObject
                // 部分兼容网关先流式输出思维链，再输出正文。思维链同样算"首字"，
                // 否则长推理会被首字看门狗误杀。
                val reasoning = (delta?.get("reasoning_content") ?: delta?.get("reasoning"))
                    ?.jsonPrimitive?.contentOrNull
                if (!reasoning.isNullOrEmpty() && firstOutputAt == null) {
                    firstOutputAt = System.currentTimeMillis()
                }
                val content = delta?.get("content")?.jsonPrimitive?.contentOrNull
                if (!content.isNullOrEmpty()) {
                    if (firstOutputAt == null) firstOutputAt = System.currentTimeMillis()
                    text.append(content)
                    onDelta(content)
                }
                (delta?.get("tool_calls") as? JsonArray)?.forEach { raw ->
                    if (firstOutputAt == null) firstOutputAt = System.currentTimeMillis()
                    val item = raw.jsonObject
                    val index = item["index"]?.jsonPrimitive?.intOrNull ?: 0
                    while (toolBuffers.size <= index) toolBuffers += ToolCallBuilder()
                    val buffer = toolBuffers[index]
                    buffer.id.append(item["id"]?.jsonPrimitive?.contentOrNull ?: "")
                    val function = item["function"]?.jsonObject
                    buffer.name.append(function?.get("name")?.jsonPrimitive?.contentOrNull ?: "")
                    val argsChunk = function?.get("arguments")?.jsonPrimitive?.contentOrNull
                    buffer.arguments.append(argsChunk ?: "")
                    if (!argsChunk.isNullOrEmpty() && buffer.name.isNotBlank()) {
                        // 工具参数可能很长（整份文件内容），交给上层按节奏节流上报，这里只转发。
                        onToolDelta?.invoke(buffer.name.toString(), buffer.arguments.toString())
                    }
                }
                val reason = choice?.get("finish_reason")?.jsonPrimitive?.contentOrNull
                if (!reason.isNullOrBlank()) finishReason = reason
                (chunk["usage"] as? JsonObject)?.let { usage ->
                    inputTokens = usage["prompt_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    outputTokens = usage["completion_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    // 各家缓存字段名不同：OpenAI 嵌套 details、Anthropic cache_read、DeepSeek prompt_cache_hit。
                    cachedInputTokens = (usage["prompt_tokens_details"] as? JsonObject)
                        ?.get("cached_tokens")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                        ?: usage["cache_read_input_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                        ?: usage["prompt_cache_hit_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                }
            }
        }
        } finally {
            watchdog.cancel()
        }
        if (firstTokenTimedOut && firstOutputAt == null) {
            throw ModelException("first_token_timeout", "模型首字超时（${firstTokenTimeoutMs / 1000} 秒）", 504)
        }
        val toolCalls = toolBuffers
            .filter { it.name.isNotBlank() }
            .mapIndexed { index, buffer ->
                ModelToolCall(
                    id = buffer.id.toString().ifBlank { "call_$index" },
                    name = buffer.name.toString(),
                    arguments = buffer.arguments.toString().ifBlank { "{}" },
                )
            }
        if (text.isEmpty() && toolCalls.isEmpty()) {
            throw ModelException("provider_error", "Model returned an empty response", 502)
        }
        val finishedAt = System.currentTimeMillis()
        ModelCallResult(
            text = text.toString(),
            usage = ModelCallUsage(
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                latencyMs = finishedAt - startedAt,
                ttfbMs = firstOutputAt?.let { it - startedAt },
                cachedInputTokens = cachedInputTokens,
            ),
            finishReason = finishReason,
            toolCalls = toolCalls,
        )
    }

    private fun messageJson(message: ModelGatewayMessage, includeImages: Boolean): JsonObject {
        return buildJsonObject {
            put("role", message.role)
            if (!includeImages || message.images.isEmpty()) {
                put("content", message.content)
            } else {
                // OpenAI 兼容接口的多模态格式：文本块在前，图片块随后。
                put(
                    "content",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", message.content)
                            },
                        )
                        message.images.forEach { image ->
                            add(
                                buildJsonObject {
                                    put("type", "image_url")
                                    put(
                                        "image_url",
                                        buildJsonObject {
                                            put("url", "data:${image.mimeType};base64,${image.base64Data}")
                                        },
                                    )
                                },
                            )
                        }
                    },
                )
            }
            message.toolCallId?.let { put("tool_call_id", it) }
            message.name?.let { put("name", it) }
            if (message.toolCalls.isNotEmpty()) {
                put(
                    "tool_calls",
                    buildJsonArray {
                        message.toolCalls.forEach { call ->
                            add(
                                buildJsonObject {
                                    put("id", call.id)
                                    put("type", "function")
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", call.name)
                                            put("arguments", call.arguments)
                                        },
                                    )
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    private fun toolJson(tool: ModelToolDefinition): JsonObject {
        return buildJsonObject {
            put("type", "function")
            put(
                "function",
                buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put(
                        "parameters",
                        runCatching { json.parseToJsonElement(tool.parametersJson) }
                            .getOrElse { buildJsonObject { } },
                    )
                },
            )
        }
    }

    private fun endpoint(baseUrl: String): String = buildChatCompletionsUrl(baseUrl)

    private data class ToolCallBuilder(
        val id: StringBuilder = StringBuilder(),
        val name: StringBuilder = StringBuilder(),
        val arguments: StringBuilder = StringBuilder(),
    )

    private companion object {
        const val MAX_RETRIES = 4
        const val RETRY_BASE_MS = 1_000L
        const val PROBE_TIMEOUT_SECONDS = 15L
        val firstTokenTimeoutMs: Long = System.getenv("MINIBOT_MODEL_FIRST_TOKEN_TIMEOUT_MS")
            ?.toLongOrNull()
            ?.coerceIn(10_000L, 180_000L)
            ?: 45_000L
        val NON_OPENAI_PROVIDERS = setOf(
            "anthropic",
            "claude",
            "gemini",
            "google",
        )
    }
}

internal fun buildChatCompletionsUrl(baseUrl: String): String {
    val normalized = baseUrl.trim().trimEnd('/')
    return when {
        normalized.endsWith("/chat/completions") -> normalized
        Regex("/v\\d+$").containsMatchIn(normalized) -> "$normalized/chat/completions"
        else -> "$normalized/v1/chat/completions"
    }
}
