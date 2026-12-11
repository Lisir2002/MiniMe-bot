package com.minibot.control.session

import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/** 云端设置页看到的一个提示词片段；scope 为 project / global / builtin。 */
@Serializable
data class CloudPromptFragment(
    val number: Int,
    val title: String,
    val scope: String,
    val content: String,
    val description: String,
    val editable: Boolean,
)

@Serializable
data class CloudPromptList(
    val fragments: List<CloudPromptFragment>,
    val builtinDisabled: Boolean,
    val workspaceId: String? = null,
)

/**
 * 云端提示词设置页的数据源：按 profile + 工作区读写 `prompts.custom` 目录。
 *
 * 与本地设置页语义一致：同一编号只生效优先级最高的一层，
 * 项目 `工作区/.minibot/prompts.custom` > 全局 `profileHome/prompts.custom` > 内置片段。
 * 内置片段来自打包进控制面的 `prompts/local`（构建时从 App 的 assets/prompts 复制）。
 */
class CloudPromptStore(
    private val environment: CloudPromptEnvironment,
) {
    private val logger = LoggerFactory.getLogger(CloudPromptStore::class.java)

    fun list(profileId: String, workspaceId: String?): CloudPromptList {
        val projectDir = projectDir(profileId, workspaceId)
        val globalDir = globalDir(profileId)
        val project = numberedFiles(projectDir)
        val global = numberedFiles(globalDir)
        val disabled = isBuiltinDisabled(projectDir, globalDir)

        val numbers = LinkedHashSet<Int>()
        if (!disabled) numbers.addAll(BUILTINS.keys)
        numbers.addAll(project.keys)
        numbers.addAll(global.keys)

        val fragments = numbers.sorted().mapNotNull { number ->
            project[number]?.let { file -> fragmentFromFile(file, number, "project") }
                ?: global[number]?.let { file -> fragmentFromFile(file, number, "global") }
                ?: builtinFragment(number)
        }
        return CloudPromptList(fragments = fragments, builtinDisabled = disabled, workspaceId = workspaceId)
    }

    fun save(
        profileId: String,
        workspaceId: String?,
        number: Int,
        title: String,
        content: String,
        scopeValue: String,
        previousNumber: Int? = null,
    ): CloudPromptFragment {
        require(number in 0..99) { "提示词编号必须在 0-99 之间" }
        val scope = if (scopeValue.equals("project", ignoreCase = true) && workspaceId != null) "project" else "global"
        val target = (if (scope == "project") projectDir(profileId, workspaceId) else globalDir(profileId))
            ?: throw IllegalStateException("提示词目录不可用")
        val safeTitle = sanitizeTitle(title)
        try {
            Files.createDirectories(target)
            // 同一编号只保留一份：各可写层里的旧文件先清掉，否则优先级高的旧文件会盖住新写的。
            deleteNumber(projectDir(profileId, workspaceId), number)
            deleteNumber(globalDir(profileId), number)
            if (previousNumber != null && previousNumber != number) {
                deleteNumber(projectDir(profileId, workspaceId), previousNumber)
                deleteNumber(globalDir(profileId), previousNumber)
            }
            val file = target.resolve("%02d-%s.md".format(number, safeTitle))
            val tmp = target.resolve(".${file.fileName}.tmp")
            Files.writeString(tmp, content)
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return fragmentFromFile(file, number, scope)
        } catch (error: Exception) {
            logger.warn("保存云端提示词失败: profile={}, number={}", profileId, number, error)
            throw error
        }
    }

    fun delete(profileId: String, workspaceId: String?, number: Int, scopeValue: String): Boolean {
        val scopes = when {
            scopeValue.equals("project", true) -> listOfNotNull(projectDir(profileId, workspaceId))
            scopeValue.equals("global", true) -> listOfNotNull(globalDir(profileId))
            // 未指定时按优先级删：项目层删掉后自然回落到全局层。
            else -> listOfNotNull(projectDir(profileId, workspaceId), globalDir(profileId))
        }
        var deleted = false
        scopes.forEach { dir -> deleted = deleteNumber(dir, number) || deleted }
        return deleted
    }

    fun setBuiltinDisabled(profileId: String, disabled: Boolean) {
        // 标记与全局层对齐：内置片段是所有工作区共享的，不能按单个工作区关掉。
        val dir = globalDir(profileId) ?: throw IllegalStateException("提示词目录不可用")
        try {
            Files.createDirectories(dir)
            val marker = dir.resolve(DISABLE_BUILTIN)
            if (disabled) Files.writeString(marker, "") else Files.deleteIfExists(marker)
        } catch (error: Exception) {
            logger.warn("切换云端内置提示词开关失败: profile={}", profileId, error)
            throw error
        }
    }

    private fun fragmentFromFile(file: Path, number: Int, scope: String): CloudPromptFragment {
        val content = runCatching { file.readText() }.getOrDefault("")
        val name = file.fileName.toString().removeSuffix(".md")
        return CloudPromptFragment(
            number = number,
            title = name.substringAfter('-', name),
            scope = scope,
            content = content,
            description = DESCRIPTION.find(content)?.groupValues?.get(1)?.trim().orEmpty(),
            editable = true,
        )
    }

    private fun builtinFragment(number: Int): CloudPromptFragment? {
        val file = BUILTINS[number] ?: return null
        val content = readResource(file) ?: return null
        return CloudPromptFragment(
            number = number,
            title = file.substringAfterLast('/').removeSuffix(".md").substringAfter('-', ""),
            scope = "builtin",
            content = content,
            description = DESCRIPTION.find(content)?.groupValues?.get(1)?.trim().orEmpty(),
            editable = false,
        )
    }

    /** 内置片段在 `prompts/local`（App 资产副本）；云端专属片段放在 `prompts/cloud`。 */
    private fun readResource(name: String): String? {
        val loader = CloudPromptStore::class.java.classLoader
        return runCatching {
            listOf("prompts/local/$name", "prompts/$name").firstNotNullOfOrNull { path ->
                loader.getResourceAsStream(path)?.bufferedReader()?.use { it.readText() }
            }
        }.getOrNull()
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
            logger.warn("扫描云端提示词目录失败: {}", dir, it)
            emptyList()
        }.toMap()
    }

    private fun deleteNumber(dir: Path?, number: Int): Boolean {
        if (dir == null || !dir.isDirectory()) return false
        val prefix = "%02d-".format(number)
        val files = dir.toFile().listFiles { file ->
            file.isFile && NUMBERED.matches(file.name) && file.name.startsWith(prefix)
        } ?: return false
        var deleted = false
        files.forEach { deleted = it.delete() || deleted }
        return deleted
    }

    private fun isBuiltinDisabled(vararg dirs: Path?): Boolean =
        dirs.filterNotNull().any { Files.isRegularFile(it.resolve(DISABLE_BUILTIN)) }

    private fun projectDir(profileId: String, workspaceId: String?): Path? =
        if (workspaceId.isNullOrBlank()) {
            null
        } else {
            environment.workspaceRoot(profileId, workspaceId)?.resolve(MINIBOT_DIR)?.resolve(CUSTOM_DIR)
        }

    private fun globalDir(profileId: String): Path? =
        environment.profileHome(profileId)?.resolve(CUSTOM_DIR)

    private fun sanitizeTitle(title: String): String =
        title.trim().replace(Regex("[^A-Za-z0-9._\\u4e00-\\u9fa5-]"), "-").take(40).ifBlank { "fragment" }

    private companion object {
        const val CUSTOM_DIR = "prompts.custom"
        const val MINIBOT_DIR = ".minibot"
        const val DISABLE_BUILTIN = ".no-builtin"
        val NUMBERED = Regex("""^(\d{2})-.+\.md$""")
        val DESCRIPTION = Regex("^\\s*<!--\\s*(.*?)\\s*-->", RegexOption.DOT_MATCHES_ALL)

        /** 与 CloudPromptCatalog 保持一致：内置片段编号 → 打包文件名。 */
        val BUILTINS: Map<Int, String> = linkedMapOf(
            0 to "00-identity.md",
            10 to "10-communication.md",
            15 to "15-project-rules.md",
            20 to "20-coding-discipline.md",
            30 to "30-comments.md",
            40 to "40-approach.md",
            50 to "50-safety.md",
            60 to "60-tools-and-paths.md",
            // 云端专属的目录与权限规范，单独一段，可被同号覆盖。
            65 to "cloud/65-directory-permissions.md",
            70 to "70-skills-and-mcp.md",
            99 to "99-runtime-context.md",
        )
    }
}
