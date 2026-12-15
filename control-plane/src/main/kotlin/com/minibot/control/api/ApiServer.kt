package com.minibot.control.api

import com.minibot.control.config.AppConfig
import com.minibot.control.container.ContainerException
import com.minibot.control.container.ContainerService
import com.minibot.control.container.ContainerFileService
import com.minibot.control.container.ContainerRootFileService
import com.minibot.control.container.CopyEntryRequest
import com.minibot.control.container.CreateDirectoryRequest
import com.minibot.control.container.CreateWorkspaceRequest
import com.minibot.control.container.DeployContainerRequest
import com.minibot.control.container.DeploymentCatalog
import com.minibot.control.container.RenameEntryRequest
import com.minibot.control.container.ShareLinkService
import com.minibot.control.container.UpdateWorkspaceRequest
import com.minibot.control.container.WorkspaceService
import com.minibot.control.container.WriteFileRequest
import com.minibot.control.pairing.BootstrapToken
import com.minibot.control.pairing.ClaimResult
import com.minibot.control.pairing.DeviceRecord
import com.minibot.control.pairing.PairingService
import com.minibot.control.pairing.PairingStore
import com.minibot.control.model.ModelGateway
import com.minibot.control.model.ModelService
import com.minibot.control.session.EventHub
import com.minibot.control.tool.ApprovalService
import com.minibot.control.tool.BrowserRequestResponse
import com.minibot.control.tool.CloudBrowserService
import com.minibot.control.session.SessionOperations
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.callloging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.event.Level
import java.nio.file.Files
import java.time.Instant
import io.ktor.utils.io.jvm.javaio.toInputStream

private const val DEFAULT_SHARE_TTL_SECONDS = 7L * 24 * 60 * 60
private const val MIN_SHARE_TTL_SECONDS = 60L
private const val MAX_SHARE_TTL_SECONDS = 30L * 24 * 60 * 60

@Serializable
data class UploadFileResponse(
    val path: String,
    val sizeBytes: Long,
)

@Serializable
data class ShareFileRequest(
    val path: String,
    val ttlSeconds: Long? = null,
)

@Serializable
data class ShareFileResponse(
    val url: String,
    val expiresAt: String,
)

/** 发布工作区：容器内监听端口由用户声明，宿主端口由控制面从端口池分配。 */
@Serializable
data class PublishWorkspaceRequest(
    val containerPort: Int,
)

@Serializable
data class WorkspacePublishResponse(
    val workspace: com.minibot.control.container.WorkspaceRecord,
    val url: String? = null,
)

