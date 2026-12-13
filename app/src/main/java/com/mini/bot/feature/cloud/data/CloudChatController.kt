package com.mini.bot.feature.cloud.data

import android.content.Context
import com.mini.bot.feature.agent.presentation.MessageRole
import com.mini.bot.feature.agent.presentation.AgentAttachment
import com.mini.bot.feature.agent.presentation.AgentUIMessage
import com.mini.bot.feature.agent.presentation.MessageOrigin
import com.mini.bot.feature.agent.presentation.SubAgentCardState
import com.mini.bot.feature.agent.presentation.SubAgentCardStatus
import com.minibot.kernel.TurnEventTypes
import com.minibot.kernel.TurnStates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 云端待审批：一条高风险工具调用正卡在服务端等用户决定。 */
@kotlinx.serialization.Serializable
data class CloudPendingApproval(
    val turnId: String,
    val approvalId: String,
    val command: String,
    val risk: String,
    val toolName: String = "",
    /** 由子代理发起时带上子代理名，卡片上要写清楚是谁在等确认。 */
    val subagentTitle: String = "",
    /** 「始终允许」会记住的前缀；空表示只能单次放行。 */
    val rememberablePatterns: List<String> = emptyList(),
    val rememberDisabledReason: String = "",
)

data class CloudChatState(
    val session: CloudSessionSummary? = null,
    val messages: List<AgentUIMessage> = emptyList(),
    val loading: Boolean = false,
    val connected: Boolean = false,
    val running: Boolean = false,
    /** 服务端给这个会话绑定的模型；新建工作区时可直接复用，避免新会话没有可用模型。 */
    val modelBindingId: String? = null,
    /** 当前云端会话选中的本地提供商；用于顶部模型按钮回显，服务端只保存绑定 ID。 */
    val selectedProviderId: String? = null,
    val pendingApproval: CloudPendingApproval? = null,
    /** 最近一条因超时被跳过的审批；用户可据此一键重试，不用重述需求。 */
    val expiredApproval: CloudPendingApproval? = null,
    val error: String? = null,
    /** 子代理卡片实时状态，和本地 SubAgentCardHost 使用同一模型。 */
    val subAgentCards: Map<String, SubAgentCardState> = emptyMap(),
    /** 子会话摘要，供卡片点击直接打开子会话。 */
    val subagentSessions: Map<String, CloudSessionSummary> = emptyMap(),
    /** 云端会话当前待办；由快照首屏和 todo.updated 事件维护。 */
    val todos: List<CloudTodoItem> = emptyList(),
    /** 云端结构化提问；App 面板复用本地 AskUserQuestionPanel。 */
    val pendingQuestion: CloudPendingQuestion? = null,
    /** 云端计划审查；App 面板复用本地 PlanApprovalPanel。 */
    val pendingPlanApproval: CloudPendingPlan? = null,
    /** 服务端正在整理上下文：压缩是一次完整模型调用，挡在首字之前，界面必须说出来。 */
    val compacting: Boolean = false,
    /** 当前正在执行的工具名（服务端原始名）；后台实时通知据此显示具体动作。 */
    val activeTool: String? = null,
)

/**
 * 云端会话的数据源：把控制面的 Turn/事件流映射成本地聊天页直接可渲染的 [AgentUIMessage]。
 *
 * 会话正文只存在服务端，这里不落库；[open] 时用快照式读法（事件全量回放）重建内容，
 * 之后靠 SSE 增量，断线按 lastSeq 续读。消息的角色、工具参数与服务端事件一一对应，
 * 因此本地那套气泡与工具卡片可以原样复用。
 */
