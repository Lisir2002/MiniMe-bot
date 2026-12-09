package com.minibot.control.container

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.slf4j.LoggerFactory

/** 工作区容器的句柄：每个工作区独立容器，容器内是 root，卷里只挂当前工作区。 */
data class WorkspaceContainerHandle(
    val containerId: String,
    val workspacePath: String,
    val user: String = "0:1000",
)

/**
 * 按工作区拉起独立容器。
 *
 * 隔离边界来自卷挂载而不是 UID/ACL：容器根文件系统是独立的，`/tmp`、home 和已安装软件
 * 都只属于当前工作区；容器内以 root 执行，也只会看到挂到 `/workspace` 下的当前工作区目录。
 */
class WorkspaceContainerManager(
    private val engine: DockerEngine,
    private val workspaces: WorkspaceService,
    private val volumes: VolumeManager,
    private val profileSummary: (String) -> ContainerSummary,
) {
    private val logger = LoggerFactory.getLogger(WorkspaceContainerManager::class.java)
    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    private val handles = ConcurrentHashMap<String, WorkspaceContainerHandle>()

    fun ensureRunning(profileId: String, workspaceId: String): WorkspaceContainerHandle {
        val key = "$profileId:$workspaceId"
        return locks.computeIfAbsent(key) { ReentrantLock() }.withLock {
            handles[key]?.let { handle ->
                val state = runCatching { engine.inspectContainer(handle.containerId) }.getOrNull()
                if (state?.running == true) return@withLock handle
                if (state != null) {
                    engine.startContainer(handle.containerId)
                    return@withLock handle
                }
                handles.remove(key)
            }
            val workspace = workspaces.resolve(profileId, workspaceId)
            if (workspace.rootPath.trimEnd('/') == "/workspace") {
                throw ContainerException(
                    ContainerError(
                        "workspace_isolation_unavailable",
                        "旧工作区仍指向共享 /workspace，无法建立独立容器",
                        500,
                    ),
                )
            }
            val candidates = engine.listManagedContainers(LABEL_WORKSPACE, workspaceId)
                .filter { it.labels[LABEL_PROFILE] == profileId }
            val existing = candidates.firstOrNull {
                it.labels[LABEL_RUN_AS] == RUN_AS && it.labels[LABEL_PROFILE_SKILLS] == "true"
            }
            // 旧容器可能是非 root 或 root:root 身份，先移除再用当前运行身份重建。
            candidates.filter { it.id != existing?.id }.forEach { stale ->
                runCatching { engine.stopContainer(stale.id) }
                runCatching { engine.removeContainer(stale.id, removeVolumes = false) }
            }
            if (existing != null) {
                if (!existing.running) engine.startContainer(existing.id)
                val handle = WorkspaceContainerHandle(existing.id, workspace.rootPath)
                handles[key] = handle
                return@withLock handle
            }

            val profile = profileSummary(profileId).profile
            val hostDir = workspaces.hostDir(profileId, workspace).toString()
            val containerId = engine.createContainer(
                CreateContainerSpec(
                    profileId = profileId,
                    name = containerName(workspaceId),
                    imageRef = profile.imageRef,
                    workspaceHostPath = hostDir,
                    // 工作区容器不共享 profile 的 home、日志和 .minibot 配置，避免运行态互串。
                    minibotHomeHostPath = "",
                    toolLogsHostPath = "",
                    profileSkillsHostPath = volumes.ensure(profileId).minibotHome + "/skills",
                    mountProfileSkills = true,
                    labels = mapOf(
                        LABEL_PROFILE to profileId,
                        LABEL_WORKSPACE to workspaceId,
                        LABEL_KIND to "workspace",
                        LABEL_RUN_AS to RUN_AS,
                        LABEL_PROFILE_SKILLS to "true",
                    ),
                    environment = emptyMap(),
                    resourcePolicy = profile.resourcePolicy,
                    user = "0:1000",
                    // 主挂载让 `/workspace` 就是当前工作区，模型的项目根不会落到空的容器层；
                    // 同时把旧路径 `/workspace/<name>` 作为同一目录的别名，兼容已有会话与工具路径。
                    workspaceTargetPath = "/workspace",
                    workspaceAliasPath = workspace.rootPath,
                    mountProfileHome = false,
                    mountToolLogs = false,
                ),
            )
            engine.startContainer(containerId)
            val handle = WorkspaceContainerHandle(containerId, workspace.rootPath)
            handles[key] = handle
            logger.info("Workspace container ready: profile={} workspace={} container={}", profileId, workspaceId, containerId)
            return@withLock handle
        }
    }

    /** 停掉或删除单个工作区容器；删除工作区目录前必须先调用。 */
    fun stop(profileId: String, workspaceId: String, remove: Boolean) {
        engine.listManagedContainers(LABEL_WORKSPACE, workspaceId)
            .filter { it.labels[LABEL_PROFILE] == profileId }
            .forEach { state ->
                runCatching { engine.stopContainer(state.id) }
                if (remove) runCatching { engine.removeContainer(state.id, removeVolumes = false) }
            }
        handles.remove("$profileId:$workspaceId")
    }

    /** 停掉或删除某个 profile 下的全部工作区容器；profile 停容器和归档时必须一起清理。 */
    fun stopAll(profileId: String, remove: Boolean) {
        engine.listManagedContainers(LABEL_KIND, "workspace")
            .filter { it.labels[LABEL_PROFILE] == profileId }
            .forEach { state ->
                runCatching { engine.stopContainer(state.id) }
                if (remove) runCatching { engine.removeContainer(state.id, removeVolumes = false) }
            }
        handles.keys.filter { it.startsWith("$profileId:") }.forEach { handles.remove(it) }
    }

    private fun containerName(workspaceId: String): String =
        "minibot-ws-" + workspaceId.replace("-", "").take(24)

    private companion object {
        const val LABEL_PROFILE = "minibot.profile"
        const val LABEL_WORKSPACE = "minibot.workspace"
        const val LABEL_KIND = "minibot.kind"
        const val LABEL_RUN_AS = "minibot.run-as"
        const val LABEL_PROFILE_SKILLS = "minibot.profile-skills"
        const val RUN_AS = "root-gid-minibot-v2"
    }
}
