package com.minibot.kernel

/**
 * 云端与本地共用的轮次状态与事件名。
 *
 * 这一层刻意只用字符串常量，不绑定任何一端的状态类：控制面有自己的 `TurnStatus` 枚举，
 * App 侧只把状态当字符串消费。共享的是「名字」和「合法流转」，不是类型定义，
 * 这样两边编出来的产物都不会互相牵制。
 */
object TurnStates {
    const val QUEUED = "QUEUED"
    const val WAITING_RUNTIME = "WAITING_RUNTIME"
    const val RUNNING = "RUNNING"
    const val WAITING_APPROVAL = "WAITING_APPROVAL"
    const val COMPLETED = "COMPLETED"
    const val FAILED = "FAILED"
    const val INTERRUPTED = "INTERRUPTED"
    const val CANCELLED = "CANCELLED"

    /** 还没结束、用户还能停止的状态。 */
    val active = setOf(QUEUED, WAITING_RUNTIME, RUNNING, WAITING_APPROVAL)

    fun isActive(status: String): Boolean = status in active
    fun isTerminal(status: String): Boolean = status !in active
}

/** 事件类型：控制面写进事件表、App 折进聊天流，两端必须用同一套名字。 */
object TurnEventTypes {
    const val TURN_CREATED = "turn.created"
    const val TURN_STARTED = "turn.started"
    const val TURN_WAITING_APPROVAL = "turn.waiting_approval"
    const val TURN_COMPLETED = "turn.completed"
    const val TURN_FAILED = "turn.failed"
    const val TURN_INTERRUPTED = "turn.interrupted"
    const val TURN_RECOVERED = "turn.recovered"

    const val MESSAGE_DELTA = "message.delta"
    const val MESSAGE_COMPLETED = "message.completed"

    /** 工具参数仍在流式生成（如 writeFile 的整份内容），用于提前展示准备进度。 */
    const val TOOL_PREPARING = "tool.preparing"
    const val TOOL_STARTED = "tool.started"
    const val TOOL_OUTPUT = "tool.output"
    const val TOOL_COMPLETED = "tool.completed"
    const val TOOL_FAILED = "tool.failed"
    const val TOOL_CANCELLED = "tool.cancelled"

    const val APPROVAL_REQUESTED = "approval.requested"
    const val APPROVAL_RESOLVED = "approval.resolved"

    /** 会话标题被改写（首条消息派生或轮次结束后精修）。 */
    const val SESSION_RENAMED = "session.renamed"

    /** 上下文压缩进度；只用于观测，不改变聊天记录的可见内容。 */
    const val CONTEXT_COMPACTION_STARTED = "context.compaction.started"
    const val TODO_UPDATED = "todo.updated"
    const val CONTEXT_COMPACTION_FINISHED = "context.compaction.finished"
    const val CONTEXT_COMPACTION_FAILED = "context.compaction.failed"
}

/**
 * 轮次状态机。
 *
 * 只负责回答「这个跃迁合不合法」，不负责落库、发事件或调模型。
 * 目前控制面用它做启动恢复与取消前的合法性校验，App 用它判断快照状态能否继续停止。
 */
object TurnStateMachine {
    private val allowed: Map<String, Set<String>> = mapOf(
        TurnStates.QUEUED to setOf(
            TurnStates.WAITING_RUNTIME,
            TurnStates.RUNNING,
            TurnStates.CANCELLED,
            TurnStates.INTERRUPTED,
        ),
        TurnStates.WAITING_RUNTIME to setOf(
            TurnStates.RUNNING,
            TurnStates.QUEUED,
            TurnStates.CANCELLED,
            TurnStates.INTERRUPTED,
        ),
        TurnStates.RUNNING to setOf(
            TurnStates.WAITING_APPROVAL,
            TurnStates.COMPLETED,
            TurnStates.FAILED,
            TurnStates.INTERRUPTED,
            TurnStates.CANCELLED,
        ),
        TurnStates.WAITING_APPROVAL to setOf(
            TurnStates.RUNNING,
            TurnStates.QUEUED,
            TurnStates.FAILED,
            TurnStates.INTERRUPTED,
            TurnStates.CANCELLED,
        ),
        TurnStates.COMPLETED to emptySet(),
        TurnStates.FAILED to emptySet(),
        TurnStates.INTERRUPTED to emptySet(),
        TurnStates.CANCELLED to emptySet(),
    )

    fun canTransition(from: String, to: String): Boolean {
        if (from == to) return true
        return allowed[from]?.contains(to) == true
    }

    fun requireTransition(from: String, to: String) {
        if (!canTransition(from, to)) {
            throw IllegalStateException("Illegal turn transition: $from -> $to")
        }
    }

    /** 进入某个状态时应该补发哪条事件；没有对应事件返回 null。 */
    fun eventFor(status: String): String? = when (status) {
        TurnStates.WAITING_APPROVAL -> TurnEventTypes.TURN_WAITING_APPROVAL
        TurnStates.COMPLETED -> TurnEventTypes.TURN_COMPLETED
        TurnStates.FAILED -> TurnEventTypes.TURN_FAILED
        TurnStates.INTERRUPTED -> TurnEventTypes.TURN_INTERRUPTED
        else -> null
    }
}

/**
 * 模型/工具循环的终止策略。
 *
 * 本地容器里的循环没有步数上限，云端要完全一致：`limit <= 0` 表示不设上限，
 * 正数只作为运维兜底（例如排查失控循环时临时收紧）。
 */
object LoopPolicy {
    fun shouldContinue(step: Int, limit: Int): Boolean = limit <= 0 || step < limit
}
