package com.minibot.control.tool

/**
 * 本地容器工具在云端的对齐清单。
 *
 * 这里把「工具类型」和「云端是否可用」分开记录：模型只会看到 [supported] 里的工具，
 * 其余条目仍然保留，是为了让 App 的 UI 投影、网关和后续版本知道本地有哪些名字、
 * 哪些是宿主/Android 专属能力，避免把不可执行的工具塞给模型。
 */
enum class CloudToolKind {
    FILE_READ,
    FILE_WRITE,
    EXEC,
    NETWORK,
    INTERACTION,
    SESSION_STATE,
    SUBAGENT,
    MEDIA,
    CONFIG,
    BROWSER,
    ANDROID,
}

data class CloudToolParity(
    val name: String,
    val kind: CloudToolKind,
    val available: Boolean,
    val reason: String? = null,
)

object CloudToolMatrix {
    val all: List<CloudToolParity> = listOf(
        CloudToolParity(CloudToolNames.READ_FILE, CloudToolKind.FILE_READ, true),
        CloudToolParity(CloudToolNames.LIST, CloudToolKind.FILE_READ, true),
        CloudToolParity(CloudToolNames.SEARCH, CloudToolKind.FILE_READ, true),
        CloudToolParity(CloudToolNames.WRITE_FILE, CloudToolKind.FILE_WRITE, true),
        CloudToolParity(CloudToolNames.EDIT_FILE, CloudToolKind.FILE_WRITE, true),
        CloudToolParity(CloudToolNames.BASH, CloudToolKind.EXEC, true),
        CloudToolParity("websearch", CloudToolKind.NETWORK, false, "云端尚未接入搜索服务"),
        CloudToolParity("webfetch", CloudToolKind.NETWORK, false, "云端尚未接入网页抓取"),
        CloudToolParity("loadSkill", CloudToolKind.CONFIG, false, "云端尚无技能目录与会话级技能清单"),
        CloudToolParity("memory", CloudToolKind.SESSION_STATE, false, "云端尚无记忆存储与注入链路"),
        CloudToolParity("todo", CloudToolKind.SESSION_STATE, false, "云端尚无会话待办存储与界面投影"),
        CloudToolParity("askUserQuestion", CloudToolKind.INTERACTION, false, "依赖 App 的询问面板与用户交互"),
        CloudToolParity("planMode", CloudToolKind.INTERACTION, false, "依赖 App 的模式状态与计划审查面板"),
        CloudToolParity("goalStatus", CloudToolKind.SESSION_STATE, false, "依赖 App 的目标循环与预算控制"),
        CloudToolParity("task", CloudToolKind.SUBAGENT, false, "云端尚无子代理运行时"),
        CloudToolParity("messageParent", CloudToolKind.SUBAGENT, false, "云端尚无子代理与父会话消息通道"),
        CloudToolParity("terminal", CloudToolKind.EXEC, false, "依赖 App 的持久终端与标签界面"),
        CloudToolParity("sendFile", CloudToolKind.MEDIA, false, "依赖 App 的文件选择与上传"),
        CloudToolParity("viewImage", CloudToolKind.MEDIA, false, "依赖 App 的图片查看器"),
        CloudToolParity("generateImage", CloudToolKind.MEDIA, false, "依赖 App 的生图模型配置"),
        CloudToolParity("manageMcp", CloudToolKind.CONFIG, false, "依赖 App 的 MCP 连接管理"),
        CloudToolParity("browser", CloudToolKind.BROWSER, false, "依赖 App 内置 WebView"),
        CloudToolParity("Shizuku", CloudToolKind.ANDROID, false, "依赖 Android 宿主与 Shizuku 授权"),
    )

    val supported: List<CloudToolParity> = all.filter { it.available }

    fun kindOf(name: String): CloudToolKind? = all.firstOrNull { it.name == name }?.kind

    fun reasonOf(name: String): String? = all.firstOrNull { it.name == name }?.reason
}
