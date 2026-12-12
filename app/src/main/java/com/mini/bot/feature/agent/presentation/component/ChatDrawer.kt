package com.mini.bot.feature.agent.presentation.component

import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import com.mini.bot.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import com.mini.bot.core.ui.AppTextField
import com.mini.bot.core.ui.dialogTextFieldColors
import com.mini.bot.feature.onboarding.domain.OnboardingStep
import com.mini.bot.feature.onboarding.presentation.onboardingTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mini.bot.core.theme.Radius
import com.mini.bot.core.theme.Spacing
import com.mini.bot.core.theme.ThemeIcon
import com.mini.bot.core.theme.semanticColors
import com.mini.bot.core.ui.FloatingSelectionBar
import com.mini.bot.core.ui.SegmentedTabs
import com.mini.bot.core.ui.SelectionActionDangerButton
import com.mini.bot.core.ui.rememberImeBottomInset
import com.mini.bot.core.ui.rememberSaveableListSelectionState
import com.mini.bot.feature.settings.presentation.component.ModelSearchField
import com.mini.bot.feature.settings.presentation.component.SettingsDivider
import com.mini.bot.feature.settings.presentation.component.SettingsGroup
import com.mini.bot.feature.settings.presentation.component.SettingsRow
import com.mini.bot.feature.settings.presentation.component.settingsPageBackground
import com.mini.bot.feature.agent.domain.model.ChatSession
import com.mini.bot.feature.agent.presentation.ExternalSessionUiMapper
import com.mini.bot.feature.cloud.data.CloudContainer
import com.mini.bot.feature.cloud.data.CloudSessionSummary
import com.minibot.kernel.TurnStates
import com.mini.bot.feature.agent.presentation.AgentUIState
import com.mini.bot.feature.plugin.domain.session.ExternalSessionGroup
import com.mini.bot.feature.plugin.domain.session.ExternalSessionSummary
import com.mini.bot.feature.agent.presentation.ChatSearchHit
import com.mini.bot.feature.agent.presentation.ChatSearchState
import com.mini.bot.feature.agent.presentation.BrowseClipboard
import com.mini.bot.feature.agent.presentation.FileBrowseState
import com.mini.bot.feature.agent.presentation.FileTreeNode
import com.mini.bot.feature.agent.presentation.WorkspaceSessionGroup
import com.mini.bot.feature.plugin.domain.PluginUiEntry
import com.mini.bot.feature.plugin.presentation.pluginPageIcon
import com.mini.bot.feature.workspace.domain.WorkspacePathMapper
import com.mini.bot.feature.workspace.presentation.component.CloudWorkspaceSelectionHost
import com.mini.bot.feature.workspace.domain.isValidFileEntryName
import com.mini.bot.feature.workspace.domain.model.WorkspaceRef
import com.mini.bot.feature.workspace.domain.model.WorkspaceSidebarPreferences
import com.mini.bot.feature.workspace.presentation.component.WorkspaceSidebarDialog
import com.mini.bot.core.ui.ChevronRotationStyle
import com.mini.bot.core.ui.ExpandableChevronIcon
import compose.icons.FeatherIcons
import compose.icons.feathericons.ExternalLink
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.CheckSquare
import compose.icons.feathericons.Download
import compose.icons.feathericons.Edit2
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Globe
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.Plus
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Settings
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.X
import androidx.compose.ui.res.stringResource
import com.mini.bot.R
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import sh.calvin.reorderable.DragGestureDetector
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@Composable
internal fun DrawerProgressIndicator(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    strokeWidth: Dp = ProgressIndicatorDefaults.CircularStrokeWidth
) {
    if (chatAnimationsEnabled()) {
        CircularProgressIndicator(modifier = modifier, color = color, strokeWidth = strokeWidth)
    } else {
        CircularProgressIndicator(
            progress = { 0.75f },
            modifier = modifier,
            color = color,
            strokeWidth = strokeWidth
        )
    }
}

private val DrawerPluginListMaxHeight = 240.dp

