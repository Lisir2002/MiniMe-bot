package com.mini.bot.feature.cloud.data

import com.mini.bot.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX
import com.minibot.kernel.TurnEventTypes
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 会话里的一屏内容：用户消息、助手消息、工具调用、审批请求和系统提示。 */
@Serializable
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
    /** 子代理里发起的审批：父会话靠这个字段标明是哪一路在等确认。 */
    val subagentTitle: String = "",
    /** 「始终允许」会记住的前缀；为空表示只能单次放行。 */
    val rememberablePatterns: List<String> = emptyList(),
    /** 不可记忆的原因（高危、命令无法静态判定等），面板上要如实显示。 */
    val rememberDisabledReason: String = "",
    /** 事件落库时刻；缺省 0 表示还不知道，展示时再兜底成当前时间。 */
    val createdAtMillis: Long = 0,
    /** 本轮这次模型调用的用量，只有助手消息有值；用于气泡下方统计。 */
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedInputTokens: Int = 0,
    /** 生成耗时与首字延迟，算「t/s」时用「耗时 - 首字延迟」做分母。 */
    val durationMillis: Int? = null,
    val ttfbMillis: Int? = null,
    /** 用户消息带的附件；助手和工具消息为空。 */
    val attachments: List<CloudMessageAttachment> = emptyList(),
    /** 工具输出达到服务端上限被截断：卡片要明确说明，不能让用户以为命令只回了这么多。 */
    val truncated: Boolean = false,
    /** 轮次失败的系统提示：要按错误条渲染，不能混进后台通知那种弱提示里。 */
    val isFailure: Boolean = false,
) {
    enum class Kind { User, Assistant, Tool, Approval, Notice, Compaction }
}

/**
 * 把控制面事件折叠成可渲染的列表。
 *
 * 事件按 seq 递增到达，重复 seq 直接忽略；刷新时用快照 + 全量事件重建，因此这里保持纯函数，
 * 不依赖任何 UI 状态。
 */
private const val PREPARING_PREFIX = "preparing-"

/**
 * 当前正在执行的工具名：优先取运行中的工具卡，其次取正在流式生成参数的那条。
 * 后台实时通知用它显示「正在写文件 / 正在执行命令」，而不是笼统的「正在思考」。
 */
internal fun List<CloudChatItem>.runningToolName(): String? =
    lastOrNull { it.kind == CloudChatItem.Kind.Tool && it.status == "RUNNING" }
        ?.toolName?.takeIf { it.isNotBlank() }
        ?: lastOrNull { it.id.startsWith(PREPARING_PREFIX) }
            ?.toolName?.takeIf { it.isNotBlank() }

class CloudChatReducer {

    fun apply(items: List<CloudChatItem>, event: CloudEvent): List<CloudChatItem> {
        val payload = event.payload ?: JsonObject(emptyMap())
        return when (event.type) {
            TurnEventTypes.MESSAGE_COMPLETED -> onMessageCompleted(items, event, payload)
            TurnEventTypes.MESSAGE_DELTA -> onDelta(items, event, payload)
            TurnEventTypes.TOOL_PREPARING -> onToolPreparing(items, event, payload)
            TurnEventTypes.TOOL_STARTED -> onToolStarted(items, event, payload)
            TurnEventTypes.TOOL_OUTPUT -> onToolOutput(items, event, payload)
            TurnEventTypes.TOOL_COMPLETED, TurnEventTypes.TOOL_FAILED -> onToolFinished(items, event, payload)
            TurnEventTypes.CONTEXT_COMPACTION_STARTED -> onCompactionStarted(items, event, payload)
            TurnEventTypes.CONTEXT_COMPACTION_FINISHED, TurnEventTypes.CONTEXT_COMPACTION_FAILED ->
                items.filterNot { it.kind == CloudChatItem.Kind.Compaction }
            TurnEventTypes.APPROVAL_REQUESTED -> onApprovalRequested(items, event, payload)
            TurnEventTypes.APPROVAL_RESOLVED -> onApprovalResolved(items, payload)
            // 轮次失败时先把半截的流式占位和「正在准备」提示收掉，否则界面会停在省略号上，
            // 看起来像还在生成。再把失败原因作为一条独立的错误提示接在末尾。
            TurnEventTypes.TURN_FAILED -> items.filterNot {
                it.streaming || it.id.startsWith(PREPARING_PREFIX)
            } + CloudChatItem(
                id = "failed-${event.seq}",
                kind = CloudChatItem.Kind.Notice,
                text = cloudModelFailureText(payload.string("message").orEmpty()),
                isFailure = true,
            )
            // 轮次收尾时把末条助手消息的时间推到 turn 结束：任务耗时按「用户发消息 → 轮次收工」算，
            // 只用 message.completed 的时刻会漏掉收尾动作占用的那一小段。
            TurnEventTypes.TURN_INTERRUPTED -> items
                .filterNot { it.id.startsWith(PREPARING_PREFIX) }
                .map { if (it.streaming) it.copy(streaming = false) else it }
            TurnEventTypes.TURN_COMPLETED -> {
                val finishedAt = event.createdAtMillis() ?: 0
                val tail = items.lastOrNull { it.kind == CloudChatItem.Kind.Assistant || it.kind == CloudChatItem.Kind.Tool }
                items.map {
                    if (it.id == tail?.id && finishedAt > 0 && it.createdAtMillis < finishedAt) {
                        it.copy(streaming = false, createdAtMillis = finishedAt)
                    } else if (it.streaming) {
                        it.copy(streaming = false)
                    } else {
                        it
                    }
                }
            }
            else -> items
        }
    }

