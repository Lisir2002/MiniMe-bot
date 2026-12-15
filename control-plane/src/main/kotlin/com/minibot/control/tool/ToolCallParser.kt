package com.minibot.control.tool

import com.minibot.control.model.ModelToolCall
import com.minibot.control.session.SessionRecord
import com.minibot.control.session.TurnRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 把模型的工具调用翻译成容器里的命令。
 *
 * 云端对模型暴露的名字和参数与本地容器保持一致；这里同时接受旧版的 fs.* / shell.exec，
 * 避免历史客户端和旧会话在升级后立即失效。文件类工具不新增容器侧接口，统一走 /bin/sh，
 * 路径与参数在这里做完校验和转义，且只能落在当前会话的工作区内。
 */
object ToolCallParser {
    private val json = Json { ignoreUnknownKeys = true }
    private const val WORKSPACE = "/workspace"
    /** 插件工具统一前缀，与本地容器及插件 SDK 的命名保持一致。 */
    private const val PLUGIN_TOOL_PREFIX = "plugin__"
    private const val PLUGIN_TOOL_TIMEOUT_MS = 120_000L
    private const val MAX_READ_LINES = 2000
    /** 单块上限：一条命令里塞这么多 base64，容器内 sh 仍然稳定。 */
    private const val MAX_WRITE_BYTES = 12_000
    /** 整次写入上限：超过就要求拆多次，避免单条命令大到一个异常就全丢。 */
    private const val MAX_WRITE_TOTAL_BYTES = 4 * 1024 * 1024
    private const val MAX_LIST_LINES = 500
    private const val MAX_SEARCH_LINES = 500
    private const val DEFAULT_TIMEOUT_SECONDS = 120
    private const val MAX_TIMEOUT_SECONDS = 1800
    private const val BROWSER_TIMEOUT_MS = 90_000L
    private val BROWSER_ACTIONS = setOf(
        "navigate", "evaluate", "click", "fill", "select", "hover", "press",
        "getText", "getHtml", "getBackbone", "screenshot", "console",
        "wait", "scroll", "dialog", "back", "forward", "reload",
        "newTab", "closeTab", "selectTab", "listTabs",
    )

