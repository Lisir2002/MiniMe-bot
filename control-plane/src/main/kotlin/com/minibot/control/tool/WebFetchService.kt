package com.minibot.control.tool

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.Charset
import java.time.Duration

data class WebFetchRequest(
    val url: String,
    val format: String = "text",
)

/**
 * 控制面自己的网页抓取实现：不依赖容器里的 curl，也不反向调用 App。
 * 只允许公网 http/https，手动跟随重定向并逐跳校验目标，避免把控制面当成内网探测器。
 */
class WebFetchService(
    private val maxBytes: Int = 5 * 1024 * 1024,
    private val maxChars: Int = 100_000,
    private val timeout: Duration = Duration.ofSeconds(15),
) {
    private val client = HttpClient.newBuilder()
        .connectTimeout(timeout)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    fun fetch(request: WebFetchRequest): String {
        var uri = parsePublicUri(request.url)
        repeat(4) {
            val response = send(uri)
            val status = response.statusCode()
            if (status in REDIRECTS) {
                val location = response.headers().firstValue("location").orElse(null)
                    ?: throw ToolException("fetch_failed", "重定向缺少 Location", 502)
                uri = parsePublicUri(uri.resolve(location).toString())
                return@repeat
            }
            if (status !in 200..299) {
                throw ToolException("fetch_failed", "HTTP $status：${uri.host}", 502)
            }
            val body = readLimited(response)
            val charset = charsetOf(response)
            val text = body.toString(charset)
            val output = if (request.format == "html") text else htmlToText(text)
            return if (output.length > maxChars) {
                output.take(maxChars) + "\n\n[网页内容超长，已截断]"
            } else {
                output
            }
        }
        throw ToolException("fetch_failed", "重定向次数过多", 502)
    }

    private fun send(uri: URI): HttpResponse<java.io.InputStream> {
        val request = HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .GET()
            .build()
        return try {
            client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (error: Exception) {
            throw ToolException("fetch_failed", "抓取失败：${error.message ?: error.javaClass.simpleName}", 502)
        }
    }

    private fun readLimited(response: HttpResponse<java.io.InputStream>): ByteArray {
        val declared = response.headers().firstValueAsLong("content-length").orElse(-1)
        if (declared > maxBytes) throw ToolException("fetch_too_large", "网页超过 5MB", 413)
        val out = ByteArrayOutputStream()
        response.body().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > maxBytes) throw ToolException("fetch_too_large", "网页超过 5MB", 413)
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun charsetOf(response: HttpResponse<*>): Charset {
        val contentType = response.headers().firstValue("content-type").orElse("")
        val match = CHARSET.find(contentType)?.groupValues?.getOrNull(1)
        return runCatching { Charset.forName(match ?: "UTF-8") }.getOrDefault(Charsets.UTF_8)
    }

    private fun parsePublicUri(raw: String): URI {
        val uri = runCatching { URI(raw.trim()) }.getOrElse {
            throw ToolException("invalid_url", "URL 格式非法")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw ToolException("invalid_url", "只支持 http:// 或 https://")
        }
        val host = uri.host ?: throw ToolException("invalid_url", "URL 缺少主机名")
        val addresses = runCatching { InetAddress.getAllByName(host).toList() }.getOrElse {
            throw ToolException("fetch_failed", "无法解析主机名：$host", 502)
        }
        if (addresses.isEmpty() || addresses.any { it.isBlocked() }) {
            throw ToolException("invalid_url", "不允许访问本机或内网地址")
        }
        return uri
    }

    private fun InetAddress.isBlocked(): Boolean =
        isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress ||
            isSiteLocalAddress || isMulticastAddress

    private fun htmlToText(html: String): String {
        var text = html
        text = SCRIPT_STYLE.replace(text, " ")
        text = COMMENT.replace(text, " ")
        text = BLOCK_TAG.replace(text, "\n")
        text = TAG.replace(text, " ")
        text = ENTITY.replace(text) { match ->
            when (match.groupValues[1].lowercase()) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "nbsp" -> " "
                else -> match.value
            }
        }
        return text.lineSequence()
            .map { it.replace(WHITESPACE, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36"
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        val CHARSET = Regex("""charset=["']?([A-Za-z0-9._-]+)""", RegexOption.IGNORE_CASE)
        val SCRIPT_STYLE = Regex("""<(script|style)[^>]*>.*?</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
        val BLOCK_TAG = Regex("""</?(p|div|br|li|tr|h[1-6]|section|article|header|footer|table|ul|ol)[^>]*>""", RegexOption.IGNORE_CASE)
        val TAG = Regex("""<[^>]+>""", RegexOption.DOT_MATCHES_ALL)
        val ENTITY = Regex("""&(#x?[0-9a-fA-F]+|[a-zA-Z]+);""")
        val WHITESPACE = Regex("""[\t\r\f\u00a0 ]+""")
    }
}
