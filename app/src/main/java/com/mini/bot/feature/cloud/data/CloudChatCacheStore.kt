package com.mini.bot.feature.cloud.data

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 云端会话的本地投影缓存。
 *
 * 只缓存「已经按 seq 完整折叠过的界面条目」和游标，不缓存原始事件；服务端仍是唯一权威，
 * 切回会话时用它先出画面，再从 [lastSeq] 续读增量。缓存带服务端地址和结构版本，
 * 换服务器或升级结构后直接失效，避免把旧站点的内容混进来。
 */
@Serializable
data class CloudChatCache(
    val version: Int = CACHE_VERSION,
    val endpoint: String = "",
    val session: CloudSessionSummary,
    val lastSeq: Long = 0,
    val items: List<CloudChatItem> = emptyList(),
    val running: Boolean = false,
    /** 还在跑的轮次 id：只靠缓存恢复时也能按「停止」把它停下来。 */
    val runningTurnId: String? = null,
    /** 会话的模型绑定，冷启动切工作区时可复用，避免新会话没有可用模型。 */
    val modelBindingId: String? = null,
    /** 会话选中的本地提供商；冷启动后用于精确回显，避免同名模型选错提供商。 */
    val selectedProviderId: String? = null,
    val pendingApproval: CloudPendingApproval? = null,
    /** 云端会话待办快照；切回会话时先显示，再由快照/事件刷新。 */
    val todos: List<CloudTodoItem> = emptyList(),
    /** 缓存写入时刻，用于跨会话清理和排查。 */
    val updatedAt: Long = 0,
)

const val CACHE_VERSION = 1

class CloudChatCacheStore(context: Context) {
    private val root = File(context.filesDir, "cloud-chat-cache")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    suspend fun read(sessionId: String, endpoint: String): CloudChatCache? = withContext(Dispatchers.IO) {
        val file = fileFor(sessionId)
        if (!file.isFile || file.length() > MAX_CACHE_FILE_BYTES) return@withContext null
        runCatching {
            val cache = json.decodeFromString(CloudChatCache.serializer(), file.readText())
            if (cache.version != CACHE_VERSION || cache.endpoint != endpoint || cache.session.id != sessionId) {
                file.delete()
                return@withContext null
            }
            cache
        }.onFailure { file.delete() }.getOrNull()
    }

    suspend fun write(cache: CloudChatCache) = withContext(Dispatchers.IO) {
        if (!root.exists() && !root.mkdirs()) return@withContext
        val payload = json.encodeToString(CloudChatCache.serializer(), cache)
        if (payload.toByteArray().size > MAX_CACHE_FILE_BYTES) {
            // 超大会话不落盘，宁可下次完整回放，也不把磁盘写爆。
            fileFor(cache.session.id).delete()
            return@withContext
        }
        val target = fileFor(cache.session.id)
        val temp = File(target.parentFile, "${target.name}.tmp")
        runCatching {
            temp.writeText(payload)
            if (target.exists()) target.delete()
            temp.renameTo(target)
        }.onFailure { runCatching { temp.delete() } }
        pruneLocked()
    }

    suspend fun delete(sessionId: String) = withContext(Dispatchers.IO) {
        fileFor(sessionId).delete()
    }

    /** 限制会话数与总占用：按最后写入时间淘汰最旧的，正在用的当前会话由调用方负责保留。 */
    private fun pruneLocked() {
        val files = root.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        var total = files.sumOf { it.length() }
        files.drop(MAX_CACHE_SESSIONS).forEach { stale ->
            total -= stale.length()
            stale.delete()
        }
        for (file in files.take(MAX_CACHE_SESSIONS)) {
            if (total <= MAX_CACHE_TOTAL_BYTES) break
            total -= file.length()
            file.delete()
        }
    }

    private fun fileFor(sessionId: String): File {
        val safe = sessionId.replace(Regex("[^0-9a-zA-Z_-]"), "_").take(80)
        return File(root, "$safe.json")
    }

    private companion object {
        const val MAX_CACHE_FILE_BYTES = 24L * 1024 * 1024
        const val MAX_CACHE_TOTAL_BYTES = 160L * 1024 * 1024
        const val MAX_CACHE_SESSIONS = 30
    }
}
