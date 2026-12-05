package com.minibot.control.tool

import com.minibot.control.model.ModelToolCall
import com.minibot.control.session.SessionRecord
import com.minibot.control.session.TurnRecord
import com.minibot.control.session.TurnStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ToolCallParserTest {
    private val turn = TurnRecord(
        id = "turn-1",
        sessionId = "session-1",
        clientMessageId = null,
        status = TurnStatus.RUNNING,
        queueOrder = 1,
        createdSeq = 1,
        createdAt = "2026-01-01T00:00:00Z",
        startedAt = null,
        finishedAt = null,
        errorCode = null,
        errorMessage = null,
    )
    private val session = SessionRecord(
        id = "session-1",
        profileId = "profile-1",
        workspaceId = "ws",
        title = "t",
        modelBindingId = null,
        lastSeq = 0,
        createdAt = "2026-01-01T00:00:00Z",
        updatedAt = "2026-01-01T00:00:00Z",
    )

    private fun call(name: String, arguments: String) = ModelToolCall(id = "call-1", name = name, arguments = arguments)

    @Test
    fun `read tool builds a bounded sed command`() {
        val request = ToolCallParser.parse(
            call("fs.read", """{"path":"README.md","startLine":10,"endLine":20}"""),
            turn,
            session,
        )
        assertEquals("/workspace", request.cwd)
        assertTrue(request.command.startsWith("sed -n '10,20p' -- '/workspace/README.md'"))
    }

    @Test
    fun `path traversal is rejected`() {
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("fs.read", """{"path":"../../etc/passwd"}"""), turn, session)
        }
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("fs.write", """{"path":"/etc/passwd","content":"x"}"""), turn, session)
        }
    }

    @Test
    fun `search tolerates no matches and escapes quotes`() {
        val request = ToolCallParser.parse(
            call("fs.search", """{"pattern":"it's","path":"src"}"""),
            turn,
            session,
        )
        assertTrue(request.command.endsWith("|| true"))
        assertTrue(request.command.contains("'it'\\''s'"))
    }

    @Test
    fun `write rejects heredoc collision and oversized content`() {
        assertFailsWith<ToolException> {
            ToolCallParser.parse(
                call("fs.write", """{"path":"a.txt","content":"line\nMINIBOT_EOF\nline"}"""),
                turn,
                session,
            )
        }
        assertFailsWith<ToolException> {
            ToolCallParser.parse(
                call("fs.write", """{"path":"a.txt","content":"${"x".repeat(40_000)}"}"""),
                turn,
                session,
            )
        }
    }

    @Test
    fun `unknown tools are rejected`() {
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("browser.open", "{}"), turn, session)
        }
    }
}
