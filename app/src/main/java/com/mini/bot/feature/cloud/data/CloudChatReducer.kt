package com.mini.bot.feature.cloud.data

import com.minibot.kernel.TurnEventTypes
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** 会话里的一屏内容：用户消息、助手消息、工具调用、审批请求和系统提示。 */
data class CloudChatItem(
    val id: String,
    val kind: Kind,
    val text: String = "",
    val streaming: Boolean = false,
    val toolCallId: String = "",
    val command: String = "",
    val output: String = "",
    val status: String = "",
    val risk: String = "",
    val toolName: String = "",
    val approvalId: String = "",
    val turnId: String = "",
) {
    enum class Kind { User, Assistant, Tool, Approval, Notice }
}

/**
 * 把控制面事件折叠成可渲染的列表。
 *
 * 事件按 seq 递增到达，重复 seq 直接忽略；刷新时用快照 + 全量事件重建，因此这里保持纯函数，
 * 不依赖任何 UI 状态。
 */
class CloudChatReducer {

    fun apply(items: List<CloudChatItem>, event: CloudEvent): List<CloudChatItem> {
        val payload = event.payload ?: JsonObject(emptyMap())
        return when (event.type) {
            TurnEventTypes.MESSAGE_COMPLETED -> onMessageCompleted(items, event, payload)
            TurnEventTypes.MESSAGE_DELTA -> onDelta(items, event, payload)
            TurnEventTypes.TOOL_STARTED -> onToolStarted(items, event, payload)
            TurnEventTypes.TOOL_OUTPUT -> onToolOutput(items, event, payload)
            TurnEventTypes.TOOL_COMPLETED, TurnEventTypes.TOOL_FAILED -> onToolFinished(items, event, payload)
            TurnEventTypes.APPROVAL_REQUESTED -> onApprovalRequested(items, event, payload)
            TurnEventTypes.APPROVAL_RESOLVED -> onApprovalResolved(items, payload)
            TurnEventTypes.TURN_FAILED -> items + CloudChatItem(
                id = "failed-${event.seq}",
                kind = CloudChatItem.Kind.Notice,
                text = cloudModelFailureText(payload.string("message").orEmpty()),
            )
            TurnEventTypes.TURN_COMPLETED -> items.map {
                if (it.streaming) it.copy(streaming = false) else it
            }
            else -> items
        }
    }

    private fun onMessageCompleted(
        items: List<CloudChatItem>,
        event: CloudEvent,
        payload: JsonObject,
    ): List<CloudChatItem> {
        val role = payload.string("role").orEmpty()
        val messageId = payload.string("messageId") ?: "msg-${event.seq}"
        return when (role) {
            "user" -> items + CloudChatItem(
                id = messageId,
                kind = CloudChatItem.Kind.User,
                text = payload.string("content").orEmpty(),
            )
            "assistant" -> {
                val content = payload.string("content").orEmpty()
                val calls = (payload["toolCalls"] as? JsonArray)?.jsonArray?.map { it.jsonObject } ?: emptyList()
                var next = items.filterNot { it.kind == CloudChatItem.Kind.Assistant && it.streaming }
                if (content.isNotBlank()) {
                    next = upsertAssistant(next, messageId, content, streaming = false)
                }
                val existingCalls = next.mapNotNull { it.toolCallId.takeIf(String::isNotBlank) }.toSet()
                calls.forEach { call ->
                    val callId = call.string("id").orEmpty()
                    if (callId.isNotBlank() && callId in existingCalls) return@forEach
                    val tool = call.string("name").orEmpty()
                    val command = toolCommand(call.string("arguments").orEmpty())
                    next = next + toolItem(callId, command, tool)
                }
                next
            }
            "tool" -> {
                val callId = payload.string("toolCallId").orEmpty()
                val content = payload.string("content").orEmpty()
                items.map { item ->
                    if (item.kind == CloudChatItem.Kind.Tool && item.toolCallId == callId) {
                        item.copy(output = item.output.ifBlank { content }, status = "DONE")
                    } else {
                        item
                    }
                }
            }
            else -> items
        }
    }

    private fun onDelta(items: List<CloudChatItem>, event: CloudEvent, payload: JsonObject): List<CloudChatItem> {
        val delta = payload.string("delta") ?: payload.string("text") ?: return items
        val streamingId = "stream-${event.turnId.orEmpty()}"
        val existing = items.firstOrNull { it.id == streamingId }
        return if (existing == null) {
            items + CloudChatItem(
                id = streamingId,
                kind = CloudChatItem.Kind.Assistant,
                text = delta,
                streaming = true,
                turnId = event.turnId.orEmpty(),
            )
        } else {
            items.map {
                if (it.id == streamingId) it.copy(text = it.text + delta) else it
            }
        }
    }

