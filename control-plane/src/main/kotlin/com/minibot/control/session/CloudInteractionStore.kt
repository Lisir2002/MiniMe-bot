package com.minibot.control.session

import java.sql.ResultSet
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

data class CreateQuestion(
    val sessionId: String,
    val turnId: String,
    val questionsJson: String,
    val expiresAt: Instant,
)

data class CreatePlanApproval(
    val sessionId: String,
    val turnId: String,
    val reason: String,
)

/**
 * 提问与计划审查的持久化。等待本身在控制面内存里完成，数据库只负责
 * 让快照、重连和审计看到当前状态。
 */
class CloudInteractionStore(private val dataSource: DataSource) {
    fun createQuestion(request: CreateQuestion): PendingQuestionRecord {
        val id = UUID.randomUUID().toString()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO user_questions (id, session_id, turn_id, request_json, status, expires_at)
                VALUES (?, ?, ?, ?, 'PENDING', ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(id))
                statement.setObject(2, UUID.fromString(request.sessionId))
                statement.setObject(3, UUID.fromString(request.turnId))
                statement.setString(4, request.questionsJson)
                statement.setTimestamp(5, java.sql.Timestamp.from(request.expiresAt))
                statement.executeUpdate()
            }
        }
        return PendingQuestionRecord(id = id, sessionId = request.sessionId, questionsJson = request.questionsJson)
    }

    fun pendingQuestion(sessionId: String): PendingQuestionRecord? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, session_id, request_json
                FROM user_questions
                WHERE session_id = ? AND status = 'PENDING' AND expires_at > now()
                ORDER BY created_at DESC
                LIMIT 1
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.executeQuery().use { result ->
                    return if (result.next()) {
                        PendingQuestionRecord(
                            id = result.getObject("id").toString(),
                            sessionId = result.getObject("session_id").toString(),
                            questionsJson = result.getString("request_json"),
                        )
                    } else null
                }
            }
        }
    }

    fun answerQuestion(questionId: String, answerJson: String): Boolean {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE user_questions
                SET answer_json = ?, status = 'ANSWERED', answered_at = now()
                WHERE id = ? AND status = 'PENDING'
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, answerJson)
                statement.setObject(2, UUID.fromString(questionId))
                return statement.executeUpdate() > 0
            }
        }
    }

    fun expireQuestion(questionId: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE user_questions SET status = 'EXPIRED' WHERE id = ? AND status = 'PENDING'",
            ).use { statement ->
                statement.setObject(1, UUID.fromString(questionId))
                statement.executeUpdate()
            }
        }
    }

    fun createPlanApproval(request: CreatePlanApproval): PendingPlanApprovalRecord {
        val id = UUID.randomUUID().toString()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO plan_approvals (id, session_id, turn_id, reason, status)
                VALUES (?, ?, ?, ?, 'PENDING')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(id))
                statement.setObject(2, UUID.fromString(request.sessionId))
                statement.setObject(3, UUID.fromString(request.turnId))
                statement.setString(4, request.reason)
                statement.executeUpdate()
            }
        }
        return PendingPlanApprovalRecord(id, request.sessionId, request.reason)
    }

    fun pendingPlanApproval(sessionId: String): PendingPlanApprovalRecord? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT id, session_id, reason
                FROM plan_approvals
                WHERE session_id = ? AND status = 'PENDING'
                ORDER BY created_at DESC
                LIMIT 1
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.fromString(sessionId))
                statement.executeQuery().use { result ->
                    return if (result.next()) {
                        PendingPlanApprovalRecord(
                            id = result.getObject("id").toString(),
                            sessionId = result.getObject("session_id").toString(),
                            reason = result.getString("reason"),
                        )
                    } else null
                }
            }
        }
    }

    fun decidePlanApproval(approvalId: String, decision: String): Boolean {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE plan_approvals
                SET status = 'DECIDED', decision = ?, decided_at = now()
                WHERE id = ? AND status = 'PENDING'
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, decision)
                statement.setObject(2, UUID.fromString(approvalId))
                return statement.executeUpdate() > 0
            }
        }
    }
}
