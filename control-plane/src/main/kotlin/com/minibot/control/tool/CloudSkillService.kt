package com.minibot.control.tool

import com.minibot.control.session.CloudPromptEnvironment
import com.minibot.control.session.SessionRecord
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

/**
 * 云端技能目录：全局技能在 profile 的 `~/.minibot/skills`，项目技能在工作区
 * `.minibot/skills`；同名项目级优先。技能正文只按需通过 `loadSkill` 返回，
 * 系统提示里只放入名称与描述，避免长正文占满上下文。
 */
class CloudSkillService(
    private val environment: CloudPromptEnvironment,
) {
    private val logger = LoggerFactory.getLogger(CloudSkillService::class.java)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class SkillSummary(
        val name: String,
        val description: String,
        val scope: String,
        val dir: Path,
        val instructions: String,
    )

    fun list(session: SessionRecord): List<SkillSummary> {
        val globalRoot = environment.profileHome(session)?.resolve("skills")
        val projectRoot = environment.workspaceRoot(session)?.resolve(".minibot")?.resolve("skills")
        val disabled = disabledNames(session, globalRoot?.parent, projectRoot?.parent)
        val project = scan(projectRoot, "project")
        val global = scan(globalRoot, "global")
        val merged = LinkedHashMap<String, SkillSummary>()
        project.forEach { merged[it.name.lowercase()] = it }
        global.forEach { merged.putIfAbsent(it.name.lowercase(), it) }
        return merged.values
            .filterNot { it.name.lowercase() in disabled }
            .sortedBy { it.name.lowercase() }
    }

    fun systemBlock(session: SessionRecord): String =
        list(session).joinToString("\n") {
            "- ${it.name}: ${it.description.ifBlank { "（无描述）" }}"
        }

    fun loadInstructions(session: SessionRecord, name: String): String? =
        list(session).firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }?.instructions

    private fun scan(root: Path?, scope: String): List<SkillSummary> {
        if (root == null || !Files.isDirectory(root)) return emptyList()
        return try {
            val paths = Files.walk(root, MAX_DEPTH).use { stream ->
                stream.iterator().asSequence().toList()
            }
            paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .filter { it.fileName.toString().equals(SKILL_FILE, true) || it.fileName.toString().equals(CLAUDE_FILE, true) }
                .mapNotNull { parse(it, scope) }
        } catch (error: Exception) {
            logger.warn("扫描云端技能目录失败: {}", root, error)
            emptyList()
        }
    }

    private fun parse(file: Path, scope: String): SkillSummary? = runCatching {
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
        SkillSummary(
            name = front["name"]?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: fallback,
            description = front["description"]?.toString()?.trim().orEmpty(),
            scope = scope,
            dir = file.parent,
            instructions = body.trim(),
        )
    }.onFailure {
        logger.warn("解析云端技能失败: {}", file, it)
    }.getOrNull()

    private fun disabledNames(session: SessionRecord, globalHome: Path?, projectMiniBot: Path?): Set<String> {
        val global = globalHome?.resolve(CONFIG_FILE)?.let(::readDisabled).orEmpty()
        val project = projectMiniBot?.resolve(CONFIG_FILE)?.let(::readDisabled).orEmpty()
        return (global + project).map { it.lowercase() }.toSet()
    }

    private fun readDisabled(file: Path): Set<String> = runCatching {
        if (!Files.isRegularFile(file)) return emptySet()
        val root = json.parseToJsonElement(Files.readString(file)).jsonObject
        root["disabled"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
    }.getOrElse {
        logger.warn("读取云端技能配置失败: {}", file, it)
        emptySet()
    }

    private companion object {
        const val SKILL_FILE = "SKILL.md"
        const val CLAUDE_FILE = "CLAUDE.md"
        const val CONFIG_FILE = "skills.json"
        const val MAX_DEPTH = 4
    }
}