    private fun onToolStarted(items: List<CloudChatItem>, event: CloudEvent, payload: JsonObject): List<CloudChatItem> {
        val callId = payload.string("callId").orEmpty().ifBlank { "tool-${event.seq}" }
        val command = payload.string("command").orEmpty()
        val risk = payload.string("risk").orEmpty()
        val tool = payload.string("tool").orEmpty()
        val existing = items.firstOrNull { it.toolCallId == callId }
        return if (existing == null) {
            items + toolItem(callId, command, tool).copy(risk = risk)
        } else {
            items.map {
                if (it.toolCallId == callId) it.copy(risk = risk.ifBlank { it.risk }, command = it.command.ifBlank { command }) else it
            }
        }
    }

    private fun onToolOutput(items: List<CloudChatItem>, event: CloudEvent, payload: JsonObject): List<CloudChatItem> {
        val callId = payload.string("callId").orEmpty()
        val chunk = payload.string("chunk").orEmpty()
        if (chunk.isEmpty()) return items
        return items.map {
            if (it.kind == CloudChatItem.Kind.Tool && it.toolCallId == callId) {
                it.copy(output = it.output + chunk)
            } else {
                it
            }
        }
    }

    private fun onToolFinished(items: List<CloudChatItem>, event: CloudEvent, payload: JsonObject): List<CloudChatItem> {
        val callId = payload.string("callId").orEmpty()
        val status = if (event.type == "tool.failed") "FAILED" else "DONE"
        val exitCode = payload.string("exitCode")
        return items.map { item ->
            if (item.kind == CloudChatItem.Kind.Tool && item.toolCallId == callId) {
                item.copy(
                    status = status,
                    output = item.output.ifBlank {
                        payload.string("stdoutPreview").orEmpty() + payload.string("stderrPreview").orEmpty()
                    },
                    text = exitCode?.let { "exit $it" } ?: item.text,
                )
            } else {
                item
            }
        }
    }

    private fun onApprovalRequested(
        items: List<CloudChatItem>,
        event: CloudEvent,
        payload: JsonObject,
    ): List<CloudChatItem> {
        val approvalId = payload.string("approvalId").orEmpty()
        if (items.any { it.approvalId == approvalId && it.approvalId.isNotBlank() }) return items
        return items + CloudChatItem(
            id = "approval-${approvalId.ifBlank { event.seq.toString() }}",
            kind = CloudChatItem.Kind.Approval,
            text = payload.string("command").orEmpty(),
            risk = payload.string("risk").orEmpty(),
            toolName = payload.string("tool").orEmpty(),
            approvalId = approvalId,
            turnId = event.turnId.orEmpty(),
            status = "PENDING",
        )
    }

    private fun onApprovalResolved(items: List<CloudChatItem>, payload: JsonObject): List<CloudChatItem> {
        val approvalId = payload.string("approvalId").orEmpty()
        val decision = payload.string("decision").orEmpty()
        return items.map { item ->
            if (item.kind == CloudChatItem.Kind.Approval && item.approvalId == approvalId) {
                item.copy(status = if (decision == "reject") "REJECTED" else "APPROVED")
            } else {
                item
            }
        }
    }

    private fun upsertAssistant(
        items: List<CloudChatItem>,
        id: String,
        text: String,
        streaming: Boolean,
    ): List<CloudChatItem> {
        val existing = items.firstOrNull { it.id == id }
        return if (existing == null) {
            items + CloudChatItem(id = id, kind = CloudChatItem.Kind.Assistant, text = text, streaming = streaming)
        } else {
            items.map { if (it.id == id) it.copy(text = text, streaming = streaming) else it }
        }
    }

    private fun toolItem(callId: String, command: String, tool: String): CloudChatItem =
        CloudChatItem(
            id = "tool-${callId.ifBlank { command.hashCode().toString() }}",
            kind = CloudChatItem.Kind.Tool,
            text = tool,
            toolName = tool,
            toolCallId = callId,
            command = command,
            status = "RUNNING",
        )

    private fun toolCommand(arguments: String): String {
        if (arguments.isBlank()) return ""
        return runCatching {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(arguments) as JsonObject
            obj.string("command").orEmpty()
        }.getOrDefault("")
    }

}
