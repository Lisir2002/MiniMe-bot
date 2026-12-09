package com.minibot.kernel

/**
 * 工具能力分类。本地与云端用同一套名字决定「能不能并行、要不要审批」，
 * 避免一边把读文件当安全操作、另一边又弹审批的情况。
 */
enum class ToolClass {
    /** 只读：可以并行，不需要审批。 */
    READ,

    /** 写文件：串行执行，需要审批。 */
    WRITE,

    /** 执行命令：串行执行，按命令内容判定风险。 */
    EXEC,
}

object ToolPolicy {
    const val FS_READ = "fs.read"
    const val FS_LIST = "fs.list"
    const val FS_SEARCH = "fs.search"
    const val FS_WRITE = "fs.write"
    const val FS_EDIT = "fs.edit"
    const val SHELL_EXEC = "shell.exec"
    const val WEB_FETCH = "web.fetch"
    const val WEB_SEARCH = "web.search"
    const val TODO = "todo"
    const val ASK_USER_QUESTION = "askUserQuestion"
    const val PLAN_MODE = "planMode"
    const val SEND_FILE = "sendFile"
    const val GENERATE_IMAGE = "generateImage"
    const val TERMINAL = "terminal"
    const val VIEW_IMAGE = "viewImage"
    const val MEMORY = "memory"
    const val TASK = "task"
    const val MESSAGE_PARENT = "messageParent"
    const val BROWSER = "browser"
    const val LOAD_SKILL = "loadSkill"

    fun classOf(tool: String): ToolClass = when (tool) {
        FS_READ, FS_LIST, FS_SEARCH, WEB_FETCH, WEB_SEARCH, VIEW_IMAGE, ASK_USER_QUESTION, LOAD_SKILL -> ToolClass.READ
        FS_WRITE, FS_EDIT, MEMORY, TASK, MESSAGE_PARENT, BROWSER, TODO, PLAN_MODE, SEND_FILE, GENERATE_IMAGE -> ToolClass.WRITE
        else -> ToolClass.EXEC
    }

    fun isParallelSafe(tool: String): Boolean = classOf(tool) == ToolClass.READ

    fun requiresApproval(tool: String): Boolean = classOf(tool) != ToolClass.READ

    /**
     * 把一轮模型返回的工具调用切成执行批次：
     * 连续的只读调用合成一批并行跑，写文件和命令各自单独一批串行跑。
     * 保持原始顺序，保证「先读后写」这类依赖不会被并行打乱。
     */
    fun batches(calls: List<Pair<String, String>>): List<List<String>> {
        val out = mutableListOf<List<String>>()
        val parallel = mutableListOf<String>()
        fun flush() {
            if (parallel.isNotEmpty()) {
                out += parallel.toList()
                parallel.clear()
            }
        }
        calls.forEach { (callId, tool) ->
            if (isParallelSafe(tool)) {
                parallel += callId
            } else {
                flush()
                out += listOf(callId)
            }
        }
        flush()
        return out
    }
}

/**
 * 控制面重启后的恢复策略。
 *
 * 之前一律把 RUNNING 标成 INTERRUPTED，用户回来看到的是「被中断」，
 * 实际上模型和工具都能从持久化的消息继续。现在改成续跑，但加次数上限，
 * 避免某个轮次每次启动都把控制面带崩形成死循环。
 */
object TurnRecovery {
    /** 同一个轮次最多续跑几次，超过就落 INTERRUPTED 等用户自己重发。 */
    const val MAX_RESUMES = 2

    enum class Action { REQUEUE, INTERRUPT }

    fun decide(status: String, resumeCount: Int): Action {
        if (!TurnStates.isActive(status)) return Action.INTERRUPT
        if (status == TurnStates.WAITING_RUNTIME) return Action.REQUEUE
        return if (resumeCount < MAX_RESUMES) Action.REQUEUE else Action.INTERRUPT
    }
}
