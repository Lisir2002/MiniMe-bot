package com.minibot.control.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionServiceTest {
    private val profileId = "00000000-0000-0000-0000-000000000001"
    private val store = FakeSessionStore()
    private val containers = FakeContainerService()
    private val events = EventStore(store, EventHub())
    private val enqueued = mutableListOf<TurnRecord>()
    private val enqueuer = object : TurnEnqueuer {
        override fun enqueue(turn: TurnRecord) {
            enqueued += turn
        }
    }
    private val service = SessionService(store, containers, enqueuer, events)

    @Test
    fun `create session and turn stores message and events`() {
        val session = service.createSession(
            CreateSessionRequest(profileId = profileId, title = "  "),
        )
        assertEquals("新会话", session.title)
        assertNotNull(session.workspaceId)

        val creation = service.createTurn(
            session.id,
            CreateTurnRequest(
                clientMessageId = "client-1",
                content = "你好",
                attachments = emptyList(),
            ),
        )
        assertEquals(TurnStatus.QUEUED, creation.turn.status)
        // 序号被前一条 session.renamed 占掉，turn.created 顺延到 2。
        assertEquals(2L, creation.turn.createdSeq)
        assertEquals(1, store.listTurns(session.id).size)
        assertEquals(1, store.latestMessages(session.id, 100).size)
        assertEquals(1, enqueued.size)
        // 首条消息会先派生标题并广播 session.renamed，再发 turn.created。
        val events = store.listEvents(session.id, 0, 10)
        assertEquals("session.renamed", events.first().type)
        assertTrue(events.any { it.type == "turn.created" })
        assertEquals("你好", store.findSession(session.id)?.title)
    }

    @Test
    fun `rename pin and delete session`() {
        val session = service.createSession(CreateSessionRequest(profileId, "旧标题"))
        val renamed = service.renameSession(session.id, "  新标题  ")
        assertEquals("新标题", renamed.title)
        assertEquals("新标题", store.findSession(session.id)?.title)

        val pinned = service.setSessionPinned(session.id, true)
        assertTrue(pinned.pinned)

        service.deleteSession(session.id)
        assertNull(store.findSession(session.id))
        assertTrue(store.listEvents(session.id, 0, 100).isEmpty())
    }

    @Test
    fun `duplicate clientMessageId returns the same turn`() {
        val session = service.createSession(CreateSessionRequest(profileId, "Test"))
        val first = service.createTurn(
            session.id,
            CreateTurnRequest("client-1", "你好"),
        )
        val second = service.createTurn(
            session.id,
            CreateTurnRequest("client-1", "你好"),
        )

        assertEquals(first.turn.id, second.turn.id)
        assertEquals(1, enqueued.size)
        assertTrue(second.events.isEmpty())
    }

    @Test
    fun `set model binding updates the session without touching history`() {
        val session = service.createSession(CreateSessionRequest(profileId, "Test"))
        service.createTurn(session.id, CreateTurnRequest("client-1", "你好"))

        val updated = service.setModelBinding(session.id, "11111111-1111-1111-1111-111111111111")

        assertEquals("11111111-1111-1111-1111-111111111111", updated.modelBindingId)
        assertEquals(1, store.latestMessages(session.id, 100).size)

        val cleared = service.setModelBinding(session.id, null)
        assertEquals(null, cleared.modelBindingId)
    }

    @Test
    fun `cancel queued turn writes interrupted event`() {
        val session = service.createSession(CreateSessionRequest(profileId, "Test"))
        val creation = service.createTurn(session.id, CreateTurnRequest("client-1", "你好"))
        val cancelled = service.cancelTurn(session.id, creation.turn.id)

        assertEquals(TurnStatus.CANCELLED, cancelled.status)
        assertTrue(store.listEvents(session.id, 0, 100).any { it.type == "turn.interrupted" })
    }
}
