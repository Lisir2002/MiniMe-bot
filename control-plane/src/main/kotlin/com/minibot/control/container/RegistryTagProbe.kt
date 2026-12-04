package com.minibot.control.container

import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import org.slf4j.LoggerFactory

/**
 * 读取镜像仓库里真实存在的标签，用来过滤部署选项。
 *
 * 部署选项如果列出仓库里并不存在的标签，App 会默认选中第一个，创建时必然拉取失败。
 * 这里只做一次轻量的 tags 探测，匿名或带凭据都能用；探测失败返回 null，
 * 由调用方决定是否退回完整列表，避免网络抖动把选项清空。
 */
object RegistryTagProbe {
    private val logger = LoggerFactory.getLogger(RegistryTagProbe::class.java)

    fun list(imageRegistry: String, username: String?, token: String?): Set<String>? {
        val reference = imageRegistry.trim().removeSuffix("/")
        val host = reference.substringBefore('/').lowercase()
        val repository = reference.substringAfter('/', missingDelimiterValue = "")
        if (host.isBlank() || repository.isBlank()) return null

        return try {
            val authToken = fetchAuthToken(host, repository, username, token)
            val tags = fetchTags(host, repository, authToken)
            if (tags.isEmpty()) {
                logger.warn("Registry {} reported no tags for {}", host, repository)
            }
            tags
        } catch (error: Exception) {
            logger.warn("Failed to read tags from {}: {}", reference, error.message)
            null
        }
    }

    private fun fetchAuthToken(host: String, repository: String, username: String?, token: String?): String? {
        val tokenUrl = when (host) {
            "ghcr.io" -> "https://ghcr.io/token?scope=repository:$repository:pull&service=ghcr.io"
            "docker.io", "registry-1.docker.io", "index.docker.io" ->
                "https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repository:pull"
            else -> null
        } ?: return null

        val body = httpGet(tokenUrl, basicAuth = basicAuth(username, token)) ?: return null
        return JSON_TOKEN.find(body)?.groupValues?.get(1)
            ?: JSON_ACCESS_TOKEN.find(body)?.groupValues?.get(1)
    }

    private fun fetchTags(host: String, repository: String, authToken: String?): Set<String> {
        val url = "https://$host/v2/$repository/tags/list?n=200"
        val body = httpGet(url, bearer = authToken) ?: return emptySet()
        val raw = JSON_TAGS.find(body)?.groupValues?.get(1).orEmpty()
        return raw.split(',')
            .map { it.trim().trim('"') }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun httpGet(url: String, basicAuth: String? = null, bearer: String? = null): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3000
            readTimeout = 3000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            basicAuth?.let { setRequestProperty("Authorization", "Basic $it") }
            bearer?.let { setRequestProperty("Authorization", "Bearer $it") }
        }
        return try {
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun basicAuth(username: String?, token: String?): String? {
        if (username.isNullOrBlank() || token.isNullOrBlank()) return null
        val raw = "$username:$token".toByteArray(Charsets.UTF_8)
        return Base64.getEncoder().encodeToString(raw)
    }

    private val JSON_TOKEN = Regex(""""token"\s*:\s*"([^"]+)"""")
    private val JSON_ACCESS_TOKEN = Regex(""""access_token"\s*:\s*"([^"]+)"""")
    private val JSON_TAGS = Regex(""""tags"\s*:\s*\[([^\]]*)\]"""")
}
