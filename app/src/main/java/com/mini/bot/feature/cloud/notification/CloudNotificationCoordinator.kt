package com.mini.bot.feature.cloud.notification

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.mini.bot.R
import com.mini.bot.feature.agent.domain.activity.AgentActivityGate
import com.mini.bot.feature.agent.presentation.component.toolRunningLabelRes
import com.mini.bot.feature.agent.presentation.notification.AgentApprovalNotificationManager
import com.mini.bot.feature.agent.presentation.notification.AgentApprovalNotificationManager.ApprovalKind
import com.mini.bot.feature.agent.presentation.notification.AgentLiveNotificationManager
import com.mini.bot.feature.agent.presentation.notification.NotificationSource
import com.mini.bot.feature.cloud.data.CloudSessionApi
import com.mini.bot.feature.cloud.data.CloudToolProjection
import com.mini.bot.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.mini.bot.feature.settings.data.repository.LiveNotificationSettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 把云端会话的运行状态与待办审批送进系统通知。
 *
 * 本地那套通知由 [com.mini.bot.feature.agent.presentation.run.AgentRunManager] 在写，前提是进程里有
 * 本地轮次在跑；云端轮次跑在服务端，App 退出、被冻结、甚至根本没打开时也在继续，
 * 因此这里用「定时拉会话列表」的方式补齐：
 *
 * - 列表里 `activeTurnStatus` 非空 = 该会话还在跑，映射成实时通知的条目；
 * - 列表里 `pendingApproval` = 该会话在等服务端审批，进一步取快照拿到审批 id 与轮次 id，
 *   这样通知上的「允许 / 拒绝 / 批准」能直接回传控制面。
 *
 * 两种开关（实时通知 / 审批通知）都关闭时不发任何请求；App 在前台时也不打扰，
 * 只有从后台切走的那一刻补一次刷新，保证一锁屏就能看到当前状态。
 */
