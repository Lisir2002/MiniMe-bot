package com.minibot.control.session

import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 云端系统提示词：主代理与子代理共享同一份基线文件，避免子代理退化成普通聊天窗口。 */
object CloudPromptService {
    private val mainBase: String by lazy { load("prompts/cloud-main.md") }
    private val subagentBase: String by lazy { load("prompts/cloud-subagent.md") }
    private val compactSummary: String by lazy { load("prompts/cloud-compact-summary.md") }

    fun systemPrompt(session: SessionRecord, vision: Boolean = true): String {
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
                append(visionBlock(vision))
            }
        } else {
            buildString {
                append(mainBase.trim())
                append("\n\n## 当前上下文\n")
                append("- 项目根目录: ").append(workspace).append('\n')
                append("- 路径映射: 逻辑路径 `/workspace` 就是上面的项目根目录，文件工具优先用相对路径").append('\n')
                append("- 运行环境: 云端容器\n")
                append("- 当前日期: ").append(date)
                append(visionBlock(vision))
            }
        }
    }

    /** 压缩摘要提示词；和本地 compact-summary 同源语义，去掉 Markdown 注释后使用。 */
    fun compactionPrompt(): String = compactSummary.replace(Regex("(?s)^\\s*<!--.*?-->\\s*"), "")

    /** 非视觉模型明确告知图片已转文字，避免模型把“看不到图”当成环境缺少 OCR。 */
    private fun visionBlock(vision: Boolean): String {
        if (vision) return ""
        return buildString {
            append("\n- 图片输入: 当前模型不支持视觉，系统已把附件图片转成文字")
            append("\n- 图片处理: 不要安装 tesseract、下载 OCR 模型或修改系统；需要重新识别时调用 viewImage")
        }
    }

    private fun load(path: String): String =
        CloudPromptService::class.java.classLoader.getResourceAsStream(path)
            ?.bufferedReader()?.use { it.readText() }
            ?: error("Missing prompt resource: $path")
}
