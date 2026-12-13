package com.mini.bot.feature.agent.presentation

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mini.bot.MainActivity
import com.mini.bot.R
import com.mini.bot.core.util.FileLogger
import com.mini.bot.core.util.GitIgnoreMatcher
import com.mini.bot.core.util.toUserMessage
import com.mini.bot.feature.agent.data.local.dao.AgentMessageDao
import com.mini.bot.feature.agent.domain.checkpoint.CheckpointManager
import com.mini.bot.feature.agent.data.local.dao.CheckpointDao
import com.mini.bot.feature.agent.data.local.dao.ChatSessionDao
import com.mini.bot.feature.agent.data.local.dao.TodoItemDao
import com.mini.bot.feature.agent.data.local.dao.UserMessageAnchor
import com.mini.bot.feature.agent.domain.model.TodoItem
import com.mini.bot.feature.agent.data.local.entity.AgentMessageEntity
import com.mini.bot.feature.agent.data.local.entity.ChatSessionEntity
import com.mini.bot.feature.agent.domain.container.ContainerInitState
import com.mini.bot.feature.agent.domain.container.BackendExecutionContext
import com.mini.bot.feature.agent.domain.container.ContainerOsDetector
import com.mini.bot.feature.agent.domain.container.ExecutionBackend
import com.mini.bot.feature.agent.domain.container.ExecutionBackendRegistry
import com.mini.bot.feature.agent.domain.container.LinuxContainerEngine
import com.mini.bot.feature.settings.data.repository.AgentSoundSettingsRepository
import com.mini.bot.feature.settings.data.repository.ContainerSettingsRepository
import com.mini.bot.feature.settings.data.repository.DefaultModelSettingsRepository
import com.mini.bot.feature.settings.data.repository.ExecutionModeHolder
import com.mini.bot.feature.settings.data.repository.GeneralSettingsRepository
import com.mini.bot.feature.settings.data.repository.KeepaliveSettingsRepository
import com.mini.bot.feature.settings.data.repository.LiveNotificationSettingsRepository
import com.mini.bot.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.mini.bot.feature.settings.data.repository.ModelReasoningEffortRepository
import com.mini.bot.feature.settings.data.repository.StartupSessionMode
import com.mini.bot.feature.agent.domain.model.AgentContext
import com.mini.bot.feature.agent.domain.model.AgentImage
import com.mini.bot.feature.agent.domain.model.AgentMessage
import com.mini.bot.feature.agent.domain.model.AgentMode
import com.mini.bot.feature.agent.domain.model.GoalStatus
import com.mini.bot.feature.agent.domain.model.ChatSession
import com.mini.bot.feature.agent.domain.model.ReasoningEffort
import com.mini.bot.feature.agent.domain.notification.AgentNotificationCenter
import com.mini.bot.feature.agent.domain.notification.AgentNotificationFormatter
import com.mini.bot.feature.agent.domain.notification.AgentNotificationKind
import com.mini.bot.feature.agent.domain.notification.NotificationOutcome
import com.mini.bot.feature.agent.domain.notification.PendingNotification
import com.mini.bot.feature.agent.domain.permission.PermissionChoice
import com.mini.bot.feature.agent.domain.mcp.McpManager
import com.mini.bot.feature.agent.domain.subagent.AgentDefinition
import com.mini.bot.feature.agent.domain.subagent.AgentDefinitionRepository
import com.mini.bot.feature.agent.domain.subagent.SubAgentEvent
import com.mini.bot.feature.agent.domain.subagent.SubAgentEventBus
import com.mini.bot.core.watch.FileChangeHub
import com.mini.bot.core.watch.asDirtySignal
import com.mini.bot.feature.agent.domain.subagent.SubAgentDigester
import com.mini.bot.feature.agent.domain.subagent.SubAgentDigest
import com.mini.bot.feature.agent.domain.subagent.SubAgentEventType
import com.mini.bot.feature.agent.domain.workflow.AgentWorkflow
import com.mini.bot.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.mini.bot.feature.agent.domain.workflow.SessionRef
import com.mini.bot.feature.agent.domain.workflow.WorkflowDescriptor
import com.mini.bot.feature.plugin.domain.session.ExternalAttachmentContext
import com.mini.bot.feature.plugin.domain.session.ExternalMessageBlock
import com.mini.bot.feature.plugin.domain.session.ExternalSessionGroup
import com.mini.bot.feature.plugin.domain.session.ExternalSessionMessage
import com.mini.bot.feature.plugin.domain.session.ExternalSessionPage
import com.mini.bot.feature.plugin.domain.session.ExternalSessionSummary
import com.mini.bot.feature.plugin.runtime.ExternalSessionQuestionService
import com.mini.bot.feature.plugin.runtime.ExternalSessionService
import com.mini.bot.feature.plugin.runtime.ExternalSessionStore
import com.mini.bot.feature.plugin.runtime.ExternalSessionWatchApply
import com.mini.bot.feature.plugin.runtime.ExternalSessionWatchProtocol
import com.mini.bot.feature.plugin.runtime.ExternalSessionWatchRetry
import com.mini.bot.feature.plugin.runtime.ExternalSessionWatchState
import com.mini.bot.feature.plugin.runtime.PendingExternalQuestion
import com.mini.bot.feature.plugin.runtime.PluginObservationEvents
import com.mini.bot.feature.plugin.runtime.PluginProcessException
import com.mini.bot.feature.terminal.domain.TabFinishedEvent
import com.mini.bot.feature.terminal.domain.TerminalKeepaliveService
import com.mini.bot.feature.terminal.domain.RemoteTerminalSessionManager
import com.mini.bot.feature.terminal.domain.TerminalSessionManager
import com.mini.bot.feature.terminal.domain.TerminalSessionProvider
import com.mini.bot.feature.terminal.domain.takeTailLines
import com.mini.bot.feature.workspace.domain.CloudFileAccess
import com.mini.bot.feature.workspace.data.repository.WorkspaceRepository
import com.mini.bot.feature.workspace.domain.FileAccessProvider
import com.mini.bot.feature.workspace.domain.FileEntry
import com.mini.bot.feature.workspace.domain.UriPathResolver
import com.mini.bot.feature.workspace.domain.WorkspacePathMapper
import com.mini.bot.feature.workspace.domain.isValidFileEntryName
import com.mini.bot.feature.workspace.domain.model.Workspace
import com.mini.bot.feature.workspace.domain.model.WorkspaceRef
import com.mini.bot.feature.agent.domain.workflow.AgentEvent
import com.mini.bot.feature.agent.domain.tool.ToolPermissionManager
import com.mini.bot.feature.agent.domain.tool.ToolRegistry
import com.mini.bot.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.mini.bot.feature.agent.presentation.component.PendingUploadAttachment
import com.mini.bot.feature.agent.presentation.component.toAgentAttachments
import com.mini.bot.feature.agent.presentation.component.toPendingAttachment
import com.mini.bot.feature.agent.domain.tool.mode.PlanApprovalManager
import com.mini.bot.feature.agent.domain.tool.mode.PlanApprovalRequest
import com.mini.bot.feature.agent.domain.tool.question.AskUserQuestionManager
import com.mini.bot.feature.agent.domain.tool.question.PendingUserQuestion
import com.mini.bot.feature.agent.domain.tool.question.QuestionItem
import com.mini.bot.feature.agent.domain.tool.question.QuestionOption
import com.mini.bot.feature.agent.domain.tool.question.UserQuestionAnswer
import com.mini.bot.feature.agent.domain.session.AgentChatRequest
import com.mini.bot.feature.agent.domain.session.AgentChatRequestBus
import com.mini.bot.feature.agent.domain.session.AgentRunStateStore
import com.mini.bot.feature.agent.domain.session.SessionUseCase
import com.mini.bot.feature.agent.domain.session.SessionSelectionStore
import com.mini.bot.feature.agent.domain.session.MessagePersistenceUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import com.mini.bot.feature.backup.domain.BackupManager
import com.mini.bot.feature.agent.domain.command.SlashCommand
import com.mini.bot.feature.agent.domain.command.SlashCommandContext
import com.mini.bot.feature.agent.domain.command.SlashCommandRegistry
import com.mini.bot.feature.agent.domain.mention.FileMentionRepository
import com.mini.bot.feature.agent.domain.mention.FileMentionState
import com.mini.bot.feature.agent.domain.skill.Skill
import com.mini.bot.feature.agent.presentation.AgentAttachment
import com.mini.bot.feature.agent.presentation.notification.AgentLiveNotificationManager
import com.mini.bot.feature.agent.presentation.notification.AgentApprovalNotificationManager
import com.mini.bot.feature.cloud.data.CloudChatController
import com.mini.bot.feature.cloud.data.CloudQuestionAnswer
import com.mini.bot.feature.cloud.data.CloudContainer
import com.mini.bot.feature.cloud.data.cloudModelFailureText
import com.mini.bot.feature.cloud.data.CloudChatState
import com.mini.bot.feature.cloud.data.CloudPendingApproval
import com.mini.bot.feature.cloud.data.CloudSessionApi
import com.mini.bot.feature.cloud.data.CloudSessionException
import com.mini.bot.feature.cloud.data.CloudSessionPrefs
import com.mini.bot.feature.cloud.data.CloudSessionSummary
import com.mini.bot.feature.cloud.data.CloudWorkspace
import com.mini.bot.feature.agent.presentation.run.AgentRunManager
import com.mini.bot.feature.agent.presentation.run.ReasoningDurationEvent
import com.mini.bot.feature.agent.presentation.notification.AgentApprovalNotificationManager.ApprovalKind
import com.mini.bot.feature.agent.presentation.component.RewindOption
import com.mini.bot.feature.agent.presentation.component.toolRunningLabelRes
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.util.UUID
import javax.inject.Inject

