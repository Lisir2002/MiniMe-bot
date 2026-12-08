package com.minibot.control.session

import com.minibot.control.model.ModelCallRequest
import com.minibot.control.model.ModelException
import com.minibot.control.model.ModelGateway
import com.minibot.control.model.ModelGatewayMessage
import com.minibot.control.model.ModelImage
import com.minibot.control.container.ContainerFileService
import com.minibot.control.model.ModelService
import com.minibot.control.model.ModelToolCall
import com.minibot.control.model.ResolvedModelBinding
import com.minibot.control.tool.ToolCallParser
import com.minibot.control.tool.ToolCallTextParser
import com.minibot.control.tool.ToolCatalog
import com.minibot.control.tool.ToolException
import com.minibot.control.tool.ToolExecutor
import com.minibot.control.tool.ToolResult
import com.minibot.kernel.LoopPolicy
import com.minibot.kernel.TitlePolicy
import com.minibot.kernel.TurnEventTypes
import org.slf4j.LoggerFactory
import com.minibot.kernel.ToolPolicy
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Runs a cloud turn as a model/tool loop and persists every streamed assistant message.
 * Model streaming stays inside this class; container command execution is delegated to
 * [ToolExecutor] so approval and output handling are independent of the model transport.
 */
class RealTurnExecutor(
    private val store: SessionStore,
    private val events: EventStore,
    private val models: ModelService,
    private val gateway: ModelGateway,
    private val tools: ToolExecutor? = null,
    private val containerFiles: ContainerFileService? = null,
    private val maxModelSteps: Int = DEFAULT_MAX_MODEL_STEPS,
    private val memories: com.minibot.control.tool.CloudMemoryService? = null,
) : TurnExecutor {
    private val json = Json { ignoreUnknownKeys = true }
    private val logger = LoggerFactory.getLogger(RealTurnExecutor::class.java)

    override suspend fun execute(turn: TurnRecord, session: SessionRecord) {
        val bindingId = session.modelBindingId
            ?: throw ModelException("binding_unavailable", "This session has no model binding", 409)
        val binding = models.resolve(bindingId, session.profileId)
        val conversation = buildHistory(session, binding.definition.contextWindow).toMutableList()

        var step = 0
        val checkpoint = store.findCheckpoint(turn.id)
        if (checkpoint != null) {
            val payload = runCatching { json.parseToJsonElement(checkpoint.payloadJson).jsonObject }.getOrNull()
            val approvalId = payload?.get("approvalId")?.jsonPrimitive?.contentOrNull
            val savedStep = payload?.get("step")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            val call = payload?.get("call")?.jsonObject?.let { raw ->
                ModelToolCall(
                    id = raw["id"]?.jsonPrimitive?.contentOrNull ?: "",
                    name = raw["name"]?.jsonPrimitive?.contentOrNull ?: "",
                    arguments = raw["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}",
                )
            }
            if (approvalId != null && call != null) {
                val result = executeToolAfterApproval(turn, session, call, approvalId)
                if (result.approvalPending) {
                    throw TurnSuspended(turn.id, result.approvalId ?: approvalId)
                }
                persistToolMessage(turn, session, call, result)
                if (result.errorCode == "approval_expired") {
                    throw ModelException(
                        "approval_expired",
                        "审批等待超时，这条命令没有执行。需要继续时请重新发送请求。",
                        409,
                    )
                }
                conversation.clear()
                conversation.addAll(buildHistory(session, binding.definition.contextWindow))
                store.deleteCheckpoint(turn.id)
                step = savedStep
            }
        }

        // limit <= 0 时不设上限，和本地容器的循环保持一致；正数仅用于运维兜底。
        while (LoopPolicy.shouldContinue(step, maxModelSteps)) {
            // 用户点停止后立刻退出，不再发起下一次模型调用或工具执行。
            currentCoroutineContext().ensureActive()
            step++
            val messageId = UUID.randomUUID().toString()
            store.createMessage(
                sessionId = session.id,
                turnId = turn.id,
                role = "assistant",
                content = "",
                contentJson = buildJsonObject {
                    put("streamed", true)
                    put("model", binding.definition.model)
                    put("step", step)
                }.toString(),
                messageId = messageId,
            )
            val buffer = MessageStreamBuffer(
                events = events,
                sessionId = session.id,
                turnId = turn.id,
                messageId = messageId,
            )
            val request = ModelCallRequest(
                model = binding.definition.model,
                messages = conversation,
                tools = if (tools != null) ToolCatalog.definitions(session) else emptyList(),
                // 输出上限按上下文预算放大：32K 上下文给 8K，长上下文模型最多给 16K。
                // 默认的 4K 在生成整文件时会中途截断，工具参数只剩半截。
                maxTokens = (binding.definition.contextWindow / 4).coerceIn(4_096, 16_384),
            )
            var result = try {
                gateway.stream(binding = binding, request = request) { delta ->
                    buffer.append(delta)
                }
            } catch (error: Exception) {
                buffer.flush()
                if (buffer.totalText.isNotEmpty()) {
                    store.updateMessageContent(messageId, buffer.totalText.toString())
                }
                val modelError = error as? ModelException
                if (modelError?.code == "auth_failed") {
                    models.markCredentialInvalid(binding.credential.id)
                }
                models.recordCall(
                    sessionId = session.id,
                    turnId = turn.id,
                    bindingId = binding.binding.id,
                    provider = binding.definition.provider,
                    model = binding.definition.model,
                    usage = null,
                    status = "FAILED",
                    errorCode = modelError?.code ?: "provider_error",
                )
                throw error
            }

            // 有些网关会忽略 max_tokens 或按 4K 硬截断。先把已生成内容拼回去，
            // 让模型从中断处续写，最多续三轮；长文件通常一到两轮就能写完。
            var accumulated = result.text
            var continuations = 0
            while (result.finishReason == "length" && result.toolCalls.isEmpty() && continuations < 3) {
                continuations++
                val continued = conversation +
                    ModelGatewayMessage(role = "assistant", content = accumulated) +
                    ModelGatewayMessage(
                        role = "user",
                        content = "上一条输出因长度上限被截断。请从中断处继续，只输出剩余内容，" +
                            "不要重复已输出部分，不要解释，并补上完整的结尾。",
                    )
                val next = gateway.stream(binding = binding, request = request.copy(messages = continued)) { delta ->
                    buffer.append(delta)
                }
                accumulated += next.text
                result = next.copy(text = accumulated)
            }
            buffer.flush()
            // 少数模型会把工具调用写成文本格式；完整闭合的块直接转成标准调用。
            if (result.toolCalls.isEmpty()) {
                val parsed = ToolCallTextParser.parse(result.text)
                if (parsed.calls.isNotEmpty()) {
                    result = result.copy(text = parsed.text, toolCalls = parsed.calls)
                }
            }
            if (result.finishReason == "length") {
                // 输出被上限截断时工具调用参数必然不完整，不能当成正常回复收尾。
                // 之前这里会直接 return，界面留下一段原始 <tool_call> 文本，任务看似完成实际没落盘。
                store.updateMessageContent(messageId, result.text)
                throw ModelException(
                    "output_truncated",
                    "模型输出达到当前上限被截断，文件没有写入。请把大文件拆成多次较小写入后重试。",
                    422,
                )
            }
            store.updateMessageContent(messageId, result.text)
            val usage = result.usage
            store.updateMessageContentJson(
                messageId,
                buildJsonObject {
                    put("streamed", true)
                    put("model", binding.definition.model)
                    put("step", step)
                    put("finishReason", result.finishReason ?: "")
                    put("toolCalls", toolCallsJson(result.toolCalls))
                    // 和事件里的 usage 保持同一份数据：快照铺首屏时也能显示 token 与耗时。
                    put("usage", buildJsonObject {
                        usage.inputTokens?.let { put("inputTokens", it) }
                        usage.outputTokens?.let { put("outputTokens", it) }
                        usage.cachedInputTokens?.let { put("cachedInputTokens", it) }
                        usage.ttfbMs?.let { put("ttfbMs", it) }
                        put("durationMs", usage.latencyMs)
                    })
                }.toString(),
            )
            // 用量随消息一起下发：App 端的气泡统计（输入/输出/生成速度/耗时）与本地会话同口径，
            // 都按这一轮所有步骤求和，缺了这段云端就只能显示正文。
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = messageId,
                type = "message.completed",
                payloadJson = buildJsonObject {
                    put("messageId", messageId)
                    put("role", "assistant")
                    put("content", result.text)
                    put("finishReason", result.finishReason ?: "")
                    put("toolCalls", toolCallsJson(result.toolCalls))
                    put("usage", buildJsonObject {
                        usage.inputTokens?.let { put("inputTokens", it) }
                        usage.outputTokens?.let { put("outputTokens", it) }
                        usage.cachedInputTokens?.let { put("cachedInputTokens", it) }
                        usage.ttfbMs?.let { put("ttfbMs", it) }
                        put("durationMs", usage.latencyMs)
                    })
                }.toString(),
            )
            models.recordCall(
                sessionId = session.id,
                turnId = turn.id,
                bindingId = binding.binding.id,
                provider = binding.definition.provider,
                model = binding.definition.model,
                usage = result.usage,
                status = "COMPLETED",
            )

            conversation += ModelGatewayMessage(
                role = "assistant",
                content = result.text,
                toolCalls = result.toolCalls,
            )
            if (result.toolCalls.isEmpty()) {
                refineTitleOnce(turn, session, binding)
                return
            }
            if (tools == null) {
                throw ModelException("tool_runtime_unavailable", "Tool runtime is not configured", 503)
            }

            // 连续的只读调用合成一批并行跑；写文件和命令按顺序串行，保证先后依赖不被打乱。
            val byId = result.toolCalls.associateBy { it.id }
            val batches = ToolPolicy.batches(result.toolCalls.map { it.id to it.name })
            for (batch in batches) {
                val pairs: List<Pair<ModelToolCall, ToolResult>> = if (batch.size > 1) {
                    coroutineScope {
                        batch.map { callId ->
                            val call = byId.getValue(callId)
                            async { call to executeTool(turn, session, call) }
                        }.awaitAll()
                    }
                } else {
                    val call = byId.getValue(batch.first())
                    listOf(call to executeTool(turn, session, call))
                }
                for ((call, toolResult) in pairs) {
                    if (toolResult.approvalPending) {
                        val approvalId = toolResult.approvalId
                            ?: throw ModelException("approval_state_lost", "Approval id is missing", 500)
                        store.saveCheckpoint(
                            turn.id,
                            session.id,
                            buildJsonObject {
                                put("approvalId", approvalId)
                                put("step", step)
                                put("call", buildJsonObject {
                                    put("id", call.id)
                                    put("name", call.name)
                                    put("arguments", call.arguments)
                                })
                            }.toString(),
                        )
                        throw TurnSuspended(turn.id, approvalId)
                    }
                    val toolContent = persistToolMessage(turn, session, call, toolResult)
                    conversation += ModelGatewayMessage(
                        role = "tool",
                        content = toolContent,
                        toolCallId = call.id,
                        name = call.name,
                    )
                    // 审批超时说明用户没来得及点，不是模型该自己找路绕过；
                    // 继续把 denied 结果喂给模型，它会反复重试最后回一句「回答已提交」。
                    if (toolResult.errorCode == "approval_expired") {
                        throw ModelException(
                            "approval_expired",
                            "审批等待超时，这条命令没有执行。需要继续时请重新发送请求。",
                            409,
                        )
                    }
                }
            }
        }

        throw ModelException(
            "tool_loop_limit",
            "The model exceeded the configured tool step limit ($maxModelSteps)",
            409,
        )
    }

    /**
     * 首轮结束时用同一份提示词精修标题，规则与本地会话完全一致：
     * 只有标题仍等于「首条消息截断」时才改写，用户手动改过名就保留用户的。
     */
    private suspend fun refineTitleOnce(
        turn: TurnRecord,
        session: SessionRecord,
        binding: ResolvedModelBinding,
    ) {
        runCatching {
            val current = store.findSession(session.id) ?: return
            val firstUser = store.latestMessages(session.id, 200)
                .firstOrNull { it.role == "user" && it.content.isNotBlank() }
                ?: return
            if (current.title != TitlePolicy.derive(firstUser.content)) return
            val result = gateway.stream(
                binding = binding,
                request = ModelCallRequest(
                    model = binding.definition.model,
                    messages = listOf(
                        ModelGatewayMessage(
                            role = "user",
                            content = TitlePolicy.instruction + "\n\n" + firstUser.content.take(4000),
                        ),
                    ),
                    tools = emptyList(),
                ),
            ) { }
            val title = TitlePolicy.sanitize(result.text) ?: return
            if (title == current.title) return
            store.updateSessionTitle(session.id, title)
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = TurnEventTypes.SESSION_RENAMED,
                payloadJson = buildJsonObject { put("title", title) }.toString(),
            )
        }.onFailure { error ->
            // 标题只是锦上添花，失败不能把已经跑完的轮次标成失败。
            logger.debug("Title refinement skipped for turn {}", turn.id, error)
        }
    }

    private suspend fun executeTool(
        turn: TurnRecord,
        session: SessionRecord,
        call: ModelToolCall,
    ): ToolResult {
        val executor = tools ?: throw ModelException(
            "tool_runtime_unavailable",
            "Tool runtime is not configured",
            503,
        )
        return try {
            val request = ToolCallParser.parse(call, turn, session)
            executor.execute(turn, session, request)
        } catch (error: ToolException) {
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = buildJsonObject {
                    put("callId", call.id)
                    put("tool", call.name)
                    put("errorCode", error.code)
                    put("message", error.message ?: "Tool request rejected")
                }.toString(),
            )
            ToolResult(
                callId = call.id,
                exitCode = null,
                durationMs = 0,
                stdoutPreview = "",
                stderrPreview = "",
                truncated = false,
                outputRef = null,
                errorCode = error.code,
            )
        }
    }

    private suspend fun executeToolAfterApproval(
        turn: TurnRecord,
        session: SessionRecord,
        call: ModelToolCall,
        approvalId: String,
    ): ToolResult {
        val executor = tools ?: throw ModelException(
            "tool_runtime_unavailable",
            "Tool runtime is not configured",
            503,
        )
        return try {
            val request = ToolCallParser.parse(call, turn, session)
            executor.executeAfterApproval(turn, session, request, approvalId)
        } catch (error: ToolException) {
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = buildJsonObject {
                    put("callId", call.id)
                    put("tool", call.name)
                    put("errorCode", error.code)
                    put("message", error.message ?: "Tool request rejected")
                }.toString(),
            )
            ToolResult(
                callId = call.id,
                exitCode = null,
                durationMs = 0,
                stdoutPreview = "",
                stderrPreview = "",
                truncated = false,
                outputRef = null,
                errorCode = error.code,
            )
        }
    }

    private suspend fun persistToolMessage(
        turn: TurnRecord,
        session: SessionRecord,
        call: ModelToolCall,
        toolResult: ToolResult,
    ): String {
        val toolContent = toolResultContent(toolResult)
        val toolMessageId = UUID.randomUUID().toString()
        store.createMessage(
            sessionId = session.id,
            turnId = turn.id,
            role = "tool",
            content = toolContent,
            contentJson = buildJsonObject {
                put("toolCallId", call.id)
                put("name", call.name)
                put("exitCode", toolResult.exitCode ?: -1)
                put("timedOut", toolResult.timedOut)
                put("denied", toolResult.denied)
                put("errorCode", toolResult.errorCode ?: "")
                put("outputRef", toolResult.outputRef ?: "")
            }.toString(),
            messageId = toolMessageId,
        )
        events.append(
            sessionId = session.id,
            turnId = turn.id,
            messageId = toolMessageId,
            type = "message.completed",
            payloadJson = buildJsonObject {
                put("messageId", toolMessageId)
                put("role", "tool")
                put("toolCallId", call.id)
                put("name", call.name)
                put("content", toolContent)
            }.toString(),
        )
        return toolContent
    }

    private fun toolResultContent(result: ToolResult): String {
        return buildJsonObject {
            put("callId", result.callId)
            put("exitCode", result.exitCode ?: -1)
            put("durationMs", result.durationMs)
            put("timedOut", result.timedOut)
            put("denied", result.denied)
            put("errorCode", result.errorCode ?: "")
            put("outputRef", result.outputRef ?: "")
            put("stdout", result.stdoutPreview.take(24_576))
            put("stderr", result.stderrPreview.take(8_192))
            put("truncated", result.truncated)
        }.toString()
    }

    private fun toolCallsJson(calls: List<ModelToolCall>) = buildJsonArray {
        calls.forEach { call ->
            add(
                buildJsonObject {
                    put("id", call.id)
                    put("name", call.name)
                    put("arguments", call.arguments)
                },
            )
        }
    }

    private fun buildHistory(session: SessionRecord, contextWindow: Int): List<ModelGatewayMessage> {
        val budget = (contextWindow * 3).coerceIn(4_000, 240_000)
        val candidates = store.latestMessages(session.id, 200)
            .filter { it.role in setOf("system", "user", "assistant", "tool") }
            .filter {
                it.content.isNotBlank() || it.hasToolCalls() || it.role == "tool" || it.hasAttachments()
            }
            .map { it.toGatewayMessage(session) }
        val selected = mutableListOf<ModelGatewayMessage>()
        var used = 0
        for (message in candidates.asReversed()) {
            val size = message.content.length + message.toolCalls.sumOf { it.arguments.length } + 16
            if (selected.isNotEmpty() && used + size > budget) break
            selected += message
            used += size
        }
        val history = selected.asReversed()
        val memoryBlock = memories?.systemBlock(session).orEmpty()
        val systemBlock = buildString {
            append(CloudPromptService.systemPrompt(session))
            if (memoryBlock.isNotBlank()) append("\n\n").append(memoryBlock)
        }
        return listOf(ModelGatewayMessage(role = "system", content = systemBlock)) + history
    }

    private fun MessageRecord.toGatewayMessage(session: SessionRecord): ModelGatewayMessage {
        val meta = runCatching { json.parseToJsonElement(contentJson).jsonObject }.getOrNull()
        val calls = meta?.get("toolCalls")?.jsonArray?.map { raw ->
            val item = raw.jsonObject
            ModelToolCall(
                id = item["id"]?.jsonPrimitive?.contentOrNull ?: "",
                name = item["name"]?.jsonPrimitive?.contentOrNull ?: "",
                arguments = item["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}",
            )
        }.orEmpty()
        val toolCallId = meta?.get("toolCallId")?.jsonPrimitive?.contentOrNull
        val toolName = meta?.get("name")?.jsonPrimitive?.contentOrNull
        val attachments = meta?.get("attachments")?.jsonArray?.mapNotNull { raw ->
            val item = runCatching { raw.jsonObject }.getOrNull() ?: return@mapNotNull null
            TurnAttachment(
                name = item["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                path = item["path"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                mimeType = item["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                sizeBytes = item["sizeBytes"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0,
                isImage = item["isImage"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true,
            )
        }.orEmpty()
        return ModelGatewayMessage(
            role = role,
            content = attachAttachmentText(content, attachments, session),
            toolCallId = toolCallId,
            name = toolName,
            toolCalls = calls,
            images = loadAttachmentImages(session, attachments),
        )
    }

    /** 附件清单写进模型看得到的用户文本里，和本地容器追加的格式一致。 */
    private fun attachAttachmentText(
        content: String,
        attachments: List<TurnAttachment>,
        session: SessionRecord,
    ): String {
        if (attachments.isEmpty()) return content
        val workspaceRoot = session.workspacePath?.trimEnd('/')?.ifBlank { null } ?: "/workspace"
        val block = buildString {
            append("附件：")
            attachments.forEach { attachment ->
                append("\n- ")
                append(attachment.name.ifBlank { attachment.path.substringAfterLast('/') })
                append("：")
                append("$workspaceRoot/")
                append(attachment.path.trimStart('/'))
            }
        }
        return if (content.isBlank()) block else content.trimEnd() + "\n\n" + block
    }

    /** 图片附件按工作区里的落盘文件读回，转成内联 data URL 交给模型。 */
    private fun loadAttachmentImages(
        session: SessionRecord,
        attachments: List<TurnAttachment>,
    ): List<ModelImage> {
        val files = containerFiles ?: return emptyList()
        val workspaceId = session.workspaceId ?: return emptyList()
        return attachments.filter { it.isImage }.mapNotNull { attachment ->
            if (attachment.path.isBlank()) return@mapNotNull null
            runCatching {
                val bytes = files.readBinary(session.profileId, workspaceId, attachment.path)
                val mime = attachment.mimeType.ifBlank { "image/jpeg" }
                ModelImage(mimeType = mime, base64Data = java.util.Base64.getEncoder().encodeToString(bytes))
            }.getOrNull()
        }
    }

    private fun MessageRecord.hasAttachments(): Boolean {
        val meta = runCatching { json.parseToJsonElement(contentJson).jsonObject }.getOrNull()
        return meta?.get("attachments")?.jsonArray?.isNotEmpty() == true
    }

    private fun MessageRecord.hasToolCalls(): Boolean {
        val meta = runCatching { json.parseToJsonElement(contentJson).jsonObject }.getOrNull()
        return meta?.get("toolCalls")?.jsonArray?.isNotEmpty() == true
    }

    private companion object {
        const val DEFAULT_MAX_MODEL_STEPS = 200
    }
}

private class MessageStreamBuffer(
    private val events: EventStore,
    private val sessionId: String,
    private val turnId: String,
    private val messageId: String,
) {
    val totalText = StringBuilder()
    private val pending = StringBuilder()
    private var lastFlushAt = System.currentTimeMillis()

    suspend fun append(delta: String) {
        totalText.append(delta)
        pending.append(delta)
        val now = System.currentTimeMillis()
        if (pending.length >= 200 || now - lastFlushAt >= 50) {
            flush()
        }
    }

    suspend fun flush() {
        if (pending.isEmpty()) {
            lastFlushAt = System.currentTimeMillis()
            return
        }
        val delta = pending.toString()
        pending.clear()
        events.append(
            sessionId = sessionId,
            turnId = turnId,
            messageId = messageId,
            type = "message.delta",
            payloadJson = buildJsonObject {
                put("messageId", messageId)
                put("delta", delta)
            }.toString(),
        )
        lastFlushAt = System.currentTimeMillis()
    }
}
