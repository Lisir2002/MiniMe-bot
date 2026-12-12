package com.minibot.control.subagent

import org.yaml.snakeyaml.Yaml

/**
 * 云端子代理定义，与本地 `~/.minibot/agents/<name>.md` 同一套格式（YAML frontmatter + 正文提示词），
 * 因此用户写在项目 `.minibot/agents/` 里的定义可以在两端通用，不必各维护一份。
 *
 * 与本地实现的差别只在取值集合：云端没有 Android 宿主工具（Shizuku、MCP 管理、目标循环），
 * 模式只有 BUILD / PLAN，所以 `auto` 按 BUILD 处理。
 */
data class CloudAgentDefinition(
    /** `task(agent="<name>")` 使用的唯一标识。 */
    val name: String,
    /** 何时该派这个子代理，随清单注入主代理提示词。 */
    val description: String,
    /** 定义里写死的模型名；命中 profile 的模型绑定即用它，否则继承父会话。 */
    val model: String? = null,
    /** 定义自带的运行模式，只能比父会话更严，不能放大。 */
    val mode: CloudAgentMode? = null,
    /** 工具白名单，空表示不限制；支持 `mcp__server__*` 形式的后缀通配。 */
    val allowedTools: List<String> = emptyList(),
    /** 工具黑名单，先于白名单生效。 */
    val disallowedTools: List<String> = emptyList(),
    /** 要注入的提示词片段。 */
    val inject: Set<CloudInjectPart> = DEFAULT_INJECT,
    /** agent 自身的系统提示词正文。 */
    val prompt: String,
    /** `global` 或 `project`，用于设置页标注与同名覆盖。 */
    val scope: String = SCOPE_GLOBAL,
    val filePath: String? = null,
) {
    /** 黑名单优先，再与白名单取交集；`task` 永远不允许（子代理不能嵌套派发）。 */
    fun allowsTool(toolName: String): Boolean =
        !isDenied(toolName) && (allowedTools.isEmpty() || allowedTools.any { matches(it, toolName) })

    /**
     * 按定义裁剪工具名集合。`messageParent` 默认保留（除非被黑名单显式禁用）：
     * 子代理基线提示词指导它受阻时用该工具协调，白名单漏列会让提示词教模型调用不存在的工具。
     */
    fun filterTools(all: List<String>): List<String> =
        all.filter { allowsTool(it) || (it == PARENT_MESSAGE_TOOL && !isDenied(it)) }
            .filterNot { it == NESTED_TOOL }

    /** 与父会话模式取更严的一方；定义没写模式时继承父会话。 */
    fun effectiveMode(parentMode: String?): String {
        val parent = CloudAgentMode.fromToken(parentMode) ?: CloudAgentMode.BUILD
        val own = mode ?: return parent.name
        return if (own == CloudAgentMode.PLAN || parent == CloudAgentMode.PLAN) {
            CloudAgentMode.PLAN.name
        } else {
            CloudAgentMode.BUILD.name
        }
    }

    /** 派发前给主代理看的能力摘要，判定与 [filterTools] 同源。 */
    fun capabilitySummary(parentMode: String? = null): String {
        val planReadOnly = effectiveMode(parentMode) == CloudAgentMode.PLAN.name
        fun flag(group: Set<String>, blockedByMode: Boolean = false): String = when {
            blockedByMode && planReadOnly -> "否（PLAN 只读）"
            group.any { allowsTool(it) } -> "是"
            else -> "否"
        }
        return "文件读取 ${flag(READ_TOOLS)} · 文件修改 ${flag(WRITE_TOOLS, blockedByMode = true)}" +
            " · 执行命令 ${flag(EXEC_TOOLS, blockedByMode = true)}"
    }

    private fun isDenied(toolName: String): Boolean = disallowedTools.any { matches(it, toolName) }

    private fun matches(pattern: String, toolName: String): Boolean {
        val p = pattern.trim()
        if (p.isEmpty()) return false
        if (p.endsWith("*")) return toolName.startsWith(p.dropLast(1), ignoreCase = true)
        return toolName.equals(p, ignoreCase = true)
    }

    /** 清单里给主代理看的一行：名字、适用场景、能力摘要。 */
    fun summaryLine(parentMode: String? = null): String {
        val desc = description.ifBlank { "（无描述）" }
        return "- $name：$desc（${capabilitySummary(parentMode)}）"
    }

    companion object {
        const val SCOPE_GLOBAL = "global"
        const val SCOPE_PROJECT = "project"

        val DEFAULT_INJECT: Set<CloudInjectPart> = setOf(
            CloudInjectPart.BASE,
            CloudInjectPart.SKILLS,
            CloudInjectPart.MEMORY,
            CloudInjectPart.PROJECT_RULES,
        )

        const val NESTED_TOOL = "task"
        const val PARENT_MESSAGE_TOOL = "messageParent"

        private val READ_TOOLS = setOf("readFile", "list", "search", "viewImage")
        private val WRITE_TOOLS = setOf("writeFile", "appendFile", "editFile", "generateImage", "browser")
        private val EXEC_TOOLS = setOf("Bash", "terminal")
    }
}

