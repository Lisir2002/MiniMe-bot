package com.minibot.control.tool

import com.minibot.control.session.CloudInteractionStore
import com.minibot.control.session.CreatePlanApproval
import com.minibot.control.session.CreateQuestion
import com.minibot.control.session.EventStore
import com.minibot.control.session.SessionRecord
import com.minibot.control.session.SessionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

data class AskQuestionRequest(val questionsJson: String)
data class PlanModeRequest(val action: String, val reason: String)
data class PlanDecisionRequest(val approvalId: String, val approve: Boolean)

@kotlinx.serialization.Serializable
data class QuestionAnswer(
    val question: String,
    val selected: List<String> = emptyList(),
    val customText: String? = null,
)

data class AskOutcome(val text: String)

/**
 * 云端问答与计划审查。工具等待在内存 CompletableDeferred 上完成，
 * 请求本身落库，App 断线重连后仍能从快照看到待决项。
 */
class CloudInteractionService(
    private val store: CloudInteractionStore,
    private val sessions: SessionStore,
    private val events: EventStore,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val waitingQuestions = ConcurrentHashMap<String, CompletableDeferred<List<QuestionAnswer>>>()
    private val waitingPlans = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    suspend fun ask(session: SessionRecord, turnId: String, request: AskQuestionRequest): AskOutcome {
        val questions = validateQuestions(request.questionsJson)
        val record = store.createQuestion(
            CreateQuestion(
                sessionId = session.id,
                turnId = turnId,
                questionsJson = questions.toString(),
                expiresAt = Instant.now().plusSeconds(QUESTION_TIMEOUT_SECONDS + 60),
            ),
        )
        events.append(
            sessionId = session.id,
            turnId = turnId,
            messageId = null,
            type = "question.asked",
            payloadJson = buildJsonObject {
                put("questionId", record.id)
                put("sessionId", session.id)
                put("questions", questions)
            }.toString(),
        )
        val decision = CompletableDeferred<List<QuestionAnswer>>()
        waitingQuestions[record.id] = decision
        val answers = try {
            withTimeoutOrNull(QUESTION_TIMEOUT_SECONDS * 1000) { decision.await() }
        } finally {
            waitingQuestions.remove(record.id)
        }
        if (answers == null) {
            store.expireQuestion(record.id)
            events.append(
                sessionId = session.id,
                turnId = turnId,
                messageId = null,
                type = "question.closed",
                payloadJson = buildJsonObject { put("questionId", record.id) }.toString(),
            )
            throw ToolException("question_timeout", "用户未在时限内回答问题")
        }
        val text = buildString {
            if (answers.isEmpty()) {
                append("用户未选择预设选项，将补充说明。请根据用户后续补充的内容继续。")
            } else {
                answers.forEach { answer ->
                    append("「${answer.question}」= ")
                    val parts = buildList {
                        addAll(answer.selected)
                        answer.customText?.takeIf { it.isNotBlank() }?.let { add("其他：$it") }
                    }
                    append(if (parts.isEmpty()) "（未选择）" else parts.joinToString("、"))
                    append("\n")
                }
            }
        }.trim()
        return AskOutcome(text)
    }

    fun currentMode(sessionId: String): String =
        sessions.findSession(sessionId)?.mode ?: "BUILD"

    fun answerQuestion(sessionId: String, questionId: String, answers: List<QuestionAnswer>): Boolean {
        val decision = waitingQuestions[questionId] ?: return false
        val answerJson = JsonArray(answers.map { answer ->
            buildJsonObject {
                put("question", answer.question)
                put("selected", JsonArray(answer.selected.map(::JsonPrimitive)))
                answer.customText?.let { put("customText", it) }
            }
        }).toString()
        if (!store.answerQuestion(questionId, answerJson)) return false
        events.append(
            sessionId = sessionId,
            turnId = null,
            messageId = null,
            type = "question.answered",
            payloadJson = buildJsonObject {
                put("questionId", questionId)
                put("answers", JsonArray(answers.map { answer ->
                    buildJsonObject {
                        put("question", answer.question)
                        put("selected", JsonArray(answer.selected.map(::JsonPrimitive)))
                        answer.customText?.let { put("customText", it) }
                    }
                }))
            }.toString(),
        )
        decision.complete(answers)
        return true
    }

    fun enterPlan(session: SessionRecord, turnId: String, request: PlanModeRequest) {
        val current = sessions.findSession(session.id) ?: session
        if (current.mode == "PLAN") return
        sessions.updateSessionMode(session.id, "PLAN", current.mode)
        events.append(
            sessionId = session.id,
            turnId = turnId,
            messageId = null,
            type = "session.mode.updated",
            payloadJson = buildJsonObject {
                put("mode", "PLAN")
                put("reason", request.reason)
            }.toString(),
        )
    }

    suspend fun exitPlan(session: SessionRecord, turnId: String, request: PlanModeRequest): String {
        val current = sessions.findSession(session.id) ?: session
        if (current.mode != "PLAN") throw ToolException("not_in_plan", "当前会话不在 PLAN 模式")
        val approval = store.createPlanApproval(
            CreatePlanApproval(session.id, turnId, request.reason.trim()),
        )
        events.append(
            sessionId = session.id,
            turnId = turnId,
            messageId = null,
            type = "plan.approval.requested",
            payloadJson = buildJsonObject {
                put("approvalId", approval.id)
                put("sessionId", session.id)
                put("reason", approval.reason)
            }.toString(),
        )
        val decision = CompletableDeferred<Boolean>()
        waitingPlans[approval.id] = decision
        val approved = try {
            withTimeoutOrNull(PLAN_TIMEOUT_SECONDS * 1000) { decision.await() }
        } finally {
            waitingPlans.remove(approval.id)
        }
        if (approved == null) {
            store.decidePlanApproval(approval.id, "EXPIRED")
            throw ToolException("plan_timeout", "用户未在时限内审查计划")
        }
        if (approved) {
            val target = current.modeBeforePlan?.takeIf { it == "BUILD" || it == "AUTO" } ?: "BUILD"
            sessions.updateSessionMode(session.id, target, current.modeBeforePlan)
            events.append(
                sessionId = session.id,
                turnId = turnId,
                messageId = null,
                type = "plan.approval.resolved",
                payloadJson = buildJsonObject {
                    put("approvalId", approval.id)
                    put("decision", "approve")
                }.toString(),
            )
            events.append(
                sessionId = session.id,
                turnId = turnId,
                messageId = null,
                type = "session.mode.updated",
                payloadJson = buildJsonObject { put("mode", target) }.toString(),
            )
            return "计划已获批准，已退出 PLAN 模式，可以开始执行。"
        } else {
            sessions.updateSessionMode(session.id, "PLAN", current.modeBeforePlan)
            events.append(
                sessionId = session.id,
                turnId = turnId,
                messageId = null,
                type = "plan.approval.resolved",
                payloadJson = buildJsonObject {
                    put("approvalId", approval.id)
                    put("decision", "refine")
                }.toString(),
            )
            throw ToolException("mode_switch_rejected", "用户要求继续完善计划，仍停留在 PLAN 模式")
        }
    }

    fun resolvePlan(sessionId: String, approvalId: String, approve: Boolean): Boolean {
        val decision = waitingPlans[approvalId] ?: return false
        if (!store.decidePlanApproval(approvalId, if (approve) "APPROVE" else "REFINE")) return false
        decision.complete(approve)
        return true
    }

    private fun validateQuestions(raw: String): JsonArray {
        val array = runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull()
            ?: throw ToolException("invalid_arguments", "questions 必须是数组")
        if (array.isEmpty() || array.size > 4) {
            throw ToolException("invalid_arguments", "一次需要 1-4 个问题")
        }
        array.forEachIndexed { index, element ->
            val obj = element as? JsonObject
                ?: throw ToolException("invalid_arguments", "第 ${index + 1} 个问题必须是对象")
            if (obj["question"]?.jsonPrimitive?.contentOrNull?.trim().isNullOrEmpty()) {
                throw ToolException("invalid_arguments", "第 ${index + 1} 个问题缺少 question")
            }
            val options = obj["options"] as? JsonArray
                ?: throw ToolException("invalid_arguments", "第 ${index + 1} 个问题缺少 options")
            if (options.size !in 2..4) {
                throw ToolException("invalid_arguments", "第 ${index + 1} 个问题需要 2-4 个选项")
            }
            options.forEach { option ->
                val opt = option as? JsonObject
                    ?: throw ToolException("invalid_arguments", "选项必须是对象")
                if (opt["label"]?.jsonPrimitive?.contentOrNull?.trim().isNullOrEmpty()) {
                    throw ToolException("invalid_arguments", "选项缺少 label")
                }
            }
        }
        return array
    }

    private companion object {
        const val QUESTION_TIMEOUT_SECONDS = 600L
        const val PLAN_TIMEOUT_SECONDS = 600L
    }
}

@kotlinx.serialization.Serializable
data class QuestionAnswerBody(val answers: List<QuestionAnswer>)

@kotlinx.serialization.Serializable
data class PlanDecisionBody(val approve: Boolean)
