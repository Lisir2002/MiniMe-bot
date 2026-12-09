package com.minibot.control.container

import kotlinx.serialization.Serializable

enum class ContainerKind {
    LOCAL,
    CLOUD,
}

enum class ContainerPhase {
    PROVISIONING,
    RUNNING,
    STOPPING,
    STOPPED,
    ARCHIVED,
    ERROR,
    DELETING,
}

@Serializable
data class ResourcePolicy(
    val cpuCores: Double? = null,
    val memoryMb: Long? = null,
    val diskMb: Long? = null,
)

@Serializable
data class PackageSpec(
    val ecosystem: String,
    val name: String,
    val version: String? = null,
)

@Serializable
data class ContainerProfile(
    val id: String,
    val kind: ContainerKind,
    val name: String,
    val imageRef: String,
    val imageDigest: String?,
    val resourcePolicy: ResourcePolicy,
    val components: List<String>,
    val packages: List<PackageSpec>,
    val createdAt: String,
)

@Serializable
data class ContainerInstance(
    val id: String,
    val profileId: String,
    val containerId: String?,
    val phase: ContainerPhase,
    val pinned: Boolean,
    val lastActivityAt: String?,
    val lastError: String?,
)

@Serializable
data class ContainerActivity(
    val activeTurns: Int = 0,
    val activeTerminals: Int = 0,
    val pendingApprovals: Int = 0,
    val pinned: Boolean = false,
)

@Serializable
data class ContainerSummary(
    val profile: ContainerProfile,
    val instance: ContainerInstance,
    val activity: ContainerActivity,
)

data class VolumeLayout(
    val root: String,
    val workspace: String,
    val minibotHome: String,
    val toolLogs: String,
)

data class CreateContainerSpec(
    val profileId: String,
    val name: String,
    val imageRef: String,
    val workspaceHostPath: String,
    val minibotHomeHostPath: String,
    val toolLogsHostPath: String,
    val labels: Map<String, String>,
    val environment: Map<String, String>,
    val resourcePolicy: ResourcePolicy,
    /** 容器内执行用户；工作区容器用 root，普通容器沿用镜像默认的非特权用户。 */
    val user: String = "minibot",
    /** 工作区在容器内的主挂载点，默认是共享的 /workspace。 */
    val workspaceTargetPath: String = "/workspace",
    /** 可选的工作区别名挂载点；用于同时保留 `/workspace` 工作区根和 `/workspace/<name>` 旧路径。 */
    val workspaceAliasPath: String? = null,
    /** 是否挂载 profile 级 .minibot 配置；工作区容器不挂载，避免共享运行态。 */
    val mountProfileHome: Boolean = true,
    /** 是否只读挂载工具日志；工作区容器不挂载，日志仍由控制面写宿主目录。 */
    val mountToolLogs: Boolean = true,
    /** 全局技能目录的宿主路径；挂到容器 root 的 `~/.minibot/skills`，让技能附带脚本可用。 */
    val profileSkillsHostPath: String = "",
    /** 是否只读挂载全局技能目录；工作区容器挂载，项目技能仍来自 `/workspace/.minibot/skills`。 */
    val mountProfileSkills: Boolean = false,
)

data class DockerContainerState(
    val id: String,
    val running: Boolean,
    val status: String,
    val labels: Map<String, String>,
)

data class DockerExecResult(
    val exitCode: Int,
    val durationMs: Long,
    val timedOut: Boolean,
)

interface DockerEngine {
    fun pullImage(imageRef: String)

    fun createContainer(spec: CreateContainerSpec): String

    fun startContainer(containerId: String)

    fun stopContainer(containerId: String, timeoutSeconds: Int = 10)

    fun removeContainer(containerId: String, removeVolumes: Boolean = false)

    fun inspectContainer(containerId: String): DockerContainerState?

    fun listManagedContainers(labelKey: String, labelValue: String): List<DockerContainerState>

    fun exec(
        containerId: String,
        command: String,
        cwd: String?,
        timeoutMs: Long,
        user: String? = null,
        onChunk: (stream: String, chunk: ByteArray) -> Unit,
    ): DockerExecResult

    /** 打开一个持续交互的容器内 shell，供云端 terminal 使用。 */
    fun openInteractiveExec(
        containerId: String,
        cwd: String?,
        onOutput: (stream: String, chunk: ByteArray) -> Unit,
        user: String? = null,
    ): InteractiveExec
}