/**
 * 侧边栏内容：顶部 Tab 切换「会话」/「文件」，底部「设置」入口卡片。
 * Tab0 按当前执行后端的工作区分组展示根会话，带子代理的会话行可就地展开；Tab1 为当前工作区的文件树。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatDrawerContent(
    cloudSessions: List<CloudSessionSummary> = emptyList(),
    cloudSessionsLoading: Boolean = false,
    cloudSessionsError: String? = null,
    cloudContainers: List<CloudContainer> = emptyList(),
    selectedCloudProfileId: String? = null,
    onSelectContainer: (String?, String) -> Unit = { _, _ -> },
    onRefreshCloudContainers: () -> Unit = {},
    currentCloudSessionId: String? = null,
    onSelectCloudSession: (CloudSessionSummary) -> Unit = {},
    onRenameCloudSession: (CloudSessionSummary, String) -> Unit = { _, _ -> },
    onDeleteCloudSession: (CloudSessionSummary) -> Unit = {},
    onTogglePinCloudSession: (CloudSessionSummary) -> Unit = {},
    onRefreshCloudSessions: () -> Unit = {},
    workspaceGroups: List<WorkspaceSessionGroup>,
    sidebarPreferences: WorkspaceSidebarPreferences,
    currentWorkspaceRef: WorkspaceRef? = null,
    sessionsLoading: Boolean = false,
    externalSessionGroups: List<ExternalSessionGroup> = emptyList(),
    currentExternalSessionId: String? = null,
    onSelectExternalSession: (ExternalSessionSummary) -> Unit = {},
    onDeleteExternalSession: (ExternalSessionSummary) -> Unit = {},
    onRenameExternalSession: (ExternalSessionSummary, String) -> Unit = { _, _ -> },
    onTogglePinExternalSession: (ExternalSessionSummary) -> Unit = {},
    currentSessionId: String?,
    agentStates: Map<String, AgentUIState>,
    awaitingPermissionSessionIds: Set<String> = emptySet(),
    onSelect: (ChatSession) -> Unit,
    onNewSessionInWorkspace: (WorkspaceSessionGroup) -> Unit,
    onWorkspaceDialog: (WorkspaceSidebarDialog) -> Unit,
    onWorkspacesCollapsedChange: (List<WorkspaceRef>, Boolean) -> Unit,
    onWorkspaceOrderChange: (List<WorkspaceRef>) -> Unit,
    onDelete: (ChatSession) -> Unit,
    onDeleteSessions: ((Set<String>) -> Unit)? = null,
    onRename: (ChatSession, String) -> Unit,
    onTogglePin: (ChatSession) -> Unit,
    onExport: (ChatSession) -> Unit,
    subSessionsByParent: Map<String, List<ChatSession>> = emptyMap(),
    browseState: FileBrowseState,
    expandedPaths: Set<String>,
    expandingPath: String? = null,
    fileOpPaths: Set<String> = emptySet(),
    clipboard: BrowseClipboard? = null,
    pasteConflict: Pair<String, String>? = null,
    onToggleExpand: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onRefreshBrowse: () -> Unit,
    onCreateFile: (String, String) -> Unit,
    onCreateFolder: (String, String) -> Unit,
    onRenameEntry: (String, String) -> Unit,
    onDeleteEntry: (String) -> Unit,
    onCopyEntry: (String, String) -> Unit,
    onCutEntry: (String, String) -> Unit,
    onPasteEntry: (String, (Boolean) -> Unit) -> Unit,
    onPasteOverwrite: () -> Unit,
    onCancelPasteOverwrite: () -> Unit,
    onClearClipboard: () -> Unit,
    workspaceName: String = "",
    isCloudWorkspace: Boolean = false,
    cloudWorkspaces: List<com.mini.bot.feature.cloud.data.CloudWorkspace> = emptyList(),
    selectedCloudWorkspaceId: String? = null,
    onSelectCloudWorkspace: (com.mini.bot.feature.cloud.data.CloudWorkspace) -> Unit = {},
    onCreateCloudWorkspace: (String) -> Unit = {},
    onRenameCloudWorkspace: (com.mini.bot.feature.cloud.data.CloudWorkspace, String) -> Unit = { _, _ -> },
    onDeleteCloudWorkspace: (com.mini.bot.feature.cloud.data.CloudWorkspace) -> Unit = {},
    onPublishCloudWorkspace: ((com.mini.bot.feature.cloud.data.CloudWorkspace, Int?, (Boolean, String?, String?) -> Unit) -> Unit)? = null,
    onAddLocalFolder: (Uri) -> Unit = {},
    onRemoveLocalFolder: (String) -> Unit = {},
    onUploadFiles: (String, List<Uri>) -> Unit = { _, _ -> },
    onUploadFolder: (String, Uri) -> Unit = { _, _ -> },
    onNavigateToBrowser: (() -> Unit)? = null,
    onNavigateToSettings: () -> Unit,
    pluginEntries: List<PluginUiEntry> = emptyList(),
    pluginLanguageTag: String = "zh-CN",
    onPluginEntry: (PluginUiEntry) -> Unit = {},
    sessionPluginEntries: List<PluginUiEntry> = emptyList(),
    onSessionPluginEntry: (ChatSession, PluginUiEntry) -> Unit = { _, _ -> },
    filePluginEntries: List<PluginUiEntry> = emptyList(),
    onFilePluginEntry: (FileTreeNode, PluginUiEntry) -> Unit = { _, _ -> },
    onShareCloudFile: (String, (String?, String?) -> Unit) -> Unit = { _, _ -> },
    searchQuery: String,
    searchState: ChatSearchState,
    onSearchQueryChange: (String) -> Unit,
    onClearSearch: () -> Unit,
    onOpenSearchHit: (ChatSearchHit) -> Unit,
    /** 编辑器左上角请求打开文件页；一次性递增/置空请求，不在重进时反复强制切 Tab。 */
    openFilesRequest: Int? = null,
    onOpenFilesRequestHandled: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    // tab 与展开状态进 saveable：大屏下侧栏收起后整棵子树会离开组合（见 MainActivity 的
    // SaveableStateProvider），用 remember 存会让每次回到聊天页都重置回「会话」页。
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    val selection = rememberSaveableListSelectionState()
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    var menuCloudSession by remember { mutableStateOf<CloudSessionSummary?>(null) }
    var pendingCloudRename by remember { mutableStateOf<CloudSessionSummary?>(null) }
    var pendingCloudDelete by remember { mutableStateOf<CloudSessionSummary?>(null) }
    var pendingDelete by remember { mutableStateOf<ChatSession?>(null) }
    var pendingRename by remember { mutableStateOf<ChatSession?>(null) }
    var menuSession by remember { mutableStateOf<ChatSession?>(null) }
    var pendingExternalDelete by remember { mutableStateOf<ExternalSessionSummary?>(null) }
    var pendingExternalRename by remember { mutableStateOf<ExternalSessionSummary?>(null) }
    var menuExternalSession by remember { mutableStateOf<ExternalSessionSummary?>(null) }
    // 插件分组默认折叠：数量不可控，展开只占固定高度、超出组内滚动，不挤压会话列表。
    var pluginsExpanded by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    // 文件树与横向滚动状态提升到 Tab 容器外：切去「会话」再回来不重置展开后的滚动位置。
    val fileListState = rememberLazyListState()
    val fileHScroll = rememberScrollState()
    LaunchedEffect(openFilesRequest) {
        if (openFilesRequest != null) {
            selectedTab = 1
            onOpenFilesRequestHandled()
        }
    }

    val allSessionIds: List<String> = remember(workspaceGroups, subSessionsByParent) {
        buildList {
            workspaceGroups.forEach { group ->
                group.sessions.forEach { s ->
                    add(s.id)
                    subSessionsByParent[s.id]?.forEach { sub -> add(sub.id) }
                }
            }
        }
    }
    LaunchedEffect(allSessionIds, selection.isActive) {
        selection.retainOnly(allSessionIds.toSet())
        if (selection.isActive && allSessionIds.isEmpty()) selection.exit()
    }
    LaunchedEffect(selectedTab) {
        if (selectedTab != 0 && selection.isActive) selection.exit()
    }

    val imeInset = rememberImeBottomInset()
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(settingsPageBackground())
            .windowInsetsPadding(
                WindowInsets.systemBars.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Top + WindowInsetsSides.Bottom
                )
            )
            .padding(horizontal = Spacing.lg)
            // 键盘弹出时让位给输入法，收起后只留一点缝：额外的固定内边距会和导航栏 inset 叠加成空白。
            .padding(bottom = imeInset + Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        // 顶部 Tab 切换
        SegmentedTabs(
            selected = selectedTab,
            labels = listOf(
                stringResource(R.string.subagent_tab_sessions),
                stringResource(R.string.drawer_tab_files)
            ),
            onSelect = { selectedTab = it },
            selectedContentColor = MaterialTheme.colorScheme.onPrimaryContainer
        )

        if (selectedTab == 0) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ChatSearchField(
                    query = searchQuery,
                    onQueryChange = onSearchQueryChange,
                    onClear = onClearSearch,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    onClick = { onWorkspaceDialog(WorkspaceSidebarDialog.Add) },
                    shape = RoundedCornerShape(Radius.mdLarge),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(FeatherIcons.Plus, stringResource(R.string.workspace_add), modifier = Modifier.size(20.dp))
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f)) {
            when (selectedTab) {
                0 -> SessionListTab(
                    cloudSessions = cloudSessions,
                    cloudSessionsLoading = cloudSessionsLoading,
                    cloudSessionsError = cloudSessionsError,
                    cloudContainers = cloudContainers,
                    selectedCloudProfileId = selectedCloudProfileId,
                    onSelectContainer = onSelectContainer,
                    onRefreshCloudContainers = onRefreshCloudContainers,
                    currentCloudSessionId = currentCloudSessionId,
                    onSelectCloudSession = onSelectCloudSession,
                    onLongClickCloudSession = { menuCloudSession = it },
                    onRefreshCloudSessions = onRefreshCloudSessions,
                    workspaceGroups = workspaceGroups,
                    sidebarPreferences = sidebarPreferences,
                    currentWorkspaceRef = currentWorkspaceRef,
                    sessionsLoading = sessionsLoading,
                    externalSessionGroups = externalSessionGroups,
                    currentExternalSessionId = currentExternalSessionId,
                    onSelectExternalSession = onSelectExternalSession,
                    onLongClickExternalSession = { menuExternalSession = it },
                    currentSessionId = currentSessionId,
                    agentStates = agentStates,
                    awaitingPermissionSessionIds = awaitingPermissionSessionIds,
                    subSessionsByParent = subSessionsByParent,
                    listState = listState,
                    searchQuery = searchQuery,
                    searchState = searchState,
                    selectionMode = selection.isActive,
                    selectedSessionIds = selection.selectedKeys,
                    onToggleSelectSession = { s -> selection.toggle(s.id) },
                    onSelect = onSelect,
                    onNewSessionInWorkspace = onNewSessionInWorkspace,
                    onWorkspaceDialog = onWorkspaceDialog,
                    onWorkspacesCollapsedChange = onWorkspacesCollapsedChange,
                    onWorkspaceOrderChange = onWorkspaceOrderChange,
                    onLongClick = { menuSession = it },
                    onOpenSearchHit = onOpenSearchHit
                )
                1 -> FileBrowserTab(
                    workspaceName = workspaceName,
                    allowLocalFolderAction = !isCloudWorkspace,
                    cloudWorkspaces = cloudWorkspaces,
                    selectedCloudWorkspaceId = selectedCloudWorkspaceId,
                    onSelectCloudWorkspace = onSelectCloudWorkspace,
                    onCreateCloudWorkspace = onCreateCloudWorkspace,
                    onRenameCloudWorkspace = onRenameCloudWorkspace,
                    onDeleteCloudWorkspace = onDeleteCloudWorkspace,
                    onPublishCloudWorkspace = onPublishCloudWorkspace,
                    state = browseState,
                    listState = fileListState,
                    hScroll = fileHScroll,
                    expandedPaths = expandedPaths,
                    expandingPath = expandingPath,
                    fileOpPaths = fileOpPaths,
                    clipboard = clipboard,
                    onToggleExpand = onToggleExpand,
                    onOpenFile = onOpenFile,
                    onRefresh = onRefreshBrowse,
                    onCreateFile = onCreateFile,
                    onCreateFolder = onCreateFolder,
                    onRenameEntry = onRenameEntry,
                    onDeleteEntry = onDeleteEntry,
                    onCopyEntry = onCopyEntry,
                    onCutEntry = onCutEntry,
                    onPasteEntry = onPasteEntry,
                    onClearClipboard = onClearClipboard,
                    onAddLocalFolder = onAddLocalFolder,
                    onRemoveLocalFolder = onRemoveLocalFolder,
                    onUploadFiles = onUploadFiles,
                    onUploadFolder = onUploadFolder,
                    filePluginEntries = filePluginEntries,
                    pluginLanguageTag = pluginLanguageTag,
                    onFilePluginEntry = onFilePluginEntry,
                    onShareCloudFile = onShareCloudFile
                )
            }

            val allSelected = allSessionIds.isNotEmpty() && selection.selectedCount == allSessionIds.size
            FloatingSelectionBar(
                visible = selectedTab == 0 && selection.isActive,
                selectedCount = selection.selectedCount,
                allSelected = allSelected,
                onToggleSelectAll = {
                    if (allSelected) selection.clear() else selection.replaceAll(allSessionIds)
                },
                onExit = { selection.exit() },
                showCloseButton = true,
                selectedCountText = stringResource(R.string.chat_sessions_selected_count, selection.selectedCount),
                selectAllText = stringResource(
                    if (allSelected) R.string.provider_models_deselect_all else R.string.provider_models_select_all
                ),
                outerPadding = PaddingValues(bottom = Spacing.xs),
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                SelectionActionDangerButton(
                    text = stringResource(R.string.common_batch_delete),
                    enabled = selection.selectedCount > 0,
                    onClick = { showBatchDeleteConfirm = true }
                )
            }
        }

        if (pluginEntries.isNotEmpty()) {
            CollapsibleSessionGroupHeader(
                text = stringResource(R.string.settings_plugins),
                count = pluginEntries.size,
                expanded = pluginsExpanded,
                onClick = { pluginsExpanded = !pluginsExpanded }
            )
            if (pluginsExpanded) {
                SettingsGroup {
                    Column(
                        modifier = Modifier
                            .heightIn(max = DrawerPluginListMaxHeight)
                            .verticalScroll(rememberScrollState())
                    ) {
                        pluginEntries.forEachIndexed { index, entry ->
                            if (index > 0) SettingsDivider()
                            SettingsRow(
                                icon = pluginPageIcon(entry.icon),
                                title = entry.title.resolve(pluginLanguageTag),
                                onClick = { onPluginEntry(entry) }
                            )
                        }
                    }
                }
            }
        }

        SettingsGroup {
            if (onNavigateToBrowser != null) {
                SettingsRow(
                    icon = FeatherIcons.Globe,
                    iconKey = "navigation.browser",
                    title = stringResource(R.string.browser_title),
                    onClick = onNavigateToBrowser
                )
                SettingsDivider()
            }
            SettingsRow(
                icon = FeatherIcons.Settings,
                iconKey = "navigation.settings",
                title = stringResource(R.string.chat_settings),
                onClick = onNavigateToSettings,
                modifier = Modifier.onboardingTarget(OnboardingStep.ENTER_SETTINGS)
            )
        }
    }

    pasteConflict?.let { (_, targetPath) ->
        AlertDialog(
            onDismissRequest = onCancelPasteOverwrite,
            title = { Text(stringResource(R.string.file_browser_paste_conflict_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.file_browser_paste_conflict_message,
                        targetPath.substringAfterLast('/')
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = onPasteOverwrite) { Text(stringResource(R.string.common_overwrite)) }
            },
            dismissButton = {
                TextButton(onClick = onCancelPasteOverwrite) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingDelete?.let { session ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.chat_delete_session)) },
            text = { Text(stringResource(R.string.chat_delete_session_confirm, session.title)) },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(session)
                    pendingDelete = null
                }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    menuSession?.let { session ->
        SessionActionSheet(
            session = session,
            onTogglePin = {
                menuSession = null
                onTogglePin(session)
            },
            onRename = {
                menuSession = null
                pendingRename = session
            },
            onExport = {
                menuSession = null
                onExport(session)
            },
            onBatchSelect = {
                menuSession = null
                selection.enterWith(session.id)
            },
            onDelete = {
                menuSession = null
                pendingDelete = session
            },
            pluginEntries = sessionPluginEntries,
            pluginLanguageTag = pluginLanguageTag,
            onPluginEntry = { entry -> onSessionPluginEntry(session, entry) },
            onDismiss = { menuSession = null }
        )
    }

    if (showBatchDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text(stringResource(R.string.chat_batch_delete_title)) },
            text = {
                Text(stringResource(R.string.chat_batch_delete_confirm, selection.selectedCount))
            },
            confirmButton = {
                TextButton(onClick = {
                    showBatchDeleteConfirm = false
                    val toDelete = selection.selectedKeys.toSet()
                    selection.exit()
                    if (onDeleteSessions != null) {
                        onDeleteSessions(toDelete)
                    } else {
                        toDelete.forEach { sid: String ->
                            workspaceGroups.asSequence()
                                .flatMap { it.sessions.asSequence() }
                                .firstOrNull { it.id == sid }
                                ?.let { onDelete(it) }
                        }
                    }
                }) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    menuCloudSession?.let { cloud ->
        SessionActionSheet(
            session = cloud.toChatSession(remember(cloud.updatedAt) { parseCloudTimestamp(cloud.updatedAt) }),
            onTogglePin = {
                menuCloudSession = null
                onTogglePinCloudSession(cloud)
            },
            onRename = {
                menuCloudSession = null
                pendingCloudRename = cloud
            },
            onExport = {},
            onBatchSelect = {},
            onDelete = {
                menuCloudSession = null
                pendingCloudDelete = cloud
            },
            pluginEntries = emptyList(),
            pluginLanguageTag = pluginLanguageTag,
            onPluginEntry = {},
            onDismiss = { menuCloudSession = null },
            isExternal = true
        )
    }

    pendingCloudRename?.let { cloud ->
        var renameText by remember(cloud.id) { mutableStateOf(cloud.title) }
        AlertDialog(
            onDismissRequest = { pendingCloudRename = null },
            title = { Text(stringResource(R.string.chat_rename_session)) },
            text = {
                AppTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRenameCloudSession(cloud, renameText)
                    pendingCloudRename = null
                }) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingCloudRename = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    pendingCloudDelete?.let { cloud ->
        AlertDialog(
            onDismissRequest = { pendingCloudDelete = null },
            title = { Text(stringResource(R.string.chat_delete_session)) },
            text = { Text(stringResource(R.string.chat_delete_session_confirm, cloud.title)) },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteCloudSession(cloud)
                    pendingCloudDelete = null
                }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingCloudDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    menuExternalSession?.let { ext ->
        SessionActionSheet(
            session = ExternalSessionUiMapper.toChatSession(ext, stringResource(R.string.storage_untitled_session)),
            onTogglePin = {
                menuExternalSession = null
                onTogglePinExternalSession(ext)
            },
            onRename = {
                menuExternalSession = null
                pendingExternalRename = ext
            },
            onExport = {},
            onBatchSelect = {},
            onDelete = {
                menuExternalSession = null
                pendingExternalDelete = ext
            },
            pluginEntries = emptyList(),
            pluginLanguageTag = pluginLanguageTag,
            onPluginEntry = {},
            onDismiss = { menuExternalSession = null },
            isExternal = true
        )
    }

    pendingExternalDelete?.let { ext ->
        AlertDialog(
            onDismissRequest = { pendingExternalDelete = null },
            title = { Text(stringResource(R.string.chat_delete_session)) },
            text = { Text(stringResource(R.string.chat_delete_session_confirm, ext.title)) },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteExternalSession(ext)
                    pendingExternalDelete = null
                }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingExternalDelete = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingExternalRename?.let { ext ->
        var renameText by remember(ext.id) { mutableStateOf(ext.title) }
        AlertDialog(
            onDismissRequest = { pendingExternalRename = null },
            title = { Text(stringResource(R.string.chat_rename_session)) },
            text = {
                AppTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = stringResource(R.string.chat_session_name),
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRenameExternalSession(ext, renameText)
                        pendingExternalRename = null
                    },
                    enabled = renameText.isNotBlank() && renameText != ext.title
                ) { Text(stringResource(R.string.common_rename)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingExternalRename = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingRename?.let { session ->
        var renameText by remember(session.id) { mutableStateOf(session.title) }
        AlertDialog(
            onDismissRequest = { pendingRename = null },
            title = { Text(stringResource(R.string.chat_rename_session)) },
            text = {
                AppTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = stringResource(R.string.chat_session_name),
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRename(session, renameText)
                        pendingRename = null
                    },
                    enabled = renameText.isNotBlank() && renameText != session.title
                ) { Text(stringResource(R.string.common_rename)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRename = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

/**
 * Tab0：会话列表。搜索词非空时列表区切换为跨会话搜索结果。
 */
@Composable
private fun SessionListTab(
    cloudSessions: List<CloudSessionSummary>,
    cloudSessionsLoading: Boolean,
    cloudSessionsError: String?,
    cloudContainers: List<CloudContainer>,
    selectedCloudProfileId: String?,
    onSelectContainer: (String?, String) -> Unit,
    onRefreshCloudContainers: () -> Unit,
    currentCloudSessionId: String?,
    onSelectCloudSession: (CloudSessionSummary) -> Unit,
    onLongClickCloudSession: (CloudSessionSummary) -> Unit,
    onRefreshCloudSessions: () -> Unit,
    workspaceGroups: List<WorkspaceSessionGroup>,
    sidebarPreferences: WorkspaceSidebarPreferences,
    currentWorkspaceRef: WorkspaceRef?,
    sessionsLoading: Boolean,
    externalSessionGroups: List<ExternalSessionGroup>,
    currentExternalSessionId: String?,
    onSelectExternalSession: (ExternalSessionSummary) -> Unit,
    onLongClickExternalSession: (ExternalSessionSummary) -> Unit,
    currentSessionId: String?,
    agentStates: Map<String, AgentUIState>,
    awaitingPermissionSessionIds: Set<String>,
    subSessionsByParent: Map<String, List<ChatSession>>,
    listState: LazyListState,
    searchQuery: String,
    searchState: ChatSearchState,
    selectionMode: Boolean = false,
    selectedSessionIds: List<String> = emptyList(),
    onToggleSelectSession: (ChatSession) -> Unit = {},
    onSelect: (ChatSession) -> Unit,
    onNewSessionInWorkspace: (WorkspaceSessionGroup) -> Unit,
    onWorkspaceDialog: (WorkspaceSidebarDialog) -> Unit,
    onWorkspacesCollapsedChange: (List<WorkspaceRef>, Boolean) -> Unit,
    onWorkspaceOrderChange: (List<WorkspaceRef>) -> Unit,
    onLongClick: (ChatSession) -> Unit,
    onOpenSearchHit: (ChatSearchHit) -> Unit
) {
    if (searchQuery.isBlank()) {
        SessionListContent(
            cloudSessions = cloudSessions,
            cloudSessionsLoading = cloudSessionsLoading,
            cloudSessionsError = cloudSessionsError,
            cloudContainers = cloudContainers,
            selectedCloudProfileId = selectedCloudProfileId,
            onSelectContainer = onSelectContainer,
            currentCloudSessionId = currentCloudSessionId,
            onSelectCloudSession = onSelectCloudSession,
            onLongClickCloudSession = onLongClickCloudSession,
            onRefreshCloudSessions = onRefreshCloudSessions,
            onRefreshCloudContainers = onRefreshCloudContainers,
            workspaceGroups = workspaceGroups,
            sidebarPreferences = sidebarPreferences,
            currentWorkspaceRef = currentWorkspaceRef,
            sessionsLoading = sessionsLoading,
            externalSessionGroups = externalSessionGroups,
            currentExternalSessionId = currentExternalSessionId,
            onSelectExternalSession = onSelectExternalSession,
            onLongClickExternalSession = onLongClickExternalSession,
            currentSessionId = currentSessionId,
            agentStates = agentStates,
            awaitingPermissionSessionIds = awaitingPermissionSessionIds,
            subSessionsByParent = subSessionsByParent,
            listState = listState,
            selectionMode = selectionMode,
            selectedSessionIds = selectedSessionIds,
            onToggleSelectSession = onToggleSelectSession,
            onSelect = onSelect,
            onNewSessionInWorkspace = onNewSessionInWorkspace,
            onWorkspaceDialog = onWorkspaceDialog,
            onWorkspacesCollapsedChange = onWorkspacesCollapsedChange,
            onWorkspaceOrderChange = onWorkspaceOrderChange,
            onLongClick = onLongClick
        )
    } else {
        ChatSearchResults(state = searchState, onOpenHit = onOpenSearchHit)
    }
}

/**
 * Tab0 的会话列表本体：按当前执行后端的工作区分组，组头可折叠；展开/折叠不切区。
 */
@Composable
private fun SessionListContent(
    cloudSessions: List<CloudSessionSummary>,
    cloudSessionsLoading: Boolean,
    cloudSessionsError: String?,
    cloudContainers: List<CloudContainer>,
    selectedCloudProfileId: String?,
    onSelectContainer: (String?, String) -> Unit,
    currentCloudSessionId: String?,
    onSelectCloudSession: (CloudSessionSummary) -> Unit,
    onLongClickCloudSession: (CloudSessionSummary) -> Unit,
    onRefreshCloudSessions: () -> Unit,
    onRefreshCloudContainers: () -> Unit = {},
    workspaceGroups: List<WorkspaceSessionGroup>,
    sidebarPreferences: WorkspaceSidebarPreferences,
    currentWorkspaceRef: WorkspaceRef?,
    sessionsLoading: Boolean,
    externalSessionGroups: List<ExternalSessionGroup>,
    currentExternalSessionId: String?,
    onSelectExternalSession: (ExternalSessionSummary) -> Unit,
    onLongClickExternalSession: (ExternalSessionSummary) -> Unit,
    currentSessionId: String?,
    agentStates: Map<String, AgentUIState>,
    awaitingPermissionSessionIds: Set<String>,
    subSessionsByParent: Map<String, List<ChatSession>>,
    listState: LazyListState,
    selectionMode: Boolean = false,
    selectedSessionIds: List<String> = emptyList(),
    onToggleSelectSession: (ChatSession) -> Unit = {},
    onSelect: (ChatSession) -> Unit,
    onNewSessionInWorkspace: (WorkspaceSessionGroup) -> Unit,
    onWorkspaceDialog: (WorkspaceSidebarDialog) -> Unit,
    onWorkspacesCollapsedChange: (List<WorkspaceRef>, Boolean) -> Unit,
    onWorkspaceOrderChange: (List<WorkspaceRef>) -> Unit,
    onLongClick: (ChatSession) -> Unit
) {
    LaunchedEffect(Unit) {
        onRefreshCloudSessions()
        onRefreshCloudContainers()
    }

    // 有会话在跑或在等审批时轻量轮询，让列表的「运行中 / 待确认」跟着服务端走；
    // 全部空闲就停，避免抽屉开着一直打接口。
    val hasLiveCloud = cloudSessions.any {
        it.activeTurnStatus?.let(TurnStates::isActive) == true || it.pendingApproval
    }
    LaunchedEffect(hasLiveCloud) {
        while (hasLiveCloud) {
            kotlinx.coroutines.delay(2_500)
            onRefreshCloudSessions()
        }
    }

    if (selectedCloudProfileId == null && sessionsLoading && workspaceGroups.isEmpty() && externalSessionGroups.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }
    if (selectedCloudProfileId == null && workspaceGroups.isEmpty() && externalSessionGroups.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                stringResource(R.string.chat_no_sessions_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.md)
            )
        }
        return
    }
    var expandedIds by rememberSaveable(
        stateSaver = listSaver<Set<String>, String>(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) { mutableStateOf(emptySet<String>()) }
    var collapsedExternalGroups by rememberSaveable(
        stateSaver = listSaver<Set<String>, String>(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) { mutableStateOf(emptySet<String>()) }
    val groupsByRef = remember(workspaceGroups) { workspaceGroups.associateBy { it.ref } }
    val refs = remember(groupsByRef) { groupsByRef.keys.toList() }
    val headerRefs = remember(refs) { refs.associateBy(::workspaceHeaderKey) }
    val savedOrder = remember(refs, sidebarPreferences.order, sidebarPreferences.backendInstanceId) {
        sidebarPreferences.orderedRefs(refs)
    }
    var dragOrder by remember(refs) { mutableStateOf<List<WorkspaceRef>?>(null) }
    var pendingOrder by remember(refs) { mutableStateOf<List<WorkspaceRef>?>(null) }
    var locallyCollapsed by remember { mutableStateOf(emptySet<WorkspaceRef>()) }
    val shownOrder = pendingOrder ?: savedOrder
    val orderedRefs = dragOrder ?: shownOrder
    val expandedRefs = refs.filterNot { it in locallyCollapsed || sidebarPreferences.isCollapsed(it) }
    LaunchedEffect(savedOrder, pendingOrder) {
        if (pendingOrder == savedOrder) pendingOrder = null
    }
    LaunchedEffect(refs, sidebarPreferences, locallyCollapsed) {
        locallyCollapsed = locallyCollapsed.filterTo(mutableSetOf()) {
            it in refs && !sidebarPreferences.isCollapsed(it)
        }
    }
    val reorderableState = rememberReorderableLazyListState(listState) { from, to ->
        val order = dragOrder ?: return@rememberReorderableLazyListState
        val source = (from.key as? String)?.let(headerRefs::get) ?: return@rememberReorderableLazyListState
        val target = (to.key as? String)?.let(headerRefs::get) ?: return@rememberReorderableLazyListState
        val fromIndex = order.indexOf(source)
        val toIndex = order.indexOf(target)
        if (fromIndex >= 0 && toIndex >= 0 && fromIndex != toIndex) {
            dragOrder = order.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
        }
    }
    val haptics = LocalHapticFeedback.current
    val externalRowCount = externalSessionGroups.sumOf { group ->
        1 + if ("external:${group.pluginId}" in collapsedExternalGroups) 0 else group.sessions.size
    }
    val latestCollapse by rememberUpdatedState<(WorkspaceRef) -> Boolean> { ref ->
        val key = workspaceHeaderKey(ref)
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
        val index = shownOrder.indexOf(ref)
        if (item == null || index < 0 || selectionMode) {
            false
        } else {
            if (expandedRefs.isNotEmpty()) {
                locallyCollapsed = locallyCollapsed + expandedRefs
                listState.requestScrollToItem(externalRowCount + index, -item.offset)
                onWorkspacesCollapsedChange(expandedRefs, true)
            }
            true
        }
    }
    var cloudGroupCollapsed by rememberSaveable { mutableStateOf(false) }
    val latestCollapsedItemCount by rememberUpdatedState(refs.size + externalRowCount)

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = if (selectionMode) 80.dp else 0.dp)
    ) {
        item(key = "container-switcher", contentType = "container-switcher") {
            ContainerSwitcher(
                containers = cloudContainers,
                selectedProfileId = selectedCloudProfileId,
                onSelect = onSelectContainer,
                onRefresh = onRefreshCloudContainers
            )
        }
        if (cloudSessions.isNotEmpty() || cloudSessionsLoading ||
            (cloudSessionsError != null && selectedCloudProfileId != null)
        ) {
            val cloudExpanded = !cloudGroupCollapsed
            item(key = "group-cloud", contentType = "group-header") {
                CollapsibleSessionGroupHeader(
                    text = stringResource(R.string.cloud_drawer_group),
                    count = cloudSessions.size,
                    expanded = cloudExpanded,
                    loading = cloudSessionsLoading,
                    onClick = { cloudGroupCollapsed = !cloudGroupCollapsed }
                )
            }
            if (cloudExpanded) {
                if (cloudSessions.isEmpty() && cloudSessionsError != null && !cloudSessionsLoading) {
                    item(key = "cloud-error", contentType = "session") {
                        CloudSessionsErrorRow(
                            message = cloudSessionsError,
                            onRetry = onRefreshCloudSessions
                        )
                    }
                }
                itemsIndexed(
                    items = cloudSessions,
                    key = { _, cloud -> "cloud-${cloud.id}" },
                    contentType = { _, _ -> "session" }
                ) { index, cloud ->
                    Column {
                        if (index > 0) SettingsDivider()
                        // 云端会话也要像本地一样显示「在跑 / 待审批」，否则列表看起来全是静止的。
                        val cloudRunning = cloud.activeTurnStatus?.let(TurnStates::isActive) == true
                        // 排队时把位次和"前面有几个在跑"说清楚：只转圈不解释，用户只能干等。
                        val cloudContext = androidx.compose.ui.platform.LocalContext.current
                        val cloudQueueHint = cloud.queuePosition?.let { position ->
                            if (cloud.activeTurns > 0) {
                                cloudContext.getString(R.string.cloud_queue_position_running, position, cloud.activeTurns)
                            } else {
                                cloudContext.getString(R.string.cloud_queue_position, position)
                            }
                        }
                        ChatSessionRow(
                            session = cloud.toChatSession(remember(cloud.updatedAt) { parseCloudTimestamp(cloud.updatedAt) }),
                            selected = currentCloudSessionId == cloud.id,
                            isExecuting = cloudRunning,
                            awaitingPermission = cloud.pendingApproval,
                            queueHint = cloudQueueHint,
                            onClick = { onSelectCloudSession(cloud) },
                            onLongClick = { onLongClickCloudSession(cloud) }
                        )
                    }
                }
            }
        }

        if (selectedCloudProfileId == null) {
        externalSessionGroups.forEach { extGroup ->
            val groupKey = "external:${extGroup.pluginId}"
            val expanded = groupKey !in collapsedExternalGroups
            item(key = "group-$groupKey", contentType = "group-header") {
                ExternalSessionGroupHeader(
                    text = extGroup.pluginName.ifBlank { extGroup.pluginId },
                    count = extGroup.sessions.size,
                    expanded = expanded,
                    loading = extGroup.loading,
                    onClick = {
                        collapsedExternalGroups = if (expanded) collapsedExternalGroups + groupKey
                        else collapsedExternalGroups - groupKey
                    }
                )
            }
            if (expanded) {
                itemsIndexed(
                    items = extGroup.sessions,
                    key = { _, extSession -> "ext-${extSession.id}" },
                    contentType = { _, _ -> "session" }
                ) { index, extSession ->
                    Column(modifier = Modifier.padding(start = Spacing.md)) {
                        if (index > 0) SettingsDivider()
                        val extState = agentStates[extSession.id]
                        val isExecuting = extSession.running ||
                            extState is AgentUIState.Loading ||
                            extState is AgentUIState.Streaming
                        ChatSessionRow(
                            session = ExternalSessionUiMapper.toChatSession(extSession, stringResource(R.string.storage_untitled_session)),
                            selected = !selectionMode && currentExternalSessionId == extSession.id,
                            isExecuting = isExecuting,
                            awaitingPermission = extSession.id in awaitingPermissionSessionIds,
                            pinned = extSession.isPinned,
                            selectionMode = false,
                            checked = false,
                            onCheckedChange = {},
                            onClick = { onSelectExternalSession(extSession) },
                            onLongClick = { onLongClickExternalSession(extSession) }
                        )
                    }
                }
            }
        }
        orderedRefs.forEach { ref ->
            val group = groupsByRef.getValue(ref)
            val headerKey = workspaceHeaderKey(ref)
            val collapsed = sidebarPreferences.isCollapsed(ref) || ref in locallyCollapsed
            item(key = headerKey, contentType = "workspace-header") {
                ReorderableItem(
                    state = reorderableState,
                    key = headerKey,
                    animateItemModifier = Modifier
                ) { isDragging ->
                    WorkspaceSessionGroupHeader(
                        group = group,
                        displayName = sidebarPreferences.alias(ref) ?: group.name,
                        isCurrent = ref == currentWorkspaceRef,
                        expanded = !collapsed,
                        modifier = if (isDragging) {
                            val shape = RoundedCornerShape(Radius.mdLarge)
                            Modifier
                                .shadow(Spacing.sm, shape)
                                .background(MaterialTheme.semanticColors.cardSurface, shape)
                        } else Modifier,
                        dragModifier = Modifier.draggableHandle(
                            enabled = !selectionMode,
                            dragGestureDetector = remember(headerKey, listState) {
                                WorkspaceLongPressDragGestureDetector(
                                    beforeDrag = { latestCollapse(ref) },
                                    layoutReady = {
                                        listState.layoutInfo.hasCollapsedWorkspaceLayout(headerKey, latestCollapsedItemCount)
                                    }
                                )
                            },
                            onDragStarted = {
                                dragOrder = shownOrder
                                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                            },
                            onDragStopped = {
                                val dropped = dragOrder
                                if (dropped != null && dropped != shownOrder) {
                                    pendingOrder = dropped
                                    onWorkspaceOrderChange(dropped)
                                }
                                dragOrder = null
                                haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                            }
                        ),
                        onToggle = { onWorkspacesCollapsedChange(listOf(ref), !collapsed) },
                        onNewSession = { onNewSessionInWorkspace(group) },
                        onMore = { onWorkspaceDialog(WorkspaceSidebarDialog.More(ref)) }
                    )
                }
            }
            if (!collapsed) {
                if (group.sessions.isEmpty()) {
                    item(key = "empty-$headerKey", contentType = "group-empty") {
                        Text(
                            text = stringResource(R.string.chat_no_sessions_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.padding(start = Spacing.xl, end = Spacing.lg, bottom = Spacing.sm)
                        )
                    }
                }
                itemsIndexed(
                    items = group.sessions,
                    key = { _, session -> session.id },
                    contentType = { _, _ -> "session" }
                ) { index, session ->
                    Column(modifier = Modifier.padding(start = Spacing.md)) {
                        if (index > 0) SettingsDivider()
                        val state = agentStates[session.id]
                        val isExecuting = state is AgentUIState.Loading || state is AgentUIState.Streaming
                        val subSessions = subSessionsByParent[session.id].orEmpty()
                        val expanded = session.id in expandedIds
                        ChatSessionRow(
                            session = session,
                            selected = !selectionMode && currentExternalSessionId == null && session.id == currentSessionId,
                            isExecuting = isExecuting,
                            awaitingPermission = session.id in awaitingPermissionSessionIds,
                            pinned = session.isPinned,
                            selectionMode = selectionMode,
                            checked = session.id in selectedSessionIds,
                            onCheckedChange = { onToggleSelectSession(session) },
                            onClick = {
                                if (selectionMode) {
                                    onToggleSelectSession(session)
                                } else {
                                    onSelect(session)
                                }
                            },
                            onLongClick = {
                                if (selectionMode) {
                                    onToggleSelectSession(session)
                                } else {
                                    onLongClick(session)
                                }
                            },
                            trailing = if (subSessions.isEmpty()) null else {
                                {
                                    SubAgentExpandToggle(
                                        expanded = expanded,
                                        count = subSessions.size,
                                        onToggle = {
                                            expandedIds = if (expanded) {
                                                expandedIds - session.id
                                            } else {
                                                expandedIds + session.id
                                            }
                                        }
                                    )
                                }
                            }
                        )
                        AnimatedVisibility(
                            visible = expanded,
                            enter = expandVertically(expandFrom = androidx.compose.ui.Alignment.Top) + fadeIn(),
                            exit = shrinkVertically(shrinkTowards = androidx.compose.ui.Alignment.Top) + fadeOut()
                        ) {
                            Column {
                                subSessions.forEach { sub ->
                                    val subState = agentStates[sub.id]
                                    Row(modifier = Modifier.padding(start = Spacing.lg)) {
                                        ChatSessionRow(
                                            session = sub,
                                            selected = !selectionMode && currentExternalSessionId == null && sub.id == currentSessionId,
                                            isExecuting = subState is AgentUIState.Loading ||
                                                subState is AgentUIState.Streaming,
                                            awaitingPermission = sub.id in awaitingPermissionSessionIds,
                                            pinned = false,
                                            selectionMode = selectionMode,
                                            checked = sub.id in selectedSessionIds,
                                            onCheckedChange = { onToggleSelectSession(sub) },
                                            onClick = {
                                                if (selectionMode) {
                                                    onToggleSelectSession(sub)
                                                } else {
                                                    onSelect(sub)
                                                }
                                            },
                                            onLongClick = {
                                                if (selectionMode) {
                                                    onToggleSelectSession(sub)
                                                } else {
                                                    onLongClick(sub)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

private fun workspaceHeaderKey(ref: WorkspaceRef): String = "workspace:${ref.stableKey}"

internal fun LazyListLayoutInfo.hasCollapsedWorkspaceLayout(headerKey: String, collapsedItemCount: Int): Boolean =
    totalItemsCount == collapsedItemCount && visibleItemsInfo.any { it.key == headerKey }

private class WorkspaceLongPressDragGestureDetector(
    private val beforeDrag: () -> Boolean,
    private val layoutReady: () -> Boolean
) : DragGestureDetector {
    override suspend fun PointerInputScope.detect(
        onDragStart: (Offset) -> Unit,
        onDragEnd: () -> Unit,
        onDragCancel: () -> Unit,
        onDrag: (change: PointerInputChange, dragAmount: Offset) -> Unit
    ) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val pressed = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            if (!beforeDrag()) return@awaitEachGesture
            // 拖拽库会抓取组头的起始坐标，必须等收起后的 LazyColumn 布局生效后才交出手势。
            var started = layoutReady()
            if (started) onDragStart(pressed.position)
            val finished = try {
                drag(pressed.id) { change ->
                    if (started) {
                        onDrag(change, change.positionChange())
                    } else if (layoutReady()) {
                        onDragStart(change.position)
                        started = true
                    }
                    change.consume()
                }
            } catch (e: CancellationException) {
                if (started) onDragCancel()
                throw e
            }
            if (finished) currentEvent.changes.forEach { if (it.changedToUp()) it.consume() }
            if (started) {
                if (finished) onDragEnd() else onDragCancel()
            }
        }
    }
}

@Composable
private fun WorkspaceSessionGroupHeader(
    group: WorkspaceSessionGroup,
    displayName: String,
    isCurrent: Boolean,
    expanded: Boolean,
    modifier: Modifier,
    dragModifier: Modifier,
    onToggle: () -> Unit,
    onNewSession: () -> Unit,
    onMore: () -> Unit
) {
    val nameColor = when {
        !group.available -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        isCurrent -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = modifier.fillMaxWidth().padding(end = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable(interactionSource = null, indication = null, onClick = onToggle)
                .then(dragModifier)
                .padding(start = Spacing.xs, top = Spacing.md, bottom = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExpandableChevronIcon(
                expanded = expanded,
                style = ChevronRotationStyle.RIGHT_DOWN,
                size = 16.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(Spacing.xs))
            Icon(
                FeatherIcons.Folder,
                contentDescription = null,
                tint = nameColor,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = displayName,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                color = nameColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onNewSession, enabled = group.available, modifier = Modifier.size(32.dp)) {
            Icon(
                FeatherIcons.Plus,
                contentDescription = stringResource(R.string.chat_new_session),
                modifier = Modifier.size(16.dp)
            )
        }
        IconButton(onClick = onMore, modifier = Modifier.size(32.dp)) {
            Icon(
                FeatherIcons.MoreHorizontal,
                contentDescription = stringResource(R.string.common_more),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/**
 * 插件注册的外部会话源分组头：布局与 [WorkspaceSessionGroupHeader] 对齐（左侧展开箭头、
 * 18dp 图标、组名与右侧操作区），但用会话气泡图标区分它不是工作区目录。
 */
@Composable
private fun ExternalSessionGroupHeader(
    text: String,
    count: Int,
    expanded: Boolean,
    loading: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(interactionSource = null, indication = null, onClick = onClick)
            .padding(end = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(start = Spacing.xs, top = Spacing.md, bottom = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExpandableChevronIcon(
                expanded = expanded,
                style = ChevronRotationStyle.RIGHT_DOWN,
                size = 16.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(Spacing.xs))
            Icon(
                FeatherIcons.MessageSquare,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Box(
            modifier = Modifier.size(32.dp),
            contentAlignment = Alignment.Center
        ) {
            if (loading) {
                DrawerProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.5.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            } else {
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
        }
    }
}

/** 可点击折叠的分组头：标题 + 数量/加载转圈 + 展开箭头。 */
@Composable
private fun CollapsibleSessionGroupHeader(
    text: String,
    count: Int,
    expanded: Boolean,
    onClick: () -> Unit,
    loading: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = Spacing.md, end = Spacing.lg, top = Spacing.lg, bottom = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
            fontWeight = FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        if (loading) {
            DrawerProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.5.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
        } else {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
        }
        Spacer(Modifier.width(Spacing.xs))
        Icon(
            imageVector = if (expanded) FeatherIcons.ChevronDown else FeatherIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp)
        )
    }
}

/** 复用设置页的胶囊搜索框，非空时带清除按钮。 */
@Composable
private fun ChatSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    ModelSearchField(
        query = query,
        onQueryChange = onQueryChange,
        placeholder = stringResource(R.string.chat_search_hint),
        iconKey = "drawer.search",
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)
            .compositeOver(MaterialTheme.semanticColors.cardSurface),
        placeholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
        trailing = if (query.isEmpty()) null else {
            {
                IconButton(onClick = onClear, modifier = Modifier.size(24.dp)) {
                    ThemeIcon(
                        key = "drawer.clearSearch",
                        imageVector = FeatherIcons.X,
                        contentDescription = stringResource(R.string.chat_search_clear),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    )
}

/** 搜索结果区：加载中 / 无结果 / 命中列表三态。 */
@Composable
private fun ChatSearchResults(
    state: ChatSearchState,
    onOpenHit: (ChatSearchHit) -> Unit
) {
    when {
        state.hits.isEmpty() && state.loading -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                DrawerProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        state.hits.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.chat_search_no_result),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.md)
                )
            }
        }
        else -> {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(state.hits, key = { it.messageId }) { hit ->
                    ChatSearchResultRow(
                        hit = hit,
                        query = state.query,
                        onClick = { onOpenHit(hit) }
                    )
                    SettingsDivider()
                }
            }
        }
    }
}

/** 单条搜索结果行：会话标题 + 命中片段（关键词高亮），点击跳转并定位。 */
@Composable
private fun ChatSearchResultRow(
    hit: ChatSearchHit,
    query: String,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
    ) {
        Text(
            text = hit.sessionTitle,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = highlightSnippet(
                snippet = hit.snippet,
                query = query,
                highlight = SpanStyle(
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** 把片段中所有命中词标为高亮样式。 */
private fun highlightSnippet(snippet: String, query: String, highlight: SpanStyle): AnnotatedString =
    buildAnnotatedString {
        append(snippet)
        if (query.isBlank()) return@buildAnnotatedString
        var start = 0
        while (true) {
            val index = snippet.indexOf(query, start, ignoreCase = true)
            if (index < 0) break
            addStyle(highlight, index, index + query.length)
            start = index + query.length
        }
    }

/** 会话行尾的子代理展开开关：显示数量与箭头，自己消费点击，不触发整行选中。 */
@Composable
private fun SubAgentExpandToggle(
    expanded: Boolean,
    count: Int,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(Radius.pill))
            .clickable(onClick = onToggle)
            .padding(horizontal = Spacing.sm, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        ExpandableChevronIcon(
            expanded = expanded,
            style = ChevronRotationStyle.RIGHT_DOWN,
            contentDescription = stringResource(
                if (expanded) R.string.drawer_collapse_subagents else R.string.drawer_expand_subagents
            ),
            size = 16.dp,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * Tab1：当前工作区的文件树。从工作区根就地展开，缩进表示层级；
 * 每行共享同一横向滚动，路径过深时左右滑动查看完整名称，不再截断成省略号。
 * 顶部标题为当前工作区名，右侧「+」添加设备上的文件夹、「⟳」重读全部目录。
 * 新建文件/文件夹、上传与移除本机文件夹均通过长按目录（含根）行的菜单发起。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionActionSheet(
    session: ChatSession,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onBatchSelect: () -> Unit,
    onDelete: () -> Unit,
    pluginEntries: List<PluginUiEntry>,
    pluginLanguageTag: String,
    onPluginEntry: (PluginUiEntry) -> Unit,
    onDismiss: () -> Unit,
    isExternal: Boolean = false
) {
    val sheetState = rememberModalBottomSheetState()
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = session.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.md)
            )
            SheetActionRow(
                icon = Icons.Outlined.PushPin,
                label = stringResource(if (session.isPinned) R.string.chat_unpin_session else R.string.chat_pin_session),
                tint = MaterialTheme.colorScheme.onSurface,
                onClick = {
                    onDismiss()
                    onTogglePin()
                }
            )
            SheetActionRow(
                icon = FeatherIcons.Edit2,
                label = stringResource(R.string.common_rename),
                tint = MaterialTheme.colorScheme.onSurface,
                onClick = {
                    onDismiss()
                    onRename()
                }
            )
            if (!isExternal) {
                SheetActionRow(
                    icon = FeatherIcons.Download,
                    label = stringResource(R.string.chat_export_session),
                    tint = MaterialTheme.colorScheme.onSurface,
                    onClick = {
                        onDismiss()
                        onExport()
                    }
                )
                SheetActionRow(
                    icon = FeatherIcons.CheckSquare,
                    label = stringResource(R.string.chat_batch_select),
                    tint = MaterialTheme.colorScheme.onSurface,
                    onClick = {
                        onDismiss()
                        onBatchSelect()
                    }
                )
            }
            if (pluginEntries.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.settings_plugins),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                )
                pluginEntries.forEach { entry ->
                    SheetActionRow(
                        icon = pluginPageIcon(entry.icon),
                        label = entry.title.resolve(pluginLanguageTag),
                        tint = MaterialTheme.colorScheme.onSurface,
                        onClick = {
                            onDismiss()
                            onPluginEntry(entry)
                        }
                    )
                }
            }
            SheetActionRow(
                icon = FeatherIcons.Trash2,
                label = stringResource(R.string.common_delete),
                tint = MaterialTheme.colorScheme.error,
                onClick = {
                    onDismiss()
                    onDelete()
                }
            )
        }
    }
}

@Composable
internal fun SheetActionRow(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit
) {
    Surface(onClick = onClick, color = Color.Transparent) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = tint
            )
            Spacer(Modifier.width(Spacing.lg))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = tint
            )
        }
    }
}

/** 侧边栏会话分组：同一时间组（今天 / 昨天 / 7天内 / 30天内 / 月份）内的会话，按最后回复时间降序。 */
internal data class SessionGroup(
    val groupKey: String,
    val sessions: List<ChatSession>
)

/**
 * 按最后回复时间（updatedAt）降序的会话列表分组：今天 / 昨天 / 7天内 / 30天内 / 更早按月。
 */
internal fun buildSessionGroups(sessions: List<ChatSession>, now: Long): List<SessionGroup> {
    val groups = mutableListOf<SessionGroup>()
    for (session in sessions) {
        val groupKey = sessionGroupKey(session.updatedAt, now)
        val lastIndex = groups.lastIndex
        if (lastIndex >= 0 && groups[lastIndex].groupKey == groupKey) {
            groups[lastIndex] = groups[lastIndex].copy(sessions = groups[lastIndex].sessions + session)
        } else {
            groups += SessionGroup(groupKey, listOf(session))
        }
    }
    return groups
}

/** 返回会话所属分组 key；月份分组为 ISO 年月（如 2026-05），其余为固定字面量。 */
internal fun sessionGroupKey(updatedAt: Long, now: Long): String {
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(updatedAt).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(day, today)
    return when {
        days <= 0L -> "today"
        days == 1L -> "yesterday"
        days <= 7L -> "7d"
        days <= 30L -> "30d"
        else -> YearMonth.from(day).toString()
    }
}

@Composable
private fun sessionGroupLabel(groupKey: String, anchorSession: ChatSession): String = when (groupKey) {
    "pinned" -> stringResource(R.string.session_group_pinned)
    "today" -> stringResource(R.string.session_group_today)
    "yesterday" -> stringResource(R.string.session_group_yesterday)
    "7d" -> stringResource(R.string.session_group_last_7_days)
    "30d" -> stringResource(R.string.session_group_last_30_days)
    else -> SimpleDateFormat(
        stringResource(R.string.session_group_month_format),
        Locale.getDefault()
    ).format(Date(anchorSession.updatedAt))
}

/** 云端会话的 ISO 时间转成本地排序用的毫秒；解析失败按 0 处理，不让异常影响列表。 */
private fun parseCloudTimestamp(raw: String): Long =
    runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)

/**
 * 容器切换条：本地容器与每个云端容器各一枚，决定下面列表看哪一份会话。
 * 云端容器来自最近一次刷新，未刷新时只显示本地一档。
 */
@Composable
private fun ContainerSwitcher(
    containers: List<CloudContainer>,
    selectedProfileId: String?,
    onSelect: (String?, String) -> Unit,
    onRefresh: () -> Unit = {},
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Spacing.xs),
        shape = RoundedCornerShape(Radius.mdLarge),
        color = MaterialTheme.semanticColors.cardSurface,
        shadowElevation = 0.dp
    ) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ContainerChip(
            text = stringResource(R.string.cloud_drawer_local),
            selected = selectedProfileId == null,
            onClick = { onSelect(null, "") }
        )
        // 两个容器都可能叫“我的云端容器”：重名时补一小段 id，避免点错。
        val nameCounts = containers.groupingBy { it.profile.name.ifBlank { it.profile.id } }.eachCount()
        containers.forEach { container ->
            val name = container.profile.name.ifBlank { container.profile.id }
            val label = if ((nameCounts[name] ?: 0) > 1) "$name · ${container.profile.id.take(4)}" else name
            ContainerChip(
                text = label,
                selected = selectedProfileId == container.profile.id,
                onClick = { onSelect(container.profile.id, name) }
            )
        }
        // 容器列表是拉取来的，网络或部署状态变化后需要手动重拉一次，入口就在这一行。
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onRefresh),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = FeatherIcons.RefreshCw,
                contentDescription = stringResource(R.string.cloud_container_refresh),
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    }
}

@Composable
private fun ContainerChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = Spacing.xs)
    ) {
        Text(text = text, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1)
    }
}

/** 云端会话拉取失败时的占位：把原因写出来并提供重试，避免列表空着看不出是失败还是真没有会话。 */
@Composable
private fun CloudSessionsErrorRow(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.md, vertical = Spacing.sm)
    ) {
        Text(
            text = stringResource(R.string.cloud_sessions_load_failed, message),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        Text(
            text = stringResource(R.string.cloud_sessions_retry),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clickable(onClick = onRetry)
                .padding(top = Spacing.xs)
        )
    }
}
