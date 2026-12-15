package com.minibot.control.session

import com.minibot.control.container.ImageTextService
import com.minibot.control.model.ModelCallRequest
import com.minibot.control.model.ModelCallResult
import com.minibot.control.model.ModelCapabilities
import com.minibot.control.model.ModelException
import com.minibot.control.model.ModelGateway
import com.minibot.control.model.ModelGatewayMessage
import com.minibot.control.model.ModelImage
import com.minibot.control.container.ContainerFileService
import com.minibot.control.model.ModelService
import com.minibot.control.model.ModelToolCall
import com.minibot.control.model.ModelToolDefinition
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
import kotlinx.coroutines.delay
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
    private val imageText: ImageTextService? = null,
    private val maxModelSteps: Int = DEFAULT_MAX_MODEL_STEPS,
    private val memories: com.minibot.control.tool.CloudMemoryService? = null,
    private val compactor: CloudContextCompactor? = null,
    private val prompts: CloudPromptService = CloudPromptService(),
    /** 子代理定义目录：决定子代理能用哪些工具、以什么身份运行。 */
    private val agentDefinitions: com.minibot.control.subagent.CloudAgentDefinitionService? = null,
    /** 云端插件：用户装的插件工具要出现在模型可见的工具面里。 */
    private val plugins: com.minibot.control.plugin.CloudPluginService? = null,
) : TurnExecutor {
    private val json = Json { ignoreUnknownKeys = true }
    private val logger = LoggerFactory.getLogger(RealTurnExecutor::class.java)

    /**
     * 流式工具参数的进度上报：同一工具每 1.5 秒或每新增 4KB 才写一条事件，
     * 避免逐 delta 刷事件把 events 表写满。
     */
    private fun toolProgress(turn: TurnRecord, session: SessionRecord): suspend (String, String) -> Unit {
        var lastAt = 0L
        var lastTool = ""
        var lastChars = 0
        return { name, args ->
            val now = System.currentTimeMillis()
            val chars = args.length
            val worth = name != lastTool || now - lastAt >= 1_500 || chars - lastChars >= 4_096
            // 参数很短时不值得打扰界面，等真正开始执行即可。
            if (worth && (chars >= 512 || name != lastTool && chars >= 128)) {
                lastAt = now
                lastTool = name
                lastChars = chars
                val path = TOOL_ARG_PATH.find(args)?.groupValues?.getOrNull(1)
                runCatching {
                    events.append(
                        sessionId = session.id,
                        turnId = turn.id,
                        messageId = null,
                        type = "tool.preparing",
                        payloadJson = buildJsonObject {
                            put("tool", name)
                            put("chars", chars)
                            if (!path.isNullOrBlank()) put("path", path)
                        }.toString(),
                    )
                }
            }
        }
    }

    override suspend fun execute(turn: TurnRecord, session: SessionRecord) {
        val bindingId = session.modelBindingId
            ?: throw ModelException("binding_unavailable", "This session has no model binding", 409)
        val binding = models.resolve(bindingId, session.profileId)
        val vision = ModelCapabilities.supportsVision(binding.definition)
        // 子代理定义的白名单在这里落到模型可见的工具定义上；执行层还会再挡一次越权调用。
        val agentDefinition = agentDefinitions?.definitionOf(session)
        val allowedTools = agentDefinition?.filterTools(ToolCatalog.specNames())?.toSet()
        val pluginTools = plugins?.let { service ->
            runCatching { service.definitions(session.profileId) }
                .onFailure { logger.warn("读取插件工具定义失败 profile={}", session.profileId, it) }
                .getOrDefault(emptyList())
        }.orEmpty()
        val toolDefinitions = if (tools != null) {
            ToolCatalog.definitions(session, allowedTools, pluginTools)
        } else {
            emptyList()
        }
        val conversation = buildHistory(session, binding.definition.contextWindow, vision).toMutableList()

        if (isCompressCommand(session)) {
            executeManualCompaction(turn, session, binding, vision, toolDefinitions)
            return
        }

        var step = 0
        var lastInputTokens = 0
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
                conversation.clear()
                conversation.addAll(buildHistory(session, binding.definition.contextWindow, vision))
                store.deleteCheckpoint(turn.id)
                step = savedStep
            }
        }

        // limit <= 0 时不设上限，和本地容器的循环保持一致；正数仅用于运维兜底。
        var compactionAttemptFailed = false
        val requestBudget = TurnContextBudget.tokenBudget(binding.definition.contextWindow)
        // 系统提示要扫技能、记忆与规则文件，一轮只构建一次：每步重建既慢又会让
        // 前缀在拼装顺序上抖动，白白打断模型的 KV 缓存。
        val systemPromptText = systemBlock(session, vision)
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
            // 自动压缩只在"这次请求确实会超预算"时才做，且一轮内失败不再重试：
            // 摘要本身是一次完整模型调用，它挡在首字之前，失败重试会把几十秒直接压到用户身上。
            val compactorRef = compactor
            if (!compactionAttemptFailed && compactorRef != null &&
                TurnContextBudget.estimateRequest(conversation) >= requestBudget
            ) {
                val compacted = runCatching {
                    compactorRef.compactIfNeeded(
                        session = session,
                        binding = binding,
                        systemPrompt = systemPromptText,
                        tools = toolDefinitions,
                        force = false,
                        currentInputTokens = lastInputTokens,
                        turnId = turn.id,
                    ).compacted
                }.getOrElse { error ->
                    logger.warn("Context compaction failed, continuing with trimmed history: session={}", session.id, error)
                    false
                }
                if (compacted) {
                    conversation.clear()
                    conversation.addAll(buildHistory(session, binding.definition.contextWindow, vision, systemBlockOverride = systemPromptText))
                    lastInputTokens = 0
                } else {
                    compactionAttemptFailed = true
                    // 压缩不可用时按确定性裁剪装上下文，保证这一轮还能发得出去。
                    conversation.clear()
                    conversation.addAll(
                        buildHistory(session, binding.definition.contextWindow, vision, compact = true, systemBlockOverride = systemPromptText),
                    )
                    lastInputTokens = 0
                }
            }
            val request = ModelCallRequest(
                model = binding.definition.model,
                messages = conversation,
                tools = toolDefinitions,
                // 输出上限按上下文预算放大：32K 上下文给 8K，长上下文模型最多给 16K。
                // 默认的 4K 在生成整文件时会中途截断，工具参数只剩半截。
                maxTokens = (binding.definition.contextWindow / 4).coerceIn(4_096, 16_384),
            )
            var overflowRecoveryAttempted = false
            var firstTokenRetryAttempted = false
            // 传输层失败（连不上、连接被掐）时这一步还什么都没执行，重发同一条请求不会产生副作用。
            var transportRetryAttempted = false
            var firstResult: ModelCallResult? = null
            while (firstResult == null) {
                try {
                    firstResult = gateway.stream(
                        binding = binding,
                        request = request.copy(messages = conversation),
                        onDelta = { delta -> buffer.append(delta) },
                        onToolDelta = toolProgress(turn, session),
                    )
                } catch (error: Exception) {
                    val modelError = error as? ModelException
                    // 首字超时通常是上下文预填充过重：先真实压缩一次并重算上下文；
                    // 压缩不了或压缩失败时，退回旧的临时裁剪，保证不再无限“正在思考”。
                    if (modelError?.code == "first_token_timeout" && buffer.totalText.isEmpty() &&
                        !firstTokenRetryAttempted
                    ) {
                        firstTokenRetryAttempted = true
                        logger.warn("Model first token timeout, retrying after compaction: session={}", session.id)
                        val recovered = recoverByCompaction(session, binding, systemPromptText, toolDefinitions, lastInputTokens, turn.id)
                        conversation.clear()
                        conversation.addAll(
                            buildHistory(
                                session,
                                binding.definition.contextWindow,
                                vision,
                                compact = !recovered,
                                systemBlockOverride = systemPromptText,
                            ),
                        )
                        lastInputTokens = 0
                        continue
                    }
                    // 上游明确报上下文超限时，强制压缩一次再重试同一轮；只重试一次，
                    // 避免模型和压缩器互相拉扯把一轮对话无限拖住。
                    if (modelError?.code == "context_too_long" && !overflowRecoveryAttempted) {
                        overflowRecoveryAttempted = true
                        logger.warn("Model context too long, compacting and retrying once: session={}", session.id)
                        val recovered = recoverByCompaction(session, binding, systemPromptText, toolDefinitions, lastInputTokens, turn.id)
                        conversation.clear()
                        conversation.addAll(
                            buildHistory(
                                session,
                                binding.definition.contextWindow,
                                vision,
                                compact = !recovered,
                                systemBlockOverride = systemPromptText,
                            ),
                        )
                        lastInputTokens = 0
                        continue
                    }
                    // 模型服务只是连不上时，把这一步整体再试一次：工具还没执行，重发没有副作用，
                    // 比让整轮对话当场失败、界面停在半路更划算。已经吐出内容的请求不重试，避免重复半截输出。
                    if (modelError != null &&
                        modelError.code in TRANSPORT_ERROR_CODES &&
                        !transportRetryAttempted &&
                        buffer.totalText.isEmpty()
                    ) {
                        transportRetryAttempted = true
                        logger.warn(
                            "Model transport error, retrying the same step once: session={} code={}",
                            session.id,
                            modelError.code,
                        )
                        delay(TRANSPORT_RETRY_DELAY_MS)
                        continue
                    }
                    buffer.flush()
                    if (buffer.totalText.isNotEmpty()) {
                        store.updateMessageContent(messageId, buffer.totalText.toString())
                    }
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
            }
            var result = requireNotNull(firstResult)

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
                val next = gateway.stream(
                    binding = binding,
                    request = request.copy(messages = continued),
                    onDelta = { delta -> buffer.append(delta) },
                    onToolDelta = toolProgress(turn, session),
                )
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
                // 输出被上限截断时工具调用参数必然不完整，不能执行半截调用。
                // 但整轮直接失败会让对话在界面上“断掉、要再发消息才继续”，所以这里先丢弃
                // 不完整调用，再让模型改用分块写入续写；仍截断就带着可见说明正常收尾。
                store.updateMessageContent(messageId, result.text)
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = messageId,
                    type = "output.truncated",
                    payloadJson = buildJsonObject {
                        put("step", step)
                        put("chars", result.text.length)
                        put("droppedToolCalls", result.toolCalls.size)
                    }.toString(),
                )
                var recoveryText = result.text
                var attempts = 0
                while (attempts < 2) {
                    attempts++
                    val retryMessages = conversation +
                        ModelGatewayMessage(role = "assistant", content = recoveryText) +
                        ModelGatewayMessage(role = "user", content = TRUNCATION_RECOVERY_HINT)
                    val next = gateway.stream(
                        binding = binding,
                        request = request.copy(messages = retryMessages),
                        onDelta = { delta -> buffer.append(delta) },
                        onToolDelta = toolProgress(turn, session),
                    )
                    recoveryText += next.text
                    result = next.copy(text = recoveryText)
                    if (next.finishReason != "length") break
                }
                buffer.flush()
                store.updateMessageContent(messageId, result.text)
                if (result.finishReason == "length") {
                    result = result.copy(
                        text = result.text.trimEnd() + "\n\n（本轮输出到达单次上限，已停止写入。要继续请回复“接着写”。）",
                        toolCalls = emptyList(),
                    )
                    store.updateMessageContent(messageId, result.text)
                }
            }
            store.updateMessageContent(messageId, result.text)
            val usage = result.usage
            lastInputTokens = usage.inputTokens ?: 0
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
                    // 审批超时不再让整轮失败：这条命令没执行，把结论交给模型，
                    // 由它跳过这一步、继续完成其余部分，并在收尾时说明哪一步没做。
                    // 同一条命令不会重复弹审批（见 ToolExecutor 的跳过记忆）。
                    if (toolResult.errorCode == "approval_expired") {
                        events.append(
                            sessionId = session.id,
                            turnId = turn.id,
                            messageId = null,
                            type = "turn.step_skipped",
                            payloadJson = buildJsonObject {
                                put("callId", call.id)
                                put("tool", call.name)
                                put("reason", "approval_expired")
                            }.toString(),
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
                onDelta = { },
            )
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
        // 记下这次改了哪个文件：子代理完成通知要靠它告诉父会话「动了哪些文件」。
        if (!toolResult.denied && (toolResult.exitCode == null || toolResult.exitCode == 0)) {
            val canonical = com.minibot.control.tool.CloudToolNames.canonical(call.name)
            if (canonical == ToolPolicy.FS_WRITE || canonical == ToolPolicy.FS_EDIT) {
                val path = runCatching {
                    json.parseToJsonElement(call.arguments).jsonObject["path"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (!path.isNullOrBlank()) {
                    events.append(
                        sessionId = session.id,
                        turnId = turn.id,
                        messageId = toolMessageId,
                        type = "tool.file_changed",
                        payloadJson = buildJsonObject { put("path", path) }.toString(),
                    )
                }
            }
        }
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
            when (result.errorCode) {
                "approval_expired" -> put(
                    "hint",
                    "用户没有在规定时间内确认，这条命令没有执行。不要重复请求同一条命令，" +
                        "继续完成剩下能做的部分，并在最终回复里明确列出这一步被跳过。",
                )
                "approval_skipped_after_timeout" -> put(
                    "hint",
                    "这条命令本轮已因超时跳过，不要再请求确认。" +
                        "继续完成其余部分，并在最终回复里说明它没有执行。",
                )
            }
            put("callId", result.callId)
            put("exitCode", result.exitCode ?: -1)
            put("durationMs", result.durationMs)
            put("timedOut", result.timedOut)
            put("denied", result.denied)
            put("errorCode", result.errorCode ?: "")
            put("status", if (result.errorCode == null && !result.denied) "success" else "error")
            put("outputRef", result.outputRef ?: "")
            result.data?.let { data ->
                runCatching { json.parseToJsonElement(data) }.getOrNull()
                    ?.let { put("data", it) }
            }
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

    private fun recordFailedCall(
        binding: ResolvedModelBinding,
        session: SessionRecord,
        turn: TurnRecord,
        error: Exception,
    ) {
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
    }

    private suspend fun isCompressCommand(session: SessionRecord): Boolean {
        return store.latestMessages(session.id, 5)
            .lastOrNull { it.role == "user" }
            ?.content
            ?.trim() == "/compress"
    }

    /** `/compress` 是控制指令，不进入模型上下文，也不产生助手回复；只回一条轻量系统提示。 */
    private suspend fun executeManualCompaction(
        turn: TurnRecord,
        session: SessionRecord,
        binding: ResolvedModelBinding,
        vision: Boolean,
        tools: List<ModelToolDefinition>,
    ) {
        val result = compactor?.compactIfNeeded(
            session = session,
            binding = binding,
            systemPrompt = systemBlock(session, vision),
            tools = tools,
            force = true,
            currentInputTokens = 0,
            turnId = turn.id,
        )
        val notice = when {
            result == null -> "云端上下文压缩未启用"
            result.compacted -> "上下文已压缩：${result.tokensBefore} → ${result.tokensAfter} tokens"
            else -> "上下文无需压缩：${result.skippedReason ?: "没有可压缩的历史"}"
        }
        events.append(
            sessionId = session.id,
            turnId = turn.id,
            messageId = null,
            type = "message.completed",
            payloadJson = buildJsonObject {
                put("role", "user")
                put("content", SYSTEM_NOTICE_PREFIX + "\n" + notice)
            }.toString(),
        )
    }

    private suspend fun systemBlock(session: SessionRecord, vision: Boolean): String =
        prompts.systemPrompt(session, vision)

    /** 恢复路径上的强制压缩：失败只记日志，不把整轮对话拖垮。 */
    private suspend fun recoverByCompaction(
        session: SessionRecord,
        binding: ResolvedModelBinding,
        systemPrompt: String,
        tools: List<ModelToolDefinition>,
        currentInputTokens: Int,
        turnId: String,
    ): Boolean = runCatching {
        compactor?.compactIfNeeded(
            session = session,
            binding = binding,
            systemPrompt = systemPrompt,
            tools = tools,
            force = true,
            currentInputTokens = currentInputTokens,
            turnId = turnId,
        )?.compacted == true
    }.getOrElse { error ->
        logger.warn("Forced compaction failed: session={}", session.id, error)
        false
    }

    private suspend fun buildHistory(
        session: SessionRecord,
        contextWindow: Int,
        vision: Boolean,
        compact: Boolean = false,
        systemBlockOverride: String? = null,
    ): List<ModelGatewayMessage> {
        // 上下文预算按 token 估算，不能再用字符数直接乘系数：
        // 中文接近 1 字 1 token，混排时按 4 字符 1 token，旧实现会把 32K 模型塞进 58K token。
        val tokenBudget = TurnContextBudget.tokenBudget(contextWindow)
            .let { if (compact) minOf(it, COMPACT_CONTEXT_TOKENS) else it }
        val systemBlock = systemBlockOverride ?: systemBlock(session, vision)
        val compaction = store.latestCompaction(session.id)
        val summaryMessages = compaction?.let {
            listOf(
                ModelGatewayMessage(role = "user", content = CONTEXT_COMPACTION_MARKER),
                ModelGatewayMessage(role = "assistant", content = it.summary),
            )
        }.orEmpty()
        val summaryTokens = summaryMessages.sumOf { estimateTokens(it.content) + 12 }
        val historyBudget = (tokenBudget - estimateTokens(systemBlock) - summaryTokens).coerceAtLeast(2_000)
        val records = store.allMessages(session.id)
            .filter { compaction == null || it.seq > compaction.coversSeq }
        val candidates = mutableListOf<ModelGatewayMessage>()
        for (record in records) {
            if (record.role !in setOf("system", "user", "assistant", "tool")) continue
            if (record.role == "user" && record.content.trim() == "/compress") continue
            if (record.content.isBlank() && !record.hasToolCalls() && record.role != "tool" && !record.hasAttachments()) continue
            candidates += record.toGatewayMessage(session, vision)
        }
        val selected = mutableListOf<ModelGatewayMessage>()
        var used = 0
        var toolMessages = 0
        for (message in candidates.asReversed()) {
            var candidate = message
            // 旧工具输出会长期占满上下文：最近 4 条保留原文，更早的只留头尾，
            // 让模型仍能看到执行结论，又不为几十轮前的日志反复做预填充。
            if (candidate.role == "tool" && toolMessages >= TurnContextBudget.KEEP_FULL_TOOL_MESSAGES) {
                candidate = candidate.copy(content = TurnContextBudget.compactToolContent(candidate.content))
            }
            val size = estimateTokens(candidate.content) +
                candidate.toolCalls.sumOf { estimateTokens(it.arguments) } + 16
            if (selected.isNotEmpty() && used + size > historyBudget) break
            selected += candidate
            used += size
            if (candidate.role == "tool") toolMessages++
        }
        // 小窗口模型不压缩，只能靠这里丢旧消息：切点落在工具调用中间会让请求缺 tool 响应，
        // 上游直接 400，所以把最旧那一批残缺的调用整段丢掉。
        // selected 是逆序（最新在前），被裁掉的一侧在末尾。
        while (selected.isNotEmpty()) {
            val last = selected.last()
            if (last.role == "tool") {
                selected.removeAt(selected.lastIndex)
                continue
            }
            if (last.toolCalls.isEmpty()) break
            val needed = last.toolCalls.map { it.id }.toSet()
            val seen = mutableSetOf<String>()
            var index = selected.lastIndex - 1
            while (index >= 0 && selected[index].role == "tool") {
                selected[index].toolCallId?.let { seen += it }
                index--
            }
            if (!seen.containsAll(needed)) {
                // 结果被裁掉了，这条助手消息留下就是残缺的 tool_calls，一起丢掉。
                selected.removeAt(selected.lastIndex)
                continue
            }
            break
        }
        val history = selected.asReversed()
        logger.info(
            "Model context prepared: session={} messages={} estimatedTokens={} budget={} summary={} vision={} compact={}",
            session.id,
            history.size + summaryMessages.size,
            used + summaryTokens,
            tokenBudget,
            compaction != null,
            vision,
            compact,
        )
        return listOf(ModelGatewayMessage(role = "system", content = systemBlock)) +
            summaryMessages + history
    }

    private suspend fun MessageRecord.toGatewayMessage(
        session: SessionRecord,
        vision: Boolean,
    ): ModelGatewayMessage {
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
            content = attachAttachmentText(content, attachments, session, vision),
            toolCallId = toolCallId,
            name = toolName,
            toolCalls = calls,
            images = loadAttachmentImages(session, attachments, vision),
        )
    }

    /** 附件清单写进模型看得到的用户文本里，和本地容器追加的格式一致。 */
    private suspend fun attachAttachmentText(
        content: String,
        attachments: List<TurnAttachment>,
        session: SessionRecord,
        vision: Boolean,
    ): String {
        if (attachments.isEmpty()) return content
        val workspaceRoot = session.workspacePath?.trimEnd('/')?.ifBlank { null } ?: "/workspace"
        val block = StringBuilder()
        block.append("附件：")
        attachments.forEach { attachment ->
            block.append("\n- ")
            block.append(attachment.name.ifBlank { attachment.path.substringAfterLast('/') })
            block.append("：")
            block.append("$workspaceRoot/")
            block.append(attachment.path.trimStart('/'))
            if (!vision && attachment.isImage) {
                val result = imageText?.extract(
                    profileId = session.profileId,
                    workspaceId = session.workspaceId.orEmpty(),
                    path = attachment.path,
                    sizeBytes = attachment.sizeBytes,
                )
                block.append("\n  图片文字：")
                if (result?.status == "ok" && !result.text.isBlank()) {
                    block.append(result.text.take(MAX_IMAGE_TEXT_IN_PROMPT))
                } else {
                    block.append("（").append(result?.message ?: "未识别到文字").append("）")
                }
            }
        }
        if (!vision && attachments.any { it.isImage }) {
            block.append("\n\n当前模型不具备视觉输入能力，图片已由云端转成上面的文字。")
            block.append("不要为了看图在容器里安装 OCR、下载模型或修改系统；需要更多细节时调用 viewImage 工具。")
        }
        return if (content.isBlank()) block.toString() else content.trimEnd() + "\n\n" + block
    }

    /** 图片附件按工作区里的落盘文件读回，转成内联 data URL 交给模型；非视觉模型不发送图片块。 */
    private fun loadAttachmentImages(
        session: SessionRecord,
        attachments: List<TurnAttachment>,
        vision: Boolean,
    ): List<ModelImage> {
        if (!vision) return emptyList()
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

    /** token 估算与裁剪统一走 [TurnContextBudget]，保证压缩判断与真实请求同一口径。 */
    private fun estimateTokens(text: String): Int = TurnContextBudget.estimate(text)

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
        const val MAX_IMAGE_TEXT_IN_PROMPT = 6_000
        const val COMPACT_CONTEXT_TOKENS = 14_000
        const val CONTEXT_COMPACTION_MARKER = "What did we do so far?"
        const val SYSTEM_NOTICE_PREFIX = "[系统通知 - 非用户输入]"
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

/**
 * 输出被单次上限截断后注入的恢复指令。模型往往一次性写超大文件，
 * 明确要求分块并说明可用工具，才能在不重新发起一轮对话的前提下继续。
 */
/**
 * 工具参数在流式生成阶段可能长达几十 KB（典型是 writeFile 的整份文件内容），
 * 这期间界面只能显示"正在思考"。这里把已生成进度节流上报，让 App 能显示"正在准备写入 xxx"。
 */
private val TOOL_ARG_PATH = Regex("\"path\"\\s*:\\s*\"([^\"]{1,240})\"")

private const val TRUNCATION_RECOVERY_HINT =
    "上一条输出触发了单次输出上限，工具调用参数不完整已被丢弃，文件尚未写入。" +
        "请改用小步写入：先用 writeFile 写入首块（每次不超过 8KB），再用 appendFile 逐块追加剩余内容，" +
        "每块之间先不要输出长段说明。已经写入的部分不要重复。"

/** 传输层故障（连不上、连接中断）才值得整步重试，其余错误重试只会重复失败。 */
private val TRANSPORT_ERROR_CODES = setOf("network_error")

/** 重试前留一点间隔，等运营商或供应商那边的抖动过去。 */
private const val TRANSPORT_RETRY_DELAY_MS = 1_500L
