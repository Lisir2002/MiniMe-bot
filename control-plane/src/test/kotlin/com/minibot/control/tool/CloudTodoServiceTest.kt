package com.minibot.control.tool

import com.minibot.control.session.FakeSessionStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CloudTodoServiceTest {
    private val store = FakeSessionStore()
    private val service = CloudTodoService(store)

    @Test
    fun `snapshot replaces list and keeps id for same subject`() {
        val first = service.replace(
            "session-1",
            TodoRequest(
                """[{"subject":"分析项目结构","status":"completed"},{"subject":"补充测试","priority":2}]""",
            ),
        )
        val firstItems = first.data
        assertTrue(firstItems.contains("\"completed\":1"))

        val second = service.replace(
            "session-1",
            TodoRequest("""[{"subject":" 分析项目结构 ","status":"in_progress"}]"""),
        )
        val ids = Regex(""""id":"([^"]+)"""").findAll(second.data).map { it.groupValues[1] }.toList()
        val oldId = Regex(""""id":"([^"]+)"""").findAll(first.data).first().groupValues[1]
        assertEquals(listOf(oldId), ids)
        assertTrue(second.data.contains("\"total\":1"))
    }

    @Test
    fun `empty snapshot clears todos`() {
        service.replace("session-1", TodoRequest("""[{"subject":"a"}]"""))
        val empty = service.replace("session-1", TodoRequest("[]"))
        assertEquals("""{"total":0,"completed":0,"items":[]}""", empty.data)
    }

    @Test
    fun `invalid status and missing subject are rejected`() {
        assertFailsWith<ToolException> {
            service.replace("session-1", TodoRequest("""[{"subject":"a","status":"doing"}]"""))
        }
        assertFailsWith<ToolException> {
            service.replace("session-1", TodoRequest("""[{"description":"x"}]"""))
        }
    }
}
