package com.minibot.control.tool

import com.minibot.control.session.CloudPromptEnvironment
import com.minibot.control.session.SessionRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import org.yaml.snakeyaml.Yaml
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

data class CloudSkillError(
    val code: String,
    val message: String,
    val status: Int,
)

class CloudSkillException(val error: CloudSkillError) : RuntimeException(error.message)

/** 云端技能条目：同时承载系统提示需要的名称/描述与设置页需要的正文。 */
data class CloudSkill(
    val name: String,
    val description: String,
    val scope: String,
    val disabled: Boolean,
    val instructions: String,
    val requiredTools: List<String>,
    val dir: Path,
)

/** 安装技能请求：来源目录在容器工作区内，落点由 scope 决定。 */
data class CloudSkillInstall(
    val name: String,
    val scope: String = "project",
    val source: String? = null,
)

/** 设置页保存技能时提交的完整内容，作用域与编辑前名称用于定位目录。 */
data class CloudSkillSave(
    val name: String,
    val description: String,
    val instructions: String,
    val requiredTools: List<String> = emptyList(),
    val scope: String,
    val originalName: String? = null,
)

/**
 * 云端技能目录：全局技能在 profile 的 `~/.minibot/skills`，项目技能在工作区
 * `.minibot/skills`；同名项目级优先。技能正文只按需通过 `loadSkill` 返回，
 * 系统提示里只放入名称与描述，避免长正文占满上下文。
 *
 * 控制面同时承担设置页的读写：全局目录在容器里只读挂载，但控制面从宿主卷写入，
 * 所以 App 仍能像本地设置页一样新建、编辑、启停和删除技能。
 */
