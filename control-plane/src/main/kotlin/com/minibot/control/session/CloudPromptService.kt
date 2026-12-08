package com.minibot.control.session

import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 云端系统提示词：主代理与子代理共享同一份基线文件，避免子代理退化成普通聊天窗口。 */
object CloudPromptService {
    private val mainBase: String by lazy { load("prompts/cloud-main.md") }
    private val subagentBase: String by lazy { load("prompts/cloud-subagent.md") }

    fun systemPrompt(session: SessionRecord): String {
        val workspace = session.workspacePath?.trimEnd('/')?.ifBlank { "/workspace" } ?: "/workspace"
        val date = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        return if (session.subagentDepth > 0) {
            buildString {
                append(subagentBase.trim())
                append("\n\n## 当前上下文\n")
                append("- 子代理名称: ").append(session.subagentType?.ifBlank { "通用子代理" } ?: "通用子代理").append('\n')
                append("- 项目根目录: ").append(workspace).append('\n')
                append("- 路径映射: 逻辑路径 `/workspace` 就是上面的项目根目录，文件工具优先用相对路径").append('\n')
                append("- 运行环境: 云端容器\n")
                append("- 当前日期: ").append(date)
            }
        } else {
            buildString {
                append(mainBase.trim())
                append("\n\n## 当前上下文\n")
                append("- 项目根目录: ").append(workspace).append('\n')
                append("- 路径映射: 逻辑路径 `/workspace` 就是上面的项目根目录，文件工具优先用相对路径").append('\n')
                append("- 运行环境: 云端容器\n")
                append("- 当前日期: ").append(date)
            }
        }
    }

    private fun load(path: String): String =
        CloudPromptService::class.java.classLoader.getResourceAsStream(path)
            ?.bufferedReader()?.use { it.readText() }
            ?: error("Missing prompt resource: $path")
}
