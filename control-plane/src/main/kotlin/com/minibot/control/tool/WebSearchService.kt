package com.minibot.control.tool

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

data class WebSearchRequest(
    val query: String,
    val maxResults: Int = 10,
)

/**
 * 云端联网搜索：直接调用 Parallel AI 的公开 MCP 搜索接口，不经过 App，
 * 也不依赖容器里安装任何搜索客户端。
 *
 * 结果同时保留两份：
 * - [WebSearchResult.text] 给模型阅读；
 * - [WebSearchResult.data] 给 App 复用本地 WebSearchResultCard 卡片。
 */
class WebSearchService(
    private val endpoint: String = DEFAULT_ENDPOINT,
    private val timeout: Duration = Duration.ofSeconds(30),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = HttpClient.newBuilder()
        .connectTimeout(timeout)
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    fun search(request: WebSearchRequest): WebSearchResult {
        val query = request.query.trim()
        if (query.isBlank()) throw ToolException("invalid_query", "query 不能为空")
        if (query.length > 4_000) throw ToolException("invalid_query", "query 过长")

        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", "web_search")
                put("arguments", buildJsonObject {
                    put("objective", query)
                    put("search_queries", JsonArray(listOf(JsonPrimitive(query))))
                    put("session_id", SESSION_ID)
                })
            })
        }.toString()

        val httpRequest = HttpRequest.newBuilder(URI(endpoint))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("User-Agent", "minibot-control/1.0")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = try {
            client.send(httpRequest, HttpResponse.BodyHandlers.ofString())
        } catch (error: Exception) {
            throw ToolException("search_failed", "搜索请求失败：${error.message ?: error.javaClass.simpleName}", 502)
        }
        if (response.statusCode() !in 200..299) {
            throw ToolException("search_failed", "搜索服务返回 HTTP ${response.statusCode()}", 502)
        }
        val raw = extractResultText(response.body())
            ?: throw ToolException("search_failed", "搜索服务没有返回可读结果", 502)
        val text = raw.trim()
        if (text.isBlank()) {
            return WebSearchResult(
                text = "未找到关于「$query」的搜索结果，请更换关键词重试。",
                data = buildJsonObject {
                    put("results", JsonArray(emptyList()))
                    put("query", query)
                }.toString(),
            )
        }

        val data = runCatching {
            val obj = json.parseToJsonElement(text).jsonObject
            if (obj["results"] is JsonArray) obj else null
        }.getOrNull()
            ?: buildJsonObject {
                put("results", JsonArray(listOf(buildJsonObject {
                    put("title", "搜索结果")
                    put("url", "")
                    put("excerpts", JsonArray(listOf(JsonPrimitive(text.take(8_192)))))
                })))
                put("query", query)
            }
        return WebSearchResult(text = text, data = data.toString())
    }

    /** 兼容普通 JSON 与 SSE：逐个 data 行解析，取第一个带 result 的响应。 */
    private fun extractResultText(body: String): String? {
        if (body.isBlank()) return null
        val candidates = buildList {
            body.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { line ->
                    when {
                        line.startsWith("data:") -> add(line.removePrefix("data:").trim())
                        line.startsWith("{") -> add(line)
                    }
                }
            if (isEmpty()) add(body.trim())
        }
        var lastError: String? = null
        for (candidate in candidates) {
            val obj = runCatching { json.parseToJsonElement(candidate).jsonObject }.getOrNull() ?: continue
            obj["error"]?.let { error ->
                lastError = (error as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: error.toString()
                continue
            }
            val result = obj["result"] as? JsonObject ?: continue
            val content = result["content"] as? JsonArray ?: continue
            val text = content.firstOrNull()
                ?.jsonObject
                ?.get("text")
                ?.jsonPrimitive
                ?.contentOrNull
            if (!text.isNullOrBlank()) return text
        }
        if (lastError != null) throw ToolException("search_failed", lastError!!, 502)
        return null
    }

    private companion object {
        const val DEFAULT_ENDPOINT = "https://search.parallel.ai/mcp"
        const val SESSION_ID = "minibot-control"
    }
}

data class WebSearchResult(
    val text: String,
    val data: String,
)
