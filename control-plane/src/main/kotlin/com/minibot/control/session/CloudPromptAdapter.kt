package com.minibot.control.session

/**
 * 把本地通用提示词裁剪成云端可执行的版本：
 * - 删掉本地内置文档、Android 宿主、目标循环和 MCP 连接管理；
 * - 保留编码纪律、安全边界、工具路径、技能与子代理规则；
 * - 云端路径统一为 `/workspace`。
 *
 * 这里只做“能力边界”裁剪，不改写规则语义；本地片段仍是唯一文案来源。
 */
object CloudPromptAdapter {
    private val LOCAL_ONLY_LINES = listOf(
        "Shizuku",
        "goalStatus",
        "manageMcp",
        "~/.minibot/docs",
        "tool-output",
        "AI 配置目录为",
        "MCP",
    )

    fun adapt(text: String): String {
        var out = dropSection(text, "官方文档")
        out = dropSection(out, "MCP")
        out = out.lines()
            .filterNot { line -> LOCAL_ONLY_LINES.any { line.contains(it) } }
            .filterNot { line -> line.contains("插件") || line.contains("plugin__") || line.contains("host.permissions") }
            .joinToString("\n")
        out = out.replace(
            "本地可逆操作（编辑文件、跑测试）可直接执行。",
            "云端可逆操作（编辑文件、跑测试）按工具审批结果执行；系统级、共享或不可逆操作仍须先取得确认。",
        )
        out = out.replace("~/workspace", "/workspace")
        return out.replace(Regex("\\n{3,}"), "\n\n").trim()
    }

    private fun dropSection(text: String, title: String): String =
        text.replace(
            Regex("(?ms)^## ${Regex.escape(title)}\\n.*?(?=^#{1,2} |\\z)"),
            "",
        )
}
