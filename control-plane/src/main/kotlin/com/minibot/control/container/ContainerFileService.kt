package com.minibot.control.container

import kotlinx.serialization.Serializable
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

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

data class EditOutcome(
    val path: String,
    val edits: Int,
    val replacements: Int,
    val totalLines: Int,
    val addedLines: Int,
    val removedLines: Int,
)

@Serializable
data class WriteFileRequest(
    val path: String,
    val content: String,
    val overwrite: Boolean = true,
)

@Serializable
data class CreateDirectoryRequest(
    val path: String,
)

@Serializable
data class RenameEntryRequest(
    val path: String,
    val newName: String,
)

@Serializable
data class CopyEntryRequest(
    val path: String,
    val targetPath: String,
    val overwrite: Boolean = false,
)

/**
 * 云端工作区的读写入口。
 *
 * 工作区根是宿主机上的 bind mount 子目录，例如 `volumes/<profile>/workspace/cloud-file`。
 * 所有 API 路径都相对工作区根，`/` 表示工作区自己；容器系统目录不从这里暴露。
 */
class ContainerFileService(
    private val workspaces: WorkspaceService,
) {
    fun list(profileId: String, workspaceId: String, path: String): ContainerFileListing {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, path)
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("not_a_directory", "Not a directory: $path", 400)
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
        return ContainerFileListing(path = normalizePath(path), entries = entries)
    }

    fun read(profileId: String, workspaceId: String, path: String, maxBytes: Long = 2L * 1024 * 1024): ContainerFileContent {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, path)
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("not_a_file", "Not a file: $path", 400)
        }
        val size = Files.size(target)
        val bytes = Files.newInputStream(target).use { input -> input.readNBytes(maxBytes.toInt()) }
        return ContainerFileContent(
            path = normalizePath(path),
            content = String(bytes, StandardCharsets.UTF_8),
            truncated = size > bytes.size,
        )
    }

    /** 二进制读取：附件、图片预览和下载都走这里，按字节原样返回。 */
    fun readBinary(profileId: String, workspaceId: String, path: String): ByteArray {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, path)
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("not_a_file", "Not a file: $path", 400)
        }
        return Files.readAllBytes(target)
    }

    /** 打开真实文件节点，供下载路由流式输出。 */
    fun openFile(profileId: String, workspaceId: String, path: String): Path {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, path)
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("not_a_file", "Not a file: $path", 400)
        }
        return target
    }

    /** 流式写入：先落临时文件再原子替换，避免半截文件覆盖已有内容。 */
    fun writeStream(profileId: String, workspaceId: String, path: String, input: InputStream, overwrite: Boolean): Long {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, path)
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("is_a_directory", "Target is a directory: $path", 400)
        }
        if (!overwrite && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("file_exists", "File already exists: $path", 409)
        }
        target.parent?.let { Files.createDirectories(it) }
        val temp = Files.createTempFile(target.parent, ".upload-", ".tmp")
        try {
            var written = 0L
            Files.newOutputStream(temp).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    written += read
                }
            }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            return written
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    fun write(profileId: String, workspaceId: String, request: WriteFileRequest) {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, request.path)
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("is_a_directory", "Target is a directory: ${request.path}", 400)
        }
        if (!request.overwrite && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("file_exists", "File already exists: ${request.path}", 409)
        }
        target.parent?.let { Files.createDirectories(it) }
        Files.write(
            target,
            request.content.toByteArray(StandardCharsets.UTF_8),
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
    }

    /** 二进制写盘：截图、导出图片等由控制面生成的产物走这里。 */
    fun writeBinary(profileId: String, workspaceId: String, path: String, bytes: ByteArray, overwrite: Boolean = true): Long {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, path)
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("is_a_directory", "Target is a directory: $path", 400)
        }
        if (!overwrite && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("file_exists", "File already exists: $path", 409)
        }
        target.parent?.let { Files.createDirectories(it) }
        Files.write(
            target,
            bytes,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        return bytes.size.toLong()
    }

    /**
     * 精确字符串替换。所有编辑先在内存里顺序应用，任一处失败都不写盘；
     * 匹配时允许 LF/CRLF 差异，写回沿用文件原有的换行格式。
     */
    fun edit(
        profileId: String,
        workspaceId: String,
        path: String,
        edits: List<Pair<String, Pair<String, Boolean>>>,
    ): EditOutcome {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, path)
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("not_a_file", "Not a file: $path", 404)
        }
        if (Files.size(target) > 4L * 1024 * 1024) {
            throw fileError("file_too_large", "File is too large to edit: $path", 413)
        }
        val original = String(Files.readAllBytes(target), StandardCharsets.UTF_8)
        val crlf = original.contains("\r\n")
        var content = if (crlf) original.replace("\r\n", "\n") else original
        var replacements = 0
        var addedLines = 0
        var removedLines = 0
        edits.forEachIndexed { index, (oldRaw, newPair) ->
            val oldString = if (crlf) oldRaw.replace("\r\n", "\n") else oldRaw
            val newString = if (crlf) newPair.first.replace("\r\n", "\n") else newPair.first
            val replaceAll = newPair.second
            if (oldString.isEmpty()) {
                throw fileError("empty_old_string", "第 ${index + 1} 个编辑的 old_string 不能为空", 400)
            }
            if (oldString == newString) {
                throw fileError("no_op", "第 ${index + 1} 个编辑的 old_string 与 new_string 相同", 400)
            }
            var occurrences = 0
            var cursor = 0
            while (true) {
                val hit = content.indexOf(oldString, cursor)
                if (hit < 0) break
                occurrences++
                cursor = hit + oldString.length
            }
            if (occurrences == 0) {
                throw fileError("no_match", "第 ${index + 1} 个编辑未在文件中找到 old_string", 409)
            }
            if (occurrences > 1 && !replaceAll) {
                throw fileError("multiple_matches", "第 ${index + 1} 个编辑匹配到 $occurrences 处，请提供更长的唯一上下文，或设置 replace_all=true", 409)
            }
            val lineDelta = newString.count { it == '\n' } - oldString.count { it == '\n' }
            if (lineDelta > 0) addedLines += lineDelta else removedLines += -lineDelta
            if (replaceAll) {
                content = content.replace(oldString, newString)
                replacements += occurrences
            } else {
                val hit = content.indexOf(oldString)
                content = content.substring(0, hit) + newString + content.substring(hit + oldString.length)
                replacements++
            }
        }
        if (content == (if (crlf) original.replace("\r\n", "\n") else original)) {
            throw fileError("no_change", "编辑后文件内容没有变化", 400)
        }
        val bytes = (if (crlf) content.replace("\n", "\r\n") else content).toByteArray(StandardCharsets.UTF_8)
        val permissions = runCatching { Files.getPosixFilePermissions(target) }.getOrNull()
        val temp = Files.createTempFile(target.parent, ".edit-", ".tmp")
        try {
            Files.write(temp, bytes, StandardOpenOption.WRITE)
            if (permissions != null) runCatching { Files.setPosixFilePermissions(temp, permissions) }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        return EditOutcome(
            path = normalizePath(path),
            edits = edits.size,
            replacements = replacements,
            totalLines = content.count { it == '\n' } + if (content.endsWith("\n")) 0 else 1,
            addedLines = addedLines,
            removedLines = removedLines,
        )
    }

    fun mkdir(profileId: String, workspaceId: String, path: String) {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, path)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(target)) {
            throw fileError("file_exists", "A file already exists at: $path", 409)
        }
        Files.createDirectories(target)
    }

    fun delete(profileId: String, workspaceId: String, path: String) {
        val root = workspaceRoot(profileId, workspaceId)
        val target = resolve(root, path)
        if (target == root) throw fileError("invalid_path", "Cannot delete the workspace root", 400)
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(target).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    fun rename(profileId: String, workspaceId: String, request: RenameEntryRequest) {
        val root = workspaceRoot(profileId, workspaceId)
        val source = resolve(root, request.path)
        if (source == root) throw fileError("invalid_path", "Cannot rename the workspace root", 400)
        val newName = request.newName.trim()
        if (newName.isEmpty() || newName == "." || newName == ".." ||
            newName.contains('/') || newName.contains('\\')
        ) {
            throw fileError("invalid_name", "Invalid entry name", 400)
        }
        val target = source.parent.resolve(newName).normalize()
        ensureInside(root, target)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw fileError("file_exists", "Target already exists: $newName", 409)
        }
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
    }

    fun copy(profileId: String, workspaceId: String, request: CopyEntryRequest) {
        val root = workspaceRoot(profileId, workspaceId)
        val source = resolve(root, request.path)
        val target = resolve(root, request.targetPath)
        if (source == root || target == root) throw fileError("invalid_path", "Cannot copy onto the workspace root", 400)
        if (target.startsWith(source)) throw fileError("invalid_path", "Cannot copy a directory into itself", 400)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !request.overwrite) {
            throw fileError("file_exists", "Target already exists", 409)
        }
        copyRecursively(source, target, request.overwrite)
    }

    private fun copyRecursively(source: Path, target: Path, overwrite: Boolean) {
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!overwrite) throw fileError("file_exists", "Target already exists", 409)
                if (!Files.isDirectory(target)) Files.delete(target)
            }
            Files.createDirectories(target)
            Files.newDirectoryStream(source).use { stream ->
                stream.forEach { child ->
                    copyRecursively(child, target.resolve(child.fileName.toString()), overwrite)
                }
            }
        } else {
            target.parent?.let { Files.createDirectories(it) }
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun workspaceRoot(profileId: String, workspaceId: String): Path =
        workspaces.hostDir(profileId, workspaces.resolve(profileId, workspaceId)).toAbsolutePath().normalize()

    private fun resolve(root: Path, raw: String): Path {
        val relative = normalizePath(raw).removePrefix("/").trimStart('/')
        val target = if (relative.isBlank()) root else root.resolve(relative).normalize()
        ensureInside(root, target)
        return target
    }

    private fun ensureInside(root: Path, target: Path) {
        if (!target.startsWith(root)) {
            throw fileError("invalid_path", "Path must stay inside the workspace", 400)
        }
        val rootReal = root.toRealPath()
        val check = if (Files.exists(target)) target else generateSequence(target.parent) { it.parent }
            .firstOrNull { Files.exists(it) } ?: root
        if (!check.toRealPath().startsWith(rootReal)) {
            throw fileError("invalid_path", "Path escapes the workspace", 400)
        }
    }

    private fun normalizePath(raw: String): String {
        val clean = raw.trim().ifBlank { "/" }
        val absolute = if (clean.startsWith("/")) clean else "/$clean"
        val segments = absolute.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." }) {
            throw fileError("invalid_path", "Path must stay inside the workspace", 400)
        }
        return "/" + segments.joinToString("/")
    }

    private fun fileError(code: String, message: String, status: Int) =
        ContainerException(ContainerError(code, message, status))
}
