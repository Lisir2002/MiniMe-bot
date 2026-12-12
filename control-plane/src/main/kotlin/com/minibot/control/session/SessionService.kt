package com.minibot.control.session

import com.minibot.control.container.ContainerException
import com.minibot.control.container.ContainerService
import com.minibot.control.container.WorkspaceService
import com.minibot.control.model.ModelException
import com.minibot.control.model.ModelService
import com.minibot.control.tool.ApprovalService
import com.minibot.control.tool.ApprovalStatus
import com.minibot.kernel.TitlePolicy
import com.minibot.kernel.TurnEventTypes
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class SessionError(
    val code: String,
    val message: String,
    val status: Int,
)

class SessionException(val error: SessionError) : RuntimeException(error.message)

interface SessionOperations {
    fun createSession(request: CreateSessionRequest): SessionRecord
    fun listSessions(): List<SessionRecord>

    fun getSession(sessionId: String): SessionRecord
    fun snapshot(sessionId: String): SessionSnapshot
    fun createTurn(sessionId: String, request: CreateTurnRequest): TurnCreation
    /** 切换会话使用的模型绑定；下一轮生效，不中断进行中的轮次。 */
    fun setModelBinding(sessionId: String, modelBindingId: String?): SessionRecord

    /** 设置专用压缩模型；null 表示跟随聊天模型。 */
    fun setCompactionModelBinding(sessionId: String, modelBindingId: String?): SessionRecord

    /**
     * 重试一条因为审批超时被跳过的命令。
     *
     * 做法是新建一个补充轮次，把原命令交给模型重新发起，用户不用重述需求；
     * 不复活旧审批，避免出现"批了但没人执行"的悬空状态。
     */
    fun retryExpiredApproval(sessionId: String, approvalId: String): TurnCreation

    /** 重命名会话；返回更新后的记录，失败抛 [SessionException]。 */
    fun renameSession(sessionId: String, title: String): SessionRecord

    /** 置顶或取消置顶。 */
    fun setSessionPinned(sessionId: String, pinned: Boolean): SessionRecord

    /** 删除会话及其全部消息、事件与审批。 */
    fun deleteSession(sessionId: String)

    fun cancelTurn(sessionId: String, turnId: String): TurnRecord
    fun events(sessionId: String, afterSeq: Long, limit: Int): List<StoredEvent>

    /** 父会话派生的子代理列表；只在此处暴露，不混入顶层会话列表。 */
    fun listSubagents(parentSessionId: String): List<SessionRecord>

    /** 停止指定子代理的活跃轮次，保留子会话供后续 send/read/del。 */
    fun stopSubagent(parentSessionId: String, childSessionId: String): SessionRecord
}

