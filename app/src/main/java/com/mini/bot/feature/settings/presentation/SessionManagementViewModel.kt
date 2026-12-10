package com.mini.bot.feature.settings.presentation

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mini.bot.core.util.FileLogger
import com.mini.bot.feature.agent.data.local.dao.AgentMessageDao
import com.mini.bot.feature.cloud.data.CloudSessionApi
import com.mini.bot.feature.cloud.data.CloudSessionSummary
import com.mini.bot.feature.cloud.data.CloudWorkspace
import com.mini.bot.feature.agent.domain.checkpoint.CheckpointManager
import com.mini.bot.feature.agent.domain.container.ExecutionBackendRegistry
import com.mini.bot.feature.agent.domain.model.ChatSession
import com.mini.bot.feature.agent.domain.session.SessionSelectionStore
import com.mini.bot.feature.agent.domain.session.SessionUseCase
import com.mini.bot.feature.agent.presentation.AgentUIState
import com.mini.bot.feature.agent.presentation.AgentUIMessage
import com.mini.bot.feature.agent.presentation.run.AgentRunManager
import com.mini.bot.feature.backup.domain.BackupManager
import com.mini.bot.feature.workspace.data.repository.WorkspaceRepository
import com.mini.bot.feature.workspace.domain.model.Workspace
import com.mini.bot.feature.workspace.domain.model.WorkspaceRef
import com.mini.bot.feature.workspace.domain.model.WorkspaceType
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.OutputStream
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SessionScopeFilter {
    ALL,
    CURRENT_ENV,
    CLOUD,
    REMOTE_OR_OFFLINE
}

enum class WorkspaceBucketSource {
    CURRENT_INTERNAL,
    CURRENT_EXTERNAL,
    CURRENT_REMOTE,
    CLOUD,
    LOCAL_OFFLINE,
    EXTERNAL_OFFLINE,
    REMOTE_OR_OTHER;

    val isCurrentBackend: Boolean
        get() = this == CURRENT_INTERNAL || this == CURRENT_EXTERNAL || this == CURRENT_REMOTE

    val isRemoteLike: Boolean
        get() = this == CURRENT_REMOTE || this == REMOTE_OR_OTHER

    val isCloud: Boolean
        get() = this == CLOUD
}

@Immutable
data class WorkspaceBucket(
    val path: String,
    val name: String,
    val source: WorkspaceBucketSource,
    val workspace: Workspace? = null,
    val isCurrent: Boolean = false,
    val isAvailable: Boolean = false,
    val sessions: List<ChatSession> = emptyList(),
    /** 每条会话都要显示的容器标签；云端为容器名，本机为“本地容器”。 */
    val containerTag: String = "",
    /** 云端工作区所属的容器 profile；本地/离线为空。 */
    val cloudProfileId: String? = null,
    val ref: WorkspaceRef? = workspace?.ref
) {
    val key: String get() = ref?.let { "ref:${it.stableKey}" } ?: "path:$path"
}

@Immutable
data class SessionMessageSearchHit(
    val messageId: String,
    val sessionId: String,
    val sessionTitle: String,
    val workspacePath: String,
    val workspaceName: String,
    val snippet: String,
    val timestamp: Long
)

@Immutable
data class SessionDetailState(
    val session: ChatSession? = null,
    val bucket: WorkspaceBucket? = null,
    val messages: List<AgentUIMessage> = emptyList(),
    val subSessions: List<ChatSession> = emptyList(),
    val loading: Boolean = false
)

