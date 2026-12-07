package com.minibot.control.container

import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * 云端文件的临时分享链接。
 *
 * 链接只在内存里保存，控制面重启后失效；令牌随机且不可枚举，
 * 因此拿到链接的人不需要设备配对也能下载这一份文件。
 */
class ShareLinkService(private val files: ContainerFileService) {
    data class Link(
        val token: String,
        val profileId: String,
        val workspaceId: String,
        val path: String,
        val fileName: String,
        val expiresAt: Instant,
    )

    private val random = SecureRandom()
    private val links = ConcurrentHashMap<String, Link>()

    fun create(
        profileId: String,
        workspaceId: String,
        path: String,
        fileName: String,
        ttlSeconds: Long,
    ): Link {
        // 先确认文件真实存在，避免发出去一个必然 404 的链接。
        files.openFile(profileId, workspaceId, path)
        purgeExpired()
        val token = ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val link = Link(
            token = token,
            profileId = profileId,
            workspaceId = workspaceId,
            path = path,
            fileName = fileName.ifBlank { path.substringAfterLast('/') },
            expiresAt = Instant.now().plusSeconds(ttlSeconds),
        )
        links[token] = link
        return link
    }

    fun resolve(token: String): Link? {
        val link = links[token] ?: return null
        if (link.expiresAt.isBefore(Instant.now())) {
            links.remove(token)
            return null
        }
        return link
    }

    fun open(link: Link): java.nio.file.Path = files.openFile(link.profileId, link.workspaceId, link.path)

    private fun purgeExpired() {
        val now = Instant.now()
        links.entries.removeIf { it.value.expiresAt.isBefore(now) }
    }
}
