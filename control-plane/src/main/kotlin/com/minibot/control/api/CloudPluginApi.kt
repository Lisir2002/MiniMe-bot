package com.minibot.control.api

import com.minibot.control.pairing.PairingService
import com.minibot.control.plugin.CloudPluginService
import com.minibot.control.plugin.CloudPluginSummary
import com.minibot.control.plugin.PluginProcessException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

@Serializable
data class CloudPluginToolDto(
    val id: String,
    val name: String,
    val title: String,
    val description: String,
)

@Serializable
data class CloudPluginDto(
    val pluginId: String,
    val name: String,
    val description: String,
    val version: String,
    val publisher: String,
    val license: String,
    val enabled: Boolean,
    val source: String,
    val installedAt: String,
    val toolCount: Int,
    val tools: List<CloudPluginToolDto> = emptyList(),
    val localOnly: List<String> = emptyList(),
    val running: Boolean,
    val lastError: String? = null,
)

/** 安装请求二选一：直接传包体（App 从本地选文件），或传一个 zip 地址（分享链接、内部仓库）。 */
@Serializable
data class CloudPluginInstallBody(
    val zipBase64: String? = null,
    val url: String? = null,
)

@Serializable
data class CloudPluginEnabledBody(val enabled: Boolean)

@Serializable
data class CloudPluginLogDto(val log: String)

private fun CloudPluginSummary.toDto() = CloudPluginDto(
    pluginId = pluginId,
    name = name,
    description = description,
    version = version,
    publisher = publisher,
    license = license,
    enabled = enabled,
    source = source,
    installedAt = installedAt,
    toolCount = toolCount,
    tools = tools.map { CloudPluginToolDto(it.id, it.name, it.title, it.description) },
    localOnly = localOnly,
    running = running,
    lastError = lastError,
)

/**
 * 云端插件设置页 API。
 *
 * 插件按 profile 隔离：同一台服务器上不同用户的插件互不可见，安装的文件也只落在自己的卷里。
 */
fun Route.cloudPluginRoutes(
    pairingService: PairingService,
    plugins: CloudPluginService,
) {
    route("/containers/{id}/plugins") {
        get {
            if (!call.requirePluginDevice(pairingService)) return@get
            val profileId = call.pluginProfileId() ?: return@get
            call.respond(plugins.list(profileId).map { it.toDto() })
        }

        post {
            if (!call.requirePluginDevice(pairingService)) return@post
            val profileId = call.pluginProfileId() ?: return@post
            val body = call.receive<CloudPluginInstallBody>()
            val bytes = try {
                when {
                    !body.zipBase64.isNullOrBlank() -> Base64.getDecoder().decode(body.zipBase64)
                    !body.url.isNullOrBlank() -> downloadPackage(body.url)
                    else -> throw PluginProcessException("invalid_request", "需要提供 zipBase64 或 url")
                }
            } catch (error: IllegalArgumentException) {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    ErrorResponse("invalid_package", "包内容不是合法的 base64"),
                )
            } catch (error: PluginProcessException) {
                return@post call.respondPluginError(error)
            }
            try {
                val source = if (!body.url.isNullOrBlank()) "url" else "upload"
                val installed = plugins.install(profileId, bytes, source)
                call.respond(HttpStatusCode.Created, installed.toDto())
            } catch (error: PluginProcessException) {
                call.respondPluginError(error)
            } catch (error: Exception) {
                call.respond(HttpStatusCode.InternalServerError, ErrorResponse("plugin_error", "安装插件失败"))
            }
        }

        post("/{pluginId}/enabled") {
            if (!call.requirePluginDevice(pairingService)) return@post
            val profileId = call.pluginProfileId() ?: return@post
            val pluginId = call.parameters["pluginId"].orEmpty()
            val body = call.receive<CloudPluginEnabledBody>()
            try {
                plugins.setEnabled(profileId, pluginId, body.enabled)
                call.respond(HttpStatusCode.NoContent)
            } catch (error: PluginProcessException) {
                call.respondPluginError(error)
            }
        }

        post("/{pluginId}/delete") {
            if (!call.requirePluginDevice(pairingService)) return@post
            val profileId = call.pluginProfileId() ?: return@post
            val pluginId = call.parameters["pluginId"].orEmpty()
            plugins.uninstall(profileId, pluginId)
            call.respond(HttpStatusCode.NoContent)
        }

        get("/{pluginId}/log") {
            if (!call.requirePluginDevice(pairingService)) return@get
            val profileId = call.pluginProfileId() ?: return@get
            val pluginId = call.parameters["pluginId"].orEmpty()
            call.respond(CloudPluginLogDto(plugins.logTail(profileId, pluginId)))
        }
    }
}

private val packageClient: HttpClient by lazy {
    HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()
}

/** 从 URL 拉插件包：限制体积与协议，避免把控制面当成任意地址的下载器。 */
private fun downloadPackage(url: String): ByteArray {
    if (!url.startsWith("https://") && !url.startsWith("http://")) {
        throw PluginProcessException("invalid_request", "只支持 http/https 的插件包地址")
    }
    val request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(60))
        .GET()
        .build()
    val response = packageClient.send(request, HttpResponse.BodyHandlers.ofByteArray())
    if (response.statusCode() !in 200..299) {
        throw PluginProcessException("download_failed", "下载插件包失败：HTTP ${response.statusCode()}")
    }
    val body = response.body() ?: ByteArray(0)
    if (body.size > MAX_REMOTE_PACKAGE_BYTES) {
        throw PluginProcessException("package_too_large", "插件包超过 ${MAX_REMOTE_PACKAGE_BYTES / 1024 / 1024}MB 上限")
    }
    return body
}

private const val MAX_REMOTE_PACKAGE_BYTES = 32 * 1024 * 1024

private suspend fun ApplicationCall.respondPluginError(error: PluginProcessException) {
    val status = when (error.code) {
        "plugin_not_found" -> HttpStatusCode.NotFound
        "invalid_request", "invalid_package", "package_too_large", "download_failed" -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.UnprocessableEntity
    }
    respond(status, ErrorResponse(error.code, error.message))
}

private suspend fun ApplicationCall.requirePluginDevice(pairingService: PairingService): Boolean {
    val token = request.headers[HttpHeaders.Authorization]
        ?.removePrefix("Bearer ")
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    if (token == null || pairingService.authenticate(token) == null) {
        respond(HttpStatusCode.Unauthorized, ErrorResponse("unauthorized", "A valid device token is required"))
        return false
    }
    return true
}

private suspend fun ApplicationCall.pluginProfileId(): String? {
    val id = parameters["id"]
    if (id.isNullOrBlank()) {
        respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_request", "Container id is required"))
        return null
    }
    return id
}