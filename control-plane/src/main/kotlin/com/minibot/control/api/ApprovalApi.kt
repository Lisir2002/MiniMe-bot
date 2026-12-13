package com.minibot.control.api

import com.minibot.control.pairing.PairingService
import com.minibot.control.tool.ApprovalException
import com.minibot.control.tool.ApprovalService
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class ApprovalDecisionRequest(
    val decision: String,
    val reason: String? = null,
    /**
     * 放行后要记住的范围：`once`（默认，等价于不记）、`workspace`、`global`。
     * 老客户端只发 `decision`，按 `once` 处理，行为与之前完全一致。
     */
    val remember: String? = null,
)

/** 审批结果：附带本次真正写入的规则，客户端可以直接显示「已记住 Bash(git pull)」。 */
@Serializable
data class ApprovalDecisionResponse(
    val approval: com.minibot.control.tool.ApprovalRecord,
    val alreadyDecided: Boolean,
    val remembered: List<String> = emptyList(),
)

fun Route.approvalRoutes(
    pairingService: PairingService,
    approvals: ApprovalService,
    permissions: com.minibot.control.permission.CloudPermissionService? = null,
) {
    get("/approvals") {
        if (!call.requireApprovalDevice(pairingService)) return@get
        val status = call.request.queryParameters["status"]?.trim()?.lowercase()
        if (status != null && status != "pending") {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse("invalid_status", "Only status=pending is supported"),
            )
            return@get
        }
        call.respond(approvals.listPending())
    }

    post("/turns/{turnId}/approvals/{approvalId}") {
        if (!call.requireApprovalDevice(pairingService)) return@post
        val turnId = call.parameters["turnId"]?.takeIf { it.isNotBlank() }
        val approvalId = call.parameters["approvalId"]?.takeIf { it.isNotBlank() }
        if (turnId == null || approvalId == null) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse("invalid_request", "turnId and approvalId are required"),
            )
            return@post
        }
        val request = call.receive<ApprovalDecisionRequest>()
        try {
            val result = approvals.decide(turnId, approvalId, request.decision)
            val scope = request.remember?.trim()?.lowercase()?.let {
                when (it) {
                    "workspace" -> com.minibot.control.permission.RuleScope.WORKSPACE
                    "global" -> com.minibot.control.permission.RuleScope.GLOBAL
                    else -> null
                }
            }
            // 只有真正「本次通过」且用户选了记住范围时才落规则；重复点击（alreadyDecided）不再写。
            val remembered = if (
                scope != null && permissions != null &&
                !result.alreadyDecided && result.approval.status == com.minibot.control.tool.ApprovalStatus.APPROVED
            ) {
                permissions.rememberForApproval(result.approval, scope).map { it.compact }
            } else {
                emptyList()
            }
            call.respond(ApprovalDecisionResponse(result.approval, result.alreadyDecided, remembered))
        } catch (error: ApprovalException) {
            call.respond(
                HttpStatusCode.fromValue(error.status),
                ErrorResponse(error.code, error.message ?: "Approval error"),
            )
        }
    }
}

private suspend fun ApplicationCall.requireApprovalDevice(pairingService: PairingService): Boolean {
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
