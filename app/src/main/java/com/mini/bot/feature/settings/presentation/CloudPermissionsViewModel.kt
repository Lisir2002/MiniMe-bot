package com.mini.bot.feature.settings.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mini.bot.feature.agent.domain.permission.PermissionDecision
import com.mini.bot.feature.agent.domain.permission.PermissionRule
import com.mini.bot.feature.cloud.data.CloudPermissionRule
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
 * 云端「工具授权」页的数据源。
 *
 * 规则本体存在控制面的工作区 `.minibot/permissions.json` 与容器 home 的全局文件里，
 * 所以列表、删除、提升为全局都要走控制面接口；本地那一份由 [SettingsViewModel] 从文件读，
 * 两者共用同一套 [PermissionRule] 展示模型，用户看到的写法一致。
 */
@HiltViewModel
class CloudPermissionsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : ViewModel() {
    private val api = CloudSessionApi(context)
    private val prefs = CloudSessionPrefs(context)

    private val _state = MutableStateFlow(CloudPermissionsUiState())
    val state: StateFlow<CloudPermissionsUiState> = _state.asStateFlow()

    private var profileId: String? = null
    private var workspaceId: String? = null
    private var targetContainerName = ""
    private var targetWorkspaceName = ""

    /** 切容器会连发多次请求，只让最后一次的结果落到界面上。 */
    private var loadToken = 0

    fun selectTarget(
        profileId: String?,
        workspaceId: String?,
        containerName: String = "",
        workspaceName: String = "",
    ) {
        val changed = profileId != this.profileId ||
            workspaceId != this.workspaceId ||
            containerName != targetContainerName ||
            workspaceName != targetWorkspaceName
        this.profileId = profileId
        this.workspaceId = workspaceId
        targetContainerName = containerName
        targetWorkspaceName = workspaceName
        if (changed) {
            _state.value = CloudPermissionsUiState(
                loading = true,
                containerName = containerName,
                workspaceName = workspaceName,
            )
            refresh()
        }
    }

    fun refresh() {
        val token = ++loadToken
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, error = null)
            for (attempt in 0..1) {
                val result = withContext(Dispatchers.IO) { runCatching { queryRules() } }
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
                    _state.value = _state.value.copy(loading = false, error = failure.friendlyMessage())
                }
                return@launch
            }
        }
    }

    fun deleteProjectRule(rule: PermissionRule) = delete(rule, CloudRuleScope.PROJECT)

    fun deleteGlobalRule(rule: PermissionRule) = delete(rule, CloudRuleScope.GLOBAL)

    /** 撤销一条「总是询问」档位的规则；这类规则没有 allow/deny 语义，只能按原字符串删。 */
    fun deleteAskRule(compact: String) = delete(compact, CloudRuleScope.PROJECT, isAsk = true)

    fun promoteRuleToGlobal(rule: PermissionRule) {
        val profile = profileId ?: return
        val workspace = workspaceId ?: return
        viewModelScope.launch {
            val failure = withContext(Dispatchers.IO) {
                runCatching { api.promotePermission(profile, workspace, rule.toCompact()) }.exceptionOrNull()
            }
            if (failure != null) {
                _state.value = _state.value.copy(error = failure.friendlyMessage())
            } else {
                refresh()
            }
        }
    }

    private fun delete(rule: PermissionRule, scope: CloudRuleScope) =
        delete(rule.toCompact(), scope, isAsk = false)

    private fun delete(compact: String, scope: CloudRuleScope, isAsk: Boolean) {
        val profile = profileId ?: return
        val workspace = workspaceId ?: return
        if (_state.value.deleting.contains(compact)) return
        _state.value = _state.value.copy(deleting = _state.value.deleting + compact)
        viewModelScope.launch {
            try {
                val failure = withContext(Dispatchers.IO) {
                    runCatching {
                        api.deletePermission(profile, workspace, scope.wireName, compact)
                    }.exceptionOrNull()
                }
                if (failure != null) {
                    _state.value = _state.value.copy(error = failure.friendlyMessage())
                } else {
                    refresh()
                }
            } finally {
                _state.value = _state.value.copy(deleting = _state.value.deleting - compact)
            }
        }
    }

    private suspend fun queryRules(): CloudPermissionsUiState {
        if (!api.isConfigured) throw CloudSessionException("not_paired", "请先在部署向导完成云端配对")
        val prefProfile = prefs.containerProfileId()
        val profile = profileId ?: prefProfile ?: api.listContainers().firstOrNull()?.profile?.id
            ?: throw CloudSessionException("no_container", "云端还没有容器")
        val workspace = workspaceId ?: prefs.workspaceId().takeIf { prefProfile == profile }
        val containerName = targetContainerName.ifBlank {
            api.listContainers().firstOrNull { it.profile.id == profile }?.profile?.name
                ?: prefs.containerName()
        }
        val workspaceName = targetWorkspaceName.ifBlank {
            prefs.workspaceName().takeIf { prefs.workspaceId() == workspace }
        }.orEmpty()

        val list = api.listPermissions(profile, workspace)
        val project = mutableListOf<PermissionRule>()
        val global = mutableListOf<PermissionRule>()
        val ask = mutableListOf<String>()
        list.rules.forEach { rule ->
            val target = if (rule.scope.equals("GLOBAL", ignoreCase = true)) global else project
            when (rule.decision.uppercase()) {
                "ASK" -> ask.add(rule.compact)
                "DENY" -> target.add(rule.toPermissionRule(PermissionDecision.DENY))
                else -> target.add(rule.toPermissionRule(PermissionDecision.ALLOW))
            }
        }
        return CloudPermissionsUiState(
            loading = false,
            containerName = containerName.ifBlank { "当前云端容器" },
            workspaceName = workspaceName.ifBlank { workspace.orEmpty() },
            projectRules = project,
            globalRules = global,
            askRules = ask,
        )
    }

    private fun CloudPermissionRule.toPermissionRule(decision: PermissionDecision) = PermissionRule(
        toolName = tool,
        pattern = pattern.ifBlank { PermissionRule.WHOLE_TOOL },
        decision = decision,
    )

    private fun Throwable.isTransientNetwork(): Boolean = when (this) {
        is CloudSessionException -> false
        is SocketTimeoutException, is ConnectException, is SocketException, is UnknownHostException -> true
        else -> false
    }

    private fun Throwable.friendlyMessage(): String = when (this) {
        is CloudSessionException -> message?.ifBlank { "读取云端授权失败" } ?: "读取云端授权失败"
        is SocketTimeoutException -> context.getString(com.mini.bot.R.string.skills_error_timeout)
        is ConnectException, is UnknownHostException ->
            context.getString(com.mini.bot.R.string.skills_error_unreachable)
        is SocketException -> context.getString(com.mini.bot.R.string.skills_error_network)
        else -> message?.ifBlank { context.getString(com.mini.bot.R.string.skills_error_network) }
            ?: context.getString(com.mini.bot.R.string.skills_error_network)
    }
}

private enum class CloudRuleScope(val wireName: String) {
    PROJECT("WORKSPACE"),
    GLOBAL("GLOBAL"),
}

data class CloudPermissionsUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val containerName: String = "",
    val workspaceName: String = "",
    val projectRules: List<PermissionRule> = emptyList(),
    val globalRules: List<PermissionRule> = emptyList(),
    /** 「总是询问」档位：云端独有，本地没有这一档，页面单独一组展示。 */
    val askRules: List<String> = emptyList(),
    val deleting: Set<String> = emptySet(),
)
