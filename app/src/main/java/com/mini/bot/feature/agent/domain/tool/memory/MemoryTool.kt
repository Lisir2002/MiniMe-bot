package com.mini.bot.feature.agent.domain.tool.memory

import android.content.Context
import com.mini.bot.R
import com.mini.bot.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import com.mini.bot.feature.agent.domain.memory.MemoryEdit
import com.mini.bot.feature.agent.domain.memory.MemoryEditResult
import com.mini.bot.feature.agent.domain.memory.MemoryRepository
import com.mini.bot.feature.agent.domain.memory.MemoryScope
import com.mini.bot.feature.agent.domain.model.AgentContext
import com.minibot.tool.MemoryToolSpec
import com.mini.bot.feature.agent.domain.tool.AbstractContextualTool
import com.mini.bot.feature.agent.domain.tool.ToolCapability
import com.mini.bot.feature.agent.domain.tool.ToolParameter
import com.mini.bot.feature.agent.domain.tool.ToolPermissionPolicy
import com.mini.bot.feature.agent.domain.tool.ToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

class MemoryTool @Inject constructor(
    private val memoryRepository: MemoryRepository,
    @param:ApplicationContext private val appContext: Context
) : AbstractContextualTool() {
    private companion object {
        const val TAG = "MemoryTool"
    }

    override val name = "memory"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.READ_AGENT_CONFIG, ToolCapability.MODIFY_AGENT_CONFIG)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        return when (args["action"]?.jsonPrimitive?.contentOrNull) {
            "read", "list" -> setOf(ToolCapability.READ_AGENT_CONFIG)
            else -> capabilities
        }
    }
    override val description =
        "管理 AI 的长期记忆（读取/保存/局部编辑/删除/列表）。发现新的用户偏好、项目约定或架构决策时主动记录。"

    override val parameters: Map<String, ToolParameter> = MemoryToolSpec.parametersByName()

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return com.minibot.tool.ToolResult.Error("缺少必需参数：action", "MISSING_ACTION")
        
        val memoryName = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
        val scopeStr = args["scope"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        val scope = if (scopeStr == "global") MemoryScope.GLOBAL else MemoryScope.PROJECT

        return try {
            when (action) {
                "list" -> handleList(context.projectRoot)
                "read" -> handleRead(memoryName, context.projectRoot)
                "save" -> handleSave(args, memoryName, scope, context.projectRoot)
                "edit" -> handleEdit(args, memoryName, scope, context.projectRoot)
                "delete" -> handleDelete(memoryName, scope, context.projectRoot)
                else -> com.minibot.tool.ToolResult.Error("不支持的操作：$action", "UNSUPPORTED_ACTION")
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "Memory 工具执行失败: ${e.message}", e)
            com.minibot.tool.ToolResult.Error("记忆操作失败：${e.message}")
        }
    }

    private fun handleList(projectRoot: String?): ToolResult {
        val memories = memoryRepository.listMemories(projectRoot)
        if (memories.isEmpty()) return com.minibot.tool.ToolResult.Success(JsonPrimitive("当前没有任何记忆。"))
        
        val list = memories.joinToString("\n") { "- ${it.name} (${it.scope.name.lowercase()}): ${it.description}" }
        return com.minibot.tool.ToolResult.Success(JsonPrimitive("当前记忆列表：\n$list"))
    }

    private fun handleRead(name: String?, projectRoot: String?): ToolResult {
        if (name.isNullOrEmpty()) return com.minibot.tool.ToolResult.Error("read 操作缺少必需参数：name", "MISSING_NAME")
        val content = memoryRepository.loadContent(name, projectRoot)
            ?: return com.minibot.tool.ToolResult.Error("未找到记忆「$name」", "MEMORY_NOT_FOUND")
        return com.minibot.tool.ToolResult.Success(JsonPrimitive(content))
    }

    private fun handleSave(args: Map<String, JsonElement>, name: String?, scope: MemoryScope, projectRoot: String?): ToolResult {
        if (name.isNullOrEmpty()) return com.minibot.tool.ToolResult.Error("save 操作缺少必需参数：name", "MISSING_NAME")
        val description = args["description"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return com.minibot.tool.ToolResult.Error("save 操作缺少必需参数：description", "MISSING_DESCRIPTION")
        val content = args["content"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return com.minibot.tool.ToolResult.Error("save 操作缺少必需参数：content", "MISSING_CONTENT")

        if (scope == MemoryScope.PROJECT && projectRoot.isNullOrBlank()) {
            return com.minibot.tool.ToolResult.Error("当前未选择工作区，无法保存项目级记忆，请改用 scope=global", "NO_WORKSPACE")
        }

        val success = memoryRepository.saveMemory(name, description, content, scope, projectRoot)
        return if (success) {
            com.minibot.tool.ToolResult.Success(JsonPrimitive(appContext.getString(R.string.tool_memory_saved, name, scope.name.lowercase())))
        } else {
            com.minibot.tool.ToolResult.Error("保存记忆失败，请查看日志。", "SAVE_FAILED")
        }
    }

    private fun handleEdit(args: Map<String, JsonElement>, name: String?, scope: MemoryScope, projectRoot: String?): ToolResult {
        if (name.isNullOrEmpty()) return com.minibot.tool.ToolResult.Error("edit 操作缺少必需参数：name", "MISSING_NAME")

        val edits = parseEdits(args)
            ?: return com.minibot.tool.ToolResult.Error("edit 操作缺少必需参数：edits", "MISSING_EDITS")

        if (scope == MemoryScope.PROJECT && projectRoot.isNullOrBlank()) {
            return com.minibot.tool.ToolResult.Error("当前未选择工作区，无法编辑项目级记忆，请改用 scope=global", "NO_WORKSPACE")
        }

        return when (val result = memoryRepository.editMemory(name, edits, scope, projectRoot)) {
            is MemoryEditResult.Success ->
                com.minibot.tool.ToolResult.Success(JsonPrimitive("已编辑记忆「$name」的正文（${scope.name.lowercase()} 作用域）。"))
            is MemoryEditResult.NotFound ->
                com.minibot.tool.ToolResult.Error("未找到记忆「${result.name}」，请先通过 save 创建，或确认 name 与作用域是否正确。", "MEMORY_NOT_FOUND")
            is MemoryEditResult.Error ->
                com.minibot.tool.ToolResult.Error(result.message, result.code)
        }
    }

    private fun parseEdits(args: Map<String, JsonElement>): List<MemoryEdit>? {
        val arr = args["edits"] as? JsonArray ?: return null
        if (arr.isEmpty()) return null
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val old = obj["old_string"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val new = obj["new_string"]?.jsonPrimitive?.contentOrNull ?: ""
            val all = obj["replace_all"]?.jsonPrimitive?.booleanOrNull ?: false
            MemoryEdit(old, new, all)
        }.takeIf { it.isNotEmpty() }
    }

    private fun handleDelete(name: String?, scope: MemoryScope, projectRoot: String?): ToolResult {
        if (name.isNullOrEmpty()) return com.minibot.tool.ToolResult.Error("delete 操作缺少必需参数：name", "MISSING_NAME")
        
        val success = memoryRepository.deleteMemory(name, scope, projectRoot)
        return if (success) {
            com.minibot.tool.ToolResult.Success(JsonPrimitive("已删除 ${scope.name.lowercase()} 作用域的记忆「$name」。"))
        } else {
            com.minibot.tool.ToolResult.Error("删除失败，记忆「$name」可能不存在于该作用域。", "DELETE_FAILED")
        }
    }
}
