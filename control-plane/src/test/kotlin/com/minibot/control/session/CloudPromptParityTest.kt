package com.minibot.control.session

import com.minibot.control.tool.CloudSkillService
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CloudPromptParityTest {
    @Test
    fun `cloud skill save, rename and delete stay inside container roots`() {
        val root = Files.createTempDirectory("cloud-skill")
        val profile = root.resolve("profile")
        val workspace = root.resolve("workspace")
        val service = CloudSkillService(TestEnvironment(profile, workspace))

        val saved = service.save(
            "p",
            "w",
            com.minibot.control.tool.CloudSkillSave(
                name = "demo",
                description = "演示",
                instructions = "按演示执行。",
                requiredTools = listOf("Bash"),
                scope = "global",
            ),
        )
        assertTrue(Files.isRegularFile(profile.resolve("skills/demo/SKILL.md")))
        assertContains(saved.instructions, "按演示执行")
        assertTrue(service.list("p", "w").any { it.name == "demo" && it.scope == "global" })

        val renamed = service.save(
            "p",
            "w",
            com.minibot.control.tool.CloudSkillSave(
                name = "demo-renamed",
                description = "演示",
                instructions = "按演示执行。",
                scope = "global",
                originalName = "demo",
            ),
        )
        assertContains(renamed.name, "demo-renamed")
        assertTrue(Files.isDirectory(profile.resolve("skills/demo")))
        assertTrue(service.delete("p", "w", "demo-renamed", "global"))
        assertFalse(Files.exists(profile.resolve("skills/demo")))
    }

    @Test
    fun `main prompt reuses local fragments and cloud dynamic context`() {
        val root = Files.createTempDirectory("cloud-prompt")
        val profile = root.resolve("profile")
        val workspace = root.resolve("workspace")
        Files.createDirectories(profile.resolve("skills/demo"))
        Files.writeString(
            profile.resolve("skills/demo/SKILL.md"),
            "---\nname: demo\ndescription: 演示技能\n---\n\n按演示技能执行。",
        )
        Files.createDirectories(workspace.resolve(".minibot/prompts.custom"))
        Files.writeString(workspace.resolve(".minibot/prompts.custom/20-coding-discipline.md"), "自定义编码纪律")
        Files.writeString(workspace.resolve(".minibot/prompts.custom/05-parity.md"), "# 自定义片段\n自定义提示词标记：CUSTOM-PROMPT-OK-20261209")
        Files.writeString(workspace.resolve("AGENTS.md"), "项目规则：先读代码")

        Files.writeString(profile.resolve("skills.json"), "{\n  \"disabled\": [\"demo\"]\n}\n")
        val env = TestEnvironment(profile, workspace)
        val skillService = CloudSkillService(env)
        assertTrue(skillService.list("p", "w").first { it.name == "demo" }.disabled)
        val service = CloudPromptService(CloudPromptCatalog(env), skillService)
        val prompt = service.systemPrompt(session())

        assertContains(prompt, "## 身份")
        assertContains(prompt, "自定义编码纪律")
        assertContains(prompt, "CUSTOM-PROMPT-OK-20261209")
        assertContains(prompt, "项目规则：先读代码")
        assertContains(prompt, "demo: 演示技能")
        assertContains(prompt, "/workspace/demo")
        assertFalse(prompt.contains("Shizuku"))
        assertFalse(prompt.contains("manageMcp"))
        assertFalse(prompt.contains("{{MINIBOT_"))
    }

    @Test
    fun `no builtin marker keeps only custom fragments`() {
        val root = Files.createTempDirectory("cloud-prompt-empty")
        val profile = root.resolve("profile")
        val workspace = root.resolve("workspace")
        Files.createDirectories(workspace.resolve(".minibot/prompts.custom"))
        Files.writeString(workspace.resolve(".minibot/prompts.custom/.no-builtin"), "")
        Files.writeString(workspace.resolve(".minibot/prompts.custom/05-custom.md"), "只有自定义规则")

        val env = TestEnvironment(profile, workspace)
        val prompt = CloudPromptService(CloudPromptCatalog(env), CloudSkillService(env)).systemPrompt(session())

        assertContains(prompt, "只有自定义规则")
        assertFalse(prompt.contains("## 身份"))
    }

    @Test
    fun `subagent prompt uses local baseline and context`() {
        val root = Files.createTempDirectory("cloud-subagent-prompt")
        val env = TestEnvironment(root.resolve("profile"), root.resolve("workspace"))
        val prompt = CloudPromptService(CloudPromptCatalog(env), CloudSkillService(env))
            .systemPrompt(session(subagentDepth = 1, subagentType = "explorer"))

        assertContains(prompt, "# 子代理运行基线")
        assertContains(prompt, "名称：explorer")
        assertTrue(prompt.contains("云端运行边界"))
    }

    private fun session(
        subagentDepth: Int = 0,
        subagentType: String? = null,
    ) = SessionRecord(
        id = "s",
        profileId = "p",
        workspaceId = "w",
        workspacePath = "/workspace/demo",
        title = "t",
        modelBindingId = null,
        lastSeq = 0,
        createdAt = "2026-01-01T00:00:00Z",
        updatedAt = "2026-01-01T00:00:00Z",
        subagentDepth = subagentDepth,
        subagentType = subagentType,
    )

    private class TestEnvironment(
        private val profile: Path,
        private val workspace: Path,
    ) : CloudPromptEnvironment {
        override fun profileHome(session: SessionRecord): Path = profile
        override fun workspaceRoot(session: SessionRecord): Path = workspace
        override fun profileHome(profileId: String): Path = profile
        override fun workspaceRoot(profileId: String, workspaceId: String?): Path = workspace
    }
}