    private fun JsonObject.parseAttachments(): List<CloudMessageAttachment> =
        runCatching {
            (this["attachments"] as? JsonArray)?.jsonArray?.mapNotNull { raw ->
                val item = runCatching { raw.jsonObject }.getOrNull() ?: return@mapNotNull null
                CloudMessageAttachment(
                    name = item.string("name").orEmpty(),
                    path = item.string("path").orEmpty(),
                    mimeType = item.string("mimeType").orEmpty(),
                    sizeBytes = item["sizeBytes"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0,
                    isImage = item["isImage"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true,
                )
            }.orEmpty()
        }.getOrDefault(emptyList())

    private fun onMessageCompleted(
        items: List<CloudChatItem>,
        event: CloudEvent,
        payload: JsonObject,
    ): List<CloudChatItem> {
        val role = payload.string("role").orEmpty()
        val messageId = payload.string("messageId") ?: "msg-${event.seq}"
        return when (role) {
            "user" -> {
                val content = payload.string("content").orEmpty()
                if (content.startsWith(BACKGROUND_NOTIFICATION_PREFIX)) {
                    items + CloudChatItem(
                        id = messageId,
                        kind = CloudChatItem.Kind.Notice,
                        text = content.removePrefix(BACKGROUND_NOTIFICATION_PREFIX).trim(),
                        createdAtMillis = event.createdAtMillis() ?: 0,
                    )
                } else {
                    items + CloudChatItem(
                        id = messageId,
                        kind = CloudChatItem.Kind.User,
                        text = content,
                        createdAtMillis = event.createdAtMillis() ?: 0,
                        attachments = payload.parseAttachments(),
                    )
                }
            }
            "assistant" -> {
                val content = payload.string("content").orEmpty()
                val calls = (payload["toolCalls"] as? JsonArray)?.jsonArray?.map { it.jsonObject } ?: emptyList()
                val usage = payload["usage"] as? JsonObject
                var next = items.filterNot { it.kind == CloudChatItem.Kind.Assistant && it.streaming }
                if (content.isNotBlank()) {
                    next = upsertAssistant(
                        items = next,
                        id = messageId,
                        text = content,
                        streaming = false,
                        createdAtMillis = event.createdAtMillis() ?: 0,
                        usage = usage,
                    )
                }
                val existingCalls = next.mapNotNull { it.toolCallId.takeIf(String::isNotBlank) }.toSet()
                calls.forEach { call ->
                    val callId = call.string("id").orEmpty()
                    if (callId.isNotBlank() && callId in existingCalls) return@forEach
                    val tool = call.string("name").orEmpty()
                    val command = toolCommand(call.string("arguments").orEmpty())
                    next = next + toolItem(callId, command, tool, event.createdAtMillis() ?: 0)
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
                createdAtMillis = event.createdAtMillis() ?: 0,
            )
        } else {
            items.map {
                if (it.id == streamingId) it.copy(text = it.text + delta) else it
            }
        }
    }

    /**
     * 工具参数流式生成阶段（典型是 writeFile 的整份文件内容）的进度提示。
     * 只放一条轻量通知，真正开始执行时由 [onToolStarted] 清掉，避免留下僵尸卡片。
     */
    private fun onToolPreparing(items: List<CloudChatItem>, event: CloudEvent, payload: JsonObject): List<CloudChatItem> {
        val tool = payload.string("tool").orEmpty()
        val chars = payload["chars"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        if (tool.isBlank() || chars < 512) return items
        val path = payload.string("path")
        val text = buildString {
            append("正在准备 ")
            append(tool)
            if (!path.isNullOrBlank()) {
                append("：")
                append(path)
            }
            append("（已生成 ")
            append(if (chars >= 1024) "${chars / 1024}k 字" else "$chars 字")
            append("）")
        }
        return items.filterNot { it.id.startsWith(PREPARING_PREFIX) } + CloudChatItem(
            id = PREPARING_PREFIX + event.seq,
            kind = CloudChatItem.Kind.Notice,
            text = text,
            toolName = tool,
            createdAtMillis = event.createdAtMillis() ?: 0,
        )
    }

    private fun onToolStarted(items: List<CloudChatItem>, event: CloudEvent, payload: JsonObject): List<CloudChatItem> {
        val callId = payload.string("callId").orEmpty().ifBlank { "tool-${event.seq}" }
        val command = payload.string("command").orEmpty()
        val risk = payload.string("risk").orEmpty()
        val tool = payload.string("tool").orEmpty()
        val cleaned = items.filterNot { it.id.startsWith(PREPARING_PREFIX) }
        val existing = cleaned.firstOrNull { it.toolCallId == callId }
        return if (existing == null) {
            cleaned + toolItem(callId, command, tool, event.createdAtMillis() ?: 0).copy(risk = risk)
        } else {
            cleaned.map {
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

    /**
     * 云端压缩是一次完整模型调用，会挡在首字之前十几秒；
     * 这里留一条状态行，让界面能说「正在整理上下文」而不是干等「正在思考」。
     */
    private fun onCompactionStarted(
        items: List<CloudChatItem>,
        event: CloudEvent,
        payload: JsonObject,
    ): List<CloudChatItem> = items.filterNot { it.kind == CloudChatItem.Kind.Compaction } + CloudChatItem(
        id = "compaction-${event.seq}",
        kind = CloudChatItem.Kind.Compaction,
        text = payload.string("estimatedTokens").orEmpty(),
        createdAtMillis = event.createdAtMillis() ?: 0,
    )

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
                    attachments = parseToolFiles(payload.string("stdoutPreview").orEmpty()),
                    truncated = payload["truncated"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true,
                )
            } else {
                item
            }
        }
    }

    /** 工具结构化结果里的 files 是工作区文件行，直接复用消息附件渲染。 */
    private fun parseToolFiles(stdoutPreview: String): List<CloudMessageAttachment> {
        if (!stdoutPreview.trimStart().startsWith("{")) return emptyList()
        return runCatching {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(stdoutPreview)
                .jsonObject["data"]?.jsonObject ?: return emptyList()
            (root["files"] as? JsonArray)?.jsonArray?.mapNotNull { raw ->
                val item = raw.jsonObject
                CloudMessageAttachment(
                    name = item.string("name").orEmpty(),
                    path = item.string("path").orEmpty(),
                    mimeType = item.string("mime_type").orEmpty(),
                    sizeBytes = item["size_bytes"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0,
                    isImage = item["is_image"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true,
                )
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun onApprovalRequested(
        items: List<CloudChatItem>,
        event: CloudEvent,
        payload: JsonObject,
    ): List<CloudChatItem> {
        val approvalId = payload.string("approvalId").orEmpty()
        // 审批卡片出现即代表参数已经生成完，"正在准备"那条提示到此为止。
        val cleaned = items.filterNot { it.id.startsWith(PREPARING_PREFIX) }
        if (cleaned.any { it.approvalId == approvalId && it.approvalId.isNotBlank() }) return cleaned
        return cleaned + CloudChatItem(
            id = "approval-${approvalId.ifBlank { event.seq.toString() }}",
            kind = CloudChatItem.Kind.Approval,
            text = payload.string("command").orEmpty(),
            risk = payload.string("risk").orEmpty(),
            toolName = payload.string("tool").orEmpty(),
            approvalId = approvalId,
            turnId = event.turnId.orEmpty(),
            subagentTitle = payload.string("subagentTitle").orEmpty(),
            rememberablePatterns = payload.stringList("rememberablePatterns"),
            rememberDisabledReason = payload.string("rememberDisabledReason").orEmpty(),
            status = "PENDING",
            createdAtMillis = event.createdAtMillis() ?: 0,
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
        createdAtMillis: Long = 0,
        usage: JsonObject? = null,
    ): List<CloudChatItem> {
        val existing = items.firstOrNull { it.id == id }
        val usageCopy: CloudChatItem.() -> CloudChatItem = {
            copy(
                inputTokens = usage?.int("inputTokens") ?: inputTokens,
                outputTokens = usage?.int("outputTokens") ?: outputTokens,
                cachedInputTokens = usage?.int("cachedInputTokens") ?: cachedInputTokens,
                durationMillis = usage?.int("durationMs") ?: durationMillis,
                ttfbMillis = usage?.int("ttfbMs") ?: ttfbMillis,
            )
        }
        return if (existing == null) {
            items + CloudChatItem(
                id = id,
                kind = CloudChatItem.Kind.Assistant,
                text = text,
                streaming = streaming,
                createdAtMillis = createdAtMillis,
            ).usageCopy()
        } else {
            items.map {
                if (it.id == id) {
                    it.copy(
                        text = text,
                        streaming = streaming,
                        createdAtMillis = createdAtMillis.takeIf { ts -> ts > 0 } ?: it.createdAtMillis,
                    ).usageCopy()
                } else {
                    it
                }
            }
        }
    }

    private fun toolItem(
        callId: String,
        command: String,
        tool: String,
        createdAtMillis: Long = 0,
    ): CloudChatItem =
        CloudChatItem(
            id = "tool-${callId.ifBlank { command.hashCode().toString() }}",
            kind = CloudChatItem.Kind.Tool,
            text = tool,
            toolName = tool,
            toolCallId = callId,
            command = command,
            status = "RUNNING",
            createdAtMillis = createdAtMillis,
        )

    private fun toolCommand(arguments: String): String {
        if (arguments.isBlank()) return ""
        return runCatching {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(arguments) as JsonObject
            obj.string("command").orEmpty()
        }.getOrDefault("")
    }

}
