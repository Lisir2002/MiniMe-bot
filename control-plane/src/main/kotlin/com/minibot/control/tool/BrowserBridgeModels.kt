package com.minibot.control.tool

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.contentOrNull

/**
 * 云端 browser 工具的一次动作。参数原样保留为 JSON 对象，交给 App 侧
 * BrowserTool 解析，避免控制面和 WebView 各自维护一套动作字段。
 */
data class BrowserActionRequest(
    val action: String,
    val argumentsJson: String,
) {
    /** 审批卡片与 tool.started 事件共用的单行摘要。 */
    fun summary(): String {
        val target = BrowserActionSummary.target(argumentsJson)
        return if (target.isBlank()) "browser $action" else "browser $action $target"
    }
}

@Serializable
data class BrowserRequestRecord(
    val id: String,
    val sessionId: String,
    val turnId: String,
    val profileId: String,
    val workspaceId: String? = null,
    val workspacePath: String? = null,
    val action: String,
    val argumentsJson: String,
    val status: String,
    val resultJson: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val expiresAt: String,
    val createdAt: String,
)

@Serializable
data class BrowserRequestResponse(
    val status: String,
    val data: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

data class BrowserExecutionOutcome(
    val data: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val timedOut: Boolean = false,
)

private object BrowserActionSummary {
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    fun target(argumentsJson: String): String = runCatching {
        val obj = json.parseToJsonElement(argumentsJson).let {
            it as? kotlinx.serialization.json.JsonObject
        } ?: return@runCatching ""
        val keys = listOf("url", "selector", "condition", "tabId", "key")
        keys.firstNotNullOfOrNull { key ->
            (obj[key] as? kotlinx.serialization.json.JsonPrimitive)
                ?.contentOrNull
                ?.takeIf { it.isNotBlank() }
        }.orEmpty()
    }.getOrDefault("")
}
