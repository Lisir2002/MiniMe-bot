package com.mini.bot.feature.settings.presentation

import android.content.Context
import com.mini.bot.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mini.bot.feature.agent.domain.prompt.PromptFragment
import com.mini.bot.feature.agent.domain.prompt.PromptFragmentCatalog
import com.mini.bot.feature.agent.domain.prompt.PromptFragmentSource
import com.mini.bot.feature.cloud.data.CloudPromptEntry
import com.mini.bot.feature.cloud.data.CloudSessionApi
import com.mini.bot.feature.cloud.data.CloudSessionPrefs
import com.mini.bot.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject

/** 提示词页的数据源：手机本地与自建云端各一套，切换只影响当前查看/编辑的目标。 */
enum class PromptSourceMode { LOCAL, CLOUD }

/** 提示词页状态：按编号列出最终生效的片段（含来源），以及内置开关。 */
data class PromptsUiState(
    val fragments: List<PromptFragment> = emptyList(),
    val builtinDisabled: Boolean = false,
    /** 没有选中工作区时项目层不可写，编辑/新建回落到全局层。 */
    val hasWorkspace: Boolean = false,
    val loading: Boolean = true,
    val mode: PromptSourceMode = PromptSourceMode.LOCAL,
    /** 云端列表单独一个加载态：切到云端不该把本地列表也置灰。 */
    val cloudLoading: Boolean = false,
    val cloudError: String? = null,
    val cloudContainerName: String = "",
    val cloudWorkspaceName: String = "",
    val cloudWorkspaceId: String? = null,
    val cloudWorkspaces: List<CloudSkillWorkspace> = emptyList()
)

/**
 * 提示词页状态：本地走四级来源（项目 > 全局 > 本地 > 内置），云端走控制面
 * （项目 `工作区/.minibot/prompts.custom` > 全局 `profileHome/prompts.custom` > 内置）。
 *
 * 两边共用同一份 [PromptFragment] 投影，所以列表、详情、编辑页不用分叉；
 * 区别只在读写落到磁盘还是控制面接口。
 */
