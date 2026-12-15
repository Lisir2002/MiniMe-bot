package com.minibot.control.tool

import com.minibot.control.container.ContainerException
import com.minibot.control.container.ContainerFileService
import com.minibot.control.container.ContainerService
import com.minibot.control.container.DockerEngine
import com.minibot.control.container.WorkspaceService
import com.minibot.control.session.EventStore
import com.minibot.control.session.SessionRecord
import com.minibot.control.session.TurnRecord
import com.minibot.kernel.ToolClass
import com.minibot.kernel.ToolPolicy
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import org.slf4j.LoggerFactory

interface ToolExecutor {
    suspend fun execute(turn: TurnRecord, session: SessionRecord, request: ToolRequest): ToolResult

    suspend fun executeAfterApproval(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        approvalId: String,
    ): ToolResult
}

class DockerToolExecutor(
    private val engine: DockerEngine,
    private val containers: ContainerService,
    private val events: EventStore,
    private val approvals: ApprovalService,
    private val containerFiles: ContainerFileService? = null,
    private val dataDir: Path,
    /** 默认档：写文件、跑普通命令这类需要人看一眼的操作。 */
    private val approvalTimeoutMs: Long = 1_800_000L,
    private val maxExecPerContainer: Int = 4,
    private val webFetchService: WebFetchService = WebFetchService(),
    private val memories: CloudMemoryService? = null,
    private val subagents: CloudTaskService? = null,
    private val browsers: CloudBrowserService? = null,
    private val imageText: com.minibot.control.container.ImageTextService? = null,
    private val webSearchService: WebSearchService = WebSearchService(),
    private val todos: CloudTodoService? = null,
    private val interactions: CloudInteractionService? = null,
    private val media: CloudMediaService? = null,
    private val terminals: CloudTerminalService? = null,
    private val workspaces: WorkspaceService? = null,
    private val workspaceContainers: com.minibot.control.container.WorkspaceContainerManager? = null,
    private val skills: CloudSkillService? = null,
    /** 视觉服务：云端 viewImage 的识图主路径，缺失时退回 OCR。 */
    private val visionService: CloudVisionService? = null,
    /** 容器根文件读写：工作区外文件的读与局部编辑走它，避免宿主机路径映射。 */
    private val rootFiles: com.minibot.control.container.ContainerRootFileService? = null,
    /** 子代理定义目录：用于按定义裁剪工具面，并在执行层挡住越权调用。 */
    private val agentDefinitions: com.minibot.control.subagent.CloudAgentDefinitionService? = null,
    /** 授权规则：工作区/全局 permissions.json 的读取与判定，命中放行就不再弹审批。 */
    private val permissions: com.minibot.control.permission.ToolPermissionEvaluator? = null,
    /** 插件运行时：plugin__ 前缀的工具交给用户容器里的插件进程执行。 */
    private val plugins: com.minibot.control.plugin.CloudPluginService? = null,
) : ToolExecutor {
    /** 因审批超时被跳过的命令：key 含轮次，值记录时间，过期后自然失效。 */
    private val skippedApprovals = ConcurrentHashMap<String, Long>()

    private val permits = ConcurrentHashMap<String, Semaphore>()

    /**
     * 每容器一把写锁：同一容器里多个会话（父子、兄弟子代理）可以并行读、并行跑模型，
     * 但改文件和执行命令必须排队，避免两轮同时改同一份文件把对方的改动盖掉。
     * 只护住"真正执行"这一小段，不覆盖审批等待，否则并行度会被审批拖回串行。
     */
    private val writeLocks = ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    /** 每会话「读到过的文件指纹」，写前比对，拦住跨时刻的过期覆盖。 */
    private val fileVersions = CloudFileVersions()
    private val logRoot = dataDir.resolve("volumes").toAbsolutePath().normalize()

    override suspend fun execute(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
    ): ToolResult = executeInternal(turn, session, request, approvalId = null)

    override suspend fun executeAfterApproval(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        approvalId: String,
    ): ToolResult = executeInternal(turn, session, request, approvalId)

    private val logger = LoggerFactory.getLogger(DockerToolExecutor::class.java)

    /**
     * 审批等待时长按风险分级。
     *
     * 只读命令看懂就行，给 10 分钟；删除、部署这类高风险操作经常需要人确认清楚，给 45 分钟；
     * 其余写操作保持 30 分钟。分级只影响"多久算过期"，不影响是否要确认。
     */
    private fun approvalTimeoutFor(risk: ToolRisk, baseTimeoutMs: Long): Long {
        // 配置本身就很短（联调、压测）说明部署者有意让审批尽快作废，分级不再拉长或压缩它。
        if (baseTimeoutMs < MIN_CLASSIFIED_APPROVAL_TIMEOUT_MS) return baseTimeoutMs
        return when (risk) {
            ToolRisk.SAFE -> minOf(baseTimeoutMs, 600_000L)
            ToolRisk.DANGER -> maxOf(baseTimeoutMs, 2_700_000L)
            ToolRisk.CONFIRM -> baseTimeoutMs
        }
    }

    private fun approvalKey(turnId: String, tool: String, commandPreview: String): String =
        "$turnId|$tool|" + commandPreview.take(200)

    private fun isAlreadySkipped(key: String): Boolean {
        val at = skippedApprovals[key] ?: return false
        if (System.currentTimeMillis() - at > SKIPPED_APPROVAL_TTL_MS) {
            skippedApprovals.remove(key)
            return false
        }
        return true
    }

    private fun markSkipped(key: String) {
        if (skippedApprovals.size > 2_000) {
            val deadline = System.currentTimeMillis() - SKIPPED_APPROVAL_TTL_MS
            skippedApprovals.entries.removeIf { it.value < deadline }
        }
        skippedApprovals[key] = System.currentTimeMillis()
    }

    private suspend fun executeInternal(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        approvalId: String?,
    ): ToolResult {
        val startedAt = System.currentTimeMillis()
        // 只有 shell 命令需要按内容判风险；文件读写走内核里的固定分类，
        // 读操作永远不会因为文件名里带 sudo 之类的词就被要求审批。
        val canonical = CloudToolNames.canonical(request.tool) ?: request.tool
        val effectiveMode = interactions?.currentMode(session.id) ?: session.mode
        if (effectiveMode == "PLAN" &&
            canonical !in setOf(ToolPolicy.ASK_USER_QUESTION, ToolPolicy.PLAN_MODE) &&
            ToolPolicy.classOf(canonical) != ToolClass.READ
        ) {
            val denied = failedResult(request.callId, startedAt, "mode_denied")
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = failurePayload(request, denied),
            )
            return denied
        }
        // 子代理定义的白名单是硬约束：模型可能凭历史记忆调用未暴露的工具，这里再挡一次。
        val definition = agentDefinitions?.definitionOf(session)
        if (definition != null) {
            val allowed = definition.filterTools(ToolCatalog.specNames()).toSet()
            val permitted = request.tool in allowed || canonical in allowed
            if (!permitted) {
                val denied = failedResult(request.callId, startedAt, "tool_not_allowed")
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = "tool.failed",
                    payloadJson = failurePayload(request, denied),
                )
                return denied
            }
        }
        val baseRisk = if (
            // 插件工具的行为由插件自己决定，宿主看不到它做什么，默认按"需要人看一眼"处理，
            // 用户选"始终允许"后由授权规则记住，后续同类调用不再弹窗。
            request.pluginTool != null
        ) {
            ToolRisk.CONFIRM
        } else if (
            (canonical == ToolPolicy.MEMORY && request.memory?.action in setOf("read", "list")) ||
            (canonical == ToolPolicy.TASK && request.subagent?.action in setOf("read", "list", "send")) ||
            canonical == ToolPolicy.MESSAGE_PARENT ||
            canonical == ToolPolicy.TODO ||
            canonical == ToolPolicy.ASK_USER_QUESTION ||
            (canonical == ToolPolicy.TERMINAL && request.terminal?.action == "read") ||
            (canonical == ToolPolicy.BROWSER && request.browser?.action in BROWSER_READ_ONLY_ACTIONS)
        ) {
            ToolRisk.SAFE
        } else {
            when (ToolPolicy.classOf(canonical)) {
                // 与本地 BUILD 模式一致：读操作直接放行，写文件和命令默认询问；
                // 命令里的灾难性删除仍升级为 DANGER，交给审批层一次性确认。
                ToolClass.READ -> ToolRisk.SAFE
                ToolClass.WRITE -> ToolRisk.CONFIRM
                ToolClass.EXEC -> ShellRiskClassifier.classify(request.command)
            }
        }
        // 授权规则先于风险分级：命中已记忆的 allow 就直接放行，命中 deny 连审批都不弹。
        // 审批通过后的复跑（approvalId != null）不再评估，否则刚放行的调用会被自己再拦一次。
        val ruleTool = CloudToolNames.displayName(canonical)
        val ruleDecision = if (approvalId == null) {
            permissions?.evaluate(
                profileId = session.profileId,
                workspaceId = session.workspaceId,
                tool = ruleTool,
                // 只有 Bash 承载真正的 shell 命令；terminal/browser 等工具的命令字段是内部信令，
                // 按整工具规则处理，否则会把 `terminal start` 当成待分析的命令。
                command = request.command,
                isShell = canonical == ToolPolicy.SHELL_EXEC,
            )
        } else {
            null
        }
        if (ruleDecision?.verdict == com.minibot.control.permission.ToolPermissionEvaluator.Verdict.DENY) {
            val result = failedResult(request.callId, startedAt, "tool_denied_by_rule")
                .copy(stderrPreview = ruleDecision.reason ?: "该调用被授权规则拒绝")
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = failurePayload(request, result),
            )
            return result
        }
        val risk = if (ruleDecision?.verdict == com.minibot.control.permission.ToolPermissionEvaluator.Verdict.ALLOW) {
            ToolRisk.SAFE
        } else {
            baseRisk
        }
        // 高危命令即便给出可记忆前缀也不落库：灾难性删除这类操作每次都要人看一眼。
        val rememberable = if (risk == ToolRisk.DANGER) emptyList() else ruleDecision?.rememberablePatterns.orEmpty()
        val rememberDisabled = if (risk == ToolRisk.DANGER) {
            "高危操作仅支持单次放行"
        } else {
            ruleDecision?.rememberDisabledReason
        }
        val timeoutMs = request.timeoutMs.coerceIn(1_000L, 1_800_000L)
        try {
            validate(request, session)
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = failurePayload(request, result),
            )
            return result
        }
        val commandPreview = request.command.take(32_768)
        if (approvalId == null) {
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.started",
                payloadJson = buildJsonObject {
                    put("callId", request.callId)
                    put("tool", request.tool)
                    put("command", commandPreview)
                    put("cwd", request.cwd ?: session.workspacePath ?: "/workspace")
                    put("risk", risk.name)
                    put("timeoutMs", timeoutMs)
                }.toString(),
            )
        }

        var createdApproval: ApprovalRecord? = null
        val approvalStatus = if (approvalId != null) {
            val approval = approvals.find(approvalId)
                ?: throw ToolException("approval_not_found", "Approval not found", 404)
            if (approval.turnId != turn.id) {
                throw ToolException("approval_turn_mismatch", "Approval belongs to another turn", 409)
            }
            approval.status
        } else if (risk != ToolRisk.SAFE || request.elevate) {
            val approvalKey = approvalKey(turn.id, request.tool, commandPreview)
            if (isAlreadySkipped(approvalKey)) {
                // 同一轮次里同一条命令已经因为超时被跳过：不再重复打扰用户，
                // 直接把结论回给模型，让它去说明没做，而不是反复弹同一张卡片。
                return ToolResult(
                    callId = request.callId,
                    exitCode = null,
                    durationMs = System.currentTimeMillis() - startedAt,
                    stdoutPreview = "",
                    stderrPreview = "",
                    truncated = false,
                    outputRef = null,
                    denied = true,
                    errorCode = "approval_skipped_after_timeout",
                )
            }
            createdApproval = approvals.request(
                turnId = turn.id,
                sessionId = session.id,
                request = ToolApprovalRequest(
                    callId = request.callId,
                    tool = ruleTool,
                    ruleTool = ruleTool,
                    command = commandPreview,
                    risk = risk,
                    timeoutMs = timeoutMs,
                    rememberablePatterns = rememberable,
                    rememberDisabledReason = rememberDisabled,
                ),
                timeoutMs = approvalTimeoutFor(risk, approvalTimeoutMs),
                waitForDecision = false,
            )
            // 子代理会话里发起的审批：父会话也写一条，父界面才能当场弹出授权卡片。
            val parentId = session.parentSessionId
            if (parentId != null && parentId.isNotBlank()) {
                events.append(
                    sessionId = parentId,
                    turnId = turn.id,
                    messageId = null,
                    type = "approval.requested",
                    payloadJson = buildJsonObject {
                        put("approvalId", createdApproval.id)
                        put("callId", request.callId)
                        put("tool", request.tool)
                        put("command", commandPreview)
                        put("risk", risk.name)
                        put("expiresAt", createdApproval.expiresAt)
                        put("subagentSessionId", session.id)
                        put("subagentTitle", session.title)
                    }.toString(),
                )
            }
            createdApproval.status
        } else {
            null
        }
        if (approvalStatus != null && approvalStatus != ApprovalStatus.APPROVED) {
            val pending = approvalStatus == ApprovalStatus.PENDING
            if (!pending) {
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = "tool.cancelled",
                    payloadJson = buildJsonObject {
                        put("callId", request.callId)
                        put("reason", "approval_${approvalStatus.name.lowercase()}")
                    }.toString(),
                )
            }
            if (approvalStatus == ApprovalStatus.EXPIRED) {
                // 记下来：这一轮里同一条命令不再重复请求确认。
                markSkipped(approvalKey(turn.id, request.tool, commandPreview))
            }
            return ToolResult(
                callId = request.callId,
                exitCode = null,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = "",
                stderrPreview = "",
                truncated = false,
                outputRef = null,
                denied = !pending,
                errorCode = if (pending) "approval_pending" else "approval_${approvalStatus.name.lowercase()}",
                approvalPending = pending,
                approvalId = approvalId ?: createdApproval?.id,
            )
        }

        if (request.askUserQuestion != null) {
            return executeAsk(turn, session, request, startedAt)
        }

        if (request.planMode != null) {
            return executePlanMode(turn, session, request, startedAt)
        }

        if (request.sendFile != null) {
            return executeSendFile(turn, session, request, startedAt)
        }

        if (request.generateImage != null) {
            return executeGenerateImage(turn, session, request, startedAt)
        }

        if (request.terminal != null) {
            return executeTerminal(turn, session, request, startedAt)
        }

        if (request.subagent != null) {
            return executeTask(turn, session, request, startedAt)
        }

        if (request.messageParent != null) {
            return executeMessageParent(turn, session, request, startedAt)
        }

        if (request.imageView != null) {
            return executeViewImage(turn, session, request, startedAt)
        }
        if (request.browser != null) {
            return executeBrowser(turn, session, request, startedAt)
        }

        if (request.memory != null) {
            return executeMemory(turn, session, request, startedAt)
        }

        if (request.skillName != null) {
            return executeSkill(turn, session, request, startedAt)
        }

        if (request.webSearch != null) {
            return executeWebSearch(turn, session, request, startedAt)
        }

        if (request.todo != null) {
            return executeTodo(turn, session, request, startedAt)
        }

        if (request.webFetch != null) {
            return executeWebFetch(turn, session, request, startedAt)
        }

        if (request.pluginTool != null) {
            return executePluginTool(turn, session, request, startedAt)
        }

        if (request.fileEdit != null) {
            return executeFileEdit(turn, session, request, startedAt)
        }

        val workspaceId = session.workspaceId
            ?: return failedResult(request.callId, startedAt, "workspace_unavailable")
        val workspaceContainer = try {
            if (workspaceContainers != null) {
                workspaceContainers.ensureRunning(session.profileId, workspaceId)
            } else {
                // 兼容只装配旧 ContainerService 的测试/嵌入场景；生产路径由工作区容器提供 root。
                val summary = containers.ensureRunning(session.profileId)
                val id = summary.instance.containerId
                    ?: return failedResult(request.callId, startedAt, "container_unavailable")
                com.minibot.control.container.WorkspaceContainerHandle(
                    id,
                    session.workspacePath ?: "/workspace",
                    // 与生产路径（工作区容器）保持同一身份，避免回退分支里权限模型突然变化。
                    user = "0:1000",
                )
            }
        } catch (error: Exception) {
            val result = failedResult(request.callId, startedAt, "workspace_container_unavailable")
                .copy(stderrPreview = error.message.orEmpty())
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = failurePayload(request, result),
            )
            return result
        }
        val containerId = workspaceContainer.containerId

        val semaphore = permits.computeIfAbsent(session.profileId) {
            Semaphore(maxExecPerContainer)
        }
        semaphore.acquire()
        try {
            // 写类工具与命令再抢一次容器级写锁；读操作不抢，保持并行。
            val writeLock = if (ToolPolicy.classOf(canonical) == ToolClass.READ) {
                null
            } else {
                writeLocks.computeIfAbsent(session.profileId) { kotlinx.coroutines.sync.Mutex() }
            }
            writeLock?.lock()
            var output: ToolOutput? = null
            try {
                // 版本校验放在写锁内：校验与写入之间不能再插入同容器其他写，否则两个写会双双通过比对。
                if (canonical == ToolPolicy.FS_WRITE) {
                    staleWriteGuard(turn, session, request, containerId, workspaceContainer.user, startedAt)
                        ?.let { return it }
                }
                val logDir = logDir(session.profileId, turn.id)
                output = ToolOutput(
                    events = events,
                    sessionId = session.id,
                    turnId = turn.id,
                    callId = request.callId,
                    logDir = logDir,
                    // readFile 的预览放宽到与本地一致的 200KB；命令类仍按 64KB 限，避免刷屏占满上下文。
                    previewLimit = if (canonical == ToolPolicy.FS_READ) READ_FILE_PREVIEW_CHARS else DEFAULT_PREVIEW_CHARS,
                )
                // 工作区容器只挂当前工作区卷；容器内 root 也看不到兄弟工作区。
                val execResult = engine.exec(
                    containerId = containerId,
                    command = request.command,
                    cwd = request.cwd ?: session.workspacePath ?: "/workspace",
                    timeoutMs = timeoutMs,
                    user = workspaceContainer.user,
                    turnTag = turn.id,
                    onChunk = { stream, chunk ->
                        output.accept(stream, chunk)
                    },
                )
                output.flushAll()
                // 读成功记下指纹，写成功刷新指纹：前者建立比对基线，后者避免同会话连续写被自己判成冲突。
                if (execResult.exitCode == 0 && request.filePath != null &&
                    (canonical == ToolPolicy.FS_READ || canonical == ToolPolicy.FS_WRITE)
                ) {
                    refreshFingerprint(session, request.filePath, containerId, workspaceContainer.user)
                }
                // 截断时把完整输出落到工作区，outputRef 给容器内路径：
                // 宿主机路径在容器里读不到，模型照着 path 去读只会撞死链。
                val spilled = if (output.truncated) spillOutput(session, request.callId, output.readStdout()) else null
                val stdoutPreview = if (canonical == ToolPolicy.FS_READ && output.truncated) {
                    readFilePreview(output.stdoutPreview, request.readStartLine ?: 1, spilled)
                } else {
                    output.stdoutPreview
                }
                val result = ToolResult(
                    callId = request.callId,
                    exitCode = execResult.exitCode,
                    durationMs = execResult.durationMs,
                    stdoutPreview = stdoutPreview,
                    stderrPreview = output.stderrPreview,
                    truncated = output.truncated,
                    outputRef = spilled,
                    timedOut = execResult.timedOut,
                    errorCode = if (execResult.timedOut) "tool_timeout" else if (execResult.exitCode == 0) null else "tool_exit_nonzero",
                )
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = if (result.errorCode == null) "tool.completed" else "tool.failed",
                    payloadJson = resultPayload(request, result),
                )
                return result
            } catch (error: Exception) {
                output?.flushAll()
                val result = failedResult(request.callId, startedAt, "tool_execution_failed")
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = "tool.failed",
                    payloadJson = failurePayload(request, result),
                )
                return result
            } finally {
                output?.close()
                writeLock?.unlock()
            }
        } finally {
            // 名额必须无条件归还：轮次被取消时等锁会抛 CancellationException，
            // 漏掉这一层，该容器的并发名额会被永久吃掉。
            semaphore.release()
        }
    }

    private fun executeTerminal(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val terminal = request.terminal ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = terminals ?: return failedResult(request.callId, startedAt, "tool_runtime_unavailable")
        return try {
            val outcome = service.execute(session, terminal)
            val truncated = outcome.text.length > TERMINAL_PREVIEW_CHARS
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = previewText(outcome.text, TERMINAL_PREVIEW_CHARS),
                stderrPreview = "",
                truncated = truncated,
                // 截断时把完整输出落到工作区，模型与用户都能按这个路径读全量，不再丢内容。
                outputRef = if (truncated) spillOutput(session, request.callId, outcome.text) else null,
                data = outcome.data,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        } catch (error: Exception) {
            val result = failedResult(request.callId, startedAt, "terminal_failed")
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private fun executeSendFile(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val send = request.sendFile ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = media ?: return failedResult(request.callId, startedAt, "tool_runtime_unavailable")
        return try {
            val outcome = service.sendFiles(session, send)
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = outcome.text.take(24_576),
                stderrPreview = "",
                truncated = false,
                outputRef = null,
                data = outcome.data,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        } catch (error: Exception) {
            val result = failedResult(request.callId, startedAt, "send_file_failed")
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private fun executeGenerateImage(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val image = request.generateImage ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = media ?: return failedResult(request.callId, startedAt, "tool_runtime_unavailable")
        return try {
            val outcome = service.generateImage(session, image)
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = outcome.text.take(24_576),
                stderrPreview = "",
                truncated = false,
                outputRef = null,
                data = outcome.data,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        } catch (error: Exception) {
            val result = failedResult(request.callId, startedAt, "image_generation_failed")
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private suspend fun executeAsk(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val ask = request.askUserQuestion ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = interactions ?: return failedResult(request.callId, startedAt, "tool_runtime_unavailable")
        return try {
            val outcome = service.ask(session, turn.id, ask)
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = outcome.text.take(24_576),
                stderrPreview = "",
                truncated = false,
                outputRef = null,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private suspend fun executePlanMode(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val plan = request.planMode ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = interactions ?: return failedResult(request.callId, startedAt, "tool_runtime_unavailable")
        return try {
            val text = if (plan.action == "enter") {
                service.enterPlan(session, turn.id, plan)
                "已进入 PLAN 模式：只做只读探索和方案设计，写文件、改文件与命令会被拒绝。"
            } else {
                service.exitPlan(session, turn.id, plan)
            }
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = text,
                stderrPreview = "",
                truncated = false,
                outputRef = null,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private fun executeTask(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val subagent = request.subagent ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = subagents ?: return failedResult(request.callId, startedAt, "tool_runtime_unavailable")
        return try {
            val text = service.execute(session, subagent)
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = text,
                stderrPreview = "",
                truncated = false,
                outputRef = null,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private fun executeWebSearch(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val search = request.webSearch ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        return try {
            val outcome = webSearchService.search(search)
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = previewText(outcome.text, WEB_PREVIEW_CHARS),
                stderrPreview = "",
                truncated = outcome.text.length > WEB_PREVIEW_CHARS,
                outputRef = null,
                data = outcome.data,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private fun executeTodo(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val todo = request.todo ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = todos ?: return failedResult(request.callId, startedAt, "tool_runtime_unavailable")
        return try {
            val outcome = service.replace(session.id, todo)
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = outcome.data,
                stderrPreview = "",
                truncated = false,
                outputRef = null,
                data = outcome.data,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "todo.updated",
                payloadJson = outcome.data,
            )
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
                .copy(stderrPreview = error.message.orEmpty())
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private fun executeMessageParent(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val message = request.messageParent.orEmpty()
        val service = subagents ?: return failedResult(request.callId, startedAt, "tool_runtime_unavailable")
        return try {
            val text = service.messageParent(session, message)
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = text,
                stderrPreview = "",
                truncated = false,
                outputRef = null,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private suspend fun executeBrowser(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val action = request.browser ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = browsers ?: return failedResult(request.callId, startedAt, "browser_bridge_unavailable")
        return try {
            val outcome = service.execute(turn, session, action)
            if (outcome.data == null) {
                val result = failedResult(request.callId, startedAt, outcome.errorCode ?: "browser_failed").copy(
                    timedOut = outcome.timedOut,
                    stderrPreview = outcome.errorMessage.orEmpty(),
                )
                events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
                return result
            }
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = outcome.data.take(32_768),
                stderrPreview = "",
                truncated = outcome.data.length > 32_768,
                outputRef = null,
            )
            events.append(session.id, turn.id, null, "tool.completed", resultPayload(request, result))
            result
        } catch (error: Exception) {
            val result = failedResult(request.callId, startedAt, "browser_bridge_failed").copy(
                stderrPreview = error.message.orEmpty(),
            )
            events.append(session.id, turn.id, null, "tool.failed", failurePayload(request, result))
            result
        }
    }

    private fun executeSkill(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val name = request.skillName ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = skills ?: return failedResult(request.callId, startedAt, "skill_runtime_unavailable")
        val scope = request.skillScope
        if (scope != null) {
            return try {
                val installed = service.install(
                    profileId = session.profileId,
                    workspaceId = session.workspaceId,
                    request = CloudSkillInstall(name = name, scope = scope, source = request.skillSource),
                )
                val text = "已安装技能 ${installed.name}（${installed.scope}）：${installed.dir}"
                val result = ToolResult(
                    callId = request.callId,
                    exitCode = 0,
                    durationMs = System.currentTimeMillis() - startedAt,
                    stdoutPreview = text,
                    stderrPreview = "",
                    truncated = false,
                    outputRef = null,
                    data = buildJsonObject {
                        put("skill", installed.name)
                        put("scope", installed.scope)
                        put("path", installed.dir.toString())
                    }.toString(),
                )
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = "tool.completed",
                    payloadJson = resultPayload(request, result),
                )
                result
            } catch (error: CloudSkillException) {
                val result = failedResult(request.callId, startedAt, error.error.code)
                    .copy(stderrPreview = error.error.message)
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = "tool.failed",
                    payloadJson = failurePayload(request, result),
                )
                result
            }
        }
        val text = service.loadInstructions(session, name)
            ?: return failedResult(request.callId, startedAt, "skill_not_found").copy(
                stderrPreview = "未找到技能：$name。可用技能：" +
                    service.list(session).joinToString(", ") { it.name }.ifBlank { "（无）" },
            )
        val result = ToolResult(
            callId = request.callId,
            exitCode = 0,
            durationMs = System.currentTimeMillis() - startedAt,
            stdoutPreview = text,
            stderrPreview = "",
            truncated = false,
            outputRef = null,
            data = buildJsonObject {
                put("skill", name)
                put("content", text)
            }.toString(),
        )
        events.append(
            sessionId = session.id,
            turnId = turn.id,
            messageId = null,
            type = "tool.completed",
            payloadJson = resultPayload(request, result),
        )
        return result
    }

    private fun executeMemory(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val memory = request.memory ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = memories ?: return failedResult(request.callId, startedAt, "tool_runtime_unavailable")
        return try {
            val text = service.execute(session, memory)
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = text,
                stderrPreview = "",
                truncated = false,
                outputRef = null,
            )
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.completed",
                payloadJson = resultPayload(request, result),
            )
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, startedAt, error.code)
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = failurePayload(request, result),
            )
            result
        }
    }

    /** 既没有视觉模型、也没有可 OCR 的工作区图片时，给出能读懂的原因而不是空失败。 */
    private fun visionUnavailable(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
        failure: CloudVisionService.Outcome?,
    ): ToolResult {
        val code = failure?.errorCode ?: "vision_unavailable"
        val reason = failure?.errorMessage ?: "当前容器没有可用的视觉模型，OCR 只能读工作区内的图片"
        val failed = failedResult(request.callId, startedAt, code)
        events.append(
            sessionId = session.id,
            turnId = turn.id,
            messageId = null,
            type = "tool.failed",
            payloadJson = failurePayload(request, failed),
        )
        return failed.copy(stderrPreview = reason)
    }

    private suspend fun executeViewImage(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val view = request.imageView ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val vision = visionService
        // 识图失败的原因会带进 OCR 结果：模型看得懂图时不必再试文字识别，看不清时要说清为什么退化了。
        var visionFailure: CloudVisionService.Outcome? = null
        if (vision == null) logger.info("viewImage 没有装配视觉服务，直接走文字识别")
        if (vision != null) {
            val outcome = when {
                view.id != null -> vision.continueSession(session, view.id, view.prompt)
                view.paths.isNotEmpty() -> vision.ask(session, view.paths, view.prompt, view.detail)
                else -> null
            }
            if (outcome != null && outcome.ok) {
                return visionResult(turn, session, request, startedAt, view, outcome)
            }
            visionFailure = outcome
        }
        val service = imageText ?: return failedResult(request.callId, startedAt, "image_ocr_unavailable")
        val workspaceId = session.workspaceId ?: return failedResult(request.callId, startedAt, "workspace_unavailable")
        val target = ocrTarget(view, session)
            ?: return visionUnavailable(turn, session, request, startedAt, visionFailure)
        val result = service.extract(session.profileId, workspaceId, target)
        if (result.status == "unavailable") {
            return failedResult(request.callId, startedAt, "image_ocr_unavailable").copy(
                stderrPreview = result.message.orEmpty(),
            )
        }
        val payload = buildJsonObject {
            put("path", target)
            put("status", result.status)
            put("text", result.text)
            put("mode", "ocr")
            visionFailure?.let {
                put("vision_error", it.errorCode ?: "vision_failed")
                it.errorMessage?.let { reason -> put("vision_note", reason) }
            }
            result.message?.let { put("message", it) }
        }.toString()
        val toolResult = ToolResult(
            callId = request.callId,
            exitCode = if (result.status == "ok") 0 else 1,
            durationMs = System.currentTimeMillis() - startedAt,
            stdoutPreview = payload,
            stderrPreview = if (result.status == "ok") "" else result.message.orEmpty(),
            truncated = false,
            outputRef = null,
            errorCode = when (result.status) {
                "ok" -> null
                "empty" -> "image_text_not_found"
                else -> "image_ocr_failed"
            },
        )
        events.append(
            sessionId = session.id,
            turnId = turn.id,
            messageId = null,
            type = if (toolResult.errorCode == null) "tool.completed" else "tool.failed",
            payloadJson = (if (toolResult.errorCode == null) resultPayload(request, toolResult) else failurePayload(request, toolResult)),
        )
        return toolResult
    }

    /**
     * OCR 兜底只能读工作区内的图：把容器绝对路径还原为工作区相对路径。
     * 工作区外的图片没有 OCR 能力，交给上层返回明确原因。
     */
    private fun ocrTarget(view: ImageViewRequest, session: SessionRecord): String? {
        val root = session.workspacePath?.trim()?.takeIf { it.startsWith("/workspace/") } ?: "/workspace"
        val absolute = view.legacyPath ?: view.paths.firstOrNull() ?: return null
        return when {
            absolute == root -> null
            absolute.startsWith("$root/") -> absolute.removePrefix("$root/")
            !absolute.startsWith("/") -> absolute
            else -> null
        }
    }

    /** 视觉结果回包：形状与本地 viewImage 一致（content + vision_id），并标注走的是视觉还是 OCR。 */
    private fun visionResult(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
        view: ImageViewRequest,
        outcome: CloudVisionService.Outcome,
    ): ToolResult {
        val payload = buildJsonObject {
            outcome.visionId?.let { put("vision_id", it) }
            put("content", outcome.content)
            put("mode", if (outcome.ocrFallback) "ocr" else "vision")
            if (view.paths.isNotEmpty()) put("images", buildJsonArray { view.paths.forEach { add(it) } })
            outcome.errorMessage?.let { put("note", it) }
        }.toString()
        val result = ToolResult(
            callId = request.callId,
            exitCode = 0,
            durationMs = System.currentTimeMillis() - startedAt,
            stdoutPreview = payload,
            stderrPreview = "",
            truncated = false,
            outputRef = null,
            errorCode = null,
        )
        events.append(
            sessionId = session.id,
            turnId = turn.id,
            messageId = null,
            type = "tool.completed",
            payloadJson = resultPayload(request, result),
        )
        return result
    }

    private fun executeWebFetch(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val fetch = request.webFetch ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val started = startedAt
        return try {
            val text = webFetchService.fetch(fetch)
            val result = ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - started,
                stdoutPreview = text,
                stderrPreview = "",
                truncated = text.endsWith("[网页内容超长，已截断]"),
                outputRef = null,
            )
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.completed",
                payloadJson = resultPayload(request, result),
            )
            result
        } catch (error: ToolException) {
            val result = failedResult(request.callId, started, error.code)
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = failurePayload(request, result),
            )
            result
        } catch (error: Exception) {
            val result = failedResult(request.callId, started, "fetch_failed")
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = failurePayload(request, result),
            )
            result
        }
    }

    /**
     * 插件工具执行：进程与工具调用都在用户容器里完成，宿主只负责转发与事件记录。
     * 审批在调用之前已经走过同一条链路，这里只处理执行结果。
     */
    private suspend fun executePluginTool(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val call = request.pluginTool ?: return failedResult(request.callId, startedAt, "invalid_arguments")
        val service = plugins ?: return failedResult(request.callId, startedAt, "plugin_runtime_unavailable")
        val outcome = service.invoke(
            profileId = session.profileId,
            workspacePath = session.workspacePath,
            toolName = call.name,
            arguments = call.arguments,
            timeoutMs = request.timeoutMs,
        )
        val result = if (outcome.failed) {
            failedResult(request.callId, startedAt, outcome.errorCode ?: "plugin_tool_failed")
                .copy(stderrPreview = outcome.text, stdoutPreview = outcome.text)
        } else {
            ToolResult(
                callId = request.callId,
                exitCode = 0,
                durationMs = System.currentTimeMillis() - startedAt,
                stdoutPreview = outcome.text,
                stderrPreview = "",
                truncated = false,
                outputRef = null,
            )
        }
        events.append(
            sessionId = session.id,
            turnId = turn.id,
            messageId = null,
            type = if (outcome.failed) "tool.failed" else "tool.completed",
            payloadJson = if (outcome.failed) failurePayload(request, result) else resultPayload(request, result),
        )
        return result
    }

    private suspend fun executeFileEdit(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        startedAt: Long,
    ): ToolResult {
        val edit = request.fileEdit
        if (edit == null) {
            val result = failedResult(request.callId, startedAt, "invalid_arguments")
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = failurePayload(request, result),
            )
            return result
        }
        val workspaceId = session.workspaceId
        if (workspaceId == null) {
            val result = failedResult(request.callId, startedAt, "workspace_missing")
            events.append(
                sessionId = session.id,
                turnId = turn.id,
                messageId = null,
                type = "tool.failed",
                payloadJson = failurePayload(request, result),
            )
            return result
        }
        // 编辑也走容器级写锁与版本校验：并行放开后 edit 与 write 必须排在同一条队列上，
        // 否则「读到的内容」与「实际改的内容」之间会插进另一个写。
        val semaphore = permits.computeIfAbsent(session.profileId) {
            Semaphore(maxExecPerContainer)
        }
        semaphore.acquire()
        try {
            val writeLock = writeLocks.computeIfAbsent(session.profileId) { kotlinx.coroutines.sync.Mutex() }
            writeLock.lock()
            try {
                // 取容器只为算指纹；取不到就跳过校验，让编辑本身的错误如实报出。
                val handle = runCatching {
                    workspaceContainers?.ensureRunning(session.profileId, workspaceId)
                }.getOrNull()
                if (handle != null) {
                    staleWriteGuard(turn, session, request, handle.containerId, handle.user, startedAt)
                        ?.let { return it }
                }
                val mapped = edit.edits.map { TextEdit(it.oldString, it.newString, it.replaceAll) }
                    .map { it.oldString to (it.newString to it.replaceAll) }
                val outcome = if (edit.containerPath != null) {
                    val roots = rootFiles ?: throw ToolException("file_service_unavailable", "File service is unavailable")
                    roots.edit(session.profileId, edit.containerPath, mapped)
                } else {
                    val files = containerFiles ?: throw ToolException("file_service_unavailable", "File service is unavailable")
                    files.edit(
                        profileId = session.profileId,
                        workspaceId = workspaceId,
                        path = edit.path,
                        edits = mapped,
                    )
                }
                // 编辑成功后刷新指纹，与 writeFile 一致：否则同会话连续编辑会被自己上一次的基线判成冲突。
                if (handle != null) {
                    refreshFingerprint(session, request.filePath, handle.containerId, handle.user)
                }
                // 回报容器内绝对路径：编辑结果里的相对路径容易被模型当成根目录下的同名文件。
                val shownPath = request.filePath ?: outcome.path
                val text = "edited $shownPath (${outcome.replacements} replacements, " +
                    "${outcome.totalLines} lines, +${outcome.addedLines}/-${outcome.removedLines})"
                val result = ToolResult(
                    callId = request.callId,
                    exitCode = 0,
                    durationMs = System.currentTimeMillis() - startedAt,
                    stdoutPreview = text,
                    stderrPreview = "",
                    truncated = false,
                    outputRef = null,
                )
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = "tool.completed",
                    payloadJson = resultPayload(request, result),
                )
                return result
            } catch (error: ContainerException) {
                val result = failedResult(request.callId, startedAt, error.error.code)
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = "tool.failed",
                    payloadJson = failurePayload(request, result),
                )
                return result
            } catch (error: Exception) {
                val result = failedResult(request.callId, startedAt, "tool_execution_failed")
                events.append(
                    sessionId = session.id,
                    turnId = turn.id,
                    messageId = null,
                    type = "tool.failed",
                    payloadJson = failurePayload(request, result),
                )
                return result
            } finally {
                writeLock.unlock()
            }
        } finally {
            semaphore.release()
        }
    }

    private fun validate(request: ToolRequest, session: SessionRecord) {
        if (request.pluginTool != null) {
            // 插件工具的参数结构由插件自己校验，宿主只保证超时在合法区间。
            if (request.timeoutMs !in 1_000L..1_800_000L) {
                throw ToolException("invalid_timeout", "timeoutMs must be between 1 and 1800 seconds")
            }
            return
        }
        val canonical = CloudToolNames.canonical(request.tool) ?: request.tool
        if (canonical !in SUPPORTED_TOOLS) {
            throw ToolException("unsupported_tool", "Unsupported tool: ${request.tool}")
        }
        // 写文件允许更长的命令：内容按 base64 分块塞在同一条 script 里，几 MB 的正常文件不该被长度上限拦掉。
        val commandLimit = if (canonical == ToolPolicy.FS_WRITE) 6L * 1024 * 1024 else 32_768L
        if (request.fileEdit == null && request.browser == null && request.imageView == null &&
            request.askUserQuestion == null && request.planMode == null && request.terminal == null &&
            (request.command.isBlank() || request.command.length > commandLimit)
        ) {
            throw ToolException("invalid_command", "Command must be between 1 and $commandLimit characters")
        }
        request.fileEdit?.let { edit ->
            if (edit.path.isBlank() || edit.path.split('/').any { it == ".." }) {
                throw ToolException("invalid_path", "Edit path must stay inside the workspace")
            }
            if (edit.edits.isEmpty()) throw ToolException("invalid_arguments", "edits is required")
        }
        val cwd = request.cwd ?: (session.workspacePath ?: "/workspace")
        // cwd 同样允许容器内任意绝对路径（/tmp、/etc 下的脚本目录都能进），只拦路径穿越。
        if (!cwd.startsWith("/") || cwd.split('/').any { it == ".." }) {
            throw ToolException("invalid_cwd", "cwd must be an absolute container path without ..")
        }
        if (request.timeoutMs !in 1_000L..1_800_000L) {
            throw ToolException("invalid_timeout", "timeoutMs must be between 1 and 1800 seconds")
        }
    }

    /**
     * 把超长工具输出写进工作区 `.minibot/outputs`，返回容器内可读路径。
     * 落盘失败不影响工具本身，只是退化成仅预览。
     */
    private fun spillOutput(session: SessionRecord, callId: String, text: String): String? {
        val profiles = workspaces ?: return null
        val workspaceId = session.workspaceId ?: return null
        return runCatching {
            val dir = profiles.hostDir(session.profileId, profiles.resolve(session.profileId, workspaceId))
                .resolve(".minibot").resolve("outputs")
            java.nio.file.Files.createDirectories(dir)
            val safe = callId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
            val file = dir.resolve("$safe.log")
            java.nio.file.Files.writeString(file, text)
            "/workspace/.minibot/outputs/${file.fileName}"
        }.onFailure {
            logger.warn("工具输出落盘失败: session={} call={}", session.id, callId, it)
        }.getOrNull()
    }

    /**
     * readFile 截断提示：说清"上限多少、从第几行接着读、完整内容在哪"。
     * 只留前半段不说继续方式，模型就会当成文件到这里结束。
     */
    private fun readFilePreview(preview: String, startLine: Int, spilled: String?): String {
        val lines = preview.lineSequence().toList()
        val complete = if (preview.endsWith("\n")) lines.size else (lines.size - 1).coerceAtLeast(0)
        val next = startLine + complete
        return buildString {
            append(preview.trimEnd())
            append("\n\n…[内容超过 200KB 上限已截断]")
            append("可以从第 ").append(next).append(" 行起用 start_line 继续读取")
            if (spilled != null) append("；完整内容已落盘：" ).append(spilled)
        }
    }

    /**
     * 工具输出按预览上限截断，并在结尾写清省略了多少字符：
     * 只切断不说明，界面看起来就像命令本来只回了这么多，用户会误判结果。
     */
    private fun previewText(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val head = text.take(limit)
        return "$head\n…[输出过长已截断，共 ${text.length} 字符，此处保留前 $limit 字符]"
    }

    /**
     * 取文件的 size+mtime 指纹；文件不存在或命令失败时返回 null（调用方按「无从判断」放过）。
     *
     * 只用 stat 而不读内容：大文件读全文太贵，而 size 与修改时间的组合足以发现改动。
     */
    private suspend fun fingerprintOf(containerId: String, path: String, user: String?): String? =
        runCatching {
            val quoted = "'" + path.replace("'", "'\\''") + "'"
            val buffer = java.io.ByteArrayOutputStream()
            val result = engine.exec(
                containerId = containerId,
                command = "stat -c '%s:%Y' -- $quoted 2>/dev/null",
                cwd = "/",
                timeoutMs = 5_000L,
                user = user,
                turnTag = null,
                onChunk = { stream, chunk -> if (stream != "stderr") buffer.write(chunk) },
            )
            val text = String(buffer.toByteArray(), Charsets.UTF_8).trim()
            text.takeIf { result.exitCode == 0 && it.isNotEmpty() }
        }.getOrNull()

    /**
     * 写前版本校验：模型读到的内容如果已经被别的会话或用户改过，先让它重读，而不是直接覆盖。
     *
     * 只对「本会话读过、且读后文件确实变了」的情况拦截；没读过就不设门槛，
     * 新建文件、宿主侧从未记录过的路径都照常放行。
     * 返回非 null 表示应当中止，把这个失败结果直接交回模型。
     */
    private suspend fun staleWriteGuard(
        turn: TurnRecord,
        session: SessionRecord,
        request: ToolRequest,
        containerId: String,
        user: String?,
        startedAt: Long,
    ): ToolResult? {
        val target = request.filePath ?: return null
        val recorded = fileVersions.get(session.id, target) ?: return null
        val current = fingerprintOf(containerId, target, user) ?: return null
        if (current == recorded) return null
        logger.warn(
            "拒绝过期写: session={} path={} recorded={} current={}",
            session.id, target, recorded, current,
        )
        val result = failedResult(request.callId, startedAt, "stale_file").copy(
            stderrPreview = "文件在你读取之后被改动过：$target。请重新 readFile 拿到最新内容后再写。",
        )
        events.append(
            sessionId = session.id,
            turnId = turn.id,
            messageId = null,
            type = "tool.failed",
            payloadJson = failurePayload(request, result),
        )
        return result
    }

    /** 写入成功后刷新指纹，让同会话的下一次写以最新内容为基线。 */
    private suspend fun refreshFingerprint(
        session: SessionRecord,
        path: String?,
        containerId: String,
        user: String?,
    ) {
        if (path == null) return
        fingerprintOf(containerId, path, user)?.let { fileVersions.record(session.id, path, it) }
    }

    private fun failedResult(callId: String, startedAt: Long, code: String): ToolResult {
        return ToolResult(
            callId = callId,
            exitCode = null,
            durationMs = System.currentTimeMillis() - startedAt,
            stdoutPreview = "",
            stderrPreview = "",
            truncated = false,
            outputRef = null,
            errorCode = code,
        )
    }

    private fun logDir(profileId: String, turnId: String): Path {
        val profile = UUID.fromString(profileId).toString()
        val turn = runCatching { UUID.fromString(turnId).toString() }.getOrElse {
            turnId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64)
        }
        val dir = logRoot.resolve(profile).resolve("tool-logs").resolve(turn).normalize()
        require(dir.startsWith(logRoot)) { "Refusing to write tool logs outside volumes" }
        Files.createDirectories(dir)
        return dir
    }

    private fun failurePayload(request: ToolRequest, result: ToolResult): String {
        return buildJsonObject {
            put("callId", request.callId)
            put("errorCode", result.errorCode ?: "tool_failed")
            put("durationMs", result.durationMs)
        }.toString()
    }

    private fun resultPayload(request: ToolRequest, result: ToolResult): String {
        return buildJsonObject {
            put("callId", request.callId)
            put("exitCode", result.exitCode ?: -1)
            put("durationMs", result.durationMs)
            put("timedOut", result.timedOut)
            put("truncated", result.truncated)
            put("outputRef", result.outputRef ?: "")
            put(
                "stdoutPreview",
                result.data?.let { data ->
                    buildJsonObject {
                        put("status", "success")
                        put("data", kotlinx.serialization.json.Json.parseToJsonElement(data))
                    }.toString()
                } ?: result.stdoutPreview.take(32_768),
            )
            put("stderrPreview", result.stderrPreview.take(16_384))
        }.toString()
    }

    private companion object {
        /** 终端结果预览上限：再长的刷屏也会截断并写明省略量。 */
        const val TERMINAL_PREVIEW_CHARS = 48_000

        /** readFile 预览上限：与本地 200KB 对齐，超出后按行提示继续读。 */
        const val READ_FILE_PREVIEW_CHARS = 200 * 1024

        /** 其它工具的通用预览上限。 */
        const val DEFAULT_PREVIEW_CHARS = 64 * 1024

        /** 网页抓取结果预览上限：正文给足，超出部分截断说明。 */
        const val WEB_PREVIEW_CHARS = 48_000

        val SUPPORTED_TOOLS = setOf(
            ToolPolicy.SHELL_EXEC,
            ToolPolicy.FS_READ,
            ToolPolicy.FS_LIST,
            ToolPolicy.FS_SEARCH,
            ToolPolicy.FS_WRITE,
            ToolPolicy.FS_EDIT,
            ToolPolicy.WEB_FETCH,
            ToolPolicy.WEB_SEARCH,
            ToolPolicy.TODO,
            ToolPolicy.ASK_USER_QUESTION,
            ToolPolicy.PLAN_MODE,
            ToolPolicy.SEND_FILE,
            ToolPolicy.GENERATE_IMAGE,
            ToolPolicy.TERMINAL,
            ToolPolicy.VIEW_IMAGE,
            ToolPolicy.MEMORY,
            ToolPolicy.TASK,
            ToolPolicy.MESSAGE_PARENT,
            ToolPolicy.BROWSER,
            ToolPolicy.LOAD_SKILL,
        )
    }
}

private val BROWSER_READ_ONLY_ACTIONS = setOf(
    "getText", "getHtml", "getBackbone", "screenshot", "console", "wait", "listTabs",
)

class ShellRiskClassifier {
    companion object {
        private val dangerPatterns = listOf(
            Regex("""rm\s+-[a-zA-Z]*r[a-zA-Z]*f"""),
            Regex("""rm\s+-[a-zA-Z]*f[a-zA-Z]*r"""),
            Regex("""mkfs|mke2fs|dd\s+if=|dd\s+of="""),
            Regex("""\bshutdown\b|\breboot\b|\bpoweroff\b|\bhalt\b"""),
            Regex("""\bchmod\s+-R\s+777\s+/"""),
            Regex("""\bsudo\b|\bsu\s+-"""),
            Regex("""\bdocker\s+|\bpodman\s+"""),
            Regex("""\bmount\s+|\bumount\s+"""),
            Regex("""\biptables\b|\bnft\s+|\bsystemctl\b|\bservice\s+"""),
            Regex("""\bkill\s+-9|\bpkill\s+-9"""),
            Regex("""\bcurl\s+.*\|\s*sh|\bwget\s+.*\|\s*sh"""),
            Regex("""/etc/(shadow|passwd)|/proc/|/sys/"""),
            // 必须带词边界：旧写法 nc\s+ 会命中 async function，把普通 JS 误判成 netcat。
            Regex("""\bnc\s+-|\bncat\b|\bsocat\b"""),
            Regex(""">\s*/dev/sd|>\s*/dev/nvme"""),
            Regex("""\buseradd\b|\buserdel\b|\bpasswd\s+"""),
        )

        private val safeCommand = Regex(
            """^(?:echo|ls|cat|head|tail|grep|rg|pwd|wc|stat|file|du|df|sed\s+-n|whoami|date|uname|printenv|which|command\s+-v)(?:\s+[^;&|<>`]*)?$"""
        )
        private val safeGit = Regex("""^git\s+(?:status|diff|log|show|branch|rev-parse)(?:\s+[^;&|<>`]*)?$""")

        fun classify(command: String): ToolRisk {
            if (dangerPatterns.any { it.containsMatchIn(command) }) return ToolRisk.DANGER
            if (safeCommand.matches(command.trim()) || safeGit.matches(command.trim())) {
                return ToolRisk.SAFE
            }
            return ToolRisk.CONFIRM
        }
    }
}

/** 转存到工作区的工具输出上限：再大的刷屏也不必整份搬进内存。 */
private const val SPILL_MAX_BYTES = 8 * 1024 * 1024

/** 跳过的命令记忆保留时长：同一轮次不会跨这么久，留足余量只为避免内存堆积。 */
private const val SKIPPED_APPROVAL_TTL_MS = 8 * 60 * 60 * 1000L

/** 低于这个值的审批超时视为部署者刻意设定，风险分级不再改写。 */
private const val MIN_CLASSIFIED_APPROVAL_TIMEOUT_MS = 60_000L

private class ToolOutput(
    private val events: EventStore,
    private val sessionId: String,
    private val turnId: String,
    private val callId: String,
    logDir: Path,
    private val previewLimit: Int,
) {
    /** 因审批超时被跳过的命令：key 含轮次，值记录时间，过期后自然失效。 */
    private val skippedApprovals = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val stdoutFile = logDir.resolve("${safeName(callId)}.stdout.log")
    private val stderrFile = logDir.resolve("${safeName(callId)}.stderr.log")
    private val stdoutWriter: BufferedWriter = Files.newBufferedWriter(
        stdoutFile,
        StandardOpenOption.CREATE,
        StandardOpenOption.WRITE,
        StandardOpenOption.TRUNCATE_EXISTING,
    )
    private val stderrWriter: BufferedWriter = Files.newBufferedWriter(
        stderrFile,
        StandardOpenOption.CREATE,
        StandardOpenOption.WRITE,
        StandardOpenOption.TRUNCATE_EXISTING,
    )
    private val stdoutPreviewBuilder = StringBuilder()
    private val stderrPreviewBuilder = StringBuilder()
    private val stdoutPending = StringBuilder()
    private val stderrPending = StringBuilder()
    private var stdoutChars = 0L
    private var stderrChars = 0L
    private var lastFlushAt = System.currentTimeMillis()
    private var stdoutTruncated = false
    private var stderrTruncated = false

    val stdoutPreview: String
        get() = stdoutPreviewBuilder.toString()
    val stderrPreview: String
        get() = stderrPreviewBuilder.toString()
    val truncated: Boolean
        get() = stdoutTruncated || stderrTruncated
    /** 读取落盘的完整 stdout，供上层转存到工作区后给模型一个容器内可读的路径。 */
    fun readStdout(): String = runCatching {
        val size = Files.size(stdoutFile)
        Files.newInputStream(stdoutFile).use { input ->
            val bytes = input.readNBytes(minOf(size, SPILL_MAX_BYTES.toLong()).toInt())
            String(bytes, Charsets.UTF_8)
        }
    }.getOrDefault("")

    fun accept(stream: String, chunk: ByteArray) {
        val text = chunk.toString(Charsets.UTF_8)
        if (stream == "stderr") {
            synchronized(stderrWriter) {
                stderrWriter.write(text)
                stderrChars += text.length
                appendPreview(stderrPreviewBuilder, text) { stderrTruncated = true }
                stderrPending.append(text)
                if (stderrPending.length >= 4_096 || System.currentTimeMillis() - lastFlushAt >= 50) {
                    flush("stderr", stderrPending)
                }
            }
        } else {
            synchronized(stdoutWriter) {
                stdoutWriter.write(text)
                stdoutChars += text.length
                appendPreview(stdoutPreviewBuilder, text) { stdoutTruncated = true }
                stdoutPending.append(text)
                if (stdoutPending.length >= 4_096 || System.currentTimeMillis() - lastFlushAt >= 50) {
                    flush("stdout", stdoutPending)
                }
            }
        }
    }

    fun flushAll() {
        flush("stdout", stdoutPending)
        flush("stderr", stderrPending)
    }

    fun close() {
        runCatching { stdoutWriter.close() }
        runCatching { stderrWriter.close() }
    }

    private fun flush(stream: String, pending: StringBuilder) {
        while (pending.length >= 4_096) {
            val chunk = pending.substring(0, 4_096)
            pending.delete(0, 4_096)
            appendEvent(stream, chunk)
        }
        if (pending.isNotEmpty()) {
            val chunk = pending.toString()
            pending.clear()
            appendEvent(stream, chunk)
        }
        lastFlushAt = System.currentTimeMillis()
    }

    private fun appendEvent(stream: String, chunk: String) {
        events.append(
            sessionId = sessionId,
            turnId = turnId,
            messageId = null,
            type = "tool.output",
            payloadJson = buildJsonObject {
                put("callId", callId)
                put("stream", stream)
                put("chunk", chunk)
                put("offset", if (stream == "stderr") stderrChars else stdoutChars)
                put("truncated", if (stream == "stderr") stderrTruncated else stdoutTruncated)
            }.toString(),
        )
    }

    private fun appendPreview(target: StringBuilder, text: String, markTruncated: () -> Unit) {
        if (target.length >= previewLimit) {
            markTruncated()
            return
        }
        val remaining = previewLimit - target.length
        if (text.length > remaining) {
            target.append(text, 0, remaining)
            markTruncated()
        } else {
            target.append(text)
        }
    }

    private fun safeName(value: String): String {
        return value.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .take(64)
            .ifBlank { "tool" }
    }
}
