package com.mini.bot.feature.settings.presentation

import android.content.Context
import com.mini.bot.R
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject

/**
 * 云端技能数据源：读取/修改当前选择的云端容器与工作区里的技能。
 *
 * 本地技能走 App 自己的 FileAccessProvider；云端技能必须走控制面，因为全局技能目录
 * 在容器里只读，控制面从宿主卷写入。两者共用同一套 SkillUiEntry 和编辑页，
 * 设置页只保留一个技能入口，由 [selectTarget] 跟随当前容器切换数据源。
 */
@HiltViewModel
class CloudSkillsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private val api = CloudSessionApi(context)
    private val prefs = CloudSessionPrefs(context)

    private val _state = MutableStateFlow(CloudSkillsUiState())
    val state: StateFlow<CloudSkillsUiState> = _state.asStateFlow()

    private var profileId: String? = null
    private var workspaceId: String? = null
    private var targetContainerName = ""
    private var targetWorkspaceName = ""

    /** 切换容器/工作区会快速连发多次请求，只有最后一次的结果能写回界面。 */
    private var loadToken = 0

    /**
     * 绑定当前选择的目标。容器或工作区变化时清空旧列表并立即重读，
     * 避免设置页停在上一个容器的技能上。
     */
    fun selectTarget(
        profileId: String?,
        workspaceId: String?,
        containerName: String = "",
        workspaceName: String = "",
    ) {
        val targetChanged =
            profileId != this.profileId ||
                workspaceId != this.workspaceId ||
                containerName != targetContainerName ||
                workspaceName != targetWorkspaceName
        this.profileId = profileId
        this.workspaceId = workspaceId
        targetContainerName = containerName
        targetWorkspaceName = workspaceName
        if (targetChanged) {
            _state.value = CloudSkillsUiState(
                loading = true,
                containerName = containerName,
                workspaceName = workspaceName,
            )
            refresh()
        }
    }

    /** 技能页内切换工作区：只改变要扫描的项目技能范围，不动容器与当前会话绑定。 */
    fun selectWorkspace(workspaceId: String, workspaceName: String) {
        if (workspaceId == this.workspaceId) return
        this.workspaceId = workspaceId
        targetWorkspaceName = workspaceName
        loadToken++
        _state.value = _state.value.copy(
            loading = true,
            error = null,
            projectName = workspaceName,
            workspaceName = workspaceName,
            selectedWorkspaceId = workspaceId,
            entries = emptyList()
        )
        refresh()
    }

    fun refresh() {
        val token = ++loadToken
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, error = null)
            // 移动网络第一次握手经常失败，换成用户手动重试太慢：网络类异常自动补一次。
            for (attempt in 0..1) {
                val result = withContext(Dispatchers.IO) { runCatching { querySkills() } }
                val loaded = result.getOrNull()
                if (loaded != null) {
                    if (token == loadToken) _state.value = loaded
                    return@launch
                }
                val failure = result.exceptionOrNull() ?: return@launch
                if (attempt == 0 && failure.isTransientNetwork()) {
                    delay(1200)
                    continue
                }
                if (token == loadToken) {
                    _state.value = _state.value.copy(
                        loading = false,
                        error = failure.friendlyMessage(),
                    )
                }
                return@launch
            }
        }
    }

    fun save(form: SkillForm, scope: SkillScope, originalName: String? = null) {
        if (_state.value.saveState is SkillSaveState.Saving) return
        _state.value = _state.value.copy(saveState = SkillSaveState.Saving)
        viewModelScope.launch {
            val p = profileId
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    if (p == null) throw CloudSessionException("not_ready", "请先选择云端容器")
                    api.saveSkill(
                        profileId = p,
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

    private suspend fun querySkills(): CloudSkillsUiState {
        if (!api.isConfigured) {
            throw CloudSessionException("not_paired", "请先在部署向导完成云端配对")
        }
        val prefProfile = prefs.containerProfileId()
        val profile = profileId ?: prefProfile ?: api.listContainers().firstOrNull()?.profile?.id
            ?: throw CloudSessionException("no_container", "云端还没有容器")
        // 只有偏好里的工作区属于同一个容器时才复用，避免切换容器后拿到上一个容器的工作区 id。
        val workspaceList = api.listWorkspaces(profile)
        var workspace = workspaceId ?: prefs.workspaceId().takeIf { prefProfile == profile }
        if (workspace.isNullOrBlank()) {
            workspace = workspaceList.firstOrNull()?.id
        }
        if (workspace.isNullOrBlank()) {
            throw CloudSessionException("no_workspace", "云端还没有工作区")
        }

        val containerName = targetContainerName.ifBlank {
            api.listContainers().firstOrNull { it.profile.id == profile }?.profile?.name
                ?: prefs.containerName()
        }
        val workspaceName = targetWorkspaceName.ifBlank {
            prefs.workspaceName().takeIf { prefs.workspaceId() == workspace }
        }.orEmpty().ifBlank { workspace }

        val entries = api.listSkills(profile, workspace)
        return CloudSkillsUiState(
            workspaces = workspaceList.map { CloudSkillWorkspace(it.id, it.name) },
            selectedWorkspaceId = workspace,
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
            containerName = containerName.ifBlank { "当前云端容器" },
            workspaceName = workspaceName,
            serverUrl = api.serverUrl,
        )
    }

    private fun SkillScope.wireName(): String = if (this == SkillScope.PROJECT) "project" else "global"

    private fun CloudSessionException.cloudMessage(): String = when (code) {
        "not_paired" -> "请先在部署向导完成云端配对"
        "no_container" -> "云端还没有容器"
        "no_workspace" -> "云端还没有工作区"
        else -> message?.ifBlank { "读取云端技能失败" } ?: "读取云端技能失败"
    }

    /** 网络类异常值得悄悄补一次：超时、拒绝连接、DNS 失败都常见于移动网络切换。 */
    private fun Throwable.isTransientNetwork(): Boolean = when (this) {
        is CloudSessionException -> false
        is SocketTimeoutException, is ConnectException, is SocketException, is UnknownHostException -> true
        else -> false
    }

    /**
     * 异常转人话：底层 socket 报错对用户没有意义，按类型换成能行动的提示，
     * 已经带业务语义的错误（CloudSessionException）继续用服务端文案。
     */
    private fun Throwable.friendlyMessage(): String = when (this) {
        is CloudSessionException -> cloudMessage()
        is SocketTimeoutException -> context.getString(R.string.skills_error_timeout)
        is ConnectException, is UnknownHostException ->
            context.getString(R.string.skills_error_unreachable)
        is SocketException -> context.getString(R.string.skills_error_network)
        else -> message?.ifBlank { context.getString(R.string.skills_error_network) }
            ?: context.getString(R.string.skills_error_network)
    }

    private fun Throwable.toSkillSaveError(): SkillSaveError = when ((this as? CloudSessionException)?.code) {
        "invalid_skill_name" -> SkillSaveError.INVALID_NAME
        "empty_skill" -> SkillSaveError.EMPTY_INSTRUCTIONS
        "skill_exists" -> SkillSaveError.NAME_CONFLICT
        else -> SkillSaveError.IO_FAILED
    }
}

/** 技能页工作区选项；云端项目技能按工作区隔离，必须能切换才能看到别处装的技能。 */
data class CloudSkillWorkspace(val id: String, val name: String)

data class CloudSkillsUiState(
    val loading: Boolean = true,
    val entries: List<SkillUiEntry> = emptyList(),
    val projectName: String? = null,
    val containerName: String = "",
    val workspaceName: String = "",
    /** 该容器下的全部工作区，用于在技能页切换要查看的项目技能。 */
    val workspaces: List<CloudSkillWorkspace> = emptyList(),
    val selectedWorkspaceId: String? = null,
    val serverUrl: String = "",
    val error: String? = null,
    val deleting: Set<String> = emptySet(),
    val saveState: SkillSaveState = SkillSaveState.Idle,
)