    fun parse(call: ModelToolCall, turn: TurnRecord, session: SessionRecord): ToolRequest {
        // 插件工具名不在内置工具表里，先按前缀分流，参数原样交给插件。
        if (call.name.startsWith(PLUGIN_TOOL_PREFIX)) {
            val arguments = runCatching { json.parseToJsonElement(call.arguments).jsonObject }.getOrNull()
                ?: throw ToolException("invalid_arguments", "Tool arguments must be a JSON object")
            return request(
                call = call,
                canonical = call.name,
                turn = turn,
                session = session,
                command = "plugin:${call.name}",
                cwd = null,
                timeoutMs = PLUGIN_TOOL_TIMEOUT_MS,
            ).copy(
                pluginTool = com.minibot.control.tool.PluginToolRequest(
                    name = call.name,
                    arguments = arguments,
                ),
            )
        }
        val canonical = CloudToolNames.canonical(call.name)
            ?: throw ToolException("unsupported_tool", "Unsupported tool: ${call.name}")
        val arguments = runCatching { json.parseToJsonElement(call.arguments).jsonObject }.getOrNull()
            ?: throw ToolException("invalid_arguments", "Tool arguments must be a JSON object")
        return when (canonical) {
            com.minibot.kernel.ToolPolicy.SHELL_EXEC -> parseBash(call, canonical, arguments, turn, session)
            com.minibot.kernel.ToolPolicy.FS_READ -> parseRead(call, canonical, arguments, turn, session)
            com.minibot.kernel.ToolPolicy.FS_LIST -> parseList(call, canonical, arguments, turn, session)
            com.minibot.kernel.ToolPolicy.FS_SEARCH -> parseSearch(call, canonical, arguments, turn, session)
            com.minibot.kernel.ToolPolicy.FS_WRITE -> parseWrite(call, canonical, arguments, turn, session)
            com.minibot.kernel.ToolPolicy.FS_EDIT -> parseEdit(call, canonical, arguments, turn, session)
            com.minibot.kernel.ToolPolicy.WEB_FETCH -> parseWebFetch(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.WEB_SEARCH -> parseWebSearch(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.TODO -> parseTodo(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.ASK_USER_QUESTION -> parseAskUserQuestion(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.PLAN_MODE -> parsePlanMode(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.SEND_FILE -> parseSendFile(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.GENERATE_IMAGE -> parseGenerateImage(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.TERMINAL -> parseTerminal(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.VIEW_IMAGE -> parseViewImage(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.MEMORY -> parseMemory(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.LOAD_SKILL -> parseLoadSkill(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.TASK -> parseTask(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.MESSAGE_PARENT -> parseMessageParent(call, canonical, turn, session, arguments)
            com.minibot.kernel.ToolPolicy.BROWSER -> parseBrowser(call, canonical, arguments, turn, session)
            else -> throw ToolException("unsupported_tool", "Unsupported tool: ${call.name}")
        }
    }

    private fun parseBrowser(
        call: ModelToolCall,
        canonical: String,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val action = arguments["action"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: throw ToolException("invalid_arguments", "action is required")
        if (action !in BROWSER_ACTIONS) {
            throw ToolException("invalid_browser_action", "Unsupported browser action: $action")
        }
        val argsJson = JsonObject(arguments).toString()
        val requestArgs = BrowserActionRequest(action, argsJson)
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = requestArgs.summary(),
            cwd = workspaceRoot(session),
            timeoutMs = BROWSER_TIMEOUT_MS,
        ).copy(browser = requestArgs)
    }

    private fun parseBash(
        call: ModelToolCall,
        canonical: String,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val command = arguments["command"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: throw ToolException("invalid_command", "command is required")
        if (command.isBlank()) throw ToolException("invalid_command", "command is required")
        val timeoutSeconds = arguments["timeout"]?.jsonPrimitive?.intOrNull?.toLong()
            ?: arguments["timeoutMs"]?.jsonPrimitive?.intOrNull?.toLong()?.div(1000)
            ?: DEFAULT_TIMEOUT_SECONDS.toLong()
        val timeoutMs = timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS.toLong()) * 1000L
        val cwd = arguments["cwd"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { resolvePath(it, session) }
            ?: workspaceRoot(session)
        val elevate = arguments["elevate"]?.jsonPrimitive?.booleanOrNull == true
        return request(call, canonical, turn, session, command, cwd, timeoutMs, elevate)
    }

    private fun parseRead(
        call: ModelToolCall,
        canonical: String,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val path = resolvePath(arguments.string("path"), session)
        val start = (arguments["start_line"]?.jsonPrimitive?.intOrNull
            ?: arguments["startLine"]?.jsonPrimitive?.intOrNull
            ?: 1).coerceAtLeast(1)
        val requestedEnd = arguments["end_line"]?.jsonPrimitive?.intOrNull
            ?: arguments["endLine"]?.jsonPrimitive?.intOrNull
        val end = minOf(
            requestedEnd?.coerceAtLeast(start) ?: (start + MAX_READ_LINES - 1),
            start + MAX_READ_LINES - 1,
        )
        val command = "sed -n ${quote("${start},${end}p")} -- ${quote(path)}"
        return request(
            call,
            canonical,
            turn,
            session,
            command,
            workspaceRoot(session),
            60_000L,
            filePath = path,
        ).copy(readStartLine = start)
    }

    private fun parseList(
        call: ModelToolCall,
        canonical: String,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val raw = arguments.string("args")
            ?: arguments.string("path")?.let { "-- $it" }
            ?: ""
        val command = buildListCommand(raw, session)
        return request(call, canonical, turn, session, command, workspaceRoot(session), 60_000L)
    }

    private fun parseSearch(
        call: ModelToolCall,
        canonical: String,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val raw = arguments.string("args")
        if (raw != null) {
            val command = buildSearchCommand(raw, session)
            return request(call, canonical, turn, session, command, workspaceRoot(session), 120_000L)
        }

        // 兼容旧版 fs.search 的结构化参数；新调用统一走 args。
        val pattern = arguments.string("pattern")
            ?: throw ToolException("invalid_arguments", "pattern is required")
        if (pattern.isBlank()) throw ToolException("invalid_arguments", "pattern is required")
        val path = resolvePath(arguments.string("path"), session)
        val max = (arguments["maxResults"]?.jsonPrimitive?.intOrNull ?: 200).coerceIn(1, 1000)
        val command = "grep -rIn -m $max -- ${quote(pattern)} ${quote(path)} || true"
        return request(call, canonical, turn, session, command, workspaceRoot(session), 120_000L)
    }

    private fun parseWrite(
        call: ModelToolCall,
        canonical: String,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val path = resolvePath(arguments.string("path"), session)
        val content = arguments.string("content")
            ?: throw ToolException("invalid_arguments", "content is required")
        val contentBytes = content.toByteArray(Charsets.UTF_8).size
        if (contentBytes > MAX_WRITE_TOTAL_BYTES) {
            throw ToolException(
                "content_too_large",
                "单次写入不能超过 ${MAX_WRITE_TOTAL_BYTES / 1024}KB：大文件请拆成多次 writeFile/appendFile，或改用 Bash 生成",
            )
        }
        val overwrite = arguments["overwrite"]?.jsonPrimitive?.booleanOrNull ?: true
        val root = workspaceRoot(session)
        val parent = path.substringBeforeLast('/', root).ifBlank { root }
        val existsGuard = if (overwrite) {
            ""
        } else {
            "if [ -e ${quote(path)} ]; then echo ${quote("File already exists: $path")} >&2; exit 17; fi; "
        }
        // 规范 id 里 appendFile 与 writeFile 同为 fs.write，只能看模型原始给的名字区分。
        val append = call.name.equals(CloudToolNames.APPEND_FILE, ignoreCase = true) || call.name == "fs.append"
        // 内容走 base64 单行传递：命令里只剩字母数字和引号包裹的无害串，
        // 不会被 heredoc 结束符、反引号、$ 展开或多层 shell 转义咬到。
        // 超过单块上限时按字节切块、逐块追加到临时文件，最后 mv 收口：
        // 中途失败不会留下半截目标文件，append 模式也会先带上原有内容。
        val chunks = chunkBytes(content.toByteArray(Charsets.UTF_8), MAX_WRITE_BYTES)
        val temp = "$path.minibot-tmp"
        val command = buildString {
            append(existsGuard)
            append("mkdir -p -- ").append(quote(parent))
            append("\n")
            if (append) {
                append("if [ -f ").append(quote(path)).append(" ]; then cat -- ").append(quote(path))
                append(" > ").append(quote(temp)).append("; else : > ").append(quote(temp)).append("; fi\n")
            } else {
                append(": > ").append(quote(temp)).append("\n")
            }
            chunks.forEach { payload ->
                append("printf %s ").append(quote(payload)).append(" | base64 -d >> ").append(quote(temp))
                append(" || { rm -f ").append(quote(temp)).append("; exit 1; }\n")
            }
            append("mv -f -- ").append(quote(temp)).append(' ').append(quote(path)).append(" || exit 1\n")
            append("printf ")
            // 格式串里的换行必须是字面量反斜杠 n，交给 printf 自己解释；
            // 写成 Kotlin 换行转义会让单引号跨行，容器里的 sh 报语法错误。
            append(quote(if (append) "Appended %s (%s bytes)\\n" else "Wrote %s (%s bytes)\\n"))
            append(' ')
            append(quote(path)).append(' ').append(contentBytes).append("\n")
            append("exit 0")
        }
        return request(call, canonical, turn, session, command, root, 60_000L, filePath = path, append = append)
    }

    private fun parseEdit(
        call: ModelToolCall,
        canonical: String,
        arguments: Map<String, JsonElement>,
        turn: TurnRecord,
        session: SessionRecord,
    ): ToolRequest {
        val containerPath = resolvePath(arguments.string("path"), session)
        val root = workspaceRoot(session)
        if (containerPath == root) throw ToolException("invalid_path", "不能直接编辑工作区根目录")
        // 工作区内走工作区文件服务（宿主机直读直写、原子替换）；工作区外走容器内读写。
        val outside = !containerPath.startsWith("$root/")
        val relative = if (outside) containerPath else containerPath.removePrefix("$root/")
        val rawEdits = arguments["edits"] as? kotlinx.serialization.json.JsonArray
            ?: throw ToolException("invalid_arguments", "edits is required")
        if (rawEdits.isEmpty()) throw ToolException("invalid_arguments", "edits is required")
        if (rawEdits.size > 32) throw ToolException("invalid_arguments", "一次最多提交 32 个编辑")
        val edits = rawEdits.mapIndexed { index, element ->
            val obj = element as? kotlinx.serialization.json.JsonObject
                ?: throw ToolException("invalid_arguments", "第 ${index + 1} 个编辑必须是对象")
            val oldString = obj["old_string"]?.jsonPrimitive?.contentOrNull
                ?: throw ToolException("invalid_arguments", "第 ${index + 1} 个编辑缺少 old_string")
            val newString = obj["new_string"]?.jsonPrimitive?.contentOrNull
                ?: throw ToolException("invalid_arguments", "第 ${index + 1} 个编辑缺少 new_string")
            if (oldString.isEmpty()) {
                throw ToolException("invalid_arguments", "第 ${index + 1} 个编辑的 old_string 不能为空")
            }
            if (oldString == newString) {
                throw ToolException("invalid_arguments", "第 ${index + 1} 个编辑没有产生变化")
            }
            TextEdit(
                oldString = oldString,
                newString = newString,
                replaceAll = obj["replace_all"]?.jsonPrimitive?.booleanOrNull == true,
            )
        }
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = "editFile $containerPath",
            cwd = root,
            timeoutMs = 60_000L,
            filePath = containerPath,
            fileEdit = FileEditRequest(relative, edits, containerPath = if (outside) containerPath else null),
        )
    }

    private fun parseWebSearch(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val query = arguments.string("query")?.trim()?.takeIf { it.isNotEmpty() }
            ?: arguments.string("objective")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ToolException("invalid_arguments", "query is required")
        if (query.length > 4_000) throw ToolException("invalid_arguments", "query is too long")
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = "websearch $query",
            cwd = workspaceRoot(session),
            timeoutMs = 45_000L,
        ).copy(webSearch = WebSearchRequest(query))
    }

    private fun parseTodo(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val items = arguments["items"] as? JsonArray
            ?: throw ToolException("invalid_arguments", "items 必须是数组")
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = "todo ${items.size} items",
            cwd = workspaceRoot(session),
            timeoutMs = 30_000L,
        ).copy(todo = TodoRequest(items.toString()))
    }

    private fun parseAskUserQuestion(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val questions = arguments["questions"] as? JsonArray
            ?: throw ToolException("invalid_arguments", "questions 必须是数组")
        if (questions.isEmpty() || questions.size > 4) {
            throw ToolException("invalid_arguments", "一次需要 1-4 个问题")
        }
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = "askUserQuestion ${questions.size} questions",
            cwd = workspaceRoot(session),
            timeoutMs = 620_000L,
        ).copy(askUserQuestion = AskQuestionRequest(questions.toString()))
    }

    private fun parsePlanMode(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val action = arguments.string("action")?.trim()?.lowercase()
            ?: throw ToolException("invalid_arguments", "action is required")
        if (action !in setOf("enter", "exit")) {
            throw ToolException("invalid_arguments", "action 只能是 enter/exit")
        }
        val reason = arguments.string("reason")?.trim()
            ?: throw ToolException("invalid_arguments", "reason is required")
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = "planMode $action",
            cwd = workspaceRoot(session),
            timeoutMs = 620_000L,
        ).copy(planMode = PlanModeRequest(action, reason))
    }

    private fun parseSendFile(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val rawPaths = arguments["paths"] as? JsonArray
            ?: throw ToolException("invalid_arguments", "paths 必须是数组")
        val paths = rawPaths.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        if (paths.isEmpty()) throw ToolException("invalid_arguments", "paths 不能为空")
        val names = (arguments["names"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .orEmpty()
        return request(
            call = call, canonical = canonical, turn = turn, session = session,
            command = "sendFile ${paths.size} files", cwd = workspaceRoot(session), timeoutMs = 60_000L,
        ).copy(sendFile = SendFileRequest(paths, names))
    }

    private fun parseGenerateImage(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val prompt = arguments.string("prompt")?.trim()
            ?: throw ToolException("invalid_arguments", "prompt is required")
        val n = arguments.string("n")?.toIntOrNull()?.coerceIn(1, 4) ?: 1
        val size = arguments.string("size")?.trim()?.takeIf { it.isNotEmpty() } ?: "1024x1024"
        val output = arguments.string("output_path")?.trim()?.takeIf { it.isNotEmpty() }
        val quality = arguments.string("quality")?.trim()?.lowercase()
            ?.takeIf { it in setOf("low", "medium", "high", "auto", "standard", "hd") }
        val background = arguments.string("background")?.trim()?.lowercase()
            ?.takeIf { it in setOf("transparent", "opaque", "auto") }
        val moderation = arguments.string("moderation")?.trim()?.takeIf { it.isNotEmpty() }
        return request(
            call = call, canonical = canonical, turn = turn, session = session,
            command = "generateImage ${prompt.take(120)}", cwd = workspaceRoot(session), timeoutMs = 240_000L,
        ).copy(generateImage = GenerateImageRequest(prompt, size, n, output, quality, background, moderation))
    }

    private fun parseTerminal(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val action = arguments.string("action")?.trim()?.lowercase()
            ?: throw ToolException("invalid_arguments", "action is required")
        if (action !in setOf("start", "send", "key", "read", "close")) {
            throw ToolException("invalid_arguments", "action 只能是 start/send/key/read/close")
        }
        val command = arguments.string("command")?.trim()?.takeIf { it.isNotEmpty() }
        val input = arguments.string("input")
        val key = arguments.string("key")
        val request = request(
            call = call, canonical = canonical, turn = turn, session = session,
            command = "terminal $action ${command ?: input ?: key ?: ""}".take(8000),
            cwd = workspaceRoot(session), timeoutMs = 30_000L,
        )
        return request.copy(
            terminal = TerminalRequest(
                action = action,
                command = command,
                title = arguments.string("title"),
                notify = arguments.string("notify")?.toBooleanStrictOrNull() == true,
                tabId = arguments.string("tab_id"),
                tabIds = (arguments["tab_ids"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                    .orEmpty(),
                filter = arguments.string("filter"),
                full = arguments.string("full")?.toBooleanStrictOrNull() == true,
                input = input,
                key = key,
                submit = arguments.string("submit")?.toBooleanStrictOrNull() ?: true,
                elevate = arguments.string("elevate")?.toBooleanStrictOrNull() == true,
            ),
        )
    }

    private fun parseTask(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val action = arguments.string("action")?.trim()?.lowercase() ?: "create"
        if (action !in setOf("create", "send", "read", "stop", "del", "list")) {
            throw ToolException("invalid_arguments", "unsupported task action: $action")
        }
        val tasks = arguments["tasks"]?.let { element ->
            val array = element as? JsonArray ?: throw ToolException("invalid_arguments", "tasks 必须是数组")
            array.map { raw ->
                val item = raw as? JsonObject ?: throw ToolException("invalid_arguments", "tasks 元素必须是对象")
                SubagentTaskInput(
                    prompt = item["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    description = item["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    agent = item["agent"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                    tier = item["tier"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                )
            }
        }.orEmpty()
        if (action == "create" && tasks.isEmpty() && arguments.string("prompt").isNullOrBlank()) {
            throw ToolException("invalid_arguments", "prompt 或 tasks 不能为空")
        }
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = "task $action",
            cwd = workspaceRoot(session),
            timeoutMs = 60_000L,
            subagent = SubagentRequest(
                action = action,
                id = arguments.string("id").orEmpty(),
                description = arguments.string("description").orEmpty(),
                prompt = arguments.string("prompt").orEmpty(),
                agent = arguments.string("agent")?.takeIf { it.isNotBlank() },
                tier = arguments.string("tier")?.takeIf { it.isNotBlank() },
                tasks = tasks,
                message = arguments.string("message").orEmpty(),
            ),
        )
    }

    private fun parseMessageParent(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest = request(
        call = call,
        canonical = canonical,
        turn = turn,
        session = session,
        command = "messageParent",
        cwd = workspaceRoot(session),
        timeoutMs = 30_000L,
        messageParent = arguments.string("message").orEmpty(),
    )

    private fun parseLoadSkill(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val name = arguments.string("skill_name")?.trim()
            ?: throw ToolException("invalid_arguments", "skill_name is required")
        if (name.isBlank()) throw ToolException("invalid_arguments", "skill_name is required")
        if (canonical == CloudToolNames.INSTALL_SKILL) {
            val scope = arguments.string("scope")?.trim()?.lowercase() ?: "project"
            if (scope !in setOf("global", "project")) {
                throw ToolException("invalid_arguments", "scope 必须是 global 或 project")
            }
            val source = arguments.string("source")?.trim()?.takeIf { it.isNotBlank() }
            return request(
                call = call,
                canonical = canonical,
                turn = turn,
                session = session,
                command = "installSkill ${name.take(80)} -> $scope",
                cwd = workspaceRoot(session),
                timeoutMs = 120_000L,
            ).copy(skillName = name, skillScope = scope, skillSource = source)
        }
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = "loadSkill ${name.take(120)}",
            cwd = workspaceRoot(session),
            timeoutMs = 60_000L,
        ).copy(skillName = name)
    }

    private fun parseMemory(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val action = arguments.string("action")?.trim()?.lowercase()
            ?: throw ToolException("invalid_arguments", "action is required")
        if (action !in setOf("read", "save", "edit", "delete", "list")) {
            throw ToolException("invalid_arguments", "unsupported memory action: $action")
        }
        val scope = arguments.string("scope")?.trim()?.lowercase() ?: "project"
        if (scope !in setOf("project", "global")) {
            throw ToolException("invalid_arguments", "scope 必须是 project 或 global")
        }
        val edits = arguments["edits"]?.let { element ->
            val array = element as? JsonArray ?: throw ToolException("invalid_arguments", "edits 必须是数组")
            array.map { raw ->
                val item = raw as? JsonObject ?: throw ToolException("invalid_arguments", "edits 元素必须是对象")
                val old = item["old_string"]?.jsonPrimitive?.contentOrNull
                    ?: throw ToolException("invalid_arguments", "edits.old_string is required")
                val new = item["new_string"]?.jsonPrimitive?.contentOrNull
                    ?: throw ToolException("invalid_arguments", "edits.new_string is required")
                TextEdit(
                    oldString = old,
                    newString = new,
                    replaceAll = item["replace_all"]?.jsonPrimitive?.booleanOrNull == true,
                )
            }
        }.orEmpty()
        if (action == "edit" && edits.isEmpty()) {
            throw ToolException("invalid_arguments", "edit 至少需要一条 edits")
        }
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = "memory $action",
            cwd = workspaceRoot(session),
            timeoutMs = 30_000L,
            memory = CloudMemoryRequest(
                action = action,
                name = arguments.string("name").orEmpty(),
                description = arguments.string("description").orEmpty(),
                content = arguments.string("content").orEmpty(),
                edits = edits,
                scope = scope,
            ),
        )
    }


    private fun parseViewImage(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val root = workspaceRoot(session)
        val images = (arguments["images"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { path -> path.isNotEmpty() } }
            ?.map { resolvePath(it, session) }
            .orEmpty()
        val legacy = arguments.string("path")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { resolvePath(it, session) }
        val id = arguments.string("id")?.trim()?.takeIf { it.isNotEmpty() }
        if (images.isNotEmpty() && id != null) {
            throw ToolException("invalid_arguments", "images 与 id 只能二选一")
        }
        if (images.isEmpty() && id == null && legacy == null) {
            throw ToolException(
                "invalid_arguments",
                "缺少参数：开新会话传 images（1~5 张图片路径），继续追问传 id 与 prompt",
            )
        }
        if (images.size > 5) throw ToolException("too_many_images", "一次最多 5 张图片")
        val prompt = (arguments.string("prompt") ?: arguments.string("question"))
            ?.trim()?.takeIf { it.isNotEmpty() }
        val detail = arguments.string("detail")?.trim()?.lowercase()
            ?.takeIf { it in setOf("low", "high", "original") } ?: "high"
        val summary = when {
            id != null -> "viewImage #$id"
            images.isNotEmpty() -> "viewImage " + images.joinToString(", ")
            else -> "viewImage $legacy"
        }
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = summary,
            cwd = root,
            timeoutMs = 90_000L,
            imageView = ImageViewRequest(
                paths = images,
                id = id,
                prompt = prompt,
                detail = detail,
                legacyPath = legacy,
                legacyQuestion = prompt,
            ),
        )
    }

    private fun parseWebFetch(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        arguments: Map<String, JsonElement>,
    ): ToolRequest {
        val url = arguments.string("url")?.trim()
            ?: throw ToolException("invalid_url", "url is required")
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw ToolException("invalid_url", "url 必须以 http:// 或 https:// 开头")
        }
        val format = arguments.string("format")?.lowercase()?.takeIf { it == "html" } ?: "text"
        return request(
            call = call,
            canonical = canonical,
            turn = turn,
            session = session,
            command = "webfetch $url",
            cwd = workspaceRoot(session),
            timeoutMs = 30_000L,
            webFetch = WebFetchRequest(url, format),
        )
    }

    /** 把本地 list 的 args 语法翻译成一条受约束的 ls 命令。 */
    private fun buildListCommand(rawArgs: String, session: SessionRecord): String {
        val tokens = parseShellWords(rawArgs)
            ?: throw ToolException("invalid_arguments", "args 中存在未闭合的引号")
        val (lsTokens, pipeSegments) = splitPipes(tokens)
            ?: throw ToolException("invalid_arguments", "管道符前缺少 ls 参数")
        val headLimit = pipeSegments.map { segment ->
            headLinesOf(segment)
                ?: throw ToolException("invalid_pipe", "list 仅支持 | head [-n N] 截断输出，不支持其它管道命令")
        }.minOrNull()
        val maxLines = minOf(headLimit ?: MAX_LIST_LINES, MAX_LIST_LINES)

        val options = mutableListOf<String>()
        val paths = mutableListOf<String>()
        var parseOptions = true
        for (token in lsTokens) {
            when {
                parseOptions && token == "--" -> parseOptions = false
                parseOptions && token.startsWith("--") -> {
                    if (token !in LONG_LS_OPTIONS) throw ToolException("invalid_arguments", "不支持的 ls 参数: $token")
                    options += token
                }
                parseOptions && token.startsWith("-") && token.length > 1 -> {
                    if (token.drop(1).any { it !in SHORT_LS_FLAGS }) {
                        throw ToolException("invalid_arguments", "不支持的 ls 参数: $token")
                    }
                    options += token
                }
                else -> paths += resolveArgPath(token, session)
            }
        }
        if (paths.isEmpty()) paths += workspaceRoot(session)
        val command = buildString {
            append("ls --color=never")
            options.forEach { append(' ').append(it) }
            paths.forEach { append(' ').append(quote(it)) }
            append(" | head -n ").append(maxLines)
        }
        return command
    }

    /** 把本地 search 的 args 语法翻译成一条受约束的 rg 命令。 */
    private fun buildSearchCommand(rawArgs: String, session: SessionRecord): String {
        val tokens = parseShellWords(rawArgs)
            ?: throw ToolException("invalid_arguments", "args 中存在未闭合的引号")
        if (tokens.isEmpty()) throw ToolException("invalid_arguments", "缺少必需参数：args")
        val (rgTokens, pipeSegments) = splitPipes(tokens)
            ?: throw ToolException("invalid_arguments", "管道符前缺少 rg 参数")
        val headLimit = pipeSegments.map { segment ->
            headLinesOf(segment)
                ?: throw ToolException("invalid_pipe", "search 仅支持 | head [-n N] 截断输出，不支持其它管道命令")
        }.minOrNull()
        val maxLines = minOf(headLimit ?: MAX_SEARCH_LINES, MAX_SEARCH_LINES)

        rgTokens.forEach { token ->
            if (token.startsWith("--") && DANGEROUS_RG_OPTIONS.any { token == it || token.startsWith("$it=") }) {
                throw ToolException("invalid_arguments", "不支持的 rg 参数: $token")
            }
        }
        val mapped = rgTokens.map { token -> mapSearchToken(token, session) }
        val rgCommand = buildString {
            append("rg --line-number --no-heading --with-filename --color=never")
            mapped.forEach { append(' ').append(quote(it)) }
            append(" || true")
        }
        val grepCommand = buildGrepFallback(rgTokens, session)
        val command = buildString {
            append("if command -v rg >/dev/null 2>&1; then ")
            append(rgCommand)
            append("; else ")
            append(grepCommand)
            append("; fi | head -n ").append(maxLines)
        }
        return command
    }

    /**
     * 云端基础镜像不一定带 ripgrep；用 BusyBox grep 兜底常见参数，
     * 保证 search 在最小容器里也能工作。
     */
    private fun buildGrepFallback(tokens: List<String>, session: SessionRecord): String {
        val patterns = mutableListOf<String>()
        val paths = mutableListOf<String>()
        var fixed = false
        var ignoreCase = false
        var parseOptions = true
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            when {
                parseOptions && token == "--" -> parseOptions = false
                parseOptions && token == "-F" -> fixed = true
                parseOptions && token == "-i" -> ignoreCase = true
                parseOptions && (token == "-e" || token == "--regexp") -> {
                    if (i + 1 >= tokens.size) throw ToolException("invalid_arguments", "$token 缺少参数")
                    patterns += tokens[++i]
                }
                parseOptions && (token == "-g" || token == "--glob") -> {
                    if (i + 1 >= tokens.size) throw ToolException("invalid_arguments", "$token 缺少参数")
                    i++
                    // BusyBox grep 没有等价的 glob 过滤，兜底时忽略该条件。
                }
                parseOptions && (token == "-n" || token == "--line-number" ||
                    token == "--no-heading" || token == "--with-filename" || token == "--hidden") -> Unit
                parseOptions && token.startsWith("-") -> Unit
                else -> {
                    if (patterns.isEmpty()) patterns += token else paths += mapSearchToken(token, session)
                }
            }
            i++
        }
        if (patterns.isEmpty()) throw ToolException("invalid_arguments", "缺少搜索内容")
        if (paths.isEmpty()) paths += workspaceRoot(session)
        return buildString {
            append("grep -rIn")
            if (ignoreCase) append(" -i")
            if (fixed) append(" -F")
            patterns.forEach { append(" -e ").append(quote(it)) }
            append(" --")
            paths.forEach { append(' ').append(quote(it)) }
            append(" || true")
        }
    }

    private fun mapSearchToken(token: String, session: SessionRecord): String = when {
        token.startsWith("$WORKSPACE/") || token == WORKSPACE -> mapWorkspacePath(token, session)
        token.startsWith("~/workspace") -> mapWorkspacePath(token.replaceFirst("~", WORKSPACE), session)
        token.startsWith("/") || token.startsWith("~") ->
            throw ToolException("invalid_path", "path must stay inside the workspace: $token")
        token.split('/').any { it == ".." } ->
            throw ToolException("invalid_path", "path must stay inside the workspace: $token")
        else -> token
    }

    private fun resolveArgPath(raw: String, session: SessionRecord): String {
        val value = raw.trim()
        if (value.isEmpty()) throw ToolException("invalid_path", "path is empty")
        if (value.length > 1024) throw ToolException("invalid_path", "path is too long")
        val candidate = when {
            value == "." -> workspaceRoot(session)
            value == WORKSPACE || value == "~/workspace" -> workspaceRoot(session)
            value.startsWith("$WORKSPACE/") -> mapWorkspacePath(value, session)
            value.startsWith("~/workspace/") -> mapWorkspacePath(value.replaceFirst("~", WORKSPACE), session)
            value.startsWith("/") || value.startsWith("~") ->
                throw ToolException("invalid_path", "path must stay inside the workspace: $value")
            else -> "$WORKSPACE/$value"
        }
        return resolvePath(candidate, session)
    }

    private fun mapWorkspacePath(path: String, session: SessionRecord): String {
        val root = workspaceRoot(session)
        val value = path.trim()
        // 模型有时直接给真实根路径；已经落在根内就原样返回，避免再拼一层。
        if (value == root || value.startsWith("$root/")) return value
        val suffix = value.removePrefix(WORKSPACE).trimStart('/')
        return if (suffix.isBlank()) root else "$root/$suffix"
    }

    private fun request(
        call: ModelToolCall,
        canonical: String,
        turn: TurnRecord,
        session: SessionRecord,
        command: String,
        cwd: String?,
        timeoutMs: Long,
        elevate: Boolean = false,
        fileEdit: FileEditRequest? = null,
        webFetch: WebFetchRequest? = null,
        imageView: ImageViewRequest? = null,
        memory: CloudMemoryRequest? = null,
        subagent: SubagentRequest? = null,
        messageParent: String? = null,
        filePath: String? = null,
        append: Boolean = false,
    ): ToolRequest = ToolRequest(
        callId = call.id,
        turnId = turn.id,
        sessionId = session.id,
        tool = CloudToolNames.displayName(canonical),
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        elevate = elevate,
        fileEdit = fileEdit,
        webFetch = webFetch,
        filePath = filePath,
        append = append,
        imageView = imageView,
        memory = memory,
        subagent = subagent,
        messageParent = messageParent,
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
            // resolveArgPath 可能已经把逻辑路径翻译成真实根；这里不能再把真实根当逻辑路径拼一次。
            value == root || value.startsWith("$root/") -> value
            value.startsWith("$WORKSPACE/") -> root + value.removePrefix(WORKSPACE)
            value.startsWith("~/workspace") -> root + value.removePrefix("~/workspace")
            value.startsWith("/") -> value
            else -> "$root/$value"
        }
        val segments = candidate.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." }) throw ToolException("invalid_path", "路径里不能包含 .. 片段")
        val normalized = "/" + segments.joinToString("/")
        // 与本地一致：工作区外的容器绝对路径同样可用（/etc、/tmp、/usr/local/bin 等）。
        // 真正的边界是"容器只挂当前工作区卷 + 出口策略"，不是路径白名单；
        // 再拦一次只会让模型学到一套和本地相反的路径习惯。
        return normalized
    }

    private fun workspaceRoot(session: SessionRecord): String =
        session.workspacePath?.trim()?.takeIf { it.startsWith("$WORKSPACE/") } ?: WORKSPACE

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** 按字节切块：每块各自 base64 编码后顺序拼接，解码结果与原字节完全一致。 */
    private fun chunkBytes(bytes: ByteArray, size: Int): List<String> {
        if (bytes.isEmpty()) return listOf("")
        val encoder = java.util.Base64.getEncoder()
        val chunks = ArrayList<String>((bytes.size + size - 1) / size)
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + size, bytes.size)
            chunks.add(encoder.encodeToString(bytes.copyOfRange(offset, end)))
            offset = end
        }
        return chunks
    }

    private fun Map<String, JsonElement>.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    /** 与本地 explorer 工具相同的 shell 词法：保留引号内空格，引号未闭合返回 null。 */
    private fun parseShellWords(input: String): List<String>? {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var tokenStarted = false
        var i = 0
        while (i < input.length) {
            val c = input[i]
            when {
                quote == '\'' -> {
                    if (c == '\'') quote = null else current.append(c)
                    tokenStarted = true
                }
                quote == '"' -> {
                    when (c) {
                        '"' -> quote = null
                        '\\' -> {
                            if (i + 1 < input.length) {
                                i++
                                current.append(input[i])
                            } else current.append(c)
                        }
                        else -> current.append(c)
                    }
                    tokenStarted = true
                }
                c.isWhitespace() -> {
                    if (tokenStarted) {
                        result.add(current.toString())
                        current.clear()
                        tokenStarted = false
                    }
                }
                c == '\'' || c == '"' -> {
                    quote = c
                    tokenStarted = true
                }
                c == '\\' -> {
                    if (i + 1 < input.length) {
                        i++
                        current.append(input[i])
                    } else current.append(c)
                    tokenStarted = true
                }
                else -> {
                    current.append(c)
                    tokenStarted = true
                }
            }
            i++
        }
        if (quote != null) return null
        if (tokenStarted) result.add(current.toString())
        return result
    }

    private fun splitPipes(tokens: List<String>): Pair<List<String>, List<List<String>>>? {
        val pipeIndex = tokens.indexOf("|")
        if (pipeIndex < 0) return tokens to emptyList()
        val headTokens = tokens.subList(0, pipeIndex)
        if (headTokens.isEmpty()) return null
        val segments = mutableListOf<List<String>>()
        var i = pipeIndex
        while (i < tokens.size) {
            if (tokens[i] != "|") return null
            i++
            val segment = mutableListOf<String>()
            while (i < tokens.size && tokens[i] != "|") {
                segment += tokens[i]
                i++
            }
            if (segment.isEmpty()) return null
            segments += segment
        }
        return headTokens to segments
    }

    private fun headLinesOf(segment: List<String>): Int? = when {
        segment.isEmpty() -> null
        segment[0] != "head" -> null
        segment.size == 1 -> 10
        segment.size == 2 -> {
            val n = segment[1]
            if (n.length > 1 && n[0] == '-' && n.drop(1).all(Char::isDigit)) n.drop(1).toIntOrNull() else null
        }
        segment.size == 3 && segment[1] == "-n" -> {
            val n = segment[2]
            if (n.isNotEmpty() && n.all(Char::isDigit)) n.toIntOrNull() else null
        }
        else -> null
    }

    private val SHORT_LS_FLAGS = setOf('a', 'A', 'l', 'R', 'd', '1', 'h', 'r', 't', 'S', 'v', 'f')
    private val LONG_LS_OPTIONS = setOf(
        "--all", "--almost-all", "--long", "--recursive", "--directory",
        "--human-readable", "--reverse", "--time", "--size",
    )
    private val DANGEROUS_RG_OPTIONS = setOf(
        "--pre", "--pre-glob", "--search-zip", "--hostname-bin", "--hyperlink-format",
    )
}