fun Application.apiModule(
    config: AppConfig,
    store: PairingStore,
    pairingService: PairingService,
    containerManager: ContainerService,
    deploymentCatalog: DeploymentCatalog,
    sessionService: SessionOperations,
    models: ModelService? = null,
    modelGateway: ModelGateway? = null,
    approvals: ApprovalService? = null,
    eventHub: EventHub,
    serverId: String,
    serverName: String,
    version: String,
    containerFiles: ContainerFileService? = null,
    workspaceService: WorkspaceService? = null,
    containerRootFiles: ContainerRootFileService? = null,
    browserRequests: CloudBrowserService? = null,
    interactions: com.minibot.control.tool.CloudInteractionService? = null,
    workspaceContainers: com.minibot.control.container.WorkspaceContainerManager? = null,
    skills: com.minibot.control.tool.CloudSkillService? = null,
    promptStore: com.minibot.control.session.CloudPromptStore? = null,
    ingressService: com.minibot.control.container.IngressService? = null,
    permissions: com.minibot.control.permission.CloudPermissionService? = null,
    plugins: com.minibot.control.plugin.CloudPluginService? = null,
) {
    val shareLinks = containerFiles?.let { ShareLinkService(it) }
    val serverArchitecture = when (System.getProperty("os.arch")?.lowercase()) {
        "aarch64", "arm64" -> "arm64"
        else -> "amd64"
    }
    install(CallLogging) {
        level = Level.INFO
    }
    install(DefaultHeaders)
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
                explicitNulls = false
            },
        )
    }
    install(StatusPages) {
        exception<ContentTransformationException> { call, _ ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse("invalid_request", "Malformed JSON request body"),
            )
        }
        exception<Throwable> { call, cause ->
            call.application.environment.log.error("Unhandled request failure", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse("internal_error", "Internal server error", retryable = true),
            )
        }
    }

    routing {
        get("/health") {
            call.respond(
                HealthResponse(
                    status = "ok",
                    time = Instant.now().toString(),
                ),
            )
        }

        route("/api/v1") {
            if (skills != null) {
                cloudSkillRoutes(pairingService, skills)
            }
            if (plugins != null) {
                cloudPluginRoutes(pairingService, plugins)
            }
            if (promptStore != null) {
                cloudPromptRoutes(pairingService, promptStore)
            }
            models?.let {
                modelRoutes(
                    pairingService = pairingService,
                    models = it,
                    gateway = modelGateway,
                )
            }
            approvals?.let {
                approvalRoutes(
                    pairingService = pairingService,
                    approvals = it,
                    permissions = permissions,
                )
            }
            permissions?.let {
                permissionRoutes(pairingService = pairingService, permissions = it)
            }
            sessionRoutes(
                pairingService = pairingService,
                sessions = sessionService,
                eventHub = eventHub,
                json = eventJson,
                interactions = interactions,
            )

            route("/sessions/{sessionId}/browser/requests") {
                get {
                    if (!call.requireDevice(pairingService)) return@get
                    val service = browserRequests
                    if (service == null) {
                        call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("browser_disabled", "Browser bridge is not configured"))
                        return@get
                    }
                    val sessionId = call.parameters["sessionId"].orEmpty()
                    call.respond(service.listPending(sessionId))
                }
                get("/{requestId}") {
                    if (!call.requireDevice(pairingService)) return@get
                    val service = browserRequests
                    if (service == null) {
                        call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("browser_disabled", "Browser bridge is not configured"))
                        return@get
                    }
                    val sessionId = call.parameters["sessionId"].orEmpty()
                    val requestId = call.parameters["requestId"].orEmpty()
                    val record = service.find(requestId)
                    if (record == null || record.sessionId != sessionId) {
                        call.respond(HttpStatusCode.NotFound, ErrorResponse("browser_request_not_found", "Browser request not found"))
                        return@get
                    }
                    call.respond(record)
                }
            }

            post("/browser/requests/{requestId}") {
                if (!call.requireDevice(pairingService)) return@post
                val service = browserRequests
                if (service == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("browser_disabled", "Browser bridge is not configured"))
                    return@post
                }
                val requestId = call.parameters["requestId"].orEmpty()
                val record = service.find(requestId)
                if (record == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("browser_request_not_found", "Browser request not found"))
                    return@post
                }
                if (record.status != "PENDING") {
                    call.respond(HttpStatusCode.Conflict, ErrorResponse("browser_request_closed", "Browser request is already ${record.status.lowercase()}"))
                    return@post
                }
                if (runCatching { java.time.Instant.parse(record.expiresAt).isBefore(java.time.Instant.now()) }.getOrDefault(true)) {
                    call.respond(HttpStatusCode.Gone, ErrorResponse("browser_request_expired", "Browser request has expired"))
                    return@post
                }
                val response = call.receive<BrowserRequestResponse>()
                val updated = service.complete(requestId, response)
                    ?: run {
                        call.respond(HttpStatusCode.Conflict, ErrorResponse("browser_request_closed", "Browser request could not be completed"))
                        return@post
                    }
                call.respond(updated)
            }

            post("/pair/claim") {
                val request = call.receive<PairClaimRequest>()
                when (
                    val result = pairingService.claim(
                        bootstrapToken = request.bootstrapToken,
                        devicePublicKey = request.devicePublicKey,
                        deviceName = request.deviceName,
                    )
                ) {
                    is ClaimResult.Success -> {
                        BootstrapToken.clear(config.bootstrapTokenFile)
                        call.respond(
                            HttpStatusCode.OK,
                            PairClaimResponse(
                                deviceId = result.deviceId,
                                deviceToken = result.deviceToken,
                                serverId = result.serverId,
                                serverName = result.serverName,
                            ),
                        )
                    }

                    is ClaimResult.Failure -> call.respond(
                        HttpStatusCode.fromValue(result.status),
                        ErrorResponse(result.code, result.message),
                    )
                }
            }

            get("/server/info") {
                val device = call.authenticate(pairingService)
                if (device == null) {
                    call.respond(
                        HttpStatusCode.Unauthorized,
                        ErrorResponse("unauthorized", "A valid device token is required"),
                    )
                    return@get
                }
                call.respond(
                    ServerInfoResponse(
                        serverId = serverId,
                        serverName = serverName,
                        timezone = config.timezone,
                        paired = store.activeDevice() != null,
                        version = version,
                        time = Instant.now().toString(),
                        accessMode = config.accessMode,
                        publicUrl = config.publicUrl,
                        domain = config.domain,
                        architecture = serverArchitecture,
                    ),
                )
            }

            get("/deploy/options") {
                if (!call.requireDevice(pairingService)) return@get
                call.respond(deploymentCatalog.options())
            }

            get("/containers") {
                if (!call.requireDevice(pairingService)) return@get
                call.respond(containerManager.list())
            }

            post("/containers") {
                if (!call.requireDevice(pairingService)) return@post
                val request = call.receive<DeployContainerRequest>()
                val options = deploymentCatalog.options()
                if (options.images.none { it.imageRef == request.imageRef.trim() }) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse("unsupported_image", "Select an official image from the deployment catalog"),
                    )
                    return@post
                }
                val allowedComponents = options.components.map { it.id }.toSet()
                if (request.components.any { it !in allowedComponents }) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse("unsupported_component", "Unknown component id"),
                    )
                    return@post
                }
                try {
                    call.respond(HttpStatusCode.Created, containerManager.deploy(request))
                } catch (error: ContainerException) {
                    call.respond(
                        HttpStatusCode.fromValue(error.error.status),
                        ErrorResponse(error.error.code, error.error.message),
                    )
                }
            }

            get("/containers/{id}") {
                if (!call.requireDevice(pairingService)) return@get
                val profileId = call.profileId() ?: return@get
                try {
                    call.respond(containerManager.get(profileId))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/start") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                try {
                    call.respond(containerManager.ensureRunning(profileId))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/stop") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                try {
                    call.respond(containerManager.stop(profileId))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            delete("/containers/{id}/instance") {
                if (!call.requireDevice(pairingService)) return@delete
                val profileId = call.profileId() ?: return@delete
                try {
                    call.respond(containerManager.deleteInstance(profileId))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            delete("/containers/{id}/archive") {
                if (!call.requireDevice(pairingService)) return@delete
                val profileId = call.profileId() ?: return@delete
                val confirmed = call.request.queryParameters["confirm"]?.toBooleanStrictOrNull() == true
                try {
                    call.respond(containerManager.archive(profileId, confirmed))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/restore") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                try {
                    call.respond(containerManager.restore(profileId))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            // 销毁不可撤销：必须带上用户手动输入的容器名，服务端比对一致才执行。
            delete("/containers/{id}") {
                if (!call.requireDevice(pairingService)) return@delete
                val profileId = call.profileId() ?: return@delete
                val confirmName = call.request.queryParameters["confirmName"].orEmpty()
                try {
                    call.respond(containerManager.purge(profileId, confirmName))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            patch("/containers/{id}") {
                if (!call.requireDevice(pairingService)) return@patch
                val profileId = call.profileId() ?: return@patch
                val request = call.receive<UpdateContainerRequest>()
                try {
                    call.respond(containerManager.setPinned(profileId, request.pinned))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            get("/containers/{id}/workspaces") {
                if (!call.requireDevice(pairingService)) return@get
                val profileId = call.profileId() ?: return@get
                val workspaces = workspaceService
                if (workspaces == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("workspaces_unavailable", "Workspaces are not configured"))
                    return@get
                }
                try {
                    call.respond(
                        workspaces.list(profileId).map { workspace ->
                            workspace.copy(publicUrl = ingressService?.publicUrl(workspace))
                        },
                    )
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/workspaces") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                val workspaces = workspaceService
                if (workspaces == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("workspaces_unavailable", "Workspaces are not configured"))
                    return@post
                }
                val request = call.receive<CreateWorkspaceRequest>()
                try {
                    call.respond(HttpStatusCode.Created, workspaces.create(profileId, request.name))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            patch("/containers/{id}/workspaces/{workspaceId}") {
                if (!call.requireDevice(pairingService)) return@patch
                val profileId = call.profileId() ?: return@patch
                val workspaceId = call.workspaceId() ?: return@patch
                val workspaces = workspaceService
                if (workspaces == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("workspaces_unavailable", "Workspaces are not configured"))
                    return@patch
                }
                val request = call.receive<UpdateWorkspaceRequest>()
                try {
                    val name = request.name?.takeIf { it.isNotBlank() }
                    call.respond(if (name == null) workspaces.resolve(profileId, workspaceId) else workspaces.rename(profileId, workspaceId, name))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/workspaces/{workspaceId}/publish") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                val workspaceId = call.workspaceId() ?: return@post
                val workspaces = workspaceService
                val containers = workspaceContainers
                if (workspaces == null || containers == null) {
                    call.respond(
                        HttpStatusCode.ServiceUnavailable,
                        ErrorResponse("workspaces_unavailable", "Workspaces are not configured"),
                    )
                    return@post
                }
                val request = call.receive<PublishWorkspaceRequest>()
                try {
                    val published = workspaces.publish(profileId, workspaceId, request.containerPort)
                    // 端口映射只存在于容器创建参数里，改完必须重建容器才会生效；
                    // 重建失败就把开关退回原状，避免界面显示已发布却没有映射。
                    runCatching {
                        withContext(Dispatchers.IO) { containers.recreate(profileId, workspaceId) }
                    }.onFailure { error ->
                        runCatching { workspaces.unpublish(profileId, workspaceId) }
                        throw error
                    }
                    val current = workspaces.findWorkspace(profileId, workspaceId) ?: published
                    call.respond(
                        WorkspacePublishResponse(
                            workspace = current,
                            url = ingressService?.publicUrl(current),
                        ),
                    )
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                } catch (error: Exception) {
                    call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorResponse("publish_failed", error.message ?: "Publish failed"),
                    )
                }
            }

            delete("/containers/{id}/workspaces/{workspaceId}/publish") {
                if (!call.requireDevice(pairingService)) return@delete
                val profileId = call.profileId() ?: return@delete
                val workspaceId = call.workspaceId() ?: return@delete
                val workspaces = workspaceService
                val containers = workspaceContainers
                if (workspaces == null || containers == null) {
                    call.respond(
                        HttpStatusCode.ServiceUnavailable,
                        ErrorResponse("workspaces_unavailable", "Workspaces are not configured"),
                    )
                    return@delete
                }
                try {
                    val updated = workspaces.unpublish(profileId, workspaceId)
                    withContext(Dispatchers.IO) { containers.recreate(profileId, workspaceId) }
                    call.respond(WorkspacePublishResponse(workspace = updated, url = null))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                } catch (error: Exception) {
                    call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorResponse("unpublish_failed", error.message ?: "Unpublish failed"),
                    )
                }
            }

            delete("/containers/{id}/workspaces/{workspaceId}") {
                if (!call.requireDevice(pairingService)) return@delete
                val profileId = call.profileId() ?: return@delete
                val workspaceId = call.workspaceId() ?: return@delete
                val workspaces = workspaceService
                if (workspaces == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("workspaces_unavailable", "Workspaces are not configured"))
                    return@delete
                }
                try {
                    val deleteSessions = call.request.queryParameters["deleteSessions"]
                        ?.toBooleanStrictOrNull()
                        ?: false
                    // 删除会同步清理整棵工作区目录与会话树，必须离开 Ktor 事件循环线程。
                    withContext(Dispatchers.IO) {
                        workspaceContainers?.stop(profileId, workspaceId, remove = true)
                        workspaces.delete(profileId, workspaceId, deleteSessions)
                    }
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            get("/containers/{id}/workspaces/{workspaceId}/files") {
                if (!call.requireDevice(pairingService)) return@get
                val profileId = call.profileId() ?: return@get
                val workspaceId = call.workspaceId() ?: return@get
                val files = containerFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@get
                }
                val path = call.request.queryParameters["path"] ?: "/"
                try {
                    call.respond(files.list(profileId, workspaceId, path))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            get("/containers/{id}/workspaces/{workspaceId}/files/content") {
                if (!call.requireDevice(pairingService)) return@get
                val profileId = call.profileId() ?: return@get
                val workspaceId = call.workspaceId() ?: return@get
                val files = containerFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@get
                }
                val path = call.request.queryParameters["path"]
                if (path.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_path", "path is required"))
                    return@get
                }
                try {
                    call.respond(files.read(profileId, workspaceId, path))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            put("/containers/{id}/workspaces/{workspaceId}/files/content") {
                if (!call.requireDevice(pairingService)) return@put
                val profileId = call.profileId() ?: return@put
                val workspaceId = call.workspaceId() ?: return@put
                val files = containerFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@put
                }
                val request = call.receive<WriteFileRequest>()
                try {
                    files.write(profileId, workspaceId, request)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/workspaces/{workspaceId}/files/upload") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                val workspaceId = call.workspaceId() ?: return@post
                val files = containerFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@post
                }
                val path = call.request.queryParameters["path"]
                if (path.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_path", "path is required"))
                    return@post
                }
                val overwrite = call.request.queryParameters["overwrite"]?.toBooleanStrictOrNull() ?: false
                try {
                    // Ktor 的 receiveChannel().toInputStream() 是阻塞读取，必须放到 IO 线程；
                    // 直接在事件循环协程里 read 会在上传大文件时抛 Parking is prohibited。
                    val size = withContext(Dispatchers.IO) {
                        files.writeStream(
                            profileId,
                            workspaceId,
                            path,
                            call.receiveChannel().toInputStream(),
                            overwrite,
                        )
                    }
                    // 上传响应固定是 JSON 正文：这里显式写内容类型，避免旧客户端用
                    // `Accept: application/octet-stream` 时被内容协商判成 406。
                    call.respondText(
                        Json.encodeToString(
                            UploadFileResponse.serializer(),
                            UploadFileResponse(path = path, sizeBytes = size),
                        ),
                        ContentType.Application.Json,
                    )
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            get("/containers/{id}/workspaces/{workspaceId}/files/download") {
                if (!call.requireDevice(pairingService)) return@get
                val profileId = call.profileId() ?: return@get
                val workspaceId = call.workspaceId() ?: return@get
                val files = containerFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@get
                }
                val path = call.request.queryParameters["path"]
                if (path.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_path", "path is required"))
                    return@get
                }
                try {
                    val file = files.openFile(profileId, workspaceId, path)
                    val size = Files.size(file)
                    val fileName = path.substringAfterLast('/').ifBlank { "download" }
                    call.response.header(
                        HttpHeaders.ContentDisposition,
                        "attachment; filename=\"" + fileName.replace("\"", "_") + "\"",
                    )
                    call.respondOutputStream(
                        contentType = ContentType.Application.OctetStream,
                        status = HttpStatusCode.OK,
                        contentLength = size,
                    ) {
                        Files.newInputStream(file).use { input -> input.copyTo(this) }
                    }
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/workspaces/{workspaceId}/files/share") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                val workspaceId = call.workspaceId() ?: return@post
                val links = shareLinks
                if (links == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File sharing is not configured"))
                    return@post
                }
                val request = call.receive<ShareFileRequest>()
                if (request.path.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_path", "path is required"))
                    return@post
                }
                try {
                    // 默认 7 天，最长 30 天：链接不带设备令牌，靠随机令牌本身保密。
                    val ttl = (request.ttlSeconds ?: DEFAULT_SHARE_TTL_SECONDS)
                        .coerceIn(MIN_SHARE_TTL_SECONDS, MAX_SHARE_TTL_SECONDS)
                    val link = links.create(
                        profileId = profileId,
                        workspaceId = workspaceId,
                        path = request.path,
                        fileName = request.path.substringAfterLast('/'),
                        ttlSeconds = ttl,
                    )
                    val origin = call.request.origin
                    val base = config.publicUrl?.trimEnd('/')
                        ?: "${origin.scheme}://${origin.localHost}:${origin.localPort}"
                    call.respond(
                        ShareFileResponse(
                            url = "$base/api/v1/shared/${link.token}",
                            expiresAt = link.expiresAt.toString(),
                        ),
                    )
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            get("/shared/{token}") {
                val link = shareLinks?.resolve(call.parameters["token"].orEmpty())
                if (link == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("share_not_found", "This link is invalid or expired"))
                    return@get
                }
                try {
                    val file = shareLinks.open(link)
                    call.response.header(
                        HttpHeaders.ContentDisposition,
                        "attachment; filename=\"" + link.fileName.replace("\"", "_") + "\"",
                    )
                    call.respondOutputStream(
                        contentType = ContentType.Application.OctetStream,
                        status = HttpStatusCode.OK,
                        contentLength = Files.size(file),
                    ) {
                        Files.newInputStream(file).use { input -> input.copyTo(this) }
                    }
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/workspaces/{workspaceId}/files/dir") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                val workspaceId = call.workspaceId() ?: return@post
                val files = containerFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@post
                }
                val request = call.receive<CreateDirectoryRequest>()
                try {
                    files.mkdir(profileId, workspaceId, request.path)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/workspaces/{workspaceId}/files/rename") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                val workspaceId = call.workspaceId() ?: return@post
                val files = containerFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@post
                }
                val request = call.receive<RenameEntryRequest>()
                try {
                    files.rename(profileId, workspaceId, request)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/workspaces/{workspaceId}/files/copy") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                val workspaceId = call.workspaceId() ?: return@post
                val files = containerFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@post
                }
                val request = call.receive<CopyEntryRequest>()
                try {
                    files.copy(profileId, workspaceId, request)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            delete("/containers/{id}/workspaces/{workspaceId}/files") {
                if (!call.requireDevice(pairingService)) return@delete
                val profileId = call.profileId() ?: return@delete
                val workspaceId = call.workspaceId() ?: return@delete
                val files = containerFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@delete
                }
                val path = call.request.queryParameters["path"]
                if (path.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_path", "path is required"))
                    return@delete
                }
                try {
                    files.delete(profileId, workspaceId, path)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            // 云端容器系统根，对应本地「内置 Alpine」根；和工作区根分开。
            get("/containers/{id}/fs") {
                if (!call.requireDevice(pairingService)) return@get
                val profileId = call.profileId() ?: return@get
                val files = containerRootFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("fs_unavailable", "Container filesystem is not configured"))
                    return@get
                }
                val path = call.request.queryParameters["path"] ?: "/"
                try {
                    call.respond(files.list(profileId, path))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            get("/containers/{id}/fs/content") {
                if (!call.requireDevice(pairingService)) return@get
                val profileId = call.profileId() ?: return@get
                val files = containerRootFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("fs_unavailable", "Container filesystem is not configured"))
                    return@get
                }
                val path = call.request.queryParameters["path"]
                if (path.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_path", "path is required"))
                    return@get
                }
                try {
                    call.respond(files.read(profileId, path))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            put("/containers/{id}/fs/content") {
                if (!call.requireDevice(pairingService)) return@put
                val profileId = call.profileId() ?: return@put
                val files = containerRootFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("fs_unavailable", "Container filesystem is not configured"))
                    return@put
                }
                val request = call.receive<WriteFileRequest>()
                try {
                    files.write(profileId, request.path, request)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/fs/dir") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                val files = containerRootFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("fs_unavailable", "Container filesystem is not configured"))
                    return@post
                }
                val request = call.receive<CreateDirectoryRequest>()
                try {
                    files.mkdir(profileId, request.path)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            post("/containers/{id}/fs/rename") {
                if (!call.requireDevice(pairingService)) return@post
                val profileId = call.profileId() ?: return@post
                val files = containerRootFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("fs_unavailable", "Container filesystem is not configured"))
                    return@post
                }
                val request = call.receive<RenameEntryRequest>()
                try {
                    files.rename(profileId, request.path, request.newName)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            delete("/containers/{id}/fs") {
                if (!call.requireDevice(pairingService)) return@delete
                val profileId = call.profileId() ?: return@delete
                val files = containerRootFiles
                if (files == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("fs_unavailable", "Container filesystem is not configured"))
                    return@delete
                }
                val path = call.request.queryParameters["path"]
                if (path.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_path", "path is required"))
                    return@delete
                }
                try {
                    files.delete(profileId, path)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            // 兼容旧版 App：旧接口把整个 /workspace 当默认工作区。
            get("/containers/{id}/files") {
                if (!call.requireDevice(pairingService)) return@get
                val profileId = call.profileId() ?: return@get
                val files = containerFiles
                val workspaces = workspaceService
                if (files == null || workspaces == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@get
                }
                val path = call.request.queryParameters["path"] ?: "/workspace"
                val relative = path.removePrefix("/workspace").ifBlank { "/" }
                try {
                    val workspace = workspaces.ensureDefault(profileId)
                    call.respond(files.list(profileId, workspace.id, relative))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }

            get("/containers/{id}/files/content") {
                if (!call.requireDevice(pairingService)) return@get
                val profileId = call.profileId() ?: return@get
                val files = containerFiles
                val workspaces = workspaceService
                if (files == null || workspaces == null) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("files_unavailable", "File browsing is not configured"))
                    return@get
                }
                val path = call.request.queryParameters["path"]
                if (path.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid_path", "path is required"))
                    return@get
                }
                val relative = path.removePrefix("/workspace").ifBlank { "/" }
                try {
                    val workspace = workspaces.ensureDefault(profileId)
                    call.respond(files.read(profileId, workspace.id, relative))
                } catch (error: ContainerException) {
                    call.respondContainerError(error)
                }
            }
        }
    }
}

private suspend fun ApplicationCall.profileId(): String? {
    val id = parameters["id"]
    if (id.isNullOrBlank()) {
        respond(
            HttpStatusCode.BadRequest,
            ErrorResponse("invalid_request", "Container id is required"),
        )
        return null
    }
    return id
}

private suspend fun ApplicationCall.workspaceId(): String? {
    val id = parameters["workspaceId"]
    if (id.isNullOrBlank()) {
        respond(
            HttpStatusCode.BadRequest,
            ErrorResponse("invalid_request", "Workspace id is required"),
        )
        return null
    }
    return id
}

private suspend fun ApplicationCall.requireDevice(pairingService: PairingService): Boolean {
    if (authenticate(pairingService) == null) {
        respond(
            HttpStatusCode.Unauthorized,
            ErrorResponse("unauthorized", "A valid device token is required"),
        )
        return false
    }
    return true
}

private suspend fun ApplicationCall.respondContainerError(error: ContainerException) {
    respond(
        HttpStatusCode.fromValue(error.error.status),
        ErrorResponse(error.error.code, error.error.message),
    )
}

private val eventJson = Json {
    encodeDefaults = true
    explicitNulls = false
}

private fun ApplicationCall.authenticate(pairingService: PairingService): DeviceRecord? =
    request.headers[HttpHeaders.Authorization]
        ?.let { header ->
            header.removePrefix("Bearer ").trim().takeIf { it.isNotBlank() }
        }
        ?.let(pairingService::authenticate)
