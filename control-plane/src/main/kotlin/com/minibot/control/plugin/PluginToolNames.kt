package com.minibot.control.plugin

import java.security.MessageDigest

/**
 * 插件工具的对外命名，与本地容器完全一致：`plugin__<插件>__<工具>`。
 *
 * 两端同名意味着同一段提示词、同一份技能在手机和云端都成立，模型切换执行端时不需要重新学工具名。
 * 名字过长时保留可读前缀、接 8 位摘要，保证总长不超过 64 字符（多数模型对工具名有长度限制）。
 */
object PluginToolNames {
    const val PREFIX = "plugin__"
    private const val MAX_LENGTH = 64

    fun isPluginTool(name: String): Boolean = name.startsWith(PREFIX)

    fun name(pluginId: String, toolId: String): String {
        val raw = PREFIX + sanitize(pluginId) + "__" + sanitize(toolId)
        if (raw.length <= MAX_LENGTH) return raw
        val suffix = "__" + digest(raw).take(8)
        return raw.take(MAX_LENGTH - suffix.length).trimEnd('_', '-') + suffix
    }

    /** 从工具名反解出（插件 id, 工具 id）；名称被截断时返回 null，由调用方回落到清单比对。 */
    fun parse(name: String): Pair<String, String>? {
        if (!isPluginTool(name)) return null
        val body = name.removePrefix(PREFIX)
        val index = body.indexOf("__")
        if (index <= 0 || index >= body.length - 2) return null
        return body.substring(0, index) to body.substring(index + 2)
    }

    private fun sanitize(value: String): String = value.map { char ->
        if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char == '_' || char == '-') char else '_'
    }.joinToString("")

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}