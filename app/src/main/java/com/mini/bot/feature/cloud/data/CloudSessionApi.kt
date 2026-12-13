package com.mini.bot.feature.cloud.data

import android.content.Context
import com.mini.bot.feature.settings.data.local.CloudDeployStore
import com.mini.bot.feature.settings.domain.model.AIProviderConfig
import com.mini.bot.feature.settings.domain.model.ProviderType
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink

@Serializable
data class CloudContainer(
    val profile: CloudContainerProfile,
    val instance: CloudContainerInstance,
)

@Serializable
data class CloudContainerProfile(
    val id: String,
    val name: String = "",
    val imageRef: String = "",
    /** 非空表示容器已归档：记录与卷还在保留期内，可以恢复。 */
    val archivedAt: String? = null,
)

@Serializable
data class CloudContainerInstance(
    val id: String = "",
    val profileId: String = "",
    val containerId: String? = null,
    val phase: String = "",
    /** 暂停原因；idle 表示长时间未使用被自动暂停。 */
    val pauseReason: String? = null,
)

@Serializable
data class CloudSkillEntry(
    val name: String,
    val description: String = "",
    val scope: String = "global",
    val disabled: Boolean = false,
    val instructions: String = "",
    val requiredTools: List<String> = emptyList(),
)

/** 云端设置页的一条提示词片段；scope 为 project / global / builtin。 */
@Serializable
data class CloudPromptEntry(
    val number: Int,
    val title: String = "",
    val scope: String = "builtin",
    val content: String = "",
    val description: String = "",
    val editable: Boolean = false,
)

@Serializable
data class CloudPromptList(
    val fragments: List<CloudPromptEntry> = emptyList(),
    val builtinDisabled: Boolean = false,
    val workspaceId: String? = null,
)

/** 云端一条已保存的授权规则；compact 与工作区 permissions.json 里的写法完全一致。 */
@Serializable
data class CloudPermissionRule(
    val scope: String,
    val compact: String,
    val tool: String,
    val pattern: String,
    val decision: String,
)

@Serializable
data class CloudPermissionRuleList(
    val profileId: String = "",
    val workspaceId: String? = null,
    val rules: List<CloudPermissionRule> = emptyList(),
)

@Serializable
private data class CloudPromotePermissionBody(
    val profileId: String,
    val workspaceId: String,
    val rule: String,
)

@Serializable
private data class CloudPromptSaveBody(
    val number: Int,
    val title: String,
    val content: String,
    val scope: String,
    val previousNumber: Int? = null,
)

@Serializable
private data class CloudPromptDeleteBody(
    val number: Int,
    val scope: String = "auto",
)

@Serializable
private data class CloudPromptBuiltinBody(
    val disabled: Boolean,
)

@Serializable
private data class CloudSkillSaveBody(
    val name: String,
    val description: String = "",
    val instructions: String,
    val scope: String,
    val requiredTools: List<String> = emptyList(),
    val originalName: String? = null,
)

@Serializable
private data class CloudSkillDeleteBody(val name: String, val scope: String)
@Serializable
private data class CloudSkillDisabledBody(val name: String, val scope: String, val disabled: Boolean)

@Serializable
data class CloudWorkspace(
    val id: String,
    val profileId: String = "",
    val name: String = "",
    val rootPath: String = "",
    val isDefault: Boolean = false,
    val createdAt: String = "",
    /** 是否允许从外网访问该工作区里启动的服务。 */
    val publishEnabled: Boolean = false,
    /** 用户在容器内监听的端口。 */
    val publishedContainerPort: Int? = null,
    /** 控制面分配的对外端口；只要不归档工作区就保持不变。 */
    val publishedHostPort: Int? = null,
    /** 已发布时的外网地址，由服务端拼好下发。 */
    val publicUrl: String? = null,
)

/** 发布接口的返回：工作区最新状态 + 可直接打开的地址。 */
@Serializable
data class CloudWorkspacePublish(
    val workspace: CloudWorkspace,
    val url: String? = null,
)

/** 当前云会话的排队状态：位次、队尾长度、全服务器在跑数量。 */
data class CloudQueueInfo(
    val position: Int,
    val total: Int,
    val activeTurns: Int,
)

@Serializable
data class CloudSessionSummary(
    val id: String,
    val profileId: String = "",
    val workspaceId: String? = null,
    val workspacePath: String? = null,
    val title: String = "",
    val lastSeq: Long = 0,
    val createdAt: String = "",
    val updatedAt: String = "",
    /** 会话当前绑定的模型；列表接口不返回时为 null，进入会话后由本地记录补齐。 */
    val model: String? = null,
    /** 列表页状态：QUEUED / WAITING_RUNTIME / RUNNING / WAITING_APPROVAL，空闲为 null。 */
    val activeTurnStatus: String? = null,
    /** 是否有等待用户决定的审批。 */
    val pendingApproval: Boolean = false,
    /** 最靠前的排队轮次在整台服务器队列中的位次（从 1 开始）；没有排队时为 null。 */
    val queuePosition: Int? = null,
    /** 全队列等待中的轮次总数。 */
    val queueTotal: Int = 0,
    /** 全服务器正在执行的轮次数，用来说明「前面有几个在跑」。 */
    val activeTurns: Int = 0,
    /** 是否置顶；置顶会话排在列表最前。 */
    val pinned: Boolean = false,
    /** 子代理会话的父会话；顶层会话为 null。 */
    val parentSessionId: String? = null,
    /** 会话树根。 */
    val rootSessionId: String? = null,
    /** 0=主会话，1=子代理。 */
    val subagentDepth: Int = 0,
    /** 子代理定义名。 */
    val subagentType: String? = null,
    /** running / completed / failed / stopped。 */
    val subagentState: String? = null,
) {
    /** 列表分组与本地会话复用同一套行组件，需要这一层转成 [ChatSession]。 */
    fun toChatSession(updatedAtMillis: Long): com.mini.bot.feature.agent.domain.model.ChatSession =
        com.mini.bot.feature.agent.domain.model.ChatSession(
            id = id,
            title = title.ifBlank { "云端会话" },
            createdAt = updatedAtMillis,
            updatedAt = updatedAtMillis,
        )
}