@Immutable
data class MoveSessionsOutcome(
    val movedCount: Int,
    val skippedRunningCount: Int = 0,
    val followedWorkspace: Workspace? = null,
    val followedSessionId: String? = null
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
@HiltViewModel
class SessionManagementViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val sessionUseCase: SessionUseCase,
    private val agentMessageDao: AgentMessageDao,
    private val workspaceRepository: WorkspaceRepository,
    private val agentRunManager: AgentRunManager,
    private val checkpointManager: CheckpointManager,
    private val backupManager: BackupManager,
    private val sessionSelectionStore: SessionSelectionStore
) : ViewModel() {

    private companion object {
        const val TAG = "SessionManagementVM"
        const val SEARCH_DEBOUNCE_MS = 220L
        const val SEARCH_LIMIT = 80
        const val SNIPPET_CONTEXT = 32
    }

    private var cloudRefreshRequestId = 0L

    private val projectsRootPath: String by lazy {
        File(context.filesDir, "projects").absolutePath.trimEnd('/')
    }

    private val cloudApi by lazy { CloudSessionApi(context) }

    private val _scopeFilter = MutableStateFlow(SessionScopeFilter.ALL)
    val scopeFilter: StateFlow<SessionScopeFilter> = _scopeFilter.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    /** 当前正在使用的云端容器；null 表示停在本地容器。 */
    private val _activeCloudProfileId = MutableStateFlow<String?>(null)
    val activeCloudProfileId: StateFlow<String?> = _activeCloudProfileId.asStateFlow()

    private val _cloudBuckets = MutableStateFlow<List<WorkspaceBucket>>(emptyList())
    val cloudBuckets: StateFlow<List<WorkspaceBucket>> = _cloudBuckets.asStateFlow()

    private val _cloudSessionIndex = MutableStateFlow<Map<String, CloudSessionSummary>>(emptyMap())

    private val _cloudLoading = MutableStateFlow(false)
    val cloudLoading: StateFlow<Boolean> = _cloudLoading.asStateFlow()

    private val _cloudError = MutableStateFlow<String?>(null)
    val cloudError: StateFlow<String?> = _cloudError.asStateFlow()

    private val _selectedSessionId = MutableStateFlow<String?>(null)
    val selectedSessionId: StateFlow<String?> = _selectedSessionId.asStateFlow()

    private val currentSelection = sessionSelectionStore.selection
        .stateIn(viewModelScope, SharingStarted.Eagerly, null to null)

    private val allSessionEntities = sessionUseCase.getAllStandardSessionsFlow()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val messageCounts: StateFlow<Map<String, Int>> = agentMessageDao.getSessionMessageCountsFlow()
        .map { rows -> rows.associate { it.sessionId to it.messageCount } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val subSessionsByParent: StateFlow<Map<String, List<ChatSession>>> = allSessionEntities
        .map { list ->
            list.filter { it.parentId != null }
                .map { it.toDomain() }
                .groupBy { it.parentId!! }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val activeOrQueuedSessionIds: StateFlow<Set<String>> = combine(
        allSessionEntities,
        agentRunManager.agentStates,
        agentRunManager.queuedRequests,
        _cloudSessionIndex
    ) { entities, states, queued, cloudSessions ->
        val subsByParent = entities.filter { it.parentId != null }.groupBy { it.parentId!! }
        buildSet {
            entities.filter { it.parentId == null }.forEach { root ->
                val ids = listOf(root.id) + subsByParent[root.id].orEmpty().map { it.id }
                val busy = ids.any { id ->
                    val s = states[id]
                    s is AgentUIState.Loading || s is AgentUIState.Streaming || !queued[id].isNullOrEmpty()
                }
                if (busy) add(root.id)
            }
            cloudSessions.values.filter {
                !it.activeTurnStatus.isNullOrBlank() || it.pendingApproval
            }.forEach { add(it.id) }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val allBuckets: StateFlow<List<WorkspaceBucket>> = combine(
        workspaceRepository.workspaces,
        workspaceRepository.current,
        allSessionEntities,
        _cloudBuckets
    ) { workspaces, currentWs, entities, cloudBuckets ->
        buildWorkspaceBuckets(
            workspaces = workspaces,
            currentWorkspace = currentWs,
            rootSessions = entities.filter { it.parentId == null }.map { it.toDomain() },
            projectsRootPath = projectsRootPath
        ) + cloudBuckets
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val filteredBuckets: StateFlow<List<WorkspaceBucket>> = combine(
        allBuckets,
        scopeFilter,
        searchQuery,
        _activeCloudProfileId
    ) { buckets, filter, query, activeCloudProfileId ->
        val byScope = when (filter) {
            SessionScopeFilter.ALL -> buckets
            SessionScopeFilter.CURRENT_ENV -> if (activeCloudProfileId != null) {
                // 当前环境是云端时只展示这个容器，和侧边栏/文件页保持同一份隔离状态。
                buckets.filter { it.source.isCloud && it.cloudProfileId == activeCloudProfileId }
            } else {
                buckets.filter { !it.source.isCloud && it.source.isCurrentBackend && it.isAvailable }
            }
            SessionScopeFilter.CLOUD -> buckets.filter { it.source.isCloud }
            SessionScopeFilter.REMOTE_OR_OFFLINE ->
                buckets.filter { !it.source.isCloud && (!it.source.isCurrentBackend || !it.isAvailable) }
        }
        val keyword = query.trim()
        if (keyword.isEmpty()) {
            byScope
        } else {
            byScope.mapNotNull { bucket ->
                val bucketHit = bucket.name.contains(keyword, ignoreCase = true) ||
                    bucket.path.contains(keyword, ignoreCase = true)
                val matchingSessions = if (bucketHit) {
                    bucket.sessions
                } else {
                    bucket.sessions.filter { it.title.contains(keyword, ignoreCase = true) }
                }
                if (bucketHit || matchingSessions.isNotEmpty()) {
                    bucket.copy(sessions = matchingSessions)
                } else {
                    null
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val messageSearchHits: StateFlow<List<SessionMessageSearchHit>> = combine(
        searchQuery,
        allBuckets
    ) { query, buckets -> query to buckets }
        .debounce(SEARCH_DEBOUNCE_MS)
        .flatMapLatest { (query, buckets) ->
            val keyword = query.trim()
            if (keyword.isEmpty()) {
                flowOf(emptyList())
            } else {
                flow {
                    val nameByRoot = buckets.flatMap { bucket -> bucket.sessions.map { it.id to bucket.name } }.toMap()
                    val parents = allSessionEntities.value.associate { it.id to it.parentId }
                    val matches = withContext(Dispatchers.IO) {
                        agentMessageDao.searchAllWorkspaces(escapeLike(keyword), SEARCH_LIMIT)
                    }
                    emit(
                        matches.map { m ->
                            SessionMessageSearchHit(
                                messageId = m.messageId,
                                sessionId = m.sessionId,
                                sessionTitle = m.sessionTitle,
                                workspacePath = m.workspacePath,
                                workspaceName = nameByRoot[parents[m.sessionId] ?: m.sessionId]
                                    ?: m.workspacePath.trimEnd('/').substringAfterLast('/').ifBlank { m.workspacePath },
                                snippet = buildSnippet(m.content, keyword),
                                timestamp = m.timestamp
                            )
                        }
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val detailState: StateFlow<SessionDetailState> = combine(
        selectedSessionId,
        allSessionEntities,
        allBuckets
    ) { sid, entities, buckets -> Triple(sid, entities, buckets) }
        .flatMapLatest { (sid, entities, buckets) ->
            if (sid.isNullOrBlank()) {
                flowOf(SessionDetailState())
            } else {
                val session = entities.firstOrNull { it.id == sid }?.toDomain()
                if (session == null) {
                    flowOf(SessionDetailState())
                } else {
                    val rootId = session.parentId ?: session.id
                    val bucket = buckets.firstOrNull { bucket -> bucket.sessions.any { it.id == rootId } }
                    val subs = entities.filter { it.parentId == sid }.map { it.toDomain() }
                    agentMessageDao.getMessagesBySession(sid).map { rows ->
                        val uiMessages = rows
                            .filterNot { it.isCompacted || it.isContextSummary || it.isCompactionMarker }
                            .map { it.toUIMessage() }
                        SessionDetailState(
                            session = session,
                            bucket = bucket,
                            messages = uiMessages,
                            subSessions = subs,
                            loading = false
                        )
                    }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, SessionDetailState())

    fun setScopeFilter(filter: SessionScopeFilter) {
        _scopeFilter.value = filter
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    /** 由聊天页同步当前容器；侧边栏在云端时“当前环境”只展示该云端容器的会话。 */
    fun setActiveCloudProfile(profileId: String?) {
        if (_activeCloudProfileId.value != profileId) _activeCloudProfileId.value = profileId
    }

    fun cloudSummary(sessionId: String): CloudSessionSummary? = _cloudSessionIndex.value[sessionId]

    fun isCloudSession(sessionId: String): Boolean = _cloudSessionIndex.value.containsKey(sessionId)

    /**
     * 拉取所有云端容器的会话，按“容器 + 工作区”分组。
     * 云端列表失败只影响云端分组，本地会话和离线历史仍然照常展示。
     */
    fun refreshCloudSessions() {
        if (!cloudApi.isConfigured) {
            _cloudBuckets.value = emptyList()
            _cloudSessionIndex.value = emptyMap()
            _cloudError.value = null
            _cloudLoading.value = false
            return
        }
        val requestId = ++cloudRefreshRequestId
        _cloudLoading.value = true
        viewModelScope.launch {
            val containers = runCatching { cloudApi.listContainers() }
                .getOrElse {
                    FileLogger.w(TAG, "会话管理读取云端容器失败", it)
                    emptyList()
                }
            val sessions = runCatching { cloudApi.listSessions() }
                .getOrElse {
                    if (requestId == cloudRefreshRequestId) {
                        _cloudError.value = it.message ?: it.javaClass.simpleName
                        _cloudLoading.value = false
                    }
                    return@launch
                }
            val workspacesByProfile = coroutineScope {
                containers.map { container ->
                    async {
                        container.profile.id to runCatching { cloudApi.listWorkspaces(container.profile.id) }
                            .getOrDefault(emptyList())
                    }
                }.awaitAll().toMap()
            }
            if (requestId != cloudRefreshRequestId) return@launch
            val containerNames = containers.associate { it.profile.id to it.profile.name }
            val activeProfile = _activeCloudProfileId.value
            val buckets = sessions
                .groupBy { it.profileId to it.workspaceId.orEmpty() }
                .map { (key, list) ->
                    val (profileId, workspaceId) = key
                    val path = "cloud://$profileId/${workspaceId.ifBlank { "default" }}"
                    val workspaceName = workspacesByProfile[profileId]
                        ?.firstOrNull { it.id == workspaceId }
                        ?.name
                        ?.ifBlank { null }
                        ?: if (workspaceId.isBlank()) "默认工作区"
                        else "云端工作区 ${workspaceId.take(8)}"
                    val containerName = containerNames[profileId]
                        ?.ifBlank { null }
                        ?: profileId
                    WorkspaceBucket(
                        path = path,
                        name = workspaceName,
                        source = WorkspaceBucketSource.CLOUD,
                        isCurrent = activeProfile == profileId,
                        isAvailable = true,
                        containerTag = "云端·$containerName",
                        cloudProfileId = profileId,
                        sessions = list
                            .sortedWith(
                                compareByDescending<CloudSessionSummary> { it.pinned }
                                    .thenByDescending { parseCloudTime(it.updatedAt) }
                            )
                            .map { summary ->
                                summary.toChatSession(parseCloudTime(summary.updatedAt)).copy(
                                    workspacePath = path,
                                    isPinned = summary.pinned,
                                )
                            }
                    )
                }
                .sortedWith(
                    compareByDescending<WorkspaceBucket> { it.isCurrent }
                        .thenByDescending { bucket -> bucket.sessions.maxOfOrNull { it.updatedAt } ?: 0L }
                        .thenBy { it.name.lowercase() }
                )
            _cloudBuckets.value = buckets
            _cloudSessionIndex.value = sessions.associateBy { it.id }
            _cloudError.value = null
            _cloudLoading.value = false
        }
    }

    private fun parseCloudTime(raw: String): Long =
        runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)

    fun openSessionDetail(sessionId: String) {
        _selectedSessionId.value = sessionId
    }

    fun closeSessionDetail() {
        _selectedSessionId.value = null
    }

    fun isCurrentWorkspaceActiveSession(sessionId: String): Boolean {
        val current = workspaceRepository.current.value ?: return false
        return activeSessionId(current, currentSelection.value) == sessionId
    }

    private fun activeSessionId(current: Workspace, saved: Pair<String?, String?>): String? {
        val id = saved.first ?: return null
        val entity = allSessionEntities.value.firstOrNull { it.id == id } ?: return null
        return id.takeIf { entity.workspaceRef?.let { it == current.ref } ?: (saved.second == current.path && entity.workspacePath == current.path) }
    }

    fun moveNeedsSwitchConfirmation(sessionIds: Collection<String>, targetBucket: WorkspaceBucket): Boolean {
        val target = targetBucket.workspace ?: return false
        val current = workspaceRepository.current.value ?: return false
        val activeId = activeSessionId(current, currentSelection.value) ?: return false
        return target.available && needsSwitchConfirmation(target) &&
            (activeId in sessionIds || allSessionEntities.value.any { it.id == activeId && it.parentId in sessionIds })
    }

    fun needsSwitchConfirmation(targetWorkspace: Workspace): Boolean {
        val current = workspaceRepository.current.value ?: return false
        if (targetWorkspace.ref == current.ref || current.backendId == ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID ||
            current.backendId == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
        ) return false
        val rootIds = allBuckets.value.firstOrNull { it.ref == current.ref }?.sessions.orEmpty().map { it.id }.toSet()
        val ids = allSessionEntities.value.filter { it.id in rootIds || it.parentId in rootIds }.map { it.id }
        return agentRunManager.hasActiveSessions(ids)
    }

    fun isCrossEnvironmentMove(sessionIds: Set<String>, targetBucket: WorkspaceBucket): Boolean {
        val target = targetBucket.workspace?.takeIf { it.available } ?: return true
        val sameBackend = allBuckets.value.filter { it.isAvailable && it.workspace?.instanceId == target.instanceId }
        val localSessionIds = sameBackend.flatMap { bucket -> bucket.sessions.map { it.id } }.toSet()
        return !localSessionIds.containsAll(sessionIds)
    }

    fun moveSessions(
        sessionIds: Collection<String>,
        targetBucket: WorkspaceBucket,
        onResult: (MoveSessionsOutcome) -> Unit = {}
    ) = viewModelScope.launch {
        val distinctIds = sessionIds.distinct()
        if (distinctIds.isEmpty()) {
            onResult(MoveSessionsOutcome(movedCount = 0))
            return@launch
        }
        val activeSet = activeOrQueuedSessionIds.value
        val movableIds = distinctIds.filterNot { it in activeSet }
        val skippedRunning = distinctIds.size - movableIds.size
        if (movableIds.isEmpty()) {
            onResult(MoveSessionsOutcome(movedCount = 0, skippedRunningCount = skippedRunning))
            return@launch
        }

        val current = workspaceRepository.current.value
        val saved = sessionSelectionStore.load()
        val activeId = current?.let { activeSessionId(it, saved) }
        val targetWs = targetBucket.workspace?.takeIf { it.available }
        val follows = activeId != null &&
            targetWs != null &&
            targetWs.ref != current?.ref &&
            (activeId in movableIds || allSessionEntities.value.any { it.id == activeId && it.parentId in movableIds })

        val preferredEmptyId = activeId?.takeIf { it in movableIds }
        val moved = sessionUseCase.moveSessionsToWorkspace(
            sessionIds = movableIds,
            targetWorkspacePath = targetBucket.path,
            preferredEmptyId = preferredEmptyId,
            targetWorkspaceRef = targetBucket.ref,
            allowBoundSessionsToLegacyTarget = targetBucket.workspace == null && targetBucket.ref == null
        )
        if (moved.isNotEmpty() && follows) {
            sessionSelectionStore.save(activeId!!, targetWs!!.path)
        }
        onResult(
            MoveSessionsOutcome(
                movedCount = moved.size,
                skippedRunningCount = skippedRunning,
                followedWorkspace = if (moved.isNotEmpty() && follows) targetWs else null,
                followedSessionId = if (moved.isNotEmpty() && follows) activeId else null
            )
        )
    }

    fun renameSession(sessionId: String, newTitle: String) = viewModelScope.launch {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return@launch
        if (isCloudSession(sessionId)) {
            runCatching { cloudApi.updateSession(sessionId, title = trimmed) }
                .onSuccess { refreshCloudSessions() }
                .onFailure { FileLogger.w(TAG, "重命名云端会话失败", it) }
            return@launch
        }
        sessionUseCase.updateTitle(sessionId, trimmed)
    }

    fun togglePinSession(session: ChatSession) = viewModelScope.launch {
        if (isCloudSession(session.id)) {
            runCatching { cloudApi.updateSession(session.id, pinned = !session.isPinned) }
                .onSuccess { refreshCloudSessions() }
                .onFailure { FileLogger.w(TAG, "置顶云端会话失败", it) }
            return@launch
        }
        sessionUseCase.updatePinned(session.id, !session.isPinned)
    }

    fun deleteSessions(sessionIds: Collection<String>, onDone: () -> Unit = {}) = viewModelScope.launch {
        val activeSet = activeOrQueuedSessionIds.value
        val distinct = sessionIds.distinct().filterNot { it in activeSet }
        val cloudIds = distinct.filter(::isCloudSession)
        val localIds = distinct.filterNot(::isCloudSession)
        cloudIds.forEach { id ->
            runCatching { cloudApi.deleteSession(id) }
                .onFailure { FileLogger.w(TAG, "删除云端会话失败: $id", it) }
        }
        localIds.forEach { id ->
            checkpointManager.clearSessionCheckpoints(id)
            sessionUseCase.deleteSession(id)
        }
        if (cloudIds.isNotEmpty()) refreshCloudSessions()
        if (_selectedSessionId.value in sessionIds) {
            _selectedSessionId.value = null
        }
        onDone()
    }

    fun exportSession(sessionId: String, output: OutputStream, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        try {
            backupManager.exportSession(sessionId, output)
            onResult(true)
        } catch (e: Exception) {
            FileLogger.e(TAG, "exportSession failed", e)
            onResult(false)
        } finally {
            runCatching { output.close() }
        }
    }

    private fun escapeLike(raw: String): String =
        raw.replace("!", "!!").replace("%", "!%").replace("_", "!_")

    private fun buildSnippet(content: String, keyword: String): String {
        val flat = content.replace(Regex("\\s+"), " ").trim()
        val index = flat.indexOf(keyword, ignoreCase = true)
        if (index < 0) return flat.take(SNIPPET_CONTEXT * 2)
        val start = (index - SNIPPET_CONTEXT).coerceAtLeast(0)
        val end = (index + keyword.length + SNIPPET_CONTEXT).coerceAtMost(flat.length)
        return buildString {
            if (start > 0) append('\u2026')
            append(flat, start, end)
            if (end < flat.length) append('\u2026')
        }
    }
}

internal fun buildWorkspaceBuckets(
    workspaces: List<Workspace>,
    currentWorkspace: Workspace?,
    rootSessions: List<ChatSession>,
    projectsRootPath: String
): List<WorkspaceBucket> {
    val workspacesByPath = workspaces.groupBy { it.path }
    val workspacesByRef = workspaces.associateBy { it.ref }
    val boundByPath = rootSessions.groupBy { it.workspacePath }
        .mapValues { (_, list) -> list.mapNotNull { it.workspaceRef }.toSet() }
    val sessionsByWorkspace = rootSessions.groupBy { session ->
        session.workspaceRef?.let(workspacesByRef::get) ?: if (session.workspaceRef == null) {
            workspacesByPath[session.workspacePath]?.singleOrNull()?.takeUnless { ws ->
                boundByPath[session.workspacePath].orEmpty().any { it != ws.ref }
            }
        } else null
    }

    val currentBackendBuckets = workspaces.map { ws ->
        val source = when (ws.type) {
            WorkspaceType.INTERNAL -> WorkspaceBucketSource.CURRENT_INTERNAL
            WorkspaceType.EXTERNAL_LOCAL -> WorkspaceBucketSource.CURRENT_EXTERNAL
            WorkspaceType.REMOTE -> WorkspaceBucketSource.CURRENT_REMOTE
        }
        WorkspaceBucket(
            path = ws.path,
            name = ws.name,
            source = source,
            workspace = ws,
            isCurrent = currentWorkspace?.ref == ws.ref,
            isAvailable = ws.available,
            sessions = sessionsByWorkspace[ws].orEmpty(),
            containerTag = when (ws.type) {
                WorkspaceType.INTERNAL -> "本地容器"
                WorkspaceType.EXTERNAL_LOCAL -> "本地·外部目录"
                WorkspaceType.REMOTE -> "远程·${ws.name}"
            }
        )
    }

    val offlineBuckets = sessionsByWorkspace[null].orEmpty()
        .groupBy { it.workspaceRef?.stableKey ?: "path:${it.workspacePath}" }
        .values.map { list ->
            val path = list.first().workspacePath
            val source = classifyOfflineWorkspacePath(path, projectsRootPath)
            val name = path.trimEnd('/').substringAfterLast('/').ifBlank { path }
            WorkspaceBucket(
                path = path,
                name = name,
                source = source,
                workspace = null,
                isCurrent = false,
                isAvailable = false,
                sessions = list,
                containerTag = when (source) {
                    WorkspaceBucketSource.LOCAL_OFFLINE -> "本地·离线"
                    WorkspaceBucketSource.EXTERNAL_OFFLINE -> "外部目录·离线"
                    else -> "远程/离线"
                },
                ref = list.first().workspaceRef
            )
        }
        .sortedByDescending { bucket -> bucket.sessions.maxOfOrNull { it.updatedAt } ?: 0L }

    val orderedCurrent = currentBackendBuckets.sortedWith(
        compareByDescending<WorkspaceBucket> { it.isCurrent }
            .thenByDescending { it.isAvailable }
            .thenBy { it.name.lowercase() }
    )
    return orderedCurrent + offlineBuckets
}

internal fun classifyOfflineWorkspacePath(
    workspacePath: String,
    projectsRootPath: String
): WorkspaceBucketSource {
    val normalized = workspacePath.trimEnd('/')
    val normalizedProjectsRoot = projectsRootPath.trimEnd('/')
    return when {
        normalizedProjectsRoot.isNotEmpty() &&
            (normalized == normalizedProjectsRoot || normalized.startsWith("$normalizedProjectsRoot/")) ->
            WorkspaceBucketSource.LOCAL_OFFLINE
        normalized.startsWith("/storage/") ||
            normalized.startsWith("/sdcard/") ||
            normalized.startsWith("/mnt/") ->
            WorkspaceBucketSource.EXTERNAL_OFFLINE
        else -> WorkspaceBucketSource.REMOTE_OR_OTHER
    }
}
