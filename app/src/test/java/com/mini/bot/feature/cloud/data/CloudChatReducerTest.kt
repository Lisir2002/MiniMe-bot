package com.mini.bot.feature.cloud.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 事件折叠：确保一条完整轮次能还原成用户消息、工具调用、审批与最终回答，
 * 并且重复 seq 的刷新不会产生重复气泡。
 */
class CloudChatReducerTest {

    private val reducer = CloudChatReducer()

    private fun event(
        seq: Long,
        type: String,
        payload: String,
        turnId: String? = "turn-1",
        createdAt: String? = null,
    ) = CloudEvent(
        seq = seq,
        turnId = turnId,
        type = type,
        payload = Json.parseToJsonElement(payload).jsonObject as JsonObject,
        createdAt = createdAt,
    )

    @Test
    fun `folds a turn with tool call and approval`() {
        var items = emptyList<CloudChatItem>()
        items = reducer.apply(items, event(1, "message.completed", """{"role":"user","content":"跑一下 pwd","messageId":"m1"}"""))
        items = reducer.apply(
            items,
            event(
                2,
                "message.completed",
                """{"role":"assistant","content":"","messageId":"m2","toolCalls":[{"id":"c1","name":"shell.exec","arguments":"{\"command\":\"pwd\"}"}]}""",
            ),
        )
        items = reducer.apply(items, event(3, "tool.started", """{"callId":"c1","command":"pwd","risk":"SAFE","tool":"shell.exec"}"""))
        items = reducer.apply(items, event(4, "tool.output", """{"callId":"c1","chunk":"/workspace\n"}"""))
        items = reducer.apply(items, event(5, "tool.completed", """{"callId":"c1","exitCode":0}"""))

        assertEquals("用户消息", "跑一下 pwd", items.first { it.kind == CloudChatItem.Kind.User }.text)
        val tool = items.single { it.kind == CloudChatItem.Kind.Tool }
        assertEquals("pwd", tool.command)
        assertEquals("DONE", tool.status)
        assertTrue(tool.output.contains("/workspace"))
        // 助手空内容不产生空白气泡，工具调用卡片承担这一步的展示。
        assertTrue(items.none { it.kind == CloudChatItem.Kind.Assistant })
    }

    @Test
    fun `approval request and resolution update the same card`() {
        var items = emptyList<CloudChatItem>()
        items = reducer.apply(
            items,
            event(
                10,
                "approval.requested",
                """{"approvalId":"a1","callId":"c2","command":"rm -rf /workspace/x","risk":"DANGER"}""",
            ),
        )
        assertEquals(1, items.size)
        assertEquals("PENDING", items.single().status)
        items = reducer.apply(items, event(11, "approval.resolved", """{"approvalId":"a1","decision":"approve"}"""))
        assertEquals("APPROVED", items.single().status)
    }

    @Test
    fun `streaming deltas merge into one assistant bubble`() {
        var items = emptyList<CloudChatItem>()
        items = reducer.apply(items, event(20, "message.delta", """{"delta":"执行"}"""))
        items = reducer.apply(items, event(21, "message.delta", """{"delta":"完成"}"""))
        assertEquals(1, items.size)
        assertEquals("执行完成", items.single().text)
        assertTrue(items.single().streaming)

        items = reducer.apply(items, event(22, "message.completed", """{"role":"assistant","content":"执行完成","messageId":"m9"}"""))
        assertEquals(1, items.count { it.kind == CloudChatItem.Kind.Assistant })
        assertTrue(items.none { it.streaming })
    }

    @Test
    fun `turn failure surfaces as notice`() {
        val items = reducer.apply(
            emptyList(),
            event(30, "turn.failed", """{"code":"model_not_supported","message":"Provider mimo is not supported"}"""),
        )
        assertEquals(CloudChatItem.Kind.Notice, items.single().kind)
        assertTrue(items.single().text.contains("mimo"))
    }

    /**
     * 云端气泡统计依赖事件里的两项附属信息：用量（上游 usage）与落库时间（createdAt）。
     * 缺了时间就算不出任务耗时，缺了用量就等于对话只剩正文。
     */
    @Test
    fun `usage and timestamps ride along with completed messages`() {
        var items = emptyList<CloudChatItem>()
        items = reducer.apply(
            items,
            event(40, "message.completed", """{"role":"user","content":"你好","messageId":"u1"}""", createdAt = "2026-12-07T01:00:00Z"),
        )
        items = reducer.apply(
            items,
            event(
                41,
                "message.completed",
                """{"role":"assistant","content":"你好","messageId":"a1","usage":{"inputTokens":12696,"outputTokens":116,"durationMs":2600,"ttfbMs":400}}""",
                createdAt = "2026-12-07T01:00:03Z",
            ),
        )
        items = reducer.apply(items, event(42, "turn.completed", "{}", createdAt = "2026-12-07T01:00:04Z"))

        val assistant = items.first { it.kind == CloudChatItem.Kind.Assistant }
        assertEquals(12696, assistant.inputTokens)
        assertEquals(116, assistant.outputTokens)
        assertEquals(2600, assistant.durationMillis)
        assertEquals(400, assistant.ttfbMillis)

        val user = items.first { it.kind == CloudChatItem.Kind.User }
        assertEquals(1796605200000L, user.createdAtMillis)
        // 轮次收尾后，末条助手消息的时间推进到 turn.completed，任务耗时不会漏掉收尾那一段。
        assertEquals(1796605204000L, assistant.createdAtMillis)
    }

    /** 附件随用户消息一起下发：名字、工作区相对路径、类型和图片标记都要原样带到界面。 */
    @Test
    fun `user attachments survive the event round trip`() {
        var items = emptyList<CloudChatItem>()
        items = reducer.apply(
            items,
            event(
                50,
                "message.completed",
                """{"role":"user","content":"看看这张图","messageId":"u2","attachments":[{"name":"cat.png","path":".minibot/attachments/cat.png","mimeType":"image/png","sizeBytes":2048,"isImage":true}]}""",
            ),
        )
        val user = items.single()
        assertEquals(1, user.attachments.size)
        assertEquals("cat.png", user.attachments[0].name)
        assertEquals(".minibot/attachments/cat.png", user.attachments[0].path)
        assertTrue(user.attachments[0].isImage)
        assertEquals(2048L, user.attachments[0].sizeBytes)
    }
}
