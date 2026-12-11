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
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.widget.Toast
import com.mini.bot.R
import com.mini.bot.core.theme.Radius
import com.mini.bot.core.theme.Spacing
import com.mini.bot.core.ui.AdaptiveModalBottomSheet
import com.mini.bot.core.ui.AppTextField
import com.mini.bot.core.ui.dialogTextFieldColors
import com.mini.bot.feature.workspace.domain.model.Workspace
import com.mini.bot.feature.workspace.domain.model.WorkspaceRef
import com.mini.bot.feature.workspace.domain.model.WorkspaceType
import com.mini.bot.feature.workspace.presentation.WorkspaceViewModel
import com.mini.bot.feature.cloud.data.CloudWorkspace
import compose.icons.FeatherIcons
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Edit2
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Globe
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Trash2

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceChip(
    viewModel: WorkspaceViewModel,
    hasRunningSessions: () -> Boolean = { false },
    isWorkspaceBusy: (Workspace) -> Boolean = { false },
    onSwitchConfirmed: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val current by viewModel.current.collectAsStateWithLifecycle()
    val sidebarPreferences by viewModel.sidebarPreferences.collectAsStateWithLifecycle()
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
            text = current?.let { it.displayNameFor(sidebarPreferences.alias(it.ref)) }
                ?: stringResource(R.string.workspace_select),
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
        isWorkspaceBusy = isWorkspaceBusy,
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
    isWorkspaceBusy: (Workspace) -> Boolean = { false },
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
        isWorkspaceBusy = isWorkspaceBusy,
        onSwitchConfirmed = onSwitchConfirmed
    )
}

sealed interface WorkspaceSidebarDialog {
    data object Add : WorkspaceSidebarDialog
    data class More(val ref: WorkspaceRef) : WorkspaceSidebarDialog
    data class Rename(val ref: WorkspaceRef) : WorkspaceSidebarDialog
    data class Delete(val ref: WorkspaceRef) : WorkspaceSidebarDialog
}

/**
 * 侧边栏工作区管理弹窗宿主：Add / More / Rename / Delete 都由这里承接。
 *
 * 调用方应在页面顶层常驻组合本函数，只通过可空的 [dialog] 控制显示。
 * 外部目录选择器的 launcher 不能随 Add 弹窗的显示状态一起被移除；选择系统目录期间
 * 会临时隐藏 Add 弹窗，回调返回后由调用方统一处理新增工作区。
 *
 * More 中点击重命名/删除时通过 [onDialogChange] 切到对应弹窗，由调用方更新 [dialog]。
 */
