package com.minibot.control.container

import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID

class VolumeManager(private val dataDir: Path) {
    private val volumesRoot: Path = dataDir.resolve("volumes").toAbsolutePath().normalize()

    fun ensure(profileId: String): VolumeLayout {
        val profileRoot = profileRoot(profileId)
        val workspace = profileRoot.resolve("workspace")
        val minibotHome = profileRoot.resolve("home/.minibot")
        val toolLogs = profileRoot.resolve("tool-logs")

        listOf(
            workspace,
            minibotHome.resolve("skills"),
            minibotHome.resolve("plugins"),
            toolLogs,
        ).forEach { directory ->
            Files.createDirectories(directory)
            setDirectoryPermissions(directory)
            alignOwnerWithContainerUser(directory)
        }
        // /workspace 是各工作区的共同父目录：只允许穿过，不允许列举，避免任何身份看到兄弟工作区清单。
        runCatching { Files.setPosixFilePermissions(workspace, PosixFilePermissions.fromString("rwx--x--x")) }

        return VolumeLayout(
            root = profileRoot.toString(),
            workspace = workspace.toString(),
            minibotHome = minibotHome.toString(),
            toolLogs = toolLogs.toString(),
        )
    }

    fun delete(profileId: String) {
        val root = profileRoot(profileId)
        if (!root.startsWith(volumesRoot)) {
            throw IllegalArgumentException("Refusing to delete path outside volumes root: $root")
        }
        if (!Files.exists(root)) return
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { path ->
                Files.deleteIfExists(path)
            }
        }
    }

    private fun profileRoot(profileId: String): Path {
        val uuid = runCatching { UUID.fromString(profileId) }.getOrElse {
            throw IllegalArgumentException("Invalid profile id: $profileId")
        }
        return volumesRoot.resolve(uuid.toString()).normalize()
    }

    // 容器内以 minibot(1000:1000) 运行；控制面进程用户与之不同（例如以 root 启动）时，
    // 需要把挂载目录交给容器用户，否则容器内对 /workspace 无读写权限。
    private fun alignOwnerWithContainerUser(path: Path) {
        try {
            Files.setAttribute(path, "unix:uid", CONTAINER_UID)
            Files.setAttribute(path, "unix:gid", CONTAINER_GID)
        } catch (_: IOException) {
            // 当前进程无权调整归属时保持现状，由服务运行用户保证一致。
        } catch (_: UnsupportedOperationException) {
            // 非 POSIX 文件系统。
        } catch (_: IllegalArgumentException) {
            // 不支持 unix:* 属性的文件系统。
        }
    }

    private fun setDirectoryPermissions(path: Path) {
        try {
            Files.setPosixFilePermissions(
                path,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_WRITE,
                    PosixFilePermission.GROUP_EXECUTE,
                ),
            )
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem.
        }
    }

    private companion object {
        const val CONTAINER_UID = 1000
        const val CONTAINER_GID = 1000
    }
}
