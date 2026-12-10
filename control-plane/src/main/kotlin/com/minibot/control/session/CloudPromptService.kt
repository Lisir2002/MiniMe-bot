package com.minibot.control.session

import com.minibot.control.tool.CloudMemoryService
import com.minibot.control.tool.CloudSkillService
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * 云端系统提示词：静态规则与 App 的 `assets/prompts` 同源，动态部分按云端真实能力注入。
 *
 * 与本地的差异只在运行时：路径统一为 `/workspace`，Android 宿主工具、目标循环和 MCP
 * 连接管理不存在时从提示词中剔除，避免模型按本地说明调用云端没有的工具。
 */
class CloudPromptService(
    private val catalog: CloudPromptCatalog = CloudPromptCatalog(),
    private val skills: CloudSkillService? = null,
    private val memories: CloudMemoryService? = null,
) {
    private val mainPreamble: String by lazy { load("prompts/cloud-main.md") }
    private fun cloudOnlyNote(workspace: String) = """
        ## 云端运行边界
        - 你运行在云端工作区容器，当前项目根为 `$workspace`；不要假设能访问用户手机本地文件或宿主 Android 系统。
        - 云端不提供 Android 宿主工具、目标循环和 MCP 连接管理；涉及这些能力的本地说明不适用于当前环境。
        - 云端容器以 root 身份运行，删除、覆盖、系统包安装等操作仍按谨慎执行规则处理，不能因为工具自动批准就跳过确认。

        ## 目录规范（容器内）
        - `/workspace`：当前工作区根，也是唯一允许写业务文件的目录；项目根、cwd、相对路径都基于它。
        - `/workspace/.minibot/skills`：项目技能目录。安装“本项目技能”写这里，设置页按当前工作区读取。
        - `/root/.minibot/skills`：全局技能目录，读写挂载。安装“全局技能”写这里，设置页全局列表立刻可见。
        - `/workspace/.minibot/outputs`：工具长输出落盘目录，只写日志，不要当成交付文件。
        - `/workspace/.minibot/tmp`：命令行临时文件目录，可随时清理；需要临时文件放这里，不要污染工作区根。
        - `/workspace/.minibot/prompts`：项目级提示词与规则覆盖，由设置页维护。
        - 容器系统目录（`/etc`、`/usr`、`/var` 等）不属于工作区，禁止在对话里交付这些路径。
        - 安装技能的判定：用户说“全局技能”写 `/root/.minibot/skills/<名字>`；说“项目技能”或未指定写 `/workspace/.minibot/skills/<名字>`。

        ## 文件写入规范
        - 改已有文件优先 `editFile`；整文件新建才用 `writeFile`，单次内容不超过 32KB。
        - 超过 32KB 的文件必须分块：先 `writeFile` 写首块，再用 `appendFile` 追加后续块，最后 `readFile` 复核结尾几行。
        - 写入前先 `readFile` 确认现有内容，避免覆盖用户改动；文本统一 UTF-8、LF 换行，不要写 CRLF 或 BOM。
        - 代码与配置文件写完要能直接使用：JSON 不能有尾逗号，脚本首行要带 shebang，缩进与原文件保持一致。
        - 交付文件放在 `/workspace` 下的明确子目录（如 `/workspace/output`），临时产物放 `/workspace/.minibot/tmp`。
    """.trimIndent()

    fun systemPrompt(session: SessionRecord, vision: Boolean = true): String {
        val base = if (session.subagentDepth > 0) subagentPrompt(session) else mainPrompt(session)
        val adapted = CloudPromptAdapter.adapt(base)
        val modeBlock = if (session.mode == "PLAN") planBlock(session) else ""
        val workspace = session.workspacePath?.takeIf { it.isNotBlank() } ?: "/workspace"
        return buildString {
            append(adapted.trim())
            append("\n\n").append(cloudOnlyNote(workspace))
            if (modeBlock.isNotBlank()) append("\n\n").append(modeBlock.trim())
            if (!vision) append("\n\n").append(visionBlock())
        }.trim()
    }

    fun compactionPrompt(session: SessionRecord? = null): String =
        catalog.renderCompaction(session)
            .replace(Regex("(?s)^\\s*<!--.*?-->\\s*"), "")
            .trim()

    private fun mainPrompt(session: SessionRecord): String {
        val static = catalog.renderMain(session)
        val memory = memories?.systemBlocks(session)
        val rules = catalog.rules(session)
        val skillsBlock = skills?.systemBlock(session).orEmpty().ifBlank { "（暂无技能）" }
        val values = mapOf(
            "MINIBOT_SKILLS" to skillsBlock,
            "MINIBOT_SUBAGENTS" to "- 通用子代理：由 `task` 派发，拥有独立上下文和云端完整工具集；简单或紧密耦合的任务自行完成。",
            "MINIBOT_MEMORY_GLOBAL" to (memory?.global ?: "（暂无）"),
            "MINIBOT_MEMORY_PROJECT" to (memory?.project ?: "（暂无）"),
            "MINIBOT_PROJECT_RULES_GLOBAL" to (rules.first ?: "（无）"),
            "MINIBOT_PROJECT_RULES_PROJECT" to (rules.second ?: "（无）"),
            "MINIBOT_WORKSPACE" to (session.workspacePath?.takeIf { it.isNotBlank() } ?: "/workspace"),
            "MINIBOT_ENVIRONMENT" to "云端工作区容器（root，工作区隔离）",
            "MINIBOT_DATE" to LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE),
            "MINIBOT_GOAL" to "",
        )
        val rendered = replace(static, values)
        return listOf(mainPreamble.trim(), rendered.trim())
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    }

    private fun subagentPrompt(session: SessionRecord): String {
        val base = catalog.renderAgent("agent/subagent-base.md", session)
        val context = catalog.renderAgent("agent/subagent-context.md", session)
        val values = mapOf(
            "MINIBOT_SUBAGENT_NAME" to (session.subagentType?.ifBlank { "通用子代理" } ?: "通用子代理"),
            "MINIBOT_WORKSPACE" to (session.workspacePath?.takeIf { it.isNotBlank() } ?: "/workspace"),
            "MINIBOT_ENVIRONMENT" to "云端工作区容器（root，工作区隔离）",
            "MINIBOT_DATE" to LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE),
        )
        return listOf(base.trim(), replace(context, values).trim())
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    }

    private fun planBlock(session: SessionRecord): String {
        val raw = catalog.renderAgent("agent/plan-mode.md", session)
        if (raw.isBlank()) return ""
        val cleaned = raw.lines()
            .filterNot {
                it.startsWith("【Mini-AIBOT 运行模式") ||
                    it.startsWith("[来源：Mini-AIBOT]") ||
                    it.trim() == "<!-- PLAN模式：只读规划下的约束与工作流（随用户消息注入，不进 system） -->"
            }
            .joinToString("\n")
            .trim()
        return "## 当前模式：PLAN\n" + CloudPromptAdapter.adapt(cleaned)
    }

    private fun replace(text: String, values: Map<String, String>): String {
        var out = text
        values.forEach { (key, value) -> out = out.replace("{{$key}}", value) }
        return out
    }

    private fun visionBlock(): String = buildString {
        append("## 图片输入\n")
        append("- 当前模型不支持视觉，系统已把附件图片转成文字。")
        append("\n- 不要安装 tesseract、下载 OCR 模型或修改系统；需要重新识别时调用 viewImage。")
    }

    private fun load(path: String): String =
        CloudPromptService::class.java.classLoader.getResourceAsStream(path)
            ?.bufferedReader()?.use { it.readText() }
            ?: error("Missing prompt resource: $path")
}
