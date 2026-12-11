package com.mini.bot.feature.agent.presentation.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mini.bot.feature.agent.domain.permission.PermissionChoice
import com.mini.bot.feature.agent.domain.tool.ToolPermissionManager
import com.mini.bot.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.mini.bot.feature.agent.domain.tool.mode.PlanApprovalManager
import com.mini.bot.feature.agent.presentation.notification.AgentApprovalNotificationManager.ApprovalKind
import com.mini.bot.feature.cloud.notification.CloudApprovalDecider
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 审批通知上按钮的接收器：把用户在通知上的选择直接回传给挂起的审批请求，无需回到 App。
 *
 * 按通知绑定的请求 id 回传，过期请求不会影响其它待决审批。
 * 云端审批按来源分流到 [CloudApprovalDecider]，直接回传控制面。
 */
@AndroidEntryPoint
class AgentApprovalActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var toolPermissionManager: ToolPermissionManager

    @Inject
    lateinit var planApprovalManager: PlanApprovalManager

    @Inject
    lateinit var cloudApprovalDecider: CloudApprovalDecider

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val kind = intent.getStringExtra(EXTRA_KIND)?.let { value -> ApprovalKind.entries.find { it.name == value } } ?: return
        val choice = intent.getStringExtra(EXTRA_CHOICE) ?: return
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
        val source = intent.getStringExtra(EXTRA_SOURCE)
            ?.let { value -> NotificationSource.entries.find { it.name == value } }
            ?: NotificationSource.LOCAL
        if (source == NotificationSource.CLOUD) {
            val sessionId = intent.getStringExtra(EXTRA_CLOUD_SESSION_ID).orEmpty()
            val turnId = intent.getStringExtra(EXTRA_CLOUD_TURN_ID).orEmpty()
            when (kind) {
                ApprovalKind.PERMISSION -> {
                    val approve = when (choice) {
                        PermissionChoice.ONCE.name -> true
                        PermissionChoice.REJECT.name -> false
                        else -> return
                    }
                    cloudApprovalDecider.decidePermission(turnId, requestId, approve)
                }
                ApprovalKind.PLAN -> {
                    val approve = when (choice) {
                        PlanApprovalChoice.APPROVE.name -> true
                        PlanApprovalChoice.REFINE.name -> false
                        else -> return
                    }
                    cloudApprovalDecider.decidePlan(sessionId, requestId, approve)
                }
                ApprovalKind.QUESTION -> Unit
            }
            return
        }
        when (kind) {
            ApprovalKind.PERMISSION -> {
                val permissionChoice = PermissionChoice.entries.find { it.name == choice } ?: return
                if (permissionChoice != PermissionChoice.ONCE && permissionChoice != PermissionChoice.REJECT) return
                toolPermissionManager.resolve(requestId, permissionChoice)
            }
            ApprovalKind.PLAN -> {
                val planChoice = PlanApprovalChoice.entries.find { it.name == choice } ?: return
                planApprovalManager.resolve(requestId, planChoice)
            }
            ApprovalKind.QUESTION -> Unit
        }
    }

    companion object {
        const val ACTION = "com.mini.bot.action.AGENT_APPROVAL"
        const val EXTRA_REQUEST_ID = "extra_request_id"
        const val EXTRA_KIND = "extra_kind"
        const val EXTRA_CHOICE = "extra_choice"
        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_CLOUD_SESSION_ID = "extra_cloud_session_id"
        const val EXTRA_CLOUD_TURN_ID = "extra_cloud_turn_id"
    }
}
