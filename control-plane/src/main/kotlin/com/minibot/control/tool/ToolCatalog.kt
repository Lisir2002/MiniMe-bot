package com.minibot.control.tool

import com.minibot.control.model.ModelToolDefinition
import com.minibot.tool.MemoryToolSpec
import com.minibot.tool.MessageParentToolSpec
import com.minibot.tool.TaskToolSpec
import com.minibot.control.session.SessionRecord
import com.minibot.tool.ParameterType
import com.minibot.tool.ToolParameter
import com.minibot.tool.ToolSpec

/**
 * 云端容器对模型暴露的工具。名字、参数和说明与本地容器共用 ToolSpec，
 * 模型在一端学会的调用方式可以直接迁移到另一端。
 */
object ToolCatalog {
    private val readFile = ToolSpec(
        name = CloudToolNames.READ_FILE,
        description = "读取文件内容。单次读取有行数与字节上限，超出可用 start_line 分段续读。",
        parameters = listOf(
            ToolParameter(
                name = "path",
                type = ParameterType.STRING,
                description = "文件路径：/workspace 表示当前工作区根，/workspace/... 为工作区内的相对路径。",
            ),
            ToolParameter(
                name = "start_line",
                type = ParameterType.INTEGER,
                description = "开始行号（从 1 计）。",
                required = false,
                schemaExtras = mapOf("minimum" to 1),
            ),
            ToolParameter(
                name = "end_line",
                type = ParameterType.INTEGER,
                description = "结束行号；与 start_line 的跨度最多 2000 行，超出按 2000 行截断。",
                required = false,
                schemaExtras = mapOf("minimum" to 1),
            ),
        ),
        additionalProperties = false,
    )

    private val list = ToolSpec(
        name = CloudToolNames.LIST,
        description = "按 ls 风格列出文件和目录。",
        parameters = listOf(
            ToolParameter(
                name = "args",
                type = ParameterType.STRING,
                description = "ls 风格参数，如 -la /workspace/app。不填等同 /workspace。支持 -a -A -l -R -d -1 -h -r -t -S -v -f --。支持末尾追加 `| head [-n N]` 截断输出；其它管道命令不支持。",
                required = false,
            ),
        ),
        additionalProperties = false,
    )

    private val search = ToolSpec(
        name = CloudToolNames.SEARCH,
        description = "使用 ripgrep（rg）搜索文本内容。",
        parameters = listOf(
            ToolParameter(
                name = "args",
                type = ParameterType.STRING,
                description = "ripgrep 参数，如 -n \"fun main\" /workspace/app。不填无效。常用：-i -F -e -g --hidden --。支持末尾追加 `| head [-n N]` 截断输出；其它管道命令不支持。",
            ),
        ),
        additionalProperties = false,
    )

    private val writeFile = ToolSpec(
        name = CloudToolNames.WRITE_FILE,
        description = "写入完整文件内容，文件不存在时自动创建（含父目录）。局部修改请用 editFile。",
        parameters = listOf(
            ToolParameter(
                name = "path",
                type = ParameterType.STRING,
                description = "目标文件：/workspace 表示当前工作区根，/workspace/... 为工作区内的相对路径。父目录会自动创建。",
            ),
            ToolParameter(
                name = "content",
                type = ParameterType.STRING,
                description = "文件完整内容，单次最多 32KB。",
            ),
            ToolParameter(
                name = "overwrite",
                type = ParameterType.BOOLEAN,
                description = "目标已存在时是否覆盖。默认 true；设为 false 时若文件已存在则报错。",
                required = false,
            ),
        ),
        additionalProperties = false,
    )

