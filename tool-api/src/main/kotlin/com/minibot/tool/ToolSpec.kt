package com.minibot.tool

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class ParameterType {
    STRING, INTEGER, BOOLEAN, ARRAY, OBJECT
}

data class ToolParameter(
    val name: String,
    val type: ParameterType,
    val description: String,
    val required: Boolean = true,
    val enum: List<String>? = null,
    /**
     * 当 [type] 为 [ParameterType.ARRAY] 时，描述数组元素的 JSON Schema（原样并入
     * function-calling 的 items 字段）。为空时兜底为字符串数组 schema。
     */
    val itemsSchema: Map<String, Any>? = null,
    /** 额外并入参数 JSON Schema 的键，如 minimum / minItems / maxItems。 */
    val schemaExtras: Map<String, Any>? = null,
)

enum class ToolPermissionPolicy {
    AUTO_APPROVE, ASK
}

enum class ToolCapability {
    READ_WORKSPACE,
    WRITE_WORKSPACE,
    EXECUTE_COMMANDS,
    NETWORK_READ,
    NETWORK_WRITE,
    READ_AGENT_CONFIG,
    MODIFY_AGENT_CONFIG,
    MODIFY_CONTAINER_ENV,
    USER_INTERACTION,
    MODIFY_SESSION_STATE,
    MODIFY_TODO_STATE,
    EXTERNAL_TOOL,
}

/**
 * 工具规格：App 与云端共用同一份名字、参数和模型侧 JSON Schema。
 *
 * 这里只存“工具长什么样”，不存执行实现。执行端各自用自己的适配器，
 * 但模型看到的工具定义必须由同一个 builder 产出，避免两边参数漂移。
 */
data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: List<ToolParameter>,
    val additionalProperties: Boolean? = null,
) {
    fun toJsonSchemaMap(): Map<String, Any> {
        val properties = LinkedHashMap<String, Any>()
        val required = mutableListOf<String>()
        parameters.forEach { param ->
            val prop = LinkedHashMap<String, Any>()
            prop["type"] = param.type.name.lowercase()
            prop["description"] = param.description
            param.schemaExtras?.forEach { (key, value) -> prop[key] = value }
            param.enum?.let { prop["enum"] = it }
            if (param.type == ParameterType.ARRAY) {
                prop["items"] = param.itemsSchema ?: mapOf("type" to "string")
            }
            properties[param.name] = prop
            if (param.required) required.add(param.name)
        }
        val root = LinkedHashMap<String, Any>()
        root["type"] = "object"
        root["properties"] = properties
        root["required"] = required
        additionalProperties?.let { root["additionalProperties"] = it }
        return root
    }

    fun toJsonSchema(): JsonObject = toJsonElement(toJsonSchemaMap()) as JsonObject

    fun toJsonString(): String = toJsonSchema().toString()
}

private fun toJsonElement(value: Any?): JsonElement = when (value) {
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Map<*, *> -> buildJsonObject {
        value.forEach { (key, item) ->
            if (key is String) put(key, toJsonElement(item))
        }
    }
    is Iterable<*> -> JsonArray(value.map { toJsonElement(it) })
    is Array<*> -> JsonArray(value.map { toJsonElement(it) })
    null -> JsonNull
    else -> JsonPrimitive(value.toString())
}
