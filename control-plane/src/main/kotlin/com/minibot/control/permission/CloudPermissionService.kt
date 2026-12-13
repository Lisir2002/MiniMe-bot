package com.minibot.control.permission

import com.minibot.control.session.EventStore
import com.minibot.control.session.SessionStore
import com.minibot.control.tool.ApprovalRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * 授权规则的应用层：把审批结果落成规则、列出规则、撤销规则。
 *
 * 规则本身由 [PermissionRuleStore] 落盘、由 [ToolPermissionEvaluator] 判定；
 * 这里只负责「从哪条审批来、写到哪个作用域、写完后怎么告诉用户」。
 */
class CloudPermissionService(
    private val store: PermissionRuleStore,
    private val evaluator: ToolPermissionEvaluator,
    private val sessions: SessionStore,
    private val events: EventStore,
) {
    private val logger = LoggerFactory.getLogger(CloudPermissionService::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 审批通过时按用户选择记忆规则。
     *
     * @param scope 目标作用域；调用方已在 `once` 之外做过合法性判断。
     * @return 真正新写入的规则（已存在的不重复写，返回空）。
     */
    fun rememberForApproval(approval: ApprovalRecord, scope: RuleScope): List<CloudRule> {
        val payload = runCatching { json.parseToJsonElement(approval.requestJson).jsonObject }.getOrNull()
            ?: return emptyList()
        val tool = payload["ruleTool"]?.jsonPrimitive?.contentOrNull
            ?: payload["tool"]?.jsonPrimitive?.contentOrNull
            ?: return emptyList()
        val patterns = payload["rememberablePatterns"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (patterns.isEmpty()) {
            // 高危或不可静态判定的调用没有可记忆前缀：如实告诉用户这次没记住，而不是静默写入过宽的规则。
            logger.info("审批无可记忆前缀，跳过记忆: approval={} tool={}", approval.id, tool)
            return emptyList()
        }
        val session = sessions.findSession(approval.sessionId)
        if (session == null) {
            logger.warn("审批所属会话不存在，跳过记忆: approval={} session={}", approval.id, approval.sessionId)
            return emptyList()
        }
        val rules = evaluator.rememberableRules(tool, patterns)
        val added = store.remember(session.profileId, session.workspaceId, scope, rules)
        if (added.isNotEmpty()) {
            events.append(
                sessionId = approval.sessionId,
                turnId = approval.turnId,
                messageId = null,
                type = "approval.remembered",
                payloadJson = buildJsonObject {
                    put("approvalId", approval.id)
                    put("tool", tool)
                    put("scope", scope.name)
                    put(
                        "rules",
                        buildJsonArray { added.forEach { add(JsonPrimitive(it.compact)) } },
                    )
                }.toString(),
            )
            logger.info(
                "已记忆工具授权: approval={} scope={} rules={}",
                approval.id, scope, added.joinToString(",") { it.compact },
            )
        }
        return added
    }

    fun list(profileId: String, workspaceId: String?): List<ScopedRule> = store.loadAll(profileId, workspaceId)

    fun revoke(profileId: String, workspaceId: String?, scope: RuleScope, compact: String): Boolean =
        store.revoke(profileId, workspaceId, scope, compact)

    /** 把一条工作区规则提升为全局：先写全局再删工作区，写失败时不会丢规则。 */
    fun promote(profileId: String, workspaceId: String, compact: String): Boolean {
        val rule = store.loadAll(profileId, workspaceId)
            .firstOrNull { it.scope == RuleScope.WORKSPACE && it.rule.compact == compact }
            ?.rule
            ?: return false
        val added = store.remember(profileId, workspaceId, RuleScope.GLOBAL, listOf(rule))
        if (added.isEmpty()) return false
        store.revoke(profileId, workspaceId, RuleScope.WORKSPACE, compact)
        return true
    }
}