@HiltViewModel
class PromptsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val catalog: PromptFragmentCatalog,
    private val workspaceRepository: WorkspaceRepository
) : ViewModel() {

    private val api = CloudSessionApi(context)
    private val prefs = CloudSessionPrefs(context)

    private val _state = MutableStateFlow(PromptsUiState())
    val state: StateFlow<PromptsUiState> = _state.asStateFlow()

    /** 云端容器/工作区一旦解析出来就复用，避免每次读写都重新探测。 */
    private var cloudProfileId: String? = null
    private var cloudWorkspace: String? = null
    private var cloudContainerName: String = ""
    private var cloudWorkspaceName: String = ""
    private var loadToken = 0

    init {
        refresh()
    }

    fun refresh() {
        if (_state.value.mode == PromptSourceMode.CLOUD) {
            loadCloud()
            return
        }
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            val loaded = withContext(Dispatchers.IO) {
                PromptsUiState(
                    fragments = catalog.list(projectRoot),
                    builtinDisabled = catalog.isBuiltinDisabled(),
                    hasWorkspace = projectRoot.isNotBlank(),
                    loading = false,
                    mode = PromptSourceMode.LOCAL
                )
            }
            _state.value = loaded.copy(
                mode = _state.value.mode,
                cloudContainerName = cloudContainerName,
                cloudWorkspaceName = cloudWorkspaceName,
                cloudWorkspaceId = cloudWorkspace,
                cloudWorkspaces = _state.value.cloudWorkspaces,
            )
        }
    }

    fun switchMode(mode: PromptSourceMode) {
        if (_state.value.mode == mode) return
        _state.update { it.copy(mode = mode, loading = true, cloudError = null) }
        if (mode == PromptSourceMode.CLOUD) loadCloud() else refresh()
    }

    /** 云端切换工作区：项目层提示词按工作区隔离，换工作区要重新读。 */
    fun selectCloudWorkspace(workspaceId: String, workspaceName: String) {
        if (workspaceId == cloudWorkspace) return
        cloudWorkspace = workspaceId
        cloudWorkspaceName = workspaceName
        loadCloud()
    }

    fun loadCloud() {
        val token = ++loadToken
        viewModelScope.launch {
            _state.update { it.copy(cloudLoading = true, loading = true, cloudError = null) }
            for (attempt in 0..1) {
                val result = withContext(Dispatchers.IO) { runCatching { queryCloud() } }
                val loaded = result.getOrNull()
                if (loaded != null) {
                    if (token == loadToken) {
                        _state.update {
                            it.copy(
                                fragments = loaded.fragments,
                                builtinDisabled = loaded.builtinDisabled,
                                hasWorkspace = cloudWorkspace != null,
                                loading = false,
                                cloudLoading = false,
                                cloudError = null,
                                cloudContainerName = cloudContainerName,
                                cloudWorkspaceName = cloudWorkspaceName,
                                cloudWorkspaceId = cloudWorkspace,
                                cloudWorkspaces = loaded.workspaces,
                            )
                        }
                    }
                    return@launch
                }
                val failure = result.exceptionOrNull() ?: return@launch
                // 移动网络首次握手常失败：自动补一次，别让用户自己点重试。
                if (attempt == 0 && failure.isTransientNetwork()) {
                    delay(1_200)
                    continue
                }
                if (token == loadToken) {
                    _state.update {
                        it.copy(
                            loading = false,
                            cloudLoading = false,
                            cloudError = failure.friendlyMessage(),
                            fragments = emptyList(),
                            builtinDisabled = false,
                        )
                    }
                }
                return@launch
            }
        }
    }

    private suspend fun queryCloud(): LoadedCloud {
        if (!api.isConfigured) throw CloudNotReady("请先在部署向导完成云端配对")
        val prefProfile = prefs.containerProfileId()
        val profile = cloudProfileId ?: prefProfile ?: api.listContainers().firstOrNull()?.profile?.id
            ?: throw CloudNotReady("云端还没有容器")
        cloudProfileId = profile
        cloudContainerName = cloudContainerName.ifBlank {
            api.listContainers().firstOrNull { it.profile.id == profile }?.profile?.name
                ?: prefs.containerName()
        }
        val workspaceList = api.listWorkspaces(profile)
        var workspace = cloudWorkspace ?: prefs.workspaceId().takeIf { prefProfile == profile }
        if (workspace.isNullOrBlank()) workspace = workspaceList.firstOrNull()?.id
        cloudWorkspace = workspace
        cloudWorkspaceName = cloudWorkspaceName.ifBlank {
            workspaceList.firstOrNull { it.id == workspace }?.name ?: prefs.workspaceName()
        }
        val list = api.listPrompts(profile, workspace)
        return LoadedCloud(
            fragments = list.fragments.map { it.toFragment() },
            builtinDisabled = list.builtinDisabled,
            workspaces = workspaceList.map { CloudSkillWorkspace(it.id, it.name) },
        )
    }

    private fun CloudPromptEntry.toFragment(): PromptFragment = PromptFragment(
        number = number,
        title = title,
        source = when (scope) {
            "project" -> PromptFragmentSource.PROJECT
            "global" -> PromptFragmentSource.GLOBAL
            else -> PromptFragmentSource.BUILTIN
        },
        content = content,
        file = null,
        description = description,
    )

    /** 保存某编号的覆盖（新建与编辑同一入口）：写到所选作用域层；编辑改编号时清掉旧编号。 */
    fun saveFragment(
        number: Int,
        title: String,
        scope: PromptFragmentSource,
        content: String,
        previousNumber: Int? = null
    ) {
        if (_state.value.mode == PromptSourceMode.CLOUD) {
            viewModelScope.launch {
                val error = withContext(Dispatchers.IO) {
                    runCatching {
                        val profile = cloudProfileId ?: throw CloudNotReady("请先连接云端")
                        api.savePrompt(
                            profileId = profile,
                            workspaceId = cloudWorkspace,
                            number = number,
                            title = title,
                            content = content,
                            scope = if (scope == PromptFragmentSource.PROJECT) "project" else "global",
                            previousNumber = previousNumber,
                        )
                        null
                    }.getOrElse { it.friendlyMessage() }
                }
                if (error != null) {
                    _state.update { it.copy(cloudError = error) }
                } else {
                    loadCloud()
                }
            }
            return
        }
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            withContext(Dispatchers.IO) {
                catalog.saveOverride(
                    number,
                    title,
                    content,
                    projectRoot,
                    target = scope,
                    previousNumber = previousNumber
                )
            }
            refresh()
        }
    }

    /** 删除某编号的覆盖，自动回退到下一层。 */
    fun deleteFragment(number: Int) = deleteFragments(listOf(number))

    /**
     * 批量删除（列表多选批量操作）：一次 IO 里删完再刷新一次列表。
     * 逐条调 [deleteFragment] 会各自触发一轮全量重扫，编号多时列表会来回跳。
     */
    fun deleteFragments(numbers: List<Int>) {
        if (numbers.isEmpty()) return
        if (_state.value.mode == PromptSourceMode.CLOUD) {
            viewModelScope.launch {
                withContext(Dispatchers.IO) {
                    val profile = cloudProfileId ?: return@withContext
                    numbers.forEach { number ->
                        runCatching { api.deletePrompt(profile, cloudWorkspace, number, "auto") }
                    }
                }
                loadCloud()
            }
            return
        }
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            withContext(Dispatchers.IO) {
                numbers.forEach { catalog.deleteOverride(it, projectRoot) }
            }
            refresh()
        }
    }

    /** 重置：清空项目层与全局层的所有自定义片段，各编号回落到内置提示词。 */
    fun resetCustomFragments() {
        if (_state.value.mode == PromptSourceMode.CLOUD) {
            val numbers = _state.value.fragments.filter { it.editable }.map { it.number }
            deleteFragments(numbers)
            return
        }
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            withContext(Dispatchers.IO) { catalog.deleteAllCustom(projectRoot) }
            refresh()
        }
    }

    /** 拖拽重排：按新顺序重新编号并落盘，改变注入顺序。乐观更新本地状态，避免重读导致列表跳动。 */
    fun reorderFragments(reordered: List<PromptFragment>) {
        // 云端一次改动要重写每条覆盖文件，先不做拖拽重排，编号仍可在编辑页直接改。
        if (_state.value.mode == PromptSourceMode.CLOUD) return
        val numbers = reordered.map { it.number }.sorted()
        val renumbered = reordered.mapIndexed { index, fragment -> fragment.copy(number = numbers[index]) }
        _state.update { it.copy(fragments = renumbered) }
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            val refreshed = withContext(Dispatchers.IO) {
                if (catalog.reorder(renumbered, projectRoot)) catalog.list(projectRoot) else null
            }
            if (refreshed != null) {
                _state.update { it.copy(fragments = refreshed) }
            } else {
                refresh()
            }
        }
    }

    fun setBuiltinDisabled(disabled: Boolean) {
        if (_state.value.mode == PromptSourceMode.CLOUD) {
            viewModelScope.launch {
                val error = withContext(Dispatchers.IO) {
                    runCatching {
                        val profile = cloudProfileId ?: throw CloudNotReady("请先连接云端")
                        api.setPromptsBuiltinDisabled(profile, disabled)
                        null
                    }.getOrElse { it.friendlyMessage() }
                }
                if (error != null) _state.update { it.copy(cloudError = error) } else loadCloud()
            }
            return
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { catalog.setBuiltinDisabled(disabled) }
            refresh()
        }
    }

    private data class LoadedCloud(
        val fragments: List<PromptFragment>,
        val builtinDisabled: Boolean,
        val workspaces: List<CloudSkillWorkspace>,
    )

    private class CloudNotReady(message: String) : IllegalStateException(message)

    private fun Throwable.isTransientNetwork(): Boolean = when (this) {
        is CloudNotReady -> false
        is SocketTimeoutException, is ConnectException, is SocketException, is UnknownHostException -> true
        else -> false
    }

    /** 异常转人话：网络类失败给出可行动的提示，业务错误直接用服务端文案。 */
    private fun Throwable.friendlyMessage(): String = when (this) {
        is CloudNotReady -> message ?: "云端未就绪"
        is SocketTimeoutException -> context.getString(R.string.prompts_cloud_timeout)
        is ConnectException, is UnknownHostException -> context.getString(R.string.prompts_cloud_unreachable)
        is SocketException -> context.getString(R.string.prompts_cloud_network)
        else -> message?.ifBlank { context.getString(R.string.prompts_cloud_network) }
            ?: context.getString(R.string.prompts_cloud_network)
    }
}
