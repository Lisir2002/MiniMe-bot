package com.minibot.tool

/** 子代理工具 `task` 的云端共享定义，参数与本地 TaskTool 保持一致。 */
object TaskToolSpec {
    private val taskItemSchema: Map<String, Any> = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "prompt" to mapOf("type" to "string", "description" to "给子代理的完整指令（必填）"),
            "description" to mapOf("type" to "string", "description" to "子代理任务描述，作为子会话标题"),
            "agent" to mapOf("type" to "string", "description" to "自定义子代理名（可选）"),
            "tier" to mapOf("type" to "string", "enum" to listOf("light", "standard", "strong"), "description" to "模型档位（可选）"),
        ),
        "required" to listOf("prompt"),
    )

    val spec = ToolSpec(
        name = "task",
        description = "管理子代理：创建、发消息、读取结果、停止、删除、列出。子代理拥有独立上下文与独立会话，" +
            "按自己的工具集工作，不能嵌套创建子代理；每个账号最多同时运行 5 个。任务完成后会通知主会话，无需轮询。",
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ParameterType.STRING,
                description = "操作类型：create（默认）/ send / read / stop / del / list",
                required = false,
                enum = listOf("create", "send", "read", "stop", "del", "list"),
            ),
            ToolParameter("id", ParameterType.STRING, "子会话 id（read/send/stop/del 必填）", required = false),
            ToolParameter("description", ParameterType.STRING, "子代理任务描述（create 用，作为子会话标题）", required = false),
            ToolParameter("prompt", ParameterType.STRING, "给子代理的完整指令（create 必填）", required = false),
            ToolParameter("agent", ParameterType.STRING, "自定义子代理名（create 可选）", required = false),
            ToolParameter(
                name = "tier",
                type = ParameterType.STRING,
                description = "模型档位（create 可选）：light / standard / strong",
                required = false,
                enum = listOf("light", "standard", "strong"),
            ),
            ToolParameter(
                name = "tasks",
                type = ParameterType.ARRAY,
                description = "批量创建任务列表（create 可选，与 prompt 二选一）",
                required = false,
                itemsSchema = taskItemSchema,
            ),
            ToolParameter("message", ParameterType.STRING, "发给子代理的消息正文（send 必填）", required = false),
        ),
        additionalProperties = false,
    )

    fun parametersByName(): Map<String, ToolParameter> = spec.parameters.associateBy { it.name }
}

/** 子代理主动给父会话发消息；只有子代理会话能看到这个工具。 */
object MessageParentToolSpec {
    val spec = ToolSpec(
        name = "messageParent",
        description = "子代理向父会话发送一条消息或阶段进展。父会话空闲时会启动一轮处理，忙碌时排队。",
        parameters = listOf(
            ToolParameter("message", ParameterType.STRING, "要发给父会话的消息正文"),
        ),
        additionalProperties = false,
    )

    fun parametersByName(): Map<String, ToolParameter> = spec.parameters.associateBy { it.name }
}
