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
    /** 归档时间；非空表示容器已归档，记录与卷仍在，可恢复到保留期结束。 */
    val archivedAt: String? = null,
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
    /** 暂停原因：手动暂停为空，空闲自动暂停记为 idle。 */
    val pauseReason: String? = null,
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

/**
 * 容器的运行时约束。
 *
 * 资源额度（CPU、内存）由 [ResourcePolicy] 控制，这里管的是同一层里那些"出问题会拖垮宿主"的
 * 维度：PID 数量、文件句柄、共享内存、能力集与日志体积。缺省值按"允许在容器内自由装包、
 * 以 root 运行、可对外提供服务"的前提调过，凡是会阻断 apt/pip/npm 的收紧都没放进来。
 */
data class HardeningPolicy(
    /** 单容器进程数上限；宿主总上限两万多，不设任何一个失控递归就能把整机 PID 打满。 */
    val pidsLimit: Long = 2_048,
    /** /dev/shm 大小；默认 64MB，浏览器类和无头渲染进程会因此崩溃。 */
    val shmSizeBytes: Long = 512L * 1024 * 1024,
    /** 先清空默认能力集，再按白名单加回；保留默认集等于留下 setuid 提权路径。 */
    val dropAllCapabilities: Boolean = true,
    val capabilities: List<String> = DEFAULT_CAPABILITIES,
    val noFileSoft: Long = 8_192,
    val noFileHard: Long = 16_384,
    val nprocSoft: Long = 2_048,
    val nprocHard: Long = 4_096,
    val logMaxSize: String = "10m",
    val logMaxFiles: Int = 3,
    /**
     * 未显式声明内存额度时的兜底值。
     *
     * 容器不设上限等于让一个工作区可以吃掉整台宿主的内存，宿主没有 swap，
     * 实际表现是 PostgreSQL 与控制面被内核直接杀掉。
     */
    val fallbackMemoryMb: Long = 2_048,
) {
    companion object {
        /**
         * 装包与建服务需要的能力：改属主、越过读写位、接管属主、切身份、建特殊文件、
         * 原始套接字、绑低端口、chroot 安装脚本。缺任何一项都会让部分包安装失败。
         */
        val DEFAULT_CAPABILITIES = listOf(
            "CHOWN",
            "DAC_OVERRIDE",
            "FOWNER",
            "SETUID",
            "SETGID",
            "MKNOD",
            "NET_RAW",
            "NET_BIND_SERVICE",
            "SYS_CHROOT",
        )
    }
}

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
    val hardening: HardeningPolicy = HardeningPolicy(),
    /** 容器内执行用户；云端统一 root，组固定 1000 以便宿主控制面改写 AI 产物。 */
    val user: String = "0:1000",
    /** 需要对外发布的容器内端口；为空表示不发布，容器不监听任何宿主端口。 */
    val publishedContainerPort: Int? = null,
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

    /**
     * 读取本地镜像的不可变引用，用于把容器固定在具体内容上。
     *
     * 返回形如 `repo@sha256:...` 的仓库摘要；镜像没有仓库摘要（例如 `docker save` 之后重新
     * `load` 的镜像）时返回镜像 ID。两者都能直接用于创建容器，同名标签被覆盖也不会换运行时。
     */
    fun imageDigest(imageRef: String): String? = null

    fun createContainer(spec: CreateContainerSpec): String

    /**
     * 查询已发布端口在宿主侧实际绑定的端口号。
     *
     * 容器创建时宿主端口由 Docker 随机分配，创建之后才知道具体值；默认实现返回 null，
     * 让只关心容器生命周期的实现不必实现端口查询。
     */
    fun publishedHostPort(containerId: String, containerPort: Int): Int? = null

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
        /** 轮次标记：会在容器里留下 pidfile，供重启后判断命令是否仍在执行。 */
        turnTag: String? = null,
        onChunk: (stream: String, chunk: ByteArray) -> Unit,
    ): DockerExecResult

    /** 打开一个持续交互的容器内 shell，供云端 terminal 使用。 */
    fun openInteractiveExec(
        containerId: String,
        cwd: String?,
        onOutput: (stream: String, chunk: ByteArray) -> Unit,
        user: String? = null,
    ): InteractiveExec

    /**
     * 打开长期 stdio 进程（插件运行时）：命令直接 exec，不经 shell；stdin/stdout 都是活管道。
     * 不支持的实现直接抛异常，插件子系统会把"引擎不支持"讲清楚，而不是静默失败。
     */
    fun openStdioProcess(
        containerId: String,
        command: List<String>,
        environment: Map<String, String> = emptyMap(),
        cwd: String? = null,
        user: String? = null,
        onStdout: (ByteArray) -> Unit,
        onStderr: (ByteArray) -> Unit,
    ): StdioProcess = throw UnsupportedOperationException("stdio exec is not supported by this engine")
}
