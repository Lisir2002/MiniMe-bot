package com.minibot.control

import com.minibot.control.api.apiModule
import com.minibot.control.config.AppConfig
import com.minibot.control.container.ContainerFileService
import com.minibot.control.container.ContainerManager
import com.minibot.control.container.ContainerRootFileService
import com.minibot.control.container.DeploymentCatalog
import com.minibot.control.container.DockerJavaEngine
import com.minibot.control.container.JdbcContainerStore
import com.minibot.control.container.VolumeManager
import com.minibot.control.container.WorkspaceService
import com.minibot.control.db.Database
import com.minibot.control.model.JdbcModelStore
import com.minibot.control.model.ModelGateway
import com.minibot.control.model.ModelService
import com.minibot.control.tool.ApprovalService
import com.minibot.control.tool.ApprovalStatus
import com.minibot.control.tool.DockerToolExecutor
import com.minibot.control.tool.JdbcApprovalStore
import com.minibot.control.pairing.BootstrapToken
import com.minibot.control.pairing.JdbcPairingStore
import com.minibot.control.pairing.PairingService
import com.minibot.control.security.MasterKey
import com.minibot.control.security.SecretVault
import com.minibot.control.session.EventHub
import com.minibot.control.session.EventStore
import com.minibot.control.session.JdbcSessionStore
import com.minibot.control.session.RealTurnExecutor
import com.minibot.control.session.SessionService
import com.minibot.control.session.TurnScheduler
import com.minibot.control.session.TurnStatus
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.slf4j.LoggerFactory

object BuildInfo {
    /** 版本取自打包时写入的 build-info.properties，只有 build.gradle.kts 一处定义。 */
    val VERSION: String = runCatching {
        BuildInfo::class.java.getResourceAsStream("/build-info.properties")?.use { stream ->
            val properties = java.util.Properties()
            properties.load(stream)
            properties.getProperty("version")?.trim()?.takeIf { it.isNotEmpty() }
        }
    }.getOrNull() ?: "dev"
}

private val logger = LoggerFactory.getLogger("com.minibot.control.Main")