/** 云端会话模式；`auto` 在云端没有对应语义，按 BUILD 处理。 */
enum class CloudAgentMode {
    BUILD,
    PLAN;

    companion object {
        fun fromToken(raw: String?): CloudAgentMode? = when (raw?.trim()?.lowercase()?.replace("-", "")?.replace("_", "")) {
            "build", "auto" -> BUILD
            "plan" -> PLAN
            else -> null
        }
    }
}

/** 子代理提示词的可注入片段，取值与本地 `InjectPart` 对齐（`mainRules` 云端等价于主提示词骨架）。 */
enum class CloudInjectPart(val token: String) {
    BASE("base"),
    MAIN_RULES("mainRules"),
    SKILLS("skills"),
    MEMORY("memory"),
    PROJECT_RULES("projectRules");

    companion object {
        fun fromToken(token: String): CloudInjectPart? =
            when (token.trim().lowercase().replace("-", "").replace("_", "")) {
                "base" -> BASE
                "mainrules" -> MAIN_RULES
                "skills", "skill" -> SKILLS
                "memory", "memories" -> MEMORY
                "projectrules", "projectrule" -> PROJECT_RULES
                else -> null
            }
    }
}

/**
 * 解析定义文件。frontmatter 不是键值表或正文为空时返回 null（该文件跳过，不影响同目录其它定义）。
 */
object CloudAgentDefinitionParser {
    private const val MAX_DESC_CHARS = 500
    private val yaml = Yaml()

    fun parseText(text: String, fallbackName: String, scope: String, filePath: String? = null): CloudAgentDefinition? {
        val normalized = text.replace("\r\n", "\n")
        val (frontmatter, body) = splitFrontmatter(normalized) ?: return null
        val prompt = body.trim()
        if (prompt.isEmpty()) return null
        val name = frontmatter["name"]?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: fallbackName
        return CloudAgentDefinition(
            name = name,
            description = (frontmatter["description"]?.toString() ?: "").take(MAX_DESC_CHARS),
            model = frontmatter["model"]?.toString()?.trim()?.takeIf { it.isNotBlank() },
            mode = CloudAgentMode.fromToken(frontmatter["mode"]?.toString()),
            allowedTools = stringList(frontmatter["tools"]),
            disallowedTools = stringList(frontmatter["disallowedTools"]),
            inject = parseInject(frontmatter["inject"]),
            prompt = prompt,
            scope = scope,
            filePath = filePath,
        )
    }

    private fun stringList(raw: Any?): List<String> = when (raw) {
        null -> emptyList()
        is List<*> -> raw.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
        is String -> raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        else -> emptyList()
    }

    private fun parseInject(raw: Any?): Set<CloudInjectPart> {
        val tokens = stringList(raw)
        if (tokens.isEmpty()) return CloudAgentDefinition.DEFAULT_INJECT
        if (tokens.size == 1 && tokens.first().equals("none", ignoreCase = true)) return emptySet()
        val parsed = tokens.mapNotNull { CloudInjectPart.fromToken(it) }.toSet()
        return parsed.ifEmpty { CloudAgentDefinition.DEFAULT_INJECT }
    }

    /** 拆 frontmatter 与正文；没有 frontmatter 时正文就是提示词。YAML 语法错误按空配置处理。 */
    private fun splitFrontmatter(text: String): Pair<Map<String, Any>, String>? {
        if (!text.startsWith("---\n")) return emptyMap<String, Any>() to text
        val end = text.indexOf("\n---", startIndex = 3)
        if (end < 0) return emptyMap<String, Any>() to text
        val header = text.substring(4, end)
        val body = text.substring(minOf(text.length, end + 4)).removePrefix("\n")
        val parsed = runCatching {
            @Suppress("UNCHECKED_CAST")
            (yaml.load<Any?>(header) as? Map<String, Any>) ?: emptyMap()
        }.getOrDefault(emptyMap())
        return parsed to body
    }
}
