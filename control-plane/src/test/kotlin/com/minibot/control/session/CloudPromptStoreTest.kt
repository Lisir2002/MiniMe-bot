package com.minibot.control.session

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 云端提示词设置接口的行为约定：
 * 内置片段一定能列出来（含云端专属的目录规范），项目覆盖写进工作区，
 * 删除覆盖后回落到内置——否则设置页会显示一个改了却不生效的条目。
 */
class CloudPromptStoreTest {

    private val root: Path = Files.createTempDirectory("cloud-prompts")
    private val profileHome: Path = root.resolve("profile")
    private val workspace: Path = root.resolve("workspace")

    private val environment = object : CloudPromptEnvironment {
        override fun profileHome(session: SessionRecord): Path? = profileHome
        override fun workspaceRoot(session: SessionRecord): Path? = workspace
        override fun profileHome(profileId: String): Path? = profileHome
        override fun workspaceRoot(profileId: String, workspaceId: String?): Path? = workspace
    }

    private val store = CloudPromptStore(environment)

    @Test
    fun builtinsAreListedIncludingCloudOnlyFragment() {
        val list = store.list("p1", "w1")
        assertEquals(false, list.builtinDisabled)
        val numbers = list.fragments.map { it.number }
        assertTrue(numbers.containsAll(listOf(0, 10, 50, 60, 99)), "内置片段缺失: $numbers")
        val directoryPolicy = list.fragments.firstOrNull { it.number == 65 }
            ?: error("缺少 65: " + list.fragments.map { it.number to it.scope })
        assertEquals("builtin", directoryPolicy.scope)
        assertEquals(false, directoryPolicy.editable)
        assertTrue(directoryPolicy.content.isNotBlank())
    }

    @Test
    fun projectOverrideIsVisibleAndFallsBackAfterDelete() {
        val saved = store.save(
            profileId = "p1",
            workspaceId = "w1",
            number = 65,
            title = "目录权限",
            content = "<!-- 自定义目录规范 -->\n所有文件放 /workspace/work",
            scopeValue = "project",
        )
        assertEquals("project", saved.scope)

        val overridden = store.list("p1", "w1").fragments.first { it.number == 65 }
        assertEquals("project", overridden.scope)
        assertTrue(overridden.content.contains("/workspace/work"))
        assertEquals("自定义目录规范", overridden.description)
        assertTrue(Files.isDirectory(workspace.resolve(".minibot").resolve("prompts.custom")))

        assertTrue(store.delete("p1", "w1", 65, "auto"))
        val fallback = store.list("p1", "w1").fragments.first { it.number == 65 }
        assertEquals("builtin", fallback.scope)
    }

    @Test
    fun globalOverrideAppliesWhenNoWorkspace() {
        store.save(
            profileId = "p1",
            workspaceId = null,
            number = 40,
            title = "做事方式",
            content = "<!-- 全局覆盖 -->\n先给结论",
            scopeValue = "project",
        )
        // 没有工作区时 project 自动落到全局层，避免写到不存在的工作区目录里。
        val fragment = store.list("p1", null).fragments.first { it.number == 40 }
        assertEquals("global", fragment.scope)
        assertTrue(fragment.content.contains("先给结论"))
        assertTrue(Files.isRegularFile(profileHome.resolve("prompts.custom").resolve("40-做事方式.md")))
    }

    @Test
    fun renamingNumberRemovesPreviousOverride() {
        store.save("p1", "w1", 30, "注释", "<!-- a -->\nA", "project")
        store.save("p1", "w1", 31, "注释", "<!-- b -->\nB", "project", previousNumber = 30)
        val numbers = store.list("p1", "w1").fragments.map { it.number }
        val thirty = store.list("p1", "w1").fragments.first { it.number == 30 }
        assertEquals("builtin", thirty.scope, "旧编号的覆盖应被清掉")
        val thirtyOne = store.list("p1", "w1").fragments.first { it.number == 31 }
        assertEquals("project", thirtyOne.scope)
        assertNotNull(numbers.firstOrNull())
    }

    @Test
    fun builtinDisabledHidesBuiltinsFromList() {
        store.setBuiltinDisabled("p1", true)
        val list = store.list("p1", "w1")
        assertTrue(list.builtinDisabled)
        assertTrue(list.fragments.isEmpty())
        store.setBuiltinDisabled("p1", false)
        assertTrue(store.list("p1", "w1").fragments.isNotEmpty())
    }
}
