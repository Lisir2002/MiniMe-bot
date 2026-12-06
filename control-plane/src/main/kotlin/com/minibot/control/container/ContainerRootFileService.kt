package com.minibot.control.container

import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64

@Serializable
data class ContainerRootListing(
    val path: String,
    val entries: List<ContainerFileEntry>,
)

/**
 * 云端容器的系统文件入口，对应本地侧边栏的「内置 Alpine」根。
 *
 * 它读取的是容器内 `/`，不是宿主机的 `/`：命令通过 Docker exec 在容器里执行，
 * 因此只能看到该容器自己的系统文件和 bind mount。工作区仍由 [ContainerFileService]
 * 按 workspaceId 单独管理，两者互不替代。
 */
class ContainerRootFileService(
    private val engine: DockerEngine,
    private val containers: ContainerService,
) {
    fun list(profileId: String, path: String): ContainerRootListing {
        val target = normalize(path)
        val script = """
            set -e
            d=${quote(target)}
            [ -d "${'$'}d" ] || exit 4
            cd "${'$'}d" || exit 4
            for f in * .[!.]* ..?*; do
              [ -e "${'$'}f" ] || [ -L "${'$'}f" ] || continue
              if [ -d "${'$'}f" ]; then t=d; else t=f; fi
              s=${'$'}(stat -c %s "${'$'}f" 2>/dev/null || echo 0)
              m=${'$'}(stat -c %Y "${'$'}f" 2>/dev/null || echo 0)
              printf '%s\t%s\t%s\t%s\n' "${'$'}t" "${'$'}s" "${'$'}m" "${'$'}f"
            done
        """.trimIndent()
        val output = exec(profileId, script, "not_a_directory", 30_000L)
        val entries = output.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split('\t', limit = 4)
                if (parts.size != 4) return@mapNotNull null
                val name = parts[3]
                if (name == "." || name == "..") return@mapNotNull null
                ContainerFileEntry(
                    name = name,
                    isDirectory = parts[0] == "d",
                    size = parts[1].toLongOrNull() ?: 0L,
                    lastModified = (parts[2].toLongOrNull() ?: 0L) * 1000L,
                )
            }
            .distinctBy { it.name }
            .sortedWith(compareByDescending<ContainerFileEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
            .toList()
        return ContainerRootListing(target, entries)
    }

    fun read(profileId: String, path: String, maxBytes: Long = 2L * 1024 * 1024): ContainerFileContent {
        val target = normalize(path)
        val script = """
            p=${quote(target)}
            [ -f "${'$'}p" ] || exit 5
            size=${'$'}(stat -c %s "${'$'}p" 2>/dev/null || echo 0)
            printf 'SIZE:%s\n' "${'$'}size"
            head -c ${maxBytes + 1} -- "${'$'}p"
        """.trimIndent()
        val bytes = execBytes(profileId, script, "not_a_file", 30_000L)
        val split = bytes.indexOfFirst { it == '\n'.code.toByte() }
        if (split < 0) throw fileError("not_a_file", "Not a file: $path", 400)
        val header = String(bytes, 0, split, StandardCharsets.UTF_8)
        val size = header.removePrefix("SIZE:").toLongOrNull() ?: 0L
        val content = bytes.copyOfRange(split + 1, bytes.size)
        val limited = if (content.size > maxBytes) content.copyOf(maxBytes.toInt()) else content
        return ContainerFileContent(
            path = target,
            content = String(limited, StandardCharsets.UTF_8),
            truncated = size > limited.size,
        )
    }

    fun write(profileId: String, path: String, request: WriteFileRequest) {
        val target = normalize(path)
        val parent = target.substringBeforeLast('/', "/").ifBlank { "/" }
        val encoded = Base64.getEncoder().encodeToString(request.content.toByteArray(StandardCharsets.UTF_8))
        val script = """
            mkdir -p -- ${quote(parent)}
            if [ -e ${quote(target)} ] && [ ! -w ${quote(target)} ]; then exit 6; fi
            printf '%s' ${quote(encoded)} | base64 -d > ${quote(target)}
        """.trimIndent()
        exec(profileId, script, "write_failed", 30_000L)
    }

    fun mkdir(profileId: String, path: String) {
        val target = normalize(path)
        exec(profileId, "mkdir -p -- ${quote(target)}", "mkdir_failed", 30_000L)
    }

    fun delete(profileId: String, path: String) {
        val target = normalize(path)
        if (target == "/") throw fileError("invalid_path", "Cannot delete the container root", 400)
        if (target == "/proc" || target == "/sys" || target == "/dev") {
            throw fileError("protected_path", "This path is protected", 400)
        }
        exec(profileId, "rm -rf -- ${quote(target)}", "delete_failed", 60_000L)
    }

    fun rename(profileId: String, path: String, newName: String) {
        val source = normalize(path)
        if (source == "/") throw fileError("invalid_path", "Cannot rename the container root", 400)
        val name = newName.trim()
        if (name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
            throw fileError("invalid_name", "Invalid entry name", 400)
        }
        val parent = source.substringBeforeLast('/', "/").ifBlank { "/" }
        val target = normalize("$parent/$name")
        exec(profileId, "mv -- ${quote(source)} ${quote(target)}", "rename_failed", 30_000L)
    }

    private fun exec(profileId: String, script: String, errorCode: String, timeoutMs: Long): String =
        String(execBytes(profileId, script, errorCode, timeoutMs), StandardCharsets.UTF_8)

    private fun execBytes(profileId: String, script: String, errorCode: String, timeoutMs: Long): ByteArray {
        val summary = containers.ensureRunning(profileId)
        val containerId = summary.instance.containerId
            ?: throw fileError("container_unavailable", "Container is not running", 503)
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = engine.exec(containerId, script, "/", timeoutMs) { stream, chunk ->
            if (stream == "stderr") stderr.write(chunk) else stdout.write(chunk)
        }
        if (result.exitCode != 0) {
            val detail = stderr.toString(StandardCharsets.UTF_8).trim().take(400)
            val code = if (result.exitCode == 4) "not_a_directory" else if (result.exitCode == 5) "not_a_file" else errorCode
            throw fileError(code, detail.ifBlank { "Container command failed: $errorCode" }, if (code == "not_a_directory" || code == "not_a_file") 400 else 500)
        }
        return stdout.toByteArray()
    }

    private fun normalize(raw: String): String {
        val clean = raw.trim().ifBlank { "/" }
        val absolute = if (clean.startsWith("/")) clean else "/$clean"
        val segments = absolute.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." }) {
            throw fileError("invalid_path", "Invalid container path", 400)
        }
        return "/" + segments.joinToString("/")
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun fileError(code: String, message: String, status: Int) =
        ContainerException(ContainerError(code, message, status))
}
