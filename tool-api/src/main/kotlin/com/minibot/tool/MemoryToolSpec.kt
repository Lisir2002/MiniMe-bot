package com.minibot.tool

/**
 * 长期记忆工具的共享定义。本地容器与控制面必须使用同一份参数和说明，
 * 模型在一端学会的 `memory` 调用可以直接迁移到另一端。
 */
object MemoryToolSpec {
    private val editItemSchema: Map<String, Any> = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "old_string" to mapOf(
                "type" to "string",
                "description" to "要被替换的原文，需与记忆当前正文精确匹配（含缩进和换行）。带足够上下文以保证唯一。",
            ),
            "new_string" to mapOf(
                "type" to "string",
                "description" to "替换后的新内容。传空字符串表示删除匹配到的内容。",
            ),
            "replace_all" to mapOf(
                "type" to "boolean",
                "description" to "是否替换该 old_string 的全部匹配项。默认 false（要求唯一匹配）。",
            ),
        ),
        "required" to listOf("old_string", "new_string"),
    )

    val spec: ToolSpec = ToolSpec(
        name = "memory",
        description = "管理 AI 的长期记忆（读取/保存/局部编辑/删除/列表）。发现新的用户偏好、项目约定或架构决策时主动记录。",
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ParameterType.STRING,
                description = "操作类型：read=读取记忆正文；save=保存（创建或全量覆盖）；edit=局部编辑已有正文；delete=删除；list=列出所有记忆摘要",
                enum = listOf("read", "save", "edit", "delete", "list"),
            ),
            ToolParameter(
                name = "name",
                type = ParameterType.STRING,
                description = "记忆的短名称（作为文件名，如 conventions）。list 操作可省略。",
                required = false,
            ),
            ToolParameter(
                name = "description",
                type = ParameterType.STRING,
                description = "一句话摘要（save 必填），用于系统提示词中的记忆清单；需要正文时用 read 加载。",
                required = false,
            ),
            ToolParameter(
                name = "content",
                type = ParameterType.STRING,
                description = "记忆的详细正文（Markdown 格式，save 必填）。",
                required = false,
            ),
            ToolParameter(
                name = "edits",
                type = ParameterType.ARRAY,
                description = "edit 操作要应用的编辑列表，按顺序依次生效，每个编辑在前一个的结果上匹配。" +
                    "单处修改也用只含一个元素的数组。每个元素：{old_string, new_string, replace_all?}。",
                required = false,
                itemsSchema = editItemSchema,
            ),
            ToolParameter(
                name = "scope",
                type = ParameterType.STRING,
                description = "作用域：project=当前项目专属；global=跨项目通用。默认为 project。",
                enum = listOf("project", "global"),
                required = false,
            ),
        ),
        additionalProperties = false,
    )

    fun parametersByName(): Map<String, ToolParameter> = spec.parameters.associateBy { it.name }
}