fun main(args: Array<String>) {
    if (args.firstOrNull() == "reset-device") {
        resetDevice()
        return
    }

    val config = AppConfig.fromEnv()
    val masterKey = MasterKey.loadOrCreate(config.masterKeyPath)
    logger.info(
        "Mini-AIBOT control starting: host={} port={} dataDir={} masterKeyBytes={}",
        config.host,
        config.port,
        config.dataDir,
        masterKey.size,
    )

    val database = Database(config)
    database.migrate()
    val store = JdbcPairingStore(database.dataSource)
    val serverId = store.ensureServer(config.serverName, config.timezone)
    val bootstrapToken = BootstrapToken.prepare(config, store)
    if (bootstrapToken != null) {
        logger.info(
            "Server {} is waiting for first device. Bootstrap token is available at {}",
            serverId,
            config.bootstrapTokenFile,
        )
    } else {
        logger.info("Server {} already has a paired device", serverId)
    }

    val pairingService = PairingService(store, serverId, config.serverName)
    val dockerEngine = DockerJavaEngine(
        dockerHost = config.dockerHost,
        registryHost = config.registryHost,
        registryUsername = config.registryUsername,
        registryToken = config.registryToken,
    )
    val containerStore = JdbcContainerStore(database.dataSource)
    val volumeManager = VolumeManager(config.dataDir)
    val workspaceService = WorkspaceService(database.dataSource, volumeManager)
    val containerFileService = ContainerFileService(workspaceService)
    val imageTextService = com.minibot.control.container.ImageTextService(containerFileService)
    val containerManager = ContainerManager(
        engine = dockerEngine,
        store = containerStore,
        volumes = volumeManager,
        serverId = serverId,
    )
    // 对外发布入口：容器端口只绑回环，公网统一由反向代理按端口池转发。
    val ingressService = com.minibot.control.container.IngressService(
        workspaces = workspaceService,
        publicHost = config.ingressHost,
    )
    val workspaceContainers = com.minibot.control.container.WorkspaceContainerManager(
        engine = dockerEngine,
        workspaces = workspaceService,
        volumes = volumeManager,
        profileSummary = { profileId -> containerManager.get(profileId) },
        ingress = ingressService,
    )
    containerManager.workspaceContainers = workspaceContainers
    // 生命周期回收：孤儿容器与卷、到期归档、空闲暂停都在这里收口，单飞靠数据库 advisory lock。
    val lifecycleReaper = com.minibot.control.container.LifecycleReaper(
        store = containerStore,
        engine = dockerEngine,
        volumes = volumeManager,
        containers = containerManager,
        dataSource = database.dataSource,
        serverId = serverId,
        config = com.minibot.control.container.ReaperConfig(
            enabled = config.reaperEnabled,
            dryRun = config.reaperDryRun,
            intervalMinutes = config.reaperIntervalMinutes,
            idlePauseMinutes = config.reaperIdlePauseMinutes,
            archiveRetentionDays = config.reaperArchiveRetentionDays,
            checkpointRetentionDays = config.reaperCheckpointRetentionDays,
            orphanVolumeRetentionHours = config.reaperOrphanVolumeRetentionHours,
        ),
    )
    val deploymentCatalog = DeploymentCatalog(
        registryUsername = config.registryUsername,
        registryToken = config.registryToken,
    )
    // 子代理定义目录：profile 的 ~/.minibot/agents 与工作区 .minibot/agents，与本地同一套文件约定。
    val promptEnvironment = com.minibot.control.session.ContainerPromptEnvironment(
        volumes = volumeManager,
        workspaces = workspaceService,
    )
    val cloudAgents = com.minibot.control.subagent.CloudAgentDefinitionService(promptEnvironment)
    val modelStore = JdbcModelStore(database.dataSource)
    val modelService = ModelService(
        store = modelStore,
        vault = SecretVault(masterKey),
        containers = containerManager,
    )
    val memoryService = com.minibot.control.tool.CloudMemoryService(database.dataSource)
    val modelGateway = ModelGateway(modelService)
    val sessionStore = JdbcSessionStore(database.dataSource)
    val eventHub = EventHub()
    val eventStore = EventStore(sessionStore, eventHub)
    val taskService = com.minibot.control.tool.CloudTaskService(
        store = sessionStore,
        events = eventStore,
        agents = cloudAgents,
        models = modelService,
    )
    val browserBaseUrl = System.getenv("MINIBOT_BROWSER_URL")?.trim().orEmpty()
    val serverBrowser = if (browserBaseUrl.isBlank()) {
        null
    } else {
        com.minibot.control.tool.ServerBrowserClient(
            baseUrl = browserBaseUrl,
            token = System.getenv("MINIBOT_BROWSER_TOKEN")?.trim()?.takeIf { it.isNotEmpty() },
            files = containerFileService,
        )
    }
    if (serverBrowser != null) logger.info("Cloud browser sidecar enabled: {}", browserBaseUrl)
    val browserService = com.minibot.control.tool.CloudBrowserService(
        database.dataSource,
        eventStore,
        server = serverBrowser,
    )
    val todoService = com.minibot.control.tool.CloudTodoService(sessionStore)
    val interactionStore = com.minibot.control.session.CloudInteractionStore(database.dataSource)
    val mediaService = com.minibot.control.tool.CloudMediaService(containerFileService)
    val terminalService = com.minibot.control.tool.CloudTerminalService(
        dockerEngine,
        containerManager,
        workspaceService,
        workspaceContainers,
    )
    val cloudSkills = com.minibot.control.tool.CloudSkillService(promptEnvironment)
    val cloudPromptStore = com.minibot.control.session.CloudPromptStore(promptEnvironment)
    val cloudPromptService = com.minibot.control.session.CloudPromptService(
        catalog = com.minibot.control.session.CloudPromptCatalog(promptEnvironment),
        skills = cloudSkills,
        memories = memoryService,
        agents = cloudAgents,
    )
    val interactionService = com.minibot.control.tool.CloudInteractionService(
        store = interactionStore,
        sessions = sessionStore,
        events = eventStore,
    )
    val approvalService = ApprovalService(
        store = JdbcApprovalStore(database.dataSource),
        events = eventStore,
        parentOf = { sessionId -> sessionStore.findSession(sessionId)?.parentSessionId },
    )
    // 授权规则：工作区 .minibot/permissions.json（与本地同格式）+ profile 家目录的全局规则，
    // 让「始终允许」真正记住，不必每一步都回来弹窗。
    val permissionStore = com.minibot.control.permission.PermissionRuleStore(config.dataDir, workspaceService)
    val permissionEvaluator = com.minibot.control.permission.ToolPermissionEvaluator(permissionStore)
    val permissionService = com.minibot.control.permission.CloudPermissionService(
        store = permissionStore,
        evaluator = permissionEvaluator,
        sessions = sessionStore,
        events = eventStore,
    )
    val rootFiles = ContainerRootFileService(dockerEngine, containerManager)
    val visionService = com.minibot.control.tool.CloudVisionService(
        models = modelService,
        gateway = modelGateway,
        files = containerFileService,
        rootFiles = rootFiles,
        dataDir = config.dataDir,
    )
    // 云端插件：包解到 profile 卷的 .minibot/plugins，进程跑在用户容器里，
    // 因此插件的文件、命令、联网都发生在容器内，与本地容器同一套语义。
    val cloudPluginStore = com.minibot.control.plugin.CloudPluginStore(
        database.dataSource,
        SecretVault(masterKey),
    )
    val cloudPlugins = com.minibot.control.plugin.CloudPluginService(
        engine = dockerEngine,
        containers = containerManager,
        volumes = volumeManager,
        store = cloudPluginStore,
        host = com.minibot.control.plugin.CloudPluginHost(
            containers = containerManager,
            engine = dockerEngine,
            rootFiles = rootFiles,
            store = cloudPluginStore,
            serverName = config.serverName,
            version = BuildInfo.VERSION,
        ),
        serverVersion = BuildInfo.VERSION,
    )
    val toolExecutor = DockerToolExecutor(
        engine = dockerEngine,
        containers = containerManager,
        events = eventStore,
        approvals = approvalService,
        containerFiles = containerFileService,
        dataDir = config.dataDir,
        memories = memoryService,
        subagents = taskService,
        browsers = browserService,
        imageText = imageTextService,
        todos = todoService,
        interactions = interactionService,
        media = mediaService,
        terminals = terminalService,
        workspaces = workspaceService,
        workspaceContainers = workspaceContainers,
        skills = cloudSkills,
        agentDefinitions = cloudAgents,
        permissions = permissionEvaluator,
        visionService = visionService,
        rootFiles = rootFiles,
        plugins = cloudPlugins,
    )
    val contextCompactor = com.minibot.control.session.CloudContextCompactor(
        store = sessionStore,
        models = modelService,
        gateway = modelGateway,
        events = eventStore,
        thresholdPercent = config.compactionThresholdPercent,
        prompts = cloudPromptService,
    )
    val turnScheduler = TurnScheduler(
        store = sessionStore,
        events = eventStore,
        containers = containerManager,
        executor = RealTurnExecutor(
            store = sessionStore,
            events = eventStore,
            models = modelService,
            gateway = modelGateway,
            tools = toolExecutor,
            containerFiles = containerFileService,
            imageText = imageTextService,
            maxModelSteps = config.maxModelSteps,
            memories = memoryService,
            compactor = contextCompactor,
            prompts = cloudPromptService,
            agentDefinitions = cloudAgents,
            plugins = cloudPlugins,
        ),
        // 并发上限不写死：按当前可用内存与排队中最贵的容器档位现算，见 TurnCapacityPlanner。
        containerMemoryMb = { profileId ->
            runCatching { containerManager.get(profileId).profile.resourcePolicy.memoryMb }.getOrNull()
        },
        // 重启后先问容器：上一条命令还在跑就别重跑，否则 git push、rm 会被执行第二遍。
        resumeGuard = { turn, session ->
            runCatching { containerManager.isTurnExecAlive(session.profileId, turn.id) }.getOrDefault(false)
        },
    )
    val sessionService = SessionService(
        store = sessionStore,
        containers = containerManager,
        scheduler = turnScheduler,
        events = eventStore,
        models = modelService,
        approvals = approvalService,
        turnCanceller = turnScheduler,
        workspaces = workspaceService,
        interactions = interactionStore,
    )
    taskService.attach(sessionService)
    turnScheduler.onTurnFinished = { session, turn, status ->
        taskService.onTurnFinished(session, turn, status)
    }
    turnScheduler.approvalStatus = { approvalId -> approvalService.find(approvalId)?.status }
    logger.info(
        "Turn loop limit: maxModelSteps={} (MINIBOT_MAX_MODEL_STEPS)",
        config.maxModelSteps,
    )
    approvalService.onResolved = { approval ->
        if (approval.status in setOf(
                ApprovalStatus.APPROVED,
                ApprovalStatus.DENIED,
                ApprovalStatus.EXPIRED,
            )
        ) {
            val turn = sessionStore.findTurn(approval.turnId)
            if (turn != null && turn.status == TurnStatus.WAITING_APPROVAL) {
                val queued = sessionStore.updateTurnStatus(turn.id, TurnStatus.QUEUED)
                if (queued != null) turnScheduler.enqueue(queued)
            }
        }
    }
    turnScheduler.start()
    approvalService.start()
    runCatching { containerManager.reconcile() }
        .onFailure { logger.warn("Container reconciliation failed; Docker may be unavailable", it) }
    lifecycleReaper.start()

    Runtime.getRuntime().addShutdownHook(
        Thread {
            logger.info("Mini-AIBOT control shutting down")
            runCatching { approvalService.close() }
            runCatching { lifecycleReaper.close() }
            runCatching { turnScheduler.close() }
            runCatching { cloudPlugins.stopAll() }
            runCatching { dockerEngine.close() }
            database.close()
        },
    )

    embeddedServer(
        Netty,
        port = config.port,
        host = config.host,
    ) {
        apiModule(
            config = config,
            store = store,
            pairingService = pairingService,
            containerManager = containerManager,
            deploymentCatalog = deploymentCatalog,
            models = modelService,
            modelGateway = modelGateway,
            approvals = approvalService,
            sessionService = sessionService,
            eventHub = eventHub,
            serverId = serverId,
            serverName = config.serverName,
            version = BuildInfo.VERSION,
            containerFiles = containerFileService,
            workspaceService = workspaceService,
            containerRootFiles = ContainerRootFileService(dockerEngine, containerManager),
            browserRequests = browserService,
            interactions = interactionService,
            workspaceContainers = workspaceContainers,
            skills = cloudSkills,
            promptStore = cloudPromptStore,
            ingressService = ingressService,
            permissions = permissionService,
            plugins = cloudPlugins,
        )
    }.start(wait = true)
}


/**
 * 服务器本地换绑：撤销当前设备并重新生成一次性配对令牌。
 *
 * 不打印旧设备信息，只输出新令牌和新令牌文件路径，避免换绑过程泄露旧凭据。
 */
private fun resetDevice() {
    val config = AppConfig.fromEnv()
    val database = Database(config)
    database.migrate()
    val store = JdbcPairingStore(database.dataSource)
    store.ensureServer(config.serverName, config.timezone)

    val revoked = store.revokeActiveDevice()
    val token = BootstrapToken.reset(config, store)
    println("Reset device: revoked=$revoked")
    println("Bootstrap token: $token")
    println("Token file: ${config.bootstrapTokenFile}")
}
