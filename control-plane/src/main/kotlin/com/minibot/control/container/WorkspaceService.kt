package com.minibot.control.container

import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.sql.DataSource
import org.slf4j.LoggerFactory

@Serializable
data class WorkspaceRecord(
    val id: String,
    val profileId: String,
    val name: String,
    /** 容器内路径，固定 `/workspace`：一个容器只挂载当前工作区。 */
    val rootPath: String,
    /** 宿主卷里承载该工作区的目录名；与 name 分离，改名时才能安全迁移目录。 */
    val dirName: String,
    val isDefault: Boolean,
    val createdAt: String,
    /** 是否允许从外网访问该工作区里启动的服务。 */
    val publishEnabled: Boolean = false,
    /** 用户在容器内监听的端口；发布开关打开时才有值。 */
    val publishedContainerPort: Int? = null,
    /** 反向代理在本机转发用的端口，由控制面从端口池分配。 */
    val publishedHostPort: Int? = null,
    /** 对外可访问地址，由 API 层按入口域名拼出，供客户端直接展示。 */
    val publicUrl: String? = null,
)

@Serializable
data class CreateWorkspaceRequest(
    val name: String,
)

@Serializable
data class UpdateWorkspaceRequest(
    val name: String? = null,
)

/**
 * 工作区是容器里 `/workspace` 下的一个真实目录，也是会话绑定的对象。
 *
 * - 新容器初始化时创建默认工作区 `cloud-file`；
 * - 旧版本只有一个名为 `default`、根路径就是 `/workspace` 的工作区。升级时把它改名为
 *   `legacy`，把根目录里的历史文件整体挪进 `/workspace/legacy`，但保留原工作区 id，
 *   这样已有会话不需要改绑定；
 * - 所有路径都限制在 `/workspace` 子树内，容器系统目录不从这里暴露。
 */
/** 工作区工具进程使用的独立身份；同一容器内不同工作区不共享。 */
data class WorkspaceSandboxIdentity(val uid: Int, val gid: Int) {
    val userSpec: String get() = "$uid:$gid"
}

