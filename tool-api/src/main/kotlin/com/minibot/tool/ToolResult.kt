package com.minibot.tool

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

@Serializable
data class ToolImage(
    val mimeType: String,
    val base64Data: String,
    val path: String = "",
)

@Serializable
sealed class ToolResult {
    @Serializable
    @SerialName("success")
    data class Success(
        val data: JsonElement,
        val images: List<ToolImage> = emptyList(),
    ) : ToolResult()

    @Serializable
    @SerialName("error")
    data class Error(val message: String, val code: String = "UNKNOWN") : ToolResult()

    @Serializable
    @SerialName("partial")
    data class Partial(val data: JsonElement, val message: String) : ToolResult()
}

private val ToolResultTransportJson = Json {
    classDiscriminator = "status"
    encodeDefaults = true
}

fun ToolResult.toTransportString(): String = ToolResultTransportJson.encodeToString(this)

@Serializable
data class ToolCall(
    val id: String,
    val name: String,
    val arguments: Map<String, JsonElement>,
)

data class PendingToolPermission(
    val id: String,
    val toolName: String,
    val title: String,
    val summary: String,
    val details: String,
    val argsPreview: String,
    val rememberablePatterns: List<String> = emptyList(),
    val rememberDisabledReason: String? = null,
    val sessionId: String = "",
    val origin: String = ORIGIN_CHAT,
    val pluginId: String? = null,
    val pluginName: String? = null,
) {
    companion object {
        const val ORIGIN_CHAT = "chat"
        const val ORIGIN_PLUGIN = "plugin"
        const val ORIGIN_PLUGIN_PERMISSION = "plugin_permission"
    }
}