    private val editFile = ToolSpec(
        name = CloudToolNames.EDIT_FILE,
        description = "按精确字符串匹配局部修改已有文件，是修改文件的首选。edits 可一次提交多处修改，整批原子生效（任一处失败则全部回滚）。整文件重写用 writeFile。",
        parameters = listOf(
            ToolParameter(
                name = "path",
                type = ParameterType.STRING,
                description = "文件路径：/workspace 表示当前工作区根，/workspace/... 为工作区内的相对路径。",
            ),
            ToolParameter(
                name = "edits",
                type = ParameterType.ARRAY,
                description = "要应用的编辑列表，按顺序依次生效，每个编辑在前一个的结果上匹配。",
                schemaExtras = mapOf("minItems" to 1, "maxItems" to 32),
                itemsSchema = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "old_string" to mapOf(
                            "type" to "string",
                            "description" to "要被替换的原文，除 LF/CRLF 换行差异外需与文件当前内容精确匹配（含缩进）。",
                        ),
                        "new_string" to mapOf(
                            "type" to "string",
                            "description" to "替换后的新内容，换行沿用匹配区域或文件的换行格式。传空字符串表示删除。",
                        ),
                        "replace_all" to mapOf(
                            "type" to "boolean",
                            "description" to "是否替换该 old_string 的全部匹配项。默认 false（要求唯一匹配）。",
                        ),
                    ),
                    "required" to listOf("old_string", "new_string"),
                    "additionalProperties" to false,
                ),
            ),
        ),
        additionalProperties = false,
    )

    private val bash = ToolSpec(
        name = CloudToolNames.BASH,
        description = "在云端容器中执行短时、一次性的 Shell 命令，等待命令结束后返回输出。",
        parameters = listOf(
            ToolParameter(
                name = "command",
                type = ParameterType.STRING,
                description = "要执行的 shell 命令。",
            ),
            ToolParameter(
                name = "timeout",
                type = ParameterType.INTEGER,
                description = "命令最长执行时间（秒），默认 120 秒，上限 1800 秒。",
                required = false,
                schemaExtras = mapOf("minimum" to 1, "maximum" to 1800),
            ),
            ToolParameter(
                name = "elevate",
                type = ParameterType.BOOLEAN,
                description = "命令被安全防护拒绝且确需执行时，设为 true 重试，通过弹窗申请用户单次授权。",
                required = false,
            ),
        ),
        additionalProperties = false,
    )

    private val webFetch = ToolSpec(
        name = CloudToolNames.WEB_FETCH,
        description = "抓取指定 HTTP/HTTPS 网页内容，由控制面直接请求并在云端提取正文或返回原始 HTML。",
        parameters = listOf(
            ToolParameter(
                name = "url",
                type = ParameterType.STRING,
                description = "需要抓取的网页完整 URL（必须以 http:// 或 https:// 开头）。",
            ),
            ToolParameter(
                name = "format",
                type = ParameterType.STRING,
                description = "返回格式：text（默认，去除广告/脚本/样式，仅保留正文）或 html（原始 HTML 源码）。",
                required = false,
                enum = listOf("text", "html"),
            ),
        ),
        additionalProperties = false,
    )



    private val webSearch = ToolSpec(
        name = CloudToolNames.WEB_SEARCH,
        description = "通过互联网搜索获取实时信息。由控制面直接调用搜索服务，不需要 App 或容器在线。",
        parameters = listOf(
            ToolParameter(
                name = "query",
                type = ParameterType.STRING,
                description = "搜索关键字。请提炼准确、易于搜索的短语。",
            ),
        ),
        additionalProperties = false,
    )

    private val todo = ToolSpec(
        name = CloudToolNames.TODO,
        description = "用 items 提交会话任务清单的当前完整快照，替换原清单而非增量更新。传空数组清空清单。",
        parameters = listOf(
            ToolParameter(
                name = "items",
                type = ParameterType.ARRAY,
                description = "当前完整待办列表，须包含所有要保留的条目；未列出的条目会被移除。每项为含 subject 的对象，可选 description、status、priority。传空数组清空清单。",
                itemsSchema = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "subject" to mapOf(
                            "type" to "string",
                            "description" to "简短的待办标题（祈使句，如「分析项目结构」）",
                        ),
                        "description" to mapOf(
                            "type" to "string",
                            "description" to "详细说明（可选）",
                        ),
                        "status" to mapOf(
                            "type" to "string",
                            "enum" to listOf("pending", "in_progress", "completed"),
                            "description" to "状态，默认 pending。",
                        ),
                        "priority" to mapOf(
                            "type" to "integer",
                            "description" to "优先级，0=普通，越大越优先",
                        ),
                    ),
                    "required" to listOf("subject"),
                ),
            ),
        ),
        additionalProperties = false,
    )

    private val viewImage = ToolSpec(
        name = CloudToolNames.VIEW_IMAGE,
        description = "读取工作区图片并提取其中的文字，由控制面直接执行，不需要安装 OCR 或依赖 App。" +
            "适合截图、扫描件、带文字的界面图；纯照片没有文字时会返回未识别到文字。",
        parameters = listOf(
            ToolParameter(
                name = "path",
                type = ParameterType.STRING,
                description = "图片路径：/workspace 表示当前工作区根，/workspace/... 为工作区内的相对路径。",
            ),
            ToolParameter(
                name = "question",
                type = ParameterType.STRING,
                description = "想从图片里找的内容（可选），例如“错误提示是什么”。",
                required = false,
            ),
        ),
        additionalProperties = false,
    )

    private val browser = ToolSpec(
        name = CloudToolNames.BROWSER,
        description = "控制云端内置浏览器执行自动化操作，支持多标签与后台运行，不依赖 App 在线。" +
            "需查看页面视觉内容时显式调用 action=\"screenshot\"。切换工作区会关闭旧标签；请勿复用旧 tabId 或页面元素引用。",
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ParameterType.STRING,
                description = "操作类型。navigate=导航 URL; evaluate=执行 JS; click/fill/hover/press=交互(兼容 React); select=下拉选择; getText/getHtml=提取内容; getBackbone=无障碍树(role/name/ref); screenshot=截图; console=控制台日志; wait=等待条件; scroll=滚动; dialog=处理网页 confirm/prompt; back/forward/reload=导航控制; newTab/closeTab/selectTab/listTabs=标签页管理",
                enum = listOf(
                    "navigate", "evaluate", "click", "fill", "select", "hover", "press",
                    "getText", "getHtml", "getBackbone", "screenshot", "console",
                    "wait", "scroll", "dialog", "back", "forward", "reload",
                    "newTab", "closeTab", "selectTab", "listTabs",
                ),
            ),
            ToolParameter("tabId", ParameterType.STRING, "目标标签页 ID（如 tab-1），缺省时作用于当前激活的标签页", false),
            ToolParameter("path", ParameterType.STRING, "screenshot: 截图保存路径（可选，缺省保存在当前云端工作区 .minibot/browser-screenshots/）", false),
            ToolParameter("url", ParameterType.STRING, "navigate/newTab: URL。支持 http(s)；无协议头时优先 https，失败回退 http；不像网址的输入则用内置搜索引擎（Bing）搜索", false),
            ToolParameter("script", ParameterType.STRING, "evaluate: JS 代码（支持 Promise/async）", false),
            ToolParameter(
                name = "selector",
                type = ParameterType.STRING,
                description = "click/fill/hover/getText/getHtml/scroll/wait: 选择器。支持 ref=e22（getBackbone 返回的引用）/ text=登录 / text*=登录 / role=button[name=\"登录\"] / xpath=//a / CSS",
                required = false,
            ),
            ToolParameter("value", ParameterType.STRING, "fill/select: 要填入的值或要选中的 option（value 或可见文本）", false),
            ToolParameter("accept", ParameterType.BOOLEAN, "dialog: 是否接受对话框（true=确定，false=取消），默认 true", false),
            ToolParameter("text", ParameterType.STRING, "dialog: prompt 输入内容（accept=true 时生效）", false),
            ToolParameter("level", ParameterType.STRING, "console: 日志级别过滤（log/warning/error/debug）", false),
            ToolParameter("clear", ParameterType.BOOLEAN, "console: 取完后是否清空日志，默认 false", false),
            ToolParameter("key", ParameterType.STRING, "press: 键名（Enter/Escape/Tab/ArrowUp/ArrowDown/ArrowLeft/ArrowRight/Backspace/Delete/空格/普通字符）", false),
            ToolParameter("condition", ParameterType.STRING, "wait: 等待条件。text=登录(精确匹配) / text*=登录(包含匹配) / selector=#result(CSS存在) / domStable(DOM稳定)", false),
            ToolParameter("timeout", ParameterType.INTEGER, "wait: 超时毫秒，默认 10000", false),
            ToolParameter("maxDepth", ParameterType.INTEGER, "getBackbone: 无障碍树最大深度，默认 15", false),
        ),
        additionalProperties = false,
    )

    /** 完整清单用于能力矩阵校验；真实模型请求必须走 [specs] 按会话深度过滤。 */
    fun specs(): List<ToolSpec> = listOf(
        readFile, list, search, writeFile, editFile, bash, webFetch, webSearch, viewImage, browser, todo, MemoryToolSpec.spec,
        TaskToolSpec.spec, MessageParentToolSpec.spec,
    )

    /**
     * 子代理会话只能看到 messageParent，不能再次 task(create)；
     * 主会话才看得到 task，避免无限套娃。
     */
    fun specs(session: SessionRecord?): List<ToolSpec> {
        return if (session != null && session.subagentDepth > 0) {
            listOf(readFile, list, search, writeFile, editFile, bash, webFetch, webSearch, viewImage, browser, todo, MemoryToolSpec.spec, MessageParentToolSpec.spec)
        } else {
            listOf(readFile, list, search, writeFile, editFile, bash, webFetch, webSearch, viewImage, browser, todo, MemoryToolSpec.spec, TaskToolSpec.spec)
        }
    }

    fun definitions(): List<ModelToolDefinition> = specs().map { spec ->
        ModelToolDefinition(
            name = spec.name,
            description = spec.description,
            parametersJson = spec.toJsonString(),
        )
    }

    fun definitions(session: SessionRecord?): List<ModelToolDefinition> = specs(session).map { spec ->
        ModelToolDefinition(
            name = spec.name,
            description = spec.description,
            parametersJson = spec.toJsonString(),
        )
    }
}
