package com.minibot.control.container

import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.Serializable

data class ContainerError(
    val code: String,
    val message: String,
    val status: Int,
)

class ContainerException(val error: ContainerError) : RuntimeException(error.message)

interface ContainerService {
    fun deploy(request: DeployContainerRequest): ContainerSummary
    fun list(): List<ContainerSummary>
    fun get(profileId: String): ContainerSummary
    fun ensureRunning(profileId: String): ContainerSummary
    fun stop(profileId: String): ContainerSummary
    fun deleteInstance(profileId: String): ContainerSummary
    fun archive(profileId: String, confirm: Boolean): ContainerSummary
    /** 把归档的容器恢复到可用状态；记录与卷在保留期内都还在，恢复只是撤销归档标记。 */
    fun restore(profileId: String): ContainerSummary
    /** 彻底销毁：删容器、删记录、删卷。必须手动输入容器名作为确认。 */
    fun purge(profileId: String, confirmName: String): ContainerSummary
    fun setPinned(profileId: String, pinned: Boolean): ContainerSummary
    fun reconcile()

    /** 空闲暂停：把长时间没有活动的运行中容器停下，下次使用时自动拉起。 */
    fun pauseIdle(profileId: String, idleSince: String): Boolean

    /**
     * 判断某个轮次在容器里是否还有命令在执行。
     *
     * 控制面重启不会连带杀掉容器内的进程，重启后直接续跑同一轮次会让非幂等命令
     * （git push、rm、部署脚本）被执行第二遍，所以续跑前先问一句。
     */
    fun isTurnExecAlive(profileId: String, turnId: String): Boolean
}

