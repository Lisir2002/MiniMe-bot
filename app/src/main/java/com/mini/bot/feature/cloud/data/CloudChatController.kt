package com.mini.bot.feature.cloud.data

import android.content.Context
import com.mini.bot.feature.agent.presentation.MessageRole
import com.mini.bot.feature.agent.presentation.AgentAttachment
import com.mini.bot.feature.agent.presentation.AgentUIMessage
import com.mini.bot.feature.agent.presentation.MessageOrigin
import com.minibot.kernel.TurnEventTypes
import com.minibot.kernel.TurnStates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 云端待审批：一条高风险工具调用正卡在服务端等用户决定。 */
data class CloudPendingApproval(
    val turnId: String,
    val approvalId: String,
    val command: String,
    val risk: String,
    val toolName: String = "",
)

data class CloudChatState(
    val session: CloudSessionSummary? = null,
    val messages: List<AgentUIMessage> = emptyList(),
    val loading: Boolean = false,
    val connected: Boolean = false,
    val running: Boolean = false,
    val pendingApproval: CloudPendingApproval? = null,
    val error: String? = null,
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
) {
    private val api = CloudSessionApi(context)
    private val reducer = CloudChatReducer()

    private val _state = MutableStateFlow(CloudChatState())
    val state: StateFlow<CloudChatState> = _state.asStateFlow()

    private var items: List<CloudChatItem> = emptyList()
    private var lastSeq = 0L
    private var runningTurnId: String? = null
    private var streamJob: Job? = null

    val isConfigured: Boolean
        get() = api.isConfigured

    fun open(session: CloudSessionSummary) {
        if (_state.value.session?.id == session.id) return
        streamJob?.cancel()
        items = emptyList()
        lastSeq = 0
        runningTurnId = null
        _state.value = CloudChatState(session = session, loading = true)
        streamJob = scope.launch {
            // 先取快照定状态：应用被杀后台再回来时，「在跑 / 排队 / 待审批」由服务端说了算，
            // 不靠客户端事件回放去猜。快照失败也不影响后面的历史回放。
            val snapshot = runCatching { api.snapshot(session.id) }.getOrNull()
            // 再补齐历史事件：重开页面时能直接看到之前的对话、工具过程与审批结果。
            // 服务端单页最多 500 条，长会话必须翻页取完；否则只回放前 500 条，随后快照把
            // lastSeq 推到最新，中间的 500~lastSeq 再也不会被补上，表现就是对话只剩一半。
            runCatching { loadAllEvents(session.id) }
                .onSuccess { history ->
                    history.forEach { applyEvent(it) }
                    _state.value = _state.value.copy(loading = false)
                }
                .onFailure {
                    _state.value = _state.value.copy(loading = false, error = it.describe())
                }
            if (snapshot != null) applySnapshot(snapshot)
            while (true) {
                try {
                    api.stream(session.id, lastSeq).collect { event ->
                        // 掉线太久时服务端只补最近 1000 条，seq 会跳号。发现缺口先补历史，
                        // 否则中间那段对话会永久缺失，看起来像数据被截断。
                        if (event.seq > lastSeq + 1) {
                            runCatching { loadAllEvents(session.id) }
                                .onSuccess { all -> all.forEach { applyEvent(it) } }
                        }
                        applyEvent(event)
                    }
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
    private fun applySnapshot(snapshot: CloudSnapshot) {
        if (snapshot.lastSeq > lastSeq) lastSeq = snapshot.lastSeq
        val current = snapshot.currentTurn
        val queued = snapshot.queue.any { TurnStates.isActive(it.status) }
        val active = current?.takeIf { TurnStates.isActive(it.status) }
        if (active != null || queued) {
            runningTurnId = active?.id?.takeIf { it.isNotBlank() } ?: runningTurnId
            _state.value = _state.value.copy(
                session = snapshot.session,
                running = true,
            )
        } else {
            runningTurnId = null
            _state.value = _state.value.copy(
                session = snapshot.session,
                running = false,
            )
        }
    }

    /** 逐页拉完整事件历史；某页不足一页即结束，seq 不前进时也退出避免死循环。 */
    private suspend fun loadAllEvents(sessionId: String): List<CloudEvent> {
        val all = ArrayList<CloudEvent>()
        var after = 0L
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

    /** 改名成功后同步当前会话标题，不用等服务端事件绕一圈。 */
    fun applyTitle(title: String) {
        val session = _state.value.session ?: return
        if (title.isBlank() || session.title == title) return
        _state.value = _state.value.copy(session = session.copy(title = title))
    }

    fun close() {
        streamJob?.cancel()
        streamJob = null
        items = emptyList()
        lastSeq = 0
        runningTurnId = null
        _state.value = CloudChatState()
    }

    fun reload() {
        val session = _state.value.session ?: return
        _state.value = _state.value.copy(session = null)
        open(session)
    }

    fun send(text: String, attachments: List<AgentAttachment> = emptyList()) {
        val session = _state.value.session ?: return
        val trimmed = text.trim()
        if (trimmed.isEmpty() && attachments.isEmpty()) return
        if (_state.value.running) return
        _state.value = _state.value.copy(error = null)
        val workspaceRoot = session.workspacePath?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: "/workspace"
        val payload = attachments.map { attachment -> attachment.toCloudAttachment(workspaceRoot) }
        scope.launch {
            runCatching { api.createTurn(session.id, trimmed, payload) }
                .onSuccess { created ->
                    runningTurnId = created.turnId
                    _state.value = _state.value.copy(running = true)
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

    fun decideApproval(approve: Boolean) {
        val pending = _state.value.pendingApproval ?: return
        scope.launch {
            runCatching { api.decideApproval(pending.turnId, pending.approvalId, approve) }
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
                    _state.value = _state.value.copy(
                        session = session.copy(
                            model = provider.selectedModel.ifBlank { provider.defaultModel },
                        ),
                    )
                    onResult(null)
                }
                .onFailure { onResult(it.describe()) }
        }
    }

    private fun applyEvent(event: CloudEvent) {
        if (event.seq in 1..lastSeq) return
        if (event.seq > lastSeq) lastSeq = event.seq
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
        val current = _state.value
        _state.value = current.copy(
            session = if (!renamedTitle.isNullOrBlank() && current.session != null) {
                current.session.copy(title = renamedTitle)
            } else {
                current.session
            },
            messages = items.toUiMessages(),
            running = running,
            connected = true,
            pendingApproval = pending?.let {
                CloudPendingApproval(
                    turnId = it.turnId.ifBlank { event.turnId.orEmpty() },
                    approvalId = it.approvalId,
                    command = it.text,
                    risk = it.risk,
                    toolName = it.toolName,
                )
            },
        )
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
                toolName = item.toolName.ifBlank { SHELL_TOOL_NAME },
                toolArgs = buildJsonObject { put("command", item.command) }.toString(),
                isError = item.status == "FAILED",
                origin = MessageOrigin.CLOUD,
            )
            CloudChatItem.Kind.Notice -> AgentUIMessage(
                id = item.id,
                role = MessageRole.ASSISTANT,
                content = item.text,
                timestamp = timestamp,
                origin = MessageOrigin.CLOUD,
            )
            // 审批不走消息流：由聊天页在输入框上方单独渲染决策条。
            CloudChatItem.Kind.Approval -> null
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
        /** 与服务端 `/sessions/{id}/events` 的默认单页上限保持一致。 */
        const val EVENT_PAGE_SIZE = 500

        const val RECONNECT_DELAY_MS = 3_000L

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
