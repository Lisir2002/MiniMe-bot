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
        CloudToolParity(CloudToolNames.APPEND_FILE, CloudToolKind.FILE_WRITE, true),
        CloudToolParity(CloudToolNames.EDIT_FILE, CloudToolKind.FILE_WRITE, true),
        CloudToolParity(CloudToolNames.BASH, CloudToolKind.EXEC, true),
        CloudToolParity(CloudToolNames.WEB_SEARCH, CloudToolKind.NETWORK, true),
        CloudToolParity(CloudToolNames.WEB_FETCH, CloudToolKind.NETWORK, true),
        CloudToolParity(CloudToolNames.VIEW_IMAGE, CloudToolKind.MEDIA, true),
        CloudToolParity(CloudToolNames.BROWSER, CloudToolKind.BROWSER, true),
        CloudToolParity(CloudToolNames.TODO, CloudToolKind.SESSION_STATE, true),
        CloudToolParity(CloudToolNames.ASK_USER_QUESTION, CloudToolKind.INTERACTION, true),
        CloudToolParity(CloudToolNames.PLAN_MODE, CloudToolKind.INTERACTION, true),
        CloudToolParity(CloudToolNames.SEND_FILE, CloudToolKind.MEDIA, true),
        CloudToolParity(CloudToolNames.GENERATE_IMAGE, CloudToolKind.MEDIA, true),
        CloudToolParity(CloudToolNames.TERMINAL, CloudToolKind.EXEC, true),
        CloudToolParity(CloudToolNames.LOAD_SKILL, CloudToolKind.CONFIG, true),
        CloudToolParity(CloudToolNames.INSTALL_SKILL, CloudToolKind.CONFIG, true),
        CloudToolParity(CloudToolNames.MEMORY, CloudToolKind.SESSION_STATE, true),
        CloudToolParity(CloudToolNames.TASK, CloudToolKind.SUBAGENT, true, null),
        CloudToolParity(CloudToolNames.MESSAGE_PARENT, CloudToolKind.SUBAGENT, true, null),
        CloudToolParity("goalStatus", CloudToolKind.SESSION_STATE, false, "依赖 App 的目标循环与预算控制"),
        CloudToolParity("manageMcp", CloudToolKind.CONFIG, false, "依赖 App 的 MCP 连接管理"),
        CloudToolParity("Shizuku", CloudToolKind.ANDROID, false, "依赖 Android 宿主与 Shizuku 授权"),
    )

    val supported: List<CloudToolParity> = all.filter { it.available }

    fun kindOf(name: String): CloudToolKind? = all.firstOrNull { it.name == name }?.kind

    fun reasonOf(name: String): String? = all.firstOrNull { it.name == name }?.reason
}
