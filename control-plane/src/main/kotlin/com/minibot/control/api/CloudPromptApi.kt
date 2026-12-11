package com.minibot.control.api

import com.minibot.control.pairing.PairingService
import com.minibot.control.session.CloudPromptStore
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

@Serializable
data class CloudPromptSaveBody(
    val number: Int,
    val title: String,
    val content: String,
    val scope: String = "global",
    /** 编辑时改了编号，用原编号把旧覆盖清掉，否则会同时留下两份。 */
    val previousNumber: Int? = null,
)

@Serializable
data class CloudPromptDeleteBody(
    val number: Int,
    val scope: String = "auto",
)

@Serializable
data class CloudPromptBuiltinBody(
    val disabled: Boolean,
)

/**
 * 云端提示词设置页 API：按 profile + 工作区读写 `prompts.custom`。
 *
 * 与技能页同一套定位方式（容器 id + workspaceId），因为项目级提示词覆盖也落在工作区卷上，
 * 全局层落在 profile 卷上，必须由控制面写宿主卷才能被容器读到。
 */
fun Route.cloudPromptRoutes(
    pairingService: PairingService,
    prompts: CloudPromptStore,
) {
    route("/containers/{id}/prompts") {
        get {
            if (!call.requirePromptDevice(pairingService)) return@get
            val profileId = call.promptProfileId() ?: return@get
            val workspaceId = call.request.queryParameters["workspaceId"]
            try {
                call.respond(prompts.list(profileId, workspaceId))
            } catch (error: Exception) {
                call.respond(HttpStatusCode.InternalServerError, ErrorResponse("prompt_error", "读取提示词失败"))
            }
        }

        post {
            if (!call.requirePromptDevice(pairingService)) return@post
            val profileId = call.promptProfileId() ?: return@post
            val workspaceId = call.request.queryParameters["workspaceId"]
            val body = call.receive<CloudPromptSaveBody>()
            if (body.number !in 0..99) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_number", "编号必须在 0-99 之间"))
                return@post
            }
            try {
                val saved = prompts.save(
                    profileId = profileId,
                    workspaceId = workspaceId,
                    number = body.number,
                    title = body.title,
                    content = body.content,
                    scopeValue = body.scope,
                    previousNumber = body.previousNumber,
                )
                call.respond(HttpStatusCode.Created, saved)
            } catch (error: Exception) {
                call.respond(HttpStatusCode.InternalServerError, ErrorResponse("prompt_error", "保存提示词失败"))
            }
        }

        post("/delete") {
            if (!call.requirePromptDevice(pairingService)) return@post
            val profileId = call.promptProfileId() ?: return@post
            val workspaceId = call.request.queryParameters["workspaceId"]
            val body = call.receive<CloudPromptDeleteBody>()
            val deleted = prompts.delete(profileId, workspaceId, body.number, body.scope)
            if (deleted) call.respond(HttpStatusCode.NoContent)
            else call.respond(HttpStatusCode.NotFound, ErrorResponse("prompt_not_found", "该编号没有可删除的覆盖"))
        }

        post("/builtin") {
            if (!call.requirePromptDevice(pairingService)) return@post
            val profileId = call.promptProfileId() ?: return@post
            val body = call.receive<CloudPromptBuiltinBody>()
            try {
                prompts.setBuiltinDisabled(profileId, body.disabled)
                call.respond(HttpStatusCode.NoContent)
            } catch (error: Exception) {
                call.respond(HttpStatusCode.InternalServerError, ErrorResponse("prompt_error", "切换开关失败"))
            }
        }
    }
}

private suspend fun ApplicationCall.requirePromptDevice(pairingService: PairingService): Boolean {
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

private suspend fun ApplicationCall.promptProfileId(): String? {
    val id = parameters["id"]
    if (id.isNullOrBlank()) {
        respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_request", "Container id is required"))
        return null
    }
    return id
}