class WorkspaceService(
    private val dataSource: DataSource,
    private val volumes: VolumeManager,
) {
    private val initialized = ConcurrentHashMap.newKeySet<String>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val sandboxPrepared = ConcurrentHashMap.newKeySet<String>()
    private val sandboxLocks = ConcurrentHashMap<String, Any>()
    private val logger = LoggerFactory.getLogger(WorkspaceService::class.java)
    /** 目录清理可能包含成千上万个文件，放到后台线程，避免删除接口把 Ktor 线程和 App 请求拖到来不及响应。 */
    private val cleanupExecutor = Executors.newSingleThreadExecutor { runner ->
        Thread(runner, "workspace-cleanup").apply { isDaemon = true }
    }

    fun list(profileId: String): List<WorkspaceRecord> {
        initialize(profileId)
        return queryWorkspaces(profileId)
            .sortedWith(compareByDescending<WorkspaceRecord> { it.isDefault }.thenBy { it.name.lowercase() })
    }

    fun ensureDefault(profileId: String): WorkspaceRecord {
        initialize(profileId)
        return queryWorkspaces(profileId).firstOrNull { it.isDefault }
            ?: queryWorkspaces(profileId).firstOrNull { it.name == DEFAULT_NAME }
            ?: throw workspaceError("workspace_default_missing", "Default workspace is missing", 500)
    }

    fun create(profileId: String, rawName: String): WorkspaceRecord {
        initialize(profileId)
        val name = normalizeName(rawName)
        val existing = queryWorkspaces(profileId)
        if (existing.any { it.name == name }) {
            throw workspaceError("workspace_exists", "Workspace already exists: $name", 409)
        }
        val root = volumeRoot(profileId)
        val dir = root.resolve(name).normalize()
        if (!dir.startsWith(root)) throw workspaceError("invalid_workspace", "Invalid workspace path", 400)
        // 目录已存在时表示把 `/workspace` 下已有目录注册为工作区，不覆盖内容。
        Files.createDirectories(dir)
        VolumePermissions.grant(dir)
        val id = UUID.randomUUID().toString()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO workspaces (id, profile_id, name, root_path, dir_name, is_default)
                VALUES (?, ?, ?, ?, ?, false)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(id))
                statement.setObject(2, UUID.fromString(profileId))
                statement.setString(3, name)
                statement.setString(4, WORKSPACE_ROOT)
                statement.setString(5, name)
                statement.executeUpdate()
            }
        }
        return find(profileId, id) ?: throw workspaceError("workspace_create_failed", "Workspace was not persisted", 500)
    }

    /**
     * 把工作区文件树收进一个独立 UID 的沙箱视图。
     *
     * `/workspace` 保留 0711，只允许穿过；同层其它工作区一律 0700，当前工作区通过 ACL 授予独立
     * UID 读写权限。工具进程用这个 UID 启动后，无法列出或进入兄弟工作区，但宿主控制面仍以
     * 原所有者身份读写，不影响上传、预览和分享。
     */
    fun prepareSandbox(profileId: String, workspaceId: String): WorkspaceSandboxIdentity {
        val key = "$profileId:$workspaceId"
        val identity = sandboxIdentity(workspaceId)
        if (key in sandboxPrepared) return identity
        val lock = sandboxLocks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            if (key in sandboxPrepared) return identity
            val workspace = resolve(profileId, workspaceId)
            // UID 哈希碰撞会让两个工作区共享同一身份和 ACL，直接拒绝而不是静默共用。
            if (queryWorkspaces(profileId).any { it.id != workspaceId && sandboxIdentity(it.id).uid == identity.uid }) {
                throw workspaceError("workspace_isolation_unavailable", "工作区身份冲突，请调整工作区后重试", 500)
            }
            val volumeRoot = volumeRoot(profileId)
            // 父目录只允许穿过不允许列举；每个工作区根目录只允许本工作区身份进入。
            Files.setPosixFilePermissions(volumeRoot, PosixFilePermissions.fromString("rwx--x--x"))
            val currentRoot = hostDir(profileId, workspace)
            Files.newDirectoryStream(volumeRoot).use { stream ->
                stream.forEach { child ->
                    if (Files.isDirectory(child) && child.toAbsolutePath().normalize() != currentRoot) {
                        // 只收紧 group/other，不动 ACL mask；否则会把同时在跑的其他工作区身份权限一起抹掉。
                        runAcl(listOf("setfacl", "-m", "g::---,o::---", child.toString()), required = true)
                    }
                }
            }
            val root = currentRoot
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
            val owner = "u:${identity.uid}:rwx,u:${System.getProperty("user.name") ?: "minibot"}:rwx"
            // 当前用户对根目录和默认 ACL 必须生效；失败时拒绝执行，绝不放回共享视图。
            runAcl(listOf("setfacl", "-m", owner, root.toString()), required = true)
            runAcl(listOf("setfacl", "-d", "-m", owner, root.toString()), required = true)
            // 历史文件可能很多，只处理宿主当前用户拥有的文件；AI 新建文件会继承默认 ACL。
            val hostUid = currentHostUid()
            runAcl(
                listOf(
                    "find", root.toString(), "-user", hostUid, "-exec", "setfacl", "-m", owner, "{}", "+",
                ),
                required = false,
            )
            runAcl(
                listOf(
                    "find", root.toString(), "-type", "d", "-user", hostUid,
                    "-exec", "setfacl", "-d", "-m", owner, "{}", "+",
                ),
                required = false,
            )
            sandboxPrepared.add(key)
            logger.info("Workspace sandbox ready: profile={} workspace={} uid={}", profileId, workspaceId, identity.uid)
            return identity
        }
    }

    private fun runAcl(command: List<String>, required: Boolean) {
        val process = runCatching {
            ProcessBuilder(command).redirectErrorStream(true).start()
        }.getOrElse {
            if (required) throw workspaceError("workspace_isolation_unavailable", "工作区隔离工具不可用", 500)
            logger.warn("Workspace ACL command failed to start: {}", command.firstOrNull(), it)
            return
        }
        val output = process.inputStream.bufferedReader().readText()
        val code = process.waitFor()
        if (code == 0) return
        if (required) {
            throw workspaceError("workspace_isolation_unavailable", "工作区隔离设置失败：${output.take(200)}", 500)
        }
        logger.debug("Workspace ACL best-effort exited {}: {}", code, output.take(200))
    }

    private fun currentHostUid(): String =
        runCatching {
            ProcessBuilder("id", "-u").start().inputStream.bufferedReader().readText().trim()
        }.getOrDefault(System.getProperty("user.name") ?: "1000")

    /** 工作区身份从工作区 ID 稳定派生，重启后保持不变，且不与宿主用户或 root 冲突。 */
    fun sandboxIdentity(workspaceId: String): WorkspaceSandboxIdentity {
        val bucket = Math.floorMod(workspaceId.hashCode(), 800_000)
        val uid = 200_000 + bucket
        return WorkspaceSandboxIdentity(uid, uid)
    }

    /**
     * 打开工作区的对外发布。
     *
     * 宿主端口一经分配就固定下来，重新发布时复用同一个地址，避免用户拿到的链接变来变去；
     * 端口只在归档工作区时才会被回收。
     */
    fun publish(profileId: String, workspaceId: String, containerPort: Int): WorkspaceRecord {
        initialize(profileId)
        val workspace = resolve(profileId, workspaceId)
        if (containerPort !in 1..65535) {
            throw workspaceError("invalid_port", "容器端口必须在 1-65535 之间", 400)
        }
        val hostPort = workspace.publishedHostPort ?: allocatePublishPort()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE workspaces SET publish_enabled = true, published_container_port = ?, " +
                    "published_host_port = ?, updated_at = now() WHERE id = ? AND profile_id = ?",
            ).use { statement ->
                statement.setInt(1, containerPort)
                statement.setInt(2, hostPort)
                statement.setObject(3, UUID.fromString(workspaceId))
                statement.setObject(4, UUID.fromString(profileId))
                if (statement.executeUpdate() == 0) {
                    throw workspaceError("workspace_not_found", "Workspace not found", 404)
                }
            }
        }
        return find(profileId, workspaceId) ?: workspace
    }

    /** 关闭对外发布；宿主端口保留，重新打开时地址不变。 */
    fun unpublish(profileId: String, workspaceId: String): WorkspaceRecord {
        initialize(profileId)
        val workspace = resolve(profileId, workspaceId)
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE workspaces SET publish_enabled = false, published_container_port = NULL, " +
                    "updated_at = now() WHERE id = ? AND profile_id = ?",
            ).use { statement ->
                statement.setObject(1, UUID.fromString(workspaceId))
                statement.setObject(2, UUID.fromString(profileId))
                if (statement.executeUpdate() == 0) {
                    throw workspaceError("workspace_not_found", "Workspace not found", 404)
                }
            }
        }
        return find(profileId, workspaceId) ?: workspace
    }

    fun findWorkspace(profileId: String, workspaceId: String): WorkspaceRecord? = find(profileId, workspaceId)

    /** 端口池里第一个空闲端口；池子固定，避免与系统服务和常用端口重叠。 */
    private fun allocatePublishPort(): Int {
        val used = dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT published_host_port FROM workspaces WHERE published_host_port IS NOT NULL",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    buildSet { while (result.next()) add(result.getInt(1)) }
                }
            }
        }
        val port = (PUBLISH_PORT_START..PUBLISH_PORT_END).firstOrNull { it !in used }
            ?: throw workspaceError("publish_port_exhausted", "可用发布端口已用完", 409)
        return port
    }

    fun rename(profileId: String, workspaceId: String, rawName: String): WorkspaceRecord {
        initialize(profileId)
        val workspace = resolve(profileId, workspaceId)
        val name = normalizeName(rawName)
        if (name == workspace.name) return workspace
        if (queryWorkspaces(profileId).any { it.name == name }) {
            throw workspaceError("workspace_exists", "Workspace already exists: $name", 409)
        }
        val root = volumeRoot(profileId)
        val source = hostDir(profileId, workspace)
        val target = root.resolve(name).normalize()
        if (Files.exists(target)) {
            throw workspaceError("workspace_exists", "Directory already exists: $name", 409)
        }
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(source, target)
        }
        try {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "UPDATE workspaces SET name = ?, dir_name = ?, updated_at = now() WHERE id = ? AND profile_id = ?",
                ).use { statement ->
                    statement.setString(1, name)
                    statement.setString(2, name)
                    statement.setObject(3, UUID.fromString(workspaceId))
                    statement.setObject(4, UUID.fromString(profileId))
                    if (statement.executeUpdate() == 0) error("workspace disappeared")
                }
            }
        } catch (error: Exception) {
            runCatching { Files.move(target, source) }
            throw error
        }
        return find(profileId, workspaceId) ?: workspace
    }

    fun delete(profileId: String, workspaceId: String, deleteSessions: Boolean = false) {
        initialize(profileId)
        val workspace = resolve(profileId, workspaceId)
        if (workspace.isDefault || workspace.name == DEFAULT_NAME) {
            throw workspaceError("workspace_default", "The default workspace cannot be deleted", 409)
        }
        if (deleteSessions) {
            val running = dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "SELECT count(*) FROM sessions s JOIN turns t ON t.session_id = s.id " +
                        "WHERE s.workspace_id = ? AND t.status IN ('QUEUED','WAITING_RUNTIME','RUNNING','WAITING_APPROVAL')",
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(workspaceId))
                    statement.executeQuery().use { result -> result.next(); result.getInt(1) }
                }
            }
            if (running > 0) {
                throw workspaceError("workspace_busy", "Workspace still has $running running session(s)", 409)
            }
        }
        val bound = dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT count(*) FROM sessions WHERE workspace_id = ?").use { statement ->
                statement.setObject(1, UUID.fromString(workspaceId))
                statement.executeQuery().use { result -> result.next(); result.getInt(1) }
            }
        }
        if (bound > 0 && !deleteSessions) {
            throw workspaceError("workspace_in_use", "Workspace still has $bound session(s)", 409)
        }
        val dir = hostDir(profileId, workspace)
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                if (deleteSessions && bound > 0) {
                    connection.prepareStatement("DELETE FROM sessions WHERE workspace_id = ?").use { statement ->
                        statement.setObject(1, UUID.fromString(workspaceId))
                        statement.executeUpdate()
                    }
                }
                connection.prepareStatement("DELETE FROM workspaces WHERE id = ? AND profile_id = ?").use { statement ->
                    statement.setObject(1, UUID.fromString(workspaceId))
                    statement.setObject(2, UUID.fromString(profileId))
                    if (statement.executeUpdate() == 0) {
                        throw workspaceError("workspace_not_found", "Workspace not found", 404)
                    }
                }
                connection.commit()
            } catch (error: Exception) {
                connection.rollback()
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
        if (!Files.exists(dir)) return
        // 先把目录改名为同一目录下的墓碑名，接口立刻返回；新工作区即使复用原路径也不会被误删。
        val tombstone = dir.resolveSibling("${dir.fileName}.deleting-${UUID.randomUUID()}")
        val moved = runCatching {
            Files.move(dir, tombstone, StandardCopyOption.ATOMIC_MOVE)
        }.isSuccess
        // 改名失败时宁可留下旧目录，也不要在后台按原路径删除，避免新工作区复用路径时被误删。
        if (!moved) return
        cleanupExecutor.execute {
            runCatching {
                Files.walk(tombstone).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    fun resolve(profileId: String, workspaceId: String): WorkspaceRecord =
        find(profileId, workspaceId)
            ?: throw workspaceError("workspace_not_found", "Workspace not found: $workspaceId", 404)

    fun hostDir(profileId: String, workspace: WorkspaceRecord): Path {
        val root = volumeRoot(profileId)
        val relative = workspace.dirName.trim('/')
        val target = if (relative.isBlank()) root else root.resolve(relative).normalize()
        if (!target.startsWith(root)) {
            throw workspaceError("invalid_workspace", "Workspace path escapes /workspace", 400)
        }
        return target
    }

    private fun find(profileId: String, workspaceId: String): WorkspaceRecord? =
        queryWorkspaces(profileId).firstOrNull { it.id == workspaceId }

    private fun queryWorkspaces(profileId: String): List<WorkspaceRecord> {
        val profile = runCatching { UUID.fromString(profileId) }.getOrElse {
            throw workspaceError("invalid_profile", "Invalid profile id", 400)
        }
        return dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, profile_id, name, root_path, dir_name, is_default, created_at,
                       publish_enabled, published_container_port, published_host_port
                FROM workspaces
                WHERE profile_id = ?
                ORDER BY is_default DESC, name
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, profile)
                statement.executeQuery().use { result ->
                    val out = mutableListOf<WorkspaceRecord>()
                    while (result.next()) out += result.toWorkspace()
                    out
                }
            }
        }
    }

    private fun ResultSet.toWorkspace() = WorkspaceRecord(
        id = getObject("id").toString(),
        profileId = getObject("profile_id").toString(),
        name = getString("name"),
        rootPath = getString("root_path"),
        dirName = getString("dir_name") ?: getString("name"),
        isDefault = getBoolean("is_default"),
        createdAt = getTimestamp("created_at").toInstant().toString(),
        publishEnabled = getBoolean("publish_enabled"),
        publishedContainerPort = getObject("published_container_port")?.let { (it as Number).toInt() },
        publishedHostPort = getObject("published_host_port")?.let { (it as Number).toInt() },
    )

    private fun initialize(profileId: String) {
        if (profileId in initialized) return
        val lock = locks.computeIfAbsent(profileId) { Any() }
        synchronized(lock) {
            if (profileId in initialized) return
            initializeLocked(profileId)
            initialized += profileId
        }
    }

    private fun initializeLocked(profileId: String) {
        val root = volumeRoot(profileId)
        Files.createDirectories(root)
        VolumePermissions.grant(root)
        var rows = queryWorkspaces(profileId)

        // 1. 旧 `default`（根路径就是整个 /workspace）先迁成独立工作区 `legacy`。
        val legacy = rows.firstOrNull { it.name == "default" }
        if (legacy != null && legacy.name == "default") {
            val used = rows.filterNot { it.id == legacy.id }.map { it.name }.toMutableSet()
            val legacyName = uniqueName("legacy", used)
            val legacyDir = root.resolve(legacyName).normalize()
            if (legacy.dirName.isBlank() || legacy.dirName == "default") {
                val protected = buildSet {
                    add(DEFAULT_NAME)
                    add(legacyName)
                    rows.filterNot { it.id == legacy.id }.forEach { row ->
                        row.dirName.substringBefore('/').takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
                moveRootEntries(root, legacyDir, protected)
            }
            updateWorkspace(legacy.id, legacyName, legacyName, isDefault = false)
            rows = queryWorkspaces(profileId)
        }

        // 2. 默认工作区 cloud-file 必须存在；目录和记录都补齐。
        var cloudFile = rows.firstOrNull { it.name == DEFAULT_NAME }
        if (cloudFile == null) {
            val defaultDir = root.resolve(DEFAULT_NAME)
            Files.createDirectories(defaultDir)
            VolumePermissions.grant(defaultDir)
            val id = UUID.randomUUID().toString()
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """
                    INSERT INTO workspaces (id, profile_id, name, root_path, dir_name, is_default)
                    VALUES (?, ?, ?, ?, ?, false)
                    ON CONFLICT (profile_id, name) DO NOTHING
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(id))
                    statement.setObject(2, UUID.fromString(profileId))
                    statement.setString(3, DEFAULT_NAME)
                    statement.setString(4, WORKSPACE_ROOT)
                    statement.setString(5, DEFAULT_NAME)
                    statement.executeUpdate()
                }
            }
            cloudFile = queryWorkspaces(profileId).firstOrNull { it.name == DEFAULT_NAME }
                ?: throw workspaceError("workspace_default_missing", "Failed to create default workspace", 500)
        }
        val cloudFileDir = hostDir(profileId, cloudFile)
        Files.createDirectories(cloudFileDir)
        VolumePermissions.grant(cloudFileDir)
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE workspaces SET is_default = false WHERE profile_id = ? AND is_default")
                .use { statement ->
                    statement.setObject(1, UUID.fromString(profileId))
                    statement.executeUpdate()
                }
            connection.prepareStatement("UPDATE workspaces SET is_default = true, updated_at = now() WHERE id = ?")
                .use { statement ->
                    statement.setObject(1, UUID.fromString(cloudFile.id))
                    statement.executeUpdate()
                }
        }
    }

    private fun updateWorkspace(id: String, name: String, dirName: String, isDefault: Boolean) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE workspaces SET name = ?, dir_name = ?, is_default = ?, updated_at = now() WHERE id = ?",
            ).use { statement ->
                statement.setString(1, name)
                statement.setString(2, dirName)
                statement.setBoolean(3, isDefault)
                statement.setObject(4, UUID.fromString(id))
                statement.executeUpdate()
            }
        }
    }

    /**
     * 把 /workspace 根下的历史条目挪进 legacy。跳过 cloud-file、legacy 自己，以及其它已注册
     * 工作区的顶层目录，避免把新建工作区一起搬走。目标已存在时递归合并目录。
     */
    private fun moveRootEntries(root: Path, legacyDir: Path, protected: Set<String>) {
        Files.createDirectories(legacyDir)
        VolumePermissions.grant(legacyDir)
        Files.newDirectoryStream(root).use { stream ->
            stream.forEach { child ->
                val name = child.fileName.toString()
                if (name in protected) return@forEach
                val target = legacyDir.resolve(name)
                if (Files.exists(target)) {
                    mergeMove(child, target)
                } else {
                    try {
                        Files.move(child, target, StandardCopyOption.ATOMIC_MOVE)
                    } catch (_: Exception) {
                        Files.move(child, target)
                    }
                }
            }
        }
    }

    private fun mergeMove(source: Path, target: Path) {
        if (Files.isDirectory(source) && Files.isDirectory(target)) {
            Files.newDirectoryStream(source).use { stream ->
                stream.forEach { child ->
                    val childTarget = target.resolve(child.fileName.toString())
                    if (Files.exists(childTarget)) mergeMove(child, childTarget)
                    else Files.move(child, childTarget, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            Files.deleteIfExists(source)
        } else {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun volumeRoot(profileId: String): Path {
        val uuid = runCatching { UUID.fromString(profileId) }.getOrElse {
            throw workspaceError("invalid_profile", "Invalid profile id", 400)
        }
        return Paths.get(volumes.ensure(uuid.toString()).workspace).toAbsolutePath().normalize()
    }

    private fun normalizeName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty() || name.length > 64) {
            throw workspaceError("workspace_invalid_name", "Workspace name must be 1-64 characters", 400)
        }
        if (name == "." || name == ".." || name.contains('/') || name.contains('\\') || name.contains('\u0000')) {
            throw workspaceError("workspace_invalid_name", "Workspace name cannot contain path separators", 400)
        }
        return name
    }

    private fun uniqueName(base: String, used: MutableSet<String>): String {
        if (base !in used) return base
        var index = 2
        while ("$base-$index" in used) index++
        return "$base-$index"
    }

    private fun workspaceError(code: String, message: String, status: Int) =
        ContainerException(ContainerError(code, message, status))

    private companion object {
        const val DEFAULT_NAME = "cloud-file"
        const val WORKSPACE_ROOT = "/workspace"

        /** 对外发布端口池；避开常用服务端口，也方便在防火墙上整段放开。 */
        const val PUBLISH_PORT_START = 21_000
        const val PUBLISH_PORT_END = 21_999
    }
}