class CloudSkillService(
    private val environment: CloudPromptEnvironment,
) {
    private val logger = LoggerFactory.getLogger(CloudSkillService::class.java)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun list(session: SessionRecord): List<CloudSkill> =
        list(session.profileId, session.workspaceId)

    fun list(profileId: String, workspaceId: String?): List<CloudSkill> {
        val globalRoot = profileHome(profileId)?.resolve(SKILLS_DIR)
        val projectRoot = workspaceRoot(profileId, workspaceId)?.resolve(MINIBOT_DIR)?.resolve(SKILLS_DIR)
        val disabled = disabledNames(globalRoot?.parent, projectRoot?.parent)
        val project = scan(projectRoot, "project")
        val global = scan(globalRoot, "global")
        val merged = LinkedHashMap<String, CloudSkill>()
        project.forEach { merged[it.name.lowercase()] = it }
        global.forEach { merged.putIfAbsent(it.name.lowercase(), it) }
        return merged.values
            .map { it.copy(disabled = it.name.lowercase() in disabled) }
            .sortedBy { it.name.lowercase() }
    }

    fun systemBlock(session: SessionRecord): String =
        list(session).joinToString("\n") {
            "- ${it.name}: ${it.description.ifBlank { "（无描述）" }}"
        }

    fun loadInstructions(session: SessionRecord, name: String): String? =
        list(session).firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }?.instructions

    /**
     * 新建或编辑技能。编辑时 [CloudSkillSave.originalName] 指向旧名称；名称改了只改
     * frontmatter，不搬目录，避免技能正文按目录引用脚本时断链（与本地设置页一致）。
     */
    fun save(profileId: String, workspaceId: String?, request: CloudSkillSave): CloudSkill {
        val scope = normalizeScope(request.scope)
        val name = request.name.trim()
        if (!isValidName(name)) throw badRequest("invalid_skill_name", "技能名称不合法")
        if (request.instructions.isBlank()) throw badRequest("empty_skill", "技能正文不能为空")
        val root = scopeRoot(profileId, workspaceId, scope)
        val entries = list(profileId, workspaceId).filter { it.scope == scope }
        val existing = request.originalName?.let { old ->
            entries.firstOrNull { it.name.equals(old, ignoreCase = true) }
        }
        val keepingName = existing != null && existing.name.equals(name, ignoreCase = true)
        if (!keepingName && entries.any { it.name.equals(name, ignoreCase = true) }) {
            throw conflict("skill_exists", "同名技能已存在")
        }
        val dir = existing?.dir ?: root.resolve(name)
        return try {
            Files.createDirectories(dir)
            val target = instructionFile(dir) ?: dir.resolve(SKILL_FILE)
            val tmp = dir.resolve(".${target.fileName}.tmp")
            Files.writeString(tmp, serialize(request.copy(name = name, description = request.description.take(MAX_DESCRIPTION))))
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            parse(target, scope, disabled = false)
                ?: throw badRequest("invalid_skill", "技能内容无法解析")
        } catch (error: CloudSkillException) {
            throw error
        } catch (error: Exception) {
            logger.warn("保存云端技能失败: profile={}, scope={}, name={}", profileId, scope, name, error)
            throw CloudSkillException(CloudSkillError("io_failed", "保存技能失败", 500))
        }
    }

    /**
     * 把工作区里已经写好的技能目录安装到技能库。
     *
     * 模型在容器里直接写文件无法区分“装到全局”还是“装到项目”，也容易落到错误目录；
     * 这里由控制面按作用域决定落点，宿主卷上直接复制，安装完立刻出现在设置页里。
     */
    fun install(profileId: String, workspaceId: String?, request: CloudSkillInstall): CloudSkill {
        val scope = normalizeScope(request.scope)
        val name = request.name.trim()
        if (!isValidName(name)) throw badRequest("invalid_skill_name", "技能名称不合法")
        val target = scopeRoot(profileId, workspaceId, scope).resolve(name)
        val source = resolveSource(profileId, workspaceId, request.source, name)
            ?: throw badRequest("skill_source_missing", "找不到技能源目录：${request.source ?: name}")
        if (!Files.isDirectory(source)) throw badRequest("skill_source_missing", "技能源目录不存在：$source")
        if (!Files.isRegularFile(source.resolve(SKILL_FILE))) {
            throw badRequest("invalid_skill", "技能目录缺少 SKILL.md")
        }
        if (Files.exists(target)) {
            throw badRequest("skill_exists", "同名技能已存在：$name")
        }
        try {
            Files.createDirectories(target)
            Files.walk(source).use { paths ->
                paths.forEach { path ->
                    val relative = source.relativize(path)
                    if (relative.toString().isBlank()) return@forEach
                    val destination = target.resolve(relative.toString())
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(destination)
                    } else {
                        Files.createDirectories(destination.parent)
                        Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
        } catch (error: Exception) {
            logger.warn("安装云端技能失败: profile={}, scope={}, name={}", profileId, scope, name, error)
            runCatching {
                Files.walk(target).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
            throw CloudSkillException(CloudSkillError("io_failed", "安装技能失败", 500))
        }
        return list(profileId, workspaceId).firstOrNull {
            it.scope == scope && it.name.equals(name, ignoreCase = true)
        } ?: throw CloudSkillException(CloudSkillError("invalid_skill", "技能安装后无法解析", 400))
    }

    /** 来源既可以是工作区内的相对路径，也可以是容器里的 `/workspace/...` 绝对路径。 */
    private fun resolveSource(
        profileId: String,
        workspaceId: String?,
        source: String?,
        name: String,
    ): Path? {
        val workspace = workspaceRoot(profileId, workspaceId) ?: return null
        val raw = source?.trim()?.takeIf { it.isNotBlank() }
            ?: return workspace.resolve(MINIBOT_DIR).resolve(SKILLS_DIR).resolve(name)
        val relative = raw.removePrefix("/workspace").trimStart('/')
        val resolved = if (relative.isBlank()) workspace else workspace.resolve(relative).normalize()
        return resolved.takeIf { it.startsWith(workspace) }
    }

    fun delete(profileId: String, workspaceId: String?, name: String, scopeValue: String): Boolean {
        val scope = normalizeScope(scopeValue)
        val entry = list(profileId, workspaceId).firstOrNull {
            it.scope == scope && it.name.equals(name.trim(), ignoreCase = true)
        } ?: return false
        if (!Files.isDirectory(entry.dir)) return false
        return try {
            Files.walk(entry.dir).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
            true
        } catch (error: Exception) {
            logger.warn("删除云端技能失败: {}", entry.dir, error)
            false
        }
    }

    /** 写入指定作用域的 `skills.json`；返回当前生效的禁用集合由下一次 list 计算。 */
    fun setDisabled(profileId: String, workspaceId: String?, name: String, scopeValue: String, disabled: Boolean) {
        val scope = normalizeScope(scopeValue)
        val configRoot = if (scope == "global") {
            profileHome(profileId) ?: throw ioError("profile 目录不可用")
        } else {
            workspaceRoot(profileId, workspaceId)?.resolve(MINIBOT_DIR) ?: throw ioError("工作区目录不可用")
        }
        val names = readDisabled(configRoot).toMutableSet()
        if (disabled) names.add(name.trim()) else names.remove(name.trim())
        val target = configRoot.resolve(CONFIG_FILE)
        Files.createDirectories(target.parent)
        val tmp = target.resolveSibling("${target.fileName}.tmp")
        // 保持与本地一致的 `{"disabled":[...]}` 结构。
        Files.writeString(tmp, buildString {
            append("{\n  \"disabled\": [")
            append(names.sorted().joinToString(", ") { quote(it) })
            append("]\n}\n")
        })
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun scopeRoot(profileId: String, workspaceId: String?, scope: String): Path {
        val root = if (scope == "global") {
            profileHome(profileId)?.resolve(SKILLS_DIR)
        } else {
            workspaceRoot(profileId, workspaceId)?.resolve(MINIBOT_DIR)?.resolve(SKILLS_DIR)
        } ?: throw ioError("技能目录不可用")
        Files.createDirectories(root)
        return root
    }

    private fun profileHome(profileId: String): Path? = environment.profileHome(profileId)

    private fun workspaceRoot(profileId: String, workspaceId: String?): Path? =
        environment.workspaceRoot(profileId, workspaceId)

    private fun scan(root: Path?, scope: String): List<CloudSkill> {
        if (root == null || !Files.isDirectory(root)) return emptyList()
        return try {
            val paths = Files.walk(root, MAX_DEPTH).use { stream ->
                stream.iterator().asSequence().toList()
            }
            paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .filter { it.fileName.toString().equals(SKILL_FILE, true) || it.fileName.toString().equals(CLAUDE_FILE, true) }
                .mapNotNull { parse(it, scope, disabled = false) }
        } catch (error: Exception) {
            logger.warn("扫描云端技能目录失败: {}", root, error)
            emptyList()
        }
    }

    private fun parse(file: Path, scope: String, disabled: Boolean): CloudSkill? = runCatching {
        val text = Files.readString(file)
        val normalized = text.replace("\r\n", "\n")
        val (front, body) = if (normalized.startsWith("---\n")) {
            val end = normalized.indexOf("\n---", startIndex = 3)
            if (end < 0) emptyMap<String, Any?>() to normalized
            else {
                val block = normalized.substring(4, end)
                val rest = normalized.substring(end + 4).removePrefix("\n")
                @Suppress("UNCHECKED_CAST")
                (Yaml().load<Map<String, Any?>>(block) ?: emptyMap<String, Any?>()) to rest
            }
        } else emptyMap<String, Any?>() to normalized
        val fallback = file.parent?.fileName?.toString()?.ifBlank { "skill" } ?: "skill"
        val requiredTools = (front["required_tools"] as? List<*>)
            ?.filterIsInstance<String>()
            .orEmpty()
        CloudSkill(
            name = front["name"]?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: fallback,
            description = front["description"]?.toString()?.trim().orEmpty().take(MAX_DESCRIPTION),
            scope = scope,
            disabled = disabled,
            instructions = body.trim(),
            requiredTools = requiredTools,
            dir = file.parent,
        )
    }.onFailure {
        logger.warn("解析云端技能失败: {}", file, it)
    }.getOrNull()

    private fun instructionFile(dir: Path): Path? {
        val files = runCatching { Files.list(dir).use { stream -> stream.iterator().asSequence().toList() } }.getOrNull() ?: return null
        return files.firstOrNull { it.fileName.toString().equals(SKILL_FILE, true) }
            ?: files.firstOrNull { it.fileName.toString().equals(CLAUDE_FILE, true) }
    }

    private fun disabledNames(globalRoot: Path?, projectRoot: Path?): Set<String> {
        val global = globalRoot?.let(::readDisabled).orEmpty()
        val project = projectRoot?.let(::readDisabled).orEmpty()
        return (global + project).map { it.lowercase() }.toSet()
    }

    private fun readDisabled(root: Path): Set<String> = runCatching {
        // scopeRoot 已创建技能目录；配置文件也可能存在于尚未创建技能目录的旧 profile，
        // 因此这里按父目录定位，避免因为目录不存在而误判为空。
        val file = root.resolve(CONFIG_FILE)
        if (!Files.isRegularFile(file)) return emptySet()
        val obj = json.parseToJsonElement(Files.readString(file)).jsonObject
        obj["disabled"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
    }.getOrElse {
        logger.warn("读取云端技能配置失败: {}", root, it)
        emptySet()
    }

    private fun serialize(request: CloudSkillSave): String = buildString {
        appendLine("---")
        appendLine("name: ${quote(request.name)}")
        appendLine("description: ${quote(request.description.take(MAX_DESCRIPTION))}")
        if (request.requiredTools.isNotEmpty()) {
            appendLine("required_tools: [${request.requiredTools.joinToString(", ") { quote(it) }}]")
        }
        appendLine("---")
        appendLine(request.instructions.trim())
    }

    private fun quote(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"").replace(Regex("\\s*\\n\\s*"), " ").trim()}\""

    private fun normalizeScope(value: String): String = when (value.trim().lowercase()) {
        "global" -> "global"
        "project" -> "project"
        else -> throw badRequest("invalid_scope", "scope 必须是 global 或 project")
    }

    private fun isValidName(name: String): Boolean =
        name.isNotBlank() && name.length <= MAX_NAME_LENGTH && name != "." && name != ".." &&
            name.none { it in ILLEGAL_NAME_CHARS || it.isISOControl() }

    private fun badRequest(code: String, message: String) =
        CloudSkillException(CloudSkillError(code, message, 400))

    private fun conflict(code: String, message: String) =
        CloudSkillException(CloudSkillError(code, message, 409))

    private fun ioError(message: String) =
        CloudSkillException(CloudSkillError("io_failed", message, 503))

    private companion object {
        const val SKILLS_DIR = "skills"
        const val MINIBOT_DIR = ".minibot"
        const val SKILL_FILE = "SKILL.md"
        const val CLAUDE_FILE = "CLAUDE.md"
        const val CONFIG_FILE = "skills.json"
        const val MAX_DEPTH = 4
        const val MAX_DESCRIPTION = 500
        const val MAX_NAME_LENGTH = 64
        val ILLEGAL_NAME_CHARS = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    }
}
