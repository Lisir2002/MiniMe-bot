package com.minibot.control.session

import com.minibot.control.tool.ToolException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

class JdbcSessionStore(private val dataSource: DataSource) : SessionStore {
    private val json = Json { ignoreUnknownKeys = true }

    override fun ensureDefaultWorkspace(profileId: String): String {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO workspaces (profile_id, name, root_path)
                VALUES (?, 'default', '/workspace')
                ON CONFLICT (profile_id, name) DO NOTHING
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(profileId))
                statement.executeUpdate()
            }
            connection.prepareStatement(
                "SELECT id FROM workspaces WHERE profile_id = ? AND name = 'default'",
            ).use { statement ->
                statement.setObject(1, UUID.fromString(profileId))
                statement.executeQuery().use { result ->
                    if (result.next()) return result.getObject(1).toString()
                }
            }
        }
        throw IllegalStateException("Failed to create default workspace for profile $profileId")
    }

    override fun createSession(
        profileId: String,
        workspaceId: String?,
        title: String,
        modelBindingId: String?,
    ): SessionRecord {
        val sessionId = UUID.randomUUID().toString()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO sessions (id, profile_id, workspace_id, title, model_binding_id, root_session_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.setObject(2, UUID.fromString(profileId))
                statement.setObject(3, workspaceId?.let(UUID::fromString))
                statement.setString(4, title)
                statement.setString(5, modelBindingId)
                statement.setObject(6, UUID.fromString(sessionId))
                statement.executeUpdate()
            }
        }
        return findSession(sessionId) ?: error("Session insert did not persist")
    }

    override fun createSubagentSession(
        profileId: String,
        workspaceId: String?,
        title: String,
        modelBindingId: String?,
        parentSessionId: String,
        subagentType: String?,
    ): SessionRecord {
        val sessionId = UUID.randomUUID().toString()
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                // 名额检查与插入放在同一事务里：按 profile 取事务级 advisory lock，
                // 多实例同时 create 也不会把 5 个名额撑破。
                connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { statement ->
                    statement.setString(1, profileId)
                    statement.executeQuery().use { it.next() }
                }
                val running = connection.prepareStatement(
                    """
                    SELECT count(*) FROM sessions
                    WHERE profile_id = ? AND subagent_depth > 0 AND subagent_state = 'running'
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(profileId))
                    statement.executeQuery().use { result -> if (result.next()) result.getInt(1) else 0 }
                }
                if (running >= MAX_RUNNING_SUBAGENTS) {
                    throw ToolException("MAX_SUBAGENTS_REACHED", "子代理已达上限（每 profile 最多 $MAX_RUNNING_SUBAGENTS 个同时运行）")
                }
                val rootSessionId = connection.prepareStatement(
                    "SELECT COALESCE(root_session_id, id) FROM sessions WHERE id = ?",
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(parentSessionId))
                    statement.executeQuery().use { result ->
                        if (!result.next()) throw ToolException("SESSION_NOT_FOUND", "父会话不存在")
                        result.getObject(1).toString()
                    }
                }
                connection.prepareStatement(
                    """
                    INSERT INTO sessions (
                        id, profile_id, workspace_id, title, model_binding_id,
                        parent_session_id, root_session_id, subagent_depth, subagent_type, subagent_state
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, 'running')
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(sessionId))
                    statement.setObject(2, UUID.fromString(profileId))
                    statement.setObject(3, workspaceId?.let(UUID::fromString))
                    statement.setString(4, title)
                    statement.setString(5, modelBindingId)
                    statement.setObject(6, UUID.fromString(parentSessionId))
                    statement.setObject(7, UUID.fromString(rootSessionId))
                    statement.setString(8, subagentType)
                    statement.executeUpdate()
                }
                connection.commit()
            } catch (error: Exception) {
                connection.rollback()
                throw error
            }
        }
        return findSession(sessionId) ?: error("Subagent session insert did not persist")
    }

    override fun listSubagentSessions(parentSessionId: String): List<SessionRecord> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT s.id, s.profile_id, s.workspace_id, w.root_path AS workspace_path,
                       s.title, s.model_binding_id, s.compaction_model_binding_id, s.last_seq, s.created_at, s.updated_at, s.pinned,
                       s.mode, s.mode_before_plan, s.parent_session_id, s.root_session_id, s.subagent_depth, s.subagent_type, s.subagent_state
                FROM sessions s
                LEFT JOIN workspaces w ON w.id = s.workspace_id
                WHERE s.parent_session_id = ?
                ORDER BY s.created_at
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(parentSessionId))
                statement.executeQuery().use { result ->
                    val out = mutableListOf<SessionRecord>()
                    while (result.next()) out += result.toSession()
                    return out
                }
            }
        }
    }

    override fun updateSubagentState(sessionId: String, state: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE sessions SET subagent_state = ?, updated_at = now() WHERE id = ?",
            ).use { statement ->
                statement.setString(1, state)
                statement.setObject(2, UUID.fromString(sessionId))
                statement.executeUpdate()
            }
        }
    }

    override fun countRunningSubagents(profileId: String): Int {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT count(*) FROM sessions
                WHERE profile_id = ? AND subagent_depth > 0 AND subagent_state = 'running'
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(profileId))
                statement.executeQuery().use { result -> return if (result.next()) result.getInt(1) else 0 }
            }
        }
    }

    override fun updateModelBinding(sessionId: String, modelBindingId: String?) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE sessions SET model_binding_id = ?, updated_at = now() WHERE id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, modelBindingId)
                statement.setObject(2, UUID.fromString(sessionId))
                statement.executeUpdate()
            }
        }
    }

    override fun updateCompactionModelBinding(sessionId: String, modelBindingId: String?) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE sessions SET compaction_model_binding_id = ?, updated_at = now() WHERE id = ?",
            ).use { statement ->
                statement.setString(1, modelBindingId)
                statement.setObject(2, UUID.fromString(sessionId))
                statement.executeUpdate()
            }
        }
    }

    override fun updateSessionTitle(sessionId: String, title: String): SessionRecord? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE sessions SET title = ?, updated_at = now() WHERE id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, title)
                statement.setObject(2, UUID.fromString(sessionId))
                if (statement.executeUpdate() == 0) return null
            }
        }
        return findSession(sessionId)
    }

    override fun updateSessionPinned(sessionId: String, pinned: Boolean): SessionRecord? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE sessions SET pinned = ?, updated_at = now() WHERE id = ?",
            ).use { statement ->
                statement.setBoolean(1, pinned)
                statement.setObject(2, UUID.fromString(sessionId))
                if (statement.executeUpdate() == 0) return null
            }
        }
        return findSession(sessionId)
    }

    override fun deleteSession(sessionId: String): Boolean {
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM sessions WHERE id = ?").use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                return statement.executeUpdate() > 0
            }
        }
    }

    override fun listSessions(): List<SessionRecord> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT s.id, s.profile_id, s.workspace_id, w.root_path AS workspace_path,
                       s.title, s.model_binding_id, s.compaction_model_binding_id, s.last_seq, s.created_at, s.updated_at, s.pinned,
                       s.mode, s.mode_before_plan, s.parent_session_id, s.root_session_id, s.subagent_depth, s.subagent_type, s.subagent_state
                FROM sessions s
                LEFT JOIN workspaces w ON w.id = s.workspace_id
                WHERE s.parent_session_id IS NULL
                ORDER BY s.pinned DESC, s.updated_at DESC
                """.trimIndent(),
            ).use { statement ->
                statement.executeQuery().use { result ->
                    val sessions = mutableListOf<SessionRecord>()
                    while (result.next()) sessions += result.toSession()
                    return sessions
                }
            }
        }
    }

    override fun findSession(sessionId: String): SessionRecord? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT s.id, s.profile_id, s.workspace_id, w.root_path AS workspace_path,
                       s.title, s.model_binding_id, s.compaction_model_binding_id, s.last_seq, s.created_at, s.updated_at, s.pinned,
                       s.mode, s.mode_before_plan, s.parent_session_id, s.root_session_id, s.subagent_depth, s.subagent_type, s.subagent_state
                FROM sessions s
                LEFT JOIN workspaces w ON w.id = s.workspace_id
                WHERE s.id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.executeQuery().use { result ->
                    return if (result.next()) result.toSession() else null
                }
            }
        }
    }

    override fun activeTurnStatuses(): Map<String, String> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT session_id, status FROM turns
                WHERE status IN ('QUEUED', 'WAITING_RUNTIME', 'RUNNING', 'WAITING_APPROVAL')
                """.trimIndent(),
            ).use { statement ->
                statement.executeQuery().use { result ->
                    val out = mutableMapOf<String, String>()
                    while (result.next()) {
                        val sessionId = result.getObject(1).toString()
                        val status = result.getString(2)
                        // 一个会话可能有排队轮次：优先展示更能说明问题的那个状态。
                        val previous = out[sessionId]
                        if (previous == null || rank(status) > rank(previous)) out[sessionId] = status
                    }
                    return out
                }
            }
        }
    }

    private fun rank(status: String): Int = when (status) {
        "WAITING_APPROVAL" -> 4
        "RUNNING" -> 3
        "WAITING_RUNTIME" -> 2
        else -> 1
    }

    override fun sessionsWithPendingApproval(): Set<String> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT DISTINCT session_id FROM approvals WHERE status = 'PENDING'
                """.trimIndent(),
            ).use { statement ->
                statement.executeQuery().use { result ->
                    val out = mutableSetOf<String>()
                    while (result.next()) out += result.getObject(1).toString()
                    return out
                }
            }
        }
    }

    override fun findTurn(turnId: String): TurnRecord? {
        dataSource.connection.use { connection -> return selectTurn(connection, turnId) }
    }

    override fun findTurnByClientMessageId(sessionId: String, clientMessageId: String): TurnRecord? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, session_id, client_message_id, status, queue_order, created_seq,
                       created_at, started_at, finished_at, error_code, error_message
                FROM turns
                WHERE session_id = ? AND client_message_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.setString(2, clientMessageId)
                statement.executeQuery().use { result ->
                    return if (result.next()) result.toTurn() else null
                }
            }
        }
    }

    override fun createTurn(
        sessionId: String,
        clientMessageId: String,
        content: String,
        contentJson: String,
        attachmentsJson: String,
    ): TurnCreation {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val existing = selectTurnByClientMessageId(connection, sessionId, clientMessageId)
                if (existing != null) {
                    connection.commit()
                    return TurnCreation(existing, null, emptyList())
                }

                val turnId = UUID.randomUUID().toString()
                val userMessageId = UUID.randomUUID().toString()
                val lastSeq = connection.prepareStatement(
                    "UPDATE sessions SET last_seq = last_seq + 2, updated_at = now() WHERE id = ? RETURNING last_seq",
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(sessionId))
                    statement.executeQuery().use { result ->
                        if (!result.next()) error("Session not found: $sessionId")
                        result.getLong(1)
                    }
                }
                val createdSeq = lastSeq - 1
                val messageSeq = lastSeq

                connection.prepareStatement(
                    """
                    INSERT INTO turns (
                        id, session_id, client_message_id, status, created_seq
                    ) VALUES (?, ?, ?, 'QUEUED', ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(turnId))
                    statement.setObject(2, UUID.fromString(sessionId))
                    statement.setString(3, clientMessageId)
                    statement.setLong(4, createdSeq)
                    statement.executeUpdate()
                }

                connection.prepareStatement(
                    """
                    INSERT INTO messages (id, session_id, turn_id, role, content, content_json)
                    VALUES (?, ?, ?, 'user', ?, ?::jsonb)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(userMessageId))
                    statement.setObject(2, UUID.fromString(sessionId))
                    statement.setObject(3, UUID.fromString(turnId))
                    statement.setString(4, content)
                    statement.setString(5, contentJson)
                    statement.executeUpdate()
                }

                connection.prepareStatement(
                    "INSERT INTO message_search (message_id, session_id, content) VALUES (?, ?, ?)",
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(userMessageId))
                    statement.setObject(2, UUID.fromString(sessionId))
                    statement.setString(3, content)
                    statement.executeUpdate()
                }

                val turnEvent = insertEvent(
                    connection = connection,
                    sessionId = sessionId,
                    seq = createdSeq,
                    turnId = turnId,
                    messageId = null,
                    type = "turn.created",
                    payloadJson = buildJsonObject {
                        put("clientMessageId", clientMessageId)
                        put("status", TurnStatus.QUEUED.name)
                    }.toString(),
                )
                val messageEvent = insertEvent(
                    connection = connection,
                    sessionId = sessionId,
                    seq = messageSeq,
                    turnId = turnId,
                    messageId = userMessageId,
                    type = "message.completed",
                    payloadJson = buildJsonObject {
                        put("messageId", userMessageId)
                        put("role", "user")
                        put("content", content)
                        put("attachments", json.parseToJsonElement(attachmentsJson))
                    }.toString(),
                )

                val turn = selectTurn(connection, turnId) ?: error("Turn insert did not persist")
                val message = selectMessage(connection, userMessageId) ?: error("Message insert did not persist")
                connection.commit()
                return TurnCreation(turn, message, listOf(turnEvent, messageEvent))
            } catch (error: Exception) {
                runCatching { connection.rollback() }
                throw error
            } finally {
                runCatching { connection.autoCommit = true }
            }
        }
    }

    override fun countActiveTurns(): Int {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT count(*) FROM turns WHERE status IN ('RUNNING', 'WAITING_RUNTIME')",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    return if (result.next()) result.getInt(1) else 0
                }
            }
        }
    }

    override fun listQueuedTurns(): List<TurnRecord> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, session_id, client_message_id, status, queue_order, created_seq,
                       created_at, started_at, finished_at, error_code, error_message
                FROM turns
                WHERE status = 'QUEUED'
                ORDER BY queue_order ASC
                """.trimIndent(),
            ).use { statement ->
                statement.executeQuery().use { result ->
                    val turns = mutableListOf<TurnRecord>()
                    while (result.next()) turns += result.toTurn()
                    return turns
                }
            }
        }
    }

    override fun listTurns(sessionId: String): List<TurnRecord> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, session_id, client_message_id, status, queue_order, created_seq,
                       created_at, started_at, finished_at, error_code, error_message
                FROM turns
                WHERE session_id = ?
                ORDER BY queue_order ASC
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.executeQuery().use { result ->
                    val turns = mutableListOf<TurnRecord>()
                    while (result.next()) turns += result.toTurn()
                    return turns
                }
            }
        }
    }

    override fun updateTurnStatus(
        turnId: String,
        status: TurnStatus,
        errorCode: String?,
        errorMessage: String?,
    ): TurnRecord? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE turns
                SET status = ?,
                    started_at = CASE
                        WHEN ? = 'RUNNING' AND started_at IS NULL THEN now()
                        ELSE started_at
                    END,
                    finished_at = CASE
                        WHEN ? IN ('COMPLETED', 'FAILED', 'INTERRUPTED', 'CANCELLED') THEN now()
                        ELSE finished_at
                    END,
                    error_code = ?,
                    error_message = ?
                WHERE id = ?
                RETURNING id, session_id, client_message_id, status, queue_order, created_seq,
                          created_at, started_at, finished_at, error_code, error_message
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, status.name)
                statement.setString(2, status.name)
                statement.setString(3, status.name)
                statement.setString(4, errorCode)
                statement.setString(5, errorMessage)
                statement.setObject(6, UUID.fromString(turnId))
                statement.executeQuery().use { result ->
                    return if (result.next()) result.toTurn() else null
                }
            }
        }
    }

    override fun cancelQueuedTurn(sessionId: String, turnId: String): TurnRecord? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE turns
                SET status = 'CANCELLED', finished_at = now()
                WHERE id = ? AND session_id = ? AND status IN ('QUEUED', 'WAITING_RUNTIME')
                RETURNING id, session_id, client_message_id, status, queue_order, created_seq,
                          created_at, started_at, finished_at, error_code, error_message
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(turnId))
                statement.setObject(2, UUID.fromString(sessionId))
                statement.executeQuery().use { result ->
                    return if (result.next()) result.toTurn() else null
                }
            }
        }
    }

    override fun cancelActiveTurn(sessionId: String, turnId: String): TurnRecord? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE turns
                SET status = 'CANCELLED', finished_at = now(),
                    error_code = 'turn_cancelled', error_message = 'Turn cancelled by user'
                WHERE id = ? AND session_id = ?
                  AND status IN ('QUEUED', 'WAITING_RUNTIME', 'RUNNING', 'WAITING_APPROVAL')
                RETURNING id, session_id, client_message_id, status, queue_order, created_seq,
                          created_at, started_at, finished_at, error_code, error_message
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(turnId))
                statement.setObject(2, UUID.fromString(sessionId))
                statement.executeQuery().use { result ->
                    return if (result.next()) result.toTurn() else null
                }
            }
        }
    }

    override fun createMessage(
        sessionId: String,
        turnId: String?,
        role: String,
        content: String,
        contentJson: String,
        messageId: String?,
    ): MessageRecord {
        val id = messageId?.let(UUID::fromString) ?: UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO messages (id, session_id, turn_id, role, content, content_json)
                VALUES (?, ?, ?, ?, ?, ?::jsonb)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, id)
                statement.setObject(2, UUID.fromString(sessionId))
                statement.setObject(3, turnId?.let(UUID::fromString))
                statement.setString(4, role)
                statement.setString(5, content)
                statement.setString(6, contentJson)
                statement.executeUpdate()
            }
            connection.prepareStatement(
                "INSERT INTO message_search (message_id, session_id, content) VALUES (?, ?, ?)",
            ).use { statement ->
                statement.setObject(1, id)
                statement.setObject(2, UUID.fromString(sessionId))
                statement.setString(3, content)
                statement.executeUpdate()
            }
        }
        return findMessage(id.toString()) ?: error("Message insert did not persist")
    }

    override fun updateMessageContent(messageId: String, content: String): MessageRecord? {
        val id = UUID.fromString(messageId)
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE messages SET content = ? WHERE id = ?",
            ).use { statement ->
                statement.setString(1, content)
                statement.setObject(2, id)
                statement.executeUpdate()
            }
            connection.prepareStatement(
                "UPDATE message_search SET content = ? WHERE message_id = ?",
            ).use { statement ->
                statement.setString(1, content)
                statement.setObject(2, id)
                statement.executeUpdate()
            }
        }
        return findMessage(messageId)
    }

    override fun updateMessageContentJson(messageId: String, contentJson: String): MessageRecord? {
        val id = UUID.fromString(messageId)
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE messages SET content_json = ?::jsonb WHERE id = ?",
            ).use { statement ->
                statement.setString(1, contentJson)
                statement.setObject(2, id)
                statement.executeUpdate()
            }
        }
        return findMessage(messageId)
    }

    override fun latestMessages(sessionId: String, limit: Int): List<MessageRecord> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, session_id, turn_id, role, content, content_json, created_at, seq
                FROM messages
                WHERE session_id = ?
                ORDER BY seq DESC
                LIMIT ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.setInt(2, limit)
                statement.executeQuery().use { result ->
                    val messages = mutableListOf<MessageRecord>()
                    while (result.next()) messages += result.toMessage()
                    return messages.reversed()
                }
            }
        }
    }

    override fun allMessages(sessionId: String): List<MessageRecord> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, session_id, turn_id, role, content, content_json, created_at, seq
                FROM messages
                WHERE session_id = ?
                ORDER BY seq ASC
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.executeQuery().use { result ->
                    val messages = mutableListOf<MessageRecord>()
                    while (result.next()) messages += result.toMessage()
                    return messages
                }
            }
        }
    }

    override fun latestCompaction(sessionId: String): SessionCompaction? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, session_id, summary, covers_message_id, covers_seq,
                       covered_message_count, tokens_before, tokens_after, summary_tokens, created_at
                FROM session_compactions
                WHERE session_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT 1
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.executeQuery().use { result ->
                    return if (result.next()) result.toCompaction() else null
                }
            }
        }
    }

    override fun insertCompaction(
        sessionId: String,
        summary: String,
        coversMessage: MessageRecord,
        coveredMessageCount: Int,
        tokensBefore: Int,
        tokensAfter: Int,
        summaryTokens: Int,
        expectedLatestId: String?,
    ): SessionCompaction {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val actualLatest = connection.prepareStatement(
                    """
                    SELECT id FROM session_compactions
                    WHERE session_id = ?
                    ORDER BY created_at DESC, id DESC
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(sessionId))
                    statement.executeQuery().use { result ->
                        if (result.next()) result.getObject("id").toString() else null
                    }
                }
                check(actualLatest == expectedLatestId) { "Compaction checkpoint changed while summarizing" }
                val compaction = connection.prepareStatement(
                    """
                    INSERT INTO session_compactions (
                        session_id, summary, covers_message_id, covers_seq,
                        covered_message_count, tokens_before, tokens_after, summary_tokens
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING id, session_id, summary, covers_message_id, covers_seq,
                              covered_message_count, tokens_before, tokens_after, summary_tokens, created_at
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(sessionId))
                    statement.setString(2, summary)
                    statement.setObject(3, UUID.fromString(coversMessage.id))
                    statement.setLong(4, coversMessage.seq)
                    statement.setInt(5, coveredMessageCount)
                    statement.setInt(6, tokensBefore)
                    statement.setInt(7, tokensAfter)
                    statement.setInt(8, summaryTokens)
                    statement.executeQuery().use { result ->
                        check(result.next()) { "Compaction insert did not persist" }
                        result.toCompaction()
                    }
                }
                connection.commit()
                return compaction
            } catch (error: Exception) {
                connection.rollback()
                throw error
            }
        }
    }

    override fun pruneCompactions(sessionId: String, keep: Int) {
        if (keep < 1) return
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                DELETE FROM session_compactions
                WHERE session_id = ?
                  AND id NOT IN (
                    SELECT id FROM session_compactions
                    WHERE session_id = ?
                    ORDER BY created_at DESC, id DESC
                    LIMIT ?
                  )
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.setObject(2, UUID.fromString(sessionId))
                statement.setInt(3, keep)
                statement.executeUpdate()
            }
        }
    }

    override fun updateSessionMode(sessionId: String, mode: String, modeBeforePlan: String?) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE sessions SET mode = ?, mode_before_plan = ?, updated_at = now() WHERE id = ?",
            ).use { statement ->
                statement.setString(1, mode)
                statement.setString(2, modeBeforePlan)
                statement.setObject(3, UUID.fromString(sessionId))
                statement.executeUpdate()
            }
        }
    }

    override fun listTodos(sessionId: String): List<TodoItemRecord> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, subject, description, status, priority, position
                FROM session_todos
                WHERE session_id = ?
                ORDER BY position ASC, created_at ASC
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.executeQuery().use { result ->
                    val items = mutableListOf<TodoItemRecord>()
                    while (result.next()) items += result.toTodo()
                    return items
                }
            }
        }
    }

    override fun replaceTodos(sessionId: String, items: List<TodoDraft>): List<TodoItemRecord> {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val oldIds = mutableMapOf<String, String>()
                connection.prepareStatement(
                    "SELECT id, subject FROM session_todos WHERE session_id = ?",
                ).use { statement ->
                    statement.setObject(1, UUID.fromString(sessionId))
                    statement.executeQuery().use { result ->
                        while (result.next()) {
                            oldIds[normalizeSubject(result.getString(2))] = result.getObject(1).toString()
                        }
                    }
                }
                connection.prepareStatement("DELETE FROM session_todos WHERE session_id = ?").use { statement ->
                    statement.setObject(1, UUID.fromString(sessionId))
                    statement.executeUpdate()
                }
                val records = items.mapIndexed { index, item ->
                    val id = oldIds[normalizeSubject(item.subject)] ?: UUID.randomUUID().toString()
                    connection.prepareStatement(
                        """
                        INSERT INTO session_todos (id, session_id, subject, description, status, priority, position)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, UUID.fromString(id))
                        statement.setObject(2, UUID.fromString(sessionId))
                        statement.setString(3, item.subject.trim())
                        statement.setString(4, item.description)
                        statement.setString(5, item.status)
                        statement.setInt(6, item.priority)
                        statement.setInt(7, index)
                        statement.executeUpdate()
                    }
                    TodoItemRecord(
                        id = id,
                        subject = item.subject.trim(),
                        description = item.description,
                        status = item.status,
                        priority = item.priority,
                        order = index,
                    )
                }
                connection.commit()
                return records
            } catch (error: Exception) {
                connection.rollback()
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }

    override fun appendEvent(
        sessionId: String,
        turnId: String?,
        messageId: String?,
        type: String,
        payloadJson: String,
    ): StoredEvent {
        return appendEvents(
            sessionId,
            listOf(NewEvent(turnId, messageId, type, payloadJson)),
        ).single()
    }

    override fun appendEvents(sessionId: String, events: List<NewEvent>): List<StoredEvent> {
        if (events.isEmpty()) return emptyList()
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val count = events.size
                val lastSeq = connection.prepareStatement(
                    "UPDATE sessions SET last_seq = last_seq + ?, updated_at = now() WHERE id = ? RETURNING last_seq",
                ).use { statement ->
                    statement.setInt(1, count)
                    statement.setObject(2, UUID.fromString(sessionId))
                    statement.executeQuery().use { result ->
                        if (!result.next()) error("Session not found: $sessionId")
                        result.getLong(1)
                    }
                }
                val base = lastSeq - count + 1
                val stored = events.mapIndexed { index, event ->
                    insertEvent(
                        connection = connection,
                        sessionId = sessionId,
                        seq = base + index,
                        turnId = event.turnId,
                        messageId = event.messageId,
                        type = event.type,
                        payloadJson = event.payloadJson,
                    )
                }
                connection.commit()
                return stored
            } catch (error: Exception) {
                runCatching { connection.rollback() }
                throw error
            } finally {
                runCatching { connection.autoCommit = true }
            }
        }
    }

    override fun listEvents(sessionId: String, afterSeq: Long, limit: Int): List<StoredEvent> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, session_id, seq, turn_id, message_id, type, payload_json, created_at
                FROM events
                WHERE session_id = ? AND seq > ?
                ORDER BY seq ASC
                LIMIT ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.setLong(2, afterSeq)
                statement.setInt(3, limit)
                statement.executeQuery().use { result ->
                    val events = mutableListOf<StoredEvent>()
                    while (result.next()) events += result.toEvent()
                    return events
                }
            }
        }
    }

    override fun acquireTurnLease(turnId: String, owner: String, ttlSeconds: Long): Boolean {
        dataSource.connection.use { connection ->
            // 只有租约过期（或从没租过）才能抢到；行锁 + 唯一键保证同一时刻只有一个赢家。
            connection.prepareStatement(
                """
                INSERT INTO turn_leases (turn_id, lease_owner, expires_at, updated_at)
                VALUES (?, ?, now() + make_interval(secs => ?), now())
                ON CONFLICT (turn_id) DO UPDATE
                SET lease_owner = EXCLUDED.lease_owner,
                    expires_at = EXCLUDED.expires_at,
                    updated_at = now()
                WHERE turn_leases.expires_at < now()
                   OR turn_leases.lease_owner = EXCLUDED.lease_owner
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(turnId))
                statement.setString(2, owner)
                statement.setLong(3, ttlSeconds)
                return statement.executeUpdate() == 1
            }
        }
    }

    override fun renewTurnLease(turnId: String, owner: String, ttlSeconds: Long): Boolean {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE turn_leases
                SET expires_at = now() + make_interval(secs => ?), updated_at = now()
                WHERE turn_id = ? AND lease_owner = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setLong(1, ttlSeconds)
                statement.setObject(2, UUID.fromString(turnId))
                statement.setString(3, owner)
                return statement.executeUpdate() == 1
            }
        }
    }

    override fun releaseTurnLease(turnId: String, owner: String) {
        runCatching {
            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM turn_leases WHERE turn_id = ? AND lease_owner = ?").use { statement ->
                    statement.setObject(1, UUID.fromString(turnId))
                    statement.setString(2, owner)
                    statement.executeUpdate()
                }
            }
        }
    }

    override fun clearLocalTurnLeases(ownerPrefix: String): Int {
        return runCatching {
            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM turn_leases WHERE lease_owner LIKE ?").use { statement ->
                    statement.setString(1, "$ownerPrefix%")
                    statement.executeUpdate()
                }
            }
        }.getOrDefault(0)
    }

    override fun requeueRecoverableTurns(): List<TurnRecord> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE turns
                SET status = 'QUEUED',
                    started_at = NULL,
                    finished_at = NULL,
                    resume_count = resume_count + 1
                WHERE status IN ('RUNNING', 'WAITING_RUNTIME')
                  AND resume_count < 2
                  AND NOT EXISTS (
                      SELECT 1 FROM turn_leases l
                      WHERE l.turn_id = turns.id AND l.expires_at > now()
                  )
                RETURNING id, session_id, client_message_id, status, queue_order, created_seq,
                          created_at, started_at, finished_at, error_code, error_message
                """.trimIndent(),
            ).use { statement ->
                statement.executeQuery().use { result ->
                    val turns = mutableListOf<TurnRecord>()
                    while (result.next()) turns += result.toTurn()
                    return turns
                }
            }
        }
    }

    override fun interruptUnrecoverableTurns(): List<TurnRecord> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE turns
                SET status = 'INTERRUPTED',
                    finished_at = now(),
                    error_code = COALESCE(error_code, 'restart_retry_exhausted'),
                    error_message = COALESCE(error_message, 'Turn could not be resumed after repeated restarts')
                WHERE status IN ('RUNNING', 'WAITING_RUNTIME')
                  AND resume_count >= 2
                  AND NOT EXISTS (
                      SELECT 1 FROM turn_leases l
                      WHERE l.turn_id = turns.id AND l.expires_at > now()
                  )
                RETURNING id, session_id, client_message_id, status, queue_order, created_seq,
                          created_at, started_at, finished_at, error_code, error_message
                """.trimIndent(),
            ).use { statement ->
                statement.executeQuery().use { result ->
                    val turns = mutableListOf<TurnRecord>()
                    while (result.next()) turns += result.toTurn()
                    return turns
                }
            }
        }
    }

    override fun saveCheckpoint(turnId: String, sessionId: String, payloadJson: String): TurnCheckpoint {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO turn_checkpoints (turn_id, session_id, payload_json)
                VALUES (?, ?, ?::jsonb)
                ON CONFLICT (turn_id) DO UPDATE
                SET payload_json = EXCLUDED.payload_json, updated_at = now()
                RETURNING turn_id, session_id, payload_json::text, created_at, updated_at
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(turnId))
                statement.setObject(2, UUID.fromString(sessionId))
                statement.setString(3, payloadJson)
                statement.executeQuery().use { result ->
                    if (!result.next()) error("Checkpoint insert did not persist")
                    return TurnCheckpoint(
                        turnId = result.getObject("turn_id").toString(),
                        sessionId = result.getObject("session_id").toString(),
                        payloadJson = result.getString("payload_json"),
                        createdAt = result.getTimestamp("created_at").toInstant().toString(),
                        updatedAt = result.getTimestamp("updated_at").toInstant().toString(),
                    )
                }
            }
        }
    }

    override fun findCheckpoint(turnId: String): TurnCheckpoint? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT turn_id, session_id, payload_json::text, created_at, updated_at
                FROM turn_checkpoints
                WHERE turn_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(turnId))
                statement.executeQuery().use { result ->
                    if (!result.next()) return null
                    return TurnCheckpoint(
                        turnId = result.getObject("turn_id").toString(),
                        sessionId = result.getObject("session_id").toString(),
                        payloadJson = result.getString("payload_json"),
                        createdAt = result.getTimestamp("created_at").toInstant().toString(),
                        updatedAt = result.getTimestamp("updated_at").toInstant().toString(),
                    )
                }
            }
        }
    }

    override fun deleteCheckpoint(turnId: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM turn_checkpoints WHERE turn_id = ?").use { statement ->
                statement.setObject(1, UUID.fromString(turnId))
                statement.executeUpdate()
            }
        }
    }

    private fun selectTurn(connection: Connection, turnId: String): TurnRecord? {
        connection.prepareStatement(
            """
            SELECT id, session_id, client_message_id, status, queue_order, created_seq,
                   created_at, started_at, finished_at, error_code, error_message
            FROM turns
            WHERE id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, UUID.fromString(turnId))
            statement.executeQuery().use { result ->
                return if (result.next()) result.toTurn() else null
            }
        }
    }

    private fun selectTurnByClientMessageId(
        connection: Connection,
        sessionId: String,
        clientMessageId: String,
    ): TurnRecord? {
        connection.prepareStatement(
            """
            SELECT id, session_id, client_message_id, status, queue_order, created_seq,
                   created_at, started_at, finished_at, error_code, error_message
            FROM turns
            WHERE session_id = ? AND client_message_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, UUID.fromString(sessionId))
            statement.setString(2, clientMessageId)
            statement.executeQuery().use { result ->
                return if (result.next()) result.toTurn() else null
            }
        }
    }

    private fun findMessage(messageId: String): MessageRecord? {
        dataSource.connection.use { connection -> return selectMessage(connection, messageId) }
    }

    private fun selectMessage(connection: Connection, messageId: String): MessageRecord? {
        connection.prepareStatement(
            """
            SELECT id, session_id, turn_id, role, content, content_json, created_at, seq
            FROM messages
            WHERE id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, UUID.fromString(messageId))
            statement.executeQuery().use { result ->
                return if (result.next()) result.toMessage() else null
            }
        }
    }

    private fun insertEvent(
        connection: Connection,
        sessionId: String,
        seq: Long,
        turnId: String?,
        messageId: String?,
        type: String,
        payloadJson: String,
    ): StoredEvent {
        val eventId = UUID.randomUUID().toString()
        connection.prepareStatement(
            """
                INSERT INTO events (id, session_id, seq, turn_id, message_id, type, payload_json)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, UUID.fromString(eventId))
            statement.setObject(2, UUID.fromString(sessionId))
            statement.setLong(3, seq)
            statement.setObject(4, turnId?.let(UUID::fromString))
            statement.setObject(5, messageId?.let(UUID::fromString))
            statement.setString(6, type)
            statement.setString(7, payloadJson)
            statement.executeUpdate()
        }
        return StoredEvent(
            id = eventId,
            sessionId = sessionId,
            seq = seq,
            turnId = turnId,
            messageId = messageId,
            type = type,
            payloadJson = payloadJson,
            createdAt = Instant.now().toString(),
        )
    }

    private fun normalizeSubject(subject: String): String = subject.trim().lowercase()

    private fun ResultSet.toTodo(): TodoItemRecord = TodoItemRecord(
        id = getObject("id").toString(),
        subject = getString("subject"),
        description = getString("description") ?: "",
        status = getString("status") ?: "pending",
        priority = getInt("priority"),
        order = getInt("position"),
    )

    private fun ResultSet.toSession(): SessionRecord {
        return SessionRecord(
            id = getObject("id").toString(),
            profileId = getObject("profile_id").toString(),
            workspaceId = getObject("workspace_id")?.toString(),
            workspacePath = getString("workspace_path"),
            title = getString("title"),
            modelBindingId = getString("model_binding_id"),
            compactionModelBindingId = getString("compaction_model_binding_id"),
            lastSeq = getLong("last_seq"),
            createdAt = getTimestamp("created_at").toInstant().toString(),
            updatedAt = getTimestamp("updated_at").toInstant().toString(),
            pinned = getBoolean("pinned"),
            mode = getString("mode") ?: "BUILD",
            modeBeforePlan = getString("mode_before_plan"),
            parentSessionId = getObject("parent_session_id")?.toString(),
            rootSessionId = getObject("root_session_id")?.toString(),
            subagentDepth = getInt("subagent_depth"),
            subagentType = getString("subagent_type"),
            subagentState = getString("subagent_state"),
        )
    }

    private fun ResultSet.toTurn(): TurnRecord {
        return TurnRecord(
            id = getObject("id").toString(),
            sessionId = getObject("session_id").toString(),
            clientMessageId = getString("client_message_id"),
            status = TurnStatus.valueOf(getString("status")),
            queueOrder = getLong("queue_order"),
            createdSeq = nullableLong("created_seq"),
            createdAt = getTimestamp("created_at").toInstant().toString(),
            startedAt = nullableTimestamp("started_at"),
            finishedAt = nullableTimestamp("finished_at"),
            errorCode = getString("error_code"),
            errorMessage = getString("error_message"),
        )
    }

    private fun ResultSet.toMessage(): MessageRecord {
        return MessageRecord(
            id = getObject("id").toString(),
            sessionId = getObject("session_id").toString(),
            turnId = getObject("turn_id")?.toString(),
            role = getString("role"),
            content = getString("content"),
            contentJson = getString("content_json") ?: "{}",
            createdAt = getTimestamp("created_at").toInstant().toString(),
            seq = getLong("seq"),
        )
    }

    private fun ResultSet.toCompaction(): SessionCompaction {
        return SessionCompaction(
            id = getObject("id").toString(),
            sessionId = getObject("session_id").toString(),
            summary = getString("summary"),
            coversMessageId = getObject("covers_message_id")?.toString(),
            coversSeq = getLong("covers_seq"),
            coveredMessageCount = getInt("covered_message_count"),
            tokensBefore = getInt("tokens_before"),
            tokensAfter = getInt("tokens_after"),
            summaryTokens = getInt("summary_tokens"),
            createdAt = getTimestamp("created_at").toInstant().toString(),
        )
    }

    private fun ResultSet.toEvent(): StoredEvent {
        return StoredEvent(
            id = getObject("id").toString(),
            sessionId = getObject("session_id").toString(),
            seq = getLong("seq"),
            turnId = getObject("turn_id")?.toString(),
            messageId = getObject("message_id")?.toString(),
            type = getString("type"),
            payloadJson = getString("payload_json") ?: "{}",
            createdAt = getTimestamp("created_at").toInstant().toString(),
        )
    }

    private fun ResultSet.nullableLong(column: String): Long? {
        val value = getLong(column)
        return if (wasNull()) null else value
    }

    private fun ResultSet.nullableTimestamp(column: String): String? {
        val value: Timestamp? = getTimestamp(column)
        return value?.toInstant()?.toString()
    }
}

private const val MAX_RUNNING_SUBAGENTS = 5
