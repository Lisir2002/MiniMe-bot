package com.mini.bot.feature.workspace.presentation.component

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.mini.bot.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import com.mini.bot.core.ui.AppTextField
import com.mini.bot.core.ui.dialogTextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mini.bot.core.theme.Radius
import com.mini.bot.core.theme.Spacing
import com.mini.bot.feature.workspace.domain.model.Workspace
import com.mini.bot.feature.workspace.domain.model.WorkspaceType
import com.mini.bot.feature.workspace.presentation.WorkspaceViewModel
import com.mini.bot.feature.cloud.data.CloudWorkspace
import compose.icons.FeatherIcons
import compose.icons.feathericons.Edit2
import compose.icons.feathericons.Folder
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Trash2
import androidx.compose.ui.res.stringResource
import android.widget.Toast
import com.mini.bot.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceChip(
    viewModel: WorkspaceViewModel,
    hasRunningSessions: () -> Boolean = { false },
    onSwitchConfirmed: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val current by viewModel.current.collectAsStateWithLifecycle()
    var showSheet by remember { mutableStateOf(false) }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(Radius.pill))
            .background(MaterialTheme.colorScheme.primaryContainer)
            .clickable { showSheet = true }
            .padding(horizontal = Spacing.md, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            FeatherIcons.Folder,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(Spacing.xs))
        Text(
            text = current?.name ?: stringResource(R.string.workspace_select),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Icon(
            FeatherIcons.MoreHorizontal,
            contentDescription = stringResource(R.string.workspace_switch),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp)
        )
    }

    WorkspaceSelectionHost(
        visible = showSheet,
        onDismiss = { showSheet = false },
        viewModel = viewModel,
        hasRunningSessions = hasRunningSessions,
        onSwitchConfirmed = onSwitchConfirmed
    )
}

/**
 * 顶栏的工作区选择图标按钮：点击弹出选择/新建/删除面板。
 */
@Composable
fun WorkspaceIconButton(
    viewModel: WorkspaceViewModel,
    hasRunningSessions: () -> Boolean = { false },
    onSwitchConfirmed: () -> Unit = {},
    modifier: Modifier = Modifier,
    iconSize: Dp = 24.dp
) {
    var showSheet by remember { mutableStateOf(false) }

    IconButton(
        onClick = { showSheet = true },
        modifier = modifier
    ) {
        Icon(
            FeatherIcons.Folder,
            contentDescription = stringResource(R.string.workspace_open),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(iconSize)
        )
    }

    // 远程工作区路径/默认工作区创建失败提示：消费后清除，避免重复弹 Toast
    val initError by viewModel.initError.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(initError) {
        if (initError != null) {
            Toast.makeText(context, initError, Toast.LENGTH_LONG).show()
            viewModel.consumeInitError()
        }
    }

    WorkspaceSelectionHost(
        visible = showSheet,
        onDismiss = { showSheet = false },
        viewModel = viewModel,
        hasRunningSessions = hasRunningSessions,
        onSwitchConfirmed = onSwitchConfirmed
    )
}

/**
 * 底部工作区弹窗的通用条目：本地与云端各映射一份，弹窗只负责展示，不感知数据来源。
 * 这样云端工作区沿用同一套底部弹窗样式，不用再单独维护一套选择界面。
 */
data class WorkspaceSheetItem(
    val id: String,
    val name: String,
    val subtitle: String,
    val selected: Boolean,
    val deletable: Boolean,
    val external: Boolean = false,
    val unavailable: Boolean = false,
    val unavailableHint: String? = null,
    val badge: String? = null,
    val renamable: Boolean = false,
)

/**
 * 云端工作区面板的宿主：数据来自控制面，样式复用本地 [WorkspaceSheet] 底部弹窗。
 */
