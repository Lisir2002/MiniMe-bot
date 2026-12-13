package com.mini.bot.feature.cloud.notification

import android.content.Context
import com.mini.bot.feature.cloud.data.CloudSessionApi
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 通知上审批按钮的云端回传。
 *
 * 用户在通知上点「允许 / 拒绝 / 批准」时，App 可能根本没打开那条云会话，甚至没有任何界面在跑；
 * 因此这里不依赖会话控制器，直接拿通知里带的会话 id、轮次 id、审批 id 调控制面接口，
 * 成功后请求一次通知刷新，让通知上的待批条目立刻消失。
 */
@Singleton
class CloudApprovalDecider @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val api = CloudSessionApi(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 工具授权：approve=true 放行，false 拒绝。
     * 通知栏上只有一次点击的空间，所以永远按「本次」处理，不写规则；记忆档留给会话内的授权卡片。
     */
    fun decidePermission(turnId: String, approvalId: String, approve: Boolean) {
        if (turnId.isBlank() || approvalId.isBlank()) return
        scope.launch {
            runCatching { api.decideApproval(turnId, approvalId, approve, remember = null) }
            CloudNotificationBus.requestRefresh()
        }
    }

    /** 计划审查：approve=true 批准执行，false 退回让模型改写。 */
    fun decidePlan(sessionId: String, approvalId: String, approve: Boolean) {
        if (sessionId.isBlank() || approvalId.isBlank()) return
        scope.launch {
            runCatching { api.resolveCloudPlan(sessionId, approvalId, approve) }
            CloudNotificationBus.requestRefresh()
        }
    }
}
