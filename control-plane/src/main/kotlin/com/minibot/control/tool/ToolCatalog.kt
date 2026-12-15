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
                description = "文件路径：工作区相对路径（a.txt）或容器内绝对路径（/workspace/a.txt、/etc/hosts）。工作区外只读写容器自身文件系统。",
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
        description = "整文件写入，文件不存在时自动创建（含父目录）。长内容会自动分块传输，单次最多 4MB，" +
            "不需要为了长度限制手工拆多次；超限时才需要分批并配合 appendFile。局部修改请用 editFile。",
        parameters = listOf(
            ToolParameter(
                name = "path",
                type = ParameterType.STRING,
                description = "目标文件：工作区相对路径或容器内绝对路径（/etc/hosts、/tmp/a.sh）。父目录会自动创建；工作区外的写入落在容器自身文件系统。",
            ),
            ToolParameter(
                name = "content",
                type = ParameterType.STRING,
                description = "文件完整内容。普通源码、配置、文档直接整段传入即可；超过 4MB 才会被拒绝。",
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

    private val appendFile = ToolSpec(
        name = CloudToolNames.APPEND_FILE,
        description = "把内容追加到文件末尾，文件不存在时自动创建（含父目录）。用于写日志或分段生成大文件，不会覆盖已有内容。",
        parameters = listOf(
            ToolParameter(
                name = "path",
                type = ParameterType.STRING,
                description = "目标文件：工作区相对路径或容器内绝对路径。",
            ),
            ToolParameter(
                name = "content",
                type = ParameterType.STRING,
                description = "要追加的内容，单次最多 4MB，同样会自动分块。换行需要自己带上。",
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
                description = "文件路径：工作区相对路径或容器内绝对路径（如 /etc/nginx/nginx.conf）。",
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

    private val askUserQuestion = ToolSpec(
        name = CloudToolNames.ASK_USER_QUESTION,
        description = "向用户提出结构化选择题并阻塞等待选择，用于需要用户决策的场景。可一次提 1-4 个问题，每题 2-4 个选项（界面自动追加「其他」）。",
        parameters = listOf(
            ToolParameter(
                name = "questions",
                type = ParameterType.ARRAY,
                description = "要问用户的问题列表（1-4 个）。每个问题含 question、header、options 和可选 multiSelect。",
                schemaExtras = mapOf("minItems" to 1, "maxItems" to 4),
                itemsSchema = mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "question" to mapOf("type" to "string", "description" to "完整问题文本，以问号结尾。"),
                        "header" to mapOf("type" to "string", "description" to "短标签（不超过 12 字），如「方案」。"),
                        "options" to mapOf(
                            "type" to "array",
                            "description" to "2-4 个预设选项，界面自动追加「其他」。推荐项放第一位并标注「（推荐）」。",
                            "minItems" to 2,
                            "maxItems" to 4,
                            "items" to mapOf(
                                "type" to "object",
                                "properties" to mapOf(
                                    "label" to mapOf("type" to "string", "description" to "选项显示文本，简短 1-5 个词。"),
                                    "description" to mapOf("type" to "string", "description" to "选项说明，解释利弊。"),
                                ),
                                "required" to listOf("label", "description"),
                                "additionalProperties" to false,
                            ),
                        ),
                        "multiSelect" to mapOf("type" to "boolean", "description" to "是否允许多选，默认 false。"),
                    ),
                    "required" to listOf("question", "header", "options"),
                    "additionalProperties" to false,
                ),
            ),
        ),
        additionalProperties = false,
    )

    private val planMode = ToolSpec(
        name = CloudToolNames.PLAN_MODE,
        description = "申请进入或退出 PLAN（计划）模式。进入后仅做只读探索与方案设计；退出前先在回复中展示计划正文，再调用本工具提交审查，用户批准后恢复进入前的模式。",
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ParameterType.STRING,
                description = "enter：进入只读规划；exit：提交计划供用户审查。",
                schemaExtras = mapOf("enum" to listOf("enter", "exit")),
            ),
            ToolParameter(
                name = "reason",
                type = ParameterType.STRING,
                description = "切换理由；退出时简述已展示的计划，不能用它代替计划正文。",
            ),
        ),
        additionalProperties = false,
    )

    private val sendFile = ToolSpec(
        name = CloudToolNames.SEND_FILE,
        description = "把已有工作区文件发送到聊天区展示给用户，向模型只返回路径、名称、类型、大小等元数据，不返回文件内容。任一文件不存在则整体失败。",
        parameters = listOf(
            ToolParameter(
                name = "paths",
                type = ParameterType.ARRAY,
                description = "要发送的文件路径，支持 /workspace/... 或工作区内相对路径；一次最多 20 个。",
                schemaExtras = mapOf("minItems" to 1, "maxItems" to 20),
                itemsSchema = mapOf("type" to "string"),
            ),
            ToolParameter(
                name = "names",
                type = ParameterType.ARRAY,
                description = "可选的自定义显示名，与 paths 一一对应。",
                required = false,
                itemsSchema = mapOf("type" to "string"),
            ),
        ),
        additionalProperties = false,
    )

    private val generateImage = ToolSpec(
        name = CloudToolNames.GENERATE_IMAGE,
        description = "根据文本描述生成图片并在聊天区展示。图片保存到会话工作区，模型只拿到文件元数据；未指定 output_path 时自动命名。",
        parameters = listOf(
            ToolParameter(
                name = "prompt",
                type = ParameterType.STRING,
                description = "图片内容的详细描述（主体、风格、构图、色调、氛围等）。",
            ),
            ToolParameter(
                name = "size",
                type = ParameterType.STRING,
                description = "图片尺寸，如 1024x1024（默认）、1024x1536、1536x1024。",
                required = false,
            ),
            ToolParameter(
                name = "n",
                type = ParameterType.INTEGER,
                description = "生成张数，默认 1，最多 4；多张会逐张生成并各自保存。",
                required = false,
                schemaExtras = mapOf("minimum" to 1, "maximum" to 4),
            ),
            ToolParameter(
                name = "quality",
                type = ParameterType.STRING,
                description = "画质档：low/medium/high/auto/standard/hd，缺省 auto。",
                required = false,
            ),
            ToolParameter(
                name = "background",
                type = ParameterType.STRING,
                description = "背景：transparent 透明底（输出 png）、opaque 不透明、auto 由模型决定。",
                required = false,
            ),
            ToolParameter(
                name = "moderation",
                type = ParameterType.STRING,
                description = "内容审核强度（可选），服务端支持时透传。",
                required = false,
            ),
            ToolParameter(
                name = "output_path",
                type = ParameterType.STRING,
                description = "可选保存路径，如 generated-images/cat.jpg；多张时自动加 -1、-2 序号。缺省自动命名。",
                required = false,
            ),
        ),
        additionalProperties = false,
    )

    private val terminal = ToolSpec(
        name = CloudToolNames.TERMINAL,
        description = "启动和管理云端容器内的持续终端会话，适合耗时任务、常驻服务或需要多次输入的交互命令。send/read 默认只返回自上次之后新增的输出；中断前台进程用 key=ctrl+c；read full=true 看完整历史。",
        parameters = listOf(
            ToolParameter(
                name = "action", type = ParameterType.STRING,
                description = "start=启动；send=发送输入；key=发送快捷键；read=读输出；close=关闭标签。",
                schemaExtras = mapOf("enum" to listOf("start", "send", "key", "read", "close")),
            ),
            ToolParameter(name = "command", type = ParameterType.STRING, description = "start 必填：要运行的 Shell 命令。", required = false),
            ToolParameter(name = "title", type = ParameterType.STRING, description = "start 可选：标签显示名。", required = false),
            ToolParameter(name = "notify", type = ParameterType.BOOLEAN, description = "start 可选：会自行结束的任务设为 true，最多等待 30 秒拿退出输出。", required = false),
            ToolParameter(name = "tab_id", type = ParameterType.STRING, description = "send/key/read/close 的目标标签；read 省略则列出全部标签。", required = false),
            ToolParameter(name = "tab_ids", type = ParameterType.ARRAY, description = "close 可选：批量关闭的标签 id。", required = false, itemsSchema = mapOf("type" to "string")),
            ToolParameter(name = "filter", type = ParameterType.STRING, description = "read 可选：按行筛选的正则表达式。", required = false),
            ToolParameter(name = "full", type = ParameterType.BOOLEAN, description = "read 可选：true 返回完整历史。", required = false),
            ToolParameter(name = "input", type = ParameterType.STRING, description = "send 必填：要发送的命令或文本。", required = false),
            ToolParameter(name = "key", type = ParameterType.STRING, description = "key 必填：ctrl+c、ctrl+d、enter、tab、esc、方向键等。", required = false),
            ToolParameter(name = "submit", type = ParameterType.BOOLEAN, description = "send 可选：末尾追加回车，默认 true。", required = false),
        ),
        additionalProperties = false,
    )

    private val loadSkill = ToolSpec(
        name = CloudToolNames.LOAD_SKILL,
        description = "加载指定技能的完整指令正文。当系统提示「可用技能」清单中的技能适用于当前任务时使用。",
        parameters = listOf(
            ToolParameter(
                name = "skill_name",
                type = ParameterType.STRING,
                description = "要加载的技能名称（与系统提示「可用技能」清单中的名称一致）。",
            ),
        ),
        additionalProperties = false,
    )

    private val installSkill = ToolSpec(
        name = CloudToolNames.INSTALL_SKILL,
        description = "把已经写好的技能目录安装到技能库：scope=global 装到全局技能，scope=project 装到当前工作区项目技能。装完后用 loadSkill 读取使用。",
        parameters = listOf(
            ToolParameter(
                name = "name",
                type = ParameterType.STRING,
                description = "技能名称，目录名与 SKILL.md 里的名称保持一致。",
            ),
            ToolParameter(
                name = "scope",
                type = ParameterType.STRING,
                description = "安装位置：global（全局，所有工作区可用）或 project（仅当前工作区）。默认 project。",
                enum = listOf("global", "project"),
                required = false,
            ),
            ToolParameter(
                name = "source",
                type = ParameterType.STRING,
                description = "技能源目录，容器内路径，默认 /workspace/.minibot/skills/<name>。",
                required = false,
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
        description = "用视觉模型看图片，直接拿到画面内容。支持 JPEG/PNG/GIF/WebP，单张不超过 4MB，" +
            "一次最多 5 张。需要继续追问同几张图时带上返回的 vision_id。" +
            "没有可用视觉模型时会退化为文字识别（OCR），只能拿到图中的文字。" +
            "做视觉判断、看界面布局、核对截图效果时优先用它，而不是让用户描述。",
        parameters = listOf(
            ToolParameter(
                name = "images",
                type = ParameterType.ARRAY,
                description = "图片路径列表，1~5 张。可用工作区相对路径（a.png）或容器绝对路径（/workspace/a.png、/tmp/shot.png）。",
                required = false,
            ),
            ToolParameter(
                name = "id",
                type = ParameterType.STRING,
                description = "识图会话 id：想对同一批图片继续追问时传上一次返回的 vision_id。",
                required = false,
            ),
            ToolParameter(
                name = "prompt",
                type = ParameterType.STRING,
                description = "想从图片里看什么（可选）。不传则默认详细描述内容，有界面或报错时列出关键信息。",
                required = false,
            ),
            ToolParameter(
                name = "detail",
                type = ParameterType.STRING,
                description = "看图精度：low 只看整体（省 token）、high 默认、original 保留原始细节。",
                required = false,
            ),
            ToolParameter(
                name = "path",
                type = ParameterType.STRING,
                description = "旧参数，等价于 images 只传一张；新调用请用 images。",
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
        readFile, list, search, writeFile, appendFile, editFile, bash, webFetch, webSearch, viewImage, browser, todo,
        askUserQuestion, planMode, sendFile, generateImage, terminal, loadSkill, installSkill, MemoryToolSpec.spec,
        TaskToolSpec.spec, MessageParentToolSpec.spec,
    )

    /**
     * 子代理会话只能看到 messageParent，不能再次 task(create)；
     * 主会话才看得到 task，避免无限套娃。
     */
    fun specs(session: SessionRecord?): List<ToolSpec> {
        return if (session != null && session.subagentDepth > 0) {
            listOf(readFile, list, search, writeFile, appendFile, editFile, bash, webFetch, webSearch, viewImage, browser, todo,
        askUserQuestion, planMode, sendFile, generateImage, terminal, loadSkill, MemoryToolSpec.spec, MessageParentToolSpec.spec)
        } else {
            listOf(readFile, list, search, writeFile, appendFile, editFile, bash, webFetch, webSearch, viewImage, browser, todo,
        askUserQuestion, planMode, sendFile, generateImage, terminal, loadSkill, MemoryToolSpec.spec, TaskToolSpec.spec)
        }
    }

    fun definitions(): List<ModelToolDefinition> = specs().map { spec ->
        ModelToolDefinition(
            name = spec.name,
            description = spec.description,
            parametersJson = spec.toJsonString(),
        )
    }

    /**
     * 会话实际可用的工具定义。
     *
     * [allowedTools] 不为 null 时按子代理定义的裁剪结果过滤：模型看不到的工具，
     * 执行层也会再挡一次（见 DockerToolExecutor），避免模型凭历史记忆直接调用。
     */
    fun definitions(
        session: SessionRecord?,
        allowedTools: Set<String>? = null,
        /** 内置工具之外的定义，例如用户装的插件工具；白名单同样作用于它们。 */
        extra: List<ModelToolDefinition> = emptyList(),
    ): List<ModelToolDefinition> {
        val specs = specs(session)
        val effective = if (allowedTools == null) specs else specs.filter { it.name in allowedTools }
        val extraEffective = if (allowedTools == null) extra else extra.filter { it.name in allowedTools }
        return effective.map { spec ->
            ModelToolDefinition(
                name = spec.name,
                description = spec.description,
                parametersJson = spec.toJsonString(),
            )
        } + extraEffective
    }

    /** 全部工具名，供子代理定义做白名单裁剪。 */
    fun specNames(): List<String> = specs().map { it.name }
}
