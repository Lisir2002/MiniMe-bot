package com.minibot.control.session

import com.minibot.control.container.ContainerSummary
import kotlinx.serialization.Serializable
import java.time.Instant

enum class TurnStatus {
    QUEUED,
    WAITING_RUNTIME,
    RUNNING,
    WAITING_APPROVAL,
    COMPLETED,
    FAILED,
    INTERRUPTED,
    CANCELLED,
}

@Serializable
data class SessionRecord(
    val id: String,
    val profileId: String,
    val workspaceId: String?,
    /** 工作区在容器内的根路径，例如 `/workspace/cloud-file`；旧会话为空时按 `/workspace` 处理。 */
    val workspacePath: String? = null,
    val title: String,
    val modelBindingId: String?,
    val lastSeq: Long,
    val createdAt: String,
    val updatedAt: String,
    /** 列表页用的活跃轮次状态；没有在跑的轮次时为 null。 */
    val activeTurnStatus: String? = null,
    /** 该会话是否有等待用户决定的审批，列表里画一个提示点。 */
    val pendingApproval: Boolean = false,
    /** 本会话最近一条排队轮次在全队列中的位次（从 1 开始）；没有排队时为 null。 */
    val queuePosition: Int? = null,
    /** 全队列等待中的轮次总数，用来显示「第 1 / 共 3 位」。 */
    val queueTotal: Int = 0,
    /** 全服务器正在执行的轮次数，排队时用于说明「前面还有谁在跑」。 */
    val activeTurns: Int = 0,
    /** 是否置顶；置顶会话排在列表最前。 */
    val pinned: Boolean = false,
    /** 子代理会话的父会话；顶层会话为 null。 */
    val parentSessionId: String? = null,
    /** 会话树根；顶层会话等于自己的 id。 */
    val rootSessionId: String? = null,
    /** 0=主会话，1=子代理；当前只允许一层，禁止嵌套。 */
    val subagentDepth: Int = 0,
    /** 子代理定义名；通用子代理为 null。 */
    val subagentType: String? = null,
    /** 子代理运行状态：running / completed / failed / stopped。 */
    val subagentState: String? = null,
    /** 可选的专用压缩模型绑定；为空时跟随当前聊天模型。 */
    val compactionModelBindingId: String? = null,
    /** 云端会话模式：BUILD / PLAN。 */
    val mode: String = "BUILD",
    /** 进入 PLAN 前的模式，退出获批后恢复。 */
    val modeBeforePlan: String? = null,
)

@Serializable
data class TurnRecord(
    val id: String,
    val sessionId: String,
    val clientMessageId: String?,
    val status: TurnStatus,
    val queueOrder: Long,
    val createdSeq: Long?,
    val createdAt: String,
    val startedAt: String?,
    val finishedAt: String?,
    val errorCode: String?,
    val errorMessage: String?,
)

@Serializable
data class MessageRecord(
    val id: String,
    val sessionId: String,
    val turnId: String?,
    val role: String,
    val content: String,
    val contentJson: String,
    val createdAt: String,
    /** 会话内单调递增的插入顺序，用于压缩截断与事件回放稳定排序。 */
    val seq: Long = 0,
)

/**
 * 一次成功的上下文压缩检查点。
 *
 * 只记录摘要和覆盖到哪条消息，不修改被覆盖的历史；下一轮构造模型上下文时
 * 取「摘要 + coversSeq 之后的消息」，原始消息仍保留给 UI、搜索和回溯。
 */
data class SessionCompaction(
    val id: String,
    val sessionId: String,
    val summary: String,
    val coversMessageId: String?,
    val coversSeq: Long,
    val coveredMessageCount: Int,
    val tokensBefore: Int,
    val tokensAfter: Int,
    val summaryTokens: Int,
    val createdAt: String,
)

@Serializable
data class StoredEvent(
    val id: String,
    val sessionId: String,
    val seq: Long,
    val turnId: String?,
    val messageId: String?,
    val type: String,
    val payloadJson: String,
    val createdAt: String,
)

data class TurnCheckpoint(
    val turnId: String,
    val sessionId: String,
    val payloadJson: String,
    val createdAt: String,
    val updatedAt: String,
)

class TurnSuspended(
    val turnId: String,
    val approvalId: String?,
) : RuntimeException("Turn is waiting for approval")

data class NewEvent(
    val turnId: String?,
    val messageId: String?,
    val type: String,
    val payloadJson: String,
)

data class TurnCreation(
    val turn: TurnRecord,
    val userMessage: MessageRecord?,
    val events: List<StoredEvent>,
)

