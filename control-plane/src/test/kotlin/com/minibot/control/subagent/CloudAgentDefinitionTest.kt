package com.minibot.control.subagent

import com.minibot.control.session.CloudPromptEnvironment
import com.minibot.control.session.SessionRecord
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudAgentDefinitionTest {

    private fun definition(
        name: String = "reviewer",
        tools: List<String> = emptyList(),
        disallowed: List<String> = emptyList(),
        mode: CloudAgentMode? = null,
        inject: Set<CloudInjectPart> = CloudAgentDefinition.DEFAULT_INJECT,
    ) = CloudAgentDefinition(
        name = name,
        description = "只做代码审查",
        mode = mode,
        allowedTools = tools,
        disallowedTools = disallowed,
        inject = inject,
        prompt = "你是代码审查员，只读不改。",
    )

    @Test
    fun `frontmatter parses tools mode and inject`() {
        val text = """
            ---
            name: reviewer
            description: 只读审查
            model: claude-sonnet
            mode: plan
            tools:
              - readFile
              - search
            disallowedTools: writeFile, editFile
            inject: [base, skills]
            ---
            你是代码审查员。
        """.trimIndent()

        val parsed = CloudAgentDefinitionParser.parseText(text, "fallback", CloudAgentDefinition.SCOPE_PROJECT)!!
        assertEquals("reviewer", parsed.name)
        assertEquals("claude-sonnet", parsed.model)
        assertEquals(CloudAgentMode.PLAN, parsed.mode)
        assertEquals(listOf("readFile", "search"), parsed.allowedTools)
        assertEquals(listOf("writeFile", "editFile"), parsed.disallowedTools)
        assertEquals(setOf(CloudInjectPart.BASE, CloudInjectPart.SKILLS), parsed.inject)
        assertTrue(parsed.prompt.startsWith("你是代码审查员"))
    }

    @Test
    fun `empty body means invalid definition`() {
        assertNull(CloudAgentDefinitionParser.parseText("---\nname: x\n---\n", "x", "global"))
    }

    @Test
    fun `inject none disables every block`() {
        val parsed = CloudAgentDefinitionParser.parseText(
            "---\ninject: none\n---\n正文",
            "plain",
            CloudAgentDefinition.SCOPE_GLOBAL,
        )!!
        assertTrue(parsed.inject.isEmpty())
    }

    @Test
    fun `whitelist keeps messageParent but drops nested task`() {
        val all = listOf("readFile", "writeFile", "Bash", "messageParent", "task", "todo")
        assertEquals(
            listOf("readFile", "messageParent"),
            definition(tools = listOf("readFile")).filterTools(all),
        )
    }

    @Test
    fun `blacklist wins over whitelist and supports wildcard`() {
        val all = listOf("readFile", "writeFile", "mcp__git__status", "mcp__git__push")
        val filtered = definition(
            tools = listOf("readFile", "writeFile", "mcp__git__*"),
            disallowed = listOf("writeFile", "mcp__git__*"),
        ).filterTools(all)
        assertEquals(listOf("readFile"), filtered)
    }

    @Test
    fun `plan mode demotes capabilities to read only`() {
        val summary = definition(tools = listOf("readFile", "writeFile", "Bash")).capabilitySummary("PLAN")
        assertTrue(summary.contains("文件读取 是"))
        assertTrue(summary.contains("文件修改 否（PLAN 只读）"))
        assertTrue(summary.contains("执行命令 否（PLAN 只读）"))
    }

    @Test
    fun `definition mode can only narrow parent mode`() {
        assertEquals("PLAN", definition(mode = CloudAgentMode.PLAN).effectiveMode("BUILD"))
        // 定义想放宽成 BUILD 也无效：父会话在 PLAN 时子代理必须只读。
        assertEquals("PLAN", definition(mode = CloudAgentMode.BUILD).effectiveMode("PLAN"))
        assertEquals("BUILD", definition().effectiveMode("BUILD"))
    }

    @Test
    fun `registry merges scopes and honours disabled list`() {
        val root = Files.createTempDirectory("agents-test")
        val profile = root.resolve("profile")
        val workspace = root.resolve("workspace")
        Files.createDirectories(profile.resolve(".minibot/agents"))
        Files.createDirectories(workspace.resolve(".minibot/agents"))
        Files.writeString(
            profile.resolve(".minibot/agents/global-reviewer.md"),
            "---\ndescription: 全局审查\n---\n全局提示词",
        )
        Files.writeString(
            workspace.resolve(".minibot/agents/project-reviewer.md"),
            "---\ndescription: 项目审查\n---\n项目提示词",
        )
        Files.writeString(
            workspace.resolve(".minibot/agents/disabled-one.md"),
            "---\ndescription: 已停用\n---\n不该出现",
        )
        Files.writeString(workspace.resolve(".minibot/agents.json"), """{"disabled":["disabled-one"]}""")

        val service = CloudAgentDefinitionService(
            object : CloudPromptEnvironment {
                override fun profileHome(session: SessionRecord): Path = profile
                override fun workspaceRoot(session: SessionRecord): Path = workspace
                override fun profileHome(profileId: String): Path = profile
                override fun workspaceRoot(profileId: String, workspaceId: String?): Path = workspace
            },
            cacheTtlMs = 0,
        )

        val names = service.list("profile-1", "workspace-1").map { it.name }
        assertEquals(listOf("global-reviewer", "project-reviewer"), names)
        assertEquals("项目审查", service.find("profile-1", "workspace-1", "PROJECT-REVIEWER")!!.description)
        assertNull(service.find("profile-1", "workspace-1", "disabled-one"))
        assertNull(service.find("profile-1", "workspace-1", "不存在的代理"))
    }

    @Test
    fun `catalog block lists agents with capability summary`() {
        val root = Files.createTempDirectory("agents-catalog")
        Files.createDirectories(root.resolve(".minibot/agents"))
        Files.writeString(
            root.resolve(".minibot/agents/explorer.md"),
            "---\ndescription: 只读探索\ntools: [readFile, search]\n---\n你是探索代理",
        )
        val service = CloudAgentDefinitionService(
            object : CloudPromptEnvironment {
                override fun profileHome(session: SessionRecord): Path = root
                override fun workspaceRoot(session: SessionRecord): Path = root
                override fun profileHome(profileId: String): Path = root
                override fun workspaceRoot(profileId: String, workspaceId: String?): Path = root
            },
            cacheTtlMs = 0,
        )

        val block = service.catalogBlock("profile-1", null, "PLAN")
        assertTrue(block.contains("explorer"))
        assertTrue(block.contains("只读探索"))
        assertTrue(block.contains("文件修改 否"))
    }
}
