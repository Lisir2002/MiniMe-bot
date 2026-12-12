package com.minibot.control.container

import java.sql.Connection
import java.time.Instant
import javax.sql.DataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * 回收器的运行参数。
 *
 * [dryRun] 默认开启：第一版先只看不动手，日志里能看到"如果真跑会删哪些"，确认候选集干净
 * 之后再关掉。误删一个用户的卷是不可接受的，宁可多观察一轮。
 */
data class ReaperConfig(
    val enabled: Boolean = true,
    val dryRun: Boolean = false,
    val intervalMinutes: Long = 10,
    /** 多久没活动算空闲；默认两小时，够覆盖一次午休。 */
    val idlePauseMinutes: Long = 120,
    /** 归档后保留天数；到期由回收器真正销毁。 */
    val archiveRetentionDays: Long = 30,
    /** 回合检查点保留天数；终态回合的检查点只用于排查，不需要长期保留。 */
    val checkpointRetentionDays: Long = 7,
    /** 隔离区的卷目录保留小时数。 */
    val orphanVolumeRetentionHours: Long = 72,
) {
    companion object {
        /** 孤儿目录超过这个数量时只告警不动手：通常是数据源异常导致"看起来全都没主"。 */
        const val ORPHAN_SAFETY_THRESHOLD = 20
    }
}

/** 一轮回收的结果，写日志和排查都靠它。 */
data class ReaperReport(
    val dryRun: Boolean,
    val scannedContainers: Int = 0,
    val orphanContainers: Int = 0,
    val orphanVolumes: Int = 0,
    val purgedOrphanVolumes: Int = 0,
    val expiredArchives: Int = 0,
    val pausedContainers: Int = 0,
    val prunedCheckpoints: Int = 0,
    val expiredLeases: Int = 0,
    val skipped: Boolean = false,
    val warnings: List<String> = emptyList(),
) {
    fun summary(): String = buildString {
        append("dryRun=").append(dryRun)
        append(" scanned=").append(scannedContainers)
        append(" orphanContainers=").append(orphanContainers)
        append(" orphanVolumes=").append(orphanVolumes)
        append(" purgedVolumes=").append(purgedOrphanVolumes)
        append(" expiredArchives=").append(expiredArchives)
        append(" paused=").append(pausedContainers)
        append(" prunedCheckpoints=").append(prunedCheckpoints)
        append(" expiredLeases=").append(expiredLeases)
        if (skipped) append(" skipped=true")
    }
}

/**
 * 生命周期回收器：把"记录说存在"和"机器上真的存在"对齐，并清掉没人认领的残留。
 *
 * 三件事分开做，任何一段失败都不影响其他段：
 * 1. 容器对账：本机上带托管标签、但库里已经没有对应 profile 的容器，停掉并删除；
 * 2. 卷对账：`volumes/` 下没有 profile 记录的目录，挪进隔离区，留存几天后清理；
 * 3. 到期处理：归档超过保留期的容器销毁、空闲容器暂停、陈旧检查点与过期租约清理。
 *
 * 多实例部署时靠一条 advisory lock 保证同一时刻只有一个实例在扫，避免两台机器互相删对方
 * 正在用的容器。
 */
