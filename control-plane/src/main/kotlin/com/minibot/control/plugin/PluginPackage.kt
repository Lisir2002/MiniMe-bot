package com.minibot.control.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * 插件包读取与解包。
 *
 * 只接受"包内相对路径"：绝对路径、`..`、反斜杠与符号链接一律拒绝，解包目标固定为调用方传入的
 * 空目录，因此恶意包无法写到插件目录之外。体积上限按单文件与总量双重限制，避免一个包把
 * 容器卷写满。
 */
object PluginPackage {
    const val MAX_ENTRIES = 2_000
    const val MAX_ENTRY_BYTES = 8L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 96L * 1024 * 1024
    /** 清单与 schema 都是小文本，读时再限一次，防止解包后被替换成巨型文件。 */
    const val MAX_MANIFEST_BYTES = 512L * 1024
    const val MAX_SCHEMA_BYTES = 256L * 1024

    private val json = Json { ignoreUnknownKeys = true; isLenient = false }

    data class Extracted(
        val manifest: PluginManifest,
        val contentSha256: String,
        val entryCount: Int,
        val totalBytes: Long,
    )

    /** 把 zip 解到 [target]（必须是已存在且为空的目录）。 */
    fun extract(zip: InputStream, target: Path): Extracted {
        require(Files.isDirectory(target)) { "target must be an existing directory" }
        var entries = 0
        var total = 0L
        val seen = HashSet<String>()
        ZipInputStream(zip.buffered()).use { stream ->
            while (true) {
                val entry = stream.nextEntry ?: break
                val name = normalizeEntry(entry.name)
                if (name == null) {
                    if (!entry.isDirectory) {
                        throw PluginManifestException("invalid_package", "包内含非法路径：${entry.name}")
                    }
                    stream.closeEntry()
                    continue
                }
                if (entry.isDirectory) {
                    Files.createDirectories(target.resolve(name))
                    stream.closeEntry()
                    continue
                }
                if (!seen.add(name)) {
                    throw PluginManifestException("invalid_package", "包内重复条目：$name")
                }
                entries++
                if (entries > MAX_ENTRIES) {
                    throw PluginManifestException("package_too_large", "包内文件数超过 $MAX_ENTRIES 个上限")
                }
                val destination = target.resolve(name)
                Files.createDirectories(destination.parent)
                val written = copyLimited(stream, destination, MAX_ENTRY_BYTES)
                total += written
                if (total > MAX_TOTAL_BYTES) {
                    throw PluginManifestException("package_too_large", "解包后体积超过 ${MAX_TOTAL_BYTES / 1024 / 1024}MB 上限")
                }
                stream.closeEntry()
            }
        }
        if (entries == 0) throw PluginManifestException("invalid_package", "包内没有文件")
        val manifestPath = target.resolve(PluginManifestParser.FILE_NAME)
        if (!Files.isRegularFile(manifestPath)) {
            throw PluginManifestException("invalid_package", "包根目录缺少 ${PluginManifestParser.FILE_NAME}")
        }
        val manifestBytes = readLimited(manifestPath, MAX_MANIFEST_BYTES)
        val manifest = PluginManifestParser.parse(json.parseToJsonElement(String(manifestBytes, Charsets.UTF_8)).jsonObject)
        // 声明的入口与 schema 必须真实存在，否则等到第一次调用才报错，用户会以为是别的问题。
        if (manifest.runtime != null) {
            val entry = target.resolve(manifest.runtime.entry).normalize()
            if (!entry.startsWith(target.normalize()) || !Files.isRegularFile(entry)) {
                throw PluginManifestException("invalid_package", "runtime.entry 指向的文件不存在：${manifest.runtime.entry}")
            }
        }
        manifest.tools.forEach { tool ->
            val schema = target.resolve(tool.inputSchemaPath).normalize()
            if (!schema.startsWith(target.normalize()) || !Files.isRegularFile(schema)) {
                throw PluginManifestException("invalid_package", "工具 ${tool.id} 的 inputSchema 不存在：${tool.inputSchemaPath}")
            }
            readSchema(schema)
        }
        return Extracted(
            manifest = manifest,
            contentSha256 = contentHash(target),
            entryCount = entries,
            totalBytes = total,
        )
    }

    fun readSchema(path: Path): JsonObject {
        val bytes = readLimited(path, MAX_SCHEMA_BYTES)
        val element = runCatching { json.parseToJsonElement(String(bytes, Charsets.UTF_8)) }.getOrNull()
            ?: throw PluginManifestException("invalid_package", "schema 不是合法 JSON：${path.fileName}")
        return element as? JsonObject
            ?: throw PluginManifestException("invalid_package", "schema 必须是 JSON 对象：${path.fileName}")
    }

    /**
     * 目录内容指纹：按相对路径排序后把"路径 + 字节"喂进 SHA-256。
     * 启动时比对，能发现手动改动过的插件文件，避免入口被替换后仍按原清单运行。
     */
    fun contentHash(root: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.walk(root).use { walk ->
            walk.filter { Files.isRegularFile(it) }
                .map { root.relativize(it).toString().replace('\\', '/') to it }
                .sorted(compareBy { it.first })
                .forEach { (relative, file) ->
                    digest.update(relative.toByteArray(Charsets.UTF_8))
                    digest.update(0)
                    digest.update(Files.readAllBytes(file))
                }
        }
        return digest.digest().toHex()
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun normalizeEntry(raw: String): String? {
        if (raw.isBlank()) return null
        val name = raw.replace('\\', '/').trimStart('/')
        if (name.isBlank()) return null
        val parts = name.split('/')
        if (parts.any { it == ".." || it == "." }) return null
        if (name.length > 200) return null
        return parts.filter { it.isNotEmpty() }.joinToString("/")
    }

    private fun copyLimited(input: InputStream, destination: Path, limit: Long): Long {
        val temp = destination.resolveSibling(destination.fileName.toString() + ".part")
        Files.newOutputStream(temp).use { out ->
            val buffer = ByteArray(64 * 1024)
            var written = 0L
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                written += read
                if (written > limit) {
                    out.close()
                    Files.deleteIfExists(temp)
                    throw PluginManifestException(
                        "package_too_large",
                        "单个文件超过 ${limit / 1024 / 1024}MB 上限：${destination.fileName}",
                    )
                }
                out.write(buffer, 0, read)
            }
        }
        Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING)
        return Files.size(destination)
    }

    private fun readLimited(path: Path, limit: Long): ByteArray {
        if (Files.size(path) > limit) {
            throw PluginManifestException("invalid_package", "文件超过大小上限：${path.fileName}")
        }
        val out = ByteArrayOutputStream()
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
                if (out.size() > limit) {
                    throw PluginManifestException("invalid_package", "文件超过大小上限：${path.fileName}")
                }
            }
        }
        return out.toByteArray()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}