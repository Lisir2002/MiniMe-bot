package com.minibot.control.tool

import com.minibot.control.container.ContainerFileService
import com.minibot.control.session.SessionRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import org.slf4j.LoggerFactory

/**
 * 云端浏览器 sidecar 的 HTTP 客户端。
 *
 * 控制面不再把动作丢给 App 的隐藏 WebView，而是直接调用云端常驻的
 * Chromium + Playwright 服务。动作和参数语义与本地 BrowserTool 保持一致；
 * 截图由 sidecar 返回 base64，控制面负责落到当前工作区，模型和 App 都能直接打开。
 */
class ServerBrowserClient(
    private val baseUrl: String,
    private val token: String? = null,
    private val files: ContainerFileService? = null,
    private val timeoutMs: Long = 120_000L,
) {
    private val logger = LoggerFactory.getLogger(ServerBrowserClient::class.java)
    private val json = Json { ignoreUnknownKeys = true }
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    suspend fun execute(
        session: SessionRecord,
        request: BrowserActionRequest,
    ): BrowserExecutionOutcome = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("profileId", session.profileId)
            put("sessionId", session.id)
            put("workspacePath", session.workspacePath.orEmpty())
            put("action", request.action)
            put("arguments", json.parseToJsonElement(request.argumentsJson))
        }.toString()
        val httpRequest = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl.trimEnd('/') + "/action"))
            .timeout(Duration.ofMillis(timeoutMs))
            .header("Content-Type", "application/json")
            .apply { token?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = try {
            http.send(httpRequest, HttpResponse.BodyHandlers.ofString())
        } catch (error: Exception) {
            logger.warn("Browser sidecar request failed: {}", error.toString())
            return@withContext BrowserExecutionOutcome(
                errorCode = "browser_unreachable",
                errorMessage = "云端浏览器服务不可达：${error.message.orEmpty()}",
            )
        }
        if (response.statusCode() !in 200..299) {
            return@withContext BrowserExecutionOutcome(
                errorCode = "browser_http_error",
                errorMessage = "云端浏览器返回 HTTP ${response.statusCode()}",
            )
        }
        val root = runCatching { json.parseToJsonElement(response.body()).jsonObject }.getOrElse {
            return@withContext BrowserExecutionOutcome(
                errorCode = "browser_bad_response",
                errorMessage = "云端浏览器返回了无法解析的结果",
            )
        }
        if (root["ok"]?.jsonPrimitive?.contentOrNull != "true") {
            return@withContext BrowserExecutionOutcome(
                errorCode = root["errorCode"]?.jsonPrimitive?.contentOrNull ?: "browser_failed",
                errorMessage = root["errorMessage"]?.jsonPrimitive?.contentOrNull ?: "云端浏览器操作失败",
            )
        }
        var data = root["data"]?.toString() ?: "{}"
        val image = root["image"] as? JsonObject
        if (image != null) {
            val mime = image["mimeType"]?.jsonPrimitive?.contentOrNull ?: "image/png"
            val encoded = image["base64"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                return@withContext BrowserExecutionOutcome(
                    errorCode = "browser_screenshot_failed",
                    errorMessage = "浏览器截图没有返回有效图片",
                )
            }
            val workspaceId = session.workspaceId
            if (files == null || workspaceId.isNullOrBlank()) {
                return@withContext BrowserExecutionOutcome(
                    errorCode = "browser_workspace_unavailable",
                    errorMessage = "当前会话没有可写入的工作区",
                )
            }
            // files 的根目录已经是当前工作区，不能再把 workspacePath 的相对段拼进去，
            // 否则 legacy 工作区会写成 legacy/legacy/.minibot/...。
            val stamp = System.currentTimeMillis()
            val filePath = ".minibot/browser-screenshots/screenshot-$stamp.png"
            runCatching { files.writeBinary(session.profileId, workspaceId, filePath, bytes) }
                .getOrElse {
                    return@withContext BrowserExecutionOutcome(
                        errorCode = "browser_screenshot_write_failed",
                        errorMessage = "截图写入工作区失败：${it.message.orEmpty()}",
                    )
                }
            val workspaceRoot = session.workspacePath?.trimEnd('/')?.ifBlank { "/workspace" } ?: "/workspace"
            val logicalPath = "$workspaceRoot/${filePath.trimStart('/')}"
            data = buildJsonObject {
                put("path", logicalPath)
                put("mimeType", mime)
                put("bytes", bytes.size)
                put("workspacePath", session.workspacePath.orEmpty())
            }.toString()
        }
        val tabId = root["tabId"]?.jsonPrimitive?.contentOrNull
        val parsed = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull()
        if (!tabId.isNullOrBlank() && parsed != null) {
            data = buildJsonObject {
                parsed.forEach { (key, value) -> put(key, value) }
                put("tabId", tabId)
            }.toString()
        }
        BrowserExecutionOutcome(data = data)
    }
}
