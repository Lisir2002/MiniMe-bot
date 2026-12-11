package com.mini.bot.feature.agent.domain.activity

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 「AI 正在干活」的全局闸门。
 *
 * 有轮次在跑（本地对话 / 云端服务端轮次）时，编辑器一律只读：
 * 否则模型写文件与人手改文件会互相覆盖，而且模型读到的内容随时可能变，
 * 排查问题时也说不清是谁改的。
 *
 * 三个来源各自上报，互不覆盖：本地轮次、当前打开的云会话、服务端仍在跑的云轮次
 * （App 重启后没有打开会话，也可能有云端轮次在跑）。
 */
@Singleton
class AgentActivityGate @Inject constructor() {

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    @Volatile private var localRunning = false
    @Volatile private var cloudSessionRunning = false
    @Volatile private var cloudRemoteRunning = false

    fun setLocalRunning(running: Boolean) {
        localRunning = running
        publish()
    }

    fun setCloudSessionRunning(running: Boolean) {
        cloudSessionRunning = running
        publish()
    }

    fun setCloudRemoteRunning(running: Boolean) {
        cloudRemoteRunning = running
        publish()
    }

    fun isBusy(): Boolean = _busy.value

    private fun publish() {
        _busy.value = localRunning || cloudSessionRunning || cloudRemoteRunning
    }
}