@Composable
fun WorkspaceSidebarDialogHost(
    dialog: WorkspaceSidebarDialog?,
    viewModel: WorkspaceViewModel,
    isWorkspaceBusy: (Workspace) -> Boolean,
    onWorkspaceAdded: (Workspace) -> Unit,
    onDialogChange: (WorkspaceSidebarDialog) -> Unit,
    onDismiss: () -> Unit
) {
    val workspaces by viewModel.workspaces.collectAsStateWithLifecycle()
    val isLocalMode by viewModel.isLocalMode.collectAsStateWithLifecycle()
    val sidebarPreferences by viewModel.sidebarPreferences.collectAsStateWithLifecycle()
    val deleteExternalWorkspaceSessions by viewModel.deleteExternalWorkspaceSessions.collectAsStateWithLifecycle()
    val displayName: (Workspace) -> String = { ws ->
        ws.displayNameFor(sidebarPreferences.alias(ws.ref))
    }
    val startAddExternal = rememberExternalWorkspaceAdd(
        viewModel = viewModel,
        active = dialog is WorkspaceSidebarDialog.Add && isLocalMode,
        onAdded = { created ->
            onWorkspaceAdded(created)
            onDismiss()
        }
    )
    val existingNames = workspaces.flatMap { ws -> listOf(ws.name, displayName(ws)) }
    val createWorkspace: (String, (Boolean) -> Unit) -> Unit = { name, onResult ->
        viewModel.createWorkspace(name) { created ->
            if (created != null) onWorkspaceAdded(created)
            onResult(created != null)
        }
    }

    LaunchedEffect(dialog) {
        if (dialog != null) viewModel.refreshAvailability()
    }

    when (val currentDialog = dialog) {
        null -> Unit
        WorkspaceSidebarDialog.Add -> {
            if (!startAddExternal.prompting.value) {
                WorkspaceAddSheet(
                    isLocalMode = isLocalMode,
                    createTitle = stringResource(
                        if (isLocalMode) R.string.workspace_new_internal else R.string.workspace_new_workspace
                    ),
                    existingNames = existingNames,
                    onCreate = createWorkspace,
                    onAddExternal = startAddExternal.start,
                    onDismiss = onDismiss
                )
            }
        }
        is WorkspaceSidebarDialog.More -> {
            val workspace = workspaces.firstOrNull { it.ref == currentDialog.ref }
            if (workspace != null) {
                WorkspaceMoreSheet(
                    displayName = displayName(workspace),
                    canDelete = workspace.canDelete && workspaces.size > 1,
                    onRename = { onDialogChange(WorkspaceSidebarDialog.Rename(workspace.ref)) },
                    onDelete = { onDialogChange(WorkspaceSidebarDialog.Delete(workspace.ref)) },
                    onDismiss = onDismiss
                )
            } else {
                LaunchedEffect(currentDialog.ref) { onDismiss() }
            }
        }
        is WorkspaceSidebarDialog.Rename -> {
            val workspace = workspaces.firstOrNull { it.ref == currentDialog.ref }
            if (workspace != null) {
                RenameWorkspaceDialog(
                    workspace = workspace,
                    workspaces = workspaces,
                    viewModel = viewModel,
                    onDismiss = onDismiss
                )
            } else {
                LaunchedEffect(currentDialog.ref) { onDismiss() }
            }
        }
        is WorkspaceSidebarDialog.Delete -> {
            val workspace = workspaces.firstOrNull { it.ref == currentDialog.ref }
            if (workspace != null && workspace.canDelete && workspaces.size > 1) {
                WorkspaceDeleteConfirmDialog(
                    workspace = workspace,
                    displayName = displayName(workspace),
                    deleteExternalWorkspaceSessions = deleteExternalWorkspaceSessions,
                    isWorkspaceBusy = isWorkspaceBusy,
                    onConfirm = { viewModel.deleteWorkspace(it.ref) },
                    onDismiss = onDismiss
                )
            } else {
                LaunchedEffect(currentDialog.ref) { onDismiss() }
            }
        }
    }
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
    /** 已开启对外发布时的外网地址，非空即代表该条目可分享。 */
    val publishUrl: String? = null,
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
    onPublish: ((CloudWorkspace, Int?, (Boolean, String?, String?) -> Unit) -> Unit)? = null,
) {
    var renameTarget by remember { mutableStateOf<CloudWorkspace?>(null) }
    var publishTarget by remember { mutableStateOf<CloudWorkspace?>(null) }

    if (visible) {
        CloudWorkspaceSheet(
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
                    publishUrl = workspace.publicUrl?.takeIf { workspace.publishEnabled },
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
            onPublish = onPublish?.let { publish ->
                { item -> workspaces.firstOrNull { it.id == item.id }?.let { publishTarget = it } }
            },
            onDismiss = onDismiss,
        )
    }

    val publishHandler = onPublish
    publishTarget?.let { workspace ->
        if (publishHandler != null) {
            CloudPublishDialog(
                workspace = workspace,
                onPublish = publishHandler,
                onDismiss = { publishTarget = null },
            )
        }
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
    onPublish: ((CloudWorkspace, Int?, (Boolean, String?, String?) -> Unit) -> Unit)? = null,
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
        onPublish = onPublish,
    )
}

