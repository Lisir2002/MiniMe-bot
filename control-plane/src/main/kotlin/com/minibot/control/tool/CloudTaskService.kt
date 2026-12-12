package com.minibot.control.tool

import com.minibot.control.session.CreateTurnRequest
import com.minibot.control.session.EventStore
import com.minibot.control.session.SessionRecord
import com.minibot.control.session.SessionService
import com.minibot.control.session.SessionStore
import com.minibot.control.session.TurnRecord
import com.minibot.control.session.TurnStatus
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 云端子代理运行时：子代理是一等会话，拥有自己的 turn 队列、模型、工具和审批。
 *
 * `task(create)` 只创建子会话并入队首轮，然后立刻返回；子代理由 TurnScheduler
 * 独立执行。子代理结束时由 [onTurnFinished] 写回状态并给父会话投递一条结果轮次。
 */
class CloudTaskService(
    private val store: SessionStore,
    private val events: EventStore,
    /** 子代理定义目录：派发时按名字取定义，决定人格、工具面与模型。 */
    private val agents: com.minibot.control.subagent.CloudAgentDefinitionService? = null,
    /** 模型目录：定义里写死的模型名需要映射到本 profile 的模型绑定。 */
    private val models: com.minibot.control.model.ModelService? = null,
) {
    private val logger = org.slf4j.LoggerFactory.getLogger(CloudTaskService::class.java)
    private var sessions: SessionService? = null

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    /** 父会话 -> 待送达的子代理通知；合并后一次唤醒，避免每个子代理各起一轮模型。 */
    private val pendingNotices = java.util.concurrent.ConcurrentHashMap<String, MutableList<String>>()
    private val flushing = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** SessionService 依赖 TurnScheduler，而 TurnScheduler 又依赖工具执行器，故这里后置注入。 */
    fun attach(sessionService: SessionService) {
        sessions = sessionService
    }

    fun execute(parent: SessionRecord, request: SubagentRequest): String {
        val sessionService = sessions ?: throw ToolException("tool_runtime_unavailable", "subagent runtime is not ready", 503)
        return when (request.action) {
            "create" -> create(parent, request)
            "send" -> send(parent, request, sessionService)
            "read" -> read(parent, request)
            "stop" -> stop(parent, request, sessionService)
            "del" -> delete(parent, request, sessionService)
            "list" -> list(parent)
            else -> throw ToolException("invalid_arguments", "unsupported task action: ${request.action}")
        }
    }

    fun messageParent(child: SessionRecord, message: String): String {
        val sessionService = sessions ?: throw ToolException("tool_runtime_unavailable", "subagent runtime is not ready", 503)
        if (child.subagentDepth == 0) throw ToolException("not_a_subagent", "messageParent 只能由子代理调用")
        if (message.isBlank()) throw ToolException("invalid_arguments", "message is required")
        notifyParent(child, "message", message)
        return "已向父会话发送消息。"
    }

    /** TurnScheduler 每次子代理轮次结束都会回调这里，用于落状态和唤醒父会话。 */
    fun onTurnFinished(session: SessionRecord, turn: TurnRecord, status: TurnStatus) {
        if (session.subagentDepth == 0) return
        val state = when (status) {
            TurnStatus.COMPLETED -> "completed"
            TurnStatus.FAILED -> "failed"
            TurnStatus.CANCELLED, TurnStatus.INTERRUPTED -> "stopped"
            else -> "running"
        }
        runCatching { store.updateSubagentState(session.id, state) }
        if (state == "running") return
        val parent = session.parentSessionId?.let { runCatching { store.findSession(it) }.getOrNull() } ?: return
        val excerpt = lastAssistant(session.id).take(EXCERPT_MAX_CHARS)
        val changedFiles = changedFiles(session.id)
        events.append(
            sessionId = parent.id,
            turnId = null,
            messageId = null,
            type = "subagent.$state",
            payloadJson = buildJsonObject {
                put("id", session.id)
                put("title", session.title)
                put("agent", session.subagentType ?: "")
                put("state", state)
                put("excerpt", excerpt)
                putJsonArray("changedFiles") { changedFiles.forEach { add(it) } }
            }.toString(),
        )
        val text = buildString {
            append(NOTIFICATION_PREFIX)
            append("子代理「").append(session.title).append("」")
            append(if (state == "completed") "已完成" else if (state == "failed") "执行失败" else "已停止")
            append("（id=").append(session.id).append("）。")
            if (changedFiles.isNotEmpty()) {
                append("\n\n改动文件：\n")
                changedFiles.forEach { append("- ").append(it).append("\n") }
            }
            if (excerpt.isNotBlank()) append("\n结果摘要：\n").append(excerpt)
            append("\n\n可用 task(action=\"read\", id=\"").append(session.id).append("\") 读取完整最后输出。")
        }
        enqueueNotice(parent.id, text)
    }

    /**
     * 子代理完成通知先入队，等父会话闲置时合并成一条消息起一轮。
     *
     * 以前每条通知直接 createTurn：三个子代理同时完成就是三条轮次排队、跑三次模型；
     * 父会话正在干活时还会把用户正在看的回合压在后面。合并后只跑一次，且不会插队。
     */
    private fun enqueueNotice(parentSessionId: String, text: String) {
        val queue = pendingNotices.computeIfAbsent(parentSessionId) { mutableListOf() }
        synchronized(queue) { queue.add(text) }
        if (flushing.putIfAbsent(parentSessionId, true) != null) return
        scope.launch {
            try {
                flushNotices(parentSessionId)
            } finally {
                flushing.remove(parentSessionId)
            }
        }
    }

    private suspend fun flushNotices(parentSessionId: String) {
        repeat(MAX_FLUSH_ROUNDS) {
            val queue = pendingNotices[parentSessionId] ?: return
            val batch = synchronized(queue) {
                if (queue.isEmpty()) emptyList() else queue.toList().also { queue.clear() }
            }
            if (batch.isEmpty()) return
            if (isBusy(parentSessionId)) {
                // 父会话还在跑（或排队等审批）：先放回去，过几秒再看，别插队也别开新轮次。
                synchronized(queue) { queue.addAll(0, batch) }
                delay(FLUSH_RETRY_MS)
                return@repeat
            }
            val prefix = if (batch.size == 1) {
                NOTIFICATION_PREFIX
            } else {
                // 一次送达多条时明确说明是合并通知，模型才知道要一起看。
                NOTIFICATION_PREFIX + "（本轮合并 " + batch.size + " 条子代理通知）"
            }
            runCatching {
                sessions?.createTurn(
                    parentSessionId,
                    CreateTurnRequest(
                        clientMessageId = "subagent-result-" + UUID.randomUUID(),
                        content = prefix + "\n\n" + batch.joinToString("\n\n---\n\n"),
                        skipTitleUpdate = true,
                    ),
                )
            }.onFailure { logger.warn("唤醒父会话失败: {}", parentSessionId, it) }
            return
        }
        logger.info("子代理通知等待父会话空闲超时，暂存待下次触发: {}", parentSessionId)
    }

    /** 父会话还有排队、运行或等待审批的轮次时视为忙。 */
    private fun isBusy(sessionId: String): Boolean = runCatching {
        store.listTurns(sessionId).any {
            it.status == TurnStatus.QUEUED ||
                it.status == TurnStatus.RUNNING ||
                it.status == TurnStatus.WAITING_APPROVAL ||
                it.status == TurnStatus.WAITING_RUNTIME
        }
    }.getOrDefault(false)

    /**
     * 子代理这次改过哪些文件：读它的事件流里 `tool.file_changed`（由回合执行器在写成功后追加）。
     * 只取最近一段，长会话不必全量扫。
     */
    private fun changedFiles(sessionId: String): List<String> = runCatching {
        val items = store.listEvents(sessionId, 0, EVENT_SCAN_LIMIT)
        items.asReversed().asSequence()
            .filter { it.type == "tool.file_changed" }
            .mapNotNull { event ->
                runCatching {
                    json.parseToJsonElement(event.payloadJson).jsonObject["path"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
            }
            .filter { it.isNotBlank() }
            .distinct()
            .take(MAX_CHANGED_FILES)
            .toList()
            .reversed()
    }.getOrDefault(emptyList())

    /**
     * 定义里写死的模型名映射到本 profile 的模型绑定：只有名字能对上（忽略大小写）才算命中。
     * 跨端 provider 标识不同，所以不按 provider 匹配——对不上就继承父会话，避免派发时直接失败。
     */
    private fun bindingFor(
        parent: SessionRecord,
        definition: com.minibot.control.subagent.CloudAgentDefinition?,
    ): String? {
        val wanted = definition?.model?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val service = models ?: return null
        return runCatching {
            val byId = service.listDefinitions().associateBy { it.id }
            service.listBindings(parent.profileId).firstOrNull { binding ->
                byId[binding.modelDefinitionId]?.model.equals(wanted, ignoreCase = true)
            }?.id
        }.onFailure {
            logger.warn("解析子代理定义模型失败: agent={}, model={}", definition.name, wanted, it)
        }.getOrNull()
    }

    private fun create(parent: SessionRecord, request: SubagentRequest): String {
        if (parent.subagentDepth != 0) throw ToolException("nested_subagent", "子代理不能再次创建子代理", 409)
        val service = sessions ?: throw ToolException("tool_runtime_unavailable", "subagent runtime is not ready", 503)
        val inputs = if (request.tasks.isNotEmpty()) request.tasks else listOf(
            SubagentTaskInput(
                prompt = request.prompt,
                description = request.description,
                agent = request.agent,
                tier = request.tier,
            ),
        )
        if (inputs.isEmpty() || inputs.any { it.prompt.isBlank() }) {
            throw ToolException("invalid_arguments", "prompt 或 tasks 不能为空")
        }
        if (inputs.size > MAX_BATCH) throw ToolException("invalid_arguments", "单次最多创建 $MAX_BATCH 个子代理")
        // 名字写错就当场报错，别让调用方以为派出了一个定制代理、实际拿到的却是通用副本。
        val definitions = inputs.map { input ->
            val raw = input.agent?.trim()?.takeIf { it.isNotBlank() } ?: return@map null
            agents?.find(parent.profileId, parent.workspaceId, raw)
                ?: throw ToolException(
                    "unknown_agent",
                    "找不到子代理定义「$raw」；可用：" +
                        (agents?.list(parent.profileId, parent.workspaceId)?.joinToString("、") { it.name }
                            ?: "（未加载子代理目录）"),
                    404,
                )
        }
        val created = mutableListOf<SessionRecord>()
        try {
            inputs.forEachIndexed { index, input ->
                val title = input.description.trim().ifBlank { input.prompt.lineSequence().firstOrNull()?.trim().orEmpty() }
                    .replace(Regex("\\s+"), " ").take(30).ifBlank { "子代理任务" }
                val definition = definitions[index]
                val binding = bindingFor(parent, definition) ?: parent.modelBindingId
                val child = service.createSubagentSession(
                    parentSessionId = parent.id,
                    title = title,
                    modelBindingId = binding,
                    subagentType = definition?.name ?: input.agent?.trim()?.takeIf { it.isNotBlank() },
                )
                created += child
                service.createTurn(
                    child.id,
                    CreateTurnRequest(
                        clientMessageId = "subagent-initial-${child.id}",
                        content = input.prompt,
                        skipTitleUpdate = true,
                    ),
                )
            }
        } catch (error: Exception) {
            created.forEach { runCatching { service.deleteSession(it.id) } }
            throw if (error is ToolException) error else ToolException("subagent_create_failed", error.message ?: "创建子代理失败", 500)
        }
        val pinned = definitions.filterNotNull().firstOrNull { !it.model.isNullOrBlank() }
        val tierWarning = when {
            pinned != null && inputs.any { it.tier != null } ->
                "子代理定义「${pinned.name}」已锁定模型 ${pinned.model}，本次按定义执行，tier 参数未生效。"
            inputs.any { it.tier != null } -> "云端暂未配置子代理档位，已继承父会话模型。"
            else -> null
        }
        created.forEach { child ->
            // 派发成功就广播卡片事件，App 不必等子代理跑完才出现卡片。
            events.append(
                sessionId = parent.id,
                turnId = null,
                messageId = null,
                type = "subagent.spawned",
                payloadJson = buildJsonObject {
                    put("id", child.id)
                    put("title", child.title)
                    put("agent", child.subagentType ?: "")
                    put("state", "running")
                }.toString(),
            )
        }
        return buildJsonObject {
            put("count", created.size)
            putJsonArray("subagents") {
                created.forEach { child ->
                    addJsonObject {
                        put("id", child.id)
                        put("title", child.title)
                        child.subagentType?.let { put("agent", it) }
                        put("state", "running")
                        put("model", "inherit")
                        tierWarning?.let { put("warning", it) }
                    }
                }
            }
            val first = created.first()
            put("id", first.id)
            put("title", first.title)
            put("state", "running")
            put("message", if (created.size > 1) {
                "已批量创建 ${created.size} 个子代理并开始执行，任务完成后会收到通知。"
            } else {
                "子代理已创建并开始执行，任务完成后会收到通知。可用 task(action=\"read\", id=...) 读取输出。"
            })
        }.toString()
    }

    private fun send(parent: SessionRecord, request: SubagentRequest, service: SessionService): String {
        val child = requireChild(parent, request.id)
        if (request.message.isBlank()) throw ToolException("invalid_arguments", "message is required")
        // 已完成/已停止的子代理收到新指令后会重新排队，状态必须立刻回到 running，
        // 否则并发名额与 UI 卡片会继续显示旧终态。
        store.updateSubagentState(child.id, "running")
        service.createTurn(
            child.id,
            CreateTurnRequest(
                clientMessageId = "subagent-message-${child.id}-${UUID.randomUUID()}",
                content = request.message,
                skipTitleUpdate = true,
            ),
        )
        events.append(
            sessionId = parent.id,
            turnId = null,
            messageId = null,
            type = "subagent.state",
            payloadJson = buildJsonObject {
                put("id", child.id)
                put("title", child.title)
                put("agent", child.subagentType ?: "")
                put("state", "running")
            }.toString(),
        )
        return buildJsonObject {
            put("id", child.id)
            put("state", "delivered")
            put("message", "消息已发送；子代理运行中会在当前轮结束后处理，空闲时会重新启动。")
        }.toString()
    }

    private fun read(parent: SessionRecord, request: SubagentRequest): String {
        val child = requireChild(parent, request.id)
        val output = lastAssistant(child.id)
        return buildJsonObject {
            put("id", child.id)
            put("title", child.title)
            put("state", child.subagentState ?: "completed")
            put("lastOutput", output.ifBlank { "（子代理尚未回复）" })
        }.toString()
    }

    private fun stop(parent: SessionRecord, request: SubagentRequest, service: SessionService): String {
        val child = requireChild(parent, request.id)
        val active = store.listTurns(child.id).firstOrNull {
            it.status in setOf(TurnStatus.RUNNING, TurnStatus.WAITING_RUNTIME, TurnStatus.WAITING_APPROVAL)
        }
        if (active != null) service.cancelTurn(child.id, active.id)
        store.updateSubagentState(child.id, "stopped")
        events.append(
            sessionId = parent.id,
            turnId = null,
            messageId = null,
            type = "subagent.stopped",
            payloadJson = buildJsonObject {
                put("id", child.id)
                put("title", child.title)
                put("agent", child.subagentType ?: "")
                put("state", "stopped")
            }.toString(),
        )
        return buildJsonObject {
            put("id", child.id)
            put("state", "stopping")
            put("message", "已请求停止子代理。")
        }.toString()
    }

    private fun delete(parent: SessionRecord, request: SubagentRequest, service: SessionService): String {
        val child = requireChild(parent, request.id)
        service.deleteSession(child.id)
        events.append(
            sessionId = parent.id,
            turnId = null,
            messageId = null,
            type = "subagent.deleted",
            payloadJson = buildJsonObject {
                put("id", child.id)
                put("title", child.title)
            }.toString(),
        )
        return buildJsonObject {
            put("id", child.id)
            put("state", "deleted")
            put("message", "子代理已删除（含其全部消息）。")
        }.toString()
    }

    private fun list(parent: SessionRecord): String {
        val children = store.listSubagentSessions(parent.id)
        return buildJsonObject {
            putJsonArray("subagents") {
                children.forEach { child ->
                    addJsonObject {
                        put("id", child.id)
                        put("title", child.title)
                        child.subagentType?.let { put("agent", it) }
                        put("state", child.subagentState ?: "completed")
                        put("createdAt", child.createdAt)
                    }
                }
            }
            put("count", children.size)
        }.toString()
    }

    private fun requireChild(parent: SessionRecord, rawId: String): SessionRecord {
        if (rawId.isBlank()) throw ToolException("invalid_arguments", "id is required")
        val child = store.findSession(rawId) ?: throw ToolException("session_not_found", "子会话不存在：$rawId")
        if (child.parentSessionId != parent.id) throw ToolException("not_your_subagent", "只能操作当前会话派生的子代理")
        return child
    }

    private fun lastAssistant(sessionId: String): String =
        store.latestMessages(sessionId, 100)
            .lastOrNull { it.role == "assistant" && it.content.isNotBlank() }
            ?.content
            .orEmpty()

    private fun notifyParent(child: SessionRecord, kind: String, message: String) {
        val parentId = child.parentSessionId ?: return
        val parent = store.findSession(parentId) ?: return
        events.append(
            sessionId = parent.id,
            turnId = null,
            messageId = null,
            type = "subagent.message",
            payloadJson = buildJsonObject {
                put("id", child.id)
                put("title", child.title)
                put("kind", kind)
                put("message", message)
            }.toString(),
        )
        runCatching {
            sessions?.createTurn(
                parent.id,
                CreateTurnRequest(
                    clientMessageId = "subagent-message-${child.id}-${UUID.randomUUID()}",
                    content = "${NOTIFICATION_PREFIX}子代理「${child.title}」发来消息：\n\n$message",
                    skipTitleUpdate = true,
                ),
            )
        }
    }

    private companion object {
        const val MAX_BATCH = 5
        const val NOTIFICATION_PREFIX = "[系统通知 - 非用户输入]"

        /** 结果摘要上限：够说清结论，又不至于让每条通知挤占父会话上下文。 */
        const val EXCERPT_MAX_CHARS = 800

        /** 改动文件最多列几个：再多对父代理无意义。 */
        const val MAX_CHANGED_FILES = 8

        /** 扫事件流取改动文件时只看最近这些条。 */
        const val EVENT_SCAN_LIMIT = 400

        /** 父会话忙时多久再看一次，以及最多等多少轮（约 2 分钟）。 */
        const val FLUSH_RETRY_MS = 3_000L
        const val MAX_FLUSH_ROUNDS = 40
    }
}
