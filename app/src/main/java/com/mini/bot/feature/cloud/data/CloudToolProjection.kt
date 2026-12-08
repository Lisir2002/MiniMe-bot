package com.mini.bot.feature.cloud.data

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 把云端工具事件投影成本地工具卡认识的名字和参数。
 *
 * 控制面升级后新事件已经是 readFile / writeFile / editFile / Bash，但历史事件里还有
 * fs.read / fs.write / shell.exec。UI 层在这里统一收口，避免每个卡片各自兼容旧名字。
 */
internal object CloudToolProjection {
    fun name(raw: String): String = when (raw.trim()) {
        "fs.read" -> "readFile"
        "fs.list" -> "list"
        "fs.search" -> "search"
        "fs.write" -> "writeFile"
        "fs.edit" -> "editFile"
        "shell.exec", "Bash", "bash" -> "bash"
        else -> raw.trim()
    }

    fun args(rawTool: String, command: String): String {
        val path = pathOf(name(rawTool), command)
        return buildJsonObject {
            if (path != null) put("path", path)
            put("command", command)
            // 浏览器工具卡和本地一样按动作分开展示，而不是只显示一整行摘要。
            if (name(rawTool) == "browser") {
                put("action", command.removePrefix("browser ").trim().substringBefore(' '))
            }
        }.toString()
    }

    private fun pathOf(tool: String, command: String): String? = when (tool) {
        "editFile" -> command.removePrefix("editFile ").trim().takeIf { it.isNotBlank() }
        "viewImage" -> command.removePrefix("viewImage ").trim().takeIf { it.isNotBlank() }
        "readFile" -> QUOTED_AFTER_DASH_DASH.find(command)?.groupValues?.get(1)
        "writeFile" -> CAT_TARGET.find(command)?.groupValues?.get(1)
        "list" -> LAST_QUOTED.find(command)?.groupValues?.get(1)
        else -> null
    }

    private val QUOTED_AFTER_DASH_DASH = Regex("""--\s+'([^']+)'""")
    private val CAT_TARGET = Regex("""cat\s*>\s*'([^']+)'""")
    private val LAST_QUOTED = Regex("""'([^']+)'\s*(?:\|\s*head.*)?$""")
}