/**
 * 工作区选择面板 + 切换确认弹窗的公共宿主：Chip 与 IconButton 两个入口共用，
 * 有会话运行时切换需先确认（确认回调由调用方执行停止逻辑）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CloudWorkspaceSheet(
    items: List<WorkspaceSheetItem>,
    isLocalMode: Boolean,
    createLabel: String,
    emptyHint: String,
    onSelect: (WorkspaceSheetItem) -> Unit,
    onCreate: (String) -> Unit,
    onDelete: (WorkspaceSheetItem) -> Unit,
    onRename: ((WorkspaceSheetItem) -> Unit)? = null,
    onPublish: ((WorkspaceSheetItem) -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    var showCreateDialog by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<WorkspaceSheetItem?>(null) }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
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
                TextButton(onClick = { showCreateDialog = true }) {
                    Icon(FeatherIcons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Spacing.xs))
                    Text(createLabel)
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
                        CloudWorkspaceRow(
                            item = item,
                            onClick = { onSelect(item) },
                            onDelete = { pendingDelete = item },
                            onRename = onRename?.let { rename -> { rename(item) } },
                            onPublish = onPublish?.let { publish -> { publish(item) } },
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateWorkspaceDialog(
            title = createLabel,
            existingNames = items.map { it.name },
            onConfirm = { name, done ->
                onCreate(name)
                showCreateDialog = false
                done(true)
            },
            onDismiss = { showCreateDialog = false }
        )
    }

    pendingDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.workspace_delete)) },
            text = { Text(stringResource(R.string.workspace_delete_confirm, item.name)) },
            confirmButton = {
                TextButton(onClick = {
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
private fun CloudWorkspaceRow(
    item: WorkspaceSheetItem,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    onRename: (() -> Unit)? = null,
    onPublish: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(Radius.sm))
            .clickable(enabled = !item.unavailable, onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            FeatherIcons.Folder,
            contentDescription = null,
            tint = if (item.selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (item.selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (item.selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = item.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
            if (item.publishUrl != null) {
                Text(
                    text = item.publishUrl,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (onPublish != null) {
            IconButton(onClick = onPublish, modifier = Modifier.size(32.dp)) {
                Icon(
                    FeatherIcons.Globe,
                    contentDescription = stringResource(R.string.cloud_publish_title),
                    modifier = Modifier.size(16.dp),
                    tint = if (item.publishUrl != null) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (onRename != null && item.renamable) {
            IconButton(onClick = onRename, modifier = Modifier.size(32.dp)) {
                Icon(FeatherIcons.Edit2, contentDescription = stringResource(R.string.workspace_rename_title), modifier = Modifier.size(16.dp))
            }
        }
        if (item.deletable) {
            IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                Icon(FeatherIcons.Trash2, contentDescription = stringResource(R.string.common_delete), modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CloudPublishDialog(
    workspace: CloudWorkspace,
    onPublish: (CloudWorkspace, Int?, (Boolean, String?, String?) -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var portText by remember(workspace.id) {
        mutableStateOf((workspace.publishedContainerPort ?: DEFAULT_PUBLISH_CONTAINER_PORT).toString())
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var url by remember(workspace.id) { mutableStateOf(workspace.publicUrl?.takeIf { workspace.publishEnabled }) }
    var published by remember(workspace.id) { mutableStateOf(workspace.publishEnabled) }

    fun submit(targetPort: Int?) {
        if (busy) return
        busy = true
        error = null
        onPublish(workspace, targetPort) { ok, newUrl, message ->
            busy = false
            if (ok) {
                published = targetPort != null
                url = newUrl
                if (targetPort == null) onDismiss()
            } else {
                error = message
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.cloud_publish_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(
                    text = stringResource(R.string.cloud_publish_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.cloud_publish_port_label),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                AppTextField(
                    value = portText,
                    onValueChange = { input -> portText = input.filter { it.isDigit() }.take(5) },
                    singleLine = true,
                    enabled = !busy,
                    colors = dialogTextFieldColors(),
                )
                if (published && url != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = url.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = {
                                val clipboard =
                                    context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                clipboard?.setPrimaryClip(
                                    android.content.ClipData.newPlainText("url", url.orEmpty())
                                )
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.cloud_publish_copied),
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(FeatherIcons.Copy, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    }
                } else if (published) {
                    Text(
                        text = stringResource(R.string.cloud_publish_waiting),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            val port = portText.toIntOrNull()
            TextButton(
                enabled = !busy && port != null && port in 1..65535,
                onClick = { submit(port) }
            ) {
                Text(
                    if (published) stringResource(R.string.cloud_publish_update)
                    else stringResource(R.string.cloud_publish_start)
                )
            }
        },
        dismissButton = {
            Row {
                if (published) {
                    TextButton(enabled = !busy, onClick = { submit(null) }) {
                        Text(stringResource(R.string.cloud_publish_stop), color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(enabled = !busy, onClick = onDismiss) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        }
    )
}

/** 默认端口按常见开发服务器习惯给 8080，用户可自行改。 */
private const val DEFAULT_PUBLISH_CONTAINER_PORT = 8080

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceSelectionHost(
    visible: Boolean,
    onDismiss: () -> Unit,
    viewModel: WorkspaceViewModel,
    hasRunningSessions: () -> Boolean,
    isWorkspaceBusy: (Workspace) -> Boolean,
    onSwitchConfirmed: () -> Unit
) {
    val workspaces by viewModel.workspaces.collectAsStateWithLifecycle()
    val current by viewModel.current.collectAsStateWithLifecycle()
    val isLocalMode by viewModel.isLocalMode.collectAsStateWithLifecycle()
    val sidebarPreferences by viewModel.sidebarPreferences.collectAsStateWithLifecycle()
    val deleteExternalWorkspaceSessions by viewModel.deleteExternalWorkspaceSessions.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var pendingWorkspaceSelect by remember { mutableStateOf<Workspace?>(null) }
    val displayName: (Workspace) -> String = { ws ->
        ws.displayNameFor(sidebarPreferences.alias(ws.ref))
    }

    fun select(ws: Workspace) {
        if (hasRunningSessions()) {
            pendingWorkspaceSelect = ws
        } else {
            onSwitchConfirmed()
            viewModel.selectWorkspace(ws.ref)
            onDismiss()
        }
    }

    val startAddExternal = rememberExternalWorkspaceAdd(
        viewModel = viewModel,
        active = visible && isLocalMode,
        onAdded = { created ->
            Toast.makeText(
                context,
                context.getString(R.string.workspace_external_added, created.name),
                Toast.LENGTH_LONG
            ).show()
            onDismiss()
            select(created)
        }
    )

    LaunchedEffect(visible) {
        if (visible) viewModel.refreshAvailability()
    }

    if (visible) {
        WorkspaceSheet(
            workspaces = workspaces,
            current = current,
            isLocalMode = isLocalMode,
            displayName = displayName,
            onAddExternal = startAddExternal.start,
            onSelect = ::select,
            onCreate = { name, onResult ->
                viewModel.createWorkspace(name) { created ->
                    if (created != null) select(created)
                    onResult(created != null)
                }
            },
            onDelete = { viewModel.deleteWorkspace(it.ref) },
            deleteExternalWorkspaceSessions = deleteExternalWorkspaceSessions,
            isWorkspaceBusy = isWorkspaceBusy,
            onDismiss = onDismiss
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
    workspaces: List<Workspace>,
    current: Workspace?,
    isLocalMode: Boolean,
    displayName: (Workspace) -> String,
    onAddExternal: () -> Unit,
    onSelect: (Workspace) -> Unit,
    onCreate: (String, (Boolean) -> Unit) -> Unit,
    onDelete: (Workspace) -> Unit,
    deleteExternalWorkspaceSessions: Boolean,
    isWorkspaceBusy: (Workspace) -> Boolean,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    var showCreateDialog by remember { mutableStateOf(false) }
    var pendingDeleteRef by remember { mutableStateOf<WorkspaceRef?>(null) }
    val createWorkspaceLabel = stringResource(
        if (isLocalMode) R.string.workspace_new_internal else R.string.workspace_new_workspace
    )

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
                if (isLocalMode) {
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

            if (workspaces.isEmpty()) {
                Text(
                    stringResource(R.string.workspace_empty_hint, createWorkspaceLabel),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Spacing.md)
                )
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    items(workspaces, key = { it.ref.stableKey }) { ws ->
                        WorkspaceRow(
                            workspace = ws,
                            displayName = displayName(ws),
                            selected = ws.ref == current?.ref,
                            canDelete = ws.canDelete && workspaces.size > 1,
                            onClick = { onSelect(ws) },
                            onDelete = { pendingDeleteRef = ws.ref }
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateWorkspaceDialog(
            title = createWorkspaceLabel,
            existingNames = workspaces.flatMap { listOf(it.name, displayName(it)) },
            onConfirm = onCreate,
            onDismiss = { showCreateDialog = false }
        )
    }

    pendingDeleteRef?.let { ref ->
        val workspace = workspaces.firstOrNull { it.ref == ref }
        if (workspace != null && workspace.canDelete && workspaces.size > 1) {
            WorkspaceDeleteConfirmDialog(
                workspace = workspace,
                displayName = displayName(workspace),
                deleteExternalWorkspaceSessions = deleteExternalWorkspaceSessions,
                isWorkspaceBusy = isWorkspaceBusy,
                onConfirm = onDelete,
                onDismiss = { pendingDeleteRef = null }
            )
        } else {
            LaunchedEffect(ref) { pendingDeleteRef = null }
        }
    }
}

@Composable
private fun WorkspaceRow(
    workspace: Workspace,
    displayName: String,
    selected: Boolean,
    canDelete: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val external = workspace.type == WorkspaceType.EXTERNAL_LOCAL
    val disabled = !workspace.available
    val displayPath = when (workspace.type) {
        WorkspaceType.INTERNAL -> "projects/${workspace.name}"
        WorkspaceType.EXTERNAL_LOCAL, WorkspaceType.REMOTE -> workspace.path
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.sm))
            .clickable(enabled = !disabled, onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (external) FeatherIcons.HardDrive else FeatherIcons.Folder,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.bodyLarge,
                color = when {
                    disabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                },
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = displayPath,
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    disabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (external && disabled) {
                Text(
                    text = stringResource(R.string.workspace_external_unavailable_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (canDelete) {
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceMoreSheet(
    displayName: String,
    canDelete: Boolean,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        alwaysBottom = true,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(bottom = Spacing.sm)
            )
            WorkspaceAddActionRow(
                icon = FeatherIcons.Edit2,
                label = stringResource(R.string.workspace_rename),
                onClick = onRename
            )
            WorkspaceAddActionRow(
                icon = FeatherIcons.Trash2,
                label = stringResource(R.string.workspace_delete),
                onClick = onDelete,
                enabled = canDelete,
                destructive = true
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceAddSheet(
    isLocalMode: Boolean,
    createTitle: String,
    existingNames: List<String>,
    onCreate: (String, (Boolean) -> Unit) -> Unit,
    onAddExternal: () -> Unit,
    onDismiss: () -> Unit
) {
    var showCreate by remember(isLocalMode) { mutableStateOf(!isLocalMode) }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        alwaysBottom = true,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        if (isLocalMode && !showCreate) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.xl),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                Text(
                    text = stringResource(R.string.workspace_add),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(bottom = Spacing.sm)
                )
                WorkspaceAddActionRow(
                    icon = FeatherIcons.Plus,
                    label = stringResource(R.string.workspace_new_internal),
                    onClick = { showCreate = true }
                )
                WorkspaceAddActionRow(
                    icon = FeatherIcons.HardDrive,
                    label = stringResource(R.string.workspace_add_external),
                    onClick = onAddExternal
                )
            }
        } else {
            WorkspaceCreateSheetContent(
                title = createTitle,
                existingNames = existingNames,
                onConfirm = onCreate,
                onCancel = {
                    if (isLocalMode) showCreate = false else onDismiss()
                },
                onCreated = onDismiss
            )
        }
    }
}

@Composable
private fun WorkspaceCreateSheetContent(
    title: String,
    existingNames: List<String>,
    onConfirm: (String, (Boolean) -> Unit) -> Unit,
    onCancel: () -> Unit,
    onCreated: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val trimmed = name.trim()
    val duplicate = trimmed.isNotEmpty() && existingNames.any {
        it.trim().equals(trimmed, ignoreCase = true)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )
        AppTextField(
            value = name,
            onValueChange = {
                name = it
                failed = false
            },
            singleLine = true,
            enabled = !submitting,
            label = stringResource(R.string.common_name),
            placeholder = stringResource(R.string.workspace_name_hint),
            isError = duplicate || failed,
            colors = dialogTextFieldColors()
        )
        if (duplicate) {
            Text(
                stringResource(R.string.workspace_name_exists),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        } else if (failed) {
            Text(
                stringResource(R.string.workspace_create_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(enabled = !submitting, onClick = onCancel) {
                Text(stringResource(R.string.common_cancel))
            }
            TextButton(
                enabled = trimmed.isNotEmpty() && !duplicate && !submitting,
                onClick = {
                    submitting = true
                    failed = false
                    onConfirm(trimmed) { success ->
                        submitting = false
                        if (success) onCreated() else failed = true
                    }
                }
            ) { Text(stringResource(R.string.common_create)) }
        }
    }
}

@Composable
private fun WorkspaceAddActionRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    destructive: Boolean = false
) {
    val disabledColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.sm))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = Spacing.xs, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = when {
                !enabled -> disabledColor
                destructive -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(Spacing.md))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = when {
                !enabled -> disabledColor
                destructive -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurface
            }
        )
    }
}

@Composable
private fun RenameWorkspaceDialog(
    workspace: Workspace,
    workspaces: List<Workspace>,
    viewModel: WorkspaceViewModel,
    onDismiss: () -> Unit
) {
    val sidebarPreferences by viewModel.sidebarPreferences.collectAsStateWithLifecycle()
    val initialName = workspace.displayNameFor(sidebarPreferences.alias(workspace.ref))
    var name by remember(workspace.ref, initialName) { mutableStateOf(initialName) }
    var saving by remember(workspace.ref) { mutableStateOf(false) }
    var failed by remember(workspace.ref) { mutableStateOf(false) }
    val trimmed = name.trim()
    val duplicate = trimmed.isNotEmpty() && workspaces.any { other ->
        other.ref != workspace.ref &&
            other.instanceId == workspace.instanceId &&
            other.displayNameFor(sidebarPreferences.alias(other.ref)).equals(trimmed, ignoreCase = true)
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.workspace_rename)) },
        text = {
            Column {
                AppTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        failed = false
                    },
                    singleLine = true,
                    enabled = !saving,
                    label = stringResource(R.string.common_name),
                    isError = duplicate || failed,
                    colors = dialogTextFieldColors(),
                    supportingText = {
                        Column {
                            Text(
                                stringResource(R.string.workspace_rename_display_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (duplicate) {
                                Text(
                                    stringResource(R.string.workspace_name_exists),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            } else if (failed) {
                                Text(
                                    stringResource(R.string.workspace_rename_failed),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = trimmed.isNotEmpty() && !duplicate && !saving,
                onClick = {
                    saving = true
                    failed = false
                    viewModel.renameWorkspace(workspace.ref, trimmed) { success ->
                        saving = false
                        if (success) onDismiss() else failed = true
                    }
                }
            ) { Text(stringResource(R.string.common_rename)) }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

@Composable
private fun WorkspaceDeleteConfirmDialog(
    workspace: Workspace,
    displayName: String,
    deleteExternalWorkspaceSessions: Boolean,
    isWorkspaceBusy: (Workspace) -> Boolean,
    onConfirm: (Workspace) -> Unit,
    onDismiss: () -> Unit
) {
    var busyName by remember(workspace.ref) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_delete)) },
        text = {
            Text(
                if (workspace.type == WorkspaceType.EXTERNAL_LOCAL) {
                    stringResource(
                        if (deleteExternalWorkspaceSessions) R.string.workspace_external_remove_confirm_sessions
                        else R.string.workspace_external_remove_confirm,
                        displayName
                    )
                } else {
                    stringResource(R.string.workspace_delete_confirm, displayName)
                }
            )
        },
        confirmButton = {
            TextButton(onClick = {
                if (isWorkspaceBusy(workspace)) {
                    busyName = displayName
                } else {
                    onConfirm(workspace)
                    onDismiss()
                }
            }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )

    busyName?.let { name ->
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.workspace_delete)) },
            text = { Text(stringResource(R.string.workspace_delete_busy, name)) },
            confirmButton = {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_confirm)) }
            }
        )
    }
}

