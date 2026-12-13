package com.minibot.control.permission

import com.minibot.control.container.VolumeManager
import com.minibot.control.container.WorkspaceService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import javax.sql.DataSource

/**
 * 规则解析与判定优先级。
 *
 * 判定逻辑(local/cloud 共用同一套语义)：DENY > 显式 ASK > 内置只读白名单 > 已记忆 ALLOW > 询问。
 */
class ToolPermissionRulesTest {

    private val evaluator = ToolPermissionEvaluator(store())

    @Test
    fun `compact rule round trips through file format`() {
        val rules = listOf(
            CloudRule("Bash", "git pull"),
            CloudRule("writeFile", CloudRule.WHOLE_TOOL),
            CloudRule("Bash", "git push", RuleDecision.DENY),
        )
        val file = PermissionFile.of(rules)
        assertEquals(listOf("Bash(git pull)", "writeFile"), file.permissions.allow)
        assertEquals(listOf("Bash(git push)"), file.permissions.deny)
        assertEquals(
            setOf("Bash(git pull)", "writeFile", "Bash(git push)"),
            file.toRules().map { it.compact }.toSet(),
        )
    }

    @Test
    fun `local file with only allow and deny still parses`() {
        val json = """{"permissions":{"allow":["Bash(git pull)"],"deny":["Bash(rm -rf /)"]}}"""
        val file = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            .decodeFromString<PermissionFile>(json)
        assertTrue(file.permissions.ask.isEmpty())
        assertEquals(2, file.toRules().size)
    }

    @Test
    fun `malformed rule is ignored instead of throwing`() {
        assertNull(CloudRule.parse("", RuleDecision.ALLOW))
        assertNull(CloudRule.parse("Bash(git pull", RuleDecision.ALLOW))
        assertNull(CloudRule.parse("Bash()", RuleDecision.ALLOW))
        assertEquals(CloudRule("writeFile", "*"), CloudRule.parse("writeFile", RuleDecision.ALLOW))
    }

    @Test
    fun `unknown command asks and offers subcommand prefix`() {
        val decision = evaluator.decide("Bash", "git pull --rebase", isShell = true, rules = emptyList())
        assertEquals(ToolPermissionEvaluator.Verdict.ASK, decision.verdict)
        assertEquals(listOf("git pull"), decision.rememberablePatterns)
    }

    @Test
    fun `remembered prefix allows only the same subcommand`() {
        val rules = listOf(ScopedRule(RuleScope.WORKSPACE, CloudRule("Bash", "git pull")))
        assertEquals(
            ToolPermissionEvaluator.Verdict.ALLOW,
            evaluator.decide("Bash", "git pull origin main", isShell = true, rules = rules).verdict,
        )
        assertEquals(
            ToolPermissionEvaluator.Verdict.ASK,
            evaluator.decide("Bash", "git push origin main", isShell = true, rules = rules).verdict,
        )
    }

    @Test
    fun `deny beats allow and builtin whitelist`() {
        val rules = listOf(
            ScopedRule(RuleScope.GLOBAL, CloudRule("Bash", "git push", RuleDecision.DENY)),
            ScopedRule(RuleScope.GLOBAL, CloudRule("Bash", "git", RuleDecision.ALLOW)),
        )
        val decision = evaluator.decide("Bash", "git push --force", isShell = true, rules = rules)
        assertEquals(ToolPermissionEvaluator.Verdict.DENY, decision.verdict)
    }

    @Test
    fun `read only command is allowed without any rule`() {
        val decision = evaluator.decide("Bash", "ls -la /workspace", isShell = true, rules = emptyList())
        assertEquals(ToolPermissionEvaluator.Verdict.ALLOW, decision.verdict)
    }

    @Test
    fun `unanalyzable command can only be approved once`() {
        val decision = evaluator.decide("Bash", "ls \$(whoami)", isShell = true, rules = emptyList())
        assertEquals(ToolPermissionEvaluator.Verdict.ASK, decision.verdict)
        assertTrue(decision.rememberablePatterns.isEmpty())
        assertTrue(decision.rememberDisabledReason.orEmpty().isNotBlank())
    }

    @Test
    fun `every segment must be covered by a rule`() {
        val rules = listOf(ScopedRule(RuleScope.WORKSPACE, CloudRule("Bash", "git pull")))
        val decision = evaluator.decide("Bash", "git pull && rm -rf build", isShell = true, rules = rules)
        assertEquals(ToolPermissionEvaluator.Verdict.ASK, decision.verdict)
    }

    @Test
    fun `write tool remembers whole tool`() {
        val ask = evaluator.decide("writeFile", "writeFile /workspace/a.md", isShell = false, rules = emptyList())
        assertEquals(listOf("*"), ask.rememberablePatterns)

        val allowed = evaluator.decide(
            "writeFile",
            "writeFile /workspace/a.md",
            isShell = false,
            rules = listOf(ScopedRule(RuleScope.WORKSPACE, CloudRule("writeFile", "*"))),
        )
        assertEquals(ToolPermissionEvaluator.Verdict.ALLOW, allowed.verdict)
    }

    @Test
    fun `explicit ask rule forces confirmation even with wider allow`() {
        val rules = listOf(
            ScopedRule(RuleScope.WORKSPACE, CloudRule("Bash", "git", RuleDecision.ALLOW)),
            ScopedRule(RuleScope.WORKSPACE, CloudRule("Bash", "git push", RuleDecision.ASK)),
        )
        val decision = evaluator.decide("Bash", "git push origin main", isShell = true, rules = rules)
        assertEquals(ToolPermissionEvaluator.Verdict.ASK, decision.verdict)
        assertFalse(decision.rememberablePatterns.isNotEmpty())
    }

    private fun store() = PermissionRuleStore(
        Files.createTempDirectory("minibot-permission-test"),
        WorkspaceService(NoopDataSource, VolumeManager(Files.createTempDirectory("minibot-vol-test"))),
    )
}

/** 判定层不碰数据库，这里只满足构造参数。 */
private object NoopDataSource : DataSource {
    override fun getConnection(): java.sql.Connection = throw UnsupportedOperationException("not used")
    override fun getConnection(username: String?, password: String?): java.sql.Connection = getConnection()
    override fun getLogWriter(): java.io.PrintWriter? = null
    override fun setLogWriter(out: java.io.PrintWriter?) = Unit
    override fun setLoginTimeout(seconds: Int) = Unit
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): java.util.logging.Logger = java.util.logging.Logger.getGlobal()
    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw UnsupportedOperationException("not used")
    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}
