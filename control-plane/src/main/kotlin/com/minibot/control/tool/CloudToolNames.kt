package com.minibot.control.tool

import com.minibot.kernel.ToolPolicy

/**
 * 云端 agent 对模型暴露的工具名，直接沿用本地容器的名字，避免同一套提示词在两端
 * 需要维护两份工具称呼。旧版的 fs.* / shell.exec 仍然接受，只用于兼容历史客户端。
 */
object CloudToolNames {
    const val READ_FILE = "readFile"
    const val LIST = "list"
    const val SEARCH = "search"
    const val WRITE_FILE = "writeFile"
    const val APPEND_FILE = "appendFile"
    const val EDIT_FILE = "editFile"
    const val BASH = "Bash"
    const val WEB_FETCH = "webfetch"
    const val VIEW_IMAGE = "viewImage"
    const val MEMORY = "memory"
    const val TASK = "task"
    const val MESSAGE_PARENT = "messageParent"
    const val BROWSER = "browser"
    const val WEB_SEARCH = "websearch"
    const val TODO = "todo"
    const val ASK_USER_QUESTION = "askUserQuestion"
    const val PLAN_MODE = "planMode"
    const val SEND_FILE = "sendFile"
    const val GENERATE_IMAGE = "generateImage"
    const val TERMINAL = "terminal"
    const val LOAD_SKILL = "loadSkill"
    const val INSTALL_SKILL = "installSkill"

    private val aliases = mapOf(
        READ_FILE to ToolPolicy.FS_READ,
        "fs.read" to ToolPolicy.FS_READ,
        LIST to ToolPolicy.FS_LIST,
        "fs.list" to ToolPolicy.FS_LIST,
        SEARCH to ToolPolicy.FS_SEARCH,
        "fs.search" to ToolPolicy.FS_SEARCH,
        WRITE_FILE to ToolPolicy.FS_WRITE,
        APPEND_FILE to ToolPolicy.FS_WRITE,
        "fs.write" to ToolPolicy.FS_WRITE,
        EDIT_FILE to ToolPolicy.FS_EDIT,
        "fs.edit" to ToolPolicy.FS_EDIT,
        BASH to ToolPolicy.SHELL_EXEC,
        "shell.exec" to ToolPolicy.SHELL_EXEC,
        WEB_FETCH to ToolPolicy.WEB_FETCH,
        "web.fetch" to ToolPolicy.WEB_FETCH,
        VIEW_IMAGE to ToolPolicy.VIEW_IMAGE,
        MEMORY to ToolPolicy.MEMORY,
        TASK to ToolPolicy.TASK,
        MESSAGE_PARENT to ToolPolicy.MESSAGE_PARENT,
        BROWSER to ToolPolicy.BROWSER,
        WEB_SEARCH to ToolPolicy.WEB_SEARCH,
        "web.search" to ToolPolicy.WEB_SEARCH,
        TODO to ToolPolicy.TODO,
        ASK_USER_QUESTION to ToolPolicy.ASK_USER_QUESTION,
        PLAN_MODE to ToolPolicy.PLAN_MODE,
        SEND_FILE to ToolPolicy.SEND_FILE,
        GENERATE_IMAGE to ToolPolicy.GENERATE_IMAGE,
        TERMINAL to ToolPolicy.TERMINAL,
        LOAD_SKILL to ToolPolicy.LOAD_SKILL,
        INSTALL_SKILL to ToolPolicy.LOAD_SKILL,
    )

    private val displayNames = mapOf(
        ToolPolicy.FS_READ to READ_FILE,
        ToolPolicy.FS_LIST to LIST,
        ToolPolicy.FS_SEARCH to SEARCH,
        ToolPolicy.FS_WRITE to WRITE_FILE,
        ToolPolicy.FS_EDIT to EDIT_FILE,
        ToolPolicy.SHELL_EXEC to BASH,
        ToolPolicy.WEB_FETCH to WEB_FETCH,
        ToolPolicy.VIEW_IMAGE to VIEW_IMAGE,
        ToolPolicy.MEMORY to MEMORY,
        ToolPolicy.TASK to TASK,
        ToolPolicy.MESSAGE_PARENT to MESSAGE_PARENT,
        ToolPolicy.BROWSER to BROWSER,
        ToolPolicy.WEB_SEARCH to WEB_SEARCH,
        ToolPolicy.TODO to TODO,
        ToolPolicy.ASK_USER_QUESTION to ASK_USER_QUESTION,
        ToolPolicy.PLAN_MODE to PLAN_MODE,
        ToolPolicy.SEND_FILE to SEND_FILE,
        ToolPolicy.GENERATE_IMAGE to GENERATE_IMAGE,
        ToolPolicy.TERMINAL to TERMINAL,
        ToolPolicy.LOAD_SKILL to LOAD_SKILL,
    )

    /** 模型名或旧别名 -> 共享内核里的规范 id；未知工具返回 null。 */
    fun canonical(name: String): String? = aliases[name]

    /** 规范 id -> 当前对模型展示的名字。 */
    fun displayName(canonical: String): String = displayNames[canonical] ?: canonical

    fun isSupported(name: String): Boolean = canonical(name) != null
}