class ContainerManager(
    private val engine: DockerEngine,
    private val store: ContainerStore,
    private val volumes: VolumeManager,
    private val serverId: String,
) : ContainerService {
    private val logger = org.slf4j.LoggerFactory.getLogger(ContainerManager::class.java)
    private val profileLocks = ConcurrentHashMap<String, ReentrantLock>()
    /** 由 Main 在构造完工作区容器管理器后注入，用于停容器和归档时一起清理。 */
    var workspaceContainers: WorkspaceContainerManager? = null

    override fun deploy(request: DeployContainerRequest): ContainerSummary {
        validateDeployRequest(request)
        val profileId = UUID.randomUUID().toString()
        val layout = volumes.ensure(profileId)
        val profile = ContainerProfile(
            id = profileId,
            kind = ContainerKind.CLOUD,
            name = request.name.trim(),
            imageRef = request.imageRef.trim(),
            imageDigest = request.imageDigest?.trim()?.takeIf { it.isNotBlank() },
            resourcePolicy = request.resourcePolicy,
            components = request.components,
            packages = request.packages,
            createdAt = Instant.now().toString(),
        )
        store.createProfile(profile)

        val instance = ContainerInstance(
            id = UUID.randomUUID().toString(),
            profileId = profileId,
            containerId = null,
            phase = ContainerPhase.PROVISIONING,
            pinned = request.pinned,
            lastActivityAt = Instant.now().toString(),
            lastError = null,
        )
        store.saveInstance(instance)

        try {
            engine.pullImage(profile.imageRef)
            // 拉取后立刻把镜像钉到具体内容上：同名标签被覆盖时，重建出来的容器仍然是原来那一份。
            val pinned = engine.imageDigest(profile.imageRef)
            if (pinned != null) store.updateImageDigest(profileId, pinned)
            val containerId = engine.createContainer(
                CreateContainerSpec(
                    profileId = profileId,
                    name = containerName(profileId),
                    imageRef = imageReference(store.findProfile(profileId) ?: profile),
                    workspaceHostPath = layout.workspace,
                    minibotHomeHostPath = layout.minibotHome,
                    toolLogsHostPath = layout.toolLogs,
                    labels = labels(profileId),
                    environment = environment(profileId),
                    resourcePolicy = profile.resourcePolicy,
                    user = CONTAINER_USER,
                ),
            )
            store.updateInstance(profileId, ContainerPhase.PROVISIONING, containerId = containerId)
            engine.startContainer(containerId)
            secureContainerHome(containerId)
            store.updateInstance(
                profileId = profileId,
                phase = ContainerPhase.RUNNING,
                containerId = containerId,
            )
            return summary(profile, store.findInstance(profileId))
        } catch (error: Exception) {
            val detail = error.message ?: error::class.simpleName.orEmpty()
            store.updateInstance(
                profileId = profileId,
                phase = ContainerPhase.ERROR,
                lastError = detail,
            )
            // 镜像不存在时给出可操作的错误码，避免 App 只看到笼统的部署失败。
            if (isImageMissing(detail)) {
                throw ContainerException(
                    ContainerError(
                        code = "unsupported_image",
                        message = "Image ${profile.imageRef} is not available in the registry",
                        status = 409,
                    ),
                )
            }
            throw ContainerException(
                ContainerError(
                    code = "container_deploy_failed",
                    message = "Failed to deploy container: $detail",
                    status = 500,
                ),
            )
        }
    }

    /**
     * 收紧镜像自带的 `/home/minibot`，避免工作区身份读到别的历史项目数据。
     *
     * 容器统一以 root 运行后，root 本身不受读写位限制，这一步只作为纵深防护保留：
     * 它挡住的是容器内以其他身份运行的进程，以及后续若把运行身份改回非 root 的情况。
     */
    private fun secureContainerHome(containerId: String) {
        // 权限收紧是幂等的：先看当前模式，已经是 700 就不动。这样重启后不需要记"哪些容器加固过"，
        // 也避免把一份只在进程内存里的状态当成事实。
        val result = runCatching {
            engine.exec(
                containerId = containerId,
                command = SECURE_HOME_SCRIPT,
                cwd = "/",
                timeoutMs = 15_000L,
                user = "0:0",
            ) { _, _ -> }
        }.getOrElse {
            throw ContainerException(
                ContainerError("workspace_isolation_unavailable", "无法收紧容器 home 权限：${it.message.orEmpty()}", 500),
            )
        }
        if (result.exitCode != 0) {
            throw ContainerException(
                ContainerError("workspace_isolation_unavailable", "无法收紧容器 home 权限", 500),
            )
        }
    }

    private fun isImageMissing(detail: String): Boolean {
        val markers = listOf("not found", "manifest unknown", "failed to resolve reference")
        return markers.any { detail.contains(it, ignoreCase = true) }
    }

    override fun list(): List<ContainerSummary> {
        return store.listProfiles().map { profile ->
            summary(profile, store.findInstance(profile.id))
        }
    }

    override fun get(profileId: String): ContainerSummary {
        val profile = store.findProfile(profileId) ?: throw notFound()
        return summary(profile, store.findInstance(profileId))
    }

    override fun ensureRunning(profileId: String): ContainerSummary {
        return profileLock(profileId).withLock {
            val profile = store.findProfile(profileId) ?: throw notFound()
            if (profile.archivedAt != null) {
                throw ContainerException(
                    ContainerError("container_archived", "Container is archived", 409),
                )
            }
            val instance = store.findInstance(profileId)

            // 已经在跑的容器直接复用；这里顺手刷新活动时间，空闲暂停才不会把正在用的容器算进去。
            val existingContainerId = instance?.containerId
            if (instance?.phase == ContainerPhase.RUNNING && existingContainerId != null) {
                val state = engine.inspectContainer(existingContainerId)
                if (state?.running == true) {
                    runCatching { secureContainerHome(existingContainerId) }
                    store.touchActivity(profileId)
                    return@withLock summary(profile, store.findInstance(profileId))
                }
            }

            // 抢跃迁权：拿到 PROVISIONING 的调用方才允许启停或重建。PROVISIONING 表示别的请求
            // 正在拉镜像建容器，直接让调用方稍后重试，避免两个请求各建一个同名容器。
            if (!store.transition(profileId, RESUMABLE_PHASES, ContainerPhase.PROVISIONING)) {
                throw ContainerException(
                    ContainerError("container_busy", "Container is switching state, retry later", 409),
                )
            }

            if (existingContainerId != null) {
                val state = engine.inspectContainer(existingContainerId)
                if (state != null) {
                    if (!state.running) {
                        engine.startContainer(existingContainerId)
                    }
                    runCatching { secureContainerHome(existingContainerId) }
                    store.updateInstance(profileId, ContainerPhase.RUNNING, containerId = existingContainerId)
                    return@withLock summary(profile, store.findInstance(profileId))
                }
            }

            val layout = volumes.ensure(profileId)
            val containerId = engine.createContainer(
                CreateContainerSpec(
                    profileId = profileId,
                    name = containerName(profileId),
                    imageRef = imageReference(profile),
                    workspaceHostPath = layout.workspace,
                    minibotHomeHostPath = layout.minibotHome,
                    toolLogsHostPath = layout.toolLogs,
                    labels = labels(profileId),
                    environment = environment(profileId),
                    resourcePolicy = profile.resourcePolicy,
                    user = CONTAINER_USER,
                ),
            )
            store.saveInstance(
                ContainerInstance(
                    id = instance?.id ?: UUID.randomUUID().toString(),
                    profileId = profileId,
                    containerId = containerId,
                    phase = ContainerPhase.PROVISIONING,
                    pinned = instance?.pinned ?: false,
                    lastActivityAt = Instant.now().toString(),
                    lastError = null,
                ),
            )
            engine.startContainer(containerId)
            secureContainerHome(containerId)
            store.updateInstance(profileId, ContainerPhase.RUNNING, containerId = containerId)
            return@withLock summary(profile, store.findInstance(profileId))
        }
    }

    override fun stop(profileId: String): ContainerSummary {
        return profileLock(profileId).withLock {
            val profile = store.findProfile(profileId) ?: throw notFound()
            val instance = store.findInstance(profileId)
            // 已经停下的容器直接返回：重复点暂停不应该把状态写成"停止中"再写回来。
            if (instance?.phase == ContainerPhase.STOPPED) return@withLock summary(profile, instance)
            if (!store.transition(profileId, STOPPABLE_PHASES, ContainerPhase.STOPPING)) {
                throw ContainerException(
                    ContainerError("container_busy", "Container is switching state, retry later", 409),
                )
            }
            workspaceContainers?.stopAll(profileId, remove = false)
            val containerId = instance?.containerId
            if (containerId != null) {
                store.updateInstance(profileId, ContainerPhase.STOPPING, containerId = containerId)
                try {
                    engine.stopContainer(containerId)
                } catch (error: DockerEngineException) {
                    store.updateInstance(
                        profileId,
                        ContainerPhase.ERROR,
                        containerId = containerId,
                        lastError = error.message,
                    )
                    throw ContainerException(
                        ContainerError("container_stop_failed", error.message ?: "stop failed", 500),
                    )
                }
            }
            store.updateInstance(profileId, ContainerPhase.STOPPED, containerId = containerId)
            summary(profile, store.findInstance(profileId))
        }
    }

    /**
     * 停掉运行实例，容器与卷都保留，下次使用自动拉起。
     *
     * 这个动作对外叫"暂停"：用户点删除实例不会丢文件，真正清除数据只有销毁一条路。
     */
    override fun deleteInstance(profileId: String): ContainerSummary {
        return stop(profileId)
    }

    /**
     * 归档：停并删除容器，保留记录与卷，保留期内可随时恢复。
     *
     * 归档不是销毁。用户归档之后还能从列表里恢复出原来的工作区文件，只有超过保留期
     * 由回收器清掉，或者用户主动销毁，数据才会消失。
     */
    override fun archive(profileId: String, confirm: Boolean): ContainerSummary {
        if (!confirm) {
            throw ContainerException(
                ContainerError("confirmation_required", "Archive requires confirm=true", 400),
            )
        }
        return profileLock(profileId).withLock {
            val profile = store.findProfile(profileId) ?: throw notFound()
            if (profile.archivedAt != null) {
                return@withLock summary(profile, store.findInstance(profileId))
            }
            if (!store.transition(profileId, ARCHIVABLE_PHASES, ContainerPhase.ARCHIVED, lastError = null)) {
                throw ContainerException(
                    ContainerError("container_busy", "Container is switching state, retry later", 409),
                )
            }
            workspaceContainers?.stopAll(profileId, remove = true)
            store.findInstance(profileId)?.containerId?.let { containerId ->
                runCatching { engine.stopContainer(containerId) }
                runCatching { engine.removeContainer(containerId, removeVolumes = false) }
            }
            store.markArchived(profileId, Instant.now().toString())
            summary(store.findProfile(profileId) ?: profile, store.findInstance(profileId))
        }
    }

    override fun restore(profileId: String): ContainerSummary {
        return profileLock(profileId).withLock {
            val profile = store.findProfile(profileId) ?: throw notFound()
            if (profile.archivedAt == null) return@withLock ensureRunning(profileId)
            if (!store.transition(profileId, setOf(ContainerPhase.ARCHIVED), ContainerPhase.STOPPED)) {
                throw ContainerException(
                    ContainerError("container_busy", "Container is switching state, retry later", 409),
                )
            }
            store.clearArchived(profileId)
            // 恢复即拉起：用户点恢复就是为了继续用，让他再点一次启动只会多一步。
            return@withLock ensureRunning(profileId)
        }
    }

    override fun purge(profileId: String, confirmName: String): ContainerSummary {
        val profile = store.findProfile(profileId) ?: throw notFound()
        // 销毁不可撤销，确认必须来自用户手动输入的容器名，避免误触。
        if (confirmName.trim() != profile.name) {
            throw ContainerException(
                ContainerError("confirmation_required", "Type the container name to confirm deletion", 400),
            )
        }
        return profileLock(profileId).withLock {
            val instance = store.findInstance(profileId)
            store.transition(profileId, PURGEABLE_PHASES, ContainerPhase.DELETING)
            workspaceContainers?.stopAll(profileId, remove = true)
            instance?.containerId?.let { containerId ->
                runCatching { engine.stopContainer(containerId) }
                runCatching { engine.removeContainer(containerId, removeVolumes = false) }
            }
            volumes.delete(profileId)
            store.deleteProfile(profileId)
            summary(profile, instance?.copy(phase = ContainerPhase.DELETING))
        }
    }

    override fun pauseIdle(profileId: String, idleSince: String): Boolean {
        return profileLock(profileId).withLock {
            val profile = store.findProfile(profileId) ?: return@withLock false
            if (profile.archivedAt != null) return@withLock false
            val instance = store.findInstance(profileId) ?: return@withLock false
            if (instance.pinned || instance.phase != ContainerPhase.RUNNING) return@withLock false
            // 与回收器的判定再对一次：扫描到现在这段时间里如果容器被用过，就放过它。
            val activity = instance.lastActivityAt
            if (activity != null && activity > idleSince) return@withLock false
            if (!store.transition(profileId, setOf(ContainerPhase.RUNNING), ContainerPhase.STOPPING, pauseReason = PAUSE_REASON_IDLE)) {
                return@withLock false
            }
            instance.containerId?.let { runCatching { engine.stopContainer(it) } }
            store.updateInstance(profileId, ContainerPhase.STOPPED, pauseReason = PAUSE_REASON_IDLE)
            logger.info("Idle pause: profile={} container={}", profileId, instance.containerId)
            true
        }
    }

    override fun setPinned(profileId: String, pinned: Boolean): ContainerSummary {
        val profile = store.findProfile(profileId) ?: throw notFound()
        store.setPinned(profileId, pinned)
        return summary(profile, store.findInstance(profileId))
    }

    override fun isTurnExecAlive(profileId: String, turnId: String): Boolean {
        val containerId = runCatching { store.findInstance(profileId)?.containerId }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return false
        val tag = turnId.filter { it.isLetterOrDigit() || it == '-' }
        if (tag.isBlank()) return false
        val script = """
            f=/tmp/minibot-exec/$tag.pid
            if [ -f ${'$'}f ]; then
              read pid ts < ${'$'}f
              if [ -n "${'$'}pid" ] && kill -0 "${'$'}pid" 2>/dev/null; then
                now=${'$'}(stat -c %Y /proc/${'$'}pid 2>/dev/null || echo 0)
                if [ "${'$'}now" = "${'$'}ts" ]; then echo alive; exit 0; fi
              fi
              echo gone
            else
              echo none
            fi
        """.trimIndent()
        val out = StringBuilder()
        return runCatching {
            engine.exec(
                containerId = containerId,
                command = script,
                cwd = null,
                timeoutMs = 8_000,
                user = null,
                onChunk = { _, chunk -> out.append(String(chunk)) },
            )
            out.toString().contains("alive")
        }.getOrDefault(false)
    }

    override fun reconcile() {
        store.listProfiles().forEach { profile ->
            // 归档的容器已经被删除，再去 inspect 只会把状态改回"已停止"，让归档从列表里消失。
            if (profile.archivedAt != null) return@forEach
            val instance = store.findInstance(profile.id) ?: return@forEach
            val containerId = instance.containerId ?: return@forEach
            val state = engine.inspectContainer(containerId)
            when {
                state == null -> store.updateInstance(profile.id, ContainerPhase.STOPPED, containerId = containerId)
                state.running -> store.updateInstance(profile.id, ContainerPhase.RUNNING, containerId = containerId)
                else -> store.updateInstance(profile.id, ContainerPhase.STOPPED, containerId = containerId)
            }
        }
    }

    /**
     * 把 profile 里的镜像引用解析成创建容器时用的引用。
     *
     * 记录里存的是仓库摘要（`repo@sha256:...`）时优先用它，这样同名标签被重新推送也不会
     * 换掉运行时；只拿到镜像 ID 或什么都没探测到时退回原始引用。
     */
    private fun imageReference(profile: ContainerProfile): String {
        val digest = profile.imageDigest?.trim().orEmpty()
        return if (digest.contains("@sha256:")) digest else profile.imageRef
    }

    private fun summary(profile: ContainerProfile, instance: ContainerInstance?): ContainerSummary {
        return ContainerSummary(
            profile = profile,
            instance = instance ?: ContainerInstance(
                id = "",
                profileId = profile.id,
                containerId = null,
                phase = ContainerPhase.ERROR,
                pinned = false,
                lastActivityAt = null,
                lastError = "missing instance record",
            ),
            activity = ContainerActivity(pinned = instance?.pinned == true),
        )
    }

    private fun profileLock(profileId: String): ReentrantLock {
        return profileLocks.computeIfAbsent(profileId) { ReentrantLock() }
    }

    private fun labels(profileId: String): Map<String, String> = mapOf(
        "minibot.managed" to "true",
        "minibot.kind" to "CLOUD",
        "minibot.profile" to profileId,
        "minibot.server" to serverId,
    )

    private fun environment(profileId: String): Map<String, String> = mapOf(
        "HOME" to "/home/minibot",
        "MINIBOT_PROFILE_ID" to profileId,
        "MINIBOT_SERVER_ID" to serverId,
    )

    private fun containerName(profileId: String): String {
        return "minibot-${profileId.replace("-", "").take(20)}"
    }

    private fun notFound(): ContainerException = ContainerException(
        ContainerError("container_not_found", "Container profile not found", 404),
    )

    private fun validateDeployRequest(request: DeployContainerRequest) {
        val name = request.name.trim()
        if (name.length !in 1..64) {
            throw ContainerException(
                ContainerError("invalid_name", "Container name must be 1-64 characters", 400),
            )
        }
        val image = request.imageRef.trim()
        if (image.isBlank() || image.length > 255 || image.any { it.isWhitespace() }) {
            throw ContainerException(
                ContainerError("invalid_image", "A valid image reference is required", 400),
            )
        }
        if (request.resourcePolicy.cpuCores != null && request.resourcePolicy.cpuCores <= 0.0) {
            throw ContainerException(
                ContainerError("invalid_resource", "cpuCores must be positive", 400),
            )
        }
        if (request.resourcePolicy.memoryMb != null && request.resourcePolicy.memoryMb <= 0) {
            throw ContainerException(
                ContainerError("invalid_resource", "memoryMb must be positive", 400),
            )
        }
        request.packages.forEach { packageSpec ->
            if (packageSpec.ecosystem !in ALLOWED_ECOSYSTEMS) {
                throw ContainerException(
                    ContainerError("unsupported_ecosystem", "Unsupported package ecosystem: ${packageSpec.ecosystem}", 400),
                )
            }
            if (!PACKAGE_NAME.matches(packageSpec.name)) {
                throw ContainerException(
                    ContainerError("invalid_package", "Invalid package name: ${packageSpec.name}", 400),
                )
            }
            val version = packageSpec.version
            if (version != null && !PACKAGE_VERSION.matches(version)) {
                throw ContainerException(
                    ContainerError("invalid_package", "Invalid package version: $version", 400),
                )
            }
        }
    }

    private companion object {
        /**
         * 云端容器统一以 root 身份运行，组固定 1000。
         *
         * 组号不是随手写的：容器内新建文件的属主是 `root:1000`，而宿主控制面进程属于 1000 组，
         * 配合 exec 统一设置的 `umask 002`，设置页与文件接口才能改写 AI 生成的文件。
         * 只把用户改成 root、组仍留 0 会让所有 AI 产物对控制面只读。
         */
        const val CONTAINER_USER = "0:1000"

        /** 空闲自动暂停的标记；界面据此显示"因长时间未使用已暂停"。 */
        const val PAUSE_REASON_IDLE = "idle"

        /**
         * 权限收紧脚本保持幂等：模式已经是 700 就跳过。
         *
         * 把"加固过没有"记在进程内存里，重启就要对一个容器重复执行；记在库里又变成一张
         * 只存一个布尔值的表。直接看文件系统当前状态最省事。
         */
        const val SECURE_HOME_SCRIPT =
            "if [ -e /home/minibot ]; then [ \"$(stat -c %a /home/minibot 2>/dev/null)\" = \"700\" ] || chmod 700 /home/minibot; fi"

        /** 可以重新拉起的阶段：已停、出错，以及库里写着运行但容器实际已不在的漂移状态。 */
        val RESUMABLE_PHASES = setOf(ContainerPhase.STOPPED, ContainerPhase.ERROR, ContainerPhase.RUNNING)

        /** 可以暂停的阶段；正在装东西的容器不打断，正在归档或销毁的也不重复操作。 */
        val STOPPABLE_PHASES = setOf(ContainerPhase.RUNNING, ContainerPhase.ERROR)

        /** 除归档和销毁之外都能归档。 */
        val ARCHIVABLE_PHASES = setOf(
            ContainerPhase.PROVISIONING,
            ContainerPhase.RUNNING,
            ContainerPhase.STOPPING,
            ContainerPhase.STOPPED,
            ContainerPhase.ERROR,
        )

        /** 归档的容器也能直接销毁。 */
        val PURGEABLE_PHASES = ContainerPhase.entries.toSet()

        val ALLOWED_ECOSYSTEMS = setOf(
            "apt", "apk", "npm", "pnpm", "yarn", "pip", "uv",
            "cargo", "gem", "composer", "go",
        )
        val PACKAGE_NAME = Regex("^[A-Za-z0-9@._+~\\-\\[\\]]{1,128}$")
        val PACKAGE_VERSION = Regex("^[A-Za-z0-9._+~^<>=|*!\\-]{1,64}$")
    }
}

@Serializable
data class DeployContainerRequest(
    val name: String,
    val imageRef: String,
    val imageDigest: String? = null,
    val resourcePolicy: ResourcePolicy = ResourcePolicy(),
    val components: List<String> = emptyList(),
    val packages: List<PackageSpec> = emptyList(),
    val pinned: Boolean = false,
)
