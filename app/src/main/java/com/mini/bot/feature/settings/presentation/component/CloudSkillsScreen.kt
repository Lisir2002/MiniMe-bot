package com.mini.bot.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mini.bot.R
import com.mini.bot.core.theme.Spacing
import com.mini.bot.core.ui.ListSelectionState
import com.mini.bot.feature.agent.domain.skill.SkillForm
import com.mini.bot.feature.agent.domain.skill.SkillScope
import com.mini.bot.feature.settings.presentation.CloudSkillsViewModel
import com.mini.bot.feature.settings.presentation.SkillUiEntry
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.Edit2
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Settings

/**
 * 技能设置页的云端数据源：数据来自当前选择的云端容器/工作区。
 *
 * 列表复用 [SkillsSection]，编辑复用 [SkillEditorScreen]；本地与云端共用同一个入口，
 * 本地走 FileAccessProvider，云端走控制面的 `/containers/{id}/skills`。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudSkillsScreen(
    onNavigateBack: () -> Unit,
    targetProfileId: String,
    targetWorkspaceId: String?,
    targetContainerName: String = "",
    targetWorkspaceName: String = "",
    viewModel: CloudSkillsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // 当前容器/工作区变化时立即换数据源，页面不会残留上一个容器的技能。
    LaunchedEffect(targetProfileId, targetWorkspaceId, targetContainerName, targetWorkspaceName) {
        viewModel.selectTarget(
            profileId = targetProfileId,
            workspaceId = targetWorkspaceId,
            containerName = targetContainerName,
            workspaceName = targetWorkspaceName,
        )
    }
    var screen by rememberSaveable { mutableStateOf("list") }
    var selectedName by rememberSaveable { mutableStateOf<String?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var skillToDelete by remember { mutableStateOf<SkillUiEntry?>(null) }
    val selection = remember { ListSelectionState() }

    val selected = state.entries.firstOrNull {
        selectedName != null && it.name.equals(selectedName!!, ignoreCase = true)
    }
    // 列表刷新后保持详情页指向的技能；技能被删掉就退回列表。
    LaunchedEffect(state.entries, screen) {
        if (screen == "detail" && selectedName != null && selected == null) {
            screen = "list"
            selectedName = null
        }
    }

    if (screen == "editor") {
        val initial = if (creating) null else selected
        SkillEditorScreen(
            initial = initial,
            saveState = state.saveState,
            defaultScope = initial?.scope ?: SkillScope.GLOBAL,
            onSave = { form: SkillForm, scope: SkillScope ->
                viewModel.save(form, scope, initial?.name)
            },
            onSaved = {
                viewModel.clearSaveState()
                creating = false
                screen = "list"
                selectedName = null
                viewModel.refresh()
            },
            onNavigateBack = {
                viewModel.clearSaveState()
                creating = false
                screen = if (selected != null) "detail" else "list"
            },
        )
        return
    }

    Scaffold(
        containerColor = settingsPageBackground(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_skills)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = settingsPageBackground(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(FeatherIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (screen == "detail") {
                        selected?.let { entry ->
                            IconButton(onClick = { screen = "editor"; creating = false }) {
                                Icon(FeatherIcons.Edit2, contentDescription = stringResource(R.string.skills_edit))
                            }
                        }
                    } else {
                        IconButton(onClick = { creating = true; selectedName = null; screen = "editor" }) {
                            Icon(FeatherIcons.Plus, contentDescription = stringResource(R.string.skills_add))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            CloudScopeHeader(
                containerName = state.containerName,
                workspaceName = state.workspaceName,
            )
            when {
                state.loading -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }

                state.error != null -> Text(
                    text = state.error.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.lg),
                )

                screen == "detail" && selected != null -> SkillDetailSection(
                    entry = selected,
                    onToggle = { enabled ->
                        viewModel.setSkillEnabled(selected.name, enabled, selected.scope)
                    },
                )

                else -> SkillsSection(
                    projectName = state.projectName,
                    entries = state.entries,
                    selection = selection,
                    deletingInProgress = state.deleting.isNotEmpty(),
                    onDelete = { skillToDelete = it },
                    onOpenDetail = {
                        selectedName = it.name
                        screen = "detail"
                    },
                    onBatchDelete = { targets ->
                        viewModel.deleteSkills(targets.map { it.name to it.scope })
                    },
                    onBatchSetEnabled = { targets, enabled ->
                        viewModel.setSkillsEnabled(targets.map { it.name to it.scope }, enabled)
                    },
                )
            }
        }
    }

    skillToDelete?.let { target ->
        val deleting = target.name in state.deleting
        var deleteStarted by remember(target.name) { mutableStateOf(false) }
        LaunchedEffect(deleteStarted, deleting) {
            if (deleteStarted && !deleting) skillToDelete = null
        }
        AlertDialog(
            onDismissRequest = { if (!deleting) skillToDelete = null },
            title = { Text(stringResource(R.string.skills_delete_confirm_title)) },
            text = { Text(stringResource(R.string.skills_delete_confirm_message, target.name)) },
            confirmButton = {
                TextButton(
                    enabled = !deleting,
                    onClick = {
                        deleteStarted = true
                        viewModel.deleteSkill(target.name, target.scope)
                    },
                ) {
                    if (deleting) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(R.string.common_delete))
                    }
                }
            },
            dismissButton = {
                TextButton(enabled = !deleting, onClick = { skillToDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun CloudScopeHeader(containerName: String, workspaceName: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Text(
            text = "当前容器：${containerName.ifBlank { "未选择" }}",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "工作区：${workspaceName.ifBlank { "未选择" }}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "全局技能在 profile 的 ~/.minibot/skills，项目技能在当前工作区的 .minibot/skills；同名项目级优先。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
