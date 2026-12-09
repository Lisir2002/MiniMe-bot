package com.minibot.control.session

import com.minibot.control.container.VolumeManager
import com.minibot.control.container.WorkspaceService
import org.slf4j.LoggerFactory
import java.nio.file.Path

/** 云端提示词需要读取的 profile 配置目录与当前工作区宿主目录。 */
interface CloudPromptEnvironment {
    fun profileHome(session: SessionRecord): Path?
    fun workspaceRoot(session: SessionRecord): Path?

    /** 设置页/管理 API 只需要 profile 与工作区标识，不依赖会话。 */
    fun profileHome(profileId: String): Path?
    fun workspaceRoot(profileId: String, workspaceId: String?): Path?
}

/**
 * 从控制面的卷布局解析目录：profile home 承载全局规则/技能/自定义提示词，
 * 工作区宿主目录承载项目级 AGENTS.md、.minibot/skills 与项目级提示词覆盖。
 */
class ContainerPromptEnvironment(
    private val volumes: VolumeManager,
    private val workspaces: WorkspaceService,
) : CloudPromptEnvironment {
    private val logger = LoggerFactory.getLogger(ContainerPromptEnvironment::class.java)

    override fun profileHome(session: SessionRecord): Path? = profileHome(session.profileId)
        .also { if (it == null) logger.warn("读取 profile 配置目录失败: profile={}", session.profileId) }

    override fun workspaceRoot(session: SessionRecord): Path? =
        runCatching {
            val workspaceId = session.workspaceId
                ?: workspaces.ensureDefault(session.profileId).id
            workspaceRoot(session.profileId, workspaceId)
        }.onFailure {
            logger.warn("读取工作区宿主目录失败: session={}", session.id, it)
        }.getOrNull()

    override fun profileHome(profileId: String): Path? = runCatching {
        Path.of(volumes.ensure(profileId).minibotHome)
    }.onFailure {
        logger.warn("读取 profile 配置目录失败: profile={}", profileId, it)
    }.getOrNull()

    override fun workspaceRoot(profileId: String, workspaceId: String?): Path? = runCatching {
        val id = workspaceId ?: workspaces.ensureDefault(profileId).id
        val record = workspaces.resolve(profileId, id)
        workspaces.hostDir(profileId, record)
    }.onFailure {
        logger.warn("读取工作区宿主目录失败: profile={}, workspace={}", profileId, workspaceId, it)
    }.getOrNull()
}