@Serializable
data class CloudBrowserRequest(
    val id: String,
    val sessionId: String = "",
    val turnId: String = "",
    val profileId: String = "",
    val workspaceId: String? = null,
    val workspacePath: String? = null,
    val action: String = "",
    val argumentsJson: String = "",
    val status: String = "PENDING",
    val resultJson: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val expiresAt: String = "",
    val createdAt: String = "",
)

@Serializable
data class CloudBrowserResult(
    val status: String,
    val data: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

@Serializable
data class CloudSnapshot(
    val session: CloudSessionSummary,
    val messages: List<CloudMessage> = emptyList(),
    val lastSeq: Long = 0,
    val pendingApprovals: List<String> = emptyList(),
    val modelBindingId: String? = null,
    /** 服务端解析出的当前模型名；旧服务端不返回时为空。 */
    val model: String? = null,
    val currentTurn: CloudTurnRef? = null,
    val queue: List<CloudTurnRef> = emptyList(),
    val todos: List<CloudTodoItem> = emptyList(),
    val pendingQuestion: CloudPendingQuestion? = null,
    val pendingPlanApproval: CloudPendingPlan? = null,
)

@Serializable
data class CloudPendingQuestion(
    val id: String = "",
    val sessionId: String = "",
    val questionsJson: String = "[]",
)

@Serializable
data class CloudPendingPlan(
    val id: String = "",
    val sessionId: String = "",
    val reason: String = "",
)

@Serializable
data class CloudQuestionAnswer(
    val question: String,
    val selected: List<String> = emptyList(),
    val customText: String? = null,
)

@Serializable
private data class CloudAnswerBody(val answers: List<CloudQuestionAnswer>)

@Serializable
private data class CloudPlanDecisionBody(val approve: Boolean)

@Serializable
data class CloudTodoItem(
    val id: String = "",
    val subject: String = "",
    val description: String = "",
    val status: String = "pending",
    val priority: Int = 0,
    val order: Int = 0,
)

/** 快照里只关心轮次的标识和状态，正文仍由事件流补齐。 */
@Serializable
data class CloudTurnRef(
    val id: String = "",
    val status: String = "",
)

@Serializable
data class CloudMessage(
    val id: String = "",
    val role: String = "",
    val content: String = "",
    val turnId: String? = null,
    /** 原始元数据 JSON：附件、工具调用、用量都从这里还原。 */
    val contentJson: String = "",
    val createdAt: String = "",
)

@Serializable
data class CloudEvent(
    val seq: Long = 0,
    val turnId: String? = null,
    val type: String = "",
    val payload: JsonObject? = null,
    /** 服务端落库时间（ISO-8601）；界面用它还原每条消息的真实时刻与轮次耗时。 */
    val createdAt: String? = null,
)

@Serializable
data class CloudFileEntry(
    val name: String,
    val isDirectory: Boolean = false,
    val size: Long = 0,
    val lastModified: Long = 0,
)

@Serializable
data class CloudFileListing(
    val path: String = "",
    val entries: List<CloudFileEntry> = emptyList(),
)

@Serializable
data class CloudFileContent(
    val path: String = "",
    val content: String = "",
    val truncated: Boolean = false,
)

@Serializable
data class CloudTurnCreated(
    val turnId: String,
    val seq: Long = 0,
    val status: String = "",
)

@Serializable
private data class CloudUpdateSessionBody(
    val title: String? = null,
    val pinned: Boolean? = null,
)

@Serializable
private data class CloudCreateSessionBody(
    val profileId: String,
    val title: String,
    val workspaceId: String? = null,
    val modelBindingId: String? = null,
)

@Serializable
private data class CloudCreateWorkspaceBody(
    val name: String,
)

@Serializable
private data class CloudRenameWorkspaceBody(
    val name: String,
)

@Serializable
private data class CloudPublishWorkspaceBody(
    val containerPort: Int,
)

@Serializable
private data class CloudWriteFileBody(
    val path: String,
    val content: String,
    val overwrite: Boolean = true,
)

@Serializable
private data class CloudCreateDirectoryBody(
    val path: String,
)

@Serializable
private data class CloudRenameEntryBody(
    val path: String,
    val newName: String,
)

@Serializable
private data class CloudCopyEntryBody(
    val path: String,
    val targetPath: String,
    val overwrite: Boolean = false,
)

/** 用户消息附件：`path` 是工作区内的相对路径，和会话工作区根拼成容器路径。 */
@Serializable
data class CloudMessageAttachment(
    val name: String,
    val path: String,
    val mimeType: String = "",
    val sizeBytes: Long = 0,
    val isImage: Boolean = false,
)

@Serializable
private data class CloudTurnAttachmentBody(
    val name: String,
    val path: String,
    val mimeType: String = "",
    val sizeBytes: Long = 0,
    val isImage: Boolean = false,
)

@Serializable
private data class CloudCreateTurnBody(
    val clientMessageId: String,
    val content: String,
    val attachments: List<CloudTurnAttachmentBody> = emptyList(),
)

@Serializable
data class CloudUploadResult(
    val path: String = "",
    val sizeBytes: Long = 0,
)

@Serializable
data class CloudShareLink(
    val url: String = "",
    val expiresAt: String = "",
)

@Serializable
private data class CloudApprovalDecisionBody(
    val decision: String,
    val reason: String? = null,
    /** once=只放行这次，workspace=记住到本工作区，global=记住到所有工作区；null 由服务端按 once 处理。 */
    val remember: String? = null,
)

@Serializable
private data class CloudCreateCredentialBody(
    val provider: String,
    val baseUrl: String,
    val secret: String,
    val displayName: String? = null,
)

@Serializable
private data class CloudCreateDefinitionBody(
    val provider: String,
    val model: String,
    val displayName: String,
    val contextWindow: Int = 32_768,
)

@Serializable
private data class CloudSetModelBindingBody(
    val modelBindingId: String,
)

@Serializable
private data class ShareFileBody(
    val path: String,
)

@Serializable
private data class CloudCreateBindingBody(
    val profileId: String,
    val modelDefinitionId: String,
    val credentialId: String,
)

@Serializable
data class CloudCredential(
    val id: String,
    val provider: String = "",
    val baseUrl: String = "",
    val status: String = "",
)

@Serializable
data class CloudModelDefinition(
    val id: String,
    val provider: String = "",
    val model: String = "",
)

@Serializable
data class CloudModelBinding(
    val id: String,
    val profileId: String = "",
    val modelDefinitionId: String = "",
    val credentialId: String = "",
    val status: String = "",
)

@Serializable
private data class CloudApiError(
    val code: String = "",
    val message: String = "",
)

class CloudSessionException(
    val code: String,
    override val message: String,
) : Exception(message)

/**
 * 云容器与会话的最小客户端。
 *
 * 连接参数取自部署向导写入的同一份本地状态（地址明文、设备令牌加密），
 * 因此配对一次后所有云端操作共用同一个身份。会话事件走 SSE，断线后按 seq 续读。
 */
class CloudSessionApi(context: Context) {
    private val store = CloudDeployStore(context)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val isConfigured: Boolean
        get() = store.loadEndpoint().isNotBlank() && !store.loadDeviceToken().isNullOrBlank()

    val serverUrl: String
        get() = store.loadEndpoint()

    suspend fun listContainers(): List<CloudContainer> =
        getJson("/api/v1/containers").let { body ->
            json.decodeFromString(ListSerializer(CloudContainer.serializer()), body)
        }

    /** 暂停：停止运行但保留容器与卷，下次使用时自动拉起。 */
    suspend fun stopContainer(profileId: String): CloudContainer =
        json.decodeFromString(
            CloudContainer.serializer(),
            postJson("/api/v1/containers/$profileId/stop", "{}"),
        )

    /** 归档：删除容器、保留记录与卷，保留期内可恢复。 */
    suspend fun archiveContainer(profileId: String): CloudContainer =
        json.decodeFromString(
            CloudContainer.serializer(),
            execute(
                authorizedRequest("/api/v1/containers/$profileId/archive?confirm=true", "application/json")
                    .delete()
                    .build(),
            ),
        )

    suspend fun restoreContainer(profileId: String): CloudContainer =
        json.decodeFromString(
            CloudContainer.serializer(),
            postJson("/api/v1/containers/$profileId/restore", "{}"),
        )

    /** 销毁：不可撤销，服务端要求带上手动输入的容器名。 */
    suspend fun purgeContainer(profileId: String, confirmName: String): CloudContainer {
        val encoded = java.net.URLEncoder.encode(confirmName, Charsets.UTF_8.name())
        return json.decodeFromString(
            CloudContainer.serializer(),
            execute(
                authorizedRequest("/api/v1/containers/$profileId?confirmName=$encoded", "application/json")
                    .delete()
                    .build(),
            ),
        )
    }

    suspend fun listWorkspaces(profileId: String): List<CloudWorkspace> =
        json.decodeFromString(
            ListSerializer(CloudWorkspace.serializer()),
            getJson("/api/v1/containers/$profileId/workspaces"),
        )

    /** 当前容器/工作区的技能；全局技能在 profile，项目技能在工作区。 */
    suspend fun listSkills(profileId: String, workspaceId: String?): List<CloudSkillEntry> {
        val query = workspaceId?.takeIf { it.isNotBlank() }?.let {
            "?workspaceId=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name())
        }.orEmpty()
        return json.decodeFromString(
            ListSerializer(CloudSkillEntry.serializer()),
            getJson("/api/v1/containers/$profileId/skills$query"),
        )
    }

    suspend fun saveSkill(
        profileId: String,
        workspaceId: String?,
        name: String,
        description: String,
        instructions: String,
        scope: String,
        requiredTools: List<String> = emptyList(),
        originalName: String? = null,
    ): CloudSkillEntry {
        val query = workspaceId?.takeIf { it.isNotBlank() }?.let {
            "?workspaceId=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name())
        }.orEmpty()
        val body = json.encodeToString(
            CloudSkillSaveBody.serializer(),
            CloudSkillSaveBody(name, description, instructions, scope, requiredTools, originalName),
        )
        return json.decodeFromString(
            CloudSkillEntry.serializer(),
            postJson("/api/v1/containers/$profileId/skills$query", body),
        )
    }

    suspend fun deleteSkill(profileId: String, workspaceId: String?, name: String, scope: String) {
        val query = workspaceId?.takeIf { it.isNotBlank() }?.let {
            "?workspaceId=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name())
        }.orEmpty()
        val body = json.encodeToString(CloudSkillDeleteBody.serializer(), CloudSkillDeleteBody(name, scope))
        postJson("/api/v1/containers/$profileId/skills/delete$query", body)
    }

    suspend fun setSkillDisabled(profileId: String, workspaceId: String?, name: String, scope: String, disabled: Boolean) {
        val query = workspaceId?.takeIf { it.isNotBlank() }?.let {
            "?workspaceId=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name())
        }.orEmpty()
        val body = json.encodeToString(CloudSkillDisabledBody.serializer(), CloudSkillDisabledBody(name, scope, disabled))
        postJson("/api/v1/containers/$profileId/skills/disabled$query", body)
    }

    /** 云端已保存的授权规则；设置页「工具授权」直接展示这份列表。 */
    suspend fun listPermissions(profileId: String, workspaceId: String?): CloudPermissionRuleList {
        val encodedProfile = java.net.URLEncoder.encode(profileId, Charsets.UTF_8.name())
        val workspacePart = workspaceId?.takeIf { it.isNotBlank() }?.let {
            "&workspaceId=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name())
        }.orEmpty()
        return json.decodeFromString(
            CloudPermissionRuleList.serializer(),
            getJson("/api/v1/permissions?profileId=$encodedProfile$workspacePart"),
        )
    }

    suspend fun deletePermission(
        profileId: String,
        workspaceId: String?,
        scope: String,
        compact: String,
    ) {
        val encodedProfile = java.net.URLEncoder.encode(profileId, Charsets.UTF_8.name())
        val encodedRule = java.net.URLEncoder.encode(compact, Charsets.UTF_8.name())
        val workspacePart = workspaceId?.takeIf { it.isNotBlank() }?.let {
            "&workspaceId=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name())
        }.orEmpty()
        execute(
            authorizedRequest(
                "/api/v1/permissions?profileId=$encodedProfile&scope=$scope&rule=$encodedRule$workspacePart",
                "application/json",
            ).delete().build(),
        )
    }

    /** 把一条工作区规则提升为全局：服务端先写全局再删工作区，中途失败不会丢规则。 */
    suspend fun promotePermission(profileId: String, workspaceId: String, compact: String) {
        postJson(
            "/api/v1/permissions/promote",
            json.encodeToString(
                CloudPromotePermissionBody.serializer(),
                CloudPromotePermissionBody(profileId, workspaceId, compact),
            ),
        )
    }

    /** 云端提示词片段；项目层按工作区隔离，全局层共用。 */
    suspend fun listPrompts(profileId: String, workspaceId: String?): CloudPromptList {
        val query = workspaceId?.takeIf { it.isNotBlank() }?.let {
            "?workspaceId=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name())
        }.orEmpty()
        return json.decodeFromString(
            CloudPromptList.serializer(),
            getJson("/api/v1/containers/$profileId/prompts$query"),
        )
    }

    suspend fun savePrompt(
        profileId: String,
        workspaceId: String?,
        number: Int,
        title: String,
        content: String,
        scope: String,
        previousNumber: Int? = null,
    ): CloudPromptEntry {
        val query = workspaceId?.takeIf { it.isNotBlank() }?.let {
            "?workspaceId=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name())
        }.orEmpty()
        val body = json.encodeToString(
            CloudPromptSaveBody.serializer(),
            CloudPromptSaveBody(number, title, content, scope, previousNumber),
        )
        return json.decodeFromString(
            CloudPromptEntry.serializer(),
            postJson("/api/v1/containers/$profileId/prompts$query", body),
        )
    }

    suspend fun deletePrompt(profileId: String, workspaceId: String?, number: Int, scope: String) {
        val query = workspaceId?.takeIf { it.isNotBlank() }?.let {
            "?workspaceId=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name())
        }.orEmpty()
        val body = json.encodeToString(CloudPromptDeleteBody.serializer(), CloudPromptDeleteBody(number, scope))
        postJson("/api/v1/containers/$profileId/prompts/delete$query", body)
    }

    suspend fun setPromptsBuiltinDisabled(profileId: String, disabled: Boolean) {
        val body = json.encodeToString(CloudPromptBuiltinBody.serializer(), CloudPromptBuiltinBody(disabled))
        postJson("/api/v1/containers/$profileId/prompts/builtin", body)
    }

    suspend fun createWorkspace(profileId: String, name: String): CloudWorkspace {
        val body = json.encodeToString(CloudCreateWorkspaceBody.serializer(), CloudCreateWorkspaceBody(name))
        return json.decodeFromString(
            CloudWorkspace.serializer(),
            postJson("/api/v1/containers/$profileId/workspaces", body),
        )
    }

    suspend fun renameWorkspace(profileId: String, workspaceId: String, name: String): CloudWorkspace {
        val body = json.encodeToString(CloudRenameWorkspaceBody.serializer(), CloudRenameWorkspaceBody(name))
        return json.decodeFromString(
            CloudWorkspace.serializer(),
            patchJson("/api/v1/containers/$profileId/workspaces/$workspaceId", body),
        )
    }

    suspend fun deleteWorkspace(profileId: String, workspaceId: String, deleteSessions: Boolean = false) {
        val query = if (deleteSessions) "?deleteSessions=true" else ""
        execute(
            authorizedRequest("/api/v1/containers/$profileId/workspaces/$workspaceId$query", "application/json")
                .delete()
                .build(),
        )
    }

    /**
     * 打开工作区对外发布。
     *
     * 服务端会重建工作区容器以挂上端口映射，容器根文件系统里装过的东西会丢，`/workspace` 不受影响。
     */
    suspend fun publishWorkspace(profileId: String, workspaceId: String, containerPort: Int): CloudWorkspacePublish {
        val body = json.encodeToString(CloudPublishWorkspaceBody.serializer(), CloudPublishWorkspaceBody(containerPort))
        return json.decodeFromString(
            CloudWorkspacePublish.serializer(),
            postJson("/api/v1/containers/$profileId/workspaces/$workspaceId/publish", body),
        )
    }

    suspend fun unpublishWorkspace(profileId: String, workspaceId: String): CloudWorkspacePublish {
        return json.decodeFromString(
            CloudWorkspacePublish.serializer(),
            execute(
                authorizedRequest(
                    "/api/v1/containers/$profileId/workspaces/$workspaceId/publish",
                    "application/json",
                ).delete().build(),
            ),
        )
    }

    suspend fun listWorkspaceFiles(profileId: String, workspaceId: String, path: String = "/"): CloudFileListing {
        val encoded = java.net.URLEncoder.encode(path, Charsets.UTF_8.name())
        return json.decodeFromString(
            CloudFileListing.serializer(),
            getJson("/api/v1/containers/$profileId/workspaces/$workspaceId/files?path=$encoded"),
        )
    }

    suspend fun readWorkspaceFile(profileId: String, workspaceId: String, path: String): CloudFileContent {
        val encoded = java.net.URLEncoder.encode(path, Charsets.UTF_8.name())
        return json.decodeFromString(
            CloudFileContent.serializer(),
            getJson("/api/v1/containers/$profileId/workspaces/$workspaceId/files/content?path=$encoded"),
        )
    }

    suspend fun writeWorkspaceFile(
        profileId: String,
        workspaceId: String,
        path: String,
        content: String,
        overwrite: Boolean = true,
    ) {
        val body = json.encodeToString(
            CloudWriteFileBody.serializer(),
            CloudWriteFileBody(path, content, overwrite),
        )
        execute(
            authorizedRequest(
                "/api/v1/containers/$profileId/workspaces/$workspaceId/files/content",
                "application/json",
            ).put(body.toRequestBody(JSON_MEDIA)).build(),
        )
    }

    suspend fun createWorkspaceDirectory(profileId: String, workspaceId: String, path: String) {
        val body = json.encodeToString(CloudCreateDirectoryBody.serializer(), CloudCreateDirectoryBody(path))
        postJson("/api/v1/containers/$profileId/workspaces/$workspaceId/files/dir", body)
    }

    suspend fun renameWorkspaceEntry(profileId: String, workspaceId: String, path: String, newName: String) {
        val body = json.encodeToString(CloudRenameEntryBody.serializer(), CloudRenameEntryBody(path, newName))
        postJson("/api/v1/containers/$profileId/workspaces/$workspaceId/files/rename", body)
    }

    suspend fun copyWorkspaceEntry(
        profileId: String,
        workspaceId: String,
        path: String,
        targetPath: String,
        overwrite: Boolean = false,
    ) {
        val body = json.encodeToString(
            CloudCopyEntryBody.serializer(),
            CloudCopyEntryBody(path, targetPath, overwrite),
        )
        postJson("/api/v1/containers/$profileId/workspaces/$workspaceId/files/copy", body)
    }

    suspend fun deleteWorkspaceEntry(profileId: String, workspaceId: String, path: String) {
        val encoded = java.net.URLEncoder.encode(path, Charsets.UTF_8.name())
        execute(
            authorizedRequest(
                "/api/v1/containers/$profileId/workspaces/$workspaceId/files?path=$encoded",
                "application/json",
            ).delete().build(),
        )
    }

    suspend fun listContainerFs(profileId: String, path: String = "/"): CloudFileListing {
        val encoded = java.net.URLEncoder.encode(path, Charsets.UTF_8.name())
        return json.decodeFromString(
            CloudFileListing.serializer(),
            getJson("/api/v1/containers/$profileId/fs?path=$encoded"),
        )
    }

    suspend fun readContainerFs(profileId: String, path: String): CloudFileContent {
        val encoded = java.net.URLEncoder.encode(path, Charsets.UTF_8.name())
        return json.decodeFromString(
            CloudFileContent.serializer(),
            getJson("/api/v1/containers/$profileId/fs/content?path=$encoded"),
        )
    }

    suspend fun writeContainerFs(profileId: String, path: String, content: String, overwrite: Boolean = true) {
        val body = json.encodeToString(
            CloudWriteFileBody.serializer(),
            CloudWriteFileBody(path, content, overwrite),
        )
        execute(
            authorizedRequest("/api/v1/containers/$profileId/fs/content", "application/json")
                .put(body.toRequestBody(JSON_MEDIA)).build(),
        )
    }

    suspend fun createContainerDirectory(profileId: String, path: String) {
        val body = json.encodeToString(CloudCreateDirectoryBody.serializer(), CloudCreateDirectoryBody(path))
        postJson("/api/v1/containers/$profileId/fs/dir", body)
    }

    suspend fun renameContainerEntry(profileId: String, path: String, newName: String) {
        val body = json.encodeToString(CloudRenameEntryBody.serializer(), CloudRenameEntryBody(path, newName))
        postJson("/api/v1/containers/$profileId/fs/rename", body)
    }

    suspend fun deleteContainerEntry(profileId: String, path: String) {
        val encoded = java.net.URLEncoder.encode(path, Charsets.UTF_8.name())
        execute(
            authorizedRequest("/api/v1/containers/$profileId/fs?path=$encoded", "application/json")
                .delete().build(),
        )
    }

    suspend fun listSubagents(sessionId: String): List<CloudSessionSummary> =
        json.decodeFromString(getJson("/api/v1/sessions/$sessionId/subagents"))

    suspend fun listSessions(): List<CloudSessionSummary> =
        getJson("/api/v1/sessions").let { body ->
            json.decodeFromString(ListSerializer(CloudSessionSummary.serializer()), body)
        }

    suspend fun createSession(
        profileId: String,
        title: String,
        modelBindingId: String?,
        workspaceId: String? = null,
    ): CloudSessionSummary {
        val body = json.encodeToString(
            CloudCreateSessionBody.serializer(),
            CloudCreateSessionBody(profileId, title, workspaceId, modelBindingId),
        )
        return json.decodeFromString(
            CloudSessionSummary.serializer(),
            postJson("/api/v1/sessions", body),
        )
    }

    /** 改名或置顶；只改传进来的字段。 */
    suspend fun updateSession(sessionId: String, title: String? = null, pinned: Boolean? = null): CloudSessionSummary {
        val body = json.encodeToString(
            CloudUpdateSessionBody.serializer(),
            CloudUpdateSessionBody(title = title, pinned = pinned),
        )
        return json.decodeFromString(
            CloudSessionSummary.serializer(),
            patchJson("/api/v1/sessions/$sessionId", body),
        )
    }

    suspend fun deleteSession(sessionId: String) {
        execute(
            authorizedRequest("/api/v1/sessions/$sessionId", "application/json")
                .delete()
                .build(),
        )
    }

    suspend fun snapshot(sessionId: String): CloudSnapshot = json.decodeFromString(
        CloudSnapshot.serializer(),
        getJson("/api/v1/sessions/$sessionId/snapshot"),
    )

    suspend fun createTurn(
        sessionId: String,
        text: String,
        attachments: List<CloudMessageAttachment> = emptyList(),
    ): CloudTurnCreated {
        val body = json.encodeToString(
            CloudCreateTurnBody.serializer(),
            CloudCreateTurnBody(
                clientMessageId = "app-${System.currentTimeMillis()}",
                content = text,
                attachments = attachments.map {
                    CloudTurnAttachmentBody(
                        name = it.name,
                        path = it.path,
                        mimeType = it.mimeType,
                        sizeBytes = it.sizeBytes,
                        isImage = it.isImage,
                    )
                },
            ),
        )
        return json.decodeFromString(
            CloudTurnCreated.serializer(),
            postJson("/api/v1/sessions/$sessionId/turns", body),
        )
    }

    /** 二进制上传：请求体边读边发，避免整份附件先读进内存再编码 JSON。 */
    suspend fun uploadWorkspaceFile(
        profileId: String,
        workspaceId: String,
        path: String,
        input: java.io.InputStream,
        overwrite: Boolean,
    ): CloudUploadResult = withContext(Dispatchers.IO) {
        val request = authorizedBinaryRequest(
            path = "/api/v1/containers/$profileId/workspaces/$workspaceId/files/upload",
            query = mapOf("path" to path, "overwrite" to overwrite.toString()),
            accept = "application/json",
        ).post(
            object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength() = -1L
                override fun writeTo(sink: BufferedSink) {
                    input.use { stream ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read < 0) break
                            sink.write(buffer, 0, read)
                        }
                    }
                }
            },
        ).build()
        val body = execute(request)
        json.decodeFromString(CloudUploadResult.serializer(), body)
    }

    /** 二进制下载：给缩略图、云文件复制到本机临时目录使用。 */
    suspend fun downloadWorkspaceFile(profileId: String, workspaceId: String, path: String): ByteArray =
        withContext(Dispatchers.IO) {
            val request = authorizedBinaryRequest(
                path = "/api/v1/containers/$profileId/workspaces/$workspaceId/files/download",
                query = mapOf("path" to path),
            ).get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val body = response.body?.string().orEmpty()
                    throw CloudSessionException(
                        code = "http_${response.code}",
                        message = body.ifBlank { "HTTP ${response.code}" },
                    )
                }
                response.body?.bytes() ?: ByteArray(0)
            }
        }

    /** 向控制面申请一个免设备令牌的临时下载链接，用户可在浏览器或其他设备打开。 */
    suspend fun shareWorkspaceFile(profileId: String, workspaceId: String, path: String): CloudShareLink {
        val body = json.encodeToString(
            ShareFileBody.serializer(),
            ShareFileBody(path),
        )
        return json.decodeFromString(
            CloudShareLink.serializer(),
            postJson("/api/v1/containers/$profileId/workspaces/$workspaceId/files/share", body),
        )
    }

    suspend fun events(sessionId: String, afterSeq: Long): List<CloudEvent> =
        getJson("/api/v1/sessions/$sessionId/events?afterSeq=$afterSeq").let { body ->
            json.decodeFromString(ListSerializer(CloudEvent.serializer()), body)
        }

    suspend fun stopSubagent(parentSessionId: String, childId: String) {
        postJson("/api/v1/sessions/$parentSessionId/subagents/$childId/stop", "{}")
    }

    suspend fun pendingBrowserRequests(sessionId: String): List<CloudBrowserRequest> =
        json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(CloudBrowserRequest.serializer()),
            getJson("/api/v1/sessions/$sessionId/browser/requests"),
        )

    suspend fun browserRequest(sessionId: String, requestId: String): CloudBrowserRequest =
        json.decodeFromString(
            CloudBrowserRequest.serializer(),
            getJson("/api/v1/sessions/$sessionId/browser/requests/$requestId"),
        )

    suspend fun respondBrowserRequest(requestId: String, result: CloudBrowserResult): CloudBrowserRequest {
        val body = json.encodeToString(CloudBrowserResult.serializer(), result)
        return json.decodeFromString(
            CloudBrowserRequest.serializer(),
            postJson("/api/v1/browser/requests/$requestId", body),
        )
    }

    suspend fun cancelTurn(sessionId: String, turnId: String) {
        postJson("/api/v1/sessions/$sessionId/turns/$turnId/cancel", "{}")
    }

    /** 切换会话使用的模型绑定；服务端下一轮生效，不动已有消息。 */
    /** 让控制面探测这个绑定能不能真正打到模型地址；失败抛 CloudSessionException，code 与服务端一致。 */
    suspend fun probeBinding(profileId: String, bindingId: String) {
        val request = authorizedRequest(
            "/api/v1/model-bindings/$bindingId/probe?profileId=$profileId",
            "application/json",
        ).post(ByteArray(0).toRequestBody(null)).build()
        execute(request)
    }

    suspend fun setModelBinding(sessionId: String, modelBindingId: String) {
        val body = json.encodeToString(
            CloudSetModelBindingBody.serializer(),
            CloudSetModelBindingBody(modelBindingId),
        )
        postJson("/api/v1/sessions/$sessionId/model-binding", body)
    }

    suspend fun decideApproval(
        turnId: String,
        approvalId: String,
        approve: Boolean,
        remember: String? = null,
    ) {
        val body = json.encodeToString(
            CloudApprovalDecisionBody.serializer(),
            CloudApprovalDecisionBody(
                decision = if (approve) "approve" else "reject",
                remember = remember?.takeIf { approve },
            ),
        )
        postJson("/api/v1/turns/$turnId/approvals/$approvalId", body)
    }

    /** 重试一条因审批超时被跳过的命令：服务端会新建补充轮次，重新走一遍确认。 */
    suspend fun retryExpiredApproval(sessionId: String, approvalId: String) {
        postJson("/api/v1/sessions/$sessionId/approvals/$approvalId/retry", "{}")
    }

    suspend fun answerQuestion(sessionId: String, questionId: String, answers: List<CloudQuestionAnswer>) {
        postJson(
            "/api/v1/sessions/$sessionId/questions/$questionId/answer",
            json.encodeToString(CloudAnswerBody.serializer(), CloudAnswerBody(answers)),
        )
    }

    suspend fun resolveCloudPlan(sessionId: String, approvalId: String, approve: Boolean) {
        postJson(
            "/api/v1/sessions/$sessionId/plan/$approvalId",
            json.encodeToString(CloudPlanDecisionBody.serializer(), CloudPlanDecisionBody(approve)),
        )
    }

    /** 订阅会话事件流；调用方按 seq 去重，断开后可用 afterSeq 续读。 */
    fun stream(sessionId: String, afterSeq: Long): Flow<CloudEvent> = callbackFlow {
        val request = authorizedRequest(
            path = "/api/v1/sessions/$sessionId/stream?afterSeq=$afterSeq",
            accept = "text/event-stream",
        ).build()
        val call = client.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
            .newCall(request)
        val thread = Thread {
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        close(CloudSessionException("stream_failed", "HTTP ${response.code}"))
                        return@use
                    }
                    val source = response.body?.source() ?: return@use
                    while (true) {
                        val firstLine = source.readUtf8Line() ?: break
                        val event = readFrame(firstLine, source::readUtf8Line) ?: continue
                        trySend(event)
                    }
                    close()
                }
            } catch (error: Exception) {
                close(error)
            }
        }.apply { isDaemon = true }
        thread.start()
        awaitClose {
            call.cancel()
            thread.interrupt()
        }
    }

    // ── 模型同步：把本地提供商配置搬成云端凭据 + 定义 + 绑定 ──

    suspend fun syncModel(provider: AIProviderConfig, profileId: String): CloudModelBinding {
        require(provider.type == ProviderType.OPENAI) {
            "云端当前只支持 OpenAI 兼容接口"
        }
        require(provider.apiKey.isNotBlank()) { "本地提供商缺少 API Key" }
        val baseUrl = normalizeBaseUrl(provider.baseUrl)
        val model = provider.selectedModel.ifBlank { provider.defaultModel }
        require(model.isNotBlank()) { "本地提供商缺少模型名" }

        val credentials = listCredentials()
        val credential = credentials.firstOrNull { it.provider == provider.type.name.lowercase() && it.baseUrl == baseUrl }
            ?: createCredential(provider, baseUrl)

        val definitions = listDefinitions()
        val definition = definitions.firstOrNull {
            it.provider == provider.type.name.lowercase() && it.model == model
        } ?: createDefinition(provider, model)

        val bindings = listBindings(profileId)
        bindings.firstOrNull {
            it.modelDefinitionId == definition.id && it.credentialId == credential.id && it.status == "ACTIVE"
        }?.let { return it }

        val body = json.encodeToString(
            CloudCreateBindingBody.serializer(),
            CloudCreateBindingBody(profileId, definition.id, credential.id),
        )
        return json.decodeFromString(CloudModelBinding.serializer(), postJson("/api/v1/model-bindings", body))
    }

    private suspend fun createCredential(provider: AIProviderConfig, baseUrl: String): CloudCredential {
        val body = json.encodeToString(
            CloudCreateCredentialBody.serializer(),
            CloudCreateCredentialBody(
                provider = provider.type.name.lowercase(),
                baseUrl = baseUrl,
                secret = provider.apiKey,
                displayName = provider.name,
            ),
        )
        return json.decodeFromString(CloudCredential.serializer(), postJson("/api/v1/model-credentials", body))
    }

    private suspend fun createDefinition(provider: AIProviderConfig, model: String): CloudModelDefinition {
        val body = json.encodeToString(
            CloudCreateDefinitionBody.serializer(),
            CloudCreateDefinitionBody(
                provider = provider.type.name.lowercase(),
                model = model,
                displayName = "$model",
            ),
        )
        return json.decodeFromString(CloudModelDefinition.serializer(), postJson("/api/v1/model-definitions", body))
    }

    // ── HTTP 基础 ──

    private suspend fun getJson(path: String): String = execute(
        authorizedRequest(path = path, accept = "application/json").get().build(),
    )

    private suspend fun postJson(path: String, body: String): String = execute(
        authorizedRequest(path = path, accept = "application/json")
            .post(body.toRequestBody(JSON_MEDIA))
            .build(),
    )

    private suspend fun patchJson(path: String, body: String): String = execute(
        authorizedRequest(path = path, accept = "application/json")
            .patch(body.toRequestBody(JSON_MEDIA))
            .build(),
    )

    private suspend fun listCredentials(): List<CloudCredential> =
        json.decodeFromString(ListSerializer(CloudCredential.serializer()), getJson("/api/v1/model-credentials"))

    private suspend fun listDefinitions(): List<CloudModelDefinition> =
        json.decodeFromString(ListSerializer(CloudModelDefinition.serializer()), getJson("/api/v1/model-definitions"))

    private suspend fun listBindings(profileId: String): List<CloudModelBinding> =
        json.decodeFromString(
            ListSerializer(CloudModelBinding.serializer()),
            getJson("/api/v1/model-bindings?profileId=$profileId"),
        )

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val error = runCatching {
                    json.decodeFromString(CloudApiError.serializer(), body)
                }.getOrNull()
                throw CloudSessionException(
                    code = error?.code.orEmpty().ifBlank { "http_${response.code}" },
                    message = error?.message.orEmpty().ifBlank { "HTTP ${response.code}" },
                )
            }
            body
        }
    }

    private fun authorizedBinaryRequest(
        path: String,
        query: Map<String, String>,
        accept: String = "application/octet-stream",
    ): Request.Builder {
        val token = store.loadDeviceToken()
        if (token.isNullOrBlank()) throw CloudSessionException("not_paired", "请先在部署向导完成配对")
        val baseUrl = store.loadEndpoint().trimEnd('/')
        if (baseUrl.isBlank()) throw CloudSessionException("not_paired", "请先在部署向导填写控制面地址")
        val url = (baseUrl + path).toHttpUrl().newBuilder().apply {
            query.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", accept)
            .header("User-Agent", "Mini-AIBOT-Android")
    }

    private fun authorizedRequest(path: String, accept: String): Request.Builder {
        val token = store.loadDeviceToken()
        if (token.isNullOrBlank()) throw CloudSessionException("not_paired", "请先在部署向导完成配对")
        val baseUrl = store.loadEndpoint().trimEnd('/')
        if (baseUrl.isBlank()) throw CloudSessionException("not_paired", "请先在部署向导填写控制面地址")
        return Request.Builder()
            .url("$baseUrl$path")
            .header("Authorization", "Bearer $token")
            .header("Accept", accept)
            .header("User-Agent", "Mini-AIBOT-Android")
    }

    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return when {
            trimmed.endsWith("/chat/completions") -> trimmed.removeSuffix("/chat/completions")
            Regex("/v\\d+$").containsMatchIn(trimmed) -> trimmed
            else -> "$trimmed/v1"
        }
    }

    /** 读一帧 SSE：复用 id/event/data 行，空行结束；返回 null 表示该帧是心跳或无法解析。 */
    private fun readFrame(firstLine: String?, nextLine: () -> String?): CloudEvent? {
        var data = StringBuilder()
        var line = firstLine
        while (line != null) {
            if (line.isEmpty()) break
            when {
                line.startsWith("data:") -> data.append(line.removePrefix("data:").trim())
                line.startsWith(":") -> Unit
            }
            line = nextLine()
        }
        if (data.isEmpty()) return null
        return runCatching {
            json.decodeFromString(CloudEvent.serializer(), data.toString())
        }.getOrNull()
    }

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}

fun JsonObject.string(key: String): String? = this[key]?.let { element ->
    runCatching { element.jsonPrimitive.content }.getOrNull()
}

fun JsonObject.int(key: String): Int? = this[key]?.let { element ->
    runCatching { element.jsonPrimitive.content.toInt() }.getOrNull()
}

/** 字符串数组字段；缺失或类型不对时返回空列表，调用方不必到处兜底。 */
fun JsonObject.stringList(key: String): List<String> = this[key]?.let { element ->
    runCatching {
        element.jsonArray.mapNotNull { item -> runCatching { item.jsonPrimitive.content }.getOrNull() }
    }.getOrNull()
}.orEmpty()

/** 事件时间转毫秒；老数据没有 createdAt 或格式异常时返回 null，由调用方兜底成当前时间。 */
fun CloudEvent.createdAtMillis(): Long? {
    val raw = createdAt?.takeIf { it.isNotBlank() } ?: return null
    return runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrNull()
}
