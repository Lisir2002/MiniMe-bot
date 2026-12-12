package com.minibot.control.tool

import java.util.concurrent.ConcurrentHashMap

/**
 * 按会话记录「这个会话最后一次看到的文件指纹」，用于写前版本校验。
 *
 * ### 为什么需要
 *
 * 容器级写锁只覆盖同一时刻的并发：A 写完释放，B 再拿锁写的是 B 手上那份过期内容。
 * 因为模型读文件到真正写文件之间隔着几秒到几分钟的推理与工具往返，期间文件可能已被
 * 另一个会话、用户编辑器或容器内命令改过。锁拦不住这种跨时刻的覆盖，只有内容比对能。
 *
 * ### 协议
 *
 * - 读：readFile 成功后记录当前指纹。
 * - 写：writeFile 前比对记录与当前指纹，不一致就拒绝，让模型重新读一次再写。
 * - 没读过就写：放行。新文件、整段重写等场景模型不会先读，一律拒绝会打断正常流程。
 * - 写完：刷新指纹，同会话连续写同一个文件不会被自己判成冲突。
 *
 * ### 隔离与容量
 *
 * 按会话分桶：会话 A 读过的版本对会话 B 没有意义。每会话最多保留 [MAX_ENTRIES_PER_SESSION]
 * 条并按访问序淘汰，长期会话不会把内存吃光；被淘汰的文件退化成「没读过就写」的放行语义，
 * 而不是误报冲突。
 */
class CloudFileVersions(
    private val maxEntriesPerSession: Int = MAX_ENTRIES_PER_SESSION,
) {
    private val sessions = ConcurrentHashMap<String, MutableMap<String, String>>()

    fun record(sessionId: String?, path: String?, fingerprint: String?) {
        val sid = sessionId?.trim().orEmpty()
        val key = path?.trim().orEmpty()
        val value = fingerprint?.trim().orEmpty()
        if (sid.isEmpty() || key.isEmpty() || value.isEmpty()) return
        val map = sessions.computeIfAbsent(sid) { newSessionMap() }
        synchronized(map) { map[key] = value }
    }

    fun get(sessionId: String?, path: String?): String? {
        val sid = sessionId?.trim().orEmpty()
        val key = path?.trim().orEmpty()
        if (sid.isEmpty() || key.isEmpty()) return null
        val map = sessions[sid] ?: return null
        synchronized(map) { return map[key] }
    }

    fun forget(sessionId: String, path: String) {
        val map = sessions[sessionId] ?: return
        synchronized(map) { map.remove(path) }
    }

    fun clearSession(sessionId: String) {
        sessions.remove(sessionId)
    }

    fun trackedSessionCount(): Int = sessions.size

    fun trackedEntryCount(sessionId: String): Int {
        val map = sessions[sessionId] ?: return 0
        synchronized(map) { return map.size }
    }

    private fun newSessionMap(): MutableMap<String, String> =
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean =
                size > maxEntriesPerSession
        }

    private companion object {
        const val MAX_ENTRIES_PER_SESSION = 512
    }
}
