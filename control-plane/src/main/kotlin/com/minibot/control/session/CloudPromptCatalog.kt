package com.minibot.control.session

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/**
 * 云端提示词片段目录：内置片段来自 App 的 `assets/prompts`（构建时复制到
 * `prompts/local`），自定义覆盖按本地同一套优先级读取：
 * 项目 `workspace/.minibot/prompts.custom` > 全局 `profileHome/prompts.custom` > 内置。
 */
class CloudPromptCatalog(
    private val environment: CloudPromptEnvironment? = null,
) {
    private val logger = LoggerFactory.getLogger(CloudPromptCatalog::class.java)

    private data class BuiltinFragment(val number: Int, val file: String)

    fun renderMain(session: SessionRecord): String {
        val projectDir = customDir(session, project = true)
        val globalDir = customDir(session, project = false)
        val project = numberedFiles(projectDir)
        val global = numberedFiles(globalDir)
        val custom = LinkedHashMap<Int, String>()
        project.forEach { (number, file) -> custom[number] = read(file) }
        global.forEach { (number, file) -> custom.putIfAbsent(number, read(file)) }

        val numbers = LinkedHashSet<Int>()
        if (!builtinDisabled(projectDir, globalDir)) {
            numbers.addAll(MAIN_BUILTINS.map { it.number })
        }
        numbers.addAll(custom.keys)

        return numbers.sorted()
            .mapNotNull { number ->
                custom[number]?.takeIf { it.isNotBlank() }
                    ?: MAIN_BUILTINS.firstOrNull { it.number == number }
                        ?.let { builtin(it.file)?.takeIf(String::isNotBlank) }
            }
            .joinToString("\n\n")
            .trim()
    }

    /**
     * 云端专属的目录与权限规范；项目/全局自定义目录里放同号片段即可覆盖。
     * 这段独立于本地提示词，主代理与子代理都会注入，从编排层统一约束模型。
     */
    fun directoryPolicy(session: SessionRecord): String {
        val projectDir = customDir(session, project = true)
        val globalDir = customDir(session, project = false)
        val candidates = listOfNotNull(projectDir, globalDir)
        candidates.forEach { dir ->
            customFile(dir, "65-directory-permissions.md")?.let { return read(it) }
        }
        return builtin("cloud/65-directory-permissions.md").orEmpty()
    }

    fun renderAgent(name: String, session: SessionRecord): String {
        val projectDir = customDir(session, project = true)
        val globalDir = customDir(session, project = false)
        customFile(projectDir, name)?.let { return read(it) }
        customFile(globalDir, name)?.let { return read(it) }
        return builtin(name) ?: ""
    }

    fun renderCompaction(session: SessionRecord? = null): String {
        if (session != null) {
            val projectDir = customDir(session, project = true)
            val globalDir = customDir(session, project = false)
            customFile(projectDir, "agent/compact-summary.md")?.let { return read(it) }
            customFile(globalDir, "agent/compact-summary.md")?.let { return read(it) }
        }
        return builtin("agent/compact-summary.md").orEmpty()
    }

    /** 全局与工作区项目规则；各自 AGENTS.md 优先，CLAUDE.md 兜底。 */
    fun rules(session: SessionRecord): Pair<String?, String?> {
        val env = environment ?: return null to null
        val globalDir = env.profileHome(session)
        val projectDir = env.workspaceRoot(session)
        return readRule(globalDir) to readRule(projectDir)
    }

    fun isBuiltinDisabled(session: SessionRecord): Boolean =
        builtinDisabled(customDir(session, project = true), customDir(session, project = false))

    private fun readRule(dir: Path?): String? {
        if (dir == null || !dir.isDirectory()) return null
        val file = listOf("AGENTS.md", "CLAUDE.md")
            .map { dir.resolve(it) }
            .firstOrNull { it.isRegularFile() }
            ?: return null
        return runCatching { file.readText() }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { if (it.length > MAX_RULE_CHARS) it.take(MAX_RULE_CHARS) + "\n…（规则过长，已截断）" else it }
    }

    private fun customDir(session: SessionRecord, project: Boolean): Path? {
        val env = environment ?: return null
        val root = if (project) env.workspaceRoot(session) else env.profileHome(session)
        return if (project) {
            root?.resolve(".minibot")?.resolve(CUSTOM_DIR)
        } else {
            root?.resolve(CUSTOM_DIR)
        }
    }

    private fun numberedFiles(dir: Path?): Map<Int, Path> {
        if (dir == null || !dir.isDirectory()) return emptyMap()
        return runCatching {
            Files.newDirectoryStream(dir).use { entries ->
                entries.toList()
                    .filter { it.isRegularFile() }
                    .mapNotNull { path ->
                        NUMBERED.matchEntire(path.fileName.toString())?.groupValues?.get(1)
                            ?.toIntOrNull()
                            ?.let { number -> number to path }
                    }
                    .sortedBy { it.first }
                    .distinctBy { it.first }
            }
        }.getOrElse {
            logger.warn("扫描提示词覆盖目录失败: {}", dir, it)
            emptyList()
        }.toMap()
    }

    private fun customFile(dir: Path?, name: String): Path? =
        dir?.resolve(name)?.takeIf { it.isRegularFile() }

    private fun builtinDisabled(vararg dirs: Path?): Boolean =
        dirs.filterNotNull().any { it.resolve(DISABLE_BUILTIN).isRegularFile() }

    private fun read(path: Path): String =
        runCatching { path.readText().replace(LEADING_COMMENT, "").trim() }
            .getOrElse {
                logger.warn("读取提示词覆盖失败: {}", path, it)
                ""
            }

    private fun builtin(name: String): String? =
        CloudPromptCatalog::class.java.classLoader
            .getResourceAsStream("prompts/local/$name")
            ?.bufferedReader()
            ?.use { it.readText() }
            ?.replace(LEADING_COMMENT, "")
            ?.trim()

    private companion object {
        const val CUSTOM_DIR = "prompts.custom"
        const val DISABLE_BUILTIN = ".no-builtin"
        const val MAX_RULE_CHARS = 8_000
        val LEADING_COMMENT = Regex("(?s)^\\s*<!--.*?-->\\s*")
        val NUMBERED = Regex("""^(\d{2})-.+\.md$""")

        val MAIN_BUILTINS = listOf(
            BuiltinFragment(0, "00-identity.md"),
            BuiltinFragment(10, "10-communication.md"),
            BuiltinFragment(15, "15-project-rules.md"),
            BuiltinFragment(20, "20-coding-discipline.md"),
            BuiltinFragment(30, "30-comments.md"),
            BuiltinFragment(40, "40-approach.md"),
            BuiltinFragment(50, "50-safety.md"),
            BuiltinFragment(60, "60-tools-and-paths.md"),
            BuiltinFragment(70, "70-skills-and-mcp.md"),
            BuiltinFragment(99, "99-runtime-context.md"),
        )
    }
}