@Composable
private fun CreateWorkspaceDialog(
    title: String,
    existingNames: List<String>,
    onConfirm: (String, (Boolean) -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val trimmed = name.trim()
    val duplicate = trimmed.isNotEmpty() && existingNames.any {
        it.trim().equals(trimmed, ignoreCase = true)
    }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(title) },
        text = {
            Column {
                AppTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        failed = false
                    },
                    singleLine = true,
                    enabled = !submitting,
                    label = stringResource(R.string.common_name),
                    placeholder = stringResource(R.string.workspace_name_hint),
                    isError = duplicate || failed,
                    colors = dialogTextFieldColors()
                )
                if (duplicate) {
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        stringResource(R.string.workspace_name_exists),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                } else if (failed) {
                    Spacer(Modifier.height(Spacing.xs))
                    Text(
                        stringResource(R.string.workspace_create_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = trimmed.isNotEmpty() && !duplicate && !submitting,
                onClick = {
                    submitting = true
                    failed = false
                    onConfirm(trimmed) { success ->
                        submitting = false
                        if (success) onDismiss() else failed = true
                    }
                }
            ) { Text(stringResource(R.string.common_create)) }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

private fun Workspace.displayNameFor(alias: String?): String =
    alias.orEmpty().trim().ifBlank { name }

private class ExternalWorkspaceAddAction(
    val start: () -> Unit,
    val prompting: State<Boolean>
)

@Composable
private fun rememberExternalWorkspaceAdd(
    viewModel: WorkspaceViewModel,
    active: Boolean,
    onAdded: (Workspace) -> Unit
): ExternalWorkspaceAddAction {
    val context = LocalContext.current
    val warningDismissed by viewModel.externalWarningDismissed.collectAsStateWithLifecycle()
    val addError by viewModel.addError.collectAsStateWithLifecycle()
    var showWarning by remember { mutableStateOf(false) }
    var dontShowAgain by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    val currentOnAdded by rememberUpdatedState(onAdded)

    // 添加外部工作区失败提示：消费后清除，避免重复弹 Toast
    LaunchedEffect(addError, active) {
        if (active && addError != null) {
            Toast.makeText(context, addError, Toast.LENGTH_LONG).show()
            viewModel.consumeAddError()
        }
    }

    LaunchedEffect(active) {
        if (!active) showWarning = false
    }

    // 系统目录选择器：选设备上的目录注册为外部本地工作区
    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        picking = false
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            viewModel.addExternalWorkspace(uri) { created ->
                if (created != null) currentOnAdded(created)
            }
        }
    }

    if (showWarning) {
        AlertDialog(
            onDismissRequest = { showWarning = false },
            title = { Text(stringResource(R.string.workspace_external_warning_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.workspace_external_warning_message))
                    Spacer(Modifier.height(Spacing.sm))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { dontShowAgain = !dontShowAgain },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = dontShowAgain,
                            onCheckedChange = { dontShowAgain = it }
                        )
                        Spacer(Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.workspace_external_warning_dont_show_again))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (dontShowAgain) viewModel.setExternalWarningDismissed(true)
                    showWarning = false
                    picking = true
                    folderLauncher.launch(null)
                }) { Text(stringResource(R.string.workspace_external_warning_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { showWarning = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    val prompting = remember { derivedStateOf { showWarning || picking } }
    return ExternalWorkspaceAddAction(
        start = {
            if (warningDismissed) {
                picking = true
                folderLauncher.launch(null)
            } else {
                dontShowAgain = false
                showWarning = true
            }
        },
        prompting = prompting
    )
}