package com.minibot.control.session

import com.minibot.control.model.ModelGatewayMessage

/**
 * 一次回合的上下文预算与裁剪口径。
 *
 * 装历史（[RealTurnExecutor.buildHistory]）和判断"要不要压缩"（[CloudContextCompactor]）
 * 必须用同一套规则：早先两处各自估算，工具输出一边裁剪一边按原文计，同一份历史能算出
 * 17.5K 与 36K 两个数，压缩因此被误触发，而真正逼近窗口时又降不下来。
 */
internal object TurnContextBudget {
    /** 请求只用窗口的 82%，留出输出与协议开销。 */
    const val CONTEXT_BUDGET_RATIO = 0.82
    const val MAX_INPUT_BUDGET = 240_000

    /** 最近的若干条工具输出保留原文，更早的只留头尾，避免旧日志反复占用输入预算。 */
    const val KEEP_FULL_TOOL_MESSAGES = 4
    const val COMPACT_TOOL_CONTENT_CHARS = 12_000
    const val COMPACT_TOOL_HEAD_CHARS = 5_000
    const val COMPACT_TOOL_TAIL_CHARS = 2_000

    /**
     * 窗口小于此值时不用模型压缩：摘要本身也是一次模型调用，几 K 输出装不下整段历史，
     * 只会稳定截断失败并在关键路径上耗掉十几秒；这类模型交给确定性裁剪即可。
     */
    const val MIN_CONTEXT_WINDOW_FOR_MODEL_COMPACTION = 65_536

    fun tokenBudget(contextWindow: Int): Int {
        val window = contextWindow.takeIf { it > 0 } ?: 128_000
        return (window * CONTEXT_BUDGET_RATIO).toInt().coerceIn(2_000, MAX_INPUT_BUDGET)
    }

    /** 中文按 1 字 1 token，其余按 4 字符 1 token，和请求侧保持同一口径。 */
    fun estimate(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var other = 0
        text.forEach { ch ->
            if (ch.code in 0x2E80..0x9FFF || ch.code in 0xF900..0xFAFF || ch.code in 0xFF00..0xFFEF) {
                cjk++
            } else {
                other++
            }
        }
        return cjk + (other + 3) / 4
    }

    fun compactToolContent(content: String): String {
        if (content.length <= COMPACT_TOOL_CONTENT_CHARS) return content
        val head = content.take(COMPACT_TOOL_HEAD_CHARS)
        val tail = content.takeLast(COMPACT_TOOL_TAIL_CHARS)
        return "$head\n...[较早的工具输出中间部分已裁剪，完整内容见 outputRef]...\n$tail"
    }

    /** 已经组装好的请求体（含 system 与工具定义之外的消息）的输入规模。 */
    fun estimateRequest(messages: List<ModelGatewayMessage>): Int =
        messages.sumOf { message ->
            estimate(message.content) +
                message.toolCalls.sumOf { estimate(it.name + it.arguments) + 8 } +
                12
        }
}
