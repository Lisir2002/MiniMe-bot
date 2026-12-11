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
            // 容器在独立用户命名空间里运行，属主不再相同，靠 ACL 把两边都放进来。
            VolumePermissions.grant(directory)
        }
        // /workspace 是各工作区的共同父目录：只允许穿过，不允许列举，避免任何身份看到兄弟工作区清单。
        // 目录属主已交给容器命名空间用户，控制面改不动它的模式，失败时保持现状。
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

    // 卷目录的属主是对齐到容器命名空间的 UID，容器内的 root 因此是自己的目录；
    // 控制面以普通用户运行时无权改属主，此时保持现状，由 ACL 保证控制面仍可读写。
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
        } catch (_: IOException) {
            // 目录属主已交给容器命名空间用户，控制面无权改模式时保持现状。
        }
    }

    private companion object {
        /** 容器内 UID 0 在宿主上的样子，容器以 root 运行，所以卷属主对齐到它。 */
        const val CONTAINER_UID = VolumePermissions.CONTAINER_NAMESPACE_UID
        /** 容器内 GID 1000 在宿主上的样子。 */
        const val CONTAINER_GID = CONTAINER_UID + 1000
    }
}
