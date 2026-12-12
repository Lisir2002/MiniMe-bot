package com.minibot.control.subagent

import com.minibot.control.session.CloudPromptEnvironment
import com.minibot.control.session.SessionRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * 云端子代理定义目录：全局在 profile 的 `~/.minibot/agents`，项目级在工作区 `.minibot/agents`，
 * 同名项目级优先，启停状态读同目录上一级的 `agents.json`——与本地设置页同一套文件约定，
 * 用户在任一端写的定义，另一端都能直接识别。
 *
 * 定义正文可能被用户频繁改动，扫描结果按目录修改时间做短周期缓存，避免每轮对话都扫盘。
 */
class CloudAgentDefinitionService(
    private val environment: CloudPromptEnvironment,
    private val cacheTtlMs: Long = 15_000L,
) {
    private val logger = LoggerFactory.getLogger(CloudAgentDefinitionService::class.java)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private data class Cached(val at: Long, val items: List<CloudAgentDefinition>)

    private val cache = ConcurrentHashMap<String, Cached>()

    fun list(session: SessionRecord): List<CloudAgentDefinition> =
        list(session.profileId, session.workspaceId)

    fun list(profileId: String, workspaceId: String?): List<CloudAgentDefinition> {
        val key = "$profileId|${workspaceId.orEmpty()}"
        val now = System.currentTimeMillis()
        cache[key]?.takeIf { now - it.at <= cacheTtlMs }?.let { return it.items }

        val globalRoot = runCatching { environment.profileHome(profileId)?.resolve(MINIBOT_DIR)?.resolve(AGENTS_DIR) }.getOrNull()
        val projectRoot = runCatching {
            environment.workspaceRoot(profileId, workspaceId)?.resolve(MINIBOT_DIR)?.resolve(AGENTS_DIR)
        }.getOrNull()
        val disabled = disabledNames(globalRoot, projectRoot)
        val project = scan(projectRoot, CloudAgentDefinition.SCOPE_PROJECT)
        val global = scan(globalRoot, CloudAgentDefinition.SCOPE_GLOBAL)

        val merged = LinkedHashMap<String, CloudAgentDefinition>()
        project.forEach { merged[it.name.lowercase()] = it }
        global.forEach { merged.putIfAbsent(it.name.lowercase(), it) }
        val items = merged.values
            .filterNot { it.name.lowercase() in disabled }
            .sortedBy { it.name.lowercase() }
        cache[key] = Cached(now, items)
        return items
    }

    /** 按名字找已启用定义；找不到返回 null（调用方据此回退成通用子代理）。 */
    fun find(profileId: String, workspaceId: String?, name: String): CloudAgentDefinition? {
        val target = name.trim()
        if (target.isEmpty()) return null
        return list(profileId, workspaceId).firstOrNull { it.name.equals(target, ignoreCase = true) }
    }

    fun find(session: SessionRecord, name: String): CloudAgentDefinition? =
        find(session.profileId, session.workspaceId, name)

    /** 当前会话（含子代理）应使用的定义：非子代理或名字缺失时返回 null。 */
    fun definitionOf(session: SessionRecord): CloudAgentDefinition? {
        if (session.subagentDepth == 0) return null
        val name = session.subagentType?.takeIf { it.isNotBlank() } ?: return null
        return find(session, name)
    }

    /** 主代理提示词里的可派发清单；父会话处于 PLAN 时能力摘要按只读渲染。 */
    fun catalogBlock(profileId: String, workspaceId: String?, parentMode: String?): String {
        val items = list(profileId, workspaceId)
        if (items.isEmpty()) {
            return "- 通用子代理：由 `task` 派发，拥有独立上下文和云端完整工具集；简单或紧密耦合的任务自行完成。"
        }
        val lines = items.joinToString("\n") { it.summaryLine(parentMode) }
        return "- 通用子代理：不指定 `agent` 时使用，继承本会话模型与完整工具集。\n$lines"
    }

    private fun scan(root: Path?, scope: String): List<CloudAgentDefinition> {
        if (root == null || !Files.isDirectory(root)) return emptyList()
        return runCatching {
            Files.newDirectoryStream(root) { it.fileName.toString().endsWith(".md", ignoreCase = true) }
                .use { stream ->
                    stream.mapNotNull { path ->
                        runCatching {
                            val text = Files.readString(path)
                            CloudAgentDefinitionParser.parseText(
                                text = text,
                                fallbackName = path.fileName.toString().substringBeforeLast('.'),
                                scope = scope,
                                filePath = path.toString(),
                            )
                        }.onFailure {
                            logger.warn("解析云端子代理定义失败: {}", path, it)
                        }.getOrNull()
                    }.sortedBy { it.name.lowercase() }
                }
        }.onFailure { logger.warn("扫描云端子代理目录失败: {}", root, it) }
            .getOrDefault(emptyList())
    }

    private fun disabledNames(globalRoot: Path?, projectRoot: Path?): Set<String> {
        fun read(file: Path?): Set<String> {
            if (file == null || !Files.isRegularFile(file)) return emptySet()
            return runCatching {
                val root = json.parseToJsonElement(Files.readString(file)).jsonObject
                (root["disabled"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?.map { it.lowercase() }
                    ?.toSet()
                    ?: emptySet()
            }.onFailure { logger.warn("读取云端子代理启停配置失败: {}", file, it) }
                .getOrDefault(emptySet())
        }
        // 项目级配置只影响项目级定义，这里取并集：任一作用域禁用同名定义即视为禁用，与本地一致。
        return read(globalRoot?.parent?.resolve(CONFIG_FILE)) + read(projectRoot?.parent?.resolve(CONFIG_FILE))
    }

    private companion object {
        const val MINIBOT_DIR = ".minibot"
        const val AGENTS_DIR = "agents"
        const val CONFIG_FILE = "agents.json"
    }
}
