package com.mini.bot.feature.cloud.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 缓存必须能原样往返：游标、条目、附件和审批缺一个，切回会话就会显示旧内容或错位。 */
class CloudChatCacheTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Test
    fun `roundtrip keeps cursor items attachments and approval`() {
        val cache = CloudChatCache(
            endpoint = "https://control.example.com",
            session = CloudSessionSummary(
                id = "s-1",
                title = "排查构建",
                createdAt = "2026-12-01T10:00:00Z",
                updatedAt = "2026-12-01T10:05:00Z",
                lastSeq = 42,
                workspaceId = "w-1",
            ),
            lastSeq = 42,
            items = listOf(
                CloudChatItem(
                    id = "m-1",
                    kind = CloudChatItem.Kind.User,
                    text = "看看这个报错",
                    attachments = listOf(
                        CloudMessageAttachment(
                            name = "log.png",
                            path = "/workspace/log.png",
                            mimeType = "image/png",
                            sizeBytes = 1024,
                            isImage = true,
                        )
                    ),
                ),
                CloudChatItem(
                    id = "m-2",
                    kind = CloudChatItem.Kind.Assistant,
                    text = "已经定位到空指针",
                    inputTokens = 12,
                    outputTokens = 34,
                    durationMillis = 2500,
                    ttfbMillis = 300,
                ),
            ),
            running = true,
            runningTurnId = "t-1",
            modelBindingId = "binding-1",
            selectedProviderId = "provider-1",
            pendingApproval = CloudPendingApproval(turnId = "t-1", approvalId = "ap-1", command = "rm -rf", risk = "DANGER"),
            updatedAt = 1000,
        )

        val encoded = json.encodeToString(CloudChatCache.serializer(), cache)
        val decoded = json.decodeFromString(CloudChatCache.serializer(), encoded)

        assertEquals(cache.endpoint, decoded.endpoint)
        assertEquals(cache.lastSeq, decoded.lastSeq)
        assertEquals(cache.session.id, decoded.session.id)
        assertEquals(2, decoded.items.size)
        assertEquals(1, decoded.items.first().attachments.size)
        assertEquals("log.png", decoded.items.first().attachments.first().name)
        assertEquals(34, decoded.items[1].outputTokens)
        assertEquals("ap-1", decoded.pendingApproval?.approvalId)
        assertEquals("t-1", decoded.runningTurnId)
        assertEquals("binding-1", decoded.modelBindingId)
        assertEquals("provider-1", decoded.selectedProviderId)
        assertTrue(decoded.running)
    }
}
