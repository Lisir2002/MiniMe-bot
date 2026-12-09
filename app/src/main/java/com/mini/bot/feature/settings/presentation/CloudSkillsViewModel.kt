package com.mini.bot.feature.settings.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mini.bot.feature.agent.domain.skill.SkillForm
import com.mini.bot.feature.agent.domain.skill.SkillSaveError
import com.mini.bot.feature.agent.domain.skill.SkillScope
import com.mini.bot.feature.cloud.data.CloudSessionApi
import com.mini.bot.feature.cloud.data.CloudSessionException
import com.mini.bot.feature.cloud.data.CloudSessionPrefs
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * 云端技能设置页：读取/修改当前云端容器与当前工作区里的技能。
 *
 * 本地技能走 App 自己的 FileAccessProvider；云端技能必须走控制面，因为全局技能目录
 * 在容器里只读，控制面从宿主卷写入。两者共用同一套 SkillUiEntry 和编辑页。
 */
@HiltViewModel
class CloudSkillsViewModel @Inject constructor(
    @ApplicationContext context: Context,
) : ViewModel() {
    private val api = CloudSessionApi(context)
    private val prefs = CloudSessionPrefs(context)

    private val _state = MutableStateFlow(CloudSkillsUiState())
    val state: StateFlow<CloudSkillsUiState> = _state.asStateFlow()

    private var profileId: String? = null
    private var workspaceId: String? = null

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, error = null)
            try {
                withContext(Dispatchers.IO) { loadSkills() }
            } catch (error: Exception) {
                _state.value = _state.value.copy(
                    loading = false,
                    error = error.friendlyMessage(),
                )
            }
        }
    }

    fun save(form: SkillForm, scope: SkillScope, originalName: String? = null) {
        if (_state.value.saveState is SkillSaveState.Saving) return
        _state.value = _state.value.copy(saveState = SkillSaveState.Saving)
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    if (profileId == null) throw CloudSessionException("not_ready", "请先选择云端容器")
                    api.saveSkill(
                        profileId = profileId!!,
                        workspaceId = workspaceId,
                        name = form.name,
                        description = form.description,
                        instructions = form.instructions,
                        scope = scope.wireName(),
                        requiredTools = form.requiredTools,
                        originalName = originalName,
                    )
                    null
                }.getOrElse { failure ->
                    failure.toSkillSaveError()
                }
            }
            _state.value = if (error == null) {
                _state.value.copy(saveState = SkillSaveState.Saved)
            } else {
                _state.value.copy(saveState = SkillSaveState.Failed(error))
            }
            if (error == null) refresh()
        }
    }

    fun clearSaveState() {
        _state.value = _state.value.copy(saveState = SkillSaveState.Idle)
    }

    fun setSkillEnabled(name: String, enabled: Boolean, scope: SkillScope) {
        setSkillsEnabled(listOf(name to scope), enabled)
    }

    fun setSkillsEnabled(targets: List<Pair<String, SkillScope>>, enabled: Boolean) {
        if (targets.isEmpty()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val p = profileId
                if (p == null) return@withContext
                targets.forEach { (name, scope) ->
                    runCatching {
                        api.setSkillDisabled(p, workspaceId, name, scope.wireName(), disabled = !enabled)
                    }
                }
            }
            refresh()
        }
    }

    fun deleteSkill(name: String, scope: SkillScope) = deleteSkills(listOf(name to scope))

    fun deleteSkills(targets: List<Pair<String, SkillScope>>) {
        if (targets.isEmpty() || _state.value.deleting.isNotEmpty()) return
        _state.value = _state.value.copy(deleting = targets.map { it.first }.toSet())
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val p = profileId
                    if (p != null) {
                        targets.forEach { (name, scope) ->
                            runCatching { api.deleteSkill(p, workspaceId, name, scope.wireName()) }
                            _state.value = _state.value.copy(
                                deleting = _state.value.deleting - name,
                            )
                        }
                    }
                }
                refresh()
            } finally {
                _state.value = _state.value.copy(deleting = emptySet())
            }
        }
    }

    private suspend fun loadSkills() {
        if (!api.isConfigured) {
            throw CloudSessionException("not_paired", "请先在部署向导完成云端配对")
        }
        val profile = prefs.containerProfileId() ?: api.listContainers().firstOrNull()?.profile?.id
            ?: throw CloudSessionException("no_container", "云端还没有容器")
        var workspace = prefs.workspaceId()
        if (workspace.isNullOrBlank()) {
            workspace = api.listWorkspaces(profile).firstOrNull()?.id
        }
        if (workspace.isNullOrBlank()) {
            throw CloudSessionException("no_workspace", "云端还没有工作区")
        }
        profileId = profile
        workspaceId = workspace
        val entries = api.listSkills(profile, workspace)
        val workspaceName = prefs.workspaceName().ifBlank { workspace }
        _state.value = CloudSkillsUiState(
            loading = false,
            entries = entries.map { entry ->
                SkillUiEntry(
                    name = entry.name,
                    description = entry.description,
                    scope = if (entry.scope == "project") SkillScope.PROJECT else SkillScope.GLOBAL,
                    disabled = entry.disabled,
                    instructions = entry.instructions,
                    requiredTools = entry.requiredTools,
                )
            },
            projectName = workspaceName,
            containerName = prefs.containerName().ifBlank { "当前云端容器" },
            workspaceName = workspaceName,
        )
    }

    private fun SkillScope.wireName(): String = if (this == SkillScope.PROJECT) "project" else "global"

    private fun CloudSessionException.cloudMessage(): String = when (code) {
        "not_paired" -> "请先在部署向导完成云端配对"
        "no_container" -> "云端还没有容器"
        "no_workspace" -> "云端还没有工作区"
        else -> message?.ifBlank { "读取云端技能失败" } ?: "读取云端技能失败"
    }

    private fun Throwable.friendlyMessage(): String = when (this) {
        is CloudSessionException -> cloudMessage()
        else -> message?.ifBlank { "读取云端技能失败" } ?: "读取云端技能失败"
    }

    private fun Throwable.toSkillSaveError(): SkillSaveError = when ((this as? CloudSessionException)?.code) {
        "invalid_skill_name" -> SkillSaveError.INVALID_NAME
        "empty_skill" -> SkillSaveError.EMPTY_INSTRUCTIONS
        "skill_exists" -> SkillSaveError.NAME_CONFLICT
        else -> SkillSaveError.IO_FAILED
    }
}

data class CloudSkillsUiState(
    val loading: Boolean = true,
    val entries: List<SkillUiEntry> = emptyList(),
    val projectName: String? = null,
    val containerName: String = "",
    val workspaceName: String = "",
    val error: String? = null,
    val deleting: Set<String> = emptySet(),
    val saveState: SkillSaveState = SkillSaveState.Idle,
)