@Singleton
class CloudNotificationCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val liveSettings: LiveNotificationSettingsRepository,
    private val approvalSettings: ApprovalNotificationSettingsRepository,
    private val liveManager: AgentLiveNotificationManager,
    private val approvalManager: AgentApprovalNotificationManager,
    private val activityGate: AgentActivityGate,
) {
    private val api = CloudSessionApi(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()
    private var started = false
    private var pollJob: Job? = null

    /** 最近一次算出来的「有没有东西在跑 / 在等审批」，决定下一轮拉取的间隔。 */
    @Volatile
    private var hot = false

    fun start() {
        if (started) return
        started = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                // 刚切到后台：马上按最新状态出通知，别等下一轮轮询。
                scope.launch { refresh(force = true) }
            }

            override fun onStart(owner: LifecycleOwner) {
                // 回到前台：系统通知由各自的 manager 自己撤销，这里只降低轮询频率。
                hot = false
            }
        })
        scope.launch {
            liveSettings.enabledFlow.collect { if (!it) liveManager.update(emptyList(), NotificationSource.CLOUD) }
        }
        scope.launch {
            approvalSettings.enabledFlow.collect { if (!it) approvalManager.update(emptyList(), NotificationSource.CLOUD) }
        }
        scope.launch {
            // 手动触发的刷新（通知按钮点完之后）与轮询共用一把锁，避免两路同时拉列表。
            CloudNotificationBus.refresh.collect { refresh(force = true) }
        }
        pollJob = scope.launch {
            while (isActive) {
                refresh(force = false)
                delay(if (hot) HOT_INTERVAL_MS else IDLE_INTERVAL_MS)
            }
        }
    }

    /** 开关全关时清空云端条目，避免关掉开关后通知还挂在状态栏。 */
    fun stop() {
        pollJob?.cancel()
        pollJob = null
        scope.cancel()
        started = false
    }

    private suspend fun refresh(force: Boolean) {
        if (!api.isConfigured) return
        val liveEnabled = liveSettings.isEnabled()
        val approvalEnabled = approvalSettings.isEnabled()
        if (!liveEnabled && !approvalEnabled) {
            liveManager.update(emptyList(), NotificationSource.CLOUD)
            approvalManager.update(emptyList(), NotificationSource.CLOUD)
            return
        }
        val foreground = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (foreground && !force) return
        refreshMutex.withLock {
            val sessions = withContext(Dispatchers.IO) {
                runCatching { api.listSessions() }.getOrNull()
            } ?: return@withLock
            // 只关心顶层会话：子代理的进度由父会话的卡片体现，单独弹通知只会刷屏。
            val top = sessions.filter { it.parentSessionId.isNullOrBlank() }
            val running = top.filter { !it.activeTurnStatus.isNullOrBlank() }
            hot = running.isNotEmpty() || top.any { it.pendingApproval }
            // 服务端可能正在别的会话里写文件：这时编辑器也要锁住，App 重启后同样生效。
            activityGate.setCloudRemoteRunning(running.isNotEmpty())
            if (liveEnabled) liveManager.update(buildRunning(running), NotificationSource.CLOUD)
            if (approvalEnabled) approvalManager.update(buildApprovals(top), NotificationSource.CLOUD)
        }
    }

    private fun buildRunning(sessions: List<com.mini.bot.feature.cloud.data.CloudSessionSummary>) =
        sessions.map { session ->
            val open = CloudNotificationBus.runningSession()?.takeIf { it.first == session.id }?.second
            AgentLiveNotificationManager.RunningSession(
                sessionId = session.id,
                title = session.title.ifBlank { context.getString(R.string.chat_new_session_btn) },
                statusLabel = statusLabel(session.activeTurnStatus, open),
            )
        }

    private fun statusLabel(status: String?, toolName: String?): String = when {
        status == STATUS_WAITING_APPROVAL -> context.getString(R.string.notification_approval_needed)
        status == STATUS_QUEUED -> context.getString(R.string.notification_cloud_queued)
        status == STATUS_WAITING_RUNTIME -> context.getString(R.string.notification_cloud_waiting_runtime)
        !toolName.isNullOrBlank() -> context.getString(
            toolRunningLabelRes(CloudToolProjection.name(toolName)),
        )
        else -> context.getString(R.string.chat_status_thinking)
    }

    /**
     * 待审批条目：列表只告诉「有没有」，具体审批 id 在快照里。
     * 只对前几条待批会话取快照，避免一次锁屏刷新打十几个请求。
     */
    private suspend fun buildApprovals(
        sessions: List<com.mini.bot.feature.cloud.data.CloudSessionSummary>,
    ): List<AgentApprovalNotificationManager.PendingApproval> {
        val pending = sessions.filter { it.pendingApproval }.take(MAX_PENDING_SNAPSHOTS)
        return pending.map { session ->
            val snapshot = withContext(Dispatchers.IO) {
                runCatching { api.snapshot(session.id) }.getOrNull()
            }
            val title = session.title.ifBlank { context.getString(R.string.chat_new_session_btn) }
            val plan = snapshot?.pendingPlanApproval?.takeIf { it.id.isNotBlank() }
            val permission = snapshot?.pendingApprovals?.firstOrNull()?.takeIf { it.isNotBlank() }
            when {
                plan != null -> AgentApprovalNotificationManager.PendingApproval(
                    sessionId = session.id,
                    sessionTitle = title,
                    label = context.getString(R.string.notification_approval_label_plan),
                    kind = ApprovalKind.PLAN,
                    requestId = plan.id,
                    source = NotificationSource.CLOUD,
                    cloudSessionId = session.id,
                )
                permission != null -> AgentApprovalNotificationManager.PendingApproval(
                    sessionId = session.id,
                    sessionTitle = title,
                    label = context.getString(R.string.notification_approval_label_permission),
                    kind = ApprovalKind.PERMISSION,
                    requestId = permission,
                    source = NotificationSource.CLOUD,
                    cloudSessionId = session.id,
                    cloudTurnId = snapshot.currentTurn?.id,
                )
                snapshot?.pendingQuestion != null -> AgentApprovalNotificationManager.PendingApproval(
                    sessionId = session.id,
                    sessionTitle = title,
                    label = context.getString(R.string.notification_approval_label_question),
                    kind = ApprovalKind.QUESTION,
                    requestId = null,
                    source = NotificationSource.CLOUD,
                    cloudSessionId = session.id,
                )
                // 快照拿不到（网络抖动）时仍然要说「在等确认」，只是没法直接给按钮。
                else -> AgentApprovalNotificationManager.PendingApproval(
                    sessionId = session.id,
                    sessionTitle = title,
                    label = context.getString(R.string.notification_approval_label_permission),
                    kind = ApprovalKind.PERMISSION,
                    requestId = null,
                    source = NotificationSource.CLOUD,
                    cloudSessionId = session.id,
                )
            }
        }
    }

    private companion object {
        const val STATUS_WAITING_APPROVAL = "WAITING_APPROVAL"
        const val STATUS_QUEUED = "QUEUED"
        const val STATUS_WAITING_RUNTIME = "WAITING_RUNTIME"

        /** 有会话在跑/在等审批时勤一点，空闲时只是确认有没有新轮次。 */
        const val HOT_INTERVAL_MS = 15_000L
        const val IDLE_INTERVAL_MS = 60_000L

        const val MAX_PENDING_SNAPSHOTS = 4
    }
}
