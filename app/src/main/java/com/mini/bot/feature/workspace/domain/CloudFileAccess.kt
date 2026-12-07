package com.mini.bot.feature.workspace.domain

import android.content.Context
import com.mini.bot.feature.cloud.data.CloudFileEntry
import com.mini.bot.feature.cloud.data.CloudSessionApi
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.Files
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

/**
 * 云端文件后端：`cloud://<profileId>/<workspaceId>/...` 走容器工作区，
 * `cloud-config://<profileId>/...` 走容器系统根。
 *
 * 路径只在这两个虚拟前缀内解析；真正的越界校验在控制面完成。
 */
@Singleton
class CloudFileAccess @Inject constructor(
    @ApplicationContext private val context: Context,
) : FileAccessProvider {

    private val api: CloudSessionApi by lazy { CloudSessionApi(context) }

    override fun agentConfigSnapshot(path: String, kind: AgentConfigKind, forceRefresh: Boolean): AgentConfigSnapshot? = null

    override fun cachedAgentConfigSnapshot(path: String, kind: AgentConfigKind): AgentConfigSnapshot? = null

    override fun readFile(path: String): String = runBlocking {
        when (val target = requireTarget(path)) {
            is Target.Workspace -> api.readWorkspaceFile(target.profileId, target.workspaceId, target.path).content
            is Target.Container -> api.readContainerFs(target.profileId, target.path).content
        }
    }

    override fun readLines(path: String): Sequence<String> = readFile(path).lineSequence()

    override fun writeFile(path: String, content: String, overwrite: Boolean, encoding: Charset): Unit = runBlocking {
        val bytes = content.toByteArray(encoding)
        writeBytesInternal(path, bytes, overwrite)
    }

    override fun exists(path: String): Boolean = stat(path) != null

    override fun isDirectory(path: String): Boolean = stat(path)?.isDirectory == true

    override fun isFile(path: String): Boolean = stat(path)?.let { !it.isDirectory } == true

    override fun fileSize(path: String): Long = stat(path)?.size ?: 0L

    override fun lastModified(path: String): Long = stat(path)?.lastModified ?: 0L

    override fun fingerprint(path: String): String? =
        runCatching { sha256Fingerprint(readBytes(path)) }.getOrNull()

    override fun permissions(path: String): String = if (stat(path) != null) "rwx" else "---"

    override fun listFiles(path: String): List<FileEntry> = runBlocking {
        when (val target = requireTarget(path)) {
            is Target.Workspace -> api.listWorkspaceFiles(target.profileId, target.workspaceId, target.path)
            is Target.Container -> api.listContainerFs(target.profileId, target.path)
        }.entries.map { it.toFileEntry() }
    }

    override fun listFilesRecursive(path: String, maxDepth: Int): List<String> {
        val out = mutableListOf<String>()
        fun walk(current: String, prefix: String, depth: Int) {
            if (depth > maxDepth) return
            for (entry in listFiles(current)) {
                val childPath = childPath(current, entry.name)
                val childPrefix = if (prefix.isEmpty()) entry.name else "$prefix/${entry.name}"
                if (entry.isDirectory) walk(childPath, childPrefix, depth + 1)
                else out += childPrefix
            }
        }
        walk(path, "", 1)
        return out
    }

    override fun readBytes(path: String): ByteArray = runBlocking {
        when (val target = requireTarget(path)) {
            is Target.Workspace -> api.downloadWorkspaceFile(target.profileId, target.workspaceId, target.path)
            is Target.Container -> api.readContainerFs(target.profileId, target.path).content.toByteArray(Charsets.UTF_8)
        }
    }

    override fun readBytes(path: String, maxBytes: Long): ByteArray {
        val bytes = readBytes(path)
        if (bytes.size > maxBytes) throw FileReadTooLargeException(maxBytes)
        return bytes
    }

    override fun resolvePath(path: String, followFinalLink: Boolean): String = normalize(path)

    override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean): Unit =
        runBlocking { writeBytesInternal(path, bytes, overwrite) }

    override fun writeStream(path: String, input: InputStream, overwrite: Boolean): Long = runBlocking<Long> {
        when (val target = requireTarget(path)) {
            // 工作区支持边读边传，附件不必先整份读进内存。
            is Target.Workspace -> api.uploadWorkspaceFile(
                target.profileId, target.workspaceId, target.path, input, overwrite,
            ).sizeBytes
            is Target.Container -> {
                val bytes = input.readBytes()
                api.writeContainerFs(target.profileId, target.path, String(bytes, Charsets.UTF_8), overwrite)
                bytes.size.toLong()
            }
        }
    }

    override fun copyToLocal(path: String): File {
        val dir = Files.createTempDirectory("minibot-cloud-").toFile()
        val file = File(dir, path.trimEnd('/').substringAfterLast('/').ifBlank { "file" })
        file.writeBytes(readBytes(path))
        return file
    }

    override fun delete(path: String) = runBlocking {
        when (val target = requireTarget(path)) {
            is Target.Workspace -> api.deleteWorkspaceEntry(target.profileId, target.workspaceId, target.path)
            is Target.Container -> api.deleteContainerEntry(target.profileId, target.path)
        }
    }

    override fun deleteRecursively(path: String) = delete(path)

    override fun rename(path: String, newPath: String) {
        val source = parse(path)
        val target = parse(newPath)
        if (source is Target.Workspace && target is Target.Workspace &&
            source.profileId == target.profileId && source.workspaceId == target.workspaceId &&
            source.path.substringBeforeLast('/', "") == target.path.substringBeforeLast('/', "")
        ) {
            runBlocking {
                api.renameWorkspaceEntry(
                    source.profileId,
                    source.workspaceId,
                    source.path,
                    target.path.substringAfterLast('/'),
                )
            }
            return
        }
        if (source is Target.Container && target is Target.Container &&
            source.profileId == target.profileId &&
            source.path.substringBeforeLast('/', "") == target.path.substringBeforeLast('/', "")
        ) {
            runBlocking {
                api.renameContainerEntry(
                    source.profileId,
                    source.path,
                    target.path.substringAfterLast('/'),
                )
            }
            return
        }
        copy(path, newPath, overwrite = false)
        delete(path)
    }

    override fun copy(path: String, newPath: String, overwrite: Boolean) {
        if (!isDirectory(path)) {
            writeBytes(newPath, readBytes(path), overwrite)
            return
        }
        val sourceEntries = listFiles(path)
        mkdirs(newPath)
        for (entry in sourceEntries) {
            copy(childPath(path, entry.name), childPath(newPath, entry.name), overwrite)
        }
    }

    override fun move(path: String, newPath: String, overwrite: Boolean) {
        copy(path, newPath, overwrite)
        delete(path)
    }

    override fun mkdirs(path: String) = runBlocking {
        when (val target = requireTarget(path)) {
            is Target.Workspace -> api.createWorkspaceDirectory(target.profileId, target.workspaceId, target.path)
            is Target.Container -> api.createContainerDirectory(target.profileId, target.path)
        }
    }

    override fun parentPath(path: String): String? {
        val normalized = normalize(path)
        val target = parse(normalized) ?: return null
        return when (target) {
            is Target.Workspace -> if (target.path == "/") null else cloudRoot(target.profileId, target.workspaceId) + target.path.substringBeforeLast('/').ifBlank { "" }
            is Target.Container -> if (target.path == "/") null else "cloud-config://${target.profileId}${target.path.substringBeforeLast('/').ifBlank { "" }}"
        }
    }

    override fun backendFor(path: String): FileAccessProvider = if (isCloudPath(path)) this else this

    override fun toDisplayPath(path: String): String = normalize(path)

    private fun writeBytesInternal(path: String, bytes: ByteArray, overwrite: Boolean) = runBlocking {
        when (val target = requireTarget(path)) {
            is Target.Workspace -> api.uploadWorkspaceFile(
                target.profileId, target.workspaceId, target.path,
                bytes.inputStream(), overwrite,
            )
            is Target.Container -> api.writeContainerFs(
                target.profileId, target.path, String(bytes, Charsets.UTF_8), overwrite,
            )
        }
    }

    private fun stat(path: String): CloudFileEntry? {
        val normalized = normalize(path)
        val target = parse(normalized) ?: return null
        val dir = when (target) {
            is Target.Workspace -> target.path
            is Target.Container -> target.path
        }
        if (dir == "/") {
            return CloudFileEntry(name = "", isDirectory = true, size = 0, lastModified = 0)
        }
        val parent = dir.substringBeforeLast('/').ifBlank { "/" }
        val name = dir.substringAfterLast('/')
        val listing = runBlocking {
            runCatching {
                when (target) {
                    is Target.Workspace -> api.listWorkspaceFiles(target.profileId, target.workspaceId, parent)
                    is Target.Container -> api.listContainerFs(target.profileId, parent)
                }
            }.getOrNull()
        } ?: return null
        return listing.entries.firstOrNull { it.name == name }
    }

    private fun requireTarget(path: String): Target =
        parse(path) ?: throw IllegalArgumentException("不是云端路径：$path")

    private fun parse(path: String): Target? {
        val clean = normalize(path)
        return when {
            clean.startsWith(WORKSPACE_PREFIX) -> {
                val rest = clean.removePrefix(WORKSPACE_PREFIX)
                val profileId = rest.substringBefore('/')
                val afterProfile = rest.substringAfter('/', "")
                val workspaceId = afterProfile.substringBefore('/')
                if (profileId.isBlank() || workspaceId.isBlank()) return null
                val relative = "/" + afterProfile.substringAfter('/', "").trimStart('/')
                Target.Workspace(profileId, workspaceId, normalizeRelative(relative))
            }
            clean.startsWith(CONFIG_PREFIX) -> {
                val rest = clean.removePrefix(CONFIG_PREFIX)
                val profileId = rest.substringBefore('/')
                if (profileId.isBlank()) return null
                Target.Container(profileId, normalizeRelative("/" + rest.substringAfter('/', "").trimStart('/')))
            }
            else -> null
        }
    }

    private fun normalize(path: String): String {
        val trimmed = path.trim()
        val prefix = when {
            trimmed.startsWith(CONFIG_PREFIX) -> CONFIG_PREFIX
            trimmed.startsWith(WORKSPACE_PREFIX) -> WORKSPACE_PREFIX
            else -> return trimmed
        }
        val body = trimmed.removePrefix(prefix)
        val parts = body.split('/').filter { it.isNotEmpty() }
        if (parts.any { it == ".." }) return trimmed
        return prefix + parts.joinToString("/")
    }

    private fun normalizeRelative(path: String): String {
        val parts = path.split('/').filter { it.isNotEmpty() }
        return "/" + parts.joinToString("/")
    }

    private fun childPath(parent: String, name: String): String =
        parent.trimEnd('/') + "/" + name

    private fun CloudFileEntry.toFileEntry() = FileEntry(
        name = name,
        isDirectory = isDirectory,
        size = size,
        lastModified = lastModified,
    )

    private sealed interface Target {
        data class Workspace(val profileId: String, val workspaceId: String, val path: String) : Target
        data class Container(val profileId: String, val path: String) : Target
    }

    companion object {
        const val WORKSPACE_PREFIX = "cloud://"
        const val CONFIG_PREFIX = "cloud-config://"

        fun isCloudPath(path: String): Boolean =
            path.startsWith(WORKSPACE_PREFIX) || path.startsWith(CONFIG_PREFIX)

        fun cloudRoot(profileId: String, workspaceId: String): String =
            "$WORKSPACE_PREFIX$profileId/$workspaceId"

        fun configRoot(profileId: String): String = "$CONFIG_PREFIX$profileId"

        fun workspaceTarget(path: String): Pair<String, String>? {
            if (!path.startsWith(WORKSPACE_PREFIX)) return null
            val rest = path.removePrefix(WORKSPACE_PREFIX)
            val profileId = rest.substringBefore('/')
            val workspaceId = rest.substringAfter('/', "").substringBefore('/')
            if (profileId.isBlank() || workspaceId.isBlank()) return null
            return profileId to workspaceId
        }
    }
}
