package com.minibot.control.container

import java.io.IOException
import java.nio.file.Path
import org.slf4j.LoggerFactory

/**
 * 容器运行在独立的用户命名空间里：容器内的 root 在宿主上表现为 [CONTAINER_NAMESPACE_UID]，
 * 容器内其它 UID 再依次向后偏移。因此「容器能写」与「控制面能写」不再能靠同一个属主满足，
 * 改为在卷目录上用命名用户 ACL 同时授权两边：
 *
 * - 容器内 root 与宿主控制面各自拿到 rwx；
 * - 默认 ACL 让之后新建的文件和子目录自动继承这两份权限。
 *
 * 目录由控制面创建、属主也是控制面，所以设置 ACL 不需要提权。
 */
object VolumePermissions {
    private val logger = LoggerFactory.getLogger(VolumePermissions::class.java)

    /** 容器内 UID 0 映射到宿主的起点，与 Docker `userns-remap` 的 subuid 起点保持一致。 */
    const val CONTAINER_NAMESPACE_UID = 100_000

    /** 控制面自身在宿主上的 UID，与 systemd 单元里的运行用户一致。 */
    private const val HOST_CONTROL_UID = 1000

    /**
     * 给单个目录补上双向授权。
     *
     * 只处理目录本身，不做递归：每次启动都会执行一次，历史目录能自动修好；
     * 深层内容的权限靠默认 ACL 继承，验收时不需要遍历整棵文件树。
     */
    fun grant(dir: Path) {
        val acl = ArrayList<String>(12)
        listOf(CONTAINER_NAMESPACE_UID, HOST_CONTROL_UID).forEach { uid ->
            acl += listOf("-m", "u:$uid:rwx", "-m", "d:u:$uid:rwx")
        }
        run(listOf("setfacl") + acl + dir.toString(), dir)
    }

    /**
     * 迁移历史数据时用的一次性递归授权。
     *
     * 命名项对目录用 `rwX`（X 只给目录加执行位），默认项只能加在目录上，
     * 所以拆成 `-R` 与 `find -type d` 两步，避免对普通文件设置默认 ACL 报错。
     */
    fun grantRecursive(dir: Path) {
        listOf(CONTAINER_NAMESPACE_UID, HOST_CONTROL_UID).forEach { uid ->
            run(
                listOf("setfacl", "-R", "-m", "u:$uid:rwX", dir.toString()),
                dir,
            )
            run(
                listOf(
                    "find", dir.toString(), "-type", "d",
                    "-exec", "setfacl", "-m", "d:u:$uid:rwx", "{}", "+",
                ),
                dir,
            )
        }
    }

    private fun run(command: List<String>, dir: Path) {
        try {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            val code = process.waitFor()
            if (code != 0) {
                // ACL 可能因为文件系统不支持而被跳过，此时保持原有权限即可，不阻断容器启动。
                logger.warn("Volume ACL skipped ({}) {}: {}", code, dir, output.take(200))
            }
        } catch (error: IOException) {
            logger.warn("Volume ACL command unavailable: {}", error.message)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
