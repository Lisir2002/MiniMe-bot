package com.mini.bot.feature.cloud.notification

import com.mini.bot.feature.cloud.data.CloudChatState
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 云端通知的进程内信号站。
 *
 * 通知上的按钮回传成功后要立刻刷新一轮状态（让那条待批条目消失），
 * 但审批接收器拿不到会话控制器，也不该依赖它；这里只放两条轻量信号：
 * 「需要刷新」和「当前打开着的云会话状态」。
 */
object CloudNotificationBus {

    private val _refresh = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val refresh: SharedFlow<Unit> = _refresh.asSharedFlow()

    /** 请求立刻刷新一次云端通知状态。 */
    fun requestRefresh() {
        _refresh.tryEmit(Unit)
    }

    /** 当前打开着的云会话状态提供者；由主视图模型挂上，关掉界面时摘除。 */
    @Volatile
    private var stateProvider: (() -> CloudChatState?)? = null

    fun attach(provider: () -> CloudChatState?) {
        stateProvider = provider
    }

    fun detach() {
        stateProvider = null
    }

    /** 正在跑的云会话：会话 id 与当前工具名（还没有具体工具时为 null）。 */
    fun runningSession(): Pair<String, String?>? {
        val state = stateProvider?.invoke() ?: return null
        if (!state.running) return null
        val sessionId = state.session?.id?.takeIf { it.isNotBlank() } ?: return null
        return sessionId to state.activeTool
    }
}
