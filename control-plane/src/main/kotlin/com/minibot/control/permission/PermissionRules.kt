package com.minibot.control.permission

import kotlinx.serialization.Serializable

/**
 * 授权规则的作用域。
 *
 * 与本地一致：项目级写在**工作区内的 `.minibot/permissions.json`**（模型可见、可改，可随仓库共享），
 * 全局级写在 **profile 家目录的 `.minibot/permissions.json`**——工作区容器不挂载家目录，
 * 所以容器内的模型既看不到也改不了，正好对应本地「全局规则存在 App 私有目录」的那层保护。
 */
enum class RuleScope { WORKSPACE, GLOBAL }

/** 规则的判定方向；三档顺序与本地一致：deny 优先于一切。 */
enum class RuleDecision { ALLOW, DENY, ASK }

/**
 * 一条授权规则，序列化格式与本地 `permissions.json` 完全一致（`Tool` 或 `Tool(pattern)`）。
 *
 * @param tool 工具名，云端用对模型暴露的名字（`Bash`、`writeFile`、`editFile`）。
 * @param pattern 命令前缀（`git pull`、`pytest`），或整工具 [WHOLE_TOOL]。
 */
@Serializable
data class CloudRule(
    val tool: String,
    val pattern: String,
    val decision: RuleDecision = RuleDecision.ALLOW,
) {
    val compact: String
        get() = if (pattern == WHOLE_TOOL) tool else "$tool($pattern)"

    companion object {
        /** 整工具匹配：非命令类工具用这个模式表示「整个工具都放行」。 */
        const val WHOLE_TOOL = "*"

        /** 解析 `Bash(git pull)` / `writeFile`；空串或括号不闭合返回 null。 */
        fun parse(compact: String, decision: RuleDecision): CloudRule? {
            val text = compact.trim()
            if (text.isEmpty()) return null
            val open = text.indexOf('(')
            if (open < 0) return if (text.contains(')')) null else CloudRule(text, WHOLE_TOOL, decision)
            if (!text.endsWith(")")) return null
            val tool = text.substring(0, open).trim()
            val pattern = text.substring(open + 1, text.length - 1).trim()
            if (tool.isEmpty() || pattern.isEmpty()) return null
            return CloudRule(tool, pattern, decision)
        }
    }
}

/** 带作用域的规则，供管理界面标明来源。 */
data class ScopedRule(val scope: RuleScope, val rule: CloudRule)

/**
 * `permissions.json` 的文件结构。`allow` / `deny` 与本地同名同义，
 * `ask` 是云端的扩展档位：命中即强制询问，用于「整体放行 git，但 push 必须问我」。
 */
@Serializable
data class PermissionFile(
    val permissions: Section = Section(),
) {
    @Serializable
    data class Section(
        val allow: List<String> = emptyList(),
        val deny: List<String> = emptyList(),
        val ask: List<String> = emptyList(),
    )

    fun toRules(): List<CloudRule> =
        permissions.allow.mapNotNull { CloudRule.parse(it, RuleDecision.ALLOW) } +
            permissions.deny.mapNotNull { CloudRule.parse(it, RuleDecision.DENY) } +
            permissions.ask.mapNotNull { CloudRule.parse(it, RuleDecision.ASK) }

    companion object {
        val EMPTY = PermissionFile()

        fun of(rules: Collection<CloudRule>): PermissionFile {
            val (allow, rest) = rules.partition { it.decision == RuleDecision.ALLOW }
            val (deny, ask) = rest.partition { it.decision == RuleDecision.DENY }
            return PermissionFile(
                Section(
                    allow = allow.map { it.compact }.distinct().sorted(),
                    deny = deny.map { it.compact }.distinct().sorted(),
                    ask = ask.map { it.compact }.distinct().sorted(),
                ),
            )
        }
    }
}
