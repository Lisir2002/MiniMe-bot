package com.minibot.control.session

interface SessionStore {
    fun ensureDefaultWorkspace(profileId: String): String

    fun createSession(
        profileId: String,
        workspaceId: String?,
        title: String,
        modelBindingId: String? = null,
    ): SessionRecord

    /** 创建子代理会话；父会话必须存在，root 沿父会话继承。 */
    fun createSubagentSession(
        profileId: String,
        workspaceId: String?,
        title: String,
        modelBindingId: String?,
        parentSessionId: String,
        subagentType: String?,
    ): SessionRecord

    /** 某个父会话下的直接子代理，按创建时间正序。 */
    fun listSubagentSessions(parentSessionId: String): List<SessionRecord>

    /** 更新子代理运行状态。 */
    fun updateSubagentState(sessionId: String, state: String)

    /** 当前 profile 下仍在运行的子代理数量，用于并发名额。 */
    fun countRunningSubagents(profileId: String): Int

    /** 改写会话绑定的模型；null 表示解除绑定。 */
    fun updateModelBinding(sessionId: String, modelBindingId: String?)

    /** 改写专用压缩模型绑定；null 表示跟随聊天模型。 */
    fun updateCompactionModelBinding(sessionId: String, modelBindingId: String?)

    /** 改写会话标题；返回 null 表示会话不存在。 */
    fun updateSessionTitle(sessionId: String, title: String): SessionRecord?

    /** 置顶/取消置顶；返回 null 表示会话不存在。 */
    fun updateSessionPinned(sessionId: String, pinned: Boolean): SessionRecord?

    /** 删除会话及其消息、事件、审批；会话不存在返回 false。 */
    fun deleteSession(sessionId: String): Boolean

    fun listSessions(): List<SessionRecord>

    /** 会话 id -> 未结束轮次的状态，用于列表页显示「运行中 / 待审批」。 */
    fun activeTurnStatuses(): Map<String, String>

    /** 当前有 PENDING 审批的会话 id。 */
    fun sessionsWithPendingApproval(): Set<String>

    fun findSession(sessionId: String): SessionRecord?

    fun findTurn(turnId: String): TurnRecord?

    fun findTurnByClientMessageId(sessionId: String, clientMessageId: String): TurnRecord?

    fun createTurn(
        sessionId: String,
        clientMessageId: String,
        content: String,
        contentJson: String,
        attachmentsJson: String = "[]",
    ): TurnCreation

    fun listQueuedTurns(): List<TurnRecord>

    /** 全服务器正在执行的轮次数（RUNNING / WAITING_RUNTIME），用于排队提示。 */
    fun countActiveTurns(): Int

    fun listTurns(sessionId: String): List<TurnRecord>

    fun updateTurnStatus(
        turnId: String,
        status: TurnStatus,
        errorCode: String? = null,
        errorMessage: String? = null,
    ): TurnRecord?

    fun cancelQueuedTurn(sessionId: String, turnId: String): TurnRecord?

    /** 取消排队中、运行中或待审批的轮次；终态轮次不受影响，返回 null。 */
    fun cancelActiveTurn(sessionId: String, turnId: String): TurnRecord?

    fun createMessage(
        sessionId: String,
        turnId: String?,
        role: String,
        content: String,
        contentJson: String,
        messageId: String? = null,
    ): MessageRecord

    fun updateMessageContent(messageId: String, content: String): MessageRecord?

    fun updateMessageContentJson(messageId: String, contentJson: String): MessageRecord?

    fun latestMessages(sessionId: String, limit: Int): List<MessageRecord>

    /** 会话全部消息，按插入顺序正序；压缩与重建模型上下文使用。 */
    fun allMessages(sessionId: String): List<MessageRecord>

    /** 最新一次成功压缩检查点；没有则为 null。 */
    fun latestCompaction(sessionId: String): SessionCompaction?

    /**
     * 追加一个压缩检查点。expectedLatestId 是开始摘要时看到的最新检查点 id，
     * 提交时不一致说明另一路已经压缩过，本次放弃，避免摘要链错乱。
     */
    fun insertCompaction(
        sessionId: String,
        summary: String,
        coversMessage: MessageRecord,
        coveredMessageCount: Int,
        tokensBefore: Int,
        tokensAfter: Int,
        summaryTokens: Int,
        expectedLatestId: String?,
    ): SessionCompaction

    /** 只保留最近 [keep] 个检查点，避免无限增长。 */
    fun pruneCompactions(sessionId: String, keep: Int)

    /** 改写会话模式与进入 PLAN 前的模式。 */
    fun updateSessionMode(sessionId: String, mode: String, modeBeforePlan: String?)

    /** 会话当前待办，按 position 正序。 */
    fun listTodos(sessionId: String): List<TodoItemRecord>

    /** 用完整快照替换会话待办；同一 subject 保留原 id。 */
    fun replaceTodos(sessionId: String, items: List<TodoDraft>): List<TodoItemRecord>

    fun appendEvent(
        sessionId: String,
        turnId: String?,
        messageId: String?,
        type: String,
        payloadJson: String,
    ): StoredEvent

    fun appendEvents(
        sessionId: String,
        events: List<NewEvent>,
    ): List<StoredEvent>

    fun listEvents(sessionId: String, afterSeq: Long, limit: Int): List<StoredEvent>

    /** 重启后把还能续跑的活跃轮次改回 QUEUED，返回被重新排队的轮次。 */
    /**
     * 抢占回合执行租约。
     *
     * 同一个回合只允许一个执行者：滚动重启时新旧进程会同时看到"这个回合并未结束"，
     * 没有租约就会各自跑一遍，产生两份模型计费、两次文件写入和两个审批请求。
     * 默认实现直接放行，只有落库的实现才提供真正的互斥。
     */
    fun acquireTurnLease(turnId: String, owner: String, ttlSeconds: Long): Boolean = true

    /** 续租；返回 false 表示租约已经被别人拿走，当前执行者应尽快收手。 */
    fun renewTurnLease(turnId: String, owner: String, ttlSeconds: Long): Boolean = true

    fun releaseTurnLease(turnId: String, owner: String) {}

    /** 清理本机遗留的租约；进程重启后旧租约的持有者已经不在了。 */
    fun clearLocalTurnLeases(ownerPrefix: String): Int = 0

    fun requeueRecoverableTurns(): List<TurnRecord>

    /** 续跑次数已经用完的活跃轮次落成 INTERRUPTED。 */
    fun interruptUnrecoverableTurns(): List<TurnRecord>

    fun saveCheckpoint(turnId: String, sessionId: String, payloadJson: String): TurnCheckpoint

    fun findCheckpoint(turnId: String): TurnCheckpoint?

    fun deleteCheckpoint(turnId: String)
}
