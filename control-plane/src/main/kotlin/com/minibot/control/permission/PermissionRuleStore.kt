package com.minibot.control.permission

import com.minibot.control.container.WorkspaceService
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 授权规则的落盘与读取，路径规则刻意与本地一致：
 *
 * - 项目级：`<工作区>/.minibot/permissions.json`（容器内即 `/workspace/.minibot/permissions.json`）
 * - 全局级：`<dataDir>/volumes/<profileId>/home/.minibot/permissions.json`
 *   （工作区容器不挂载 profile 家目录，模型看不到也改不了）
 *
 * 读不做缓存：文件通常不足 1KB，一次工具调用读一次比维护失效逻辑更可靠，
 * 也让「用户在本地改完同步上来」这种外部修改立刻生效。
 */
class PermissionRuleStore(
    private val dataDir: Path,
    private val workspaces: WorkspaceService,
) {
    private val logger = LoggerFactory.getLogger(PermissionRuleStore::class.java)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun workspaceFile(profileId: String, workspaceId: String): Path? = runCatching {
        val workspace = workspaces.resolve(profileId, workspaceId)
        workspaces.hostDir(profileId, workspace)
            .resolve(MINIBOT_DIR)
            .resolve(FILE_NAME)
    }.onFailure {
        logger.warn("定位工作区授权文件失败: profile={} workspace={} err={}", profileId, workspaceId, it.message)
    }.getOrNull()

    fun globalFile(profileId: String): Path =
        dataDir.resolve("volumes").resolve(profileId).resolve("home").resolve(MINIBOT_DIR).resolve(FILE_NAME)

    fun loadAll(profileId: String, workspaceId: String?): List<ScopedRule> =
        buildList {
            workspaceId?.let { id -> workspaceFile(profileId, id)?.let { addAll(read(it, RuleScope.WORKSPACE)) } }
            addAll(read(globalFile(profileId), RuleScope.GLOBAL))
        }.distinctBy { it.scope to it.rule.compact to it.rule.decision }

    private fun read(file: Path, scope: RuleScope): List<ScopedRule> {
        if (!Files.isRegularFile(file)) return emptyList()
        return runCatching {
            val text = Files.readString(file)
            if (text.isBlank()) return emptyList()
            json.decodeFromString<PermissionFile>(text).toRules().map { ScopedRule(scope, it) }
        }.onFailure {
            logger.warn("读取授权文件失败，按空规则处理: file={} err={}", file, it.message)
        }.getOrDefault(emptyList())
    }

    /**
     * 追加规则；已存在的同工具同模式同判定不重复写。
     *
     * @return 真正新增的规则（用于回显「已记住哪几条」）。
     */
    fun remember(
        profileId: String,
        workspaceId: String?,
        scope: RuleScope,
        rules: List<CloudRule>,
    ): List<CloudRule> {
        if (rules.isEmpty()) return emptyList()
        val file = fileFor(profileId, workspaceId, scope) ?: return emptyList()
        val current = read(file, scope).map { it.rule }
        val merged = current.toMutableList()
        val added = mutableListOf<CloudRule>()
        rules.forEach { rule ->
            if (merged.none { it.compact == rule.compact && it.decision == rule.decision }) {
                merged += rule
                added += rule
            }
        }
        if (added.isEmpty()) return emptyList()
        write(file, PermissionFile.of(merged))
        return added
    }

    fun revoke(profileId: String, workspaceId: String?, scope: RuleScope, compact: String): Boolean {
        val file = fileFor(profileId, workspaceId, scope) ?: return false
        val current = read(file, scope).map { it.rule }
        val kept = current.filterNot { it.compact == compact }
        if (kept.size == current.size) return false
        write(file, PermissionFile.of(kept))
        return true
    }

    private fun fileFor(profileId: String, workspaceId: String?, scope: RuleScope): Path? = when (scope) {
        RuleScope.WORKSPACE -> workspaceId?.let { workspaceFile(profileId, it) }
        RuleScope.GLOBAL -> globalFile(profileId)
    }

    private fun write(file: Path, content: PermissionFile) {
        Files.createDirectories(file.parent)
        val temp = Files.createTempFile(file.parent, ".permissions-", ".tmp")
        try {
            Files.writeString(temp, json.encodeToString(content))
            runCatching { Files.setPosixFilePermissions(temp, POSIX_FILE_MODE) }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private companion object {
        const val MINIBOT_DIR = ".minibot"
        const val FILE_NAME = "permissions.json"

        /** 与容器内用户可读；写成 600 会让容器里的工具读不到自己的规则。 */
        val POSIX_FILE_MODE = java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--")
    }
}