enum class EnqueueAgentRequestResult {
    Accepted,
    ExternalSessionBusy,
    AttachmentsUnsupported
}

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
class AIAgentViewModel @Inject constructor(
    private val agentWorkflow: AgentWorkflow,
    private val toolRegistry: ToolRegistry,
    private val agentMessageDao: AgentMessageDao,
    private val chatSessionDao: ChatSessionDao,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val modelReasoningEffortRepository: ModelReasoningEffortRepository,
    private val toolPermissionManager: ToolPermissionManager,
    private val askUserQuestionManager: AskUserQuestionManager,
    private val containerEngine: LinuxContainerEngine,
    private val sessionUseCase: SessionUseCase,
    private val sessionSelectionStore: SessionSelectionStore,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val planApprovalManager: PlanApprovalManager,
    private val terminalSessionManager: TerminalSessionManager,
    private val remoteTerminalSessionManager: RemoteTerminalSessionManager,
    private val terminalSessionProvider: TerminalSessionProvider,
    private val slashCommandRegistry: SlashCommandRegistry,
    private val fileMentionRepository: FileMentionRepository,
    private val checkpointManager: CheckpointManager,
    private val checkpointDao: CheckpointDao,
    private val backupManager: BackupManager,
    private val mcpManager: McpManager,
    private val agentSoundSettings: AgentSoundSettingsRepository,
    private val activityGate: com.mini.bot.feature.agent.domain.activity.AgentActivityGate,
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val containerOsDetector: ContainerOsDetector,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val keepaliveSettings: KeepaliveSettingsRepository,
    private val liveNotificationSettings: LiveNotificationSettingsRepository,
    private val agentLiveNotificationManager: AgentLiveNotificationManager,
    private val approvalNotificationSettings: ApprovalNotificationSettingsRepository,
    private val agentApprovalNotificationManager: AgentApprovalNotificationManager,
    private val subAgentEventBus: SubAgentEventBus,
    private val agentNotificationCenter: AgentNotificationCenter,
    private val agentDefinitionRepository: AgentDefinitionRepository,
    private val todoItemDao: TodoItemDao,
    val fileAccess: FileAccessProvider,
    private val fileChangeHub: FileChangeHub,
    private val executionModeHolder: ExecutionModeHolder,
    private val workspaceRepository: WorkspaceRepository,
    private val agentRunManager: AgentRunManager,
    private val workflowRegistry: AgentWorkflowRegistry,
    private val externalSessionStore: ExternalSessionStore,
    private val externalSessionService: ExternalSessionService,
    private val providerRepository: com.mini.bot.feature.settings.domain.repository.AIProviderRepository,
    private val cloudBrowserBridge: com.mini.bot.feature.cloud.data.CloudBrowserBridge,
    private val externalSessionQuestionService: ExternalSessionQuestionService,
    private val pluginObservations: PluginObservationEvents,
    @param:ApplicationContext private val context: Context
) : ViewModel(), SlashCommandContext {

    private val streamingAssistantOwner = Any()
    private val _currentSessionId = MutableStateFlow<String?>(null)

    /** 云端会话数据源；打开云端会话后聊天页改读它的消息流，本地逻辑不受影响。 */
    private val cloudChat by lazy { CloudChatController(context, viewModelScope, cloudBrowserBridge) }

    val cloudState: StateFlow<CloudChatState> get() = cloudChat.state

    /**
     * 聊天页当前的会话 id：云端会话优先。云端消息不落 Room，页面用它判断「消息是否已就绪」，
     * 因此这里必须切到云会话 id，否则云端会话永远停在加载态。
     */
    val currentSessionId: StateFlow<String?> = kotlinx.coroutines.flow.combine(
        _currentSessionId,
        cloudChat.state,
    ) { local, cloud -> cloud.session?.id ?: local }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val _isLoadingSessions = MutableStateFlow(false)
    val isLoadingSessions: StateFlow<Boolean> = _isLoadingSessions.asStateFlow()
    private var restoreSavedSessionOnInitialWorkspace = false
    private var restoreSavedSessionConfigured = false
    @Volatile
    private var pendingInitialWorkspace: Workspace? = null

    fun configureSavedSessionRestore(restoreSavedSession: Boolean) {
        if (restoreSavedSessionConfigured) return
        restoreSavedSessionConfigured = true
        restoreSavedSessionOnInitialWorkspace = restoreSavedSession
        pendingInitialWorkspace?.let { workspace ->
            pendingInitialWorkspace = null
            applyCurrentWorkspace(workspace)
        }
    }

    private fun updateSelectedSessionId(sessionId: String?) {
        val previous = _currentSessionId.value
        agentRunManager.setSelectedLocalSession(streamingAssistantOwner, sessionId)
        _currentSessionId.value = sessionId
        if (sessionId != null) pluginObservations.sessionSelected(previous, sessionId)
    }

    override fun onCleared() {
        agentRunManager.setSelectedLocalSession(streamingAssistantOwner, null)
        com.mini.bot.feature.cloud.notification.CloudNotificationBus.detach()
        super.onCleared()
    }

    val externalSessionGroups: StateFlow<List<ExternalSessionGroup>> = externalSessionStore.groups

    private val _activeExternalSession = MutableStateFlow<ExternalSessionSummary?>(null)
    val activeExternalSession: StateFlow<ExternalSessionSummary?> = _activeExternalSession.asStateFlow()

    private val _externalMessagesState = MutableStateFlow(
        ChatMessagesState(null, emptyList(), loaded = false)
    )
    @Volatile
    private var externalRawMessages: List<ExternalSessionMessage> = emptyList()
    private var externalNextCursor: kotlinx.serialization.json.JsonElement? = null
    private var externalLoadJob: Job? = null
    @Volatile
    private var externalWatchJob: Job? = null
    @Volatile
    private var externalWatchState: ExternalSessionWatchState? = null
    @Volatile
    private var externalSelectionGeneration = 0L
    private var localSessionIdBeforeExternal: String? = null

    val pluginThinkingLabel: StateFlow<String?> = combine(
        _activeExternalSession,
        externalSessionStore.thinking
    ) { active, thinkingMap ->
        active?.let { thinkingMap[it.id] }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val currentSessionTodoItems: StateFlow<List<TodoItem>> = combine(
        _currentSessionId,
        cloudChat.state,
    ) { id, cloud ->
        // 云端会话不写入本地 currentSessionId，不能靠 id 相等判断；以当前云会话是否存在为准。
        if (cloud.session != null) {
            Triple(cloud.session.id, true, cloud.todos)
        } else {
            Triple(id, false, emptyList())
        }
    }.flatMapLatest { (id, isCloud, cloudTodos) ->
        if (id.isNullOrBlank()) {
            flowOf(emptyList())
        } else if (isCloud) {
            flowOf(cloudTodos.map { it.toTodoItem(id) })
        } else {
            todoItemDao.getBySession(id).map { entities -> entities.map { it.toDomain() } }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val agentStates: StateFlow<Map<String, AgentUIState>> = agentRunManager.agentStates

    val completedSessions: StateFlow<Set<String>> = agentRunManager.completedSessions

    val subAgentCards: StateFlow<Map<String, SubAgentCardState>> = combine(
        agentRunManager.subAgentCards,
        cloudChat.state,
    ) { local, cloud -> local + cloud.subAgentCards }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val agentState: StateFlow<AgentUIState> = combine(
        _currentSessionId,
        agentRunManager.agentStates
    ) { id, states ->
        if (id == null) AgentUIState.Idle else (states[id] ?: AgentUIState.Idle)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AgentUIState.Idle)

    private val _messageLimit = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val defaultLimit = 30
    private val loadedMessageLimits = mutableMapOf<String, Int>()

    /** 聊天记录搜索：命中条数上限、输入防抖、片段上下文宽度、定位时预留的分页余量。 */
    private val chatSearchLimit = 50
    private val chatSearchDebounceMs = 300L
    private val snippetContext = 40
    private val messageLimitMargin = 5

    /**
     * 各会话各自的输入草稿，按会话区分持久化到磁盘：进程重启后草稿依然保留。
     * 以前是全局单一一份，在 A 打了半截话切到 B 那半截话会跟着跑过去。
     */
    private val draftPrefs = context.getSharedPreferences("agent_input_drafts", Context.MODE_PRIVATE)
    private val _inputDrafts = MutableStateFlow<Map<String, String>>(
        draftPrefs.all.mapNotNull { (k, v) ->
            (v as? String)?.takeIf { it.isNotEmpty() }?.let { k to it }
        }.toMap()
    )

    /**
     * 草稿归属的会话键：云端会话没有本地 sessionId，用 `cloud:<会话 id>` 单独占一格。
     * 若沿用本地 id，停在云端时（尤其本地会话为空）输入的字写不进草稿，
     * 输入框看着有字、发送按钮却始终是禁用态。
     */
    private val draftKey: StateFlow<String?> = combine(_currentSessionId, cloudChat.state) { local, cloud ->
        cloud.session?.id?.let { "cloud:$it" } ?: local
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val inputDraft: StateFlow<String> = draftKey
        .flatMapLatest { id ->
            if (id == null) flowOf("") else _inputDrafts.map { it[id].orEmpty() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    fun updateInputDraft(text: String) {
        val id = draftKey.value ?: return
        val editor = draftPrefs.edit()
        if (text.isEmpty()) {
            _inputDrafts.value = _inputDrafts.value - id
            editor.remove(id)
        } else {
            _inputDrafts.value = _inputDrafts.value + (id to text)
            editor.putString(id, text)
        }
        editor.apply()
    }

    fun clearInputDraft() {
        val id = draftKey.value ?: return
        _inputDrafts.value = _inputDrafts.value - id
        draftPrefs.edit().remove(id).apply()
        updateAttachmentDraft(emptyList(), id)
    }

    private val attachmentDraftPrefs = context.getSharedPreferences("agent_input_attachment_drafts", Context.MODE_PRIVATE)
    private val attachmentDraftJson = Json { ignoreUnknownKeys = true }
    private val _attachmentDrafts = MutableStateFlow<Map<String, List<PendingUploadAttachment>>>(emptyMap())
    internal val attachmentDraft: StateFlow<List<PendingUploadAttachment>> = draftKey
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else _attachmentDrafts.map { it[id].orEmpty() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        // 云端后台通知要读到当前打开会话的实时工具名，才能说「正在写文件」而不是「正在思考」。
        com.mini.bot.feature.cloud.notification.CloudNotificationBus.attach { cloudChat.state.value }
        // 云端轮次在跑时编辑器同样只读：模型正在写工作区，人手同时改会打架。
        viewModelScope.launch {
            cloudChat.state.map { it.running }.distinctUntilChanged().collect { running ->
                activityGate.setCloudSessionRunning(running)
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val restored = attachmentDraftPrefs.all.mapNotNull { (k, v) ->
                val raw = (v as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val list = runCatching {
                    attachmentDraftJson.decodeFromString<List<AgentAttachment>>(raw)
                }.getOrNull()?.map { it.toPendingAttachment() }
                list?.takeIf { it.isNotEmpty() }?.let { k to it }
            }.toMap()
            if (restored.isNotEmpty()) {
                _attachmentDrafts.update { current -> restored + current }
            }
        }
    }

    internal fun updateAttachmentDraft(
        attachments: List<PendingUploadAttachment>,
        sessionId: String? = draftKey.value
    ) {
        val id = sessionId ?: return
        val editor = attachmentDraftPrefs.edit()
        if (attachments.isEmpty()) {
            _attachmentDrafts.value = _attachmentDrafts.value - id
            editor.remove(id)
        } else {
            _attachmentDrafts.value = _attachmentDrafts.value + (id to attachments)
            editor.putString(id, attachmentDraftJson.encodeToString(attachments.toAgentAttachments()))
        }
        editor.apply()
    }

    internal fun addAttachmentDraft(
        attachment: PendingUploadAttachment,
        sessionId: String? = draftKey.value
    ) {
        val id = sessionId ?: return
        val next = _attachmentDrafts.value[id].orEmpty() + attachment
        updateAttachmentDraft(next, id)
    }

    internal fun removeAttachmentDraft(
        index: Int,
        sessionId: String? = draftKey.value
    ) {
        val id = sessionId ?: return
        val current = _attachmentDrafts.value[id].orEmpty()
        if (index !in current.indices) return
        updateAttachmentDraft(current.filterIndexed { i, _ -> i != index }, id)
    }

    /**
     * 工具调用（分组头与单条工具卡片）的手动展开态：key = 分组 key（`toolgroup:<组内首条消息 id>`）
     * 或单条消息 id。
     *
     * 放在 ViewModel 而不是组合里：窄窗下打开设置 / 终端 / Git / 编辑器都是全屏路由，聊天页整棵
     * 组合被 dispose，`remember` 的 map 与按 message.id 的 remember 会一起丢——展开过的工具
     * 一离开视线（滚出屏幕被回收、切页返回）就缩回默认态。这里按 App 进程的内存保留，
     * 会话间互不影响（key 取消息 id，全局唯一），不落盘。
     */
    val toolExpansionOverrides = mutableStateMapOf<String, Boolean>()

    /** 记录一次手动展开/收起（取值由调用方按当前可见态取反后传入）。 */
    fun setToolExpanded(key: String, expanded: Boolean) {
        toolExpansionOverrides[key] = expanded
    }

    /**
     * 整轮任务折叠（外层「执行中 / 已完成」头）的手动展开态：key = `turn:<轮首消息 id>`。
     *
     * 与 [toolExpansionOverrides] 同款：按 App 进程内存保留、不落盘。没记录时按「末轮运行中默认展开、
     * 其余默认收起」推默认值（见 AIChatPanel.buildChatItems 的 activeTurnKey）；一旦用户手动点过，
     * 就以其选择为准，任务完成自动收起也不会覆盖它。
     */
    val turnExpansionOverrides = mutableStateMapOf<String, Boolean>()

    val turnMessageKeys: MutableMap<String, MutableMap<String, String>> =
        object : LinkedHashMap<String, MutableMap<String, String>>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, MutableMap<String, String>>?
            ): Boolean = size > MAX_CACHED_TURN_KEY_SESSIONS
        }

    /** 记录一次整轮折叠的手动展开/收起。 */
    fun setTurnExpanded(key: String, expanded: Boolean) {
        turnExpansionOverrides[key] = expanded
    }

    /**
     * 思考过程展开态的手动选择：key = 助手消息 id。与 [toolExpansionOverrides] 同款（进程内存、不落盘），
     * 使思考卡片划出视口回收、切页返回后仍保持展开/收起。
     */
    val reasoningExpansionOverrides = mutableStateMapOf<String, Boolean>()
    val reasoningScrollStates: MutableMap<String, androidx.compose.foundation.lazy.LazyListState> =
        object : LinkedHashMap<String, androidx.compose.foundation.lazy.LazyListState>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, androidx.compose.foundation.lazy.LazyListState>?
            ): Boolean = size > MAX_REASONING_SCROLL_STATES
        }

    /** 记录一次思考卡片的展开/收起。 */
    fun setReasoningExpanded(messageId: String, expanded: Boolean) {
        reasoningExpansionOverrides[messageId] = expanded
    }

    /** 思考过程耗时（毫秒）：key = 助手消息 id。记录流式思考的实际耗时，供落库后的卡片展示一位小数秒数。 */
    val reasoningDurations = mutableStateMapOf<String, Long>()

    fun loadMoreMessages() {
        val ext = _activeExternalSession.value
        if (ext != null) {
            loadMoreExternalMessages(ext)
            return
        }
        val sid = _currentSessionId.value ?: return
        val state = messagesState.value
        if (state.sessionId != sid || !state.loaded || !state.hasMore) return
        val currentLimit = _messageLimit.value[sid] ?: defaultLimit
        if (loadedMessageLimits[sid] != currentLimit) return
        // 按当前上限的一定比例递增：一轮长过程折叠后可见项很少，定步长 30 条要连续补载很多次才能翻过它。
        // 单次步长封顶 90：每次补载都要重查、重转换并重建列表，步长随上限无界增长会让单次卡顿越来越长。
        _messageLimit.value = _messageLimit.value + (sid to (currentLimit + (currentLimit / 2).coerceIn(30, 90)))
    }

    /** 容器初始化实时进度（解压/部署/装包），AI 页底部气泡展示。 */
    val containerInit: StateFlow<ContainerInitState> = containerEngine.initProgress

    private data class PendingFollowSession(
        val ref: WorkspaceRef,
        val workspacePath: String,
        val sessionId: String,
        val messageId: String?
    )

    @Volatile
    private var pendingFollowSession: PendingFollowSession? = null

    /** 组内新建：切区落地后再创建会话，避免用旧工作区路径落库。 */
    @Volatile
    private var pendingNewSessionWorkspace: Pair<WorkspaceRef, String>? = null

    fun prepareFollowSession(workspaceRef: WorkspaceRef, workspacePath: String, sessionId: String, messageId: String? = null) {
        if (workspacePath.isBlank() || sessionId.isBlank()) return
        pendingNewSessionWorkspace = null
        val focus = _workspaceFocus.value
        if (focus.path == workspacePath && focus.ref == workspaceRef) {
            pendingFollowSession = null
            selectSession(sessionId)
            if (messageId != null) revealChatMessage(sessionId, messageId)
            return
        }
        pendingFollowSession = PendingFollowSession(workspaceRef, workspacePath, sessionId, messageId)
        leaveExternalSessionForLocalSwitch()
    }

    fun prepareNewSessionInWorkspace(workspaceRef: WorkspaceRef, workspacePath: String) {
        if (workspacePath.isBlank()) return
        pendingFollowSession = null
        val focus = _workspaceFocus.value
        if (focus.ref == workspaceRef && focus.path == workspacePath) {
            newSession()
            return
        }
        pendingNewSessionWorkspace = workspaceRef to workspacePath
        leaveExternalSessionForLocalSwitch()
    }

    /** 若当前选中的本地会话已在会话管理页被删除或移走，切到当前工作区其余会话或补建空会话。 */
    fun ensureCurrentSessionStillInWorkspace() = viewModelScope.launch {
        if (_containerTarget.value != null) return@launch
        if (_activeExternalSession.value != null) return@launch
        val focus = _workspaceFocus.value
        val ref = focus.ref ?: return@launch
        if (focus.path.isBlank()) return@launch
        val curId = _currentSessionId.value
        if (curId != null) {
            val cur = sessionUseCase.getSessionById(curId)
            val scope = currentQueryScope()
            if (cur != null && scope != null && scope.belongsTo(cur, ref, focus.path)) return@launch
        }
        val nextId = workspaceSessionsSnapshot(focus).firstOrNull { it.parentId == null }?.id
            ?: createAndUpsertSession(ref, focus.path)
        updateSelectedSessionId(nextId)
    }

    private data class WorkspaceFocus(val ref: WorkspaceRef?, val path: String)

    private val _workspaceFocus = MutableStateFlow(WorkspaceFocus(null, ""))
    private val _currentWorkspaceModel = MutableStateFlow<Workspace?>(null)
    private val _currentWorkspace = MutableStateFlow("")

    private fun applyCurrentWorkspace(workspace: Workspace) {
        val focus = WorkspaceFocus(workspace.ref, workspace.path)
        if (_workspaceFocus.value == focus && _currentWorkspaceModel.value?.ref == workspace.ref) return
        updateSelectedSessionId(null)
        _isLoadingSessions.value = true
        _currentWorkspaceModel.value = workspace
        _workspaceFocus.value = focus
        _currentWorkspace.value = workspace.path
        // 搜索限定当前后端可见工作区；切区后旧结果无意义。
        _chatSearchQuery.value = ""
    }

    /** 切后端期间 current 会短暂为 null：清空焦点，避免把旧路径套到新后端上读文件。 */
    private fun clearCurrentWorkspace() {
        if (_workspaceFocus.value.path.isBlank() && _currentWorkspaceModel.value == null) return
        updateSelectedSessionId(null)
        _isLoadingSessions.value = true
        _currentWorkspaceModel.value = null
        _workspaceFocus.value = WorkspaceFocus(null, "")
        _currentWorkspace.value = ""
        _chatSearchQuery.value = ""
    }

    private data class WorkspaceQueryScope(
        val instanceId: String,
        val workspaceIds: List<String>,
        /** 仅包含在当前后端内 path 唯一的工作区，legacy 记录可无歧义归属。 */
        val legacyPaths: List<String>
    )

    private fun buildQueryScope(workspaces: List<Workspace>, focus: WorkspaceFocus): WorkspaceQueryScope? {
        val instanceId = focus.ref?.backendInstanceId
            ?: workspaces.firstOrNull()?.ref?.backendInstanceId
            ?: return null
        val visible = workspaces.filter { it.ref.backendInstanceId == instanceId }
        if (visible.isEmpty()) return null
        return WorkspaceQueryScope(
            instanceId = instanceId,
            workspaceIds = visible.map { it.id }.distinct(),
            legacyPaths = visible.groupBy { it.path }.filterValues { it.size == 1 }.keys.toList()
        )
    }

    private fun currentQueryScope(): WorkspaceQueryScope? =
        buildQueryScope(workspaceRepository.workspaces.value, _workspaceFocus.value)

    private fun WorkspaceQueryScope.belongsTo(
        entity: ChatSessionEntity,
        ref: WorkspaceRef?,
        path: String
    ): Boolean = (ref != null && entity.workspaceRef == ref) ||
        (entity.backendInstanceId == null && entity.workspaceId == null &&
            entity.workspacePath == path && path in legacyPaths)

    private fun WorkspaceQueryScope.legacyIn(): List<String> = legacyPaths.ifEmpty { listOf(LEGACY_NONE_PATH) }

    /** 当前后端可见工作区的根会话快照，供启动/切区选择最近、空会话。 */
    private suspend fun workspaceSessionsSnapshot(focus: WorkspaceFocus): List<ChatSessionEntity> {
        val scope = buildQueryScope(workspaceRepository.workspaces.value, focus) ?: return emptyList()
        return chatSessionDao.getAllSessionsByBackendWorkspacesOnce(
            scope.instanceId,
            scope.workspaceIds,
            scope.legacyIn()
        ).filter { it.parentId == null && scope.belongsTo(it, focus.ref, focus.path) }
    }

    /** 指定会话是否属于目标工作区（根/子代理均可）；legacy 仅在路径无歧义时通过。 */
    private suspend fun sessionInWorkspace(focus: WorkspaceFocus, sessionId: String): ChatSessionEntity? {
        val scope = buildQueryScope(workspaceRepository.workspaces.value, focus) ?: return null
        val entity = chatSessionDao.getById(sessionId) ?: return null
        return entity.takeIf { scope.belongsTo(it, focus.ref, focus.path) }
    }

    /** 每个工作区首次进入时回收多余空会话；避免重复扫描覆盖运行中的新会话。 */
    private val recycledWorkspaceKeys = mutableSetOf<String>()

    /** 当前后端所有可见工作区的会话（root + 子代理）。 */
    private val backendSessionEntities: StateFlow<List<ChatSessionEntity>> =
        combine(workspaceRepository.workspaces, _workspaceFocus) { workspaces, focus ->
            buildQueryScope(workspaces, focus)
        }
            .distinctUntilChanged()
            .flatMapLatest { scope ->
                if (scope == null) flowOf(emptyList())
                else chatSessionDao.getAllSessionsByBackendWorkspaces(
                    scope.instanceId,
                    scope.workspaceIds,
                    scope.legacyIn()
                )
            }
            .onEach { _isLoadingSessions.value = false }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 侧边栏按当前执行后端的工作区分组，组内为根会话。 */
    val workspaceSessionGroups: StateFlow<List<WorkspaceSessionGroup>> =
        combine(
            workspaceRepository.workspaces,
            _workspaceFocus,
            backendSessionEntities
        ) { workspaces, focus, entities ->
            val scope = buildQueryScope(workspaces, focus)
            val roots = entities.filter { it.parentId == null }
            val focusInstance = focus.ref?.backendInstanceId
            val visibleWorkspaces = if (focusInstance == null) workspaces
            else workspaces.filter { it.ref.backendInstanceId == focusInstance }
            visibleWorkspaces.sortedWith(
                compareBy<Workspace> { it.name.lowercase() }.thenBy { it.id }
            ).map { ws ->
                WorkspaceSessionGroup(
                    ref = ws.ref,
                    name = ws.name,
                    path = ws.path,
                    available = ws.available,
                    sessions = if (scope == null) emptyList() else roots
                        .filter { scope.belongsTo(it, ws.ref, ws.path) }
                        .map { it.toDomain() }
                )
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val sessions: StateFlow<List<ChatSession>> =
        combine(workspaceSessionGroups, _workspaceFocus) { groups, focus ->
            groups.firstOrNull { it.ref == focus.ref }?.sessions.orEmpty()
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * 所有根会话的子代理，按父会话 id 分组，供侧边栏会话行就地展开。
     * 查询覆盖当前后端所有可见工作区，一次读完避免逐行订阅。
     */
    val subSessionsByParent: StateFlow<Map<String, List<ChatSession>>> =
        backendSessionEntities.map { list ->
            list.filter { it.parentId != null }
                .groupBy({ it.parentId!! }, { it.toDomain() })
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    // ── 聊天记录全局搜索（限当前后端可见工作区）──
    private val _chatSearchQuery = MutableStateFlow("")
    val chatSearchQuery: StateFlow<String> = _chatSearchQuery.asStateFlow()

    /** 待定位的消息（会话 id to 消息 id）；聊天页滚动到位或确认无法定位后消费清除。 */
    private val _pendingScrollMessage = MutableStateFlow<Pair<String, String>?>(null)
    val pendingScrollMessage: StateFlow<Pair<String, String>?> = _pendingScrollMessage.asStateFlow()

    /**
     * 搜索状态：当前后端可见工作区与关键词变化时防抖后查询，命中映射为带片段的 UI 模型。
     * 查询走 IO 调度器，避免 LIKE 全表扫描卡住主线程。
     */
    val chatSearchState: StateFlow<ChatSearchState> =
        combine(
            workspaceRepository.workspaces,
            _workspaceFocus,
            _chatSearchQuery
        ) { workspaces, focus, query -> Triple(workspaces, focus, query) }
            .debounce(chatSearchDebounceMs)
            .flatMapLatest { (workspaces, focus, query) ->
                val keyword = query.trim()
                val scope = buildQueryScope(workspaces, focus)
                if (scope == null || keyword.isEmpty()) {
                    flowOf(ChatSearchState(query = query))
                } else {
                    flow {
                        emit(ChatSearchState(query = query, loading = true))
                        val hits = withContext(Dispatchers.IO) {
                            agentMessageDao.searchInBackendWorkspaces(
                                scope.instanceId,
                                scope.workspaceIds,
                                scope.legacyIn(),
                                escapeLike(keyword),
                                chatSearchLimit
                            ).map { m ->
                                ChatSearchHit(
                                    sessionId = m.sessionId,
                                    sessionTitle = m.sessionTitle,
                                    messageId = m.messageId,
                                    snippet = buildSnippet(m.content, keyword),
                                    timestamp = m.timestamp,
                                    workspaceRef = m.backendInstanceId?.let { backend ->
                                        m.workspaceId?.let { workspaceId -> WorkspaceRef(backend, workspaceId) }
                                    },
                                    workspacePath = m.workspacePath
                                )
                            }
                        }
                        emit(ChatSearchState(query = query, hits = hits))
                    }
                }
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ChatSearchState())

    fun updateChatSearchQuery(query: String) {
        _chatSearchQuery.value = query
    }

    fun clearChatSearch() {
        _chatSearchQuery.value = ""
        _pendingScrollMessage.value = null
    }

    private fun revealChatMessage(sessionId: String, messageId: String) = viewModelScope.launch {
        val needed = withContext(Dispatchers.IO) {
            val message = agentMessageDao.getMessageById(messageId)?.takeIf { it.sessionId == sessionId }
                ?: return@withContext null
            agentMessageDao.countMessagesFromTimestamp(sessionId, message.timestamp) + messageLimitMargin
        } ?: return@launch
        if (_currentSessionId.value != sessionId) return@launch
        val current = _messageLimit.value[sessionId] ?: defaultLimit
        if (needed > current) _messageLimit.value = _messageLimit.value + (sessionId to needed)
        _pendingScrollMessage.value = sessionId to messageId
    }

    fun consumePendingScroll() {
        _pendingScrollMessage.value = null
    }

    /**
     * 从右侧导航条跳到某条用户消息：先把分页上限抬到足以包含它，再登记待定位消息。
     * 与搜索跳转同一条路径，因此目标消息在尚未加载的历史里也能一次到位。
     */
    fun openNavigationAnchor(messageId: String, timestamp: Long) {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            val needed = withContext(Dispatchers.IO) {
                agentMessageDao.countMessagesFromTimestamp(sid, timestamp)
            } + messageLimitMargin
            val current = _messageLimit.value[sid] ?: defaultLimit
            if (needed > current) {
                _messageLimit.value = _messageLimit.value + (sid to needed)
            }
            _pendingScrollMessage.value = sid to messageId
        }
    }

    /** 转义 LIKE 通配符，配合 SQL 里的 ESCAPE '!'（转义字符本身需最先处理）。 */
    private fun escapeLike(raw: String): String =
        raw.replace("!", "!!").replace("%", "!%").replace("_", "!_")

    /** 以命中词为中心截取片段：折叠换行空白，两端按需加省略号；未命中时退回开头一段。 */
    private fun buildSnippet(content: String, keyword: String): String {
        val flat = content.replace(Regex("\\s+"), " ").trim()
        val index = flat.indexOf(keyword, ignoreCase = true)
        if (index < 0) return flat.take(snippetContext * 2)
        val start = (index - snippetContext).coerceAtLeast(0)
        val end = (index + keyword.length + snippetContext).coerceAtMost(flat.length)
        return buildString {
            if (start > 0) append('\u2026')
            append(flat, start, end)
            if (end < flat.length) append('\u2026')
        }
    }

    /** 文件树「+」添加的本机文件夹记录：宿主真实路径 + 目录选择器 URI。 */
    @Serializable
    private data class LocalFolderPref(val hostPath: String, val uri: String)

    /** 本机文件夹根的持久化（重启保留）。 */
    private val localFolderPrefs =
        context.getSharedPreferences("file_tree_local_folders", Context.MODE_PRIVATE)

    /** 文件树「+」添加的本机文件夹根，按添加顺序排在容器根之后。 */
    private val _localFolders = MutableStateFlow(readLocalFolders())

    /** 侧边栏「文件」Tab 已展开的目录集合（容器路径）。含工作区根：根也可折叠，默认展开；按工作区持久化。 */
    private val _expandedPaths = MutableStateFlow(setOf(WorkspacePathMapper.CONTAINER_ROOT))

    /** 文件树展开状态按工作区 ref 持久化（同一 path 跨后端实例隔离）；旧版仅 path 的记录继续读取。 */
    private val expansionPrefs = context.getSharedPreferences("file_tree_expansion", Context.MODE_PRIVATE)

    private fun expansionKey(scope: BrowseScope): String? {
        if (scope.cloudProfileId != null) {
            return "cloud:${scope.cloudProfileId}:${scope.cloudWorkspaceId.orEmpty()}"
        }
        return scope.ref?.stableKey ?: scope.workspace.takeIf { it.isNotBlank() }
    }

    /** 读取某工作区作用域持久化的展开集；无记录时默认只展开工作区根。 */
    private fun loadExpansion(scope: BrowseScope): Set<String> {
        val key = expansionKey(scope) ?: return setOf(WorkspacePathMapper.CONTAINER_ROOT)
        val saved = expansionPrefs.getStringSet(key, null)
            ?: scope.ref?.let { expansionPrefs.getStringSet(scope.workspace, null) }
        return saved?.toSet() ?: setOf(WorkspacePathMapper.CONTAINER_ROOT)
    }

    /** 持久化当前工作区作用域的展开集（传新集合副本，SharedPreferences 禁止复用已存实例）。 */
    private fun saveExpansion(scope: BrowseScope?, paths: Set<String>) {
        val key = scope?.let(::expansionKey)?.takeIf { it.isNotBlank() } ?: return
        expansionPrefs.edit().putStringSet(key, HashSet(paths)).apply()
    }
    val expandedPaths: StateFlow<Set<String>> = _expandedPaths.asStateFlow()

    /** 正在展开、等待列目录返回的目录路径（远程 SSH 下 listFiles 可能耗时数秒）；UI 在该行显示等待动画。 */
    private val _expandingPath = MutableStateFlow<String?>(null)
    val expandingPath: StateFlow<String?> = _expandingPath.asStateFlow()

    /** 正在执行写操作（新建/重命名/删除/复制/移动）的条目路径集合；UI 在对应行与工具栏显示等待动画。 */
    private val _fileOpPaths = MutableStateFlow<Set<String>>(emptySet())
    val fileOpPaths: StateFlow<Set<String>> = _fileOpPaths.asStateFlow()

    /** 当前可见文件树；由 [browseCommands] 串行驱动的增量构建更新，不再随展开/折叠整树重读。 */
    private val _browseState = MutableStateFlow<FileBrowseState>(FileBrowseState.Loading)

    /** UI 是否有人在看文件树（[browseState] 的订阅生命周期）；为假时停掉全部目录监听。 */
    @Volatile
    private var browseSubscribed = false

    /**
     * 扁平化的可见文件树。只在侧边栏有订阅时工作：退到后台 5 秒后停掉 inotify 与兜底轮询，
     * 回到前台整树重读一次（后台期间目录可能已被改过）。
     */
    val browseState: StateFlow<FileBrowseState> = _browseState
        .onStart {
            browseSubscribed = true
            sendBrowse(BrowseReload(full = true))
        }
        .onCompletion {
            browseSubscribed = false
            sendBrowse(BrowseReload())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FileBrowseState.Loading)

    /**
     * 文件树目录列表的缓存（容器路径 → 已去重排序的条目）。文件树只在这里读盘/走网络：
     * 展开一个目录只重读它自己，折叠只按缓存重算可见节点，写操作只重读受影响的父目录。
     *
     * 缓存与监听状态只在 [browseCommandLoop] 所在协程里读写；对外方法只投递命令，不直接碰缓存。
     */
    private val browseListings = HashMap<String, List<FileEntry>>()

    /** 最近一次读取失败的目录 → 原因；成功后移除。行内标红用它，工作区根读不到且没有旧列表时整 tab 报错。 */
    private val browseDirErrors = HashMap<String, String?>()

    /** 已失效、下次访问要重读的目录；[browseDirtyAll] 为真时整树重读（手动刷新、切工作区）。 */
    private val browseDirtyDirs = mutableSetOf<String>()
    private var browseDirtyAll = false

    /** 工作区根 .gitignore 的模式缓存：随工作区根目录一起重读，展开子目录时无需再读。 */
    private var browseIgnorePatterns: List<String> = emptyList()

    /** 已展开目录 → 变更监听协程；展开集变化时按需增删，不整体重挂。 */
    private val browseWatchJobs = HashMap<String, Job>()

    /**
     * 文件树作用域：工作区 ref / 路径 / 容器 profile / 执行后端及其环境能力。任一变化，目录内容就是另一批文件，
     * 缓存要丢弃重读（展开集按工作区 ref 各自持久化）。
     */
    private data class BrowseScope(
        val ref: WorkspaceRef?,
        val workspace: String,
        val workspaceModel: Workspace?,
        val backend: ExecutionBackend,
        val profileId: String,
        val cloudProfileId: String?,
        val cloudWorkspaceId: String?,
        val backendId: String,
        val environmentCacheKey: String,
        val isRemote: Boolean,
        val fileWatch: Boolean
    )

    /** 云端文件页当前指向的容器 + 工作区；null 表示本地容器视图。 */
    private data class CloudBrowseTarget(
        val profileId: String,
        val profileName: String,
        val workspaceId: String,
        val workspaceName: String,
    )

    private val cloudPrefs = CloudSessionPrefs(context)

    /**
     * 直接以持久化的容器初始化：进程被杀后重开，侧边栏仍停在同一个云端容器。
     * 放在消息流之前声明，保证 [messagesState] 构造时能读到已初始化的容器状态。
     */
    private val _containerTarget = MutableStateFlow(
        cloudPrefs.containerProfileId()?.let { CloudContainerTarget(it, cloudPrefs.containerName()) }
    )

    /** 当前浏览的容器：null 为本地容器，非空为某个云端容器（按 profileId 区分）。 */
    val containerTarget: StateFlow<CloudContainerTarget?> = _containerTarget.asStateFlow()

    private val _cloudBrowseTarget = MutableStateFlow(
        cloudPrefs.containerProfileId()?.let {
            CloudBrowseTarget(it, cloudPrefs.containerName(), "", "")
        }
    )

    private var browseScope: BrowseScope? = null
    private var browseContainerRoot: FileTreeRoot.Container? = null

    /** 文件树命令：重读 [paths] 或整树（[full]）后重算可见节点；两者皆空时只按缓存重排（折叠）。
     *  命令携带发起时的 [scope]，切区后旧命令直接丢弃，避免把 A 的目录读取结果画到 B。 */
    private data class BrowseReload(
        val paths: Set<String> = emptySet(),
        val full: Boolean = false,
        val scope: BrowseScope? = null
    )

    private val browseCommands = Channel<BrowseReload>(Channel.UNLIMITED)

    private fun sendBrowse(reload: BrowseReload) {
        browseCommands.trySend(reload.copy(scope = browseScope))
    }

    /** 工作区 / 容器 profile / 执行后端，附带容器根节点的显示信息。 */
    private val browseScopeFlow: Flow<Pair<BrowseScope, FileTreeRoot.Container>> = combine(
        _currentWorkspaceModel,
        containerSettingsRepository.activeProfileFlow,
        executionModeHolder.activeBackend,
        containerOsDetector.osMap,
        _cloudBrowseTarget
    ) { workspace, profile, backend, osMap, cloud ->
        val isBuiltinBackend = backend.id == ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID ||
            backend.id == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
        val effectiveProfileId = if (isBuiltinBackend) profile.id else backend.id
        BrowseScope(
            ref = workspace?.ref,
            workspace = workspace?.path.orEmpty(),
            workspaceModel = workspace,
            backend = backend,
            profileId = effectiveProfileId,
            cloudProfileId = cloud?.profileId,
            cloudWorkspaceId = cloud?.workspaceId,
            backendId = backend.id,
            environmentCacheKey = if (cloud != null) "cloud:${cloud.profileId}:${cloud.workspaceId}" else backend.environmentCacheKey(),
            isRemote = cloud != null || backend.capabilities.isRemoteEnvironment,
            fileWatch = cloud == null && backend.capabilities.fileWatch
        ) to FileTreeRoot.Container(
            label = if (isBuiltinBackend) profile.name else backend.displayName,
            osId = if (isBuiltinBackend) osMap[profile.id] else null,
            remote = backend.capabilities.isRemoteEnvironment
        )
    }

    /**
     * 串行执行文件树命令。一轮里排队的命令先合并：同一目录的连续事件只重读一次，整树刷新吞掉其余命令。
     * 读目录本地是阻塞 IO、远程是网络调用，整个循环跑 IO 调度器。
     */
    private suspend fun browseCommandLoop() {
        while (true) {
            val first = browseCommands.receive()
            if (first.scope == null || first.scope != browseScope) continue
            var full = first.full
            val paths = first.paths.toMutableSet()
            while (true) {
                val next = browseCommands.tryReceive().getOrNull() ?: break
                if (next.scope != first.scope) continue
                full = full || next.full
                paths += next.paths
            }
            // 作用域/工作区还没就绪：等 browseScopeFlow 自己的整树命令
            val scope = browseScope ?: continue
            if (scope.workspace.isBlank()) continue
            // 无人订阅（退到后台）：停掉目录监听，下次可见时由 onStart 的整树命令重读
            if (!browseSubscribed) {
                syncBrowseWatches()
                continue
            }
            withContext(BackendExecutionContext.bind(scope.backend, scope.workspaceModel)) {
                if (full) {
                    browseListings.clear()
                    browseDirErrors.clear()
                    browseDirtyDirs.clear()
                    browseDirtyAll = true
                    browseIgnorePatterns = emptyList()
                } else {
                    browseDirtyDirs += paths
                }
                publishBrowseNodes()
            }
            val expanding = _expandingPath.value
            if (expanding != null && (full || expanding in paths)) _expandingPath.value = null
        }
    }

    /** 重算一次可见节点并发布；顺带清掉已消失目录的展开状态与监听。 */
    private fun publishBrowseNodes() {
        val scope = browseScope
        var nodes = buildBrowseNodes() ?: return
        if (pruneBrowseExpansion()) nodes = buildBrowseNodes() ?: return
        // 组装期间作用域变了（切工作区/profile）：这批节点对应的是旧范围的目录，丢弃等整树重读
        if (scope != browseScope) return
        _browseState.value = FileBrowseState.Success(nodes)
        pruneBrowseCache()
        syncBrowseWatches()
    }

    /**
     * 按展开集把缓存里的目录条目拼成扁平节点列表，只在缓存缺失或已失效时读目录。
     * 返回 null 表示工作区根没有可用列表（已切到 [FileBrowseState.Error]）。
     */
    private fun buildBrowseNodes(): List<FileTreeNode>? {
        val expanded = _expandedPaths.value
        val cloud = _cloudBrowseTarget.value
        if (cloud != null) {
            // 云端容器切换中工作区还没解析出来时，不要退回本地工作区，否则会闪出两套环境。
            if (cloud.workspaceId.isBlank()) {
                _browseState.value = FileBrowseState.Loading
                return null
            }
            return buildCloudBrowseNodes(cloud, expanded)
        }
        val workspaceRoot = WorkspacePathMapper.CONTAINER_ROOT
        val rootExpanded = workspaceRoot in expanded
        // 折叠着的工作区根不读目录：只有一行没有内容要显示，展开时才读
        val workspaceEntries = if (rootExpanded) ensureDir(workspaceRoot) else browseListings[workspaceRoot]
        if (rootExpanded && workspaceEntries == null) {
            _browseState.value = FileBrowseState.Error(browseDirErrors[workspaceRoot])
            return null
        }
        val nodes = mutableListOf<FileTreeNode>()
        nodes += rootNode(FileTreeRoot.Workspace(), workspaceRoot, expanded, hasError = workspaceRoot in browseDirErrors)
        if (rootExpanded && workspaceEntries != null) {
            appendBrowseChildren(workspaceRoot, workspaceEntries, depth = 1, expanded = expanded, ignorePatterns = browseIgnorePatterns, relParts = emptyList(), out = nodes)
        }
        // 容器根不再进入文件页：它会让系统目录、配置目录和整个共享工作区混进当前工作区。
        // 用户添加的本机文件夹：读不到（目录被删除/未授权）时只把该行标红，不影响其它根。
        for (folder in _localFolders.value) {
            val path = WorkspacePathMapper.toLocalFolderContainerPath(folder.hostPath)
            val open = path in expanded
            val entries = if (open) ensureDir(path) else browseListings[path]
            nodes += rootNode(
                FileTreeRoot.LocalFolder(folder.hostPath), path, expanded,
                hasError = path in browseDirErrors
            )
            if (open && entries != null) {
                appendBrowseChildren(path, entries, depth = 1, expanded = expanded, ignorePatterns = emptyList(), relParts = emptyList(), out = nodes)
            }
        }
        browseDirtyAll = false
        browseDirtyDirs.clear()
        return nodes
    }

    /**
     * 云端文件树只展示当前会话绑定的工作区。容器系统根不进入文件页：
     * 它挂的是整个 profile 的 `/workspace`，会把其他工作区目录暴露出来，也会让用户误以为
     * 那些目录属于当前工作区。系统配置仍走设置页，不与工作区文件混在一起。
     */
    private fun buildCloudBrowseNodes(
        cloud: CloudBrowseTarget,
        expanded: Set<String>,
    ): List<FileTreeNode>? {
        val nodes = mutableListOf<FileTreeNode>()
        val workspaceRoot = cloudRootPath(cloud)
        val workspaceExpanded = workspaceRoot in expanded
        val workspaceEntries = if (workspaceExpanded) ensureDir(workspaceRoot) else browseListings[workspaceRoot]
        if (workspaceExpanded && workspaceEntries == null) {
            _browseState.value = FileBrowseState.Error(browseDirErrors[workspaceRoot])
            return null
        }
        nodes += rootNode(
            FileTreeRoot.Workspace(cloud.workspaceName.ifBlank { "云端工作区" }),
            workspaceRoot,
            expanded,
            hasError = workspaceRoot in browseDirErrors,
        )
        if (workspaceExpanded && workspaceEntries != null) {
            appendBrowseChildren(
                workspaceRoot, workspaceEntries, depth = 1, expanded = expanded,
                ignorePatterns = emptyList(), relParts = emptyList(), out = nodes,
            )
        }

        browseDirtyAll = false
        browseDirtyDirs.clear()
        return nodes
    }

    /**
     * 取 [path] 的目录列表：命中缓存且未失效就直接用，否则读一次。
     * 读失败时保留旧列表（若有）并登记原因，返回旧列表；没有旧列表时返回 null。
     */
    private fun ensureDir(path: String): List<FileEntry>? {
        val cached = browseListings[path]
        val dirty = browseDirtyAll || path in browseDirtyDirs
        if (cached != null && !dirty) return cached
        browseDirtyDirs -= path
        runCatching {
            // 本地路径走当前执行后端，云端路径由 DelegatingFileAccess 路由到 CloudFileAccess。
            fileAccess.listFiles(path)
        }
            .onSuccess { entries ->
                // 按名字去重：文件系统的 readdir 在 FUSE 存储（外部工作区/模拟存储）上可能重复返回同一条目，
                // AOSP 的 ReaddirHelper 亦做同样处理。同名条目会产生重复的节点 path，撞坏 LazyColumn 的 key。
                browseListings[path] = entries.distinctBy { it.name }.sortedWith(BROWSE_ORDER)
                browseDirErrors -= path
                if (path == WorkspacePathMapper.CONTAINER_ROOT) {
                    browseIgnorePatterns = loadRootGitignore(path)
                }
            }
            .onFailure { e ->
                FileLogger.w(TAG, "列目录失败: $path", e)
                browseDirErrors[path] = e.message
            }
        return browseListings[path]
    }

    /** 文件树的一个根节点行；[FileTreeNode.entry] 的 name 同时用作显示名（见 [FileTreeRoot.label]）。 */
    private fun rootNode(root: FileTreeRoot, path: String, expanded: Set<String>, hasError: Boolean = false) = FileTreeNode(
        entry = FileEntry(name = root.label, isDirectory = true, size = 0, lastModified = 0),
        path = path,
        depth = 0,
        root = root,
        isExpanded = path in expanded,
        hasError = hasError
    )

    /** 读工作区根 .gitignore（本地/远程均可）；去空行/注释/否定行，读不到则空。仅根 .gitignore，不处理嵌套。 */
    private fun loadRootGitignore(root: String): List<String> = runCatching {
        val path = "$root/.gitignore"
        if (!fileAccess.exists(path)) return emptyList()
        fileAccess.readFile(path).lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("!") }
            .map { it.removeSuffix("/") }
            .toList()
    }.getOrDefault(emptyList())

    /** 按展开集递归展开缓存里的目录条目；不在这里读盘，缺失/失效的目录交给 [ensureDir]。 */
    private fun appendBrowseChildren(
        parent: String,
        entries: List<FileEntry>,
        depth: Int,
        expanded: Set<String>,
        ignorePatterns: List<String>,
        relParts: List<String>,
        out: MutableList<FileTreeNode>
    ) {
        for (entry in entries) {
            val path = childPathPrefix(parent) + entry.name
            val parts = relParts + entry.name
            val ignored = ignorePatterns.isNotEmpty() &&
                GitIgnoreMatcher.isIgnored(ignorePatterns, parts)
            val open = entry.isDirectory && path in expanded
            if (!open) {
                out += FileTreeNode(entry, path, depth, isExpanded = false, ignored = ignored)
                continue
            }
            val children = ensureDir(path)
            out += FileTreeNode(entry, path, depth, isExpanded = true, hasError = path in browseDirErrors, ignored = ignored)
            if (children != null) appendBrowseChildren(path, children, depth + 1, expanded, ignorePatterns, parts, out)
        }
    }

    /** [path] 的父目录容器路径；各根节点返回 null。 */
    private fun parentDirOf(path: String): String? = when {
        isBrowseRoot(path) -> null
        else -> {
            val index = path.lastIndexOf('/')
            if (index <= 0) CONTAINER_FS_ROOT else path.substring(0, index)
        }
    }

    private fun cloudRootPath(cloud: CloudBrowseTarget): String =
        CloudFileAccess.cloudRoot(cloud.profileId, cloud.workspaceId)

    private fun cloudConfigPath(profileId: String): String = CloudFileAccess.configRoot(profileId)

    /** 文件树展开状态按“本地工作区 / 云端容器+工作区”分开存，切环境不会互相污染。 */
    private fun browseExpansionKey(): String {
        val cloud = _cloudBrowseTarget.value
        return if (cloud != null) cloudExpansionKey() else _currentWorkspace.value
    }

    private fun cloudExpansionKey(): String {
        val cloud = _cloudBrowseTarget.value ?: return ""
        return "cloud:${cloud.profileId}:${cloud.workspaceId}"
    }

    private fun isCloudPath(path: String): Boolean = CloudFileAccess.isCloudPath(path)

    /** 读取云端文件，供侧边栏预览；路径是文件树里的 `cloud://` 或 `cloud-config://` 虚拟路径。 */
    /** [path] 是否是文件树的根节点（工作区 / 云端工作区 / 本机文件夹）。 */
    private fun isBrowseRoot(path: String): Boolean =
        path == WorkspacePathMapper.CONTAINER_ROOT ||
            _cloudBrowseTarget.value?.let { path == cloudRootPath(it) || path == cloudConfigPath(it.profileId) } == true ||
            _localFolders.value.any { WorkspacePathMapper.toLocalFolderContainerPath(it.hostPath) == path }

    /**
     * 清掉已不在树上的展开路径（目录被删除/改名），否则会一直给不存在的目录挂监听协程。
     * 只有「父目录列表读到且不报错、父目录里确实没有它」才判定已消失；读不到时保守保留。
     */
    private fun pruneBrowseExpansion(): Boolean {
        val expanded = _expandedPaths.value
        val gone = mutableSetOf<String>()
        val cloudTarget = _cloudBrowseTarget.value
        val cloudRootEmpty = cloudTarget?.let {
            browseListings[cloudRootPath(it)].isNullOrEmpty() && browseListings[cloudConfigPath(it.profileId)].isNullOrEmpty()
        } ?: false
        // 按层级由浅到深：父目录已消失时子目录一并算消失，不必再依赖父目录列表
        for (path in expanded.sortedBy { p -> p.count { it == '/' } }) {
            if (isBrowseRoot(path)) continue
            val parent = parentDirOf(path) ?: continue
            if (parent in gone) {
                gone += path
                continue
            }
            if (isCloudPath(parent) && cloudRootEmpty &&
                (parent == cloudTarget?.let { cloudRootPath(it) } || parent == cloudTarget?.let { cloudConfigPath(it.profileId) })
            ) continue
            val listing = browseListings[parent] ?: continue
            if (parent in browseDirErrors) continue
            if (listing.none { it.isDirectory && childPathPrefix(parent) + it.name == path }) gone += path
        }
        if (gone.isEmpty()) return false
        val remaining = expanded - gone
        _expandedPaths.value = remaining
        saveExpansion(browseScope, remaining)
        return true
    }

    /** 缓存只保留当前展开集与全部根，其余（已折叠/已删除目录）丢弃，避免长期占用内存。 */
    private fun pruneBrowseCache() {
        val keep = _expandedPaths.value + WorkspacePathMapper.CONTAINER_ROOT +
            _cloudBrowseTarget.value?.let { setOf(cloudRootPath(it), cloudConfigPath(it.profileId)) }.orEmpty() +
            _localFolders.value.map { WorkspacePathMapper.toLocalFolderContainerPath(it.hostPath) }
        browseListings.keys.retainAll(keep)
        browseDirErrors.keys.retainAll(keep)
    }

    /** 按展开集增删目录监听：只新开/关闭变化的那几个，不重挂全部（否则每次点开都重建所有 inotify）。 */
    private fun syncBrowseWatches() {
        val scope = browseScope ?: return
        // 无人订阅或当前后端不支持本地文件监控：不挂任何监听
        val wanted = if (!browseSubscribed || !scope.fileWatch) {
            emptySet()
        } else {
            _expandedPaths.value + WorkspacePathMapper.CONTAINER_ROOT
        }
        for ((path, job) in browseWatchJobs.toList()) {
            if (path !in wanted || !job.isActive) {
                job.cancel()
                browseWatchJobs.remove(path)
            }
        }
        for (path in wanted) {
            if (path in browseWatchJobs) continue
            browseWatchJobs[path] = viewModelScope.launch(Dispatchers.IO) {
                withContext(BackendExecutionContext.bind(scope.backend, scope.workspaceModel)) {
                    fileChangeHub.watchWorkspace(path).asDirtySignal()
                        .debounce(BROWSE_DEBOUNCE_MS)
                        .collect { browseCommands.trySend(BrowseReload(paths = setOf(path), scope = scope)) }
                }
            }
        }
    }

    /** 手动刷新：丢弃全部目录缓存后整树重读；远程模式没有 inotify，这是唯一的新鲜度来源。 */
    fun refreshBrowse() {
        sendBrowse(BrowseReload(full = true))
    }

    /** 文件树「+」选择本机文件夹：登记为根并整树重读；重复添加同一目录视为成功。 */
    fun addLocalFolder(uri: Uri, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        val added = withContext(Dispatchers.IO) {
            val hostPath = UriPathResolver.toFilePath(context, uri) ?: return@withContext false
            val normalized = WorkspacePathMapper.normalizeLocalFolderHostPath(hostPath)
            if (_localFolders.value.any { it.hostPath == normalized }) return@withContext true
            val dir = File(normalized)
            if (!dir.isDirectory || !dir.canRead()) return@withContext false
            val entry = LocalFolderPref(normalized, uri.toString())
            WorkspacePathMapper.registerLocalFolder(normalized)
            saveLocalFolders(_localFolders.value + entry)
            _localFolders.value = _localFolders.value + entry
            true
        }
        if (added) sendBrowse(BrowseReload(full = true))
        onResult(added)
    }

    /** 从文件树移除本机文件夹根：只解除关联，不删除目录内容。 */
    fun removeLocalFolder(hostPath: String) = viewModelScope.launch {
        val normalized = WorkspacePathMapper.normalizeLocalFolderHostPath(hostPath)
        val removed = _localFolders.value.firstOrNull { it.hostPath == normalized } ?: return@launch
        val updated = _localFolders.value - removed
        WorkspacePathMapper.unregisterLocalFolder(normalized)
        saveLocalFolders(updated)
        _localFolders.value = updated
        val rootPath = WorkspacePathMapper.toLocalFolderContainerPath(normalized)
        val expanded = _expandedPaths.value
            .filterNot { it == rootPath || it.startsWith("$rootPath/") }
            .toSet()
        _expandedPaths.value = expanded
        saveExpansion(browseScope, expanded)
        sendBrowse(BrowseReload(full = true))
    }

    /** 让指定目录失效并在下一轮重读（写操作后只刷新受影响的父目录）。 */
    private fun refreshBrowseDirs(paths: Set<String>) {
        if (paths.isEmpty()) return
        sendBrowse(BrowseReload(paths = paths))
    }

    /**
     * 展开/折叠目录；折叠时连同其所有后代一并移出展开集，避免残留监听与再展开时意外深开。改变后按工作区持久化。
     * 展开只重读该目录本身（其它已展开目录走缓存），折叠只按缓存重排可见节点、不读盘。
     * 展开需等列目录返回，期间标记 [expandingPath] 让 UI 显示等待动画，并忽略对同一目录的重复点击（否则会把它折回去）。
     */
    fun toggleExpand(path: String) {
        if (path == _expandingPath.value) return
        val current = _expandedPaths.value
        val updated: Set<String>
        if (path in current) {
            updated = current.filterNot { it == path || it.startsWith(childPathPrefix(path)) }.toSet()
        } else {
            _expandingPath.value = path
            updated = current + path
        }
        // 先落展开集再投命令：命令协程按展开集决定要读哪些目录
        _expandedPaths.value = updated
        saveExpansion(browseScope, updated)
        sendBrowse(BrowseReload(paths = setOf(path)))
    }

    /** 重命名/移动目录后把展开状态跟到新路径上，避免已展开的子树莫名收起、旧路径继续挂着监听。 */
    private fun remapExpandedPath(oldPath: String, newPath: String) {
        val current = _expandedPaths.value
        if (current.none { it == oldPath || it.startsWith(childPathPrefix(oldPath)) }) return
        val updated = current.map {
            when {
                it == oldPath -> newPath
                it.startsWith(childPathPrefix(oldPath)) -> newPath + it.removePrefix(oldPath)
                else -> it
            }
        }.toSet()
        _expandedPaths.value = updated
        saveExpansion(browseScope, updated)
    }

    /**
     * 文件浏览的写操作共用包装：跑 IO 调度器，成功后只重读受影响的父目录（远程模式无 inotify）。
     * 操作在发起时捕获工作区作用域并在该作用域执行；若期间已切到其他工作区，涉及工作区路径的写操作直接拒绝，
     * 避免把 A 的待确认操作落到 B。容器/设备根保持原有全局行为。
     * [busyPaths] 为本次操作涉及的条目路径，操作期间加入 [fileOpPaths] 让 UI 显示等待动画。
     * [block] 返回 false 表示名称非法或同名已存在，抛异常表示 IO 失败，两者均回报失败。
     */
    private fun mutateBrowse(
        busyPaths: Set<String> = emptySet(),
        expectedScope: BrowseScope? = browseScope,
        onResult: (Boolean) -> Unit,
        block: () -> Boolean
    ) = viewModelScope.launch {
        // AI 正在跑（本地或云端）：文件树上的新建/改名/删除/上传一律不执行，
        // 否则会和模型正在写的文件撞车，用户也会以为自己的改动被模型覆盖了。
        if (activityGate.isBusy()) {
            onResult(false)
            return@launch
        }
        if (busyPaths.isNotEmpty()) _fileOpPaths.value = _fileOpPaths.value + busyPaths
        try {
            val scopeAtStart = expectedScope
            val success = withContext(Dispatchers.IO) io@{
                val scope = scopeAtStart ?: return@io false
                val touchesWorkspace = busyPaths.any(::isWorkspaceBrowsePath)
                if (touchesWorkspace && !sameBrowseScope(scope, browseScope)) return@io false
                withContext(
                    BackendExecutionContext.bind(
                        scope.backend,
                        if (touchesWorkspace) scope.workspaceModel else null
                    )
                ) {
                    runCatching(block)
                        .onFailure { FileLogger.w(TAG, "文件操作失败", it) }
                        .getOrDefault(false)
                }
            }
            if (success) refreshBrowseDirs(busyPaths.mapNotNull { parentDirOf(it) }.toSet())
            onResult(success)
        } finally {
            if (busyPaths.isNotEmpty()) _fileOpPaths.value = _fileOpPaths.value - busyPaths
        }
    }

    private fun isWorkspaceBrowsePath(path: String): Boolean =
        path == WorkspacePathMapper.CONTAINER_ROOT || path.startsWith("${WorkspacePathMapper.CONTAINER_ROOT}/")

    private fun sameBrowseScope(a: BrowseScope?, b: BrowseScope?): Boolean =
        a != null && b != null && a.ref == b.ref && a.workspace == b.workspace &&
            a.backend.id == b.backend.id && a.backend.instanceId == b.backend.instanceId

    /** [parent] 目录下的子路径；名称非法时返回 null。 */
    private fun browseChildPath(parent: String, name: String): String? =
        if (isValidFileEntryName(name)) childPathPrefix(parent) + name.trim() else null

    /** 容器路径下的子路径前缀：容器根 `/` 下为 `/`，其余为 `<path>/`。拼接子路径与折叠时连带删后代都用它，避免出现 `//name`。 */
    private fun childPathPrefix(path: String): String = if (path.endsWith("/")) path else "$path/"

    /** 在 [parent] 目录新建空文件。 */
    fun createBrowseFile(parent: String, name: String, onResult: (Boolean) -> Unit) {
        val target = browseChildPath(parent, name)
        mutateBrowse(busyPaths = target?.let { setOf(it) } ?: emptySet(), onResult = onResult) {
            if (target == null || fileAccess.exists(target)) {
                false
            } else {
                fileAccess.writeFile(target, "", overwrite = false)
                true
            }
        }
    }

    /** 在 [parent] 目录新建文件夹。 */
    fun createBrowseFolder(parent: String, name: String, onResult: (Boolean) -> Unit) {
        val target = browseChildPath(parent, name)
        mutateBrowse(busyPaths = target?.let { setOf(it) } ?: emptySet(), onResult = onResult) {
            if (target == null || fileAccess.exists(target)) {
                false
            } else {
                fileAccess.mkdirs(target)
                fileAccess.isDirectory(target)
            }
        }
    }

    /** 重命名条目（仅同目录内改名，不跨目录移动）。 */
    fun renameBrowseEntry(path: String, newName: String, onResult: (Boolean) -> Unit) {
        val scope = browseScope
        mutateBrowse(busyPaths = setOf(path), expectedScope = scope, onResult = onResult) {
            val parent = path.substringBeforeLast('/', "")
            if (parent.isEmpty() || !isValidFileEntryName(newName)) {
                false
            } else {
                val target = "$parent/${newName.trim()}"
                fileAccess.rename(path, target)
                if (sameBrowseScope(scope, browseScope)) remapExpandedPath(path, target)
                true
            }
        }
    }

    /** 删除条目；目录连同内容递归删除。 */
    fun deleteBrowseEntry(path: String, onResult: (Boolean) -> Unit) =
        mutateBrowse(busyPaths = setOf(path), onResult = onResult) {
            fileAccess.deleteRecursively(path)
            true
        }

    // region 文件复制 / 剪切 / 粘贴

    /** 文件浏览剪切板：复制或剪切后暂存源条目，供粘贴到其它目录。 */
    private val _browseClipboard = MutableStateFlow<BrowseClipboard?>(null)
    val browseClipboard: StateFlow<BrowseClipboard?> = _browseClipboard.asStateFlow()

    /** 复制条目进剪切板（剪切板只能存一项，直接覆盖旧的）。 */
    fun copyBrowseEntry(path: String, name: String) {
        val scope = browseScope
        _browseClipboard.value = BrowseClipboard(
            sourcePath = path,
            sourceName = name,
            isCut = false,
            workspaceRef = scope?.ref,
            workspacePath = scope?.workspace.orEmpty()
        )
    }

    /** 剪切条目进剪切板（粘贴成功后删除源，且只允许粘贴一次）。 */
    fun cutBrowseEntry(path: String, name: String) {
        val scope = browseScope
        _browseClipboard.value = BrowseClipboard(
            sourcePath = path,
            sourceName = name,
            isCut = true,
            workspaceRef = scope?.ref,
            workspacePath = scope?.workspace.orEmpty()
        )
    }

    /** 清空剪切板。 */
    fun clearBrowseClipboard() {
        _browseClipboard.value = null
    }

    /** 粘贴冲突（目标已存在同名项）待用户确认覆盖。持有源路径与目标目录，确认后调 [pasteBrowseEntryOverwrite]。 */
    private val _pasteConflict = MutableStateFlow<Pair<String, String>?>(null)
    val pasteConflict: StateFlow<Pair<String, String>?> = _pasteConflict.asStateFlow()

    /** 把剪切板内容粘贴到 [targetDir]。目标已存在同名项时，发 [pasteConflict] 让 UI 弹窗询问是否覆盖，
     *  不执行粘贴；否则直接粘贴。粘贴成功即清空剪切板（无论复制/剪切，一次粘贴后失效），失败保留供重试。 */
    fun pasteBrowseEntry(targetDir: String, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        val clip = _browseClipboard.value ?: return@launch onResult(false)
        if (!clipMatchesCurrentWorkspace(clip)) {
            _browseClipboard.value = null
            return@launch onResult(false)
        }
        if (clip.sourcePath == targetDir) return@launch onResult(false)
        val name = clip.sourceName
        if (!isValidFileEntryName(name)) return@launch onResult(false)
        val target = "$targetDir/$name"
        if (target == clip.sourcePath || target.startsWith("${clip.sourcePath.trimEnd('/')}/")) {
            return@launch onResult(false)
        }
        if (withContext(Dispatchers.IO) { fileAccess.exists(target) }) {
            _pasteConflict.value = clip.sourcePath to target
            return@launch
        }
        if (!clipMatchesCurrentWorkspace(clip)) {
            _browseClipboard.value = null
            return@launch onResult(false)
        }
        performPaste(clip, target, overwrite = false, onResult)
    }

    /** 用户确认覆盖后强制粘贴（目标已存在同名项也会覆盖）；若当前待确认的是上传，则执行上传。 */
    fun pasteBrowseEntryOverwrite() {
        pendingUploadAction?.let { upload ->
            pendingUploadAction = null
            _pasteConflict.value = null
            upload(true)
            return
        }
        val conflict = _pasteConflict.value ?: return
        val clip = _browseClipboard.value ?: return
        if (!clipMatchesCurrentWorkspace(clip)) {
            _pasteConflict.value = null
            _browseClipboard.value = null
            return
        }
        _pasteConflict.value = null
        performPaste(clip, conflict.second, overwrite = true) {}
    }

    private fun clipMatchesCurrentWorkspace(clip: BrowseClipboard): Boolean {
        if (!isWorkspaceBrowsePath(clip.sourcePath)) return true
        val currentRef = browseScope?.ref
        return currentRef != null && clip.workspaceRef == currentRef
    }

    /** 清空粘贴/上传的覆盖待确认状态（用户点了「取消」时）。 */
    fun clearPasteConflict() {
        pendingUploadAction = null
        _pasteConflict.value = null
    }

    private fun performPaste(clip: BrowseClipboard, target: String, overwrite: Boolean, onResult: (Boolean) -> Unit) {
        val busyPaths = if (clip.isCut) setOf(clip.sourcePath, target) else setOf(target)
        val scope = browseScope
        mutateBrowse(busyPaths = busyPaths, expectedScope = scope, onResult = { success ->
            // 无论复制还是剪切，粘贴成功即清空剪切板，避免重复粘贴；失败保留，允许重试。
            if (success) _browseClipboard.value = null
            onResult(success)
        }) {
            val sourceAccess = fileAccess.backendFor(clip.sourcePath)
            val targetAccess = fileAccess.backendFor(target)
            if (sourceAccess === targetAccess) {
                if (clip.isCut) {
                    sourceAccess.move(clip.sourcePath, target, overwrite)
                    if (sameBrowseScope(scope, browseScope)) remapExpandedPath(clip.sourcePath, target)
                } else {
                    sourceAccess.copy(clip.sourcePath, target, overwrite)
                }
            } else {
                // 本机文件夹 ↔ 容器/远程：两端不是同一个文件系统，逐项读写中转。
                copyAcrossBackends(sourceAccess, clip.sourcePath, targetAccess, target, overwrite)
                if (clip.isCut) {
                    sourceAccess.deleteRecursively(clip.sourcePath)
                    if (sameBrowseScope(scope, browseScope)) remapExpandedPath(clip.sourcePath, target)
                }
            }
            true
        }
    }

    /**
     * 跨后端复制（本机文件夹 ↔ 容器/远程）：目录递归，文件经本地临时文件中转——
     * [FileAccessProvider.copyToLocal] 在本地返回宿主文件、在远程下载到缓存，两端都不用整份进内存。
     */
    private fun copyAcrossBackends(
        source: FileAccessProvider,
        sourcePath: String,
        target: FileAccessProvider,
        targetPath: String,
        overwrite: Boolean
    ) {
        if (source.isDirectory(sourcePath)) {
            if (target.exists(targetPath)) {
                if (!overwrite) throw FileAlreadyExistsException(File(targetPath))
                target.deleteRecursively(targetPath)
            }
            target.mkdirs(targetPath)
            for (entry in source.listFiles(sourcePath)) {
                copyAcrossBackends(
                    source, childPathPrefix(sourcePath) + entry.name,
                    target, childPathPrefix(targetPath) + entry.name,
                    overwrite
                )
            }
        } else {
            val local = source.copyToLocal(sourcePath)
            local.inputStream().use { target.writeStream(targetPath, it, overwrite) }
        }
    }

    // endregion

    // region 上传（系统选择器 → 当前目录）

    /** 待上传的单个文件：URI 已解析出显示名。 */
    private data class UploadFile(val uri: Uri, val name: String)

    /** 覆盖确认后要执行的上传动作；与粘贴冲突共用同一个确认弹窗。只在主线程读写。 */
    private var pendingUploadAction: ((Boolean) -> Unit)? = null

    /** 上传本机文件（系统文件选择器多选）到 [targetDir]；同名项已存在时先弹覆盖确认。 */
    fun uploadBrowseFiles(targetDir: String, uris: List<Uri>, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        if (uris.isEmpty()) return@launch onResult(false)
        // 上传同样是写操作：AI 在跑时先拒绝，等这一轮结束再传。
        if (activityGate.isBusy()) return@launch onResult(false)
        val files = withContext(Dispatchers.IO) {
            uris.mapNotNull { uri ->
                displayNameOf(uri)?.takeIf { isValidFileEntryName(it) }?.let { UploadFile(uri, it) }
            }
        }
        if (files.isEmpty()) return@launch onResult(false)
        val conflict = withContext(Dispatchers.IO) {
            files.firstOrNull { fileAccess.exists(childPathPrefix(targetDir) + it.name) }
        }
        val upload: (Boolean) -> Unit = { overwrite ->
            performUpload(targetDir, files, folder = null, overwrite = overwrite, onResult = onResult)
        }
        if (conflict != null) {
            pendingUploadAction = upload
            _pasteConflict.value = conflict.name to childPathPrefix(targetDir) + conflict.name
        } else {
            upload(false)
        }
    }

    /** 上传本机文件夹（系统目录选择器）到 [targetDir]；同名目录已存在时先弹覆盖确认。 */
    fun uploadBrowseFolder(targetDir: String, treeUri: Uri, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        if (activityGate.isBusy()) return@launch onResult(false)
        val folder = withContext(Dispatchers.IO) {
            UriPathResolver.toFilePath(context, treeUri)
                ?.let { File(it) }
                ?.takeIf { it.isDirectory && it.canRead() }
        }
        if (folder == null || folder.name.isBlank()) return@launch onResult(false)
        val target = childPathPrefix(targetDir) + folder.name
        val exists = withContext(Dispatchers.IO) { fileAccess.exists(target) }
        val upload: (Boolean) -> Unit = { overwrite ->
            performUpload(targetDir, emptyList(), folder, overwrite, onResult)
        }
        if (exists) {
            pendingUploadAction = upload
            _pasteConflict.value = folder.name to target
        } else {
            upload(false)
        }
    }

    private fun performUpload(
        targetDir: String,
        files: List<UploadFile>,
        folder: File?,
        overwrite: Boolean,
        onResult: (Boolean) -> Unit
    ) {
        val busyPaths = files.map { childPathPrefix(targetDir) + it.name }.toSet() +
            listOfNotNull(folder?.let { childPathPrefix(targetDir) + it.name })
        mutateBrowse(busyPaths = busyPaths, onResult = onResult) {
            for (file in files) {
                val target = childPathPrefix(targetDir) + file.name
                val input = context.contentResolver.openInputStream(file.uri) ?: return@mutateBrowse false
                input.use { fileAccess.writeStream(target, it, overwrite) }
            }
            if (folder != null) uploadHostDirectory(folder, childPathPrefix(targetDir) + folder.name, overwrite)
            true
        }
    }

    /** 递归把宿主目录写到 [targetDir]；目标在远程模式下经 SFTP 上传。 */
    private fun uploadHostDirectory(source: File, targetDir: String, overwrite: Boolean) {
        fileAccess.mkdirs(targetDir)
        source.listFiles().orEmpty().forEach { child ->
            val target = childPathPrefix(targetDir) + child.name
            if (child.isDirectory) {
                uploadHostDirectory(child, target, overwrite)
            } else {
                child.inputStream().use { fileAccess.writeStream(target, it, overwrite) }
            }
        }
    }

    /** 系统选择器 URI 的显示名；取不到时回退到路径末段。 */
    private fun displayNameOf(uri: Uri): String? {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) return cursor.getString(0)
                }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    // endregion

    /**
     * 当前会话完整信息（根会话与子会话通用；null 表示尚未解析出会话）。
     */
    val currentSessionState: StateFlow<ChatSession?> = combine(
        _currentSessionId,
        _activeExternalSession
    ) { id, ext -> id to ext }
        .flatMapLatest { (id, ext) ->
            when {
                ext != null -> flowOf(ExternalSessionUiMapper.toChatSession(ext, context.getString(R.string.storage_untitled_session)))
                id == null -> flowOf(null)
                else -> chatSessionDao.getByIdFlow(id).map { it?.toDomain() }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val currentSessionMode: StateFlow<AgentMode> = currentSessionState.map { it?.mode ?: AgentMode.BUILD }
        .stateIn(viewModelScope, SharingStarted.Eagerly, AgentMode.BUILD)

    /** 当前会话的持续目标（goal）快照；null 表示未设定目标。 */
    val currentSessionGoal: StateFlow<SessionGoalUi?> = currentSessionState
        .map { s ->
            s?.goal?.takeIf { it.isNotBlank() }?.let {
                SessionGoalUi(it, s.goalStatus ?: GoalStatus.ACTIVE, s.goalTurnCount)
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 当前会话的思考强度（默认 MEDIUM）。 */
    val currentSessionReasoningEffort: StateFlow<ReasoningEffort> =
        currentSessionState.map { it?.reasoningEffort ?: ReasoningEffort.MEDIUM }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ReasoningEffort.MEDIUM)

    val currentSessionFastMode: StateFlow<Boolean> = currentSessionState
        .map { it?.fastMode ?: false }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 「思考自动展开」偏好：没有手动展开/收起记录的思考卡片默认是否展开正文。 */
    val autoExpandReasoning: StateFlow<Boolean> = generalSettingsRepository.autoExpandReasoningFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** 当前会话绑定的 providerId/model（null 表示未绑定，回退全局 active provider）。 */
    val currentSessionProviderModel: StateFlow<Pair<String?, String?>> = combine(
        currentSessionState,
        cloudChat.state,
    ) { session, cloud ->
        if (cloud.session != null) {
            (cloud.selectedProviderId ?: "") to (cloud.session.model ?: "")
        } else {
            (session?.providerId ?: "") to (session?.model ?: "")
        }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Pair(null, null))

    /** [messagesState] 的组合入参：区分本地、插件外部会话与云端三种消息来源。 */
    private data class MessagesSource(
        val localSessionId: String?,
        val limit: Int,
        val externalState: ChatMessagesState?,
        val cloud: CloudChatState,
        val cloudContainerSelected: Boolean = false,
    )

    /**
     * 当前会话的消息状态：Room/AgentMessageDao 分页流。
     */
    val messagesState: StateFlow<ChatMessagesState> = combine(
        _currentSessionId,
        _messageLimit,
        _activeExternalSession,
        _externalMessagesState,
        cloudChat.state
    ) { id, limitMap, ext, extState, cloud ->
        MessagesSource(id, limitMap[id] ?: defaultLimit, if (ext != null) extState else null, cloud)
    }
        .combine(_containerTarget) { source, target ->
            source.copy(cloudContainerSelected = target != null)
        }
        .flatMapLatest { (id, limit, extState, cloud, cloudSelected) ->
            if (cloud.session != null) {
                flowOf(ChatMessagesState(cloud.session.id, cloud.messages, loaded = !cloud.loading))
            } else if (cloudSelected) {
                // 当前停在云端容器但会话还没恢复好：保持空白，不能把本地会话正文串到云端界面。
                flowOf(ChatMessagesState(null, emptyList(), loaded = false))
            } else if (extState != null) {
                flowOf(extState)
            } else if (id == null) {
                flowOf(ChatMessagesState(null, emptyList(), loaded = false))
            } else {
                agentMessageDao.getMessagesBySessionPaged(id, limit).map { list ->
                    ChatMessagesState(
                        sessionId = id,
                        messages = list.asSequence()
                            .filterNot {
                                it.role == MessageRole.ASSISTANT.name &&
                                    !it.content.hasVisibleContent() &&
                                    it.reasoning.isNullOrEmpty()
                            }
                            .map { entity -> entity.toUIMessage() }
                            .toList(),
                        loaded = true,
                        hasMore = list.size >= limit,
                        isLoadingMore = false,
                        limit = limit
                    )
                }.flowOn(Dispatchers.Default)
                    .onEach { loadedMessageLimits[id] = limit }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChatMessagesState(null, emptyList(), loaded = false))

    /**
     * 当前会话的全部用户消息（轻量投影，按时间正序），供聊天区右侧导航条使用。
     *
     * 导航条要能跳到会话任意一轮，而 [messagesState] 只装当前分页内的消息，
     * 靠它算会在刚打开会话时只看到最新几条、要手动上滑补载才补齐。
     * 这里只取 id / timestamp / content，不把历史正文一并读进内存；外部会话源不走 Room，返回空。
     */
    val navigationAnchors: StateFlow<List<UserMessageAnchor>> = combine(
        _currentSessionId,
        _activeExternalSession
    ) { id, ext -> if (ext != null) null else id }
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else agentMessageDao.getUserMessageAnchors(id)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())


    val runningTool: StateFlow<List<RunningToolOutput>> = combine(_currentSessionId, agentRunManager.runningTools) { id, tools ->
        if (id == null) emptyList() else tools[id]?.values?.toList() ?: emptyList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val preparingTool: StateFlow<String?> = combine(_currentSessionId, agentRunManager.preparingTools) { id, tools ->
        if (id == null) null else tools[id]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val contextUsages: StateFlow<Map<String, AgentEvent.ContextUsage>> = agentRunManager.contextUsages
    val rewindContextUsages = agentRunManager.rewindContextUsages

    val llmCallEvents: SharedFlow<LlmCallEvent> = agentRunManager.llmCallEvents

    val isCompacting: StateFlow<Boolean> = combine(_currentSessionId, agentRunManager.compactingSessions) { id, compacting ->
        compacting[id] == true
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val streamingAssistant: StateFlow<StreamingAssistantMessage?> = combine(
        _currentSessionId, agentRunManager.streamingAssistants
    ) { id, assistants ->
        if (id == null) null else assistants[id]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun acknowledgeRenderedAssistant(sessionId: String, messageId: String) {
        agentRunManager.acknowledgeRenderedAssistant(sessionId, messageId)
    }

    val retryState: StateFlow<RetryState?> = combine(_currentSessionId, agentRunManager.retryStates) { id, states ->
        if (id == null) null else states[id]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val requestQueueState: StateFlow<RequestQueueState?> = combine(
        _currentSessionId, agentRunManager.requestQueueStates
    ) { id, states ->
        if (id == null) null else states[id]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 当前会话是否处于「已点停止、上一轮仍在收尾」的真空期。 */
    val isCancelling: StateFlow<Boolean> = combine(
        _currentSessionId, agentRunManager.cancellingSessions
    ) { id, sessions ->
        id != null && id in sessions
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val keySwitchState: StateFlow<KeySwitchState?> = combine(_currentSessionId, agentRunManager.keySwitchStates) { id, states ->
        if (id == null) null else states[id]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val pendingToolPermission = toolPermissionManager.pendingRequest

    /** 当前展示的授权弹窗所属会话标题（多会话并行时供弹窗标注归属）。会话不存在时回退空串。 */
    val pendingToolPermissionSessionTitle: StateFlow<String> = combine(
        toolPermissionManager.pendingRequest,
        sessions,
        subSessionsByParent
    ) { req, roots, subs ->
        val sid = req?.sessionId.orEmpty()
        if (sid.isBlank()) return@combine ""
        val title = roots.firstOrNull { it.id == sid }?.title
            ?: subs.values.asSequence().flatten().firstOrNull { it.id == sid }?.title
        title.orEmpty()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** 当前展示的计划审批面板所属会话标题（多会话并行时供面板标注归属，避免批错会话）。 */
    val pendingPlanApprovalSessionTitle: StateFlow<String> = combine(
        combine(planApprovalManager.pendingApproval, cloudChat.state) { local, cloud ->
            local?.sessionId ?: cloud.pendingPlanApproval?.sessionId
        },
        sessions,
        subSessionsByParent
    ) { sid, roots, subs ->
        if (sid.isNullOrBlank()) return@combine ""
        val title = roots.firstOrNull { it.id == sid }?.title
            ?: subs.values.asSequence().flatten().firstOrNull { it.id == sid }?.title
        title.orEmpty()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** 正在等待用户授权的会话 id 集合，供侧边栏会话行点亮橙色指示灯。 */
    val awaitingPermissionSessionIds: StateFlow<Set<String>> = toolPermissionManager.awaitingSessionIds

    val pendingUserQuestion: StateFlow<PendingUserQuestion?> = combine(
        askUserQuestionManager.pendingQuestion,
        cloudChat.state
    ) { local, cloud ->
        // 云端会话只看服务端待答项，避免把另一个本地会话的挂起问题显示到云会话上。
        if (cloud.session != null) cloud.pendingQuestion?.toLocalQuestion() else local
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 插件外部会话中等待用户回答的结构化问题；页面按当前外部会话 id 过滤展示。 */
    val externalPendingQuestions: StateFlow<List<PendingExternalQuestion>> =
        externalSessionQuestionService.pendingQuestions

    val queuedRequests: StateFlow<List<QueuedRequest>> = combine(_currentSessionId, agentRunManager.queuedRequests) { id, queues ->
        if (id == null) emptyList() else queues[id] ?: emptyList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val pendingPlanApproval: StateFlow<PlanApprovalRequest?> = combine(
        planApprovalManager.pendingApproval,
        cloudChat.state
    ) { local, cloud ->
        // 与提问一致：云会话期间只展示服务端计划审批，本地挂起项只属于本地会话。
        if (cloud.session != null) {
            cloud.pendingPlanApproval?.let {
                PlanApprovalRequest(reason = it.reason, sessionId = it.sessionId, id = it.id)
            }
        } else {
            local
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 当前正阻塞等待用户审批的会话 id 集合（工具授权 / 提问 / 退出计划审批）。 */
    val approvalSessionIds: StateFlow<Set<String>> = combine(
        awaitingPermissionSessionIds,
        askUserQuestionManager.pendingQuestion,
        planApprovalManager.pendingApproval,
        cloudChat.state
    ) { awaiting, question, plan, cloud ->
        buildSet {
            addAll(awaiting)
            (question?.sessionId ?: cloud.pendingQuestion?.sessionId)?.takeIf { it.isNotBlank() }?.let { add(it) }
            (plan?.sessionId ?: cloud.pendingPlanApproval?.sessionId)?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** 是否有正在运行、可被打断的 agent 任务。 */
    val isRunning: Boolean get() {
        val sid = _currentSessionId.value ?: return false
        return agentRunManager.isSessionRunning(sid)
    }

    fun hasRunningSessionsInCurrentWorkspace(): Boolean {
        val roots = sessions.value
        val ids = roots.map { it.id } + roots.flatMap { root ->
            subSessionsByParent.value[root.id].orEmpty().map { it.id }
        }
        return agentRunManager.hasActiveSessions(ids)
    }

    /** 内置后端同 backend 切区只换焦点，不再停任务/关终端；插件后端保留切换前停止的安全边界。 */
    fun requiresWorkspaceSwitchStop(): Boolean {
        val backendId = executionModeHolder.currentBackend().id
        if (backendId.startsWith("builtin:")) return false
        return hasRunningSessionsInCurrentWorkspace()
    }

    /** 插件后端切区前才需要停任务/关终端；内置后端同实例切区不再触发。 */
    fun stopForWorkspaceSwitchIfNeeded() {
        if (!executionModeHolder.currentBackend().id.startsWith("builtin:")) {
            stopAllAndCloseTerminal()
        }
    }

    /** 删除工作区前的占用检查：该 ref 下仍有运行/排队会话或打开的终端标签时阻止删除。 */
    fun isWorkspaceBusy(ref: WorkspaceRef, workspacePath: String): Boolean {
        val scope = currentQueryScope()
            ?: buildQueryScope(workspaceRepository.workspaces.value, WorkspaceFocus(ref, workspacePath))
            ?: return false
        val ids = backendSessionEntities.value
            .filter { scope.belongsTo(it, ref, workspacePath) }
            .map { it.id }
        if (ids.any { agentRunManager.isSessionRunning(it) }) return true
        if (ids.any { it in agentRunManager.runningCommandSessions.value }) return true
        if (ids.any { agentRunManager.queuedRequests.value[it].orEmpty().isNotEmpty() }) return true
        if (terminalSessionManager.tabs.value.any { it.workspaceRef == ref }) return true
        return remoteTerminalSessionManager.tabs.value.any { it.workspaceRef == ref }
    }

    private companion object {
        const val TAG = "AIAgentViewModel"
        const val MAX_CACHED_TURN_KEY_SESSIONS = 8
        const val MAX_REASONING_SCROLL_STATES = 24

        /** 文件浏览排序：目录在前，同类按名称不区分大小写。 */
        val BROWSE_ORDER: Comparator<FileEntry> =
            compareByDescending<FileEntry> { it.isDirectory }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }

        /** 写文件会连珠触发多个 inotify 事件，合并后再重读目录。 */
        const val BROWSE_DEBOUNCE_MS = 300L

        /** 当前容器在容器内的根路径，对应宿主上的 rootfs 目录（随当前 profile 变化）。 */
        const val CONTAINER_FS_ROOT = "/"

        /** 文件树本机文件夹根的持久化 key 与编解码器。 */
        const val CLOUD_SESSION_TITLE = "云端会话"
        const val LOCAL_FOLDERS_KEY = "folders"
        /** 空 legacy 列表的占位路径，避免 Room 生成空 IN 列表。 */
        const val LEGACY_NONE_PATH = "\u0000"
        val localFolderJson = Json { ignoreUnknownKeys = true }
    }

    private fun readLocalFolders(): List<LocalFolderPref> {
        val raw = localFolderPrefs.getString(LOCAL_FOLDERS_KEY, null) ?: return emptyList()
        return runCatching { localFolderJson.decodeFromString<List<LocalFolderPref>>(raw) }
            .getOrElse {
                FileLogger.w(TAG, "本机文件夹记录解析失败", it)
                emptyList()
            }
    }

    private fun saveLocalFolders(folders: List<LocalFolderPref>) {
        localFolderPrefs.edit()
            .putString(LOCAL_FOLDERS_KEY, localFolderJson.encodeToString(folders))
            .apply()
    }

    init {
        // 当前工作区以 WorkspaceRepository 为唯一来源；同一实例内切区只换焦点，不重建 VM。
        viewModelScope.launch {
            workspaceRepository.current.collect { workspace ->
                if (workspace == null) {
                    if (restoreSavedSessionConfigured) clearCurrentWorkspace() else pendingInitialWorkspace = null
                    return@collect
                }
                if (!restoreSavedSessionConfigured) {
                    pendingInitialWorkspace = workspace
                } else {
                    applyCurrentWorkspace(workspace)
                }
            }
        }

        // 恢复文件树添加的本机文件夹映射（宿主路径 → 显示路径的反向还原用）
        _localFolders.value.forEach { WorkspacePathMapper.registerLocalFolder(it.hostPath) }

        // 文件树：命令串行执行（读目录 + 拼节点）；作用域变化时整树重读。
        viewModelScope.launch(Dispatchers.IO) { browseCommandLoop() }
        viewModelScope.launch(Dispatchers.IO) {
            browseScopeFlow.collect { (scope, root) ->
                val rootChanged = root != browseContainerRoot
                browseContainerRoot = root
                if (scope == browseScope) {
                    // 只有容器名/图标变了：重排行即可，不重读目录
                    if (rootChanged) sendBrowse(BrowseReload())
                    return@collect
                }
                browseScope = scope
                // 切到新工作区：取消旧作用域的目录监听，恢复该工作区上次持久化的展开状态（无记录则只展开根），旧缓存整体作废。
                // 未确认的剪贴板/覆盖确认属于旧作用域，清掉以防写进另一个工作区。
                browseWatchJobs.values.forEach { it.cancel() }
                browseWatchJobs.clear()
                _expandingPath.value = null
                _fileOpPaths.value = emptySet()
                _browseClipboard.value = null
                _pasteConflict.value = null
                pendingUploadAction = null
                // 云端容器根自动展开，切过去就能看到工作区文件，不用再点一下。
                val target = _cloudBrowseTarget.value
                val restored = loadExpansion(scope)
                _expandedPaths.value = if (target != null) restored + cloudRootPath(target) else restored
                _browseState.value = FileBrowseState.Loading
                sendBrowse(BrowseReload(full = true))
            }
        }

        // 冷启动收尾：上次进程被杀时残留的「执行中」工具回填为「已中断」。在后台执行，不阻塞首屏与会话展示。
        viewModelScope.launch(Dispatchers.IO) {
            sessionUseCase.initColdStartCleanup()
        }

        // 启动与工作区切换时重新扫描技能（项目级技能随工作区变化），刷新 `/` 命令菜单。
        viewModelScope.launch {
            _currentWorkspace.collect { slashCommandRegistry.refresh() }
        }

        // 外部会话源刷新可能移除摘要或改变 backend/workspace：尽早停掉被动订阅，不触碰本机轮次与历史。
        viewModelScope.launch {
            externalSessionStore.groups.collect { groups ->
                val active = _activeExternalSession.value ?: return@collect
                val current = groups.asSequence()
                    .flatMap { it.sessions.asSequence() }
                    .firstOrNull { it.id == active.id }
                if (!isExternalSessionBound(active, current)) {
                    externalWatchJob?.cancel()
                    externalWatchJob = null
                    externalWatchState?.invalidate()
                }
            }
        }

        // 本机外部轮次启动时立即取消空闲长流，不等下一块；结束后由 onFinished 重取快照并重接。
        viewModelScope.launch {
            agentRunManager.agentStates.collect {
                val active = _activeExternalSession.value ?: return@collect
                if (!agentRunManager.isSessionRunning(active.id)) return@collect
                if (externalWatchJob?.isActive == true) {
                    externalWatchJob?.cancel()
                    externalWatchJob = null
                    externalWatchState?.invalidate()
                }
            }
        }

        viewModelScope.launch {
            _workspaceFocus.collectLatest { focus ->
                val path = focus.path
                val ref = focus.ref ?: return@collectLatest
                if (path.isBlank()) return@collectLatest
                // 停在云端容器时，启动/切区只由云端恢复流程决定会话；本地会话留在后台，切回本地再恢复。
                if (_containerTarget.value != null) return@collectLatest
                _activeExternalSession.value = null
                externalLoadJob?.cancel()
                externalWatchJob?.cancel()
                externalWatchJob = null
                externalWatchState?.invalidate()
                externalWatchState = null
                val roots = workspaceSessionsSnapshot(focus)
                val pending = pendingFollowSession?.takeIf {
                    it.workspacePath == path && it.ref == ref
                }
                val pendingNew = pendingNewSessionWorkspace?.takeIf { it.first == ref && it.second == path }
                val pendingSession = pending?.sessionId?.let { sessionInWorkspace(focus, it) }
                if (pending != null) pendingFollowSession = null
                if (pendingNew != null) pendingNewSessionWorkspace = null
                val recent = roots.maxByOrNull { it.updatedAt }
                // Activity 被回收重建时，若原会话仍在运行，优先回到它，而不是跳去新会话。
                val saved = sessionSelectionStore.load()
                val savedId = saved.first?.takeIf { saved.second == path }?.takeIf { id ->
                    sessionInWorkspace(focus, id) != null
                }
                val pendingSessionId = pendingSession?.id
                val restoreSavedSession = restoreSavedSessionOnInitialWorkspace
                restoreSavedSessionOnInitialWorkspace = false
                val savedSessionRunning = savedId?.let(agentRunManager::isSessionRunning) == true
                val startupSessionMode = if (
                    pendingSessionId == null && pendingNew == null &&
                    !(restoreSavedSession && savedId != null) && !savedSessionRunning
                ) {
                    generalSettingsRepository.startupSessionMode()
                } else {
                    null
                }
                val emptyRecentSessionId = recent?.id?.takeIf {
                    startupSessionMode == StartupSessionMode.NEW_SESSION && sessionUseCase.isSessionEmpty(it)
                }
                val targetId = if (pendingNew != null) {
                    mcpManager.reconnectUnconnectedAsync()
                    val newId = createAndUpsertSession(ref, path)
                    pluginObservations.sessionCreated(newId, source = "user", workspaceRef = ref)
                    newId
                } else {
                    resolveStartupSessionId(
                        pendingSessionId = pendingSessionId,
                        savedSessionId = savedId,
                        restoreSavedSession = restoreSavedSession,
                        savedSessionRunning = savedSessionRunning,
                        recentSessionId = recent?.id,
                        emptyRecentSessionId = emptyRecentSessionId,
                        startupSessionMode = startupSessionMode
                    ) ?: createAndUpsertSession(ref, path)
                }
                updateSelectedSessionId(targetId)
                if (targetId == pendingSessionId) pending?.messageId?.let { revealChatMessage(targetId, it) }

                // 空会话回收每个工作区首次进入时执行一次；删除前重查 busy 家族与消息，避免刮掉刚开始执行的会话。
                val staleEmptyIds = if (recycledWorkspaceKeys.add(ref.stableKey)) {
                    roots.filter { it.id != targetId && !agentMessageDao.hasMessages(it.id) }.map { it.id }
                } else {
                    emptyList()
                }
                if (staleEmptyIds.isNotEmpty()) {
                    launch(Dispatchers.IO) {
                        staleEmptyIds.forEach { id ->
                            val family = listOf(id) + chatSessionDao.getSubSessionsByParentOnce(id).map { it.id }
                            val busy = family.any { sessionId ->
                                agentRunManager.isSessionRunning(sessionId) ||
                                    sessionId in agentRunManager.runningCommandSessions.value ||
                                    agentRunManager.queuedRequests.value[sessionId].orEmpty().isNotEmpty()
                            }
                            if (!busy && !agentMessageDao.hasMessages(id)) {
                                sessionUseCase.deleteSession(id)
                            }
                        }
                    }
                }
            }
        }

        // 记住当前会话：Activity 被回收重建后按它恢复。
        viewModelScope.launch {
            combine(_currentSessionId, _currentWorkspace) { id, ws -> id to ws }
                .collect { (id, ws) ->
                    if (id != null && ws.isNotBlank()) {
                        sessionSelectionStore.save(id, ws)
                    }
                }
        }

        // 运行器已接管执行与通知订阅；聊天页只转发 UI 请求、承接运行态里的 UI 副作用。
        agentRunManager.start()
        viewModelScope.launch {
            agentRunManager.uiRequests.collect { request -> handleUiRequest(request) }
        }
        viewModelScope.launch {
            agentRunManager.reasoningDurationEvents.collect { event ->
                reasoningDurations[event.messageId] = event.durationMs
            }
        }
    }

    /** 消费来自运行器/外部的会话 UI 请求：发送/停止由运行器处理，切会话/写草稿/删除仍由聊天页执行。 */
    private suspend fun handleUiRequest(request: AgentChatRequest) {
        when (request) {
            is AgentChatRequest.Select -> selectSession(request.sessionId)
            is AgentChatRequest.SetDraft -> {
                val target = request.sessionId ?: _currentSessionId.value ?: ensureSession()
                if (target.isBlank() || sessionUseCase.getSessionById(target) == null) return
                updateSelectedSessionId(target)
                val next = if (request.append) {
                    val existing = _inputDrafts.value[target].orEmpty()
                    if (existing.isBlank()) request.text else existing.trimEnd() + "\n\n" + request.text
                } else {
                    request.text
                }
                updateInputDraft(next)
            }
            is AgentChatRequest.Delete -> deleteSession(request.sessionId)
            is AgentChatRequest.Send, is AgentChatRequest.Stop -> Unit
        }
    }









    /** 云端文件分享链接：成功回调 url，失败回调原因。 */
    fun shareCloudFileLink(path: String, onResult: (String?, String?) -> Unit) {
        if (path.isBlank()) {
            onResult(null, "路径为空")
            return
        }
        cloudChat.shareFileLink(path, onResult)
    }

    fun enqueueAgentRequest(
        request: String,
        modelRequest: String = request,
        currentFile: String? = null,
        selectedCode: String? = null,
        projectRoot: String = "",
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        isAutoTrigger: Boolean = false,
        persistUserMessage: Boolean = true,
        targetSessionId: String? = null
    ): EnqueueAgentRequestResult {
        // 云端会话：请求直接投给控制面，本地队列与运行器不参与。
        if (targetSessionId == null && cloudChat.state.value.session != null) {
            // 图片是否进入模型由控制面按附件路径读取并决定；App 端不能因本地模型元数据缺失把图片附件删掉。
            cloudChat.send(request, inputAttachments)
            return EnqueueAgentRequestResult.Accepted
        }
        val ext = _activeExternalSession.value
        if (ext != null && (targetSessionId == null || targetSessionId == ext.id)) {
            if (agentRunManager.isSessionRunning(ext.id)) {
                return EnqueueAgentRequestResult.ExternalSessionBusy
            }
            if ((inputImages.isNotEmpty() || inputAttachments.isNotEmpty()) &&
                !externalWorkflowSupportsAttachments(ext)
            ) {
                return EnqueueAgentRequestResult.AttachmentsUnsupported
            }
            sendExternalTurn(ext, request, modelRequest, projectRoot, inputImages, inputAttachments)
            return EnqueueAgentRequestResult.Accepted
        }
        if ((inputImages.isNotEmpty() || inputAttachments.isNotEmpty()) && currentSessionRejectsAttachments()) {
            return EnqueueAgentRequestResult.AttachmentsUnsupported
        }
        agentRunManager.enqueueAgentRequest(
            request = request,
            modelRequest = modelRequest,
            currentFile = currentFile,
            selectedCode = selectedCode,
            projectRoot = projectRoot,
            inputImages = inputImages,
            inputAttachments = inputAttachments,
            isAutoTrigger = isAutoTrigger,
            persistUserMessage = persistUserMessage,
            targetSessionId = targetSessionId ?: _currentSessionId.value
        )
        return EnqueueAgentRequestResult.Accepted
    }

    /** 外部会话所选工作流是否接收附件；内建工作流支持图片，插件工作流按清单能力协商。 */
    private fun externalWorkflowSupportsAttachments(session: ExternalSessionSummary): Boolean {
        val workflowId = session.workflowId
        if (workflowId.isNullOrBlank() || workflowId == AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID) return true
        val descriptor = workflowRegistry.findDescriptor(workflowId) ?: return false
        return descriptor.pluginId == null || descriptor.capabilities.attachments
    }

    /** 当前会话是否选中了声明附件能力的插件工作流；用于选择器改走 App 私有草稿缓存。 */
    fun currentSessionUsesPluginAttachmentWorkflow(): Boolean {
        val ext = _activeExternalSession.value
        val workflowId = ext?.workflowId ?: currentSessionState.value?.workflowId
        if (workflowId.isNullOrBlank() || workflowId == AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID) return false
        val descriptor = workflowRegistry.findDescriptor(workflowId) ?: return false
        return descriptor.pluginId != null && descriptor.capabilities.attachments
    }

    /** 当前本地会话明确选中了不支持附件的插件工作流时，在入队前拒绝以保留草稿。 */
    private fun currentSessionRejectsAttachments(): Boolean {
        if (_activeExternalSession.value != null) return false
        val workflowId = currentSessionState.value?.workflowId
        if (workflowId.isNullOrBlank() || workflowId == AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID) return false
        val descriptor = workflowRegistry.findDescriptor(workflowId) ?: return true
        return descriptor.pluginId != null && !descriptor.capabilities.attachments
    }

    /** 从当前会话队列移除指定条目（队列面板删除按钮）。 */
    fun removeQueuedRequest(id: String) {
        _currentSessionId.value?.let { agentRunManager.removeQueuedRequest(it, id) }
    }

    /** 调整当前会话队列条目的顺序（队列面板拖拽排序）。 */
    fun moveQueuedRequest(fromIndex: Int, toIndex: Int) {
        _currentSessionId.value?.let { agentRunManager.moveQueuedRequest(it, fromIndex, toIndex) }
    }

    /** 编辑当前会话队列条目的文本（队列面板编辑）。 */
    fun updateQueuedRequest(id: String, newText: String) {
        _currentSessionId.value?.let { agentRunManager.updateQueuedRequest(it, id, newText) }
    }

    /**
     * 把当前会话队列中某条消息立即插入正在运行的轮次：从队列移除，转成用户插话通知交给
     * 运行器的统一分发——忙碌时搭车注入本批工具结果，空闲时作为新一轮用户消息发送。
     */
    fun interjectQueuedRequest(id: String) {
        _currentSessionId.value?.let { agentRunManager.interjectQueuedRequest(it, id) }
    }

    fun resolveToolPermission(id: String, choice: PermissionChoice) {
        toolPermissionManager.resolve(id, choice)
    }

    fun resolveUserQuestion(id: String, answer: UserQuestionAnswer) {
        val cloud = cloudChat.state.value.pendingQuestion
        if (cloud != null && cloud.id == id) {
            cloudChat.answerQuestion(id, answer.answers.map {
                CloudQuestionAnswer(it.question, it.selected, it.customText)
            })
            return
        }
        askUserQuestionManager.resolve(id, answer)
    }

    fun resolveExternalQuestion(id: String, answer: UserQuestionAnswer): Boolean {
        val selectedSessionId = _activeExternalSession.value?.id ?: return false
        return externalSessionQuestionService.resolve(id, selectedSessionId, answer)
    }

    /** 停止当前工作区所有正在运行的 AI 会话并关闭所有终端标签（切换工作区/后端前调用）。 */
    fun stopAllAndCloseTerminal() {
        stopAllAgents()
        terminalSessionManager.tabs.value.map { it.id }.forEach { terminalSessionManager.closeTab(it) }
        terminalSessionProvider.listTabs().forEach { terminalSessionProvider.closeTab(it.id) }
    }

    /** 停止当前工作区所有正在运行的 AI 会话（切换工作区前调用）。 */
    fun stopAllAgents() {
        agentRunManager.stopAllAgents()
    }

    /**
     * 主动打断当前会话正在运行的 agent：取消协程（会一并取消挂起的网络请求与容器命令进程），
     * 并把「执行中」的工具占位行收尾为「已停止」，避免悬挂的 spinner 与孤儿记录。
     */
    fun stopAgent() {
        val sessionId = _currentSessionId.value ?: return
        stopAgentSession(sessionId)
    }

    /**
     * 停止指定会话的 AI 任务（子代理停止/用户手动停止共用）。
     * 取消 job 并把未完成的流式内容落库为「已停止」；队列下一条照常执行。
     */
    fun stopAgentSession(sessionId: String) {
        agentRunManager.stopAgentSession(sessionId)
    }

    // region 会话管理

    /**
     * 清掉一个会话的全部运行时状态（并发名额、通知队列、待发请求、job、流式/工具占位）。
     * UI 删除与 task(action="del") 共用的收尾：不清的话，取消中 job 的 finally 会对着
     * 已删除的会话补送通知或执行队列下一条——白烧一轮 LLM、往不存在的会话落孤儿消息。
     */
    private fun clearSessionRuntimeState(sessionId: String) {
        agentRunManager.clearSessionRuntimeState(sessionId)
        _inputDrafts.value = _inputDrafts.value - sessionId
        draftPrefs.edit().remove(sessionId).apply()
        _attachmentDrafts.value = _attachmentDrafts.value - sessionId
        attachmentDraftPrefs.edit().remove(sessionId).apply()
    }

    /** 新建会话；工作区里已有空会话时直接切过去复用（当前会话为空则优先），避免堆积空会话。 */
    fun newSession() = viewModelScope.launch {
        leaveExternalSessionForLocalSwitch()
        val focus = _workspaceFocus.value
        val ref = focus.ref
        val ws = focus.path
        if (ws.isBlank() || ref == null) return@launch
        val curId = _currentSessionId.value
        val scope = currentQueryScope()
        val currentBelongs = curId?.let { id ->
            sessionUseCase.getSessionById(id)?.let { scope?.belongsTo(it, ref, ws) == true }
        } == true
        val reusableId = if (curId != null && currentBelongs && sessionUseCase.isSessionEmpty(curId)) {
            curId
        } else {
            workspaceSessionsSnapshot(focus)
                .filter { !agentMessageDao.hasMessages(it.id) }
                .maxByOrNull { it.updatedAt }?.id
        }
        if (reusableId != null) {
            updateSelectedSessionId(reusableId)
            return@launch
        }
        // 新会话时异步重连未连接的 MCP server，让 manageMcp 新增的配置真正生效；
        // 不阻塞会话创建——MCP 环境未就绪/超时时不能卡住「新建会话」。
        mcpManager.reconnectUnconnectedAsync()
        val sid = createAndUpsertSession(ref, ws)
        pluginObservations.sessionCreated(sid, source = "user", workspaceRef = ref)
        updateSelectedSessionId(sid)
    }

    fun setCurrentSessionId(id: String) {
        leaveExternalSessionForLocalSwitch()
        if (_currentSessionId.value == id) return
        updateSelectedSessionId(id)
    }

    fun setSessionMode(mode: AgentMode) {
        val sid = _currentSessionId.value ?: return
        val workspaceRef = pluginObservations.captureWorkspaceRef()
        viewModelScope.launch {
            val previous = sessionUseCase.updateMode(sid, mode.name) ?: return@launch
            pluginObservations.modeChanged(sid, previous.name, mode.name, source = "user", workspaceRef = workspaceRef)
            // 工作期间切换：把新模式作为系统事件投递给运行中的 agent，本轮即时生效（见 StatefulAgentWorkflow）。
            // 连续切换时队列只保留最新一次，AI 只看到最终模式而非中间状态。
            // 空闲时无需投递——下一轮开轮会按新模式注入一次提醒。
            if (agentRunManager.isSessionRunning(sid)) {
                agentNotificationCenter.enqueue(
                    sid,
                    PendingNotification(
                        kind = AgentNotificationKind.MODE_CHANGE,
                        sourceId = "user",
                        title = mode.name,
                        outcome = NotificationOutcome.COMPLETED,
                        newMode = mode
                    )
                )
            }
        }
    }

    fun setSessionReasoningEffort(effort: ReasoningEffort) {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            sessionUseCase.updateReasoningEffort(sid, effort.name)
            // 同步记忆到模型级默认档位，供后续新建会话沿用
            val s = sessionUseCase.getSessionById(sid)?.toDomain()
            val pid = s?.providerId
            val model = s?.model
            if (!pid.isNullOrBlank() && !model.isNullOrBlank()) {
                modelReasoningEffortRepository.set(pid, model, effort.name)
            }
        }
    }

    fun setSessionFastMode(enabled: Boolean) {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            sessionUseCase.updateFastMode(sid, enabled)
        }
    }

    val workflows: StateFlow<List<WorkflowDescriptor>> = workflowRegistry.workflows

    fun setSessionWorkflow(workflowId: String?) {
        val normalized = workflowId?.trim()?.takeIf {
            it.isNotEmpty() && it != AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID
        }
        val ext = _activeExternalSession.value
        if (ext != null) {
            val updated = ext.copy(workflowId = normalized)
            _activeExternalSession.value = updated
            externalSessionStore.updateSummary(ext.sourceKey, ext.sessionId) {
                it.copy(workflowId = normalized)
            }
            return
        }
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            val existing = sessionUseCase.getSessionById(sid)
            if (existing?.workflowId == normalized) return@launch
            sessionUseCase.updateWorkflow(sid, normalized, workflowState = null)
        }
    }

    fun setSessionProviderModel(providerId: String, model: String) {
        val ext = _activeExternalSession.value
        if (ext != null) {
            val updated = ext.copy(providerId = providerId, model = model)
            _activeExternalSession.value = updated
            externalSessionStore.updateSummary(ext.sourceKey, ext.sessionId) {
                it.copy(providerId = providerId, model = model)
            }
            return
        }
        val sid = _currentSessionId.value ?: return
        agentRunManager.clearContextUsage(sid)
        val workspaceRef = pluginObservations.captureWorkspaceRef()
        viewModelScope.launch {
            val previous = sessionUseCase.changeProviderModel(sid, providerId, model) ?: return@launch
            pluginObservations.modelChanged(sid, previous.providerId, previous.model, providerId, model, workspaceRef)
            agentRunManager.clearContextUsage(sid)
            // 空会话中的选择视为「新会话默认模型」，供下次新建会话沿用
            if (sessionUseCase.isSessionEmpty(sid)) {
                defaultModelSettingsRepository.setDefaultModel(providerId, model)
            }
        }
    }

    /** 输入框 `@` 文件引用菜单状态。 */
    private val _fileMentionState = MutableStateFlow<FileMentionState>(FileMentionState.Idle)
    val fileMentionState: StateFlow<FileMentionState> = _fileMentionState.asStateFlow()

    private var fileMentionJob: Job? = null

    /**
     * 打开 `@` 菜单：当前无清单时拉取一次；一次 `@` 会话内（[dismissFileMention] 前）不重复拉取。
     */
    fun requestFileMention() {
        val current = _fileMentionState.value
        if (current is FileMentionState.Ready || current is FileMentionState.Loading) return
        fileMentionJob?.cancel()
        _fileMentionState.value = FileMentionState.Loading
        fileMentionJob = viewModelScope.launch {
            val result = fileMentionRepository.loadFiles(_currentWorkspace.value)
            _fileMentionState.value = when (result) {
                is FileMentionRepository.LoadResult.Success -> FileMentionState.Ready(result.files)
                FileMentionRepository.LoadResult.Unavailable -> FileMentionState.Unavailable
                is FileMentionRepository.LoadResult.Failed -> FileMentionState.Error(result.message)
            }
        }
    }

    /** 关闭 `@` 菜单：丢弃清单，下次打开重新拉取，保证拿到最新文件列表。 */
    fun dismissFileMention() {
        fileMentionJob?.cancel()
        fileMentionJob = null
        _fileMentionState.value = FileMentionState.Idle
    }

    /** 在已就绪的清单里匹配当前查询；未就绪返回空。 */
    fun matchFileMentions(query: String): List<String> {
        val files = (_fileMentionState.value as? FileMentionState.Ready)?.files ?: return emptyList()
        return fileMentionRepository.match(files, query)
    }

    /** 暴露给 UI：输入框 `/` 菜单展示的命令列表（内置命令 + 已启用技能）。 */
    val slashCommands: StateFlow<List<SlashCommand>> get() = slashCommandRegistry.commands

    /** 重新扫描技能并刷新命令菜单；进入 `/` 菜单时调用，反映技能的增删改。 */
    fun refreshSlashCommands() {
        viewModelScope.launch { slashCommandRegistry.refresh(force = true) }
    }

    /** /init —— 触发 agent 回合，分析代码库并生成/改进项目规则文件。 */
    override fun initProject(prompt: String) {
        val sid = _currentSessionId.value ?: return
        enqueueAgentRequest(
            request = prompt,
            projectRoot = _currentWorkspace.value,
            targetSessionId = sid,
            isAutoTrigger = true
        )
    }

    /** 技能触发 —— 把技能正文作为本轮指令执行。 */
    override fun runSkill(skill: Skill, args: String) {
        val sid = _currentSessionId.value ?: return
        enqueueAgentRequest(
            request = SlashCommandRegistry.buildSkillPrompt(skill, args),
            projectRoot = _currentWorkspace.value,
            targetSessionId = sid,
            isAutoTrigger = true
        )
    }

    /** /usage —— 以 Markdown 表格输出今日与累计的调用次数、token 用量与预估费用。 */
    override fun showUsage() {
        val sid = _currentSessionId.value ?: return
        agentRunManager.showUsage(sid)
    }

    /** /goal —— 管理当前会话的持续目标。 */
    override fun setSessionGoal(rawArgs: String) {
        val sid = _currentSessionId.value ?: return
        agentRunManager.setSessionGoal(sid, rawArgs, _currentWorkspace.value)
    }

    /** UI：暂停/恢复当前会话的 goal 自主循环。 */
    fun setGoalPaused(paused: Boolean) {
        val sid = _currentSessionId.value ?: return
        agentRunManager.setGoalPaused(sid, paused)
    }

    /** UI：清除当前会话的 goal。 */
    fun clearGoal() {
        val sid = _currentSessionId.value ?: return
        agentRunManager.clearGoal(sid)
    }

    /** /compress —— 手动触发当前会话的上下文压缩。 */
    override fun compactCurrentSession() {
        val sid = _currentSessionId.value ?: return
        agentRunManager.compactSession(sid)
    }

    /**
     * 用户批准计划，唤醒 workflow 继续在 BUILD 模式执行。
     * 绑定请求 id：多会话下面板展示的可能是较早挂起的请求，隐式取队列头会批错对象；
     * 过期 id（已被通知路径解决）在 Manager 侧是 no-op。
     */
    fun approvePlanAndBuild(id: String) {
        if (cloudChat.state.value.pendingPlanApproval?.id == id) {
            cloudChat.decideCloudPlan(id, approve = true)
            return
        }
        planApprovalManager.resolve(id, PlanApprovalChoice.APPROVE)
    }

    /** 用户选择继续反馈，唤醒 workflow 回滚到 PLAN 模式。绑定请求 id，理由同 [approvePlanAndBuild]。 */
    fun refinePlan(id: String) {
        if (cloudChat.state.value.pendingPlanApproval?.id == id) {
            cloudChat.decideCloudPlan(id, approve = false)
            return
        }
        planApprovalManager.resolve(id, PlanApprovalChoice.REFINE)
    }

    fun selectSession(id: String) {
        leaveExternalSessionForLocalSwitch()
        if (_currentSessionId.value == id) return
        updateSelectedSessionId(id)
    }

    // region 云端会话

    /** 侧边栏浏览的容器；[profileId] 为 null 表示本地容器。 */
    data class CloudContainerTarget(val profileId: String, val name: String)

    private val _cloudSessions = MutableStateFlow<List<CloudSessionSummary>>(emptyList())
    val cloudSessions: StateFlow<List<CloudSessionSummary>> = _cloudSessions.asStateFlow()

    /**
     * 当前云会话的排队位次。
     *
     * 服务端快照里的会话不带队列信息，位次来自列表接口（侧边栏和聊天页共用同一份轮询结果）。
     */
    val cloudQueueInfo: StateFlow<com.mini.bot.feature.cloud.data.CloudQueueInfo?> = combine(
        cloudState,
        _cloudSessions,
    ) { cloud, sessions ->
        val id = cloud.session?.id ?: return@combine null
        val summary = sessions.firstOrNull { it.id == id } ?: return@combine null
        summary.queuePosition?.let { position ->
            com.mini.bot.feature.cloud.data.CloudQueueInfo(
                position = position,
                total = summary.queueTotal,
                activeTurns = summary.activeTurns,
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _cloudContainers = MutableStateFlow<List<CloudContainer>>(emptyList())
    val cloudContainers: StateFlow<List<CloudContainer>> = _cloudContainers.asStateFlow()

    private val _cloudWorkspaces = MutableStateFlow<List<CloudWorkspace>>(emptyList())
    val cloudWorkspaces: StateFlow<List<CloudWorkspace>> = _cloudWorkspaces.asStateFlow()

    val cloudBrowseWorkspaceName: StateFlow<String> = _cloudBrowseTarget
        .map { it?.workspaceName.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, _cloudBrowseTarget.value?.workspaceName.orEmpty())

    val selectedCloudWorkspaceId: StateFlow<String?> = _cloudBrowseTarget
        .map { it?.workspaceId?.takeIf { id -> id.isNotBlank() } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, _cloudBrowseTarget.value?.workspaceId?.takeIf { it.isNotBlank() })

    private val _cloudWorkspacesLoading = MutableStateFlow(false)
    val cloudWorkspacesLoading: StateFlow<Boolean> = _cloudWorkspacesLoading.asStateFlow()

    /** 并发刷新时只让最后一次请求落地，避免冷启动的默认 cloud-file 覆盖已恢复会话的工作区。 */
    private var cloudWorkspaceRequestId = 0L

    /** 只在会话本身切换时同步文件页，聊天轮次更新不把用户手动选的工作区弹回去。 */
    private var lastCloudSessionWorkspaceSyncId: String? = null


    private val _cloudSessionsLoading = MutableStateFlow(false)
    val cloudSessionsLoading: StateFlow<Boolean> = _cloudSessionsLoading.asStateFlow()

    private val _cloudSessionsError = MutableStateFlow<String?>(null)
    val cloudSessionsError: StateFlow<String?> = _cloudSessionsError.asStateFlow()

    val activeCloudSession: StateFlow<CloudSessionSummary?> = cloudChat.state
        .map { it.session }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        // 进程重建后仍停在云端容器：完整恢复容器、工作区与会话；只有云端连不上才退回本地。
        cloudPrefs.containerProfileId()?.let { profileId ->
            viewModelScope.launch { restoreCloudContainerAtStartup(profileId) }
        }
        // 冷启动恢复的云端会话可能绑在 legacy 等工作区：文件页要跟着会话走，而不是固定 cloud-file。
        viewModelScope.launch {
            activeCloudSession.collect { session ->
                if (session == null || session.workspaceId.isNullOrBlank()) return@collect
                if (session.id == lastCloudSessionWorkspaceSyncId) return@collect
                lastCloudSessionWorkspaceSyncId = session.id
                val target = _cloudBrowseTarget.value
                if (target?.profileId == session.profileId && target.workspaceId != session.workspaceId) {
                    refreshCloudWorkspaces(session.profileId, preferredWorkspaceId = session.workspaceId)
                }
            }
        }
    }

    val cloudPendingApproval: StateFlow<CloudPendingApproval?> = cloudChat.state
        .map { it.pendingApproval }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 因超时被跳过的审批：用于底部提示条，点一下就能重试这一步。 */
    val cloudExpiredApproval: StateFlow<CloudPendingApproval?> = cloudChat.state
        .map { it.expiredApproval }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 云端正在整理上下文：与本地压缩共用尾部状态行，避免十几秒里只显示「正在思考」。 */
    val cloudCompacting: StateFlow<Boolean> = cloudChat.state
        .map { it.compacting }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _cloudModelNotice = MutableStateFlow<String?>(null)

    /** 云端切模型失败的提示，由聊天页取走展示后清空。 */
    val cloudModelNotice: StateFlow<String?> = _cloudModelNotice.asStateFlow()

    fun consumeCloudModelNotice() {
        _cloudModelNotice.value = null
    }

    val cloudChatRunning: StateFlow<Boolean> = cloudChat.state
        .map { it.running }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private var cloudApi: CloudSessionApi? = null

    private fun cloudApi(): CloudSessionApi =
        cloudApi ?: CloudSessionApi(context).also { cloudApi = it }

    fun isCloudConfigured(): Boolean = cloudApi().isConfigured

    /**
     * 拉取某个云端容器的工作区列表，并把文件页切到其中一个。
     * [preferredWorkspaceId] 用于打开已有会话时优先落到会话绑定的工作区；否则落到 cloud-file 默认工作区。
     */
    fun refreshCloudWorkspaces(
        profileId: String,
        preferredWorkspaceId: String? = null,
        onResult: (List<CloudWorkspace>) -> Unit = {},
    ) {
        if (!cloudApi().isConfigured) return
        val requestId = ++cloudWorkspaceRequestId
        _cloudWorkspacesLoading.value = true
        viewModelScope.launch {
            runCatching { cloudApi().listWorkspaces(profileId) }
                .onSuccess { workspaces ->
                    if (requestId != cloudWorkspaceRequestId) return@onSuccess
                    _cloudWorkspaces.value = workspaces
                    val target = _cloudBrowseTarget.value
                    val preferred = preferredWorkspaceId
                        ?: target?.workspaceId?.takeIf { id -> workspaces.any { it.id == id } }
                        ?: workspaces.firstOrNull { it.isDefault }?.id
                        ?: workspaces.firstOrNull()?.id
                    val workspace = workspaces.firstOrNull { it.id == preferred }
                    if (workspace != null) {
                        val profileName = _containerTarget.value?.takeIf { it.profileId == profileId }?.name
                            ?: target?.takeIf { it.profileId == profileId }?.profileName
                            ?: profileId
                        _cloudBrowseTarget.value = CloudBrowseTarget(
                            profileId = profileId,
                            profileName = profileName,
                            workspaceId = workspace.id,
                            workspaceName = workspace.name,
                        )
                    }
                    onResult(workspaces)
                }
                .onFailure { FileLogger.w(TAG, "读取云端工作区失败", it) }
            if (requestId == cloudWorkspaceRequestId) _cloudWorkspacesLoading.value = false
        }
    }

    /** 文件页/新建会话切换到某个云端工作区；已有会话的 workspaceId 不变。 */
    fun selectCloudWorkspace(workspace: CloudWorkspace) {
        val target = _cloudBrowseTarget.value ?: return
        _cloudBrowseTarget.value = target.copy(
            workspaceId = workspace.id,
            workspaceName = workspace.name,
        )
    }

    /**
     * 聊天页顶部切换云端工作区：除了更新文件页浏览目标，还要把当前会话切到该工作区。
     * 有最近会话就打开最近一条，没有就回到新会话页，下一次发送按新工作区建会话。
     * 会话运行中不切换，避免界面换了工作区而服务端任务还写在旧目录。
     */
    fun switchCloudWorkspace(workspace: CloudWorkspace) {
        if (cloudChatRunning.value) return
        val target = _cloudBrowseTarget.value ?: return
        if (target.workspaceId == workspace.id) return
        selectCloudWorkspace(workspace)
        val active = activeCloudSession.value
        if (active?.workspaceId == workspace.id) return
        // 切工作区就是切会话：本地列表有最近一条先开它；没有就让服务端补一个空会话，
        // 这样侧边栏、聊天页和工作区永远是同一份状态。
        val known = _cloudSessions.value
            .filter { it.profileId == workspace.profileId && it.workspaceId == workspace.id }
            .maxByOrNull { it.updatedAt }
        if (known != null) {
            openCloudSession(known)
            return
        }
        val bindingHint = cloudChat.state.value.modelBindingId
            ?.takeIf { cloudChat.state.value.session?.profileId == workspace.profileId }
        viewModelScope.launch {
            val conversation = resolveCloudWorkspaceConversation(workspace.profileId, workspace.id, bindingHint)
            if (conversation != null) openCloudSession(conversation) else cloudChat.close()
        }
    }

    fun createCloudWorkspace(name: String, onResult: (CloudWorkspace?) -> Unit = {}) {
        val target = _cloudBrowseTarget.value ?: return onResult(null)
        val bindingHint = cloudChat.state.value.modelBindingId
            ?.takeIf { cloudChat.state.value.session?.profileId == target.profileId }
        viewModelScope.launch {
            val created = runCatching { cloudApi().createWorkspace(target.profileId, name) }
                .getOrElse {
                    FileLogger.w(TAG, "新建云端工作区失败", it)
                    onResult(null)
                    return@launch
                }
            // 先把新工作区放进本地列表并选中，网络慢或刷新失败也不会出现“建完还是旧页面”。
            _cloudWorkspaces.value = (_cloudWorkspaces.value + created).distinctBy { it.id }
            selectCloudWorkspace(created)
            refreshCloudWorkspaces(target.profileId, preferredWorkspaceId = created.id)
            viewModelScope.launch {
                // 新工作区默认带一条空白会话并直接打开，和本地新建工作区的体验一致。
                val conversation = resolveCloudWorkspaceConversation(
                    profileId = created.profileId,
                    workspaceId = created.id,
                    bindingHint = bindingHint,
                )
                if (conversation != null) {
                    openCloudSession(conversation)
                } else {
                    cloudChat.close()
                }
                onResult(created)
            }
        }
    }

    /**
     * 切到一个工作区时确定要打开的会话：服务端已有会话就开最近一条，没有就建一条空会话。
     * 已有会话时开最近一条；一条都没有才创建空会话，避免每切一次工作区就多一条“云端会话”。
     */
    private suspend fun resolveCloudWorkspaceConversation(
        profileId: String,
        workspaceId: String,
        bindingHint: String?,
    ): CloudSessionSummary? {
        runCatching { cloudApi().listSessions() }
            .onSuccess { _cloudSessions.value = it }
            .onFailure { FileLogger.w(TAG, "刷新云端会话列表失败", it) }
        val sessions = _cloudSessions.value.filter {
            it.profileId == profileId && it.workspaceId == workspaceId
        }
        sessions.maxByOrNull { it.updatedAt }?.let { return it }
        return createBlankCloudSession(profileId, workspaceId, bindingHint)
    }

    /** 新云端会话沿用偏好设置里的默认模型；没设默认时退回第一个启用的提供商。 */
    private suspend fun resolveDefaultCloudBinding(profileId: String): String? {
        val defaultId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
        val provider = defaultId?.let { providerRepository.getProviderById(it) }
            ?: providerRepository.getAllProviders().first().firstOrNull { it.isEnabled }
            ?: return null
        val defaultModel = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
        val prepared = if (defaultModel != null) provider.copy(selectedModel = defaultModel) else provider
        return runCatching { cloudApi().syncModel(prepared, profileId).id }.getOrNull()
    }

    fun renameCloudWorkspace(workspace: CloudWorkspace, newName: String) {
        viewModelScope.launch {
            runCatching { cloudApi().renameWorkspace(workspace.profileId, workspace.id, newName) }
                .onSuccess { updated ->
                    _cloudWorkspaces.value = _cloudWorkspaces.value.map {
                        if (it.id == updated.id) updated else it
                    }
                    val target = _cloudBrowseTarget.value
                    if (target?.workspaceId == updated.id) {
                        _cloudBrowseTarget.value = target.copy(workspaceName = updated.name)
                    }
                }
                .onFailure { FileLogger.w(TAG, "重命名云端工作区失败", it) }
        }
    }

    /**
     * 开关工作区对外发布。
     *
     * 打开时服务端会重建该工作区容器以挂上端口映射：容器里装过的软件会丢，`/workspace` 文件不受影响。
     */
    fun publishCloudWorkspace(
        workspace: CloudWorkspace,
        containerPort: Int?,
        onResult: (Boolean, String?, String?) -> Unit = { _, _, _ -> },
    ) {
        viewModelScope.launch {
            val result = runCatching {
                if (containerPort == null) {
                    cloudApi().unpublishWorkspace(workspace.profileId, workspace.id)
                } else {
                    cloudApi().publishWorkspace(workspace.profileId, workspace.id, containerPort)
                }
            }
            result.onSuccess { response ->
                _cloudWorkspaces.value = _cloudWorkspaces.value.map {
                    if (it.id == response.workspace.id) response.workspace else it
                }
                onResult(true, response.url, null)
            }.onFailure {
                FileLogger.w(TAG, "切换云端工作区发布失败", it)
                val code = (it as? CloudSessionException)?.code.orEmpty()
                val message = when (code) {
                    "publish_port_exhausted" -> "可用端口已用完"
                    "invalid_port" -> "端口需在 1-65535 之间"
                    else -> it.message ?: it.javaClass.simpleName
                }
                onResult(false, null, message)
            }
        }
    }

    fun deleteCloudWorkspace(workspace: CloudWorkspace, onResult: (Boolean, String?) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            val target = _cloudBrowseTarget.value
            val containerName = _containerTarget.value?.takeIf { it.profileId == workspace.profileId }?.name
                ?: target?.takeIf { it.profileId == workspace.profileId }?.profileName
                ?: workspace.profileId
            val wasActiveWorkspace = target?.workspaceId == workspace.id ||
                activeCloudSession.value?.workspaceId == workspace.id
            runCatching { cloudApi().deleteWorkspace(workspace.profileId, workspace.id, deleteSessions = true) }
                .onSuccess {
                    if (wasActiveWorkspace) {
                        closeCloudSession()
                        cloudPrefs.clearWorkspace()
                    }
                    if (_cloudBrowseTarget.value?.workspaceId == workspace.id) {
                        _cloudBrowseTarget.value = _cloudBrowseTarget.value?.copy(workspaceId = "", workspaceName = "")
                    }
                    if (wasActiveWorkspace && _containerTarget.value?.profileId == workspace.profileId) {
                        // 删掉当前工作区后回到同容器的默认工作区，不能停在空白会话页。
                        openCloudContainerConversation(workspace.profileId, containerName)
                    } else {
                        refreshCloudWorkspaces(workspace.profileId)
                        refreshCloudSessions(quiet = true)
                    }
                    onResult(true, null)
                }
                .onFailure {
                    FileLogger.w(TAG, "删除云端工作区失败", it)
                    val code = (it as? CloudSessionException)?.code.orEmpty()
                    val message = when (code) {
                        "workspace_busy" -> "该工作区还有会话在运行，请先停止"
                        "workspace_in_use" -> "该工作区还有会话，未能删除"
                        "workspace_default" -> "默认工作区不能删除"
                        else -> it.message ?: it.javaClass.simpleName
                    }
                    onResult(false, message)
                }
        }
    }

    /** 拉取控制面上的云容器列表，供新建会话时选择运行位置。 */
    fun refreshCloudContainers(onResult: (List<com.mini.bot.feature.cloud.data.CloudContainer>) -> Unit = {}) {
        if (!cloudApi().isConfigured) return
        viewModelScope.launch {
            runCatching { cloudApi().listContainers() }
                .onSuccess { containers ->
                    _cloudContainers.value = containers
                    dropStaleCloudTarget(containers)
                    onResult(containers)
                }
                .onFailure { FileLogger.w(TAG, "读取云端容器失败", it) }
        }
    }

    /**
     * 暂停云容器：停掉运行实例，容器与卷都保留，下次进会话自动拉起。
     *
     * 界面只关心"动作有没有成功"，失败原因交给回调里的提示语，避免把服务端错误原文铺出去。
     */
    fun pauseCloudContainer(profileId: String, onResult: (Boolean, String?) -> Unit = { _, _ -> }) {
        mutateCloudContainer(onResult) { cloudApi().stopContainer(profileId) }
    }

    /** 归档云容器：删除容器、保留记录与卷；保留期内随时可恢复。 */
    fun archiveCloudContainer(profileId: String, onResult: (Boolean, String?) -> Unit = { _, _ -> }) {
        mutateCloudContainer(onResult) { cloudApi().archiveContainer(profileId) }
    }

    fun restoreCloudContainer(profileId: String, onResult: (Boolean, String?) -> Unit = { _, _ -> }) {
        mutateCloudContainer(onResult) { cloudApi().restoreContainer(profileId) }
    }

    /** 销毁云容器：不可撤销，确认名由用户在弹窗里手动输入。 */
    fun purgeCloudContainer(profileId: String, confirmName: String, onResult: (Boolean, String?) -> Unit = { _, _ -> }) {
        mutateCloudContainer(onResult) { cloudApi().purgeContainer(profileId, confirmName) }
    }

    private fun mutateCloudContainer(
        onResult: (Boolean, String?) -> Unit,
        action: suspend () -> com.mini.bot.feature.cloud.data.CloudContainer,
    ) {
        if (!cloudApi().isConfigured) {
            onResult(false, null)
            return
        }
        viewModelScope.launch {
            runCatching { action() }
                .onSuccess {
                    // 动作成功后立即刷新列表：暂停与归档会改变阶段，销毁会直接从列表里消失。
                    refreshCloudContainers()
                    onResult(true, null)
                }
                .onFailure {
                    FileLogger.w(TAG, "云端容器操作失败", it)
                    onResult(false, it.message)
                }
        }
    }

    /**
     * 上次浏览的容器在服务器上已被删除（或者换了一台控制面）时退回本地，
     * 否则侧边栏会一直筛一个不存在的容器，列表永远是空的。
     */
    private fun dropStaleCloudTarget(containers: List<CloudContainer>) {
        val target = _containerTarget.value ?: return
        if (containers.any { it.profile.id == target.profileId }) return
        fallbackToLocalContainer(forgetContainer = true)
    }

    /** 云端轮次状态/标题变化时静默拉一次列表，保证侧边栏的运行态和标题跟聊天页一致。 */
    private var lastCloudListSyncAt = 0L

    private fun syncCloudListSoon() {
        val now = System.currentTimeMillis()
        if (now - lastCloudListSyncAt < 1_500L) return
        lastCloudListSyncAt = now
        refreshCloudSessions(quiet = true)
    }

    fun refreshCloudSessions(quiet: Boolean = _cloudSessions.value.isNotEmpty()) {
        if (!cloudApi().isConfigured) {
            _cloudSessions.value = emptyList()
            // 控制面已解绑/清空时，持久化的云端容器不再可用，回退到本地视图。
            if (_containerTarget.value != null) fallbackToLocalContainer(forgetContainer = true)
            return
        }
        ensureCloudListObserver()
        if (_cloudSessionsLoading.value) return
        if (!quiet) _cloudSessionsLoading.value = true
        viewModelScope.launch {
            runCatching { cloudApi().listSessions() }
                .onSuccess {
                    _cloudSessions.value = it
                    _cloudSessionsError.value = null
                }
                .onFailure {
                    _cloudSessionsError.value = it.message ?: it.javaClass.simpleName
                }
            if (!quiet) _cloudSessionsLoading.value = false
        }
    }

    private var cloudListObserverStarted = false

    /**
     * 会话在跑/在等审批、首条消息生成标题后，列表要跟着变，不用等用户手动刷新。
     * 只在真正用过云会话之后才订阅，避免纯本地用户也提前构造云端控制器。
     */
    private fun ensureCloudListObserver() {
        if (cloudListObserverStarted) return
        cloudListObserverStarted = true
        viewModelScope.launch {
            cloudChat.state
                .map { Triple(it.session?.id, it.session?.title, it.running) }
                .distinctUntilChanged()
                .collect { (sessionId, title, running) ->
                    if (sessionId == null && title == null && !running) return@collect
                    syncCloudListSoon()
                }
        }
    }

    /** 云端会话改名；成功后本地列表与当前会话标题一起更新，再静默校准一次服务端列表。 */
    fun renameCloudSession(session: CloudSessionSummary, title: String) {
        val clean = title.trim()
        if (clean.isEmpty() || clean == session.title) return
        viewModelScope.launch {
            runCatching { cloudApi().updateSession(session.id, title = clean) }
                .onSuccess { updated ->
                    _cloudSessions.value = _cloudSessions.value.map {
                        if (it.id == updated.id) it.copy(title = updated.title) else it
                    }
                    if (cloudChat.state.value.session?.id == updated.id) {
                        cloudChat.applyTitle(updated.title)
                    }
                }
        }
    }

    /** 云端会话置顶/取消置顶；列表按置顶优先排序。 */
    fun togglePinCloudSession(session: CloudSessionSummary) {
        val target = !session.pinned
        viewModelScope.launch {
            runCatching { cloudApi().updateSession(session.id, pinned = target) }
                .onSuccess {
                    _cloudSessions.value = _cloudSessions.value
                        .map { row -> if (row.id == session.id) row.copy(pinned = target) else row }
                        .sortedWith(compareByDescending<CloudSessionSummary> { it.pinned }
                            .thenByDescending { it.updatedAt })
                }
        }
    }

    /** 删除云端会话；删的是当前打开的会话时先退回列表，避免继续向已删除的会话发消息。 */
    fun deleteCloudSession(session: CloudSessionSummary) {
        viewModelScope.launch {
            runCatching { cloudApi().deleteSession(session.id) }
                .onSuccess {
                    if (cloudChat.state.value.session?.id == session.id) {
                        closeCloudSession()
                        cloudPrefs.clearSession()
                    }
                    _cloudSessions.value = _cloudSessions.value.filterNot { it.id == session.id }
                }
        }
    }

    /**
     * 切换侧边栏要浏览的容器。切走时先退出当前云会话，避免会话 id 与容器归属不一致；
     * 切到云端容器会顺手刷新该容器的会话列表。
     */
    fun selectContainer(profileId: String?, name: String) {
        leaveExternalSessionForLocalSwitch()
        closeCloudSession()
        val previousProfileId = _containerTarget.value?.profileId
        _containerTarget.value = profileId?.let { CloudContainerTarget(it, name) }
        if (profileId != null) {
            // 工作区列表拿到之前先清空文件页的云端目标，避免沿用上一个容器的工作区。
            _cloudBrowseTarget.value = CloudBrowseTarget(profileId, name, "", "")
            _cloudWorkspaces.value = emptyList()
            _cloudSessions.value = emptyList()
            _cloudSessionsError.value = null
            cloudPrefs.saveContainer(profileId, name)
            if (previousProfileId != profileId) cloudPrefs.clearWorkspace()
            // 点容器就和冷启动同一条路径：恢复该容器的工作区并在里面开会话或开最近会话。
            viewModelScope.launch { openCloudContainerConversation(profileId, name) }
        } else {
            _cloudBrowseTarget.value = null
            _cloudWorkspaces.value = emptyList()
            _cloudSessions.value = emptyList()
            _cloudSessionsError.value = null
            cloudPrefs.clearContainer()
            openLocalContainerConversation(applyStartupPreference = false)
        }
    }

    /** 云端子代理卡片：直接切换当前云端会话到子会话，不把它塞进顶层会话列表。 */
    fun openCloudSubagent(id: String) {
        cloudChat.openSubagent(id)
    }

    fun stopCloudSubagent(id: String) {
        cloudChat.stopSubagent(id)
    }

    fun openCloudSession(session: CloudSessionSummary) {
        leaveExternalSessionForLocalSwitch()
        val name = _cloudContainers.value.firstOrNull { it.profile.id == session.profileId }?.profile?.name
            ?.ifBlank { null } ?: session.profileId
        _containerTarget.value = CloudContainerTarget(session.profileId, name)
        val knownWorkspace = _cloudWorkspaces.value.firstOrNull { it.id == session.workspaceId }
        _cloudBrowseTarget.value = CloudBrowseTarget(
            profileId = session.profileId,
            profileName = name,
            workspaceId = session.workspaceId.orEmpty(),
            workspaceName = knownWorkspace?.name.orEmpty(),
        )
        cloudPrefs.saveContainer(session.profileId, name)
        if (!session.workspaceId.isNullOrBlank()) {
            cloudPrefs.saveWorkspace(session.workspaceId, knownWorkspace?.name.orEmpty())
        }
        cloudPrefs.saveSession(session.id)
        refreshCloudWorkspaces(session.profileId, preferredWorkspaceId = session.workspaceId)
        cloudChat.open(session)
    }

    /**
     * 冷启动恢复云端容器：容器、工作区和会话都按关闭前落下的指针恢复。
     * 容器与工作区列表都成功拉回才算“云端在线”；任一请求失败就退回本地容器。
     */
    private suspend fun restoreCloudContainerAtStartup(profileId: String) {
        val api = cloudApi()
        if (!api.isConfigured) {
            fallbackToLocalContainer(forgetContainer = true)
            return
        }
        val containers = runCatching { api.listContainers() }.getOrElse {
            FileLogger.w(TAG, "启动恢复云端容器失败，退回本地", it)
            fallbackToLocalContainer(forgetContainer = false)
            return
        }
        if (_containerTarget.value?.profileId != profileId) return
        _cloudContainers.value = containers
        val container = containers.firstOrNull { it.profile.id == profileId }
        if (container == null) {
            fallbackToLocalContainer(forgetContainer = true)
            return
        }
        val name = container.profile.name.ifBlank { cloudPrefs.containerName().ifBlank { profileId } }
        _containerTarget.value = CloudContainerTarget(profileId, name)
        openCloudContainerConversation(profileId, name)
    }

    /**
     * 进入一个云端容器：拉工作区和会话，再按启动偏好选出要打开的会话。
     * 冷启动和手动点容器共用这条路径，避免两套逻辑对“云端在线/离线”判断不一致。
     */
    private suspend fun openCloudContainerConversation(profileId: String, name: String) {
        val api = cloudApi()
        if (!api.isConfigured) {
            fallbackToLocalContainer(forgetContainer = true)
            return
        }
        if (_containerTarget.value?.profileId != profileId) return
        val workspaces = runCatching { api.listWorkspaces(profileId) }.getOrElse {
            FileLogger.w(TAG, "读取云端工作区失败，退回本地", it)
            fallbackToLocalContainer(forgetContainer = false)
            return
        }
        if (_containerTarget.value?.profileId != profileId) return
        _cloudWorkspaces.value = workspaces
        var workspace = chooseCloudWorkspace(workspaces)
        if (workspace != null) {
            _cloudBrowseTarget.value = CloudBrowseTarget(profileId, name, workspace.id, workspace.name)
            cloudPrefs.saveWorkspace(workspace.id, workspace.name)
        } else {
            _cloudBrowseTarget.value = CloudBrowseTarget(profileId, name, "", "")
        }

        val sessions = runCatching { api.listSessions() }.getOrElse {
            FileLogger.w(TAG, "读取云端会话失败，退回本地", it)
            fallbackToLocalContainer(forgetContainer = false)
            return
        }
        if (_containerTarget.value?.profileId != profileId) return
        _cloudSessions.value = sessions
        _cloudSessionsError.value = null
        // 工作区列表为空但会话还在（例如 legacy 工作区被隐藏）时，跟随最近会话的工作区，不能凭空新建。
        if (workspace == null) {
            val inferredId = sessions
                .filter { it.profileId == profileId }
                .maxByOrNull { it.updatedAt }
                ?.workspaceId
                ?.takeIf { it.isNotBlank() }
            if (inferredId != null) {
                val inferredName = "云端工作区 ${inferredId.take(8)}"
                workspace = CloudWorkspace(
                    id = inferredId,
                    profileId = profileId,
                    name = inferredName,
                )
                _cloudBrowseTarget.value = CloudBrowseTarget(profileId, name, inferredId, inferredName)
                cloudPrefs.saveWorkspace(inferredId, inferredName)
            }
        }
        openStartupCloudConversation(profileId, workspace, sessions)
    }

    /** 恢复时优先选关闭前的工作区；它被删了才退回默认工作区。 */
    private fun chooseCloudWorkspace(workspaces: List<CloudWorkspace>): CloudWorkspace? {
        if (workspaces.isEmpty()) return null
        val savedId = cloudPrefs.workspaceId()
        return workspaces.firstOrNull { it.id == savedId }
            ?: workspaces.firstOrNull { it.isDefault }
            ?: workspaces.firstOrNull()
    }

    /**
     * 在已恢复的云端工作区里按“启动时会话”偏好选会话：
     * 新开会话复用空会话或补一条；打开最近会话优先恢复关闭前那条，失效则取最近一条。
     * 两条路径都只操作当前云端容器，不会创建或选中本地会话。
     */
    private suspend fun openStartupCloudConversation(
        profileId: String,
        workspace: CloudWorkspace?,
        sessions: List<CloudSessionSummary>,
    ) {
        val workspaceId = workspace?.id
        val scoped = if (workspaceId != null) {
            sessions.filter { it.profileId == profileId && it.workspaceId == workspaceId }
        } else {
            emptyList()
        }
        val mode = generalSettingsRepository.startupSessionMode()
        val preferred = when (mode) {
            StartupSessionMode.NEW_SESSION -> scoped
                .filter { it.lastSeq == 0L }
                .maxByOrNull { it.updatedAt }
            StartupSessionMode.RECENT_SESSION -> {
                val savedId = cloudPrefs.sessionId()
                scoped.firstOrNull { it.id == savedId }
                    ?: scoped.maxByOrNull { it.updatedAt }
            }
        }
        val conversation = preferred
            ?: createBlankCloudSession(profileId, workspaceId, bindingHint = null)
        if (conversation != null) {
            openCloudSession(conversation)
        } else {
            // 云端仍然在线，只是这个工作区暂时建不出会话：留在云端新会话页，不退本地。
            cloudChat.close()
            _cloudSessionsError.value = "云端会话创建失败，请稍后重试"
        }
    }

    private suspend fun createBlankCloudSession(
        profileId: String,
        workspaceId: String?,
        bindingHint: String?,
    ): CloudSessionSummary? {
        val bindingId = bindingHint ?: resolveDefaultCloudBinding(profileId)
        val created = runCatching {
            cloudApi().createSession(profileId, CLOUD_SESSION_TITLE, bindingId, workspaceId)
        }.getOrElse {
            FileLogger.w(TAG, "创建云端空白会话失败", it)
            return null
        }
        _cloudSessions.value = (_cloudSessions.value + created).distinctBy { it.id }
        refreshCloudSessions(quiet = true)
        return created
    }

    /**
     * 云端不可用时的唯一退路：退出云端容器并恢复本地会话。
     * 网络临时失败保留容器指针，下次启动仍会先尝试云端；只有控制面解绑或容器被删才清掉指针。
     */
    private fun fallbackToLocalContainer(forgetContainer: Boolean) {
        if (forgetContainer) cloudPrefs.clearContainer()
        _containerTarget.value = null
        _cloudBrowseTarget.value = null
        _cloudWorkspaces.value = emptyList()
        _cloudSessions.value = emptyList()
        _cloudSessionsError.value = null
        cloudChat.close()
        openLocalContainerConversation(applyStartupPreference = true)
    }

    /**
     * 切回本地容器或云端失败兜底时打开本地会话：优先保留当前本地会话，
     * 否则按保存指针、最近会话顺序恢复，最后才补建空会话。
     */
    private fun openLocalContainerConversation(applyStartupPreference: Boolean) {
        val workspacePath = _currentWorkspace.value
        if (workspacePath.isBlank()) return
        viewModelScope.launch {
            if (_containerTarget.value != null) return@launch
            val workspaceRef = _currentWorkspaceModel.value?.ref ?: return@launch
            val currentId = _currentSessionId.value
            val current = currentId?.let { sessionUseCase.getSessionById(it) }
            if (current != null && current.workspacePath == workspacePath) return@launch
            val saved = sessionSelectionStore.load()
            val savedId = saved.first?.takeIf { saved.second == workspacePath }?.takeIf {
                sessionUseCase.getSessionById(it) != null
            }
            val recent = sessionUseCase.getMostRecentSessionOfWorkspace(workspacePath)
            val startupMode = if (applyStartupPreference) {
                generalSettingsRepository.startupSessionMode()
            } else {
                null
            }
            val savedRunning = savedId?.let(agentRunManager::isSessionRunning) == true
            val targetId = if (applyStartupPreference) {
                resolveStartupSessionId(
                    pendingSessionId = null,
                    savedSessionId = savedId,
                    restoreSavedSession = false,
                    savedSessionRunning = savedRunning,
                    recentSessionId = recent?.id,
                    emptyRecentSessionId = recent?.id?.takeIf {
                        startupMode == StartupSessionMode.NEW_SESSION && sessionUseCase.isSessionEmpty(it)
                    },
                    startupSessionMode = startupMode
                ) ?: createAndUpsertSession(workspaceRef, workspacePath)
            } else {
                savedId ?: recent?.id ?: createAndUpsertSession(workspaceRef, workspacePath)
            }
            updateSelectedSessionId(targetId)
        }
    }

    fun closeCloudSession() {
        cloudChat.close()
    }

    fun resolveCloudApproval(choice: PermissionChoice) {
        cloudChat.decideApproval(
            approve = choice != PermissionChoice.REJECT,
            // 「始终允许」落本工作区的规则文件，与本地项目级规则的语义一致。
            remember = if (choice == PermissionChoice.ALWAYS) "workspace" else null,
        )
    }

    /**
     * 重试因超时被跳过的命令：服务端新建一个补充轮次，重新走确认。
     *
     * 成功后立刻撤掉提示条，避免用户以为没生效；新轮次的审批卡片会由事件流补上。
     */
    fun retryExpiredCloudApproval(approvalId: String, onError: (String) -> Unit = {}) {
        val sessionId = cloudState.value.session?.id ?: return
        val api = cloudApi()
        viewModelScope.launch {
            runCatching { api.retryExpiredApproval(sessionId, approvalId) }
                .onSuccess {
                    cloudChat.dismissExpiredApproval(approvalId)
                    refreshCloudSessions(quiet = true)
                }
                .onFailure { onError(it.message ?: "重试失败") }
        }
    }

    /**
     * 在指定云端容器里新建会话：先把本地提供商同步成云端绑定，再建会话并直接打开。
     * 模型与本地一样按会话保存，后续可在会话里切换。
     */
    fun createCloudSession(
        profileId: String,
        providerId: String,
        model: String,
        workspaceId: String? = null,
        onError: (String) -> Unit = {},
    ) {
        val api = cloudApi()
        viewModelScope.launch {
            // 和本地新会话取同一份偏好：默认模型优先，没设默认才用当前会话的提供商。
            val defaultProviderId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
            val defaultModel = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
            val provider = runCatching {
                defaultProviderId?.let { providerRepository.getProviderById(it) }
                    ?: providerRepository.getProviderById(providerId)
            }.getOrNull()
            if (provider == null) {
                onError("找不到该提供商")
                return@launch
            }
            val effectiveModel = defaultModel ?: model
            val prepared = if (effectiveModel.isNotBlank() && effectiveModel != provider.selectedModel) {
                provider.copy(selectedModel = effectiveModel)
            } else {
                provider
            }
            val binding = runCatching { api.syncModel(prepared, profileId) }
                .getOrElse {
                    onError(it.message ?: it.javaClass.simpleName)
                    return@launch
                }
            // 先让服务端试打一次模型地址，避免会话建好后第一句话才失败
            val reachable = runCatching { api.probeBinding(profileId, binding.id) }
            if (reachable.isFailure) {
                onError(cloudModelFailureText(reachable.exceptionOrNull()?.message.orEmpty()))
                return@launch
            }
            val selectedWorkspaceId = workspaceId
                ?: _cloudBrowseTarget.value?.takeIf { it.profileId == profileId }?.workspaceId?.takeIf { it.isNotBlank() }
            val session = runCatching { api.createSession(profileId, CLOUD_SESSION_TITLE, binding.id, selectedWorkspaceId) }
                .getOrElse {
                    onError(it.message ?: it.javaClass.simpleName)
                    return@launch
                }
            openCloudSession(session)
            refreshCloudSessions()
        }
    }

    // endregion

    // region 外部会话源

    fun refreshExternalSessions() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                externalSessionService.syncDeclaredSources()
                externalSessionService.requestRefresh()
            }.onFailure {
                FileLogger.w(TAG, "刷新外部会话列表失败", it)
            }
        }
    }

    fun openExternalSession(session: ExternalSessionSummary) {
        val previous = _activeExternalSession.value
        if (previous == null) {
            localSessionIdBeforeExternal = _currentSessionId.value
        } else if (previous.id != session.id) {
            val oldDir = externalAttachmentCacheDir(previous, externalSelectionGeneration)
            viewModelScope.launch(Dispatchers.IO) { oldDir.deleteRecursively() }
        }
        externalSelectionGeneration += 1
        val generation = externalSelectionGeneration
        externalLoadJob?.cancel()
        externalWatchJob?.cancel()
        externalWatchJob = null
        externalWatchState?.invalidate()
        val watchState = ExternalSessionWatchState(session.sourceKey, session.sessionId)
        externalWatchState = watchState
        val updateEpoch = watchState.beginEpoch()
        externalNextCursor = null
        externalRawMessages = emptyList()
        _activeExternalSession.value = session
        updateSelectedSessionId(session.id)
        _externalMessagesState.value = ChatMessagesState(
            sessionId = session.id,
            messages = emptyList(),
            loaded = false,
            hasMore = false,
            isLoadingMore = true,
            limit = 0
        )
        externalLoadJob = viewModelScope.launch(Dispatchers.IO) {
            val page = loadExternalMessagesPage(
                session = session,
                cursor = null,
                appendOlder = false,
                selectionGeneration = generation,
                updateEpoch = updateEpoch,
                preserveExisting = false,
                startWatchAfterSnapshot = false
            )
            if (page != null) {
                startExternalWatch(
                    session = session,
                    selectionGeneration = generation,
                    updateEpoch = updateEpoch,
                    snapshotJustLoaded = true
                )
            }
        }
    }

    fun deleteExternalSession(session: ExternalSessionSummary) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                agentRunManager.stopAgentSession(session.id)
                externalSessionService.deleteSession(session.sourceKey, session.sessionId)
            }.onFailure {
                FileLogger.w(TAG, "删除外部会话失败: ${session.id}", it)
            }
            if (_activeExternalSession.value?.id == session.id) {
                closeExternalSession()
            }
        }
    }

    fun renameExternalSession(session: ExternalSessionSummary, newTitle: String) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                externalSessionService.renameSession(session.sourceKey, session.sessionId, trimmed)
            }.onSuccess { updated ->
                if (updated != null && _activeExternalSession.value?.id == session.id) {
                    _activeExternalSession.value = updated
                }
            }.onFailure {
                FileLogger.w(TAG, "重命名外部会话失败: ${session.id}", it)
            }
        }
    }

    fun togglePinExternalSession(session: ExternalSessionSummary) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                externalSessionService.pinSession(session.sourceKey, session.sessionId, !session.isPinned)
            }.onSuccess { updated ->
                if (updated != null && _activeExternalSession.value?.id == session.id) {
                    _activeExternalSession.value = updated
                }
            }.onFailure {
                FileLogger.w(TAG, "置顶外部会话失败: ${session.id}", it)
            }
        }
    }

    fun closeExternalSession() {
        if (_activeExternalSession.value == null) return
        clearExternalSessionState(restoreLocalSessionId = true)
    }

    private fun leaveExternalSessionForLocalSwitch() {
        if (_activeExternalSession.value != null) {
            clearExternalSessionState(restoreLocalSessionId = false)
        }
    }

    private fun clearExternalSessionState(restoreLocalSessionId: Boolean) {
        externalLoadJob?.cancel()
        externalLoadJob = null
        externalWatchJob?.cancel()
        externalWatchJob = null
        externalWatchState?.invalidate()
        externalWatchState = null
        _activeExternalSession.value?.let { session ->
            val dir = externalAttachmentCacheDir(session, externalSelectionGeneration)
            viewModelScope.launch(Dispatchers.IO) { dir.deleteRecursively() }
        }
        externalNextCursor = null
        externalRawMessages = emptyList()
        _activeExternalSession.value = null
        _externalMessagesState.value = ChatMessagesState(null, emptyList(), loaded = false)
        if (restoreLocalSessionId) {
            val restoreId = localSessionIdBeforeExternal
            localSessionIdBeforeExternal = null
            updateSelectedSessionId(restoreId)
        } else {
            localSessionIdBeforeExternal = null
        }
    }

    private fun loadMoreExternalMessages(session: ExternalSessionSummary) {
        val state = _externalMessagesState.value
        val cursor = externalNextCursor ?: return
        if (state.sessionId != session.id || !state.loaded || !state.hasMore || state.isLoadingMore) return
        if (_activeExternalSession.value?.id != session.id) return
        val watchState = externalWatchState ?: return
        val generation = externalSelectionGeneration
        val updateEpoch = watchState.currentEpoch()
        _externalMessagesState.value = state.copy(isLoadingMore = true)
        externalLoadJob = viewModelScope.launch(Dispatchers.IO) {
            loadExternalMessagesPage(
                session = session,
                cursor = cursor,
                appendOlder = true,
                selectionGeneration = generation,
                updateEpoch = updateEpoch
            )
        }
    }

    /** 外部历史附件是否仍属于当前打开的会话与已加载消息；供点击时二次确认。 */
    fun isExternalAttachmentCurrent(attachment: AgentAttachment): Boolean {
        if (!attachment.hasExternalSource) return false
        val active = _activeExternalSession.value ?: return false
        if (active.id != attachment.externalSessionId || active.sourceKey != attachment.externalSourceKey) {
            return false
        }
        if (attachment.externalPluginId != active.pluginId) return false
        if (attachment.externalSelectionToken != externalSelectionToken(active)) return false
        val registered = externalSessionStore.findSession(active.id) ?: return false
        if (registered.pluginId != attachment.externalPluginId) return false
        return loadedAttachmentBlock(attachment) != null
    }

    /**
     * 用户点击外部历史附件后按块回读并落到私有缓存；失败返回 null，由 UI 提示，不写入聊天历史。
     *
     * 每次读取前后都校验会话身份与当前已加载消息块，避免会话 A/B 切换或来源移除后复用旧缓存。
     */
    suspend fun loadExternalAttachment(attachment: AgentAttachment): File? {
        if (!attachment.hasExternalSource || !isExternalAttachmentCurrent(attachment)) return null
        val sourceKey = attachment.externalSourceKey ?: return null
        val pluginId = attachment.externalPluginId ?: return null
        val sessionId = attachment.externalSessionId ?: return null
        val messageId = attachment.externalMessageId ?: return null
        val attachmentId = attachment.externalAttachmentId ?: return null
        val source = externalSessionStore.findSource(sourceKey) ?: return null
        if (source.pluginId != pluginId || source.handlers.readAttachment.isNullOrBlank()) return null
        val block = loadedAttachmentBlock(attachment) ?: return null
        val declaredSize = (block.size ?: 0L).takeIf { it > 0L }
            ?: attachment.sizeBytes.takeIf { it > 0L }
        if ((declaredSize ?: 0L) > MAX_EXTERNAL_ATTACHMENT_BYTES) return null
        val selectionToken = externalSelectionToken(_activeExternalSession.value ?: return null)
        if (attachment.externalSelectionToken != selectionToken) return null
        val dir = externalAttachmentCacheDir(
            sourceKey = sourceKey,
            sessionId = sessionId,
            selectionToken = selectionToken
        )
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val file = File(dir, "attachment-${UUID.randomUUID()}")
        return try {
            file.outputStream().use { output ->
                var offset = 0L
                var totalSize = declaredSize ?: 0L
                while (true) {
                    val chunk = externalSessionService.readAttachment(
                        sourceKey = sourceKey,
                        sessionId = sessionId,
                        messageId = messageId,
                        attachmentId = attachmentId,
                        offset = offset,
                        maxBytes = EXTERNAL_ATTACHMENT_CHUNK_BYTES
                    )
                    if (!isExternalAttachmentCurrent(attachment)) {
                        throw IllegalStateException("external session changed")
                    }
                    if (chunk.offset != offset) throw IllegalStateException("attachment offset mismatch")
                    if (chunk.size > MAX_EXTERNAL_ATTACHMENT_BYTES) {
                        throw IllegalStateException("attachment too large")
                    }
                    if (totalSize == 0L) totalSize = chunk.size
                    if (chunk.size > 0L && totalSize != chunk.size) throw IllegalStateException("attachment size changed")
                    if (chunk.data.isEmpty() && !chunk.eof) throw IllegalStateException("empty attachment chunk")
                    output.write(chunk.data)
                    offset += chunk.data.size
                    if (offset > MAX_EXTERNAL_ATTACHMENT_BYTES) throw IllegalStateException("attachment too large")
                    if (chunk.eof) {
                        if (offset == 0L) throw IllegalStateException("empty attachment")
                        if (totalSize > 0L && offset != totalSize) {
                            throw IllegalStateException("attachment ended early")
                        }
                        break
                    }
                }
            }
            if (!isExternalAttachmentCurrent(attachment)) {
                file.delete()
                return null
            }
            val latestSource = externalSessionStore.findSource(sourceKey)
            if (latestSource?.pluginId != pluginId || latestSource.handlers.readAttachment.isNullOrBlank()) {
                file.delete()
                return null
            }
            file
        } catch (e: CancellationException) {
            file.delete()
            throw e
        } catch (e: Exception) {
            file.delete()
            FileLogger.w(TAG, "读取外部会话附件失败: ${attachment.fileName}", e)
            null
        }
    }

    private fun loadedAttachmentBlock(attachment: AgentAttachment): ExternalMessageBlock.Attachment? {
        val message = externalRawMessages.firstOrNull { it.id == attachment.externalMessageId } ?: return null
        return message.blocks.filterIsInstance<ExternalMessageBlock.Attachment>()
            .firstOrNull { it.id == attachment.externalAttachmentId }
    }

    private fun externalAttachmentCacheDir(
        session: ExternalSessionSummary,
        generation: Long
    ): File = externalAttachmentCacheDir(session.sourceKey, session.id, generation.toString())

    private fun externalAttachmentCacheDir(
        sourceKey: String,
        sessionId: String,
        selectionToken: String
    ): File {
        val key = UUID.nameUUIDFromBytes(
            "$sourceKey\u0000$sessionId\u0000$selectionToken".toByteArray()
        )
        return File(context.cacheDir, "external-session-attachments/$key")
    }

    private fun externalSelectionToken(session: ExternalSessionSummary): String =
        "${session.sourceKey}#${session.pluginId}@${session.pluginVersion}#${session.id}#$externalSelectionGeneration"

    private fun isExternalSelectionCurrent(
        session: ExternalSessionSummary,
        selectionGeneration: Long
    ): Boolean =
        externalSelectionGeneration == selectionGeneration &&
            _activeExternalSession.value?.id == session.id

    /** 来源仍活跃不代表会话仍属于原 provider/工作区；摘要被移除或改挂时丢弃旧正文。 */
    private fun isExternalSessionBound(
        request: ExternalSessionSummary,
        current: ExternalSessionSummary?
    ): Boolean {
        if (current == null) return false
        if (current.id != request.id ||
            current.sourceKey != request.sourceKey ||
            current.sessionId != request.sessionId ||
            current.pluginId != request.pluginId
        ) {
            return false
        }
        if (request.backendId != null && current.backendId != request.backendId) return false
        if (request.workspaceId != null && current.workspaceId != request.workspaceId) return false
        return true
    }

    private fun isExternalSessionStillBound(request: ExternalSessionSummary): Boolean =
        isExternalSessionBound(request, externalSessionStore.findSession(request.id))

    /** 快照/分页回包同时受选中代际与会话绑定约束，旧代际不能把正文写进新选中会话。 */
    private fun isExternalPageRequestCurrent(
        session: ExternalSessionSummary,
        selectionGeneration: Long
    ): Boolean =
        isExternalSelectionCurrent(session, selectionGeneration) &&
            isExternalSessionStillBound(session)

    /** 回包可省略 backend/workspace 等元数据，合并时保留已登记值，避免后续路由丢失。 */
    private fun mergeExternalSessionSummary(
        request: ExternalSessionSummary,
        response: ExternalSessionSummary
    ): ExternalSessionSummary = response.copy(
        backendId = response.backendId ?: request.backendId,
        workspaceId = response.workspaceId ?: request.workspaceId,
        workflowId = response.workflowId ?: request.workflowId,
        providerId = response.providerId ?: request.providerId,
        model = response.model ?: request.model,
        pluginVersion = response.pluginVersion.ifBlank { request.pluginVersion }
    )

    private fun isExternalWatchCurrent(
        session: ExternalSessionSummary,
        watchState: ExternalSessionWatchState,
        selectionGeneration: Long,
        updateEpoch: Long
    ): Boolean =
        isExternalSelectionCurrent(session, selectionGeneration) &&
            isExternalSessionStillBound(session) &&
            externalWatchState === watchState &&
            watchState.isCurrent(updateEpoch)

    private fun externalAttachmentContext(session: ExternalSessionSummary): ExternalAttachmentContext =
        ExternalAttachmentContext(
            sourceKey = session.sourceKey,
            pluginId = session.pluginId,
            sessionId = session.id,
            selectionToken = externalSelectionToken(session),
            readSupported = externalSessionService.supportsAttachmentRead(session.sourceKey)
        )

    private class ExternalWatchBudgetExceededException : Exception()

    /** 只接受与请求 id/source 完全一致的 readMessages 会话摘要，不能让普通回包重定向当前选中会话。 */
    private fun externalSessionSummaryMatches(
        request: ExternalSessionSummary,
        response: ExternalSessionSummary
    ): Boolean =
        response.id == request.id &&
            response.sessionId == request.sessionId &&
            response.sourceKey == request.sourceKey &&
            response.pluginId == request.pluginId

    /**
     * 拉取快照或更早一页。网络在 IO，状态应用与 UI 投影切回主线程，避免与 open/close/分页交叉写回。
     * 快照与分页共用 WatchState 的 epoch，迟到的旧结果直接丢弃；重取快照时保留用户已翻得的
     * 更早页面与深分页 cursor，且不覆盖快照读取期间被动流已更新的正文。
     */
    private suspend fun loadExternalMessagesPage(
        session: ExternalSessionSummary,
        cursor: kotlinx.serialization.json.JsonElement?,
        appendOlder: Boolean,
        selectionGeneration: Long = externalSelectionGeneration,
        updateEpoch: Long = externalWatchState?.currentEpoch() ?: 0L,
        preserveExisting: Boolean = !appendOlder && cursor == null,
        startWatchAfterSnapshot: Boolean = !appendOlder && cursor == null
    ): ExternalSessionPage? {
        try {
            val page = externalSessionService.readMessages(
                sourceKey = session.sourceKey,
                sessionId = session.sessionId,
                cursor = cursor,
                maxMessages = 50
            )
            return withContext(Dispatchers.Main.immediate) {
                val watchState = externalWatchState ?: return@withContext null
                if (!isExternalPageRequestCurrent(session, selectionGeneration)) return@withContext null
                val applied = if (appendOlder) {
                    watchState.applyOlderPage(updateEpoch, page.messages)
                } else {
                    watchState.applySnapshot(
                        epoch = updateEpoch,
                        messages = page.messages,
                        watchCursor = page.watchCursor,
                        preserveExisting = preserveExisting
                    )
                }
                if (!applied) return@withContext null
                page.session?.let { refreshed ->
                    if (externalSessionSummaryMatches(session, refreshed)) {
                        _activeExternalSession.value = mergeExternalSessionSummary(session, refreshed)
                    }
                }
                externalRawMessages = watchState.messages()
                val nextCursor = when {
                    appendOlder -> page.nextCursor
                    !preserveExisting -> page.nextCursor
                    else -> externalNextCursor ?: page.nextCursor
                }
                externalNextCursor = nextCursor
                val hasMore = when {
                    appendOlder || !preserveExisting -> page.hasMore && page.nextCursor != null
                    else -> nextCursor != null || (page.hasMore && page.nextCursor != null)
                }
                val uiMessages = ExternalSessionUiMapper.toUiMessages(
                    externalRawMessages,
                    externalAttachmentContext(session)
                )
                _externalMessagesState.value = _externalMessagesState.value.copy(
                    sessionId = session.id,
                    messages = uiMessages,
                    loaded = true,
                    hasMore = hasMore,
                    isLoadingMore = false,
                    limit = _externalMessagesState.value.limit + 1
                )
                if (startWatchAfterSnapshot) {
                    startExternalWatch(
                        session = session,
                        selectionGeneration = selectionGeneration,
                        updateEpoch = updateEpoch,
                        snapshotJustLoaded = true
                    )
                }
                page
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "读取外部会话消息失败: ${session.id}", e)
            withContext(Dispatchers.Main.immediate) {
                if (!isExternalPageRequestCurrent(session, selectionGeneration)) return@withContext
                _externalMessagesState.value = _externalMessagesState.value.copy(
                    sessionId = session.id,
                    loaded = true,
                    isLoadingMore = false
                )
            }
            return null
        }
    }

    /**
     * 被动订阅只在没有本机外部轮次时保持。打开会话先读快照，再用 watchCursor 接续；
     * 断流用最后 cursor 重连，无 cursor 先重取快照。所有事件在写入前校验选中代际与状态 epoch。
     */
    private fun startExternalWatch(
        session: ExternalSessionSummary,
        selectionGeneration: Long,
        updateEpoch: Long,
        snapshotJustLoaded: Boolean
    ) {
        val watchState = externalWatchState ?: return
        if (!isExternalWatchCurrent(session, watchState, selectionGeneration, updateEpoch)) return
        if (agentRunManager.isSessionRunning(session.id)) return
        val source = externalSessionStore.findSource(session.sourceKey) ?: return
        if (source.handlers.watchMessages.isNullOrBlank()) return
        externalWatchJob?.cancel()
        externalWatchJob = viewModelScope.launch(Dispatchers.IO) {
            var failures = 0
            var needsSnapshot = !snapshotJustLoaded
            while (isActive) {
                if (!isExternalWatchCurrent(session, watchState, selectionGeneration, updateEpoch)) return@launch
                if (agentRunManager.isSessionRunning(session.id)) return@launch
                if (needsSnapshot) {
                    loadExternalMessagesPage(
                        session = session,
                        cursor = null,
                        appendOlder = false,
                        selectionGeneration = selectionGeneration,
                        updateEpoch = updateEpoch,
                        preserveExisting = true,
                        startWatchAfterSnapshot = false
                    ) ?: return@launch
                    needsSnapshot = false
                }
                var received = false
                try {
                    externalSessionService.watchMessages(
                        sourceKey = session.sourceKey,
                        sessionId = session.sessionId,
                        afterCursor = watchState.lastCursor()
                    ).collect { event ->
                        val result = withContext(Dispatchers.Main.immediate) {
                            if (!isExternalWatchCurrent(session, watchState, selectionGeneration, updateEpoch)) {
                                return@withContext ExternalSessionWatchApply.STALE
                            }
                            if (agentRunManager.isSessionRunning(session.id)) {
                                return@withContext ExternalSessionWatchApply.STALE
                            }
                            val applied = watchState.applyUpsert(updateEpoch, event)
                            if (applied == ExternalSessionWatchApply.ADDED ||
                                applied == ExternalSessionWatchApply.UPDATED
                            ) {
                                publishExternalMessages(session, watchState, selectionGeneration, updateEpoch)
                                runCatching {
                                    externalSessionService.registerWatchAttachments(
                                        sourceKey = session.sourceKey,
                                        sessionId = session.sessionId,
                                        messages = listOf(event.message)
                                    )
                                }.onFailure {
                                    FileLogger.w(TAG, "登记外部订阅附件失败: ${session.id}", it)
                                }
                            }
                            applied
                        }
                        when (result) {
                            ExternalSessionWatchApply.STALE ->
                                throw CancellationException("stale external watch epoch")
                            ExternalSessionWatchApply.OVER_BUDGET ->
                                throw ExternalWatchBudgetExceededException()
                            ExternalSessionWatchApply.ADDED,
                            ExternalSessionWatchApply.UPDATED -> received = true
                            ExternalSessionWatchApply.DUPLICATE,
                            ExternalSessionWatchApply.REPLAYED,
                            ExternalSessionWatchApply.INVALID -> Unit
                        }
                    }
                } catch (e: ExternalWatchBudgetExceededException) {
                    FileLogger.i(TAG, "外部会话订阅超出被动窗口，重取快照: ${session.id}")
                    needsSnapshot = true
                    failures = 0
                    delay(ExternalSessionWatchRetry.backoffMs(1))
                    continue
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (ExternalSessionWatchProtocol.shouldFallBackToHistory(e)) {
                        FileLogger.i(TAG, "外部会话被动订阅不可用，保留历史分页: ${session.id}")
                        return@launch
                    }
                    FileLogger.w(TAG, "外部会话订阅断流，准备重连: ${session.id} [${watchErrorSummary(e)}]")
                }
                if (!isExternalWatchCurrent(session, watchState, selectionGeneration, updateEpoch)) return@launch
                if (agentRunManager.isSessionRunning(session.id)) return@launch
                if (received) failures = 0 else failures += 1
                if (failures >= ExternalSessionWatchRetry.MAX_FAILURES_WITHOUT_PROGRESS) {
                    FileLogger.w(TAG, "外部会话订阅连续无进展，停止重试: ${session.id}")
                    return@launch
                }
                if (watchState.lastCursor() == null) needsSnapshot = true
                delay(ExternalSessionWatchRetry.backoffMs(if (received) 1 else failures))
            }
        }
    }

    private fun publishExternalMessages(
        session: ExternalSessionSummary,
        watchState: ExternalSessionWatchState,
        selectionGeneration: Long,
        updateEpoch: Long
    ): Boolean {
        if (!isExternalWatchCurrent(session, watchState, selectionGeneration, updateEpoch)) return false
        externalRawMessages = watchState.messages()
        val uiMessages = ExternalSessionUiMapper.toUiMessages(
            externalRawMessages,
            externalAttachmentContext(session)
        )
        _externalMessagesState.value = _externalMessagesState.value.copy(
            sessionId = session.id,
            messages = uiMessages,
            loaded = true
        )
        return true
    }

    private fun watchErrorSummary(error: Throwable): String =
        (error as? PluginProcessException)?.code
            ?: error.message?.take(120)
            ?: error.javaClass.simpleName

    private fun sendExternalTurn(
        session: ExternalSessionSummary,
        displayRequest: String,
        modelRequest: String,
        projectRoot: String,
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList()
    ) {
        if (agentRunManager.isSessionRunning(session.id)) return
        val selectionGeneration = externalSelectionGeneration
        val now = System.currentTimeMillis()
        val userMsgId = "ext-user-$now-${UUID.randomUUID()}"
        val historySnapshot = ExternalSessionUiMapper.toAgentHistory(externalRawMessages)
        val pluginWorkflowAttachments = !session.workflowId.isNullOrBlank() &&
            session.workflowId != AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID &&
            externalWorkflowSupportsAttachments(session)
        val hasAttachments = inputImages.isNotEmpty() || inputAttachments.isNotEmpty()
        val requestForTurn = if (pluginWorkflowAttachments && hasAttachments) displayRequest else modelRequest
        val userUiMessage = AgentUIMessage(
            id = userMsgId,
            role = MessageRole.USER,
            content = displayRequest,
            timestamp = now,
            attachments = inputAttachments
        )
        externalRawMessages = externalRawMessages + ExternalSessionMessage(
            id = userMsgId,
            role = "user",
            blocks = buildList {
                if (displayRequest.isNotBlank()) add(ExternalMessageBlock.Text(displayRequest))
                inputAttachments.forEach { attachment ->
                    add(
                        ExternalMessageBlock.Attachment(
                            name = attachment.fileName,
                            mimeType = attachment.mimeType,
                            size = attachment.sizeBytes,
                            isImage = attachment.isImage
                        )
                    )
                }
            },
            timestamp = now
        )
        if (_activeExternalSession.value?.id == session.id) {
            _externalMessagesState.value = _externalMessagesState.value.copy(
                sessionId = session.id,
                loaded = true,
                messages = _externalMessagesState.value.messages + userUiMessage
            )
        }
        val workspacePath = projectRoot.ifBlank { session.workspaceId ?: _currentWorkspace.value }
        agentRunManager.launchExternalTurn(
            externalSessionId = session.id,
            workflowId = session.workflowId,
            request = requestForTurn,
            workspacePath = workspacePath,
            history = historySnapshot,
            providerId = session.providerId,
            model = session.model,
            workspaceId = session.workspaceId,
            backendId = session.backendId,
            sessionRef = SessionRef.External(
                owner = session.pluginId,
                opaqueId = session.id,
                sourceKey = session.sourceKey
            ),
            inputImages = inputImages,
            inputAttachments = inputAttachments,
            onCommittedEvent = { event ->
                if (externalSelectionGeneration != selectionGeneration ||
                    _activeExternalSession.value?.id != session.id
                ) {
                    return@launchExternalTurn
                }
                val appended = when (event) {
                    is AgentEvent.AssistantText -> AgentUIMessage(
                        id = event.messageId,
                        role = MessageRole.ASSISTANT,
                        content = event.content,
                        timestamp = System.currentTimeMillis(),
                        reasoning = event.reasoning.takeIf { it.isNotBlank() },
                        attachments = event.attachments,
                        inputTokens = event.inputTokens,
                        outputTokens = event.outputTokens,
                        cachedInputTokens = event.cachedInputTokens,
                        ttfbMillis = event.ttfbMillis,
                        generationWindowMillis = event.generationWindowMillis
                    )
                    is AgentEvent.ToolCallFinished -> AgentUIMessage(
                        id = "tool_${event.id}",
                        role = MessageRole.TOOL,
                        content = event.result,
                        timestamp = System.currentTimeMillis(),
                        toolName = event.toolName,
                        toolArgs = event.argsPreview.orEmpty(),
                        isError = event.isError,
                        attachments = event.attachments
                    )
                    else -> null
                }
                if (appended != null) {
                    _externalMessagesState.value = _externalMessagesState.value.copy(
                        sessionId = session.id,
                        messages = _externalMessagesState.value.messages.filterNot { it.id == appended.id } + appended
                    )
                }
            },
            onFinished = {
                externalSessionStore.clearThinking(session.id)
                if (_activeExternalSession.value?.id == session.id) {
                    loadExternalMessagesPage(session, cursor = null, appendOlder = false)
                }
            }
        )
    }

    // endregion

    fun deleteSessions(ids: Set<String>) = viewModelScope.launch {
        if (ids.isEmpty()) return@launch
        val allDeletedIds = mutableSetOf<String>()
        ids.forEach { id ->
            val deletedSession = sessionUseCase.getSessionById(id)
            if (deletedSession?.parentId != null) {
                subAgentEventBus.release(id)
            }
            checkpointManager.clearSessionCheckpoints(id)
            val deleted = sessionUseCase.deleteSession(id)
            allDeletedIds.addAll(deleted)
        }

        allDeletedIds.forEach { sid ->
            clearSessionRuntimeState(sid)
        }

        if (_currentSessionId.value in allDeletedIds) {
            updateSelectedSessionId(nextSessionIdInCurrentWorkspace())
        }
    }

    fun deleteSession(id: String) = viewModelScope.launch {
        // 删掉运行中的子代理时先取它的父会话与标题（删库后就取不到了），稍后告知父代理。
        // 删的是父会话时无需通知（父会话本身也没了），但级联删掉的子会话仍要交回并发槽位。
        val deletedSession = sessionUseCase.getSessionById(id)
        val stoppedSubAgent = deletedSession?.takeIf { it.parentId != null && subAgentEventBus.release(id) }

        checkpointManager.clearSessionCheckpoints(id)
        val deletedIds = sessionUseCase.deleteSession(id)

        deletedIds.forEach { sid ->
            clearSessionRuntimeState(sid)
        }

        if (_currentSessionId.value in deletedIds) {
            updateSelectedSessionId(nextSessionIdInCurrentWorkspace())
        }

        stoppedSubAgent?.let { sub ->
            agentRunManager.notifyParentSubAgentStopped(
                parentSessionId = sub.parentId!!,
                subSessionId = sub.id,
                title = sub.title,
                detail = "用户删除了这个子代理会话，任务未完成，其对话记录已不可读取。"
            )
        }
    }

    // Checkpoint Rewind 选中的目标消息 id
    private val _targetRewindMessageId = MutableStateFlow<String?>(null)
    val targetRewindMessageId: StateFlow<String?> = _targetRewindMessageId.asStateFlow()

    /**
     * 最近一次「回滚代码」因文件已被其他会话/用户改过而跳过的文件清单（逻辑路径）。
     *
     * 用一次性状态而不是事件流：UI 消费后调用 [clearRewindConflicts] 置空，避免重组时重复提示。
     */
    private val _rewindConflicts = MutableStateFlow<List<String>>(emptyList())
    val rewindConflicts: StateFlow<List<String>> = _rewindConflicts.asStateFlow()

    /** UI 已展示过冲突提示，清空以免重复弹。 */
    fun clearRewindConflicts() {
        _rewindConflicts.value = emptyList()
    }

    fun openRewindMenu(messageId: String) {
        _targetRewindMessageId.value = messageId
    }

    fun dismissRewindMenu() {
        _targetRewindMessageId.value = null
    }

    fun executeRewindOption(
        messageId: String,
        option: RewindOption,
        onFillPrompt: (String, List<AgentAttachment>) -> Unit
    ) = viewModelScope.launch {
        val sessionId = _currentSessionId.value ?: return@launch
        dismissRewindMenu()

        agentRunManager.withSessionRewind(sessionId) {
            val target = agentMessageDao.getMessageById(messageId) ?: return@withSessionRewind
            if (target.sessionId != sessionId || target.isCompactionMarker || target.isContextSummary) return@withSessionRewind
            checkpointManager.setActiveCheckpointId(sessionId, null)

            if (option != RewindOption.RESTORE_CONVERSATION) {
                val checkpoint = checkpointDao.getCheckpointBySessionAndMessage(sessionId, messageId)
                if (checkpoint != null) {
                    val result = checkpointManager.restoreCodeToCheckpoint(sessionId, checkpoint.id)
                    _rewindConflicts.value = result.skipped
                }
            }
            if (option != RewindOption.RESTORE_CODE) {
                messagePersistenceUseCase.rewindConversation(sessionId, target.timestamp)
                agentRunManager.estimateRewoundContext(sessionId)
                if (_currentSessionId.value == sessionId && _activeExternalSession.value == null) {
                    onFillPrompt(target.content, target.toUIMessage().attachments)
                }
            }
        }
    }

    /** 重命名会话标题。仅更新 title，不改 updatedAt，列表顺序保持不变。 */
    fun renameSession(id: String, newTitle: String) = viewModelScope.launch {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return@launch
        sessionUseCase.updateTitle(id, trimmed)
    }

    /** 置顶/取消置顶会话。置顶后排在列表最前（置顶分组），不改 updatedAt。 */
    fun togglePinSession(id: String) = viewModelScope.launch {
        val pinned = sessions.value.find { it.id == id }?.isPinned ?: return@launch
        sessionUseCase.updatePinned(id, !pinned)
    }

    /** 导出单个会话为无密码备份格式（tar.gz），流式写入 [output]（调用方打开，本方法负责关闭）。成功回调 true，失败回调 false。 */
    fun exportSession(sessionId: String, output: OutputStream, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        try {
            backupManager.exportSession(sessionId, output)
            onResult(true)
        } catch (e: Exception) {
            FileLogger.e("AIAgentViewModel", "exportSession failed", e)
            onResult(false)
        } finally {
            runCatching { output.close() }
        }
    }

    private suspend fun nextSessionIdInCurrentWorkspace(): String? {
        val focus = _workspaceFocus.value
        val ref = focus.ref ?: return null
        if (focus.path.isBlank()) return null
        return workspaceSessionsSnapshot(focus).firstOrNull()?.id
            ?: createAndUpsertSession(ref, focus.path)
    }

    private suspend fun ensureSession(): String {
        _currentSessionId.value?.let { return it }
        val focus = _workspaceFocus.value
        val ref = focus.ref
        if (focus.path.isBlank() || ref == null) return ""
        val id = workspaceSessionsSnapshot(focus).firstOrNull()?.id
            ?: createAndUpsertSession(ref, focus.path)
        updateSelectedSessionId(id)
        return id
    }

    /** 新建会话并落库，返回 id。 */
    private suspend fun createAndUpsertSession(workspaceRef: WorkspaceRef, workspacePath: String): String {
        val s = createSession(workspaceRef, workspacePath)
        sessionUseCase.upsertSession(s)
        return s.id
    }

    /**
     * 创建新会话并按「新会话默认模型」绑定 provider/model；未设置默认时回退全局 active provider。
     * 所有新建会话的入口（冷启动、新建、删除兜底、ensureSession）都走这里。
     */
    private suspend fun createSession(workspaceRef: WorkspaceRef, workspacePath: String): ChatSessionEntity {
        val providerId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
        val model = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
        val effort = if (providerId != null && model != null) {
            modelReasoningEffortRepository.get(providerId, model) ?: ReasoningEffort.MEDIUM.name
        } else {
            ReasoningEffort.MEDIUM.name
        }
        return sessionUseCase.newSessionEntity(
            workspaceRef = workspaceRef,
            workspacePath = workspacePath,
            providerId = providerId,
            model = model,
            reasoningEffort = effort
        )
    }

    // endregion

    fun updateMessageContent(messageId: String, newContent: String) = viewModelScope.launch {
        try {
            messagePersistenceUseCase.updateContent(messageId, newContent)
        } catch (e: Exception) {
            FileLogger.e(TAG, "更新消息失败", e)
        }
    }

    fun deleteMessage(messageId: String) = viewModelScope.launch {
        try {
            val msg = agentMessageDao.getMessageById(messageId)
            if (msg != null && msg.role == MessageRole.USER.name) {
                agentMessageDao.deleteMessagesAfterTimestamp(msg.sessionId, msg.timestamp)
            }
            agentMessageDao.deleteMessageById(messageId)
        } catch (e: Exception) {
            FileLogger.e(TAG, "删除消息失败", e)
        }
    }

    /**
     * 从指定消息处分叉新会话：复制该消息（含）之前的全部消息，标题「Fork of 原标题」，
     * 复制 provider/model/mode/思考档位/目标等配置，token 计数按复制消息重算，不复制
     * checkpoint/todo/LLM 调用记录（分叉是干净副本），完成后切换到新会话。
     *
     * 截断点按 timestamp 取前缀，与 rewind 同口径；被上下文压缩吞掉的旧消息 UI 不展示、
     * 选不中，分叉点必在压缩摘要之后，摘要行按时间戳自然随副本带走，回放上下文完整。
     */
    fun forkFromMessage(messageId: String) = viewModelScope.launch {
        val sourceId = _currentSessionId.value ?: return@launch
        try {
            val target = agentMessageDao.getMessageById(messageId) ?: return@launch
            if (target.sessionId != sourceId) return@launch
            if (target.isCompactionMarker || target.isContextSummary) return@launch
            val source = chatSessionDao.getById(sourceId) ?: return@launch

            val copied = trimIncompleteTurnTail(
                agentMessageDao.getMessagesBySessionOnce(sourceId).filter { it.timestamp <= target.timestamp }
            )
            if (copied.isEmpty()) return@launch

            val now = System.currentTimeMillis()
            val fork = source.copy(
                id = UUID.randomUUID().toString(),
                title = context.getString(R.string.chat_fork_title, source.title),
                createdAt = now,
                updatedAt = now,
                goalTurnCount = 0,
                goalStartInputTokens = 0,
                goalStartOutputTokens = 0,
                totalInputTokens = copied.sumOf { it.inputTokens },
                totalOutputTokens = copied.sumOf { it.outputTokens },
                lastInputTokens = 0,
                isPinned = false,
                parentId = null,
                subagentType = null
            )
            chatSessionDao.upsert(fork)
            agentMessageDao.insertAll(
                copied.map { it.copy(id = UUID.randomUUID().toString(), sessionId = fork.id) }
            )
            selectSession(fork.id)
        } catch (e: Exception) {
            FileLogger.e(TAG, "分叉会话失败", e)
        }
    }

    /**
     * 截齐尾部不完整的轮次：末尾是 TOOL 行（配对的 assistant 工具调用被截走）或带
     * toolCalls 的 ASSISTANT 行（工具结果在截断点之后）时从末尾逐行丢弃，保证副本
     * 以完整轮次收尾——否则回放时出现悬挂 tool_use，Anthropic 等端点会直接 400。
     */
    private fun trimIncompleteTurnTail(messages: List<AgentMessageEntity>): List<AgentMessageEntity> {
        var result = messages
        while (result.isNotEmpty()) {
            val last = result.last()
            val incomplete = last.role == MessageRole.TOOL.name ||
                (last.role == MessageRole.ASSISTANT.name && !last.toolCallsJson.isNullOrBlank())
            if (!incomplete) break
            result = result.dropLast(1)
        }
        return result
    }

}

private const val MAX_EXTERNAL_ATTACHMENT_BYTES = 32L * 1024 * 1024
private const val EXTERNAL_ATTACHMENT_CHUNK_BYTES = 256 * 1024

internal fun resolveStartupSessionId(
    pendingSessionId: String?,
    savedSessionId: String?,
    restoreSavedSession: Boolean,
    savedSessionRunning: Boolean,
    recentSessionId: String?,
    emptyRecentSessionId: String?,
    startupSessionMode: StartupSessionMode?
): String? = when {
    pendingSessionId != null -> pendingSessionId
    restoreSavedSession && savedSessionId != null -> savedSessionId
    savedSessionRunning && savedSessionId != null -> savedSessionId
    recentSessionId == null -> null
    startupSessionMode == StartupSessionMode.RECENT_SESSION -> savedSessionId ?: recentSessionId
    emptyRecentSessionId != null -> emptyRecentSessionId
    else -> null
}


/** 云端待办转成本地同一个 TodoItem，底部待办条和卡片无需分支。 */
private fun com.mini.bot.feature.cloud.data.CloudTodoItem.toTodoItem(sessionId: String): TodoItem {
    val parsedStatus = runCatching {
        com.mini.bot.feature.agent.domain.model.TodoStatus.valueOf(status.uppercase())
    }.getOrDefault(com.mini.bot.feature.agent.domain.model.TodoStatus.PENDING)
    return TodoItem(
        id = id,
        sessionId = sessionId,
        subject = subject,
        description = description,
        status = parsedStatus,
        priority = priority,
        order = order,
        createdAt = 0L,
        updatedAt = 0L,
    )
}


/** 云端问题 JSON 与本地面板模型之间只做一次结构转换，避免面板分叉。 */
private fun com.mini.bot.feature.cloud.data.CloudPendingQuestion.toLocalQuestion(): PendingUserQuestion? {
    val parsed = runCatching {
        Json.parseToJsonElement(questionsJson).jsonArray
    }.getOrNull() ?: return null
    val items = parsed.mapNotNull { raw ->
        val obj = raw as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
        val question = obj["question"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val header = obj["header"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val options = (obj["options"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { opt ->
            val o = opt as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            QuestionOption(
                label = o["label"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                description = o["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }.orEmpty()
        val multi = obj["multiSelect"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        QuestionItem(question = question, header = header, options = options, multiSelect = multi)
    }
    if (items.isEmpty()) return null
    return PendingUserQuestion(id = id, questions = items, sessionId = sessionId)
}
