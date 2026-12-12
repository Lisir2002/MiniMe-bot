package com.minibot.control.session

import com.minibot.control.container.ContainerException
import com.minibot.control.container.ContainerService
import com.minibot.control.model.ModelException
import com.minibot.control.tool.ApprovalStatus
import com.minibot.kernel.TurnEventTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

interface TurnEnqueuer {
    fun enqueue(turn: TurnRecord)
}

/** 停止运行中的轮次；返回是否真的找到一个在跑的 job。 */
interface TurnCanceller {
    fun cancelRunning(turnId: String): Boolean
}

class TurnScheduler(
    private val store: SessionStore,
    private val events: EventStore,
    private val containers: ContainerService,
    private val executor: TurnExecutor,
    /** 上限兜底：真正放行几个由 [capacityPlanner] 按当前内存水位算。 */
    maxConcurrentTurns: Int = 4,
    private val capacityPlanner: TurnCapacityPlanner = TurnCapacityPlanner(maxTurnsCap = maxConcurrentTurns),
    /** 查询某个工作区容器配置的内存上限；拿不到时按默认档位估算。 */
    private val containerMemoryMb: ((String) -> Long?)? = null,
    /** 恢复轮次前的守卫：返回 true 表示上一条命令还在容器里跑，本轮先不动。 */
    private val resumeGuard: (suspend (TurnRecord, SessionRecord) -> Boolean)? = null,
) : AutoCloseable, TurnEnqueuer, TurnCanceller {
    private val logger = LoggerFactory.getLogger(TurnScheduler::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** 租约持有者标识：主机名 + 进程号；重启后新进程标识不同，旧租约会被顺手清掉。 */
    private val leaseOwner: String = buildString {
        append(runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("unknown"))
        append(':')
        append(runCatching { ProcessHandle.current().pid() }.getOrDefault(0L))
    }
    private val workers = ConcurrentHashMap<String, Channel<String>>()
    private val gate = DynamicTurnGate(maxConcurrentTurns.coerceIn(1, 8))
    /**
     * 同一会话同时只跑一轮：一句话没答完又插一句，模型会互相看到半成品上下文。
     *
     * 原先这把锁按工作区（profile）加，父子会话与兄弟子代理同容器，结果子代理必须等父回合
     * 跑完才能开工，"并行派发"实际是串行接力。现在把互斥降到会话级，同容器的写操作改由
     * 执行器里的容器级写锁热区保护，读与模型调用可以真正并行。
     */
    private val sessionLocks = ConcurrentHashMap<String, Mutex>()

    /** 启动时从「上次没跑完」恢复的轮次；这些轮次进场前要先确认容器里的命令是否已经结束。 */
    private val resumedTurns = ConcurrentHashMap.newKeySet<String>()
    /** 恢复轮次的探测次数，用于给自动重试设上限。 */
    private val resumeProbeCounts = ConcurrentHashMap<String, Int>()

    @Volatile
    private var lastCapacity: TurnCapacity? = null

    /** 最近一次的容量判定，供管理接口展示"为什么现在只放行 1 轮"。 */
    val capacity: TurnCapacity? get() = lastCapacity
    private val started = AtomicBoolean(false)
    private val runningJobs = ConcurrentHashMap<String, Job>()
    var approvalStatus: ((String) -> ApprovalStatus?)? = null
    /** 轮次进入终态后的回调；用于子代理落状态并唤醒父会话。 */
    var onTurnFinished: ((SessionRecord, TurnRecord, TurnStatus) -> Unit)? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        // 重启后先续跑，只有续跑次数用完的才落中断：模型与工具过程都在库里，
        // 没有理由让用户重进会话只见一句「被中断」。
        // 本机旧进程留下的租约已经不成立：进程都没了，租约再有效也没人续。
        runCatching { store.clearLocalTurnLeases(leaseOwner) }
            .onFailure { logger.warn("Failed to clear local turn leases", it) }
        val requeued = runCatching { store.requeueRecoverableTurns().also { turns -> turns.forEach { resumedTurns += it.id } } }
            .getOrElse {
                logger.warn("Failed to requeue resumed turns", it)
                emptyList()
            }
        requeued.forEach { turn ->
            logger.info("Resuming turn {} after control plane restart", turn.id)
            events.append(
                sessionId = turn.sessionId,
                turnId = turn.id,
                messageId = null,
                type = TurnEventTypes.TURN_RECOVERED,
                payloadJson = buildJsonObject {
                    put("reason", "control_plane_restarted")
                }.toString(),
            )
        }
        val interrupted = runCatching { store.interruptUnrecoverableTurns() }
            .getOrElse {
                logger.warn("Failed to interrupt exhausted turns", it)
                emptyList()
            }
        interrupted.forEach { turn ->
            events.append(
                sessionId = turn.sessionId,
                turnId = turn.id,
                messageId = null,
                type = TurnEventTypes.TURN_INTERRUPTED,
                payloadJson = buildJsonObject {
                    put("reason", "restart_retry_exhausted")
                }.toString(),
            )
        }
        store.listQueuedTurns().forEach(::enqueue)
        scope.launch {
            while (isActive) {
                runCatching { recalcCapacity() }
                delay(CAPACITY_REFRESH_MILLIS)
            }
        }
    }

    override fun enqueue(turn: TurnRecord) {
        if (turn.status != TurnStatus.QUEUED) return
        workerFor(turn.sessionId).trySend(turn.id)
    }

    override fun cancelRunning(turnId: String): Boolean {
        val job = runningJobs[turnId] ?: return false
        job.cancel(CancellationException("cancelled_by_user"))
        return true
    }

    override fun close() {
        workers.values.forEach { it.close() }
        workers.clear()
        scope.cancel()
    }

    private fun workerFor(sessionId: String): Channel<String> {
        return workers.computeIfAbsent(sessionId) {
            val channel = Channel<String>(capacity = Channel.UNLIMITED)
            scope.launch {
                for (turnId in channel) {
                    process(turnId)
                }
            }
            channel
        }
    }

    private suspend fun process(turnId: String) {
        val turn = store.findTurn(turnId) ?: return
        if (turn.status != TurnStatus.QUEUED && turn.status != TurnStatus.WAITING_RUNTIME) return
        val session = store.findSession(turn.sessionId) ?: run {
            fail(turn, "session_not_found", "Session not found", null)
            return
        }
        val lock = sessionLocks.computeIfAbsent(session.id) { Mutex() }
        // 先占会话再占并发名额：等同一会话上一轮结束的时间不该算进并发，否则一排队就把名额占死了。
        lock.withLock {
            val guard = resumeGuard
            if (guard != null && resumedTurns.contains(turn.id)) {
                val busy = runCatching { guard(turn, session) }.getOrDefault(false)
                if (busy) {
                    logger.info("Turn {} left for running command in container", turn.id)
                    retryResumeLater(turn)
                    return@withLock
                }
                resumedTurns.remove(turn.id)
                resumeProbeCounts.remove(turn.id)
            }
            // 抢到租约才执行：另一个进程正在跑同一回合时直接跳过，避免双份模型调用与双份文件写入。
            if (!store.acquireTurnLease(turn.id, leaseOwner, LEASE_TTL_SECONDS)) {
                logger.info("Turn {} is leased by another worker, skipping", turn.id)
                return@withLock
            }
            gate.acquire()
            try {
                val heartbeat = scope.launch {
                    while (isActive) {
                        delay(LEASE_RENEW_MILLIS)
                        val renewed = runCatching { store.renewTurnLease(turn.id, leaseOwner, LEASE_TTL_SECONDS) }
                            .getOrDefault(false)
                        if (!renewed) {
                            logger.warn("Turn {} lease lost, another worker may have taken over", turn.id)
                            break
                        }
                    }
                }
                try {
                    executeTurn(turn)
                } finally {
                    heartbeat.cancel()
                }
            } finally {
                gate.release()
                store.releaseTurnLease(turn.id, leaseOwner)
            }
        }
    }

    /**
     * 容器里那条命令还没结束：过一会儿再看，不要抢着重跑。
     *
     * 探测次数用完后不再自动重试，改成明确的中断，避免用户看到永远转圈的「排队中」。
     */
    private fun retryResumeLater(turn: TurnRecord) {
        val attempts = resumeProbeCounts.merge(turn.id, 1, Int::plus) ?: 1
        if (attempts > MAX_RESUME_PROBES) {
            resumedTurns.remove(turn.id)
            resumeProbeCounts.remove(turn.id)
            fail(
                turn = turn,
                code = "command_still_running",
                message = "上一条命令在容器里长时间没有结束，已中断本轮；可以继续对话让它检查执行结果。",
            )
            return
        }
        scope.launch {
            delay(RESUME_PROBE_MILLIS)
            workerFor(turn.sessionId).trySend(turn.id)
        }
    }

    /**
     * 重算并发上限。
     *
     * 档位取"排队中最贵的工作区"，因为真正要同时进场的就是这些；没有排队时按默认档位估。
     */
    private suspend fun recalcCapacity() {
        val queued = runCatching { store.listQueuedTurns() }.getOrDefault(emptyList())
        val sessionIds = queued.map { it.sessionId }.distinct()
        val memoryMb = sessionIds
            .mapNotNull { id -> runCatching { store.findSession(id)?.profileId }.getOrNull() }
            .distinct()
            .mapNotNull { profile -> containerMemoryMb?.invoke(profile) }
            .maxOrNull()
            ?: DEFAULT_CONTAINER_MEMORY_MB
        val plan = capacityPlanner.plan(memoryMb)
        lastCapacity = plan
        gate.updateLimit(plan.limit)
        if (plan.limit == 0 && gate.running > 0) {
            logger.warn(
                "Turn capacity dropped to 0 (available {} MB, container {} MB): running turns will finish, new ones wait",
                plan.availableMemMb,
                plan.containerMemMb,
            )
        }
    }

    private suspend fun executeTurn(turn: TurnRecord) {
        val session = store.findSession(turn.sessionId) ?: run {
            fail(turn, "session_not_found", "Session not found", null)
            return
        }

        currentCoroutineContext().ensureActive()
        store.updateTurnStatus(turn.id, TurnStatus.WAITING_RUNTIME)
        try {
            containers.ensureRunning(session.profileId)
            store.updateTurnStatus(turn.id, TurnStatus.RUNNING)
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "turn.started",
                payloadJson = "{}",
            )
            val self = currentCoroutineContext()[Job]
            if (self != null) runningJobs[turn.id] = self
            try {
                executor.execute(turn, session)
            } finally {
                if (self != null) runningJobs.remove(turn.id, self)
            }
            store.updateTurnStatus(turn.id, TurnStatus.COMPLETED)
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "turn.completed",
                payloadJson = "{}",
            )
            runCatching { onTurnFinished?.invoke(session, turn, TurnStatus.COMPLETED) }
        } catch (suspended: TurnSuspended) {
            store.updateTurnStatus(turn.id, TurnStatus.WAITING_APPROVAL)
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "turn.waiting_approval",
                payloadJson = buildJsonObject {
                    put("approvalId", suspended.approvalId ?: "")
                }.toString(),
            )
            resumeIfApprovalSettled(turn, suspended.approvalId)
        } catch (cancelled: CancellationException) {
            // 用户点停止时 SessionService 已经把状态写成 CANCELLED 并补了事件，
            // 这里只在状态还没落定时兜底，避免把 CANCELLED 覆盖成 INTERRUPTED。
            val current = runCatching { store.findTurn(turn.id)?.status }.getOrNull()
            if (current != TurnStatus.CANCELLED) {
                store.updateTurnStatus(turn.id, TurnStatus.INTERRUPTED, "turn_cancelled", "Turn cancelled")
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = "turn.interrupted",
                    payloadJson = buildJsonObject { put("reason", "scheduler_cancelled") }.toString(),
                )
                runCatching { onTurnFinished?.invoke(session, turn, TurnStatus.INTERRUPTED) }
            } else {
                runCatching { onTurnFinished?.invoke(session, turn, TurnStatus.CANCELLED) }
            }
            throw cancelled
        } catch (error: ContainerException) {
            fail(turn, error.error.code, error.error.message)
        } catch (error: ModelException) {
            fail(turn, error.code, error.message ?: "Model execution failed")
        } catch (error: Exception) {
            logger.error("Turn execution failed: {}", turn.id, error)
            fail(turn, "agent_execution_failed", error.message ?: error::class.simpleName ?: "unknown")
        }
    }

    private fun resumeIfApprovalSettled(turn: TurnRecord, approvalId: String?) {
        if (approvalId == null) return
        val status = approvalStatus?.invoke(approvalId) ?: return
        if (status == ApprovalStatus.PENDING) return
        if (store.findTurn(turn.id)?.status != TurnStatus.WAITING_APPROVAL) return
        val queued = store.updateTurnStatus(turn.id, TurnStatus.QUEUED) ?: return
        enqueue(queued)
    }

    private fun fail(turn: TurnRecord, code: String, message: String, cause: Throwable? = null) {
        if (cause != null) logger.error("Turn failed: {}", turn.id, cause)
        store.updateTurnStatus(turn.id, TurnStatus.FAILED, code, message)
        events.append(
            sessionId = turn.sessionId,
            turnId = turn.id,
            messageId = null,
            type = "turn.failed",
            payloadJson = buildJsonObject {
                put("code", code)
                put("message", message)
            }.toString(),
        )
        val session = runCatching { store.findSession(turn.sessionId) }.getOrNull()
        if (session != null) runCatching { onTurnFinished?.invoke(session, turn, TurnStatus.FAILED) }
    }

    private companion object {
        /** 租约有效期：心跳每 15 秒续一次，90 秒足够覆盖一次 GC 停顿或网络抖动。 */
        const val LEASE_TTL_SECONDS = 90L
        const val LEASE_RENEW_MILLIS = 15_000L
        /** 容量重算间隔：内存水位变化不需要秒级响应，太频繁反而增加数据库查询。 */
        const val CAPACITY_REFRESH_MILLIS = 30_000L
        /** 拿不到工作区档位时按 2G 估，宁可算紧不算松。 */
        const val DEFAULT_CONTAINER_MEMORY_MB = 2_048L
        /** 恢复轮次探测间隔：命令往往分钟级，30 秒一次足够，也不会太吵。 */
        const val RESUME_PROBE_MILLIS = 30_000L
        /** 探测上限：10 分钟后仍有进程占着，就中断本轮交给对话处理。 */
        const val MAX_RESUME_PROBES = 20
    }
}
