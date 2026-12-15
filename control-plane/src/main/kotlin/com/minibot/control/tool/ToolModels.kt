package com.minibot.control.tool

import kotlinx.serialization.Serializable
enum class ToolRisk {
    SAFE,
    CONFIRM,
    DANGER,
}

data class TextEdit(
    val oldString: String,
    val newString: String,
    val replaceAll: Boolean = false,
)

data class FileEditRequest(
    /** 相对工作区根的路径；由解析层从 /workspace/... 映射而来。 */
    val path: String,
    val edits: List<TextEdit>,
    /** 非空表示目标在工作区外，按容器内绝对路径读写，不走宿主机文件服务。 */
    val containerPath: String? = null,
)

/**
 * viewImage 请求：images 与 id 二选一。
 * images 是容器内路径（工作区相对路径由解析层转成 /workspace/...），id 用于继续已有识图会话；
 * path/question 是旧参数的兼容入口，只在不传 images/id 时生效。
 */
data class ImageViewRequest(
    val paths: List<String> = emptyList(),
    val id: String? = null,
    val prompt: String? = null,
    val detail: String = "high",
    val legacyPath: String? = null,
    val legacyQuestion: String? = null,
)

data class ToolRequest(
    val callId: String,
    val turnId: String,
    val sessionId: String,
    val tool: String,
    val command: String,
    val cwd: String?,
    val timeoutMs: Long,
    /** 模型显式申请一次性提权；云端没有本地那套前置拦截，仍交给审批层做人工确认。 */
    val elevate: Boolean = false,
    /** 非空时由控制面直接读写工作区文件，不依赖容器命令。 */
    val fileEdit: FileEditRequest? = null,
    /**
     * 本次调用明确针对的单个文件（容器内绝对路径），供写前版本校验使用。
     * 只有 readFile / writeFile / appendFile / editFile 这类单文件工具会填。
     */
    val filePath: String? = null,
    /** appendFile：内容是接着已有文件追加，而不是整段覆盖。 */
    val append: Boolean = false,
    /** readFile 的起始行：结果被字节上限截断时用来算出从哪一行继续读。 */
    val readStartLine: Int? = null,
    /** 非空时由控制面直接抓取网页，不依赖容器内的 curl。 */
    val webFetch: WebFetchRequest? = null,
    /** 非空时由控制面直接联网搜索，不依赖 App 或容器。 */
    val webSearch: WebSearchRequest? = null,
    /** 非空时提交会话待办的完整快照。 */
    val todo: TodoRequest? = null,
    /** 非空时向用户提出结构化问题并等待回答。 */
    val askUserQuestion: AskQuestionRequest? = null,
    /** 非空时切换计划模式。 */
    val planMode: PlanModeRequest? = null,
    /** 非空时把工作区文件发送到聊天区。 */
    val sendFile: SendFileRequest? = null,
    /** 非空时按提示词生成图片并落盘。 */
    val generateImage: GenerateImageRequest? = null,
    /** 非空时操作云端持续终端。 */
    val terminal: TerminalRequest? = null,
    /** 非空时由控制面把工作区图片转成文字，不依赖 App 或容器 OCR。 */
    val imageView: ImageViewRequest? = null,
    /** 非空时由控制面直接读写云端长期记忆。 */
    val memory: CloudMemoryRequest? = null,
    /** 非空时由控制面执行子代理生命周期操作。 */
    val subagent: SubagentRequest? = null,
    /** 子代理向父会话发消息。 */
    val messageParent: String? = null,
    /** 非空时读取云端技能正文。 */
    val skillName: String? = null,
    /** installSkill 的目标作用域：global 装到 profile，project 装到当前工作区。 */
    val skillScope: String? = null,
    /** installSkill 的来源目录（容器内 /workspace 路径），为空时用默认技能目录。 */
    val skillSource: String? = null,
    /** 非空时由 App 内置 WebView 执行浏览器动作。 */
    val browser: BrowserActionRequest? = null,
    /** 非空时调用用户安装的插件工具。 */
    val pluginTool: PluginToolRequest? = null,
)

/**
 * 插件工具调用：只带模型给的参数，插件与工具身份由工具名反解（plugin__<插件>__<工具>），
 * 与本地容器同一套命名，因此同一段提示词在两端都成立。
 */
data class PluginToolRequest(
    val name: String,
    val arguments: kotlinx.serialization.json.JsonObject,
    val pluginId: String = "",
    val toolId: String = "",
)

data class ToolResult(
    val callId: String,
    val exitCode: Int?,
    val durationMs: Long,
    val stdoutPreview: String,
    val stderrPreview: String,
    val truncated: Boolean,
    val outputRef: String?,
    val timedOut: Boolean = false,
    val denied: Boolean = false,
    val errorCode: String? = null,
    /** 发给 App 的结构化结果；用于复用本地待办、搜索卡片。 */
    val data: String? = null,
    val approvalPending: Boolean = false,
    val approvalId: String? = null,
)

class ToolException(
    val code: String,
    message: String,
    val status: Int = 400,
) : RuntimeException(message)

class ApprovalException(
    val code: String,
    message: String,
    val status: Int = 400,
) : RuntimeException(message)

enum class ApprovalStatus {
    PENDING,
    APPROVED,
    DENIED,
    EXPIRED,
    CANCELLED,
}

@Serializable
data class ApprovalRecord(
    val id: String,
    val turnId: String,
    val sessionId: String,
    val status: ApprovalStatus,
    val requestJson: String,
    val decision: String?,
    val reason: String?,
    val expiresAt: String,
    val decidedAt: String?,
    val createdAt: String,
)

@Serializable
data class ApprovalDecisionResult(
    val approval: ApprovalRecord,
    val alreadyDecided: Boolean,
)

data class ToolApprovalRequest(
    val callId: String,
    val tool: String,
    val command: String,
    val risk: ToolRisk,
    val timeoutMs: Long,
    /** 规则文件里用的规范工具名（`Bash`、`writeFile`），与对模型暴露的名字一致。 */
    val ruleTool: String = tool,
    /** 「始终允许」会写入的规则前缀；空表示只能单次放行。 */
    val rememberablePatterns: List<String> = emptyList(),
    val rememberDisabledReason: String? = null,
)

interface ApprovalStore {
    fun create(turnId: String, sessionId: String, requestJson: String, expiresAt: String): ApprovalRecord
    fun find(approvalId: String): ApprovalRecord?
    fun listPending(): List<ApprovalRecord>
    fun decide(
        approvalId: String,
        status: ApprovalStatus,
        decision: String?,
        reason: String?,
    ): ApprovalRecord?
    fun markExpired(approvalId: String): ApprovalRecord?
}
