package com.minibot.control.tool

import com.minibot.control.model.ModelToolCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/**
 * 解析模型偶发返回的文本工具调用：`<tool_call>name<param_key>k</param_key><param_value>v</param_value>...</tool_call>`。
 *
 * 正常路径走 OpenAI 原生 tool_calls；少数模型在超长参数或网关降级时会退回这套文本格式。
 * 这里只接受完整闭合的块，半截内容仍按截断错误处理，避免拿不完整的参数去写文件。
 */
object ToolCallTextParser {
    private val block = Regex("""<tool_call>\s*([A-Za-z0-9_.-]+)(.*?)</tool_call>""", RegexOption.DOT_MATCHES_ALL)
    private val param = Regex("""<param_key>(.*?)</param_key>\s*<param_value>(.*?)</param_value>""", RegexOption.DOT_MATCHES_ALL)

    data class Parsed(val text: String, val calls: List<ModelToolCall>)

    fun parse(raw: String): Parsed {
        val calls = mutableListOf<ModelToolCall>()
        val ranges = mutableListOf<IntRange>()
        block.findAll(raw).forEach { match ->
            val name = match.groupValues[1]
            val body = match.groupValues[2]
            val args = buildMap {
                param.findAll(body).forEach { p ->
                    put(p.groupValues[1].trim(), p.groupValues[2])
                }
            }
            if (args.isNotEmpty()) {
                val json = JsonObject(args.mapValues { (_, value) -> JsonPrimitive(value) }).toString()
                calls += ModelToolCall(
                    id = "text-${UUID.randomUUID()}",
                    name = name,
                    arguments = json,
                )
                ranges += match.range
            }
        }
        if (calls.isEmpty()) return Parsed(raw, emptyList())
        val remaining = StringBuilder(raw)
        ranges.asReversed().forEach { remaining.delete(it.first, it.last + 1) }
        return Parsed(remaining.toString().trim(), calls)
    }
}
