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
    /** 子代理定义目录：主会话据此渲染可派发清单，子会话据此换成定义自带的提示词。 */
    private val agents: com.minibot.control.subagent.CloudAgentDefinitionService? = null,
) {
    private val mainPreamble: String by lazy { load("prompts/cloud-main.md") }
    private fun cloudOnlyNote(workspace: String) = """
        ## 云端运行边界
        - 你运行在云端工作区容器，当前项目根为 `$workspace`；不要假设能访问用户手机本地文件或宿主 Android 系统。
        - 云端不提供 Android 宿主工具、目标循环和 MCP 连接管理；涉及这些能力的本地说明不适用于当前环境。
        - 云端容器以 root 身份运行，删除、覆盖、系统包安装等操作仍按谨慎执行规则处理，不能因为工具自动批准就跳过确认。
    """.trimIndent()

    fun systemPrompt(session: SessionRecord, vision: Boolean = true): String {
        val base = if (session.subagentDepth > 0) subagentPrompt(session) else mainPrompt(session)
        val adapted = CloudPromptAdapter.adapt(base)
        val modeBlock = if (session.mode == "PLAN") planBlock(session) else ""
        val workspace = session.workspacePath?.takeIf { it.isNotBlank() } ?: "/workspace"
        return buildString {
            append(adapted.trim())
            append("\n\n").append(cloudOnlyNote(workspace))
            catalog.directoryPolicy(session).takeIf { it.isNotBlank() }?.let {
                append("\n\n").append(it.trim())
            }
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
            "MINIBOT_SUBAGENTS" to subagentCatalog(session),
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

    /**
     * 子代理的系统提示词。带自定义定义时以定义正文为主体，按 `inject` 决定是否注入技能、记忆与项目规则，
     * 与本地“定义即人格”的语义一致；没有定义时退回通用子代理基线。
     */
    private fun subagentPrompt(session: SessionRecord): String {
        val definition = agents?.definitionOf(session)
        val inject = definition?.inject ?: com.minibot.control.subagent.CloudAgentDefinition.DEFAULT_INJECT
        val context = catalog.renderAgent("agent/subagent-context.md", session)
        val values = mapOf(
            "MINIBOT_SUBAGENT_NAME" to (definition?.name?.takeIf { it.isNotBlank() }
                ?: session.subagentType?.ifBlank { "通用子代理" } ?: "通用子代理"),
            "MINIBOT_WORKSPACE" to (session.workspacePath?.takeIf { it.isNotBlank() } ?: "/workspace"),
            "MINIBOT_ENVIRONMENT" to "云端工作区容器（root，工作区隔离）",
            "MINIBOT_DATE" to LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE),
        )
        val base = if (com.minibot.control.subagent.CloudInjectPart.BASE in inject) {
            catalog.renderAgent("agent/subagent-base.md", session)
        } else {
            ""
        }
        val role = definition?.prompt?.trim().orEmpty()
        val extra = buildList {
            if (com.minibot.control.subagent.CloudInjectPart.MAIN_RULES in inject) {
                // 需要与主代理完全一致的规则时，把主提示词骨架（含清单与规则）也带上。
                add(catalog.renderMain(session))
            }
            if (com.minibot.control.subagent.CloudInjectPart.SKILLS in inject) {
                val block = skills?.systemBlock(session).orEmpty()
                if (block.isNotBlank()) add("## 可用技能\n" + block)
            }
            if (com.minibot.control.subagent.CloudInjectPart.MEMORY in inject) {
                val memory = memories?.systemBlocks(session)
                if (memory != null) {
                    memory.global?.takeIf { it.isNotBlank() }?.let { add("## 全局记忆\n" + it) }
                    memory.project?.takeIf { it.isNotBlank() }?.let { add("## 项目记忆\n" + it) }
                }
            }
            if (com.minibot.control.subagent.CloudInjectPart.PROJECT_RULES in inject) {
                val rules = catalog.rules(session)
                rules.first?.takeIf { it.isNotBlank() }?.let { add("## 全局规则\n" + it) }
                rules.second?.takeIf { it.isNotBlank() }?.let { add("## 项目规则\n" + it) }
            }
        }
        return (listOf(base.trim(), role, replace(context, values).trim()) + extra)
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
    }

    /** 主代理看到的可派发子代理清单：名字、适用场景、能力摘要（PLAN 下按只读渲染）。 */
    private fun subagentCatalog(session: SessionRecord): String = runCatching {
        agents?.catalogBlock(session.profileId, session.workspaceId, session.mode)
    }.getOrNull()
        ?: "- 通用子代理：由 `task` 派发，拥有独立上下文和云端完整工具集；简单或紧密耦合的任务自行完成。"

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