@Serializable
data class SessionSnapshot(
    val session: SessionRecord,
    val currentTurn: TurnRecord?,
    val queue: List<TurnRecord>,
    val messages: List<MessageRecord>,
    val lastSeq: Long,
    val pendingApprovals: List<String>,
    val container: ContainerSummary?,
    val modelBindingId: String?,
    /** 当前绑定解析后的模型名；会话本身只存绑定 ID，客户端标题栏需要这个名称。 */
    val model: String? = null,
    val todos: List<TodoItemRecord> = emptyList(),
    val pendingQuestion: PendingQuestionRecord? = null,
    val pendingPlanApproval: PendingPlanApprovalRecord? = null,
)

@Serializable
data class PendingQuestionRecord(
    val id: String,
    val sessionId: String,
    val questionsJson: String,
)

@Serializable
data class PendingPlanApprovalRecord(
    val id: String,
    val sessionId: String,
    val reason: String,
)

@Serializable
data class TodoItemRecord(
    val id: String,
    val subject: String,
    val description: String = "",
    val status: String = "pending",
    val priority: Int = 0,
    val order: Int = 0,
)

@Serializable
data class CreateSessionRequest(
    val profileId: String,
    val title: String,
    val workspaceId: String? = null,
    val modelBindingId: String? = null,
)

/**
 * 用户消息附件，和 App 本地的附件结构一一对应。
 * [path] 是工作区内的相对路径（例如 `.minibot/attachments/a.png`），
 * 模型与工具看到的是会话工作区根拼接后的容器路径。
 */
@Serializable
data class TurnAttachment(
    val name: String = "",
    val path: String = "",
    val mimeType: String = "",
    val sizeBytes: Long = 0,
    val isImage: Boolean = false,
)

@Serializable
data class CreateTurnRequest(
    val clientMessageId: String,
    val content: String,
    val attachments: List<TurnAttachment> = emptyList(),
    /** 创建子代理首轮时不把 prompt 自动改写成标题。 */
    val skipTitleUpdate: Boolean = false,
)

/** 会话局部更新：字段为 null 表示不改。 */
@Serializable
data class UpdateSessionRequest(
    val title: String? = null,
    val pinned: Boolean? = null,
)

@Serializable
data class SessionSummary(
    val id: String,
    val profileId: String,
    val workspaceId: String?,
    val title: String,
    val lastSeq: Long,
    val createdAt: String,
    val updatedAt: String,
    /** 列表页运行态：QUEUED / WAITING_RUNTIME / RUNNING / WAITING_APPROVAL，空闲为 null。 */
    val activeTurnStatus: String? = null,
    /** 是否有等待用户决定的审批。 */
    val pendingApproval: Boolean = false,
    /** 最靠前的排队轮次位次（从 1 开始）；没有排队时为 null。 */
    val queuePosition: Int? = null,
    /** 全队列等待中的轮次总数。 */
    val queueTotal: Int = 0,
    /** 全服务器正在执行的轮次数。 */
    val activeTurns: Int = 0,
    /** 是否置顶；置顶会话排在列表最前。 */
    val pinned: Boolean = false,
    /** 子代理会话的父会话；顶层会话为 null。 */
    val parentSessionId: String? = null,
    /** 会话树根；顶层会话等于自己的 id。 */
    val rootSessionId: String? = null,
    /** 0=主会话，1=子代理；当前只允许一层，禁止嵌套。 */
    val subagentDepth: Int = 0,
    /** 子代理定义名；通用子代理为 null。 */
    val subagentType: String? = null,
    /** 子代理运行状态：running / completed / failed / stopped。 */
    val subagentState: String? = null,
    /** 云端会话模式：BUILD / PLAN。 */
    val mode: String = "BUILD",
    /** 进入 PLAN 前的模式，退出获批后恢复。 */
    val modeBeforePlan: String? = null,
)

fun SessionRecord.toSummary(): SessionSummary = SessionSummary(
    id = id,
    profileId = profileId,
    workspaceId = workspaceId,
    title = title,
    lastSeq = lastSeq,
    createdAt = createdAt,
    updatedAt = updatedAt,
    activeTurnStatus = activeTurnStatus,
    pendingApproval = pendingApproval,
    queuePosition = queuePosition,
    queueTotal = queueTotal,
    activeTurns = activeTurns,
    pinned = pinned,
    parentSessionId = parentSessionId,
    rootSessionId = rootSessionId,
    subagentDepth = subagentDepth,
    subagentType = subagentType,
    subagentState = subagentState,
)

fun nowString(): String = Instant.now().toString()
