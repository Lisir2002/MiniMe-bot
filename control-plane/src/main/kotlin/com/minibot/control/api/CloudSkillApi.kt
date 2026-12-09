package com.minibot.control.api

import com.minibot.control.pairing.PairingService
import com.minibot.control.tool.CloudSkill
import com.minibot.control.tool.CloudSkillException
import com.minibot.control.tool.CloudSkillSave
import com.minibot.control.tool.CloudSkillService
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.Serializable

@Serializable
data class CloudSkillDto(
    val name: String,
    val description: String,
    val scope: String,
    val disabled: Boolean,
    val instructions: String,
    val requiredTools: List<String> = emptyList(),
)

@Serializable
data class CloudSkillSaveBody(
    val name: String,
    val description: String = "",
    val instructions: String,
    val scope: String = "global",
    val requiredTools: List<String> = emptyList(),
    val originalName: String? = null,
)

@Serializable
data class CloudSkillDeleteBody(
    val name: String,
    val scope: String = "global",
)

@Serializable
data class CloudSkillDisabledBody(
    val name: String,
    val scope: String = "global",
    val disabled: Boolean,
)

private fun CloudSkill.toDto() = CloudSkillDto(
    name = name,
    description = description,
    scope = scope,
    disabled = disabled,
    instructions = instructions,
    requiredTools = requiredTools,
)

/**
 * 云端技能设置页 API：按 profile + 工作区定位当前容器里的技能。
 * 全局技能从 profile 卷读写，项目技能从工作区卷读写；容器里的全局目录仍保持只读挂载。
 */
fun Route.cloudSkillRoutes(
    pairingService: PairingService,
    skills: CloudSkillService,
) {
    route("/containers/{id}/skills") {
        get {
            if (!call.requireDevice(pairingService)) return@get
            val profileId = call.profileId() ?: return@get
            val workspaceId = call.request.queryParameters["workspaceId"]
            try {
                call.respond(skills.list(profileId, workspaceId).map { it.toDto() })
            } catch (error: CloudSkillException) {
                call.respondCloudSkillError(error)
            } catch (error: Exception) {
                call.respond(HttpStatusCode.InternalServerError, ErrorResponse("skill_error", "读取技能失败"))
            }
        }

        post {
            if (!call.requireDevice(pairingService)) return@post
            val profileId = call.profileId() ?: return@post
            val body = call.receive<CloudSkillSaveBody>()
            try {
                val saved = skills.save(
                    profileId = profileId,
                    workspaceId = call.request.queryParameters["workspaceId"],
                    request = CloudSkillSave(
                        name = body.name,
                        description = body.description,
                        instructions = body.instructions,
                        requiredTools = body.requiredTools,
                        scope = body.scope,
                        originalName = body.originalName,
                    ),
                )
                call.respond(HttpStatusCode.Created, saved.toDto())
            } catch (error: CloudSkillException) {
                call.respondCloudSkillError(error)
            }
        }

        post("/delete") {
            if (!call.requireDevice(pairingService)) return@post
            val profileId = call.profileId() ?: return@post
            val body = call.receive<CloudSkillDeleteBody>()
            val deleted = skills.delete(
                profileId = profileId,
                workspaceId = call.request.queryParameters["workspaceId"],
                name = body.name,
                scopeValue = body.scope,
            )
            if (deleted) call.respond(HttpStatusCode.NoContent)
            else call.respond(HttpStatusCode.NotFound, ErrorResponse("skill_not_found", "技能不存在"))
        }

        post("/disabled") {
            if (!call.requireDevice(pairingService)) return@post
            val profileId = call.profileId() ?: return@post
            val body = call.receive<CloudSkillDisabledBody>()
            try {
                skills.setDisabled(
                    profileId = profileId,
                    workspaceId = call.request.queryParameters["workspaceId"],
                    name = body.name,
                    scopeValue = body.scope,
                    disabled = body.disabled,
                )
                call.respond(HttpStatusCode.NoContent)
            } catch (error: CloudSkillException) {
                call.respondCloudSkillError(error)
            }
        }
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.respondCloudSkillError(error: CloudSkillException) {
    respond(
        HttpStatusCode.fromValue(error.error.status),
        ErrorResponse(error.error.code, error.error.message),
    )
}

private suspend fun ApplicationCall.requireDevice(pairingService: PairingService): Boolean {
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

private suspend fun ApplicationCall.profileId(): String? {
    val id = parameters["id"]
    if (id.isNullOrBlank()) {
        respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_request", "Container id is required"))
        return null
    }
    return id
}
