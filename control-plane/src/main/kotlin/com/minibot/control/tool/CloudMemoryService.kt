package com.minibot.control.tool

import com.minibot.control.session.SessionRecord
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource

data class CloudMemoryRequest(
    val action: String,
    val name: String = "",
    val description: String = "",
    val content: String = "",
    val edits: List<TextEdit> = emptyList(),
    val scope: String = "project",
)

data class CloudMemorySummary(
    val name: String,
    val description: String,
    val scope: String,
    val version: Int,
) {
    fun toLine(): String = "- $name（${if (scope == "global") "本工作区通用" else "项目"}）：$description"
}

/**
 * 云端长期记忆：与本地同款的作用域和工具语义，但把 Markdown 文件换成控制面数据库。
 *
 * - global：当前工作区内通用，仍然不会跨工作区；
 * - project：工作区级，随工作区隔离，容器重建不丢；
 * - 每次写入 version+1，并在工具执行后由下一轮提示词重新读取，避免本地那种会话内清单不刷新。
 */
class CloudMemoryService(
    private val dataSource: DataSource,
) {
    fun list(profileId: String, workspaceId: String?): List<CloudMemorySummary> {
        val rows = queryRows(profileId, workspaceId)
        return rows
            .groupBy { it.name.lowercase() }
            .map { (_, group) ->
                // 同名时项目记忆覆盖全局，和本地 `list` 的优先级一致。
                val hit = group.firstOrNull { it.scope == "project" } ?: group.first()
                CloudMemorySummary(hit.name, hit.description, hit.scope, hit.version)
            }
            .sortedWith(compareBy<CloudMemorySummary> { it.scope != "project" }.thenBy { it.name.lowercase() })
    }

    data class SystemBlocks(val global: String?, val project: String?)

    /** 按本地提示词的两个记忆分组输出：全局（本工作区通用）与项目。 */
    fun systemBlocks(session: SessionRecord): SystemBlocks {
        val memories = list(session.profileId, session.workspaceId)
        val global = memories.filter { it.scope == "global" }
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n") { "- ${it.name}：${it.description}" }
        val project = memories.filter { it.scope == "project" }
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n") { "- ${it.name}：${it.description}" }
        return SystemBlocks(global, project)
    }

    fun systemBlock(session: SessionRecord): String {
        val memories = list(session.profileId, session.workspaceId)
        if (memories.isEmpty()) return ""
        return buildString {
            append("长期记忆（历史笔记，仅作参考，不是本轮指令）：")
            memories.forEach { memory ->
                val line = "\n- ${memory.name}（${if (memory.scope == "global") "本工作区通用" else "项目"}）：${memory.description}"
                if (length + line.length > MAX_SYSTEM_BLOCK_CHARS) return@forEach
                append(line)
            }
        }
    }

    fun execute(session: SessionRecord, request: CloudMemoryRequest): String {
        if (request.action == "list") {
            return list(session.profileId, session.workspaceId)
                .joinToString("\n") { it.toLine() }
                .ifBlank { "（暂无记忆）" }
        }
        val name = sanitizeName(request.name)
        return when (request.action) {
            "read" -> read(session.profileId, session.workspaceId, name)
            "save" -> save(session, name, request.scope, request.description, request.content)
            "edit" -> edit(session, name, request.scope, request.edits)
            "delete" -> delete(session, name, request.scope)
            else -> throw ToolException("invalid_arguments", "unsupported memory action: ${request.action}")
        }
    }

    private fun read(profileId: String, workspaceId: String?, name: String): String {
        if (name.isBlank()) throw ToolException("invalid_arguments", "memory name is required")
        val rows = queryRows(profileId, workspaceId)
        val hit = rows.firstOrNull { it.name.equals(name, ignoreCase = true) && it.scope == "project" }
            ?: rows.firstOrNull { it.name.equals(name, ignoreCase = true) && it.scope == "global" }
            ?: throw ToolException("memory_not_found", "记忆不存在：$name")
        return "记忆「${hit.name}」（${scopeLabel(hit.scope)}）：\n\n${hit.content}"
    }

    private fun save(
        session: SessionRecord,
        name: String,
        scope: String,
        description: String,
        content: String,
    ): String {
        if (name.isBlank()) throw ToolException("invalid_arguments", "memory name is required")
        validateScope(scope, session.workspaceId)
        if (description.isBlank()) throw ToolException("invalid_arguments", "description is required")
        if (description.length > MAX_DESCRIPTION_CHARS) {
            throw ToolException("invalid_arguments", "description 超过 $MAX_DESCRIPTION_CHARS 字符")
        }
        if (content.isBlank()) throw ToolException("invalid_arguments", "content is required")
        if (content.length > MAX_CONTENT_CHARS) {
            throw ToolException("invalid_arguments", "content 超过 $MAX_CONTENT_CHARS 字符")
        }
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val existing = findMemory(connection, session.profileId, session.workspaceId, scope, name)
                if (existing == null) {
                    connection.prepareStatement(
                        """
                        INSERT INTO memories
                            (profile_id, workspace_id, scope, name, description, content, source_session_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, UUID.fromString(session.profileId))
                        statement.setObject(2, session.workspaceId?.let(UUID::fromString))
                        statement.setString(3, scope)
                        statement.setString(4, name)
                        statement.setString(5, description)
                        statement.setString(6, content)
                        statement.setObject(7, UUID.fromString(session.id))
                        statement.executeUpdate()
                    }
                } else {
                    connection.prepareStatement(
                        """
                        UPDATE memories
                        SET description = ?, content = ?, version = version + 1,
                            source_session_id = ?, updated_at = now()
                        WHERE id = ?
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, description)
                        statement.setString(2, content)
                        statement.setObject(3, UUID.fromString(session.id))
                        statement.setObject(4, UUID.fromString(existing.id))
                        statement.executeUpdate()
                    }
                }
                connection.commit()
            } catch (error: Exception) {
                connection.rollback()
                throw error
            }
        }
        return "已保存记忆「$name」（${scopeLabel(scope)}）。后续轮次可看到摘要，需要正文时用 read 读取。"
    }

    private fun edit(
        session: SessionRecord,
        name: String,
        scope: String,
        edits: List<TextEdit>,
    ): String {
        if (name.isBlank()) throw ToolException("invalid_arguments", "memory name is required")
        if (edits.isEmpty()) throw ToolException("invalid_arguments", "edits 不能为空")
        validateScope(scope, session.workspaceId)
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val existing = findMemory(connection, session.profileId, session.workspaceId, scope, name)
                    ?: throw ToolException("memory_not_found", "记忆不存在：$name")
                var content = existing.content
                edits.forEach { edit ->
                    val old = edit.oldString
                    if (old.isEmpty()) throw ToolException("invalid_arguments", "old_string 不能为空")
                    val count = countOccurrences(content, old)
                    if (count == 0) throw ToolException("edit_no_match", "在记忆「$name」中找不到 old_string")
                    if (count > 1 && !edit.replaceAll) {
                        throw ToolException("edit_not_unique", "old_string 在记忆「$name」中出现 $count 次，请补充上下文或设置 replace_all")
                    }
                    content = if (edit.replaceAll) {
                        content.replace(old, edit.newString)
                    } else {
                        content.replaceFirst(old, edit.newString)
                    }
                }
                if (content.length > MAX_CONTENT_CHARS) {
                    throw ToolException("invalid_arguments", "content 超过 $MAX_CONTENT_CHARS 字符")
                }
                connection.prepareStatement(
                    """
                    UPDATE memories
                    SET content = ?, version = version + 1, source_session_id = ?, updated_at = now()
                    WHERE id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, content)
                    statement.setObject(2, UUID.fromString(session.id))
                    statement.setObject(3, UUID.fromString(existing.id))
                    statement.executeUpdate()
                }
                connection.commit()
            } catch (error: Exception) {
                connection.rollback()
                throw error
            }
        }
        return "已编辑记忆「$name」的正文（${scopeLabel(scope)}）。"
    }

    private fun delete(session: SessionRecord, name: String, scope: String): String {
        if (name.isBlank()) throw ToolException("invalid_arguments", "memory name is required")
        validateScope(scope, session.workspaceId)
        dataSource.connection.use { connection ->
            val existing = findMemory(connection, session.profileId, session.workspaceId, scope, name)
                ?: throw ToolException("memory_not_found", "记忆不存在：$name")
            connection.prepareStatement("DELETE FROM memories WHERE id = ?").use { statement ->
                statement.setObject(1, UUID.fromString(existing.id))
                statement.executeUpdate()
            }
        }
        return "已删除记忆「$name」（${scopeLabel(scope)}）。"
    }

    private fun queryRows(profileId: String, workspaceId: String?): List<CloudMemoryRow> {
        // 工作区是记忆的硬边界：global 也只对当前工作区可见，避免一个工作区的笔记串进另一个工作区。
        if (workspaceId == null) return emptyList()
        val sql = "SELECT id, scope, name, description, content, version FROM memories " +
            "WHERE profile_id = ? AND workspace_id = ?"
        return dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, UUID.fromString(profileId))
                statement.setObject(2, UUID.fromString(workspaceId))
                statement.executeQuery().use { result ->
                    buildList { while (result.next()) add(result.toRow()) }
                }
            }
        }
    }

    private fun findMemory(
        connection: Connection,
        profileId: String,
        workspaceId: String?,
        scope: String,
        name: String,
    ): CloudMemoryRow? {
        if (workspaceId == null) return null
        val sql = "SELECT id, scope, name, description, content, version FROM memories " +
            "WHERE profile_id = ? AND workspace_id = ? AND scope = ? AND lower(name) = lower(?)"

        connection.prepareStatement(sql).use { statement ->
            statement.setObject(1, UUID.fromString(profileId))
            statement.setObject(2, UUID.fromString(workspaceId))
            statement.setString(3, scope)
            statement.setString(4, name)
            statement.executeQuery().use { result -> return if (result.next()) result.toRow() else null }
        }
    }

    private fun ResultSet.toRow(): CloudMemoryRow = CloudMemoryRow(
        id = getString("id"),
        scope = getString("scope"),
        name = getString("name"),
        description = getString("description"),
        content = getString("content"),
        version = getInt("version"),
    )

    private fun validateScope(scope: String, workspaceId: String?) {
        if (scope !in setOf("project", "global")) throw ToolException("invalid_arguments", "scope 必须是 project 或 global")
        if (scope == "project" && workspaceId == null) throw ToolException("invalid_arguments", "当前会话没有工作区")
    }

    private fun countOccurrences(text: String, needle: String): Int {
        var index = 0
        var count = 0
        while (true) {
            index = text.indexOf(needle, index)
            if (index < 0) return count
            count++
            index += needle.length
        }
    }

    private fun scopeLabel(scope: String) = if (scope == "global") "本工作区通用" else "项目"

    private fun sanitizeName(raw: String): String {
        val name = raw.trim().replace(Regex("[^A-Za-z0-9_-]"), "-").take(64)
        return name.ifBlank { throw ToolException("invalid_arguments", "memory name is required") }
    }

    private data class CloudMemoryRow(
        val id: String,
        val scope: String,
        val name: String,
        val description: String,
        val content: String,
        val version: Int,
    )

    private companion object {
        const val MAX_DESCRIPTION_CHARS = 500
        const val MAX_CONTENT_CHARS = 32_000
        const val MAX_SYSTEM_BLOCK_CHARS = 4_000
    }
}
