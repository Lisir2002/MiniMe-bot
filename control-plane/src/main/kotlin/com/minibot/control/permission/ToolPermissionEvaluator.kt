package com.minibot.control.permission

import com.minibot.kernel.permission.BuiltInSafeCommands
import com.minibot.kernel.permission.ShellCommandParser
import org.slf4j.LoggerFactory

/**
 * 工具授权的判定，语义与本地 [ToolPermissionPolicyEngine] 保持一致：
 *
 * 1) 任一 DENY 规则命中 → 拒绝（DENY 压过内置白名单和一切 ALLOW）；
 * 2) 显式 ASK 规则命中 → 必须询问，且不可记忆（用于「整体放行 git，但 push 必须问我」）；
 * 3) 命令无法静态判定（命令替换、子 shell、绝对路径重定向等）→ 询问且不可记忆，避免绕过；
 * 4) 每一段都命中内置只读白名单 → 自动放行；
 * 5) 每一段都命中已记忆的 ALLOW 规则 → 自动放行；
 * 6) 其余 → 询问，并把「程序名 + 子命令」作为可记忆的前缀交给弹窗。
 *
 * 规则不是安全边界（前缀匹配可以被 `git -C . push` 之类绕过），
 * 真正的边界是容器没有宿主写权限、出网受限。这里只负责减少重复询问。
 */
class ToolPermissionEvaluator(private val store: PermissionRuleStore) {
    private val logger = LoggerFactory.getLogger(ToolPermissionEvaluator::class.java)

    enum class Verdict { ALLOW, DENY, ASK }

    data class Decision(
        val verdict: Verdict,
        val reason: String? = null,
        /** 「始终允许」会写入的规则；空表示只能单次放行。 */
        val rememberablePatterns: List<String> = emptyList(),
        val rememberDisabledReason: String? = null,
    ) {
        companion object {
            val NONE = Decision(Verdict.ASK, rememberDisabledReason = "该调用只能单次放行")
        }
    }

    fun evaluate(
        profileId: String,
        workspaceId: String?,
        tool: String,
        command: String,
        isShell: Boolean,
    ): Decision = decide(tool, command, isShell, store.loadAll(profileId, workspaceId))

    /**
     * 纯判定：只吃规则列表，不碰磁盘。
     * 单独拆出来是为了能直接对规则优先级写单测，不必为了测判定去搭一套工作区目录。
     */
    fun decide(tool: String, command: String, isShell: Boolean, rules: List<ScopedRule>): Decision {
        val forTool = rules.filter { it.rule.tool.equals(tool, ignoreCase = true) }
        return if (isShell) evaluateShell(tool, command, forTool) else evaluateWholeTool(forTool)
    }

    private fun evaluateShell(tool: String, command: String, rules: List<ScopedRule>): Decision {
        val analysis = ShellCommandParser.analyze(command)
        if (analysis.segments.isEmpty()) {
            return Decision(Verdict.ASK, rememberDisabledReason = "空命令，无法判断意图")
        }

        // 1) DENY 优先：任一段命中即拒绝，且不受可分析性影响。
        rules.firstOrNull { it.rule.decision == RuleDecision.DENY && hits(it.rule, analysis.segments) }?.let {
            return Decision(Verdict.DENY, reason = "命中项目授权规则 ${it.rule.compact}，已拒绝执行")
        }

        // 2) 显式 ASK：即使有更宽的 ALLOW 规则也要先问。
        rules.firstOrNull { it.rule.decision == RuleDecision.ASK && hits(it.rule, analysis.segments) }?.let {
            return Decision(
                Verdict.ASK,
                rememberDisabledReason = "该命令被 ${it.rule.compact} 要求逐次确认",
            )
        }

        // 3) 无法静态判定的命令只能单次放行，否则一次授权就可能把 `$(...)` 里的任意命令放过去。
        if (!analysis.analyzable) {
            return Decision(
                Verdict.ASK,
                rememberDisabledReason = "命令含" + analysis.blockers.joinToString("、").ifEmpty { "无法静态判定的构造" } +
                    "，只能单次放行",
            )
        }

        // 4) 内置只读白名单：所有段都只读才算安全。
        if (analysis.segments.all { BuiltInSafeCommands.isSafe(it) }) {
            return Decision(Verdict.ALLOW, reason = "内置只读命令")
        }

        // 5) 已记忆的规则：所有段都命中才算放行，避免 `git pull && rm -rf x` 被一条规则带走。
        val allows = rules.filter { it.rule.decision == RuleDecision.ALLOW }
        if (allows.isNotEmpty() && analysis.segments.all { seg -> allows.any { ShellCommandParser.matches(it.rule.pattern, seg) } }) {
            return Decision(Verdict.ALLOW, reason = "命中已授权规则")
        }

        // 6) 询问：可记忆的是每段的「程序名 + 子命令」，与本地一致。
        val patterns = analysis.segments.mapNotNull { ShellCommandParser.rememberablePrefix(it) }
            .distinct()
        return if (patterns.isEmpty()) {
            Decision(Verdict.ASK, rememberDisabledReason = "无法从命令里提取可复用的前缀")
        } else {
            Decision(Verdict.ASK, rememberablePatterns = patterns)
        }
    }

    private fun evaluateWholeTool(rules: List<ScopedRule>): Decision {
        rules.firstOrNull { it.rule.decision == RuleDecision.DENY && it.rule.pattern == CloudRule.WHOLE_TOOL }?.let {
            return Decision(Verdict.DENY, reason = "命中项目授权规则 ${it.rule.compact}，已拒绝执行")
        }
        rules.firstOrNull { it.rule.pattern == CloudRule.WHOLE_TOOL && it.rule.decision == RuleDecision.ASK }?.let {
            return Decision(Verdict.ASK, rememberDisabledReason = "该工具被 ${it.rule.compact} 要求逐次确认")
        }
        if (rules.any { it.rule.pattern == CloudRule.WHOLE_TOOL && it.rule.decision == RuleDecision.ALLOW }) {
            return Decision(Verdict.ALLOW, reason = "命中已授权规则")
        }
        return Decision(Verdict.ASK, rememberablePatterns = listOf(CloudRule.WHOLE_TOOL))
    }

    /** 单条规则是否命中命令的任意一段。 */
    private fun hits(rule: CloudRule, segments: List<List<String>>): Boolean =
        if (rule.pattern == CloudRule.WHOLE_TOOL) {
            true
        } else {
            segments.any { ShellCommandParser.matches(rule.pattern, it) }
        }

    /** 供审批回调使用：把用户选择的模式落成规则。 */
    fun rememberableRules(tool: String, patterns: List<String>, decision: RuleDecision = RuleDecision.ALLOW): List<CloudRule> =
        patterns.filter { it.isNotBlank() }
            .map { CloudRule(tool, it, decision) }
            .distinctBy { it.compact }
            .onEach { logger.info("记忆工具授权: tool={} pattern={}", it.tool, it.pattern) }
}
