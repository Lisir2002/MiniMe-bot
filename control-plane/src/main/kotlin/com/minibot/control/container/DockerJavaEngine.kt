package com.minibot.control.container

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.api.model.AccessMode
import com.github.dockerjava.api.model.AuthConfig
import com.github.dockerjava.api.model.Bind
import com.github.dockerjava.api.model.Capability
import com.github.dockerjava.api.model.ExposedPort
import com.github.dockerjava.api.model.HostConfig
import com.github.dockerjava.api.model.LogConfig
import com.github.dockerjava.api.model.PortBinding
import com.github.dockerjava.api.model.Ports
import com.github.dockerjava.api.model.RestartPolicy
import com.github.dockerjava.api.model.Ulimit
import com.github.dockerjava.api.model.Volume
import com.github.dockerjava.core.DefaultDockerClientConfig
import com.github.dockerjava.core.DockerClientImpl
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient
import com.github.dockerjava.transport.DockerHttpClient
import java.time.Duration

class DockerJavaEngine(
    dockerHost: String = "unix:///var/run/docker.sock",
    private val registryHost: String? = null,
    private val registryUsername: String? = null,
    private val registryToken: String? = null,
) : DockerEngine, AutoCloseable {
    private val dockerConfig = DefaultDockerClientConfig.createDefaultConfigBuilder()
        .withDockerHost(dockerHost)
        .build()

    private val httpClient: DockerHttpClient = ApacheDockerHttpClient.Builder()
        .dockerHost(dockerConfig.dockerHost)
        .sslConfig(dockerConfig.sslConfig)
        .maxConnections(100)
        .connectionTimeout(Duration.ofSeconds(30))
        .responseTimeout(Duration.ofSeconds(60))
        .build()

    private val client: DockerClient = DockerClientImpl.getInstance(dockerConfig, httpClient)

    override fun pullImage(imageRef: String) {
        try {
            val command = client.pullImageCmd(imageRef)
            registryAuthFor(imageRef)?.let { command.withAuthConfig(it) }
            command.start().awaitCompletion()
        } catch (error: Exception) {
            throw DockerEngineException("Failed to pull image $imageRef", error)
        }
    }

    /**
     * 把镜像固定到具体内容。
     *
     * 仓库摘要（`repo@sha256:...`）优先；某些镜像没有仓库摘要，例如 `docker save` 再 `docker load`
     * 之后镜像不再绑定仓库，此时退回镜像 ID。两者都是不可变引用，创建容器时直接可用。
     */
    override fun imageDigest(imageRef: String): String? {
        return try {
            val image = client.inspectImageCmd(imageRef).exec()
            image.repoDigests?.firstOrNull { it.contains("@sha256:") }
                ?: image.id?.takeIf { it.isNotBlank() }
        } catch (error: Exception) {
            null
        }
    }

    override fun createContainer(spec: CreateContainerSpec): String {
        try {
            val binds = buildList {
                add(Bind(spec.workspaceHostPath, Volume(spec.workspaceTargetPath)))
                spec.workspaceAliasPath?.takeIf { it.isNotBlank() }?.let { alias ->
                    add(Bind(spec.workspaceHostPath, Volume(alias)))
                }
                // 配置目录跟着运行身份走：容器以 root 运行时 HOME 是 /root，
                // 挂到 /home/minibot/.minibot 会变成一份谁都不读的死目录。
                if (spec.mountProfileHome) add(Bind(spec.minibotHomeHostPath, Volume("/root/.minibot")))
                if (spec.mountToolLogs) add(Bind(spec.toolLogsHostPath, Volume("/root/.minibot/logs"), AccessMode.ro))
                if (spec.mountProfileSkills && spec.profileSkillsHostPath.isNotBlank()) {
                    // 读写挂载：全局技能由模型或设置页安装后必须立刻落盘，设置页才能读到。
                    // 只读挂载会让“安装全局技能”写到工作区里，表现为装完在全局列表里看不到。
                    add(Bind(spec.profileSkillsHostPath, Volume("/root/.minibot/skills")))
                }
            }

            val hostConfig = HostConfig.newHostConfig()
                .withBinds(binds)
                .withRestartPolicy(RestartPolicy.unlessStoppedRestart())
                .withPidsLimit(spec.hardening.pidsLimit)
                .withShmSize(spec.hardening.shmSizeBytes)
                .withUlimits(
                    listOf(
                        Ulimit("nofile", spec.hardening.noFileSoft, spec.hardening.noFileHard),
                        Ulimit("nproc", spec.hardening.nprocSoft, spec.hardening.nprocHard),
                    ),
                )
                .withLogConfig(
                    LogConfig(
                        LogConfig.LoggingType.JSON_FILE,
                        mapOf(
                            "max-size" to spec.hardening.logMaxSize,
                            "max-file" to spec.hardening.logMaxFiles.toString(),
                        ),
                    ),
                )
                .also { config ->
                    val memoryMb = spec.resourcePolicy.memoryMb ?: spec.hardening.fallbackMemoryMb
                    config.withMemory(memoryMb * 1024L * 1024L)
                    // 与内存上限相等即禁止换出：宿主本身没有 swap，允许容器换出只会把 OOM 变成长时间卡顿。
                    config.withMemorySwap(memoryMb * 1024L * 1024L)
                    spec.resourcePolicy.cpuCores?.let {
                        config.withNanoCPUs((it * 1_000_000_000.0).toLong())
                    }
                    if (spec.hardening.dropAllCapabilities) {
                        config.withCapDrop(Capability.ALL)
                        val capabilities = spec.hardening.capabilities
                            .mapNotNull { name -> runCatching { Capability.valueOf(name) }.getOrNull() }
                            .toTypedArray()
                        if (capabilities.isNotEmpty()) config.withCapAdd(*capabilities)
                    }
                    // 对外发布只绑宿主回环：公网入口统一交给反向代理，容器不会直接暴露在公网上。
                    spec.publishedContainerPort?.let { port ->
                        config.withPortBindings(
                            PortBinding(Ports.Binding("127.0.0.1", "0"), ExposedPort.tcp(port)),
                        )
                    }
                }

            val command = client.createContainerCmd(spec.imageRef)
                .withName(spec.name)
                .withLabels(spec.labels)
                .withEnv(spec.environment.map { (key, value) -> "$key=$value" })
                .withWorkingDir("/workspace")
                .withUser(spec.user)
                .withHostConfig(hostConfig)
                .withTty(false)
                .withStdinOpen(false)
            spec.publishedContainerPort?.let { port ->
                command.withExposedPorts(ExposedPort.tcp(port))
            }
            return command.exec().id
        } catch (error: Exception) {
            throw DockerEngineException("Failed to create container ${spec.name}", error)
        }
    }

    override fun publishedHostPort(containerId: String, containerPort: Int): Int? {
        return try {
            val response = client.inspectContainerCmd(containerId).exec()
            val bindings = response.networkSettings?.ports?.bindings
                ?.entries
                ?.firstOrNull { it.key.port == containerPort }
                ?.value
                ?.firstOrNull()
                ?.hostPortSpec
            bindings?.toIntOrNull()
        } catch (error: Exception) {
            if (isNotFound(error)) null else throw DockerEngineException("Failed to inspect ports of $containerId", error)
        }
    }

    override fun startContainer(containerId: String) {
        try {
            client.startContainerCmd(containerId).exec()
        } catch (error: Exception) {
            throw DockerEngineException("Failed to start container $containerId", error)
        }
    }

    override fun stopContainer(containerId: String, timeoutSeconds: Int) {
        try {
            client.stopContainerCmd(containerId)
                .withTimeout(timeoutSeconds)
                .exec()
        } catch (error: Exception) {
            throw DockerEngineException("Failed to stop container $containerId", error)
        }
    }

    override fun removeContainer(containerId: String, removeVolumes: Boolean) {
        try {
            client.removeContainerCmd(containerId)
                .withRemoveVolumes(removeVolumes)
                .withForce(true)
                .exec()
        } catch (error: Exception) {
            throw DockerEngineException("Failed to remove container $containerId", error)
        }
    }

    override fun inspectContainer(containerId: String): DockerContainerState? {
        return try {
            val response = client.inspectContainerCmd(containerId).exec()
            DockerContainerState(
                id = response.id ?: containerId,
                running = response.state?.running == true,
                status = response.state?.status ?: "unknown",
                labels = response.config?.labels ?: emptyMap(),
            )
        } catch (error: Exception) {
            if (isNotFound(error)) null else throw DockerEngineException("Failed to inspect container $containerId", error)
        }
    }

    override fun listManagedContainers(labelKey: String, labelValue: String): List<DockerContainerState> {
        return try {
            client.listContainersCmd()
                .withShowAll(true)
                .withLabelFilter(mapOf(labelKey to labelValue))
                .exec()
                .map { container ->
                    DockerContainerState(
                        id = container.id,
                        running = container.state == "running",
                        status = container.state ?: "unknown",
                        labels = container.labels ?: emptyMap(),
                    )
                }
        } catch (error: Exception) {
            throw DockerEngineException("Failed to list managed containers", error)
        }
    }

    override fun exec(
        containerId: String,
        command: String,
        cwd: String?,
        timeoutMs: Long,
        user: String?,
        turnTag: String?,
        onChunk: (stream: String, chunk: ByteArray) -> Unit,
    ): DockerExecResult {
        return try {
            // 统一 umask：容器内以 root 写入的文件默认 644，宿主控制面（minibot 组）改不动，
            // 设置页编辑模型装好的技能就会报没权限。组写位让两边都能读写同一份文件。
            val wrapped = "umask 002 2>/dev/null; $command"
            client.execInContainer(containerId, wrapped, cwd, timeoutMs, user, turnTag, onChunk)
        } catch (error: Exception) {
            throw DockerEngineException("Failed to execute command in $containerId", error)
        }
    }

    override fun openInteractiveExec(
        containerId: String,
        cwd: String?,
        onOutput: (stream: String, chunk: ByteArray) -> Unit,
        user: String?,
    ): InteractiveExec = try {
        client.openInteractiveExec(containerId, cwd, onOutput, user)
    } catch (error: Exception) {
        throw DockerEngineException("Failed to open interactive exec in $containerId", error)
    }

    override fun openStdioProcess(
        containerId: String,
        command: List<String>,
        environment: Map<String, String>,
        cwd: String?,
        user: String?,
        onStdout: (ByteArray) -> Unit,
        onStderr: (ByteArray) -> Unit,
    ): StdioProcess = try {
        client.openStdioProcess(containerId, command, environment, cwd, user, onStdout, onStderr)
    } catch (error: Exception) {
        throw DockerEngineException("Failed to open stdio process in $containerId", error)
    }

    override fun close() {
        client.close()
    }

    private fun registryAuthFor(imageRef: String): AuthConfig? {
        return buildRegistryAuth(imageRef, registryHost, registryUsername, registryToken)
    }

    private fun isNotFound(error: Exception): Boolean {
        return error.message?.contains("No such container", ignoreCase = true) == true ||
            error.message?.contains("not found", ignoreCase = true) == true
    }
}

internal fun buildRegistryAuth(
    imageRef: String,
    registryHost: String?,
    registryUsername: String?,
    registryToken: String?,
): AuthConfig? {
    val host = registryHost?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    val username = registryUsername?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val token = registryToken?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val normalizedRef = imageRef.trim().lowercase()
    if (!normalizedRef.startsWith("$host/")) return null
    if (normalizedRef.substringAfter("$host/").startsWith("/")) return null
    return AuthConfig()
        .withUsername(username)
        .withPassword(token)
        .withRegistryAddress(host)
}