class LifecycleReaper(
    private val store: ContainerStore,
    private val engine: DockerEngine,
    private val volumes: VolumeManager,
    private val containers: ContainerService,
    private val dataSource: DataSource,
    private val serverId: String,
    private val config: ReaperConfig = ReaperConfig(),
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(LifecycleReaper::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    fun start() {
        if (!config.enabled || job != null) return
        job = scope.launch {
            while (isActive) {
                runCatching { sweep() }
                    .onFailure { logger.warn("Lifecycle sweep failed", it) }
                delay(config.intervalMinutes.coerceAtLeast(1) * 60_000L)
            }
        }
    }

    /** 跑一轮回收；拿不到全局锁时直接跳过，说明另一个实例正在扫。 */
    fun sweep(): ReaperReport {
        if (!config.enabled) return ReaperReport(dryRun = config.dryRun, skipped = true)
        return withGlobalLock { runSweep() }
            ?: ReaperReport(dryRun = config.dryRun, skipped = true)
    }

    private fun runSweep(): ReaperReport {
        val warnings = mutableListOf<String>()
        val profiles = runCatching { store.listProfiles() }
            .getOrElse {
                warnings += "无法读取容器列表：${it.message.orEmpty()}"
                emptyList()
            }
        val known = profiles.associateBy { it.id }
        val now = Instant.now()

        val containerPart = reconcileContainers(known, warnings)
        val volumePart = reconcileVolumes(known.keys, now, warnings)
        val expiredArchives = purgeExpiredArchives(profiles, warnings)
        val paused = pauseIdleContainers(now, warnings)
        val prunedCheckpoints = pruneCheckpoints(now, warnings)
        val expiredLeases = pruneExpiredLeases(warnings)

        val report = ReaperReport(
            dryRun = config.dryRun,
            scannedContainers = containerPart.first,
            orphanContainers = containerPart.second,
            orphanVolumes = volumePart.first,
            purgedOrphanVolumes = volumePart.second,
            expiredArchives = expiredArchives,
            pausedContainers = paused,
            prunedCheckpoints = prunedCheckpoints,
            expiredLeases = expiredLeases,
            warnings = warnings,
        )
        if (report.orphanContainers > 0 || report.orphanVolumes > 0 || report.pausedContainers > 0) {
            logger.info("Lifecycle sweep: {}", report.summary())
        } else {
            logger.debug("Lifecycle sweep: {}", report.summary())
        }
        report.warnings.forEach { logger.warn("Lifecycle sweep warning: {}", it) }
        return report
    }

    /** 返回 (扫描数量, 孤儿数量)。只处理本机容器：别的机器上的容器不归这里管。 */
    private fun reconcileContainers(known: Map<String, ContainerProfile>, warnings: MutableList<String>): Pair<Int, Int> {
        val containers = runCatching { engine.listManagedContainers(LABEL_MANAGED, "true") }
            .getOrElse {
                warnings += "无法列出托管容器：${it.message.orEmpty()}"
                return 0 to 0
            }
        val mine = containers.filter { state ->
            val server = state.labels[LABEL_SERVER]
            server == null || server == serverId
        }
        val orphans = mine.filter { state ->
            val profileId = state.labels[LABEL_PROFILE]
            profileId == null || !known.containsKey(profileId)
        }
        orphans.forEach { state ->
            val profileId = state.labels[LABEL_PROFILE] ?: "<无标签>"
            if (config.dryRun) {
                logger.info("Dry run: would remove orphan container {} (profile={})", state.id, profileId)
                return@forEach
            }
            runCatching { engine.stopContainer(state.id) }
            runCatching { engine.removeContainer(state.id, removeVolumes = false) }
                .onFailure { warnings += "删除孤儿容器 ${state.id} 失败：${it.message.orEmpty()}" }
        }
        return mine.size to orphans.size
    }

    /** 返回 (孤儿目录数量, 清理掉的隔离区目录数量)。 */
    private fun reconcileVolumes(
        knownIds: Set<String>,
        now: Instant,
        warnings: MutableList<String>,
    ): Pair<Int, Int> {
        val onDisk = volumes.listProfileIds()
        val orphans = onDisk - knownIds
        // 库里的记录一条都没有、磁盘上却全是目录，通常是数据源没连上，不是真的全成了孤儿。
        if (orphans.isNotEmpty() && knownIds.isEmpty()) {
            warnings += "容器记录为空，跳过卷回收（避免数据源异常导致误判）"
        } else if (orphans.size > ReaperConfig.ORPHAN_SAFETY_THRESHOLD) {
            warnings += "孤儿卷数量 ${orphans.size} 超过安全阈值，本轮只记录不处理"
        } else {
            val stamp = now.toString().replace(":", "").replace("-", "").take(14)
            orphans.forEach { profileId ->
                if (config.dryRun) {
                    logger.info("Dry run: would archive orphan volume {}", profileId)
                    return@forEach
                }
                runCatching { volumes.archiveOrphan(profileId, stamp) }
                    .onFailure { warnings += "隔离孤儿卷 $profileId 失败：${it.message.orEmpty()}" }
            }
        }

        val cutoff = now.minusSeconds(config.orphanVolumeRetentionHours * 3600).toEpochMilli()
        val purged = if (config.dryRun) 0 else volumes.purgeOrphanArchives(cutoff)
        return orphans.size to purged
    }

    private fun purgeExpiredArchives(profiles: List<ContainerProfile>, warnings: MutableList<String>): Int {
        val cutoff = Instant.now().minusSeconds(config.archiveRetentionDays * 86_400)
        val expired = profiles.filter { profile ->
            val archivedAt = profile.archivedAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
            archivedAt != null && archivedAt.isBefore(cutoff)
        }
        expired.forEach { profile ->
            if (config.dryRun) {
                logger.info("Dry run: would purge expired archive {} ({})", profile.id, profile.name)
                return@forEach
            }
            // 保留期到期属于系统行为，不需要用户再确认一次名字。
            runCatching { containers.purge(profile.id, confirmName = profile.name) }
                .onFailure { warnings += "销毁到期归档 ${profile.id} 失败：${it.message.orEmpty()}" }
        }
        return expired.size
    }

    private fun pauseIdleContainers(now: Instant, warnings: MutableList<String>): Int {
        val idleSince = now.minusSeconds(config.idlePauseMinutes * 60)
        val candidates = runCatching { queryIdleProfiles(idleSince.toString()) }
            .getOrElse {
                warnings += "查询空闲容器失败：${it.message.orEmpty()}"
                return 0
            }
        var paused = 0
        candidates.forEach { profileId ->
            if (config.dryRun) {
                logger.info("Dry run: would pause idle container {}", profileId)
                paused += 1
                return@forEach
            }
            val done = runCatching { containers.pauseIdle(profileId, idleSince.toString()) }
                .getOrElse {
                    warnings += "暂停空闲容器 $profileId 失败：${it.message.orEmpty()}"
                    false
                }
            if (done) paused += 1
        }
        return paused
    }

    /**
     * 空闲候选：运行中、未固定、未归档，最近活动早于阈值，且没有正在跑的回合。
     *
     * 有回合在跑就一定不能停：中途停容器会让工具调用失败，用户看到的是一轮对话莫名报错。
     */
    private fun queryIdleProfiles(idleSince: String): List<String> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT i.profile_id::text AS profile_id
                FROM container_instances i
                JOIN container_profiles p ON p.id = i.profile_id
                WHERE i.phase = 'RUNNING'
                  AND i.pinned = false
                  AND p.archived_at IS NULL
                  AND COALESCE(i.last_activity_at, i.updated_at) < ?::timestamptz
                  AND NOT EXISTS (
                      SELECT 1 FROM turns t
                      JOIN sessions s ON s.id = t.session_id
                      WHERE s.profile_id = i.profile_id
                        AND t.status IN ('QUEUED','WAITING_RUNTIME','RUNNING','WAITING_APPROVAL')
                  )
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, idleSince)
                statement.executeQuery().use { result ->
                    val ids = mutableListOf<String>()
                    while (result.next()) ids += result.getString("profile_id")
                    return ids
                }
            }
        }
    }

    private fun pruneCheckpoints(now: Instant, warnings: MutableList<String>): Int {
        val cutoff = now.minusSeconds(config.checkpointRetentionDays * 86_400)
        return runCatching {
            dataSource.connection.use { connection ->
                if (config.dryRun) {
                    connection.prepareStatement(
                        """
                        SELECT count(*) FROM turn_checkpoints c
                        JOIN turns t ON t.id = c.turn_id
                        WHERE t.status IN ('COMPLETED','FAILED','INTERRUPTED','CANCELLED')
                          AND c.updated_at < ?::timestamptz
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, cutoff.toString())
                        statement.executeQuery().use { result ->
                            if (result.next()) result.getInt(1) else 0
                        }
                    }
                } else {
                    connection.prepareStatement(
                        """
                        DELETE FROM turn_checkpoints c
                        USING turns t
                        WHERE c.turn_id = t.id
                          AND t.status IN ('COMPLETED','FAILED','INTERRUPTED','CANCELLED')
                          AND c.updated_at < ?::timestamptz
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, cutoff.toString())
                        statement.executeUpdate()
                    }
                }
            }
        }.getOrElse {
            warnings += "清理回合检查点失败：${it.message.orEmpty()}"
            0
        }
    }

    private fun pruneExpiredLeases(warnings: MutableList<String>): Int {
        return runCatching {
            if (config.dryRun) {
                dataSource.connection.use { connection ->
                    connection.prepareStatement("SELECT count(*) FROM turn_leases WHERE expires_at < now()").use { statement ->
                        statement.executeQuery().use { result -> if (result.next()) result.getInt(1) else 0 }
                    }
                }
            } else dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM turn_leases WHERE expires_at < now()").use { it.executeUpdate() }
            }
        }.getOrElse {
            warnings += "清理过期租约失败：${it.message.orEmpty()}"
            0
        }
    }

    /** 全局单飞：拿不到锁说明另一个实例正在扫，本轮直接跳过。 */
    private fun <T> withGlobalLock(block: () -> T): T? {
        return runCatching {
            dataSource.connection.use { connection ->
                if (!tryLock(connection)) return null
                try {
                    block()
                } finally {
                    releaseLock(connection)
                }
            }
        }.getOrElse {
            logger.warn("Lifecycle sweep skipped: cannot acquire global lock", it)
            null
        }
    }

    private fun tryLock(connection: Connection): Boolean {
        connection.prepareStatement("SELECT pg_try_advisory_lock(?)").use { statement ->
            statement.setLong(1, ADVISORY_LOCK_KEY)
            statement.executeQuery().use { result -> return result.next() && result.getBoolean(1) }
        }
    }

    private fun releaseLock(connection: Connection) {
        runCatching {
            connection.prepareStatement("SELECT pg_advisory_unlock(?)").use { statement ->
                statement.setLong(1, ADVISORY_LOCK_KEY)
                statement.execute()
            }
        }
    }

    override fun close() {
        job?.cancel()
        job = null
    }

    private companion object {
        const val LABEL_MANAGED = "minibot.managed"
        const val LABEL_PROFILE = "minibot.profile"
        const val LABEL_SERVER = "minibot.server"

        /** 固定的 advisory lock 键，取一个不易与业务键冲突的常量。 */
        const val ADVISORY_LOCK_KEY = 7_105_331_001L
    }
}
