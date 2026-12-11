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
    /** 发布开启时 Docker 在宿主回环上分配的端口；反向代理按它转发。 */
    val publishedHostPort: Int? = null,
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
    private val ingress: IngressService? = null,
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
                val publishedPort = workspace.publishedContainerPort
                    ?.takeIf { workspace.publishEnabled }
                    ?.let { engine.publishedHostPort(existing.id, it) }
                val handle = WorkspaceContainerHandle(existing.id, workspace.rootPath, publishedHostPort = publishedPort)
                handles[key] = handle
                syncIngress(workspace, publishedPort)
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
                    // 只有发布打开时才把容器端口绑到宿主回环，其余情况容器不监听任何宿主端口。
                    publishedContainerPort = workspace.publishedContainerPort
                        ?.takeIf { workspace.publishEnabled },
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
            val publishedPort = workspace.publishedContainerPort
                ?.takeIf { workspace.publishEnabled }
                ?.let { engine.publishedHostPort(containerId, it) }
            val handle = WorkspaceContainerHandle(containerId, workspace.rootPath, publishedHostPort = publishedPort)
            handles[key] = handle
            syncIngress(workspace, publishedPort)
            logger.info("Workspace container ready: profile={} workspace={} container={}", profileId, workspaceId, containerId)
            return@withLock handle
        }
    }

    /**
     * 关掉发布后必须重建容器，端口映射只存在于创建参数里。
     *
     * 重建会丢掉容器根文件系统里装过的东西（`/workspace` 卷不受影响），
     * 这是"换一套端口暴露策略"必然要付的代价，调用方需要知道这一点。
     */
    fun recreate(profileId: String, workspaceId: String): WorkspaceContainerHandle {
        val key = "$profileId:$workspaceId"
        locks.computeIfAbsent(key) { ReentrantLock() }.withLock {
            engine.listManagedContainers(LABEL_WORKSPACE, workspaceId)
                .filter { it.labels[LABEL_PROFILE] == profileId }
                .forEach { state ->
                    runCatching { engine.stopContainer(state.id) }
                    runCatching { engine.removeContainer(state.id, removeVolumes = false) }
                }
            handles.remove(key)
        }
        return ensureRunning(profileId, workspaceId)
    }

    private fun syncIngress(workspace: WorkspaceRecord, publishedPort: Int?) {
        val ingressRef = ingress ?: return
        if (publishedPort == null) {
            ingressRef.remove(workspace.id)
            return
        }
        ingressRef.sync(workspace, publishedPort)
    }

    /**
     * 统一工作区目录布局：
     * - `/workspace`            工作区根，模型只能在这里写文件；
     * - `/workspace/.minibot/skills`   项目技能，可写，设置页按工作区扫描这里；
     * - `/workspace/.minibot/outputs`  工具长输出落盘目录，可写、可清理；
     * - `/workspace/.minibot/tmp`      命令行临时文件目录，可写、可清理；
     * - `/workspace/.minibot/prompts`  项目级提示词/规则覆盖，由设置页写入；
     * - `/root/.minibot/skills`        全局技能，读写挂载，安装后设置页立刻可见。
     * 目录属主由容器自己决定（容器内 root），宿主控制面通过卷上的 ACL 默认项写入。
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
        if (remove) ingress?.remove(workspaceId)
    }

    /** 停掉或删除某个 profile 下的全部工作区容器；profile 停容器和归档时必须一起清理。 */
    fun stopAll(profileId: String, remove: Boolean) {
        engine.listManagedContainers(LABEL_KIND, "workspace")
            .filter { it.labels[LABEL_PROFILE] == profileId }
            .forEach { state ->
                runCatching { engine.stopContainer(state.id) }
                if (remove) {
                    runCatching { engine.removeContainer(state.id, removeVolumes = false) }
                    state.labels[LABEL_WORKSPACE]?.let { ingress?.remove(it) }
                }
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
        const val RUN_AS = "root-userns-v1"

        /** 目录布局版本；挂载或初始化规则变化时递增，旧容器会在下次使用时按新规范重建。 */
        const val LAYOUT_VERSION = "single-root-v2"

        /**
         * 一次性把容器目录规范落到磁盘：
         * 容器内的文件统一归 root 所有（映射到宿主后是同一个命名空间 UID），
         * 宿主控制面的访问靠卷目录上的 ACL 默认项继承，因此这里只补组写位与 setgid。
         * 目录可能先由宿主创建、容器无权改属主，所以每条调整都允许失败。
         */
        val WORKSPACE_LAYOUT_SCRIPT = listOf(
            "set -e",
            "command -v umask >/dev/null 2>&1 && umask 002 || true",
            "mkdir -p /workspace/.minibot/skills /workspace/.minibot/outputs /workspace/.minibot/tmp /workspace/.minibot/prompts",
            "chown -R 0:0 /workspace/.minibot 2>/dev/null || true",
            "chmod 2775 /workspace/.minibot 2>/dev/null || true",
            "chmod 2775 /workspace/.minibot/skills /workspace/.minibot/outputs /workspace/.minibot/tmp /workspace/.minibot/prompts 2>/dev/null || true",
            "mkdir -p /root/.minibot/skills",
            "chmod 2775 /root/.minibot/skills 2>/dev/null || true",
            "printf 'umask 002\\n' > /etc/profile.d/minibot-umask.sh",
            "chmod 644 /etc/profile.d/minibot-umask.sh",
        ).joinToString("\n")
    }
}
