package com.mini.bot.feature.agent.domain.tool.skill

import com.mini.bot.core.util.FileLogger
import com.mini.bot.feature.agent.domain.tool.AgentTool
import com.mini.bot.feature.agent.domain.tool.ParameterType
import com.mini.bot.feature.agent.domain.tool.PendingToolPermission
import com.mini.bot.feature.agent.domain.tool.ToolCapability
import com.mini.bot.feature.agent.domain.tool.ToolParameter
import com.mini.bot.feature.agent.domain.tool.ToolPermissionPolicy
import com.mini.bot.feature.agent.domain.tool.ToolResult
import com.mini.bot.feature.workspace.domain.FileAccessProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/**
 * 把写好的技能目录安装到技能库。
 *
 * 技能库有两处：当前工作区的 `~/.minibot/skills` 与跨项目共享的 `~/.minibot/skills`。
 * 安装只做整目录复制，且要求源目录里有 `SKILL.md`——缺了正文的目录装进去也加载不出来。
 * 已存在同名技能直接拒绝，避免静默覆盖用户改过的技能。
 */
class InstallSkillTool @Inject constructor(
    private val fileAccess: FileAccessProvider
) : AgentTool() {

    private companion object {
        const val TAG = "InstallSkillTool"
        const val SKILL_FILE = "SKILL.md"
        const val MAX_DEPTH = 8
        const val GLOBAL_ROOT = "~/.minibot/skills"
        const val PROJECT_SKILLS = "~/workspace/.minibot/skills"
    }

    override val name = "installSkill"
    override val description =
        "把已经写好的技能目录安装到技能库：scope=global 装到全局技能，scope=project 装到当前工作区项目技能。装完后用 loadSkill 读取使用。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.MODIFY_AGENT_CONFIG)

    override val parameters = mapOf(
        "name" to ToolParameter(
            "name",
            ParameterType.STRING,
            "技能名称，与目录名和 SKILL.md 里的名称保持一致。",
            required = true
        ),
        "scope" to ToolParameter(
            "scope",
            ParameterType.STRING,
            "安装位置：global（全局，所有工作区可用）或 project（仅当前工作区）。默认 project。",
            required = false
        ),
        "source" to ToolParameter(
            "source",
            ParameterType.STRING,
            "技能源目录，默认 ~/workspace/.minibot/skills/<name>。",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult = withContext(Dispatchers.IO) {
        val skillName = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
        if (skillName.isNullOrEmpty()) {
            return@withContext com.minibot.tool.ToolResult.Error("缺少必需参数：name", "MISSING_SKILL_NAME")
        }
        if (!skillName.matches(Regex("[A-Za-z0-9._-]{1,64}"))) {
            return@withContext com.minibot.tool.ToolResult.Error(
                "技能名称只能用字母、数字、点、下划线和短横线（不超过 64 字符）",
                "INVALID_SKILL_NAME"
            )
        }
        val scope = args["scope"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: "project"
        if (scope !in setOf("global", "project")) {
            return@withContext com.minibot.tool.ToolResult.Error("scope 只能是 global 或 project", "INVALID_SCOPE")
        }
        val source = args["source"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: "$PROJECT_SKILLS/$skillName"
        if (!fileAccess.exists(source) || !fileAccess.isDirectory(source)) {
            return@withContext com.minibot.tool.ToolResult.Error("找不到技能源目录：$source", "SKILL_SOURCE_MISSING")
        }
        if (!fileAccess.isFile("$source/$SKILL_FILE")) {
            return@withContext com.minibot.tool.ToolResult.Error("技能目录缺少 $SKILL_FILE：$source", "INVALID_SKILL")
        }
        val root = if (scope == "global") GLOBAL_ROOT else PROJECT_SKILLS
        val target = "$root/$skillName"
        if (fileAccess.exists(target)) {
            return@withContext com.minibot.tool.ToolResult.Error("同名技能已存在：$skillName", "SKILL_EXISTS")
        }

        val files = runCatching { fileAccess.listFilesRecursive(source, MAX_DEPTH) }.getOrElse { error ->
            FileLogger.w(TAG, "install_skill 扫描源目录失败: $source", error)
            return@withContext com.minibot.tool.ToolResult.Error(
                "读取技能目录失败：${error.message ?: error.javaClass.simpleName}",
                "SKILL_SCAN_FAILED"
            )
        }
        if (files.isEmpty()) {
            return@withContext com.minibot.tool.ToolResult.Error("技能目录里没有可安装的文件：$source", "INVALID_SKILL")
        }
        try {
            files.forEach { relative ->
                val bytes = fileAccess.readBytes("$source/$relative")
                fileAccess.writeBytes("$target/$relative", bytes)
            }
        } catch (error: Exception) {
            // 装一半的技能比没有更糟：清掉已写入的部分再报错，保证下次能干净重装。
            FileLogger.w(TAG, "install_skill 复制失败，回滚: $target", error)
            runCatching {
                fileAccess.listFilesRecursive(target, MAX_DEPTH).forEach { relative ->
                    fileAccess.delete("$target/$relative")
                }
                fileAccess.delete(target)
            }
            return@withContext com.minibot.tool.ToolResult.Error(
                "安装技能失败：${error.message ?: error.javaClass.simpleName}",
                "SKILL_INSTALL_FAILED"
            )
        }
        FileLogger.d(TAG, "install_skill 成功 name=$skillName scope=$scope files=${files.size}")
        com.minibot.tool.ToolResult.Success(
            JsonObject(
                mapOf(
                    "name" to JsonPrimitive(skillName),
                    "scope" to JsonPrimitive(scope),
                    "path" to JsonPrimitive(fileAccess.toDisplayPath(target)),
                    "file_count" to JsonPrimitive(files.size)
                )
            )
        )
    }

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val skillName = args["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val scope = args["scope"]?.jsonPrimitive?.contentOrNull?.lowercase()?.takeIf { it.isNotEmpty() } ?: "project"
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认安装技能",
            summary = "AI 请求安装技能「$skillName」到${if (scope == "global") "全局" else "当前工作区"}",
            details = "来源：${args["source"]?.jsonPrimitive?.contentOrNull ?: "默认技能目录"}",
            argsPreview = argsPreview
        )
    }
}
