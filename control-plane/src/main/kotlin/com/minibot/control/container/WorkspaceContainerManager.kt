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
            val candidates = engine.listManagedContainers(LABEL_WORKSPACE, workspaceId)
                .filter { it.labels[LABEL_PROFILE] == profileId }
            // 只认当前挂载规范的容器：旧容器把同一宿主机目录挂了两次（/workspace 与 /workspace/<名字>），
            // 工作区里会出现与工作区同名的嵌套目录，必须重建掉。
            val existing = candidates.firstOrNull {
                it.labels[LABEL_RUN_AS] == RUN_AS &&
                    it.labels[LABEL_PROFILE_SKILLS] == "true" &&
                    it.labels[LABEL_LAYOUT] == LAYOUT_VERSION
            }
            // 旧容器可能是非 root 或 root:root 身份，先移除再用当前运行身份重建。
            candidates.filter { it.id != existing?.id }.forEach { stale ->
                runCatching { engine.stopContainer(stale.id) }
                runCatching { engine.removeContainer(stale.id, removeVolumes = false) }
            }
            if (existing != null) {
                if (!existing.running) engine.startContainer(existing.id)
                ensureProjectSkillDir(existing.id)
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
                        LABEL_LAYOUT to LAYOUT_VERSION,
                    ),
                    environment = emptyMap(),
                    resourcePolicy = profile.resourcePolicy,
                    user = "0:1000",
                    // 容器内只有 `/workspace` 一个工作区根，不再给同一目录做 `/workspace/<名字>` 别名：
                    // 别名挂载会让文件树出现与工作区同名的嵌套目录，并让两套路径指向同一份数据。
                    workspaceTargetPath = "/workspace",
                    workspaceAliasPath = null,
                    mountProfileHome = false,
                    mountToolLogs = false,
                ),
            )
            engine.startContainer(containerId)
            ensureProjectSkillDir(containerId)
            val handle = WorkspaceContainerHandle(containerId, workspace.rootPath)
            handles[key] = handle
            logger.info("Workspace container ready: profile={} workspace={} container={}", profileId, workspaceId, containerId)
            return@withLock handle
        }
    }

    /**
     * 统一工作区目录布局：
     * - `/workspace`            工作区根，模型只能在这里写文件；
     * - `/workspace/.minibot/skills`   项目技能，可写，设置页按工作区扫描这里；
     * - `/workspace/.minibot/outputs`  工具长输出落盘目录，可写、可清理；
     * - `/workspace/.minibot/tmp`      命令行临时文件目录，可写、可清理；
     * - `/workspace/.minibot/prompts`  项目级提示词/规则覆盖，由设置页写入；
     * - `/root/.minibot/skills`        全局技能，读写挂载，安装后设置页立刻可见。
     * 这些目录归容器用户 0:1000 所有并置组写位，控制面（宿主 minibot）与沙箱身份都写得进去。
     */
    private fun ensureProjectSkillDir(containerId: String) {
        runCatching {
            engine.exec(
                containerId = containerId,
                command = WORKSPACE_LAYOUT_SCRIPT,
                cwd = "/",
                timeoutMs = 30_000L,
                user = "0:0",
            ) { _, _ -> }
        }.onFailure {
            logger.warn("初始化工作区目录失败: container={}", containerId, it)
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
        const val LABEL_LAYOUT = "minibot.layout"
        const val RUN_AS = "root-gid-minibot-v2"

        /** 目录布局版本；挂载或初始化规则变化时递增，旧容器会在下次使用时按新规范重建。 */
        const val LAYOUT_VERSION = "single-root-v1"

        /**
         * 一次性把容器目录规范落到磁盘，并统一属主与权限：
         * 组写位 + setgid 保证容器内新文件继承 minibot 组，控制面以 minibot 运行时不会因属主 root 而写不进去。
         */
        val WORKSPACE_LAYOUT_SCRIPT = listOf(
            "set -e",
            "command -v umask >/dev/null 2>&1 && umask 002 || true",
            "mkdir -p /workspace/.minibot/skills /workspace/.minibot/outputs /workspace/.minibot/tmp /workspace/.minibot/prompts",
            "chown -R 1000:1000 /workspace/.minibot",
            "chmod 2775 /workspace/.minibot",
            "chmod 2775 /workspace/.minibot/skills /workspace/.minibot/outputs /workspace/.minibot/tmp /workspace/.minibot/prompts",
            "mkdir -p /root/.minibot/skills",
            "chgrp 1000 /root/.minibot/skills 2>/dev/null || true",
            "chmod 2775 /root/.minibot/skills 2>/dev/null || true",
            "printf 'umask 002\\n' > /etc/profile.d/minibot-umask.sh",
            "chmod 644 /etc/profile.d/minibot-umask.sh",
        ).joinToString("\n")
    }
}
