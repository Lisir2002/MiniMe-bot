package com.minibot.control.tool

import com.minibot.control.container.ContainerService
import com.minibot.control.container.DockerEngine
import com.minibot.control.container.WorkspaceService
import com.minibot.control.container.InteractiveExec
import com.minibot.control.session.SessionRecord
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class TerminalRequest(
    val action: String,
    val command: String? = null,
    val title: String? = null,
    val notify: Boolean = false,
    val tabId: String? = null,
    val tabIds: List<String> = emptyList(),
    val filter: String? = null,
    val full: Boolean = false,
    val input: String? = null,
    val key: String? = null,
    val submit: Boolean = true,
    val elevate: Boolean = false,
)

data class TerminalOutcome(val text: String, val data: String? = null)

/**
 * 云端 terminal：每个标签对应控制面持有的一个容器内常驻 sh 进程。
 * 标签只在控制面进程存活期间有效；容器重启后由用户重新 start。
 */
class CloudTerminalService(
    private val engine: DockerEngine,
    private val containers: ContainerService,
    private val workspaces: WorkspaceService,
    private val workspaceContainers: com.minibot.control.container.WorkspaceContainerManager,
) {
    private data class Tab(
        val id: String,
        val sessionId: String,
        val containerId: String,
        val title: String,
        val exec: InteractiveExec,
        val buffer: StringBuilder = StringBuilder(),
        var cursor: Int = 0,
        var closed: Boolean = false,
    ) {
        val lock = Object()
    }

    private val tabs = ConcurrentHashMap<String, Tab>()
    private val counter = AtomicInteger(0)

    fun execute(session: SessionRecord, request: TerminalRequest): TerminalOutcome {
        return when (request.action) {
            "start" -> start(session, request)
            "send" -> send(session, request)
            "key" -> key(session, request)
            "read" -> read(session, request)
            "close" -> close(request)
            else -> throw ToolException("invalid_arguments", "action 只能是 start/send/key/read/close")
        }
    }

    private fun start(session: SessionRecord, request: TerminalRequest): TerminalOutcome {
        val command = request.command?.trim()
        if (command.isNullOrEmpty()) throw ToolException("invalid_arguments", "start 需要 command")
        val workspaceId = session.workspaceId ?: throw ToolException("workspace_unavailable", "当前会话没有工作区")
        val workspaceContainer = workspaceContainers.ensureRunning(session.profileId, workspaceId)
        val containerId = workspaceContainer.containerId
        val id = "term-${counter.incrementAndGet()}"
        val title = request.title?.trim()?.takeIf { it.isNotEmpty() } ?: id
        lateinit var tab: Tab
        val shell = openShell(containerId, workspaceContainer.workspacePath, workspaceContainer.user) { stream, chunk ->
            val text = String(chunk, Charsets.UTF_8)
            synchronized(tab.lock) {
                tab.buffer.append(text)
                tab.lock.notifyAll()
            }
        }
        tab = Tab(id, session.id, containerId, title, shell)
        tabs[id] = tab
        // 工作区容器 root 的默认组是宿主 minibot，umask 0002 让新建文件保持同组可写，文件接口才能回改。
        shell.write("umask 0002\n")
        val timeout = if (request.notify) 30_000L else 5_000L
        val result = submit(tab, command, true, timeout)
        val data = buildJsonObject {
            put("tab_id", id)
            put("title", title)
            put("status", if (result.completed) "completed" else "running")
        }.toString()
        return TerminalOutcome(
            text = "终端 $id（$title）已启动。\n${result.text}".trim(),
            data = data,
        )
    }

    private fun send(session: SessionRecord, request: TerminalRequest): TerminalOutcome {
        val tab = tab(request.tabId)
        val input = request.input ?: throw ToolException("invalid_arguments", "send 需要 input")
        val result = submit(tab, input, request.submit, 5_000L)
        return TerminalOutcome("终端 ${tab.id} 输出：\n${result.text}".trim())
    }

    private fun key(session: SessionRecord, request: TerminalRequest): TerminalOutcome {
        val tab = tab(request.tabId)
        val key = request.key?.lowercase()?.trim()
            ?: throw ToolException("invalid_arguments", "key 需要 key")
        val bytes = when (key) {
            "enter" -> "\n"
            "tab" -> "\t"
            "esc", "escape" -> "\u001b"
            "backspace" -> "\u0008"
            "ctrl+c", "ctrlc" -> "\u0003"
            "ctrl+d", "ctrld" -> "\u0004"
            "ctrl+z", "ctrlz" -> "\u001a"
            "ctrl+l", "ctrll" -> "\u000c"
            "up" -> "\u001b[A"
            "down" -> "\u001b[B"
            "left" -> "\u001b[D"
            "right" -> "\u001b[C"
            else -> throw ToolException("invalid_arguments", "不支持的 key：$key")
        }
        synchronized(tab.lock) {
            val start = tab.buffer.length
            tab.exec.write(bytes)
            tab.lock.wait(300)
            return TerminalOutcome("终端 ${tab.id} 输出：\n${slice(tab, start)}".trim())
        }
    }

    private fun read(session: SessionRecord, request: TerminalRequest): TerminalOutcome {
        val requested = request.tabId?.trim()?.takeIf { it.isNotEmpty() }
        if (requested == null) {
            val list = tabs.values.filter { it.sessionId == session.id && !it.closed }
            val text = if (list.isEmpty()) "当前会话没有终端标签。" else list.joinToString("\n") {
                "- ${it.id}（${it.title}）：${if (it.closed) "closed" else "running"}"
            }
            return TerminalOutcome(text)
        }
        val tab = tab(requested)
        synchronized(tab.lock) {
            val start = if (request.full) 0 else tab.cursor
            val output = slice(tab, start)
            tab.cursor = tab.buffer.length
            val filtered = request.filter?.takeIf { it.isNotBlank() }?.let { pattern ->
                val regex = runCatching { Regex(pattern) }.getOrElse {
                    throw ToolException("invalid_arguments", "filter 不是合法正则：${it.message}")
                }
                val lines = output.lines().filter { regex.containsMatchIn(it) }
                if (lines.isEmpty()) "（本次输出 ${output.lines().size} 行，没有匹配 filter 的行）" else lines.joinToString("\n")
            } ?: output
            return TerminalOutcome(filtered.ifBlank { "（暂无新输出）" })
        }
    }

    private fun close(request: TerminalRequest): TerminalOutcome {
        val ids = (request.tabIds + listOfNotNull(request.tabId)).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ids.isEmpty()) throw ToolException("invalid_arguments", "close 需要 tab_id 或 tab_ids")
        val closed = mutableListOf<String>()
        ids.forEach { id ->
            tabs.remove(id)?.let { tab ->
                runCatching { tab.exec.close() }
                tab.closed = true
                closed += id
            }
        }
        return TerminalOutcome(
            if (closed.isEmpty()) "没有找到要关闭的终端标签：${ids.joinToString("、")}"
            else "已关闭终端标签：${closed.joinToString("、")}",
        )
    }

    private fun openShell(
        containerId: String,
        cwd: String,
        user: String,
        onOutput: (stream: String, chunk: ByteArray) -> Unit,
    ): InteractiveExec = engine.openInteractiveExec(containerId, cwd, onOutput, user)

    private fun tab(tabId: String?): Tab {
        val id = tabId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ToolException("invalid_arguments", "缺少 tab_id")
        return tabs[id]?.takeIf { !it.closed }
            ?: throw ToolException("terminal_not_found", "终端标签不存在或已关闭：$id")
    }

    private data class SubmitResult(val text: String, val completed: Boolean)

    private fun submit(tab: Tab, input: String, submit: Boolean, timeoutMs: Long): SubmitResult {
        synchronized(tab.lock) {
            val start = tab.buffer.length
            if (submit) {
                val token = "__MINIBOT_DONE_${UUID.randomUUID().toString().replace("-", "")}__"
                tab.exec.write("$input\n")
                tab.exec.write("printf '$token\\n'\n")
                val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(300L, 120_000L)
                while (!tab.closed && !tab.buffer.contains(token)) {
                    val remain = deadline - System.currentTimeMillis()
                    if (remain <= 0) break
                    tab.lock.wait(remain.coerceAtMost(1000L))
                }
                val output = slice(tab, start)
                tab.cursor = tab.buffer.length
                return SubmitResult(removeMarker(output), tab.buffer.contains(token))
            } else {
                tab.exec.write(input)
                tab.lock.wait(200)
                val output = slice(tab, start)
                tab.cursor = tab.buffer.length
                return SubmitResult(output, false)
            }
        }
    }

    private fun slice(tab: Tab, start: Int): String = synchronized(tab.lock) {
        val safeStart = start.coerceIn(0, tab.buffer.length)
        tab.buffer.substring(safeStart)
    }

    private fun removeMarker(output: String): String =
        output.replace(Regex("__MINIBOT_DONE_[0-9a-f]+__\\s*"), "").trimEnd()
}
