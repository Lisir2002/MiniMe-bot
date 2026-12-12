package com.minibot.control.config

import java.nio.file.Path
import java.nio.file.Paths

data class AppConfig(
    val host: String,
    val port: Int,
    val databaseUrl: String,
    val databaseUser: String,
    val databasePassword: String,
    val serverName: String,
    val timezone: String,
    val pairingTtlSeconds: Long,
    val bootstrapToken: String?,
    val bootstrapTokenFile: Path,
    val masterKeyPath: Path,
    val dataDir: Path,
    val dockerHost: String,
    val registryHost: String? = null,
    val registryUsername: String? = null,
    val registryToken: String? = null,
    val accessMode: String = "ip",
    val publicUrl: String? = null,
    val domain: String? = null,
    val maxModelSteps: Int = DEFAULT_MAX_MODEL_STEPS,
    /** 上下文压缩触发线：输入预算的百分比，和本地默认 85% 一致。 */
    val compactionThresholdPercent: Int = DEFAULT_COMPACTION_THRESHOLD_PERCENT,
    /** 对外发布地址里展示的主机名；留空时退回 publicUrl 的主机部分。 */
    val ingressHost: String? = null,
    /** 生命周期回收开关：容器孤儿、卷孤儿、到期归档、空闲暂停都由它驱动。 */
    val reaperEnabled: Boolean = true,
    /** 只观察不清理；首次上线先开一天，确认候选集再关。 */
    val reaperDryRun: Boolean = false,
    val reaperIntervalMinutes: Long = 10,
    val reaperIdlePauseMinutes: Long = 120,
    val reaperArchiveRetentionDays: Long = 30,
    val reaperCheckpointRetentionDays: Long = 7,
    val reaperOrphanVolumeRetentionHours: Long = 72,
) {
    companion object {
        /**
         * 单轮对话允许的模型调用轮数。0 表示不设上限——与本地容器的循环保持一致，
         * 需要兜底时用 MINIBOT_MAX_MODEL_STEPS 临时收紧。
         */
        const val DEFAULT_MAX_MODEL_STEPS = 0
        const val MAX_MODEL_STEPS_LIMIT = 1000
        const val DEFAULT_COMPACTION_THRESHOLD_PERCENT = 85

        fun fromEnv(env: Map<String, String> = System.getenv()): AppConfig {
            val dataDir = Paths.get(env["MINIBOT_DATA_DIR"] ?: "/var/lib/minibot")
            return AppConfig(
                host = env["MINIBOT_HOST"] ?: "127.0.0.1",
                port = (env["MINIBOT_PORT"] ?: "8787").toInt(),
                databaseUrl = env["MINIBOT_DB_URL"] ?: "jdbc:postgresql://127.0.0.1:5432/minibot",
                databaseUser = env["MINIBOT_DB_USER"] ?: "minibot",
                databasePassword = env["MINIBOT_DB_PASSWORD"] ?: "",
                serverName = env["MINIBOT_SERVER_NAME"] ?: "Mini-AIBOT Cloud",
                timezone = env["MINIBOT_TIMEZONE"] ?: "Asia/Shanghai",
                pairingTtlSeconds = (env["MINIBOT_PAIRING_TTL_SECONDS"] ?: "3600").toLong(),
                bootstrapToken = env["MINIBOT_BOOTSTRAP_TOKEN"]?.takeIf { it.isNotBlank() },
                bootstrapTokenFile = Paths.get(
                    env["MINIBOT_BOOTSTRAP_TOKEN_FILE"]
                        ?: dataDir.resolve("bootstrap.token").toString()
                ),
                masterKeyPath = Paths.get(
                    env["MINIBOT_MASTER_KEY_PATH"]
                        ?: dataDir.resolve("master.key").toString()
                ),
                dataDir = dataDir,
                dockerHost = env["MINIBOT_DOCKER_HOST"] ?: "unix:///var/run/docker.sock",
                registryHost = env["MINIBOT_REGISTRY_HOST"]?.trim()?.takeIf { it.isNotBlank() },
                registryUsername = env["MINIBOT_REGISTRY_USERNAME"]?.trim()?.takeIf { it.isNotBlank() },
                registryToken = env["MINIBOT_REGISTRY_TOKEN"]?.trim()?.takeIf { it.isNotBlank() },
                accessMode = env["MINIBOT_ACCESS_MODE"]?.trim()?.takeIf { it.isNotBlank() } ?: "ip",
                publicUrl = env["MINIBOT_PUBLIC_URL"]?.trim()?.takeIf { it.isNotBlank() },
                domain = env["MINIBOT_DOMAIN"]?.trim()?.takeIf { it.isNotBlank() },
                maxModelSteps = (env["MINIBOT_MAX_MODEL_STEPS"]?.toIntOrNull()
                    ?: DEFAULT_MAX_MODEL_STEPS).coerceIn(0, MAX_MODEL_STEPS_LIMIT),
                compactionThresholdPercent = (env["MINIBOT_COMPACTION_THRESHOLD_PERCENT"]?.toIntOrNull()
                    ?: DEFAULT_COMPACTION_THRESHOLD_PERCENT).coerceIn(1, 100),
                reaperEnabled = env["MINIBOT_REAPER_ENABLED"]?.toBooleanStrictOrNull() ?: true,
                reaperDryRun = env["MINIBOT_REAPER_DRY_RUN"]?.toBooleanStrictOrNull() ?: false,
                reaperIntervalMinutes = (env["MINIBOT_REAPER_INTERVAL_MINUTES"]?.toLongOrNull() ?: 10)
                    .coerceIn(1, 24 * 60),
                reaperIdlePauseMinutes = (env["MINIBOT_REAPER_IDLE_PAUSE_MINUTES"]?.toLongOrNull() ?: 120)
                    .coerceAtLeast(5),
                reaperArchiveRetentionDays = (env["MINIBOT_REAPER_ARCHIVE_RETENTION_DAYS"]?.toLongOrNull() ?: 30)
                    .coerceAtLeast(1),
                reaperCheckpointRetentionDays = (env["MINIBOT_REAPER_CHECKPOINT_RETENTION_DAYS"]?.toLongOrNull() ?: 7)
                    .coerceAtLeast(1),
                reaperOrphanVolumeRetentionHours = (env["MINIBOT_REAPER_ORPHAN_VOLUME_RETENTION_HOURS"]?.toLongOrNull()
                    ?: 72).coerceAtLeast(1),
                ingressHost = env["MINIBOT_INGRESS_HOST"]?.trim()?.takeIf { it.isNotBlank() }
                    ?: env["MINIBOT_PUBLIC_URL"]?.trim()
                        ?.removePrefix("https://")?.removePrefix("http://")
                        ?.substringBefore("/")
                        ?.takeIf { it.isNotBlank() },
            )
        }
    }
}