@Composable
fun CloudWorkspaceSelectionHost(
    visible: Boolean,
    workspaces: List<CloudWorkspace>,
    selectedId: String?,
    onDismiss: () -> Unit,
    onSelect: (CloudWorkspace) -> Unit,
    onCreate: (String) -> Unit,
    onRename: (CloudWorkspace, String) -> Unit,
    onDelete: (CloudWorkspace) -> Unit,
) {
    var renameTarget by remember { mutableStateOf<CloudWorkspace?>(null) }

    if (visible) {
        WorkspaceSheet(
            items = workspaces.map { workspace ->
                WorkspaceSheetItem(
                    id = workspace.id,
                    name = workspace.name,
                    subtitle = workspace.rootPath.ifBlank { workspace.name },
                    selected = workspace.id == selectedId,
                    // 默认工作区不允许删：新会话要靠它兜底，删掉服务端也会拒绝。
                    deletable = !workspace.isDefault && workspaces.size > 1,
                    badge = if (workspace.isDefault) stringResource(R.string.workspace_default_badge) else null,
                    renamable = !workspace.isDefault,
                )
            },
            isLocalMode = false,
            createLabel = stringResource(R.string.workspace_new_workspace),
            emptyHint = stringResource(R.string.workspace_empty_hint, stringResource(R.string.workspace_new_workspace)),
            onSelect = { item -> workspaces.firstOrNull { it.id == item.id }?.let(onSelect) },
            onCreate = onCreate,
            onDelete = { item ->
                // 删除确认后立刻收起面板，让请求结果和 Toast 不被弹层挡住。
                workspaces.firstOrNull { it.id == item.id }?.let(onDelete)
                onDismiss()
            },
            onRename = { item ->
                workspaces.firstOrNull { it.id == item.id }?.let { renameTarget = it }
            },
            onDismiss = onDismiss,
        )
    }

    renameTarget?.let { workspace ->
        var text by remember(workspace.id) { mutableStateOf(workspace.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.workspace_rename_title)) },
            text = {
                AppTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    colors = dialogTextFieldColors(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val name = text.trim()
                    if (name.isNotEmpty()) {
                        onRename(workspace, name)
                        renameTarget = null
                    }
                }) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

/**
 * 云端容器下的工作区入口：图标与本地一致，点开同样是底部弹窗。
 */
@Composable
fun CloudWorkspaceIconButton(
    workspaces: List<CloudWorkspace>,
    selectedId: String?,
    onSelect: (CloudWorkspace) -> Unit,
    onCreate: (String) -> Unit,
    onRename: (CloudWorkspace, String) -> Unit,
    onDelete: (CloudWorkspace) -> Unit,
    modifier: Modifier = Modifier,
    iconSize: Dp = 24.dp,
    enabled: Boolean = true,
) {
    var showSheet by remember { mutableStateOf(false) }
    IconButton(
        onClick = { if (enabled) showSheet = true },
        enabled = enabled,
        modifier = modifier,
    ) {
        Icon(
            FeatherIcons.Folder,
            contentDescription = stringResource(R.string.workspace_open),
            tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
            modifier = Modifier.size(iconSize),
        )
    }
    CloudWorkspaceSelectionHost(
        visible = showSheet,
        workspaces = workspaces,
        selectedId = selectedId,
        onDismiss = { showSheet = false },
        onSelect = {
            onSelect(it)
            showSheet = false
        },
        onCreate = { name ->
            onCreate(name)
            // 创建流程会同步选中新工作区并打开空白会话，弹层不必停在旧列表上。
            showSheet = false
        },
        onRename = onRename,
        onDelete = onDelete,
    )
}

/**
 * 工作区选择面板 + 切换确认弹窗的公共宿主：Chip 与 IconButton 两个入口共用，
 * 有会话运行时切换需先确认（确认回调由调用方执行停止逻辑）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceSelectionHost(
    visible: Boolean,
    onDismiss: () -> Unit,
    viewModel: WorkspaceViewModel,
    hasRunningSessions: () -> Boolean,
    onSwitchConfirmed: () -> Unit
) {
    val workspaces by viewModel.workspaces.collectAsStateWithLifecycle()
    val current by viewModel.current.collectAsStateWithLifecycle()
    val isLocalMode by viewModel.isLocalMode.collectAsStateWithLifecycle()
    val addError by viewModel.addError.collectAsStateWithLifecycle()
    val externalWarningDismissed by viewModel.externalWarningDismissed.collectAsStateWithLifecycle()
    val deleteExternalWorkspaceSessions by viewModel.deleteExternalWorkspaceSessions.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var pendingWorkspaceSelect by remember { mutableStateOf<Workspace?>(null) }
    var showExternalWarning by remember { mutableStateOf(false) }
    var dontShowExternalWarningAgain by remember { mutableStateOf(false) }

    fun select(ws: Workspace) {
        if (hasRunningSessions()) {
            pendingWorkspaceSelect = ws
        } else {
            onSwitchConfirmed()
            viewModel.selectWorkspace(ws.ref)
            onDismiss()
        }
    }

    // 添加外部本地工作区失败提示：消费后清除，避免重复弹 Toast
    LaunchedEffect(addError) {
        if (addError != null) {
            Toast.makeText(context, addError, Toast.LENGTH_LONG).show()
            viewModel.consumeAddError()
        }
    }

    // 系统目录选择器：选设备上的目录注册为外部本地工作区
    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            viewModel.addExternalWorkspace(uri) { created ->
                if (created != null) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.workspace_external_added, created.name),
                        Toast.LENGTH_LONG
                    ).show()
                    onDismiss()
                    select(created)
                }
            }
        }
    }

    LaunchedEffect(visible) {
        if (visible) viewModel.refreshAvailability()
    }

    if (visible) {
        WorkspaceSheet(
            items = workspaces.map { ws ->
                WorkspaceSheetItem(
                    id = ws.ref.stableKey,
                    name = ws.name,
                    subtitle = when (ws.type) {
                        WorkspaceType.INTERNAL -> "projects/${ws.name}"
                        WorkspaceType.EXTERNAL_LOCAL, WorkspaceType.REMOTE -> ws.path
                    },
                    selected = ws.ref == current?.ref,
                    deletable = ws.canDelete && workspaces.size > 1,
                    external = ws.type == WorkspaceType.EXTERNAL_LOCAL,
                    unavailable = !ws.available,
                    unavailableHint = if (ws.type == WorkspaceType.EXTERNAL_LOCAL && !ws.available) {
                        stringResource(R.string.workspace_external_unavailable_hint)
                    } else null,
                )
            },
            isLocalMode = isLocalMode,
            createLabel = stringResource(
                if (isLocalMode) R.string.workspace_new_internal else R.string.workspace_new_workspace
            ),
            emptyHint = stringResource(
                R.string.workspace_empty_hint,
                stringResource(if (isLocalMode) R.string.workspace_new_internal else R.string.workspace_new_workspace)
            ),
            onAddExternal = {
                if (externalWarningDismissed) folderLauncher.launch(null)
                else showExternalWarning = true
            },
            onSelect = { item ->
                workspaces.firstOrNull { it.ref.stableKey == item.id }?.let(::select)
            },
            onCreate = { name ->
                viewModel.createWorkspace(name) { created ->
                    if (created != null) select(created)
                }
            },
            onDelete = { item ->
                workspaces.firstOrNull { it.ref.stableKey == item.id }?.let { viewModel.deleteWorkspace(it.ref) }
            },
            onStopCurrentSessions = onSwitchConfirmed,
            deleteExternalWorkspaceSessions = deleteExternalWorkspaceSessions,
            onDismiss = onDismiss
        )
    }

    if (showExternalWarning) {
        AlertDialog(
            onDismissRequest = { showExternalWarning = false },
            title = { Text(stringResource(R.string.workspace_external_warning_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.workspace_external_warning_message))
                    Spacer(Modifier.height(Spacing.sm))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { dontShowExternalWarningAgain = !dontShowExternalWarningAgain },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = dontShowExternalWarningAgain,
                            onCheckedChange = { dontShowExternalWarningAgain = it }
                        )
                        Spacer(Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.workspace_external_warning_dont_show_again))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (dontShowExternalWarningAgain) viewModel.setExternalWarningDismissed(true)
                    showExternalWarning = false
                    folderLauncher.launch(null)
                }) { Text(stringResource(R.string.workspace_external_warning_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { showExternalWarning = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    pendingWorkspaceSelect?.let { ws ->
        AlertDialog(
            onDismissRequest = { pendingWorkspaceSelect = null },
            title = { Text(stringResource(R.string.workspace_switch)) },
            text = { Text(stringResource(R.string.workspace_switch_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    onSwitchConfirmed()
                    viewModel.selectWorkspace(ws.ref)
                    pendingWorkspaceSelect = null
                    onDismiss()
                }) { Text(stringResource(R.string.workspace_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingWorkspaceSelect = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceSheet(
    items: List<WorkspaceSheetItem>,
    isLocalMode: Boolean,
    createLabel: String,
    emptyHint: String,
    onAddExternal: (() -> Unit)? = null,
    onSelect: (WorkspaceSheetItem) -> Unit,
    onCreate: (String) -> Unit,
    onDelete: (WorkspaceSheetItem) -> Unit,
    onRename: ((WorkspaceSheetItem) -> Unit)? = null,
    onStopCurrentSessions: () -> Unit = {},
    deleteExternalWorkspaceSessions: Boolean = false,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    var showCreateDialog by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<WorkspaceSheetItem?>(null) }
    val createWorkspaceLabel = createLabel

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.common_workspace),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (isLocalMode && onAddExternal != null) {
                    TextButton(onClick = onAddExternal) {
                        Icon(FeatherIcons.HardDrive, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.workspace_add_external))
                    }
                }
                TextButton(onClick = { showCreateDialog = true }) {
                    Icon(FeatherIcons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Spacing.xs))
                    Text(createWorkspaceLabel)
                }
            }

            if (items.isEmpty()) {
                Text(
                    emptyHint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Spacing.md)
                )
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    items(items, key = { it.id }) { item ->
                        WorkspaceRow(
                            item = item,
                            onClick = { onSelect(item) },
                            onDelete = { pendingDelete = item },
                            onRename = onRename?.let { rename -> { rename(item) } },
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateWorkspaceDialog(
            title = createWorkspaceLabel,
            existingNames = items.map { it.name },
            onConfirm = {
                onCreate(it)
                showCreateDialog = false
            },
            onDismiss = { showCreateDialog = false }
        )
    }

    pendingDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.workspace_delete)) },
            text = {
                Text(
                    if (item.external) {
                        stringResource(
                            if (deleteExternalWorkspaceSessions) R.string.workspace_external_remove_confirm_sessions
                            else R.string.workspace_external_remove_confirm,
                            item.name
                        )
                    } else {
                        stringResource(R.string.workspace_delete_confirm, item.name)
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (item.selected) onStopCurrentSessions()
                    onDelete(item)
                    pendingDelete = null
                }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

@Composable
private fun WorkspaceRow(
    item: WorkspaceSheetItem,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    onRename: (() -> Unit)? = null
) {
    val disabled = item.unavailable
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.sm))
            .clickable(enabled = !disabled, onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (item.external) FeatherIcons.HardDrive else FeatherIcons.Folder,
            contentDescription = null,
            tint = if (item.selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.bodyLarge,
                color = when {
                    disabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    item.selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                },
                fontWeight = if (item.selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = item.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    disabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    item.selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            item.badge?.let { badge ->
                Text(
                    text = badge,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (disabled) {
                Text(
                    text = item.unavailableHint ?: stringResource(R.string.workspace_external_unavailable_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (onRename != null && item.renamable) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(Radius.sm))
                    .clickable(onClick = onRename),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    FeatherIcons.Edit2,
                    contentDescription = stringResource(R.string.workspace_rename_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        if (item.deletable) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(Radius.sm))
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    FeatherIcons.Trash2,
                    contentDescription = stringResource(R.string.common_delete),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun CreateWorkspaceDialog(
    title: String,
    existingNames: List<String>,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    val trimmed = name.trim()
    val duplicate = existingNames.any { it.equals(trimmed, ignoreCase = true) }
    val canConfirm = trimmed.isNotEmpty() && !duplicate

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                AppTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = stringResource(R.string.common_name),
                    placeholder = stringResource(R.string.workspace_name_hint),
                    isError = duplicate,
                    colors = dialogTextFieldColors()
                )
                if (duplicate) {
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        stringResource(R.string.workspace_name_exists),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = canConfirm, onClick = { onConfirm(trimmed) }) { Text(stringResource(R.string.common_create)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}
