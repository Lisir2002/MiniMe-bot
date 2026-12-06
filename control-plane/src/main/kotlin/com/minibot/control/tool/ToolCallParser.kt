package com.minibot.control.tool

import com.minibot.control.model.ModelToolCall
import com.minibot.control.session.SessionRecord
import com.minibot.control.session.TurnRecord
import com.minibot.kernel.ToolPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 把模型的工具调用翻译成容器里的命令。
 *
 * 文件类工具不新增容器侧接口：统一走 /bin/sh 的只读命令，路径与参数在这里做完校验和转义，
 * 命令本身只允许落在 /workspace 内。工具分类（只读/写/命令）来自共享内核，
 * 保证云端和本地对「哪些能并行、哪些要审批」的判断一致。
 */
object ToolCallParser {
    private val json = Json { ignoreUnknownKeys = true }
    private const val WORKSPACE = "/workspace"
    private const val MAX_WRITE_BYTES = 32_000
    private const val HEREDOC = "MINIBOT_EOF"

    fun parse(call: ModelToolCall, turn: TurnRecord, session: SessionRecord): ToolRequest {
        if (call.name !in SUPPORTED) {
            throw ToolException("unsupported_tool", "Unsupported tool: ${call.name}")
        }
        val arguments = runCatching { json.parseToJsonElement(call.arguments).jsonObject }.getOrNull()
            ?: throw ToolException("invalid_arguments", "Tool arguments must be a JSON object")
        return when (call.name) {
            ToolPolicy.SHELL_EXEC -> parseShell(call, arguments, turn, session)
            ToolPolicy.FS_READ -> parseRead(call, arguments, turn, session)
            ToolPolicy.FS_LIST -> parseList(call, arguments, turn, session)
            ToolPolicy.FS_SEARCH -> parseSearch(call, arguments, turn, session)
            ToolPolicy.FS_WRITE -> parseWrite(call, arguments, turn, session)
            else -> throw ToolException("unsupported_tool", "Unsupported tool: ${call.name}")
        }
    }

    private fun parseShell(
        call: ModelToolCall,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val command = arguments["command"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: throw ToolException("invalid_command", "command is required")
        if (command.isBlank()) throw ToolException("invalid_command", "command is required")
        val cwd = arguments["cwd"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { resolvePath(it, session) }
        val timeoutMs = arguments["timeoutMs"]?.jsonPrimitive?.intOrNull?.toLong() ?: 120_000L
        return request(call, turn, session, command, cwd, timeoutMs)
    }

    private fun parseRead(
        call: ModelToolCall,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val path = resolvePath(arguments.string("path"), session)
        val start = (arguments["startLine"]?.jsonPrimitive?.intOrNull ?: 1).coerceAtLeast(1)
        val end = (arguments["endLine"]?.jsonPrimitive?.intOrNull ?: (start + 1999)).coerceAtLeast(start)
        if (end - start > 5000) throw ToolException("invalid_range", "一次最多读取 5000 行")
        val command = "sed -n ${quote("${start},${end}p")} -- ${quote(path)}"
        return request(call, turn, session, command, workspaceRoot(session), 60_000L)
    }

    private fun parseList(
        call: ModelToolCall,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val path = resolvePath(arguments.string("path"), session)
        val command = "ls -la -- ${quote(path)}"
        return request(call, turn, session, command, workspaceRoot(session), 60_000L)
    }

    private fun parseSearch(
        call: ModelToolCall,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val pattern = arguments.string("pattern")
            ?: throw ToolException("invalid_arguments", "pattern is required")
        if (pattern.isBlank()) throw ToolException("invalid_arguments", "pattern is required")
        val path = resolvePath(arguments.string("path"), session)
        val max = (arguments["maxResults"]?.jsonPrimitive?.intOrNull ?: 200).coerceIn(1, 1000)
        // grep 没有命中时退出码是 1，这里补 true，避免把「没搜到」当成工具失败。
        val command = "grep -rIn -m $max -- ${quote(pattern)} ${quote(path)} || true"
        return request(call, turn, session, command, workspaceRoot(session), 120_000L)
    }

    private fun parseWrite(
        call: ModelToolCall,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val path = resolvePath(arguments.string("path"), session)
        val content = arguments.string("content")
            ?: throw ToolException("invalid_arguments", "content is required")
        if (content.toByteArray(Charsets.UTF_8).size > MAX_WRITE_BYTES) {
            throw ToolException("content_too_large", "单次写入不能超过 32KB，请拆成多次或改用 shell.exec")
        }
        if (content.lineSequence().any { it.trim() == HEREDOC }) {
            throw ToolException("invalid_content", "内容里不能出现 $HEREDOC 这一行")
        }
        val root = workspaceRoot(session)
        val parent = path.substringBeforeLast('/', root).ifBlank { root }
        val command = "mkdir -p -- ${quote(parent)} && cat > ${quote(path)} <<'$HEREDOC'\n$content\n$HEREDOC"
        return request(call, turn, session, command, root, 60_000L)
    }

    private fun request(
        call: ModelToolCall,
        turn: TurnRecord,
        session: SessionRecord,
        command: String,
        cwd: String?,
        timeoutMs: Long,
    ): ToolRequest = ToolRequest(
        callId = call.id,
        turnId = turn.id,
        sessionId = session.id,
        tool = call.name,
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
    )

    /**
     * 把模型给的路径收拢到会话自己的工作区内。
     *
     * 模型始终把 `/workspace` 当成工作区根；服务端把它翻译成真实目录，例如
     * `/workspace/cloud-file`，这样同一容器里的多个工作区不会串。
     */
    private fun resolvePath(raw: String?, session: SessionRecord): String {
        val root = workspaceRoot(session)
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: "."
        if (value.length > 1024) throw ToolException("invalid_path", "path is too long")
        val candidate = when {
            value == "." || value == WORKSPACE -> root
            value.startsWith("$WORKSPACE/") -> root + value.removePrefix(WORKSPACE)
            value.startsWith("/") -> value
            else -> "$root/$value"
        }
        val segments = candidate.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." }) throw ToolException("invalid_path", "path must stay inside the workspace")
        val normalized = "/" + segments.joinToString("/")
        if (normalized != root && !normalized.startsWith("$root/")) {
            throw ToolException("invalid_path", "path must stay inside the workspace")
        }
        return normalized
    }

    private fun workspaceRoot(session: SessionRecord): String =
        session.workspacePath?.trim()?.takeIf { it.startsWith("$WORKSPACE/") } ?: WORKSPACE

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun Map<String, JsonElement>.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private val SUPPORTED = setOf(
        ToolPolicy.SHELL_EXEC,
        ToolPolicy.FS_READ,
        ToolPolicy.FS_LIST,
        ToolPolicy.FS_SEARCH,
        ToolPolicy.FS_WRITE,
    )
}
