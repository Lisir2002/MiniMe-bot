package com.minibot.control.container

import kotlinx.serialization.Serializable
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

@Serializable
data class ContainerFileEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
)

@Serializable
data class ContainerFileListing(
    val path: String,
    val entries: List<ContainerFileEntry>,
)

@Serializable
data class ContainerFileContent(
    val path: String,
    val content: String,
    val truncated: Boolean,
)

/**
 * 云端容器的只读文件浏览。
 *
 * 容器的 /workspace 是宿主机上的 bind mount，直接读卷目录比在容器里跑 ls/stat 稳定：
 * 不依赖镜像里有没有 coreutils，也不会把文件名里的空格、引号交给 shell 解析。
 * 只开放 /workspace 子树，其余容器路径（/etc、/proc 等）不属于用户工作区，不从这里暴露。
 */
class ContainerFileService(private val volumes: VolumeManager) {
    fun list(profileId: String, path: String): ContainerFileListing {
        val root = workspaceRoot(profileId)
        val target = resolve(root, path)
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw ContainerException(ContainerError("not_a_directory", "Not a directory: $path", 400))
        }
        val entries = Files.newDirectoryStream(target).use { stream ->
            stream.mapNotNull { child ->
                runCatching {
                    val attrs = Files.readAttributes(child, java.nio.file.attribute.BasicFileAttributes::class.java)
                    ContainerFileEntry(
                        name = child.fileName.toString(),
                        isDirectory = attrs.isDirectory,
                        size = if (attrs.isDirectory) 0L else attrs.size(),
                        lastModified = attrs.lastModifiedTime().toMillis(),
                    )
                }.getOrNull()
            }.sortedWith(compareByDescending<ContainerFileEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
        }
        return ContainerFileListing(path = normalizeContainerPath(path), entries = entries)
    }

    fun read(profileId: String, path: String, maxBytes: Long = 2L * 1024 * 1024): ContainerFileContent {
        val root = workspaceRoot(profileId)
        val target = resolve(root, path)
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw ContainerException(ContainerError("not_a_file", "Not a file: $path", 400))
        }
        val size = Files.size(target)
        val bytes = Files.newInputStream(target).use { input ->
            input.readNBytes(maxBytes.toInt())
        }
        return ContainerFileContent(
            path = normalizeContainerPath(path),
            content = String(bytes, StandardCharsets.UTF_8),
            truncated = size > bytes.size,
        )
    }

    private fun workspaceRoot(profileId: String): Path =
        Paths.get(volumes.ensure(profileId).workspace).toAbsolutePath().normalize()

    private fun resolve(root: Path, raw: String): Path {
        val relative = normalizeContainerPath(raw).removePrefix("/workspace").trimStart('/')
        val target = root.resolve(relative).normalize()
        if (!target.startsWith(root)) {
            throw ContainerException(ContainerError("invalid_path", "Path must stay inside /workspace", 400))
        }
        // 防止符号链接把读取带到工作区外；不存在时保留原路径让上层报 not found。
        if (Files.exists(target)) {
            val real = target.toRealPath()
            if (!real.startsWith(root.toRealPath())) {
                throw ContainerException(ContainerError("invalid_path", "Path escapes /workspace", 400))
            }
        }
        return target
    }

    private fun normalizeContainerPath(raw: String): String {
        val clean = raw.trim().ifBlank { "/workspace" }
        val absolute = if (clean.startsWith("/")) clean else "/workspace/$clean"
        if (absolute == "/workspace") return absolute
        if (!absolute.startsWith("/workspace/")) {
            throw ContainerException(ContainerError("invalid_path", "Path must stay inside /workspace", 400))
        }
        val segments = absolute.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." }) {
            throw ContainerException(ContainerError("invalid_path", "Path must stay inside /workspace", 400))
        }
        return "/" + segments.joinToString("/")
    }
}