class SessionService(
    private val store: SessionStore,
    private val containers: ContainerService,
    private val scheduler: TurnEnqueuer,
    private val events: EventStore,
    private val models: ModelService? = null,
    private val approvals: ApprovalService? = null,
    private val turnCanceller: TurnCanceller? = null,
    private val workspaces: WorkspaceService? = null,
    private val interactions: CloudInteractionStore? = null,
) : SessionOperations {
    private val json = Json { ignoreUnknownKeys = true }

    private val createLocks = ConcurrentHashMap<String, ReentrantLock>()
    override fun createSession(request: CreateSessionRequest): SessionRecord {
        val profileId = request.profileId.trim()
        if (!isUuid(profileId)) throw badRequest("invalid_profile", "A valid profileId is required")
        val title = request.title.trim().ifBlank { "新会话" }
        if (title.length > 100) throw badRequest("invalid_title", "Title must be at most 100 characters")
        try {
            containers.get(profileId)
        } catch (error: ContainerException) {
            throw SessionException(
                SessionError(
                    code = error.error.code,
                    message = error.error.message,
                    status = error.error.status,
                ),
            )
        }
        val requestedWorkspaceId = request.workspaceId?.trim()?.takeIf { it.isNotBlank() }
        val workspaceId = if (workspaces != null) {
            try {
                if (requestedWorkspaceId == null) workspaces.ensureDefault(profileId).id
                else workspaces.resolve(profileId, requestedWorkspaceId).id
            } catch (error: ContainerException) {
                throw SessionException(
                    SessionError(
                        code = error.error.code,
                        message = error.error.message,
                        status = error.error.status,
                    ),
                )
            }
        } else {
            requestedWorkspaceId ?: store.ensureDefaultWorkspace(profileId)
        }
        val modelBindingId = request.modelBindingId?.trim()?.takeIf { it.isNotBlank() }
        if (modelBindingId != null && models != null) {
            try {
                models.resolve(modelBindingId, profileId)
            } catch (error: ModelException) {
                throw SessionException(
                    SessionError(code = error.code, message = error.message ?: "Model binding is unavailable", status = error.status),
                )
            }
        }
        return store.createSession(profileId, workspaceId, title, modelBindingId)
    }

    /** 创建子代理会话；只允许主会话派发，禁止嵌套。 */
    fun createSubagentSession(
        parentSessionId: String,
        title: String,
        modelBindingId: String?,
        subagentType: String?,
    ): SessionRecord {
        val parent = findSession(parentSessionId)
        if (parent.subagentDepth != 0) {
            throw SessionException(SessionError("nested_subagent", "子代理不能再次创建子代理", 409))
        }
        val cleanTitle = title.trim().ifBlank { "子代理任务" }.take(100)
        val binding = modelBindingId?.trim()?.takeIf { it.isNotBlank() }
        if (binding != null && models != null) {
            try {
                models.resolve(binding, parent.profileId)
            } catch (error: ModelException) {
                throw SessionException(
                    SessionError(code = error.code, message = error.message ?: "Model binding is unavailable", status = error.status),
                )
            }
        }
        val child = store.createSubagentSession(
            profileId = parent.profileId,
            workspaceId = parent.workspaceId,
            title = cleanTitle,
            modelBindingId = binding ?: parent.modelBindingId,
            parentSessionId = parent.id,
            subagentType = subagentType?.trim()?.takeIf { it.isNotBlank() },
        )
        events.append(
            sessionId = parent.id,
            turnId = null,
            messageId = null,
            type = "subagent.spawned",
            payloadJson = buildJsonObject {
                put("id", child.id)
                put("title", child.title)
                put("agent", child.subagentType ?: "")
                put("state", child.subagentState ?: "running")
            }.toString(),
        )
        return child
    }

    /** 停止子代理当前活跃轮次；子代理本身保留，之后仍可 send 或 del。 */
    override fun stopSubagent(parentSessionId: String, childSessionId: String): SessionRecord {
        findSession(parentSessionId)
        val child = store.findSession(childSessionId)
            ?: throw SessionException(SessionError("session_not_found", "子代理会话不存在", 404))
        if (child.parentSessionId != parentSessionId) {
            throw SessionException(SessionError("not_your_subagent", "只能操作当前会话派生的子代理", 403))
        }
        val active = store.listTurns(child.id).firstOrNull {
            it.status in setOf(
                TurnStatus.QUEUED, TurnStatus.WAITING_RUNTIME,
                TurnStatus.RUNNING, TurnStatus.WAITING_APPROVAL,
            )
        }
        if (active != null) cancelTurn(child.id, active.id)
        store.updateSubagentState(child.id, "stopped")
        events.append(
            sessionId = parentSessionId,
            turnId = null,
            messageId = null,
            type = "subagent.stopped",
            payloadJson = buildJsonObject {
                put("id", child.id)
                put("title", child.title)
                put("agent", child.subagentType ?: "")
                put("state", "stopped")
            }.toString(),
        )
        return store.findSession(child.id) ?: child
    }

    override fun listSubagents(parentSessionId: String): List<SessionRecord> {
        findSession(parentSessionId)
        val active = runCatching { store.activeTurnStatuses() }.getOrDefault(emptyMap())
        return store.listSubagentSessions(parentSessionId).map { session ->
            session.copy(activeTurnStatus = active[session.id])
        }
    }

    override fun setModelBinding(sessionId: String, modelBindingId: String?): SessionRecord {
        val session = findSession(sessionId)
        val binding = modelBindingId?.trim()?.takeIf { it.isNotBlank() }
        if (binding != null && models != null) {
            try {
                models.resolve(binding, session.profileId)
            } catch (error: ModelException) {
                throw SessionException(
                    SessionError(code = error.code, message = error.message ?: "Model binding is unavailable", status = error.status),
                )
            }
        }
        store.updateModelBinding(sessionId, binding)
        return findSession(sessionId)
    }

    override fun setCompactionModelBinding(sessionId: String, modelBindingId: String?): SessionRecord {
        val session = findSession(sessionId)
        val binding = modelBindingId?.trim()?.takeIf { it.isNotBlank() }
        if (binding != null && models != null) {
            try {
                models.resolve(binding, session.profileId)
            } catch (error: ModelException) {
                throw SessionException(
                    SessionError(code = error.code, message = error.message ?: "Model binding is unavailable", status = error.status),
                )
            }
        }
        store.updateCompactionModelBinding(sessionId, binding)
        return findSession(sessionId)
    }

    override fun listSessions(): List<SessionRecord> {
        val active = runCatching { store.activeTurnStatuses() }.getOrDefault(emptyMap())
        val pending = runCatching { store.sessionsWithPendingApproval() }.getOrDefault(emptySet())
        val queued = runCatching { store.listQueuedTurns() }.getOrDefault(emptyList())
        val activeTurns = runCatching { store.countActiveTurns() }.getOrDefault(0)
        // 队列是全局的：位次按整台服务器排，用户看到的数字才对得上"前面还有几个任务"。
        val firstQueuedIndex = HashMap<String, Int>()
        queued.forEachIndexed { index, turn ->
            firstQueuedIndex.putIfAbsent(turn.sessionId, index + 1)
        }
        return store.listSessions().map { session ->
            session.copy(
                activeTurnStatus = active[session.id],
                pendingApproval = session.id in pending,
                queuePosition = firstQueuedIndex[session.id],
                queueTotal = queued.size,
                activeTurns = activeTurns,
            )
        }
    }

    override fun getSession(sessionId: String): SessionRecord = findSession(sessionId)

    override fun snapshot(sessionId: String): SessionSnapshot {
        val session = findSession(sessionId)
        val turns = store.listTurns(sessionId)
        val childSessionIds = runCatching { store.listSubagentSessions(sessionId).map { it.id } }
            .getOrDefault(emptyList())
            .toSet()
        val current = turns.firstOrNull {
            it.status == TurnStatus.RUNNING ||
                it.status == TurnStatus.WAITING_RUNTIME ||
                it.status == TurnStatus.WAITING_APPROVAL
        }
        val queue = turns.filter { it.status == TurnStatus.QUEUED }
        return SessionSnapshot(
            session = session,
            currentTurn = current,
            queue = queue,
            messages = store.latestMessages(sessionId, 100),
            lastSeq = session.lastSeq,
            pendingApprovals = approvals?.listPending()
                ?.filter { approval ->
                    // 子代理的审批也算这个会话树在等用户决定：
                    // 卡片是父界面弹的，刷新后必须还能还原出来。
                    approval.sessionId == sessionId ||
                        approval.sessionId in childSessionIds
                }
                ?.map { it.id }
                .orEmpty(),
            container = runCatching { containers.get(session.profileId) }.getOrNull(),
            modelBindingId = session.modelBindingId,
            model = session.modelBindingId?.let { models?.bindingModelName(it) },
            todos = store.listTodos(sessionId),
            pendingQuestion = interactions?.pendingQuestion(sessionId),
            pendingPlanApproval = interactions?.pendingPlanApproval(sessionId),
        )
    }

    override fun createTurn(sessionId: String, request: CreateTurnRequest): TurnCreation {
        val lock = createLocks.computeIfAbsent(sessionId) { ReentrantLock() }
        return lock.withLock {
            createTurnLocked(sessionId, request)
        }
    }

    private fun createTurnLocked(sessionId: String, request: CreateTurnRequest): TurnCreation {
        findSession(sessionId)
        val clientMessageId = request.clientMessageId.trim()
        if (clientMessageId.isBlank()) throw badRequest("invalid_client_message_id", "clientMessageId is required")
        if (clientMessageId.length > 128) throw badRequest("invalid_client_message_id", "clientMessageId is too long")
        val content = request.content
        if (content.isBlank() && request.attachments.isEmpty()) {
            throw badRequest("empty_message", "Message content or an attachment is required")
        }
        if (content.length > 100_000) throw badRequest("message_too_long", "Message content is too long")
        if (request.attachments.size > MAX_TURN_ATTACHMENTS) {
            throw badRequest("too_many_attachments", "At most $MAX_TURN_ATTACHMENTS attachments are allowed")
        }
        request.attachments.forEach { attachment ->
            if (attachment.path.isBlank() || attachment.path.startsWith("/") ||
                attachment.path.split('/').any { it == ".." }
            ) {
                throw badRequest("invalid_attachment_path", "Attachment path must stay inside the workspace")
            }
        }

        val existing = store.findTurnByClientMessageId(sessionId, clientMessageId)
        if (existing != null) {
            return TurnCreation(existing, null, emptyList())
        }

        val attachmentsJson = buildJsonArray {
            request.attachments.forEach { attachment ->
                add(
                    buildJsonObject {
                        put("name", attachment.name)
                        put("path", attachment.path)
                        put("mimeType", attachment.mimeType)
                        put("sizeBytes", attachment.sizeBytes)
                        put("isImage", attachment.isImage)
                    },
                )
            }
        }
        val contentJson = buildJsonObject {
            put("content", content)
            put("attachments", attachmentsJson)
        }.toString()
        // 首条消息直接当标题，和本地列表一致：创建会话时先看到一句能检索的话，
        // 之后由执行器在轮次结束时调用模型精修。
        val firstMessage = !request.skipTitleUpdate && content.isNotBlank() &&
            content.trim() != "/compress" && store.latestMessages(sessionId, 1).isEmpty()
        if (firstMessage) {
            val title = TitlePolicy.derive(content)
            if (store.updateSessionTitle(sessionId, title) != null) {
                events.append(
                    sessionId = sessionId,
                    turnId = null,
                    messageId = null,
                    type = TurnEventTypes.SESSION_RENAMED,
                    payloadJson = buildJsonObject { put("title", title) }.toString(),
                )
            }
        }
        val creation = store.createTurn(sessionId, clientMessageId, content, contentJson, attachmentsJson.toString())
        if (creation.events.isNotEmpty()) events.publish(creation.events)
        scheduler.enqueue(creation.turn)
        return creation
    }

    override fun retryExpiredApproval(sessionId: String, approvalId: String): TurnCreation {
        val approval = approvals?.find(approvalId)
            ?: throw SessionException(SessionError("approval_not_found", "Approval not found", 404))
        if (approval.sessionId != sessionId) {
            throw SessionException(SessionError("approval_session_mismatch", "Approval belongs to another session", 409))
        }
        if (approval.status != ApprovalStatus.EXPIRED) {
            // 只有真正超时过的那条才需要重试：已批准的在执行，待批的还能直接点。
            throw SessionException(SessionError("approval_not_expired", "Approval is not expired", 409))
        }
        val command = runCatching {
            json.parseToJsonElement(approval.requestJson).jsonObject["command"]?.jsonPrimitive?.contentOrNull
        }.getOrNull().orEmpty()
        val content = buildString {
            append("上一条命令等待确认超时，没有执行。请重新执行这一步：")
            append("\n\n```\n")
            append(if (command.isBlank()) "(命令内容已丢失)" else command)
            append("\n```\n\n重新发起后需要我确认才会真正运行。")
        }
        return createTurn(
            sessionId,
            CreateTurnRequest(
                clientMessageId = "retry-" + UUID.randomUUID().toString(),
                content = content,
                attachments = emptyList(),
            ),
        )
    }

    override fun renameSession(sessionId: String, title: String): SessionRecord {
        val session = findSession(sessionId)
        val clean = title.trim().ifBlank { "新会话" }
        if (clean.length > 100) throw badRequest("invalid_title", "Title must be at most 100 characters")
        val updated = store.updateSessionTitle(session.id, clean)
            ?: throw SessionException(SessionError("session_not_found", "Session not found", 404))
        events.append(
            sessionId = session.id,
            turnId = null,
            messageId = null,
            type = TurnEventTypes.SESSION_RENAMED,
            payloadJson = buildJsonObject { put("title", clean) }.toString(),
        )
        return updated
    }

    override fun setSessionPinned(sessionId: String, pinned: Boolean): SessionRecord {
        val session = findSession(sessionId)
        return store.updateSessionPinned(session.id, pinned)
            ?: throw SessionException(SessionError("session_not_found", "Session not found", 404))
    }

    override fun deleteSession(sessionId: String) {
        val session = findSession(sessionId)
        // 正在跑的轮次先取消，避免调度器拿着已删除的会话继续写事件。
        val active = store.listTurns(session.id).firstOrNull {
            it.status in setOf(TurnStatus.RUNNING, TurnStatus.WAITING_RUNTIME, TurnStatus.WAITING_APPROVAL)
        }
        if (active != null) runCatching { turnCanceller?.cancelRunning(active.id) }
        if (!store.deleteSession(session.id)) throw SessionException(SessionError("session_not_found", "Session not found", 404))
    }

    override fun cancelTurn(sessionId: String, turnId: String): TurnRecord {
        val session = findSession(sessionId)
        if (!isUuid(turnId)) throw badRequest("invalid_turn", "A valid turnId is required")
        val turn = store.findTurn(turnId)
            ?: throw SessionException(SessionError("turn_not_found", "Turn not found", 404))
        if (turn.sessionId != session.id) {
            throw SessionException(SessionError("turn_not_found", "Turn not found", 404))
        }
        if (turn.status in TERMINAL_STATUSES) return turn
        if (turn.status == TurnStatus.RUNNING) {
            // 先让调度器取消协程，再把状态落成 CANCELLED：容器里的命令可能还要跑完当前一步，
            // 但界面与后续步骤会立刻停住，和本地「点停止立刻回 Idle」的行为对齐。
            turnCanceller?.cancelRunning(turnId)
        }
        if (turn.status == TurnStatus.WAITING_APPROVAL) {
            approvals?.let { service ->
                service.listPending()
                    .filter { it.turnId == turnId }
                    .forEach { approval -> runCatching { service.decide(turnId, approval.id, "deny") } }
            }
        }
        val cancelled = store.cancelActiveTurn(sessionId, turnId)
            ?: store.findTurn(turnId)
            ?: throw SessionException(SessionError("turn_not_found", "Turn not found", 404))
        if (cancelled.status == TurnStatus.CANCELLED) {
            events.append(
                sessionId = sessionId,
                turnId = turnId,
                messageId = null,
                type = "turn.interrupted",
                payloadJson = buildJsonObject { put("reason", "cancelled_by_user") }.toString(),
            )
        }
        return cancelled
    }

    override fun events(sessionId: String, afterSeq: Long, limit: Int): List<StoredEvent> {
        findSession(sessionId)
        return store.listEvents(sessionId, afterSeq.coerceAtLeast(0), limit.coerceIn(1, 1_000))
    }

    private fun findSession(sessionId: String): SessionRecord {
        if (!isUuid(sessionId)) throw badRequest("invalid_session", "A valid sessionId is required")
        return store.findSession(sessionId)
            ?: throw SessionException(SessionError("session_not_found", "Session not found", 404))
    }

    private fun badRequest(code: String, message: String): SessionException =
        SessionException(SessionError(code, message, 400))

    private fun isUuid(value: String): Boolean = runCatching { UUID.fromString(value) }.isSuccess

    private companion object {
        /** 和 App 本地附件上限保持一致，避免两端能选的数量不同。 */
        const val MAX_TURN_ATTACHMENTS = 8

        val TERMINAL_STATUSES = setOf(
            TurnStatus.COMPLETED,
            TurnStatus.FAILED,
            TurnStatus.INTERRUPTED,
            TurnStatus.CANCELLED,
        )
    }
}
