package com.minibot.control.container

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import org.slf4j.LoggerFactory

/**
 * 工作区对外发布的入口层。
 *
 * 容器端口只绑宿主回环，公网流量统一由反向代理按 [WorkspaceRecord.publishedHostPort] 接入，
 * 这样容器不直接暴露在公网，限流、访问日志和后续换域名都只改这一层。
 */
class IngressService(
    private val workspaces: WorkspaceService,
    private val confDir: Path = Paths.get("/var/lib/minibot/ingress"),
    /** 对外展示用的主机名（IP 或域名）；只用于拼给用户看的地址，不参与转发。 */
    private val publicHost: String? = null,
    private val reloadCommand: List<String> = DEFAULT_RELOAD_COMMAND,
    private val testCommand: List<String> = DEFAULT_TEST_COMMAND,
) {
    private val logger = LoggerFactory.getLogger(IngressService::class.java)

    /**
     * 按当前容器实际端口重写入口配置。
     *
     * 容器重建后宿主端口会变，入口必须跟着同步；`strict` 为 false 时失败只记日志，
     * 避免入口层的问题把工作区启动整条链路拖垮。
     */
    fun sync(workspace: WorkspaceRecord, upstreamPort: Int, strict: Boolean = false) {
        val port = workspace.publishedHostPort
        if (!workspace.publishEnabled || port == null) {
            remove(workspace.id, strict = strict)
            return
        }
        val content = buildString {
            appendLine("# 由控制面生成，请勿手工修改：workspace=${workspace.id}")
            appendLine("server {")
            appendLine("    listen $port;")
            appendLine("    server_name _;")
            appendLine("    access_log /var/log/nginx/minibot-${workspace.id}.log;")
            appendLine("    client_max_body_size 64m;")
            appendLine("    location / {")
            appendLine("        proxy_pass http://127.0.0.1:$upstreamPort;")
            appendLine("        proxy_http_version 1.1;")
            // 缺这两行，容器里的 code-server、Jupyter 这类 WebSocket 应用会直接连不上。
            appendLine("        proxy_set_header Upgrade \$http_upgrade;")
            appendLine("        proxy_set_header Connection \"upgrade\";")
            appendLine("        proxy_set_header Host \$host;")
            appendLine("        proxy_set_header X-Real-IP \$remote_addr;")
            appendLine("        proxy_read_timeout 3600s;")
            appendLine("        proxy_send_timeout 3600s;")
            appendLine("    }")
            appendLine("}")
        }
        writeConfig(workspace.id, content, strict)
    }

    fun remove(workspaceId: String, strict: Boolean = false) {
        val target = confDir.resolve("$workspaceId.conf")
        val removed = runCatching { Files.deleteIfExists(target) }.getOrElse {
            logger.warn("Ingress config removal failed: workspace={}", workspaceId, it)
            if (strict) throw it
            false
        }
        if (removed) reload(strict)
    }

    /** 给用户看的访问地址；未发布或没配主机名时返回 null。 */
    fun publicUrl(workspace: WorkspaceRecord): String? {
        val port = workspace.publishedHostPort ?: return null
        if (!workspace.publishEnabled) return null
        val host = publicHost?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return "http://$host:$port"
    }

    private fun writeConfig(workspaceId: String, content: String, strict: Boolean) {
        try {
            Files.createDirectories(confDir)
            val target = confDir.resolve("$workspaceId.conf")
            val temp = confDir.resolve(".$workspaceId.conf.tmp")
            Files.writeString(temp, content)
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        } catch (error: Exception) {
            logger.warn("Ingress config write failed: workspace={}", workspaceId, error)
            if (strict) throw error
            return
        }
        reload(strict)
    }

    private fun reload(strict: Boolean) {
        val tested = runCommand(testCommand)
        if (!tested) {
            logger.warn("Ingress config test failed, keeping previous configuration")
            if (strict) throw IllegalStateException("入口配置校验失败，请检查 nginx 是否已安装")
            return
        }
        if (!runCommand(reloadCommand)) {
            logger.warn("Ingress reload failed")
            if (strict) throw IllegalStateException("入口配置已写入但反向代理重载失败")
        }
    }

    private fun runCommand(command: List<String>): Boolean {
        return runCatching {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            val code = process.waitFor()
            if (code != 0) {
                logger.warn("Ingress command {} exited {}: {}", command.joinToString(" "), code, output.take(400))
            }
            code == 0
        }.getOrElse {
            logger.warn("Ingress command {} failed to start", command.joinToString(" "), it)
            false
        }
    }

    private companion object {
        val DEFAULT_TEST_COMMAND = listOf("sudo", "-n", "nginx", "-t")
        val DEFAULT_RELOAD_COMMAND = listOf("sudo", "-n", "systemctl", "reload", "nginx")
    }
}