class CloudChatController(
    context: Context,
    private val scope: CoroutineScope,
    private val browserBridge: CloudBrowserBridge? = null,
) {
    private val api = CloudSessionApi(context)
    private val reducer = CloudChatReducer()
    private val cacheStore = CloudChatCacheStore(context)
    private val json = Json { ignoreUnknownKeys = true }

    /** 已重试过的过期审批 id：避免提示条一直挂着。 */
    private var dismissedExpiredApprovalId: String? = null
    private val cacheWriteMutex = Mutex()

    /** 兜底对账：running 卡住时按快照纠偏，不能让界面永远停在「正在生成」。 */
    private var reconcileJob: Job? = null

    /** 最近用过的会话直接放内存，避免切回时还要读盘。 */
    private val memoryCache = object : java.util.LinkedHashMap<String, CloudChatCache>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CloudChatCache>): Boolean =
            size > MAX_MEMORY_SESSIONS
    }

    private val _state = MutableStateFlow(CloudChatState())
    val state: StateFlow<CloudChatState> = _state.asStateFlow()

    private var items: List<CloudChatItem> = emptyList()
    private var lastSeq = 0L
    private var runningTurnId: String? = null
    private var streamJob: Job? = null
    private var persistJob: Job? = null
    private var cacheEndpoint: String = ""
    /** 只有从 seq 0 完整折叠过、或从缓存续读到最新时，才允许写缓存，避免把半截历史固化。 */
    private var fullyLoaded = false

    val isConfigured: Boolean
        get() = api.isConfigured

    /** 打开一个子代理会话；父会话仍留在主列表，卡片点击走这里。 */
    fun openSubagent(id: String) {
        val session = _state.value.subagentSessions[id] ?: return
        open(session)
    }

    /** 停止子代理当前轮次；卡片立刻标记为已停止，具体结果由服务端事件校正。 */
    fun stopSubagent(id: String) {
        val child = _state.value.subagentSessions[id] ?: return
        val parentId = child.parentSessionId ?: return
        scope.launch {
            runCatching { api.stopSubagent(parentId, id) }
                .onSuccess {
                    val card = _state.value.subAgentCards[id]
                    if (card != null) {
                        _state.value = _state.value.copy(
                            subAgentCards = _state.value.subAgentCards + (id to card.copy(
                                status = SubAgentCardStatus.STOPPED,
                                elapsedMs = System.currentTimeMillis() - card.startedAt,
                            )),
                        )
                    }
                }
                .onFailure { _state.value = _state.value.copy(error = it.describe()) }
        }
    }

    fun open(session: CloudSessionSummary) {
        val currentId = _state.value.session?.id
        if (currentId == session.id && streamJob?.isActive == true) return
        // 切走之前先把当前会话的最新投影落盘；写入拿走快照，随后清空状态也不会丢。
        flushCurrentSession()
        streamJob?.cancel()
        persistJob?.cancel()
        val endpoint = api.serverUrl.trimEnd('/')
        cacheEndpoint = endpoint
        items = emptyList()
        lastSeq = 0
        runningTurnId = null
        fullyLoaded = false

        val cached = memoryCache[session.id]
            ?.takeIf { it.endpoint == endpoint && it.version == CACHE_VERSION }
        if (cached != null) {
            restoreCache(cached, session)
        } else {
            _state.value = CloudChatState(session = session, loading = true)
        }

        reconcileJob?.cancel()
        reconcileJob = scope.launch {
            // 事件流断在半路时（手机切网、进程被冻结），本地会一直以为这轮还在跑。
            // 定期拿快照对一次：服务端已经没有活跃轮次就收掉 running，界面不会一直转圈。
            while (isActive) {
                delay(RUNNING_RECONCILE_MS)
                val id = _state.value.session?.id ?: continue
                if (!_state.value.running) continue
                val snapshot = runCatching { api.snapshot(id) }.getOrNull() ?: continue
                if (_state.value.session?.id != id) continue
                // 不推进 lastSeq：事件仍靠流补齐，这里只负责把 running 与服务端对齐。
                applySnapshot(snapshot, advanceSeq = false)
            }
        }

        streamJob = scope.launch {
            // 内存没命中时再读磁盘；读盘期间仍然先显示加载态，避免白屏。
            if (!fullyLoaded) {
                val disk = cacheStore.read(session.id, endpoint)
                if (disk != null && _state.value.session?.id == session.id) {
                    restoreCache(disk, session)
                }
            }
            if (_state.value.session?.id != session.id) return@launch

            val snapshot = runCatching { api.snapshot(session.id) }.getOrNull()
            if (_state.value.session?.id != session.id) return@launch

            if (!fullyLoaded) {
                // 服务端快照只带最近 100 条聚合消息：先拿它铺首屏，随后仍用完整事件回放校正，
                // 这样「看见内容」和「数据完整」不互相取舍。
                if (snapshot != null && items.isEmpty()) {
                    val seeded = snapshotToItems(snapshot)
                    if (seeded.isNotEmpty()) {
                        items = seeded
                        _state.value = _state.value.copy(
                            messages = items.toUiMessages(),
            compacting = items.any { it.kind == CloudChatItem.Kind.Compaction },
                            activeTool = items.runningToolName(),
                            loading = false,
                            running = snapshotHasActiveTurn(snapshot),
                        )
                    }
                }
                val history = runCatching { loadEventsAfter(session.id, 0) }
                if (_state.value.session?.id != session.id) return@launch
                if (history.isSuccess) {
                    rebuildFromEvents(history.getOrThrow())
                    fullyLoaded = true
            loadSubagents(session)
                    loadPendingBrowserRequests(session)
                    _state.value = _state.value.copy(messages = items.toUiMessages(),
            compacting = items.any { it.kind == CloudChatItem.Kind.Compaction },
            activeTool = items.runningToolName(), loading = false)
                } else {
                    _state.value = _state.value.copy(
                        loading = false,
                        error = history.exceptionOrNull()?.describe(),
                    )
                }
            } else if (snapshot != null) {
                if (snapshot.lastSeq < lastSeq) {
                    // 服务端 seq 回退只可能是会话被重建；缓存立即作废，重新完整回放。
                    val history = runCatching { loadEventsAfter(session.id, 0) }
                    if (_state.value.session?.id != session.id) return@launch
                    history.onSuccess { rebuildFromEvents(it) }
                        .onFailure { _state.value = _state.value.copy(error = it.describe()) }
                } else if (snapshot.lastSeq > lastSeq) {
                    // 只补缓存游标之后的部分；seq 出现断口说明服务端已经裁剪/重置，再全量兜底。
                    val missed = runCatching { loadEventsAfter(session.id, lastSeq) }
                    if (_state.value.session?.id != session.id) return@launch
                    missed.onSuccess { events ->
                        val first = events.firstOrNull()
                        if (first != null && first.seq > lastSeq + 1) {
                            val history = runCatching { loadEventsAfter(session.id, 0) }
                            history.onSuccess { rebuildFromEvents(it) }
                                .onFailure { _state.value = _state.value.copy(error = it.describe()) }
                        } else {
                            events.forEach { applyEvent(it) }
                        }
                    }.onFailure {
                        _state.value = _state.value.copy(error = it.describe())
                    }
                }
            }

            snapshot?.let { applySnapshot(it, advanceSeq = false) }
            // 快照只带待批审批的 id，没有命令和风险等级，拼不出授权卡片。
            // 缓存里也没留下详情时（换设备、清缓存、审批发生在断线期间），补一次事件回放把审批内容找回来，
            // 否则服务端停在等审批，App 却只显示「正在思考」。
            if (snapshot != null && snapshot.pendingApprovals.isNotEmpty() &&
                _state.value.pendingApproval == null
            ) {
                val replay = runCatching { loadEventsAfter(session.id, 0) }
                if (_state.value.session?.id == session.id) {
                    replay.onSuccess { rebuildFromEvents(it) }
                }
            }
            if (fullyLoaded) {
                _state.value = _state.value.copy(
                    messages = items.toUiMessages(),
            compacting = items.any { it.kind == CloudChatItem.Kind.Compaction },
                    activeTool = items.runningToolName(),
                    loading = false,
                    running = _state.value.running,
                )
                schedulePersist()
            }

            while (true) {
                try {
                    api.stream(session.id, lastSeq).collect { event ->
                        // 掉线太久时服务端只补最近 1000 条，seq 会跳号。发现缺口先全量重建，
                        // 否则中间那段对话会永久缺失，看起来像数据被截断。
                        if (event.seq > lastSeq + 1) {
                            val full = runCatching { loadEventsAfter(session.id, 0) }
                            full.onSuccess { rebuildFromEvents(it) }
                        } else {
                            applyEvent(event)
                        }
                    }
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (error: Exception) {
                    _state.value = _state.value.copy(connected = false)
                }
                delay(RECONNECT_DELAY_MS)
            }
        }
    }

    /**
     * 快照是状态的最终依据：
     * 1. lastSeq 至少推进到快照位置，避免旧事件被重复应用；
     * 2. 当前轮次仍在跑或队列里还有轮次时，恢复「停止」需要的 turnId；
     * 3. 服务端已经没有任何活跃轮次时，清掉本地的运行标记，避免界面一直转圈。
     */
    private fun applySnapshot(snapshot: CloudSnapshot, advanceSeq: Boolean = true) {
        if (advanceSeq && snapshot.lastSeq > lastSeq) lastSeq = snapshot.lastSeq
        val current = snapshot.currentTurn
        val queued = snapshot.queue.any { TurnStates.isActive(it.status) }
        val active = current?.takeIf { TurnStates.isActive(it.status) }
        // 会话记录本身不存模型名：快照优先用服务端解析值，旧服务端不返回时沿用当前显示，避免每轮刷新后掉回「未选择模型」。
        val snapshotSession = snapshot.session.copy(model = modelForSnapshot(snapshot))
        // 快照里没有待批审批就说明服务端已经处理完了（批准、拒绝或过期），
        // 本地残留的审批卡片必须清掉，否则一直挂在页面上等人点。
        val approvalStillPending = snapshot.pendingApprovals.isNotEmpty()
        if (active != null || queued) {
            runningTurnId = active?.id?.takeIf { it.isNotBlank() } ?: runningTurnId
            _state.value = _state.value.copy(
                session = snapshotSession,
                running = true,
                pendingApproval = _state.value.pendingApproval.takeIf { approvalStillPending },
                modelBindingId = snapshot.modelBindingId,
                todos = snapshot.todos,
                pendingQuestion = snapshot.pendingQuestion,
                pendingPlanApproval = snapshot.pendingPlanApproval,
            )
        } else {
            runningTurnId = null
            _state.value = _state.value.copy(
                session = snapshotSession,
                running = false,
                pendingApproval = _state.value.pendingApproval.takeIf { approvalStillPending },
                modelBindingId = snapshot.modelBindingId,
                todos = snapshot.todos,
                pendingQuestion = snapshot.pendingQuestion,
                pendingPlanApproval = snapshot.pendingPlanApproval,
            )
        }
    }

    private fun modelForSnapshot(snapshot: CloudSnapshot): String? {
        snapshot.model?.takeIf { it.isNotBlank() }?.let { return it }
        return _state.value.session
            ?.takeIf { it.id == snapshot.session.id }
            ?.model
            ?.takeIf { it.isNotBlank() }
    }

    private fun snapshotHasActiveTurn(snapshot: CloudSnapshot): Boolean =
        snapshot.currentTurn?.let { TurnStates.isActive(it.status) } == true ||
            snapshot.queue.any { TurnStates.isActive(it.status) }

    /** 从缓存恢复界面：不碰网络，先让切回会话的用户立刻看到上次的内容。 */
    private fun restoreCache(cache: CloudChatCache, session: CloudSessionSummary) {
        items = cache.items
        lastSeq = cache.lastSeq
        runningTurnId = cache.runningTurnId
        fullyLoaded = true
        _state.value = CloudChatState(
            session = session.copy(model = session.model?.takeIf { it.isNotBlank() } ?: cache.session.model),
            messages = items.toUiMessages(),
            compacting = items.any { it.kind == CloudChatItem.Kind.Compaction },
            activeTool = items.runningToolName(),
            loading = false,
            connected = false,
            running = cache.running,
            modelBindingId = cache.modelBindingId,
            selectedProviderId = cache.selectedProviderId,
            pendingApproval = cache.pendingApproval,
            todos = cache.todos,
        )
    }

    /** 用完整事件序列重建投影，替换掉快照铺底的临时内容。 */
    private fun rebuildFromEvents(events: List<CloudEvent>) {
        var fresh = emptyList<CloudChatItem>()
        var seq = 0L
        var running = false
        if (events.isNotEmpty()) {
            events.sortedBy { it.seq }.forEach { event ->
                if (event.seq <= seq) return@forEach
                fresh = reducer.apply(fresh, event)
                seq = event.seq
                running = when (event.type) {
                    TurnEventTypes.TURN_CREATED,
                    TurnEventTypes.TURN_STARTED,
                    TurnEventTypes.TURN_WAITING_APPROVAL,
                    TurnEventTypes.TURN_RECOVERED,
                    TurnEventTypes.APPROVAL_REQUESTED,
                    TurnEventTypes.TOOL_STARTED,
                    -> true
                    TurnEventTypes.TURN_COMPLETED,
                    TurnEventTypes.TURN_FAILED,
                    TurnEventTypes.TURN_INTERRUPTED,
                    -> false
                    else -> running
                }
            }
        }
        items = fresh
        lastSeq = seq
        runningTurnId = null
        val cards = emptyMap<String, SubAgentCardState>().toMutableMap()
        val sessions = emptyMap<String, CloudSessionSummary>().toMutableMap()
        events.sortedBy { it.seq }.forEach { applySubagentEvent(cards, sessions, it) }
        val pending = items.lastOrNull {
            it.kind == CloudChatItem.Kind.Approval && it.status == "PENDING"
        }
        // 历史回放也要还原挂起的人机交互，否则断线补齐后只看到工具卡，没有可点的面板。
        var replayedQuestion: CloudPendingQuestion? = null
        var replayedPlan: CloudPendingPlan? = null
        events.sortedBy { it.seq }.forEach { event ->
            when (event.type) {
                "question.asked" -> runCatching {
                    val payload = event.payload ?: return@runCatching
                    replayedQuestion = CloudPendingQuestion(
                        id = payload["questionId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        sessionId = payload["sessionId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        questionsJson = payload["questions"]?.toString() ?: "[]",
                    )
                }
                "question.answered", "question.closed", "turn.completed", "turn.failed", "turn.interrupted" ->
                    replayedQuestion = null
                "plan.approval.requested" -> runCatching {
                    val payload = event.payload ?: return@runCatching
                    replayedPlan = CloudPendingPlan(
                        id = payload["approvalId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        sessionId = payload["sessionId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        reason = payload["reason"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    )
                }
                "plan.approval.resolved", "turn.completed", "turn.failed", "turn.interrupted" ->
                    replayedPlan = null
            }
        }
        _state.value = _state.value.copy(
            messages = items.toUiMessages(),
            compacting = items.any { it.kind == CloudChatItem.Kind.Compaction },
            activeTool = items.runningToolName(),
            running = running,
            subAgentCards = cards.toMap(),
            subagentSessions = sessions.toMap(),
            pendingQuestion = replayedQuestion,
            pendingPlanApproval = replayedPlan,
            pendingApproval = pending?.let {
                CloudPendingApproval(
                    turnId = it.turnId,
                    approvalId = it.approvalId,
                    command = it.text,
                    risk = it.risk,
                    toolName = CloudToolProjection.name(it.toolName),
                    subagentTitle = it.subagentTitle,
                    rememberablePatterns = it.rememberablePatterns,
                    rememberDisabledReason = it.rememberDisabledReason,
                )
            },
            expiredApproval = expiredApprovalOf(items),
        )
    }

    /** 从折叠后的条目里取最近一条过期审批；同一条被重试过就不再提示。 */
    private fun expiredApprovalOf(items: List<CloudChatItem>): CloudPendingApproval? {
        val dismissed = dismissedExpiredApprovalId
        val item = items.lastOrNull {
            it.kind == CloudChatItem.Kind.Approval &&
                it.status == "EXPIRED" &&
                it.approvalId.isNotBlank() &&
                it.approvalId != dismissed
        } ?: return null
        return CloudPendingApproval(
            turnId = item.turnId,
            approvalId = item.approvalId,
            command = item.text.ifBlank { item.command },
            risk = item.risk,
            toolName = CloudToolProjection.name(item.toolName),
            subagentTitle = item.subagentTitle,
            rememberablePatterns = item.rememberablePatterns,
            rememberDisabledReason = item.rememberDisabledReason,
        )
    }

    /** 用户点了「重试这一步」：不再提示同一条审批。 */
    fun dismissExpiredApproval(approvalId: String) {
        dismissedExpiredApprovalId = approvalId
        _state.value = _state.value.copy(expiredApproval = null)
    }

    /** 逐页拉事件；[afterSeq] 为 0 时是完整回放，大于 0 时只补缓存缺口。 */
    private suspend fun loadEventsAfter(sessionId: String, afterSeq: Long): List<CloudEvent> {
        val all = ArrayList<CloudEvent>()
        var after = afterSeq
        while (true) {
            val batch = api.events(sessionId, after)
            if (batch.isEmpty()) break
            all += batch
            if (batch.size < EVENT_PAGE_SIZE) break
            val next = batch.maxOf { it.seq }
            if (next <= after) break
            after = next
        }
        return all
    }

    /**
     * 服务端快照里的聚合消息转成首屏投影。
     * 只用于「还没完整回放」的冷启动铺底，工具输出、用量等会随后由完整事件校正。
     */
    private fun snapshotToItems(snapshot: CloudSnapshot): List<CloudChatItem> {
        val out = ArrayList<CloudChatItem>()
        snapshot.messages.forEach { message ->
            val meta = runCatching { json.parseToJsonElement(message.contentJson).jsonObject }.getOrNull()
            val createdAt = parseMillis(message.createdAt)
            when (message.role) {
                "user" -> out += CloudChatItem(
                    id = message.id,
                    kind = CloudChatItem.Kind.User,
                    text = message.content,
                    createdAtMillis = createdAt,
                    attachments = meta?.parseAttachments().orEmpty(),
                )
                "assistant" -> {
                    val calls = meta?.get("toolCalls")?.jsonArray?.mapNotNull { raw ->
                        runCatching { raw.jsonObject }.getOrNull()
                    }.orEmpty()
                    val usage = meta?.get("usage") as? JsonObject
                    if (message.content.isNotBlank()) {
                        out += CloudChatItem(
                            id = message.id,
                            kind = CloudChatItem.Kind.Assistant,
                            text = message.content,
                            createdAtMillis = createdAt,
                            inputTokens = usage?.intValue("inputTokens") ?: 0,
                            outputTokens = usage?.intValue("outputTokens") ?: 0,
                            cachedInputTokens = usage?.intValue("cachedInputTokens") ?: 0,
                            durationMillis = usage?.intValue("durationMs"),
                            ttfbMillis = usage?.intValue("ttfbMs"),
                        )
                    }
                    calls.forEach { call ->
                        val callId = call.textValue("id").orEmpty()
                        val tool = call.textValue("name").orEmpty()
                        if (callId.isNotBlank()) {
                            out += CloudChatItem(
                                id = "tool-$callId",
                                kind = CloudChatItem.Kind.Tool,
                                text = tool,
                                toolName = CloudToolProjection.name(tool),
                                toolCallId = callId,
                                command = toolCommand(tool, call.textValue("arguments").orEmpty()),
                                status = "RUNNING",
                                createdAtMillis = createdAt,
                            )
                        }
                    }
                }
                "tool" -> {
                    val callId = meta?.textValue("toolCallId").orEmpty()
                    val index = out.indexOfFirst { it.kind == CloudChatItem.Kind.Tool && it.toolCallId == callId }
                    if (index >= 0) {
                        val exitCode = meta?.intValue("exitCode")
                        val failed = meta?.textValue("errorCode").orEmpty().isNotBlank() ||
                            meta?.get("denied")?.jsonPrimitive?.contentOrNull == "true"
                        out[index] = out[index].copy(
                            output = message.content,
                            status = if (failed) "FAILED" else "DONE",
                            text = exitCode?.let { "exit $it" } ?: out[index].text,
                        )
                    }
                }
            }
        }
        return out
    }

    private fun JsonObject.parseAttachments(): List<CloudMessageAttachment> =
        (this["attachments"] as? kotlinx.serialization.json.JsonArray)?.jsonArray?.mapNotNull { raw ->
            val item = runCatching { raw.jsonObject }.getOrNull() ?: return@mapNotNull null
            CloudMessageAttachment(
                name = item.textValue("name").orEmpty(),
                path = item.textValue("path").orEmpty(),
                mimeType = item.textValue("mimeType").orEmpty(),
                sizeBytes = item.textValue("sizeBytes")?.toLongOrNull() ?: 0,
                isImage = item.textValue("isImage")?.toBooleanStrictOrNull() == true,
            )
        }.orEmpty()

    private fun JsonObject.textValue(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.intValue(key: String): Int? =
        this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

    private fun parseMillis(raw: String?): Long =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull()
        } ?: 0L

    private fun toolCommand(tool: String, arguments: String): String {
        if (arguments.isBlank()) return ""
        return runCatching {
            val obj = json.parseToJsonElement(arguments) as JsonObject
            obj.textValue("command")?.takeIf { it.isNotBlank() }
                ?: obj.textValue("path")?.let { "${CloudToolProjection.name(tool)} $it" }
                ?: obj.textValue("args").orEmpty()
        }.getOrDefault("")
    }

    /** 当前会话可缓存时生成快照；没完整加载完的会话不写，避免把半截历史固化。 */
    private fun currentCache(): CloudChatCache? {
        val session = _state.value.session ?: return null
        if (!fullyLoaded || cacheEndpoint.isBlank()) return null
        return CloudChatCache(
            endpoint = cacheEndpoint,
            session = session,
            lastSeq = lastSeq,
            items = items,
            running = _state.value.running,
            runningTurnId = runningTurnId,
            modelBindingId = _state.value.modelBindingId,
            selectedProviderId = _state.value.selectedProviderId,
            pendingApproval = _state.value.pendingApproval,
            todos = _state.value.todos,
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun schedulePersist() {
        if (!fullyLoaded) return
        persistJob?.cancel()
        persistJob = scope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            persistNow()
        }
    }

    private suspend fun persistNow() {
        val cache = currentCache() ?: return
        memoryCache[cache.session.id] = cache
        cacheWriteMutex.withLock { cacheStore.write(cache) }
    }

    /** 切走/关闭时立刻落盘，不等防抖计时器。 */
    private fun flushCurrentSession() {
        val cache = currentCache() ?: return
        memoryCache[cache.session.id] = cache
        scope.launch { cacheWriteMutex.withLock { cacheStore.write(cache) } }
    }

    /** 改名成功后同步当前会话标题，不用等服务端事件绕一圈。 */
    fun applyTitle(title: String) {
        val session = _state.value.session ?: return
        if (title.isBlank() || session.title == title) return
        _state.value = _state.value.copy(session = session.copy(title = title))
        schedulePersist()
    }

    fun close() {
        flushCurrentSession()
        streamJob?.cancel()
        streamJob = null
        reconcileJob?.cancel()
        reconcileJob = null
        persistJob?.cancel()
        items = emptyList()
        lastSeq = 0
        runningTurnId = null
        fullyLoaded = false
        _state.value = CloudChatState()
    }

    fun reload() {
        val session = _state.value.session ?: return
        flushCurrentSession()
        memoryCache.remove(session.id)
        scope.launch { cacheStore.delete(session.id) }
        streamJob?.cancel()
        streamJob = null
        items = emptyList()
        lastSeq = 0
        fullyLoaded = false
        _state.value = CloudChatState()
        open(session)
    }

    fun send(text: String, attachments: List<AgentAttachment> = emptyList()) {
        val session = _state.value.session ?: return
        val trimmed = text.trim()
        if (trimmed.isEmpty() && attachments.isEmpty()) return
        _state.value = _state.value.copy(error = null)
        val workspaceRoot = session.workspacePath?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: "/workspace"
        val payload = attachments.map { attachment -> attachment.toCloudAttachment(workspaceRoot) }
        // 上一轮还在跑时不再丢弃输入：服务端本身就带轮次队列，这里照常投递，
        // 由服务端排队执行；停止按钮仍然指向正在跑的那一轮，不能被排队轮次抢走。
        val wasRunning = _state.value.running
        scope.launch {
            runCatching { api.createTurn(session.id, trimmed, payload) }
                .onSuccess { created ->
                    if (!wasRunning) runningTurnId = created.turnId
                    _state.value = _state.value.copy(running = true)
                    schedulePersist()
                }
                .onFailure { _state.value = _state.value.copy(error = it.describe()) }
        }
    }

    /** 给云端文件生成一个控制面托管的临时下载链接，供复制或到浏览器打开。 */
    fun shareFileLink(path: String, onResult: (String?, String?) -> Unit) {
        val target = com.mini.bot.feature.workspace.domain.CloudFileAccess.workspaceTarget(path)
        if (target == null) {
            onResult(null, "不是云端工作区文件")
            return
        }
        val (profileId, workspaceId) = target
        val relative = path.removePrefix(
            com.mini.bot.feature.workspace.domain.CloudFileAccess.cloudRoot(profileId, workspaceId),
        )
        scope.launch {
            runCatching { api.shareWorkspaceFile(profileId, workspaceId, relative.ifBlank { "/" }) }
                .onSuccess { onResult(it.url, null) }
                .onFailure { onResult(null, it.describe()) }
        }
    }

    fun stop() {
        val session = _state.value.session ?: return
        val turnId = runningTurnId ?: return
        scope.launch {
            runCatching { api.cancelTurn(session.id, turnId) }
                .onFailure { _state.value = _state.value.copy(error = it.describe()) }
        }
    }

    fun answerQuestion(questionId: String, answers: List<CloudQuestionAnswer>) {
        val sessionId = _state.value.session?.id ?: return
        scope.launch {
            runCatching { api.answerQuestion(sessionId, questionId, answers) }
                .onSuccess { _state.value = _state.value.copy(pendingQuestion = null) }
                .onFailure { _state.value = _state.value.copy(error = it.describe()) }
        }
    }

    fun decideCloudPlan(approvalId: String, approve: Boolean) {
        val sessionId = _state.value.session?.id ?: return
        scope.launch {
            runCatching { api.resolveCloudPlan(sessionId, approvalId, approve) }
                .onSuccess { _state.value = _state.value.copy(pendingPlanApproval = null) }
                .onFailure { _state.value = _state.value.copy(error = it.describe()) }
        }
    }

    /**
     * 回传一次授权决定。
     * remember 只在放行有记忆档时才有意义：once 不写规则，workspace/global 由服务端按前缀落库。
     */
    fun decideApproval(approve: Boolean, remember: String? = null) {
        val pending = _state.value.pendingApproval ?: return
        scope.launch {
            runCatching { api.decideApproval(pending.turnId, pending.approvalId, approve, remember) }
                .onFailure { _state.value = _state.value.copy(error = it.describe()) }
            _state.value = _state.value.copy(pendingApproval = null)
        }
    }

    /** 切换会话所用模型：把本地提供商同步成云端绑定，再改写会话绑定。 */
    fun switchModel(
        provider: com.mini.bot.feature.settings.domain.model.AIProviderConfig,
        onResult: (String?) -> Unit = {},
    ) {
        val session = _state.value.session ?: return
        scope.launch {
            val binding = runCatching { api.syncModel(provider, session.profileId) }
                .getOrElse {
                    onResult(it.describe())
                    return@launch
                }
            runCatching { api.probeBinding(session.profileId, binding.id) }
                .onFailure {
                    onResult(cloudModelFailureText(it.message.orEmpty()))
                    return@launch
                }
            runCatching { api.setModelBinding(session.id, binding.id) }
                .onSuccess {
                    val current = _state.value.session
                    if (current?.id != session.id) {
                        // 切换过程中用户已切到别的会话，本次结果只落服务端，不回写过期界面。
                        onResult(null)
                        return@onSuccess
                    }
                    _state.value = _state.value.copy(
                        session = current.copy(
                            model = provider.selectedModel.ifBlank { provider.defaultModel },
                        ),
                        modelBindingId = binding.id,
                        selectedProviderId = provider.id,
                    )
                    onResult(null)
                }
                .onFailure { onResult(it.describe()) }
        }
    }

    private suspend fun loadPendingBrowserRequests(session: CloudSessionSummary) {
        val bridge = browserBridge ?: return
        val pending = runCatching { api.pendingBrowserRequests(session.id) }.getOrDefault(emptyList())
        if (_state.value.session?.id != session.id) return
        pending.forEach { request ->
            scope.launch { bridge.handle(request) }
        }
    }

    private fun CloudEvent.toBrowserRequest(): CloudBrowserRequest? {
        val payload = payload ?: return null
        val id = payload.textValue("requestId") ?: return null
        return CloudBrowserRequest(
            id = id,
            sessionId = payload.textValue("sessionId").orEmpty(),
            turnId = payload.textValue("turnId").orEmpty(),
            profileId = payload.textValue("profileId").orEmpty(),
            workspaceId = payload.textValue("workspaceId")?.takeIf { it.isNotBlank() },
            workspacePath = payload.textValue("workspacePath")?.takeIf { it.isNotBlank() },
            action = payload.textValue("action").orEmpty(),
            // 事件里的 arguments 是对象，控制面记录则把它序列化成字段串；桥接层统一按字段串解析。
            argumentsJson = payload["arguments"]?.toString().orEmpty().ifBlank { "{}" },
            expiresAt = payload.textValue("expiresAt").orEmpty(),
        )
    }

    private fun currentCards(): Map<String, SubAgentCardState> =
        _state.value.subAgentCards

    private fun currentSubSessions(): Map<String, CloudSessionSummary> =
        _state.value.subagentSessions

    /** 子代理事件与服务端子会话列表共同维护卡片；历史回放和实时增量走同一条路径。 */
    private fun applySubagentEvent(
        cards: MutableMap<String, SubAgentCardState>,
        sessions: MutableMap<String, CloudSessionSummary>,
        event: CloudEvent,
    ) {
        val type = event.type
        if (type !in SUBAGENT_EVENT_TYPES) return
        val payload = event.payload ?: return
        val id = payload.textValue("id") ?: return
        if (type == "subagent.deleted") {
            cards.remove(id)
            sessions.remove(id)
            return
        }
        val title = payload.textValue("title").orEmpty()
        val state = payload.textValue("state").orEmpty()
        val excerpt = payload.textValue("excerpt")
            ?: payload.textValue("message")?.takeIf { it.isNotBlank() }
        val existing = cards[id]
        val card = existing ?: SubAgentCardState(
            subSessionId = id,
            title = title,
            startedAt = event.createdAtMillis() ?: System.currentTimeMillis(),
        )
        val status = when (state) {
            "completed" -> SubAgentCardStatus.COMPLETED
            "failed" -> SubAgentCardStatus.FAILED
            "stopped" -> SubAgentCardStatus.STOPPED
            else -> SubAgentCardStatus.RUNNING
        }
        val now = event.createdAtMillis() ?: System.currentTimeMillis()
        cards[id] = card.copy(
            title = title.ifBlank { card.title },
            agentName = payload.textValue("agent")?.takeIf { it.isNotBlank() } ?: card.agentName,
            status = status,
            excerpt = excerpt ?: card.excerpt,
            elapsedMs = if (status == SubAgentCardStatus.RUNNING) card.elapsedMs else now - card.startedAt,
        )
        val session = sessions[id] ?: _state.value.session?.let { parent ->
            CloudSessionSummary(
                id = id,
                profileId = parent.profileId,
                workspaceId = parent.workspaceId,
                workspacePath = parent.workspacePath,
                title = title.ifBlank { "子代理任务" },
                parentSessionId = parent.id,
            )
        }
        if (session != null) {
            sessions[id] = session.copy(title = title.ifBlank { session.title })
        }
    }

    private fun CloudEvent.createdAtMillis(): Long? =
        runCatching { java.time.Instant.parse(createdAt).toEpochMilli() }.getOrNull()

    private suspend fun loadSubagents(session: CloudSessionSummary) {
        if (session.id.isBlank()) return
        val children = runCatching { api.listSubagents(session.id) }.getOrDefault(emptyList())
        if (_state.value.session?.id != session.id) return
        val cards = children.map { child ->
            val existing = _state.value.subAgentCards[child.id]
            child.id to (existing ?: SubAgentCardState(
                subSessionId = child.id,
                agentName = child.subagentType,
                title = child.title,
                status = when (child.subagentState) {
                    "completed" -> SubAgentCardStatus.COMPLETED
                    "failed" -> SubAgentCardStatus.FAILED
                    "stopped" -> SubAgentCardStatus.STOPPED
                    else -> SubAgentCardStatus.RUNNING
                },
                startedAt = runCatching { java.time.Instant.parse(child.createdAt).toEpochMilli() }
                    .getOrDefault(System.currentTimeMillis()),
            ))
        }.toMap()
        _state.value = _state.value.copy(
            subAgentCards = _state.value.subAgentCards + cards,
            subagentSessions = _state.value.subagentSessions + children.associateBy { it.id },
        )
    }

    private fun currentQuestion(): CloudPendingQuestion? = _state.value.pendingQuestion

    private fun currentPlan(): CloudPendingPlan? = _state.value.pendingPlanApproval

    private fun applyEvent(event: CloudEvent) {
        if (event.seq in 1..lastSeq) return
        if (event.seq > lastSeq) lastSeq = event.seq
        if (event.type == BROWSER_REQUEST_EVENT) {
            val request = event.toBrowserRequest()
            if (request != null) scope.launch { browserBridge?.handle(request) }
        }
        items = reducer.apply(items, event)
        val pending = items.lastOrNull {
            it.kind == CloudChatItem.Kind.Approval && it.status == "PENDING"
        }
        val running = when (event.type) {
            TurnEventTypes.TURN_CREATED,
            TurnEventTypes.TURN_STARTED,
            TurnEventTypes.TURN_WAITING_APPROVAL,
            TurnEventTypes.TURN_RECOVERED,
            TurnEventTypes.APPROVAL_REQUESTED,
            TurnEventTypes.TOOL_STARTED,
            -> true
            TurnEventTypes.TURN_COMPLETED,
            TurnEventTypes.TURN_FAILED,
            TurnEventTypes.TURN_INTERRUPTED,
            -> false
            else -> _state.value.running
        }
        if (event.type == TurnEventTypes.TURN_COMPLETED ||
            event.type == TurnEventTypes.TURN_FAILED ||
            event.type == TurnEventTypes.TURN_INTERRUPTED
        ) {
            runningTurnId = null
        }
        if (event.type == TurnEventTypes.APPROVAL_REQUESTED) {
            runningTurnId = event.turnId ?: runningTurnId
        }
        // 重进会话时事件是全量回放的：把还活着的 turn 记回来，否则「停止」按钮拿不到 turnId，
        // 云端明明在跑也停不下来（本地那套停止语义在云端就断了）。
        if (event.type in setOf(TurnEventTypes.TURN_CREATED, TurnEventTypes.TURN_STARTED) &&
            !event.turnId.isNullOrBlank()
        ) {
            runningTurnId = event.turnId
        }
        // 服务端改了标题（首条消息派生 / 轮次结束精修）要立刻反映到顶栏和侧边栏。
        val renamedTitle = if (event.type == TurnEventTypes.SESSION_RENAMED) {
            event.payload?.get("title")?.jsonPrimitive?.contentOrNull
        } else {
            null
        }
        val cards = currentCards().toMutableMap()
        val subSessions = currentSubSessions().toMutableMap()
        applySubagentEvent(cards, subSessions, event)
        val pendingQuestion = when (event.type) {
            "question.asked" -> runCatching {
                val payload = event.payload ?: return@runCatching null
                CloudPendingQuestion(
                    id = payload["questionId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    sessionId = payload["sessionId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    questionsJson = payload["questions"]?.toString() ?: "[]",
                )
            }.getOrNull() ?: currentQuestion()
            "question.answered", "question.closed", "turn.completed", "turn.failed", "turn.interrupted" -> null
            else -> currentQuestion()
        }
        val pendingPlan = when (event.type) {
            "plan.approval.requested" -> runCatching {
                val payload = event.payload ?: return@runCatching null
                CloudPendingPlan(
                    id = payload["approvalId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    sessionId = payload["sessionId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    reason = payload["reason"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )
            }.getOrNull() ?: currentPlan()
            "plan.approval.resolved", "turn.completed", "turn.failed", "turn.interrupted" -> null
            else -> currentPlan()
        }
        val current = _state.value
        val todos = if (event.type == TurnEventTypes.TODO_UPDATED) {
            runCatching {
                json.parseToJsonElement(event.payload.toString()).jsonObject.let { payload ->
                    payload["items"]?.jsonArray?.map { raw ->
                        val obj = raw.jsonObject
                        CloudTodoItem(
                            id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            subject = obj["subject"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "pending",
                            priority = obj["priority"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                            order = obj["order"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                        )
                    }.orEmpty()
                }
            }.getOrNull() ?: current.todos
        } else {
            current.todos
        }
        _state.value = current.copy(
            todos = todos,
            subAgentCards = cards.toMap(),
            subagentSessions = subSessions.toMap(),
            session = if (!renamedTitle.isNullOrBlank() && current.session != null) {
                current.session.copy(title = renamedTitle)
            } else {
                current.session
            },
            messages = items.toUiMessages(),
            compacting = items.any { it.kind == CloudChatItem.Kind.Compaction },
            activeTool = items.runningToolName(),
            running = running,
            connected = true,
            pendingQuestion = pendingQuestion,
            pendingPlanApproval = pendingPlan,
            pendingApproval = pending?.let {
                CloudPendingApproval(
                    turnId = it.turnId.ifBlank { event.turnId.orEmpty() },
                    approvalId = it.approvalId,
                    command = it.text,
                    risk = it.risk,
                    toolName = CloudToolProjection.name(it.toolName),
                    subagentTitle = it.subagentTitle,
                )
            },
            expiredApproval = expiredApprovalOf(items),
        )
        // token 级增量不落盘：正文还在长，频繁重写整份缓存代价太高；
        // 消息完成、工具状态和审批变化才值得写，进程被杀后由快照补回中间态。
        if (event.type != TurnEventTypes.MESSAGE_DELTA) schedulePersist()
    }

    /**
     * 附件在界面上记的是模型可见的容器路径；发给控制面时去掉会话工作区前缀，
     * 由服务端在拼提示词时再拼回去，这样换工作区也不会带错根目录。
     */
    private fun AgentAttachment.toCloudAttachment(workspaceRoot: String): CloudMessageAttachment {
        val prefix = "$workspaceRoot/"
        val relative = when {
            containerPath.startsWith(prefix) -> containerPath.removePrefix(prefix)
            else -> containerPath.trimStart('/')
        }
        return CloudMessageAttachment(
            name = fileName,
            path = relative,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            isImage = isImage,
        )
    }

    private fun List<CloudChatItem>.toUiMessages(): List<AgentUIMessage> = mapNotNull { item ->
        val timestamp = item.createdAtMillis.takeIf { it > 0 } ?: System.currentTimeMillis()
        when (item.kind) {
            CloudChatItem.Kind.User -> AgentUIMessage(
                id = item.id,
                role = MessageRole.USER,
                content = item.text,
                timestamp = timestamp,
                attachments = item.attachments.map { attachment -> attachment.toAgentAttachment() },
                origin = MessageOrigin.CLOUD,
            )
            CloudChatItem.Kind.Assistant -> AgentUIMessage(
                id = item.id,
                role = MessageRole.ASSISTANT,
                content = item.text,
                timestamp = timestamp,
                inputTokens = item.inputTokens,
                outputTokens = item.outputTokens,
                cachedInputTokens = item.cachedInputTokens,
                // 生成速度的分母是「总耗时 - 首字延迟」，和本地会话的口径保持一致；
                // 缺首字时间就算不出真实速度，宁可留空也不拿总耗时凑一个偏低的值。
                generationWindowMillis = item.durationMillis
                    ?.let { duration -> item.ttfbMillis?.let { ttfb -> (duration - ttfb).takeIf { it > 0 } } },
                origin = MessageOrigin.CLOUD,
            )
            CloudChatItem.Kind.Tool -> AgentUIMessage(
                id = item.id,
                role = MessageRole.TOOL,
                content = item.output,
                timestamp = timestamp,
                toolName = CloudToolProjection.name(item.toolName.ifBlank { SHELL_TOOL_NAME }),
                toolArgs = CloudToolProjection.args(item.toolName, item.command),
                isError = item.status == "FAILED",
                attachments = item.attachments.map { attachment -> attachment.toAgentAttachment() },
                origin = MessageOrigin.CLOUD,
                truncated = item.truncated,
            )
            // 失败提示走错误条：以前塞进「后台通知」轻提示里，正文被丢掉只剩一句弱灰字，
            // 用户看不到原因，就以为对话被无声掐断了。
            CloudChatItem.Kind.Notice -> AgentUIMessage(
                id = item.id,
                role = MessageRole.ASSISTANT,
                content = item.text,
                timestamp = timestamp,
                isError = item.isFailure,
                isTurnFailure = item.isFailure,
                isBackgroundNotification = !item.isFailure,
                origin = MessageOrigin.CLOUD,
            )
            // 审批不走消息流：由聊天页在输入框上方单独渲染决策条。
            CloudChatItem.Kind.Approval -> null
            // 压缩进度走尾部状态行（compacting），不占消息位。
            CloudChatItem.Kind.Compaction -> null
        }
    }

    private fun CloudMessageAttachment.toAgentAttachment(): AgentAttachment {
        val root = _state.value.session?.workspacePath?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: "/workspace"
        return AgentAttachment(
            fileName = name.ifBlank { path.substringAfterLast('/') },
            containerPath = "$root/${path.trimStart('/')}",
            localPath = "",
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            isImage = isImage,
        )
    }

    private fun Throwable.describe(): String = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

    private companion object {
        const val BROWSER_REQUEST_EVENT = "browser.request"
        val SUBAGENT_EVENT_TYPES = setOf(
            "subagent.spawned", "subagent.state", "subagent.completed", "subagent.failed",
            "subagent.stopped", "subagent.message", "subagent.deleted",
        )
        /** 与服务端 `/sessions/{id}/events` 的默认单页上限保持一致。 */
        const val EVENT_PAGE_SIZE = 500

        const val RECONNECT_DELAY_MS = 3_000L

        /** 切回会话时内存里最多保留几个投影；淘汰后仍可从磁盘缓存恢复。 */
        const val MAX_MEMORY_SESSIONS = 8

        /** 流式事件频繁到达，落盘防抖，避免每来一段就写一次文件。 */
        const val PERSIST_DEBOUNCE_MS = 1_500L

        /** 服务端工具名是 `shell.exec`，本地工具卡按 `bash` 识别终端图标与行内提示。 */
        const val SHELL_TOOL_NAME = "bash"
    }
}

/** 把服务端的英文失败原因翻译成用户能懂的一句话；认不出的原样返回。 */
internal fun cloudModelFailureText(raw: String): String = when {
    raw.contains("Model connection failed", ignoreCase = true) ->
        "和模型服务的连接中断了，已写好的文件都还在，直接发「继续」就能接着做"
    raw.contains("credential was rejected", ignoreCase = true) ->
        "模型服务拒绝了这把 Key，检查 API Key 是否有效"
    raw.contains("rate limited", ignoreCase = true) -> "模型服务限流了，稍后再试"
    raw.contains("exceed the model context", ignoreCase = true) -> "消息超出模型上下文长度"
    raw.isBlank() -> "云端执行失败，稍后再试"
    else -> raw
}

/** 怀疑本地 running 与服务端不一致时的对账间隔。 */
private const val RUNNING_RECONCILE_MS = 45_000L
