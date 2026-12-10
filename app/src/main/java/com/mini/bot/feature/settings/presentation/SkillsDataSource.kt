package com.mini.bot.feature.settings.presentation

import com.mini.bot.feature.agent.domain.skill.SkillForm
import com.mini.bot.feature.agent.domain.skill.SkillScope

/**
 * 技能页的数据源抽象：本地容器与云端容器共用同一个列表、详情和编辑界面。
 *
 * 本地实现读写 FileAccessProvider，云端实现走控制面接口；界面不关心数据来自哪一侧，
 * 只通过 [SkillsDataSource] 切换来源并调用同一组管理动作。
 */
internal interface SkillsDataSource {
    val isCloud: Boolean
    val entries: List<SkillUiEntry>
    val projectName: String?
    val deleting: Set<String>
    val saveState: SkillSaveState
    val loading: Boolean
    val error: String?

    /** 云端控制面地址，仅用于排查连不上时告诉用户连的是哪台服务器。 */
    val serverUrl: String? get() = null

    fun setEnabled(name: String, enabled: Boolean, scope: SkillScope)
    fun setEnabled(targets: List<Pair<String, SkillScope>>, enabled: Boolean)
    fun delete(name: String, scope: SkillScope)
    fun delete(targets: List<Pair<String, SkillScope>>)
    fun save(form: SkillForm, scope: SkillScope, originalName: String?)
    fun clearSaveState()
    fun refresh()
}

/** 本地技能数据源：列表来自 SettingsViewModel，写操作仍然落到本机文件。 */
internal class LocalSkillsDataSource(
    private val viewModel: SettingsViewModel,
    override val entries: List<SkillUiEntry>,
    override val projectName: String?,
    override val deleting: Set<String>,
    override val saveState: SkillSaveState,
) : SkillsDataSource {
    override val isCloud: Boolean = false
    override val loading: Boolean = false
    override val error: String? = null

    override fun setEnabled(name: String, enabled: Boolean, scope: SkillScope) {
        viewModel.setSkillEnabled(name, enabled, scope)
    }

    override fun setEnabled(targets: List<Pair<String, SkillScope>>, enabled: Boolean) {
        viewModel.setSkillsEnabled(targets, enabled)
    }

    override fun delete(name: String, scope: SkillScope) {
        viewModel.deleteSkill(name, scope)
    }

    override fun delete(targets: List<Pair<String, SkillScope>>) {
        viewModel.deleteSkills(targets)
    }

    override fun save(form: SkillForm, scope: SkillScope, originalName: String?) {
        viewModel.saveSkill(form, scope, originalName)
    }

    override fun clearSaveState() {
        viewModel.clearSkillSaveState()
    }

    override fun refresh() = viewModel.refreshSkills()
}

/** 云端技能数据源：列表和写操作都来自当前容器/工作区对应的控制面接口。 */
internal class CloudSkillsDataSource(
    private val viewModel: CloudSkillsViewModel,
    private val state: CloudSkillsUiState,
) : SkillsDataSource {
    override val isCloud: Boolean = true
    override val entries: List<SkillUiEntry> get() = state.entries
    override val projectName: String? get() = state.projectName
    override val deleting: Set<String> get() = state.deleting
    override val saveState: SkillSaveState get() = state.saveState
    override val loading: Boolean get() = state.loading
    override val error: String? get() = state.error
    override val serverUrl: String? get() = state.serverUrl.ifBlank { null }

    override fun setEnabled(name: String, enabled: Boolean, scope: SkillScope) {
        viewModel.setSkillEnabled(name, enabled, scope)
    }

    override fun setEnabled(targets: List<Pair<String, SkillScope>>, enabled: Boolean) {
        viewModel.setSkillsEnabled(targets, enabled)
    }

    override fun delete(name: String, scope: SkillScope) {
        viewModel.deleteSkill(name, scope)
    }

    override fun delete(targets: List<Pair<String, SkillScope>>) {
        viewModel.deleteSkills(targets)
    }

    override fun save(form: SkillForm, scope: SkillScope, originalName: String?) {
        viewModel.save(form, scope, originalName)
    }

    override fun clearSaveState() = viewModel.clearSaveState()

    override fun refresh() = viewModel.refresh()
}
