package com.minibot.control.tool

import com.minibot.control.session.EventStore
import com.minibot.control.session.SessionRecord
import com.minibot.control.session.TurnRecord
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 云端 browser 工具的执行通道。
 *
 * 动作不是由控制面执行，而是写入待办表并通过事件流交给 App；App 用内置
 * WebView 执行后回写结果，控制面在这里等待并转换成普通 ToolResult。
 * 这样云端会话和本地会话共用同一套浏览器语义，也避免在容器里维护第二份
 * Chromium/标签页状态。
 */
class CloudBrowserService(
    private val dataSource: DataSource,
    private val events: EventStore,
    private val timeoutMs: Long = 60_000L,
    private val server: ServerBrowserClient? = null,
) {
    suspend fun execute(
        turn: TurnRecord,
        session: SessionRecord,
        request: BrowserActionRequest,
    ): BrowserExecutionOutcome {
        // 配了云端 sidecar 就直接在服务端执行，App 可以离线；
        // 未配置时保留旧的 WebView 桥接，方便老部署平滑升级。
        server?.let { return it.execute(session, request) }
        val id = UUID.randomUUID().toString()
        val expiresAt = Instant.now().plusMillis(timeoutMs)
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO browser_requests
                    (id, session_id, turn_id, profile_id, workspace_id, workspace_path, action, arguments_json, status, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, 'PENDING', ?::timestamptz)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(id))
                statement.setObject(2, UUID.fromString(session.id))
                statement.setObject(3, UUID.fromString(turn.id))
                statement.setObject(4, UUID.fromString(session.profileId))
                statement.setObject(5, session.workspaceId?.let(UUID::fromString))
                statement.setString(6, session.workspacePath)
                statement.setString(7, request.action)
                statement.setString(8, request.argumentsJson)
                statement.setTimestamp(9, Timestamp.from(expiresAt))
                statement.executeUpdate()
            }
        }
        events.append(
            session.id,
            turn.id,
            null,
            "browser.request",
            buildJsonObject {
                put("requestId", id)
                put("sessionId", session.id)
                put("turnId", turn.id)
                put("profileId", session.profileId)
                put("workspaceId", session.workspaceId.orEmpty())
                put("workspacePath", session.workspacePath.orEmpty())
                put("action", request.action)
                put("arguments", kotlinx.serialization.json.Json.parseToJsonElement(request.argumentsJson))
                put("expiresAt", expiresAt.toString())
            }.toString(),
        )

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val record = find(id)
            if (record == null) {
                return BrowserExecutionOutcome(errorCode = "browser_request_missing", errorMessage = "浏览器请求不存在")
            }
            when (record.status) {
                "COMPLETED" -> return BrowserExecutionOutcome(data = record.resultJson)
                "FAILED" -> return BrowserExecutionOutcome(
                    errorCode = record.errorCode ?: "browser_failed",
                    errorMessage = record.errorMessage ?: "浏览器操作失败",
                )
                "EXPIRED" -> return BrowserExecutionOutcome(
                    errorCode = "browser_timeout",
                    errorMessage = "浏览器请求已超时，请确认 App 在前台并保持连接",
                    timedOut = true,
                )
            }
            delay(200)
        }
        markExpired(id)
        return BrowserExecutionOutcome(
            errorCode = "browser_timeout",
            errorMessage = "等待 App 执行浏览器操作超时（${timeoutMs / 1000} 秒），请确认 App 在前台并保持连接",
            timedOut = true,
        )
    }

    fun find(id: String): BrowserRequestRecord? = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT id, session_id, turn_id, profile_id, workspace_id, workspace_path, action, arguments_json::text,
                   status, result_json::text, error_code, error_message, expires_at, created_at
            FROM browser_requests WHERE id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, UUID.fromString(id))
            statement.executeQuery().use { result -> if (result.next()) result.toRecord() else null }
        }
    }

    fun listPending(sessionId: String): List<BrowserRequestRecord> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT id, session_id, turn_id, profile_id, workspace_id, workspace_path, action, arguments_json::text,
                   status, result_json::text, error_code, error_message, expires_at, created_at
            FROM browser_requests
            WHERE session_id = ? AND status = 'PENDING' AND expires_at > now()
            ORDER BY created_at
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, UUID.fromString(sessionId))
            statement.executeQuery().use { result ->
                val rows = mutableListOf<BrowserRequestRecord>()
                while (result.next()) rows += result.toRecord()
                rows
            }
        }
    }

    /** App 回写执行结果；只有 PENDING 会被接受，重复回写不会覆盖已落定的结果。 */
    fun complete(id: String, response: BrowserRequestResponse): BrowserRequestRecord? {
        val status = if (response.status == "completed") "COMPLETED" else "FAILED"
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE browser_requests
                SET status = ?, result_json = ?::jsonb, error_code = ?, error_message = ?
                WHERE id = ? AND status = 'PENDING'
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, status)
                statement.setString(2, response.data)
                statement.setString(3, response.errorCode)
                statement.setString(4, response.errorMessage)
                statement.setObject(5, UUID.fromString(id))
                statement.executeUpdate()
            }
        }
        return find(id)
    }

    private fun markExpired(id: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE browser_requests SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'",
            ).use { statement ->
                statement.setObject(1, UUID.fromString(id))
                statement.executeUpdate()
            }
        }
    }

    private fun ResultSet.toRecord(): BrowserRequestRecord = BrowserRequestRecord(
        id = getObject("id").toString(),
        sessionId = getObject("session_id").toString(),
        turnId = getObject("turn_id").toString(),
        profileId = getObject("profile_id").toString(),
        workspaceId = getObject("workspace_id")?.toString(),
        workspacePath = getString("workspace_path"),
        action = getString("action"),
        argumentsJson = getString("arguments_json"),
        status = getString("status"),
        resultJson = getString("result_json"),
        errorCode = getString("error_code"),
        errorMessage = getString("error_message"),
        expiresAt = getTimestamp("expires_at").toInstant().toString(),
        createdAt = getTimestamp("created_at").toInstant().toString(),
    )
}
