package com.minibot.control.api

import com.minibot.control.pairing.PairingService
import com.minibot.control.permission.CloudPermissionService
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

/** 一条规则的对外形态：`compact` 就是 `permissions.json` 里的写法。 */
@Serializable
data class PermissionRuleView(
    val scope: String,
    val compact: String,
    val tool: String,
    val pattern: String,
    val decision: String,
)

@Serializable
data class PermissionRuleList(
    val profileId: String,
    val workspaceId: String? = null,
    val rules: List<PermissionRuleView> = emptyList(),
)

@Serializable
data class PromoteRuleRequest(
    val profileId: String,
    val workspaceId: String,
    val rule: String,
)

/** 云端授权规则的查看与撤销：与本地设置页「工具授权」对齐，缺少这个入口就只能靠改文件。 */
fun Route.permissionRoutes(
    pairingService: PairingService,
    permissions: CloudPermissionService,
) {
    route("/permissions") {
        get {
            if (!call.requirePermissionDevice(pairingService)) return@get
            val profileId = call.request.queryParameters["profileId"]?.takeIf { it.isNotBlank() }
            if (profileId == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_profile", "profileId is required"))
                return@get
            }
            val workspaceId = call.request.queryParameters["workspaceId"]?.takeIf { it.isNotBlank() }
            val rules = permissions.list(profileId, workspaceId).map {
                PermissionRuleView(
                    scope = it.scope.name,
                    compact = it.rule.compact,
                    tool = it.rule.tool,
                    pattern = it.rule.pattern,
                    decision = it.rule.decision.name,
                )
            }
            call.respond(PermissionRuleList(profileId, workspaceId, rules))
        }

        delete {
            if (!call.requirePermissionDevice(pairingService)) return@delete
            val profileId = call.request.queryParameters["profileId"]?.takeIf { it.isNotBlank() }
            val compact = call.request.queryParameters["rule"]?.takeIf { it.isNotBlank() }
            val scope = call.request.queryParameters["scope"]?.trim()?.uppercase()?.let {
                runCatching { com.minibot.control.permission.RuleScope.valueOf(it) }.getOrNull()
            }
            if (profileId == null || compact == null || scope == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ErrorResponse("invalid_request", "profileId, scope and rule are required"),
                )
                return@delete
            }
            val workspaceId = call.request.queryParameters["workspaceId"]?.takeIf { it.isNotBlank() }
            val removed = permissions.revoke(profileId, workspaceId, scope, compact)
            if (!removed) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("rule_not_found", "Rule not found"))
                return@delete
            }
            call.respond(HttpStatusCode.NoContent)
        }

        post("/promote") {
            if (!call.requirePermissionDevice(pairingService)) return@post
            val request = call.receive<PromoteRuleRequest>()
            val promoted = permissions.promote(request.profileId, request.workspaceId, request.rule)
            if (!promoted) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("rule_not_found", "Workspace rule not found"))
                return@post
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

private suspend fun ApplicationCall.requirePermissionDevice(pairingService: PairingService): Boolean {
    val token = request.headers[HttpHeaders.Authorization]
        ?.removePrefix("Bearer ")
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    if (token == null || pairingService.authenticate(token) == null) {
        respond(
            HttpStatusCode.Unauthorized,
            ErrorResponse("unauthorized", "A valid device token is required"),
        )
        return false
    }
    return true
}
