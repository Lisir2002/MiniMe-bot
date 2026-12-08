package com.minibot.control.tool

import com.minibot.control.session.SessionStore
import com.minibot.control.session.TodoDraft
import com.minibot.control.session.TodoItemRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class TodoRequest(
    val itemsJson: String,
)

data class TodoOutcome(
    val data: String,
)

/**
 * 云端待办：模型每次提交完整 items 快照，控制面按 subject 保留旧 id 后整表替换。
 * 语义与本地 TodoTool 一致，UI 直接复用本地 TodoCard。
 */
class CloudTodoService(private val store: SessionStore) {
    private val json = Json { ignoreUnknownKeys = true }

    fun replace(sessionId: String, request: TodoRequest): TodoOutcome {
        val element = runCatching { json.parseToJsonElement(request.itemsJson) }.getOrNull()
            ?: throw ToolException("invalid_arguments", "items 必须是 JSON 数组")
        val array = element as? JsonArray
            ?: throw ToolException("invalid_arguments", "items 必须是 JSON 数组")
        if (array.size > 200) throw ToolException("invalid_arguments", "待办最多 200 条")

        val drafts = array.mapIndexed { index, raw ->
            val obj = raw as? JsonObject
                ?: throw ToolException("invalid_arguments", "第 ${index + 1} 条待办必须是对象")
            val subject = obj["subject"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (subject.isBlank()) {
                throw ToolException("invalid_arguments", "第 ${index + 1} 条待办缺少 subject")
            }
            if (subject.length > 500) {
                throw ToolException("invalid_arguments", "第 ${index + 1} 条待办 subject 过长")
            }
            val status = obj["status"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: "pending"
            if (status !in STATUSES) {
                throw ToolException("invalid_arguments", "第 ${index + 1} 条待办 status 只能是 pending/in_progress/completed")
            }
            TodoDraft(
                subject = subject,
                description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                status = status,
                priority = obj["priority"]?.jsonPrimitive?.intOrNull ?: 0,
            )
        }
        val records = store.replaceTodos(sessionId, drafts)
        return TodoOutcome(toJson(records))
    }

    fun list(sessionId: String): TodoOutcome = TodoOutcome(toJson(store.listTodos(sessionId)))

    private fun toJson(records: List<TodoItemRecord>): String {
        val items = buildJsonArray {
            records.forEach { item ->
                add(buildJsonObject {
                    put("id", item.id)
                    put("subject", item.subject)
                    put("description", item.description)
                    put("status", item.status)
                    put("priority", item.priority)
                    put("order", item.order)
                })
            }
        }
        return buildJsonObject {
            put("total", records.size)
            put("completed", records.count { it.status == "completed" })
            put("items", items)
        }.toString()
    }

    private companion object {
        val STATUSES = setOf("pending", "in_progress", "completed")
    }
}
