package com.minibot.control.plugin

import com.minibot.control.security.SecretVault
import org.slf4j.LoggerFactory
import java.sql.ResultSet
import java.time.Instant
import javax.sql.DataSource

/** 已安装插件的一行记录；[manifest] 是清单原文，启动时重新解析即可拿到声明。 */
data class InstalledPlugin(
    val pluginId: String,
    val version: String,
    val name: String,
    val description: String,
    val manifestJson: String,
    val installDir: String,
    val packageSha256: String,
    val contentSha256: String,
    val enabled: Boolean,
    val source: String,
    val installedAt: String,
    var lastError: String? = null,
) {
    fun manifest(): PluginManifest = PluginManifestParser.parse(
        kotlinx.serialization.json.Json.parseToJsonElement(manifestJson) as kotlinx.serialization.json.JsonObject,
    )
}

/**
 * 云端插件与插件私有密钥的存储。
 *
 * 插件跟着容器 profile 走：同一个 profile 内的所有工作区共享一套插件，切换工作区不需要重装。
 * 这与本地"插件装在 App、跨工作区共用"的语义一致，也让运行时进程可以按 profile 复用。
 */
class CloudPluginStore(
    private val dataSource: DataSource,
    private val vault: SecretVault,
) {
    private val logger = LoggerFactory.getLogger(CloudPluginStore::class.java)

    fun list(profileId: String): List<InstalledPlugin> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT plugin_id, version, name, description, manifest_json, install_dir,
                       package_sha256, content_sha256, enabled, source, installed_at, last_error
                FROM cloud_plugins
                WHERE profile_id = ?
                ORDER BY name ASC
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, java.util.UUID.fromString(profileId))
                statement.executeQuery().use { result ->
                    val items = mutableListOf<InstalledPlugin>()
                    while (result.next()) items += result.toInstalledPlugin()
                    return items
                }
            }
        }
    }

    fun find(profileId: String, pluginId: String): InstalledPlugin? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT plugin_id, version, name, description, manifest_json, install_dir,
                       package_sha256, content_sha256, enabled, source, installed_at, last_error
                FROM cloud_plugins
                WHERE profile_id = ? AND plugin_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, java.util.UUID.fromString(profileId))
                statement.setString(2, pluginId)
                statement.executeQuery().use { result ->
                    return if (result.next()) result.toInstalledPlugin() else null
                }
            }
        }
    }

    fun upsert(profileId: String, record: InstalledPlugin) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO cloud_plugins (
                    profile_id, plugin_id, version, name, description, manifest_json, install_dir,
                    package_sha256, content_sha256, enabled, source, installed_at, updated_at, last_error
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), now(), ?)
                ON CONFLICT (profile_id, plugin_id) DO UPDATE SET
                    version = EXCLUDED.version,
                    name = EXCLUDED.name,
                    description = EXCLUDED.description,
                    manifest_json = EXCLUDED.manifest_json,
                    install_dir = EXCLUDED.install_dir,
                    package_sha256 = EXCLUDED.package_sha256,
                    content_sha256 = EXCLUDED.content_sha256,
                    enabled = cloud_plugins.enabled,
                    source = EXCLUDED.source,
                    installed_at = now(),
                    updated_at = now(),
                    last_error = EXCLUDED.last_error
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, java.util.UUID.fromString(profileId))
                statement.setString(2, record.pluginId)
                statement.setString(3, record.version)
                statement.setString(4, record.name)
                statement.setString(5, record.description)
                statement.setString(6, record.manifestJson)
                statement.setString(7, record.installDir)
                statement.setString(8, record.packageSha256)
                statement.setString(9, record.contentSha256)
                statement.setBoolean(10, record.enabled)
                statement.setString(11, record.source)
                statement.setString(12, record.lastError)
                statement.executeUpdate()
            }
        }
    }

    fun setEnabled(profileId: String, pluginId: String, enabled: Boolean) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE cloud_plugins SET enabled = ?, updated_at = now() WHERE profile_id = ? AND plugin_id = ?",
            ).use { statement ->
                statement.setBoolean(1, enabled)
                statement.setObject(2, java.util.UUID.fromString(profileId))
                statement.setString(3, pluginId)
                statement.executeUpdate()
            }
        }
    }

    fun setLastError(profileId: String, pluginId: String, message: String?) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE cloud_plugins SET last_error = ?, updated_at = now() WHERE profile_id = ? AND plugin_id = ?",
            ).use { statement ->
                statement.setString(1, message)
                statement.setObject(2, java.util.UUID.fromString(profileId))
                statement.setString(3, pluginId)
                statement.executeUpdate()
            }
        }
    }

    fun delete(profileId: String, pluginId: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM cloud_plugins WHERE profile_id = ? AND plugin_id = ?")
                .use { statement ->
                    statement.setObject(1, java.util.UUID.fromString(profileId))
                    statement.setString(2, pluginId)
                    statement.executeUpdate()
                }
            connection.prepareStatement("DELETE FROM cloud_plugin_secrets WHERE profile_id = ? AND plugin_id = ?")
                .use { statement ->
                    statement.setObject(1, java.util.UUID.fromString(profileId))
                    statement.setString(2, pluginId)
                    statement.executeUpdate()
                }
        }
    }

    /** 插件私有键值：与模型密钥同口径加密，明文不落库。 */
    fun putSecret(profileId: String, pluginId: String, key: String, value: String) {
        val encrypted = vault.encrypt(value)
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO cloud_plugin_secrets (profile_id, plugin_id, key, ciphertext, nonce, updated_at)
                VALUES (?, ?, ?, ?, ?, now())
                ON CONFLICT (profile_id, plugin_id, key) DO UPDATE SET
                    ciphertext = EXCLUDED.ciphertext,
                    nonce = EXCLUDED.nonce,
                    updated_at = now()
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, java.util.UUID.fromString(profileId))
                statement.setString(2, pluginId)
                statement.setString(3, key)
                statement.setBytes(4, encrypted.ciphertext)
                statement.setBytes(5, encrypted.nonce)
                statement.executeUpdate()
            }
        }
    }

    fun getSecret(profileId: String, pluginId: String, key: String): String? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT ciphertext, nonce FROM cloud_plugin_secrets WHERE profile_id = ? AND plugin_id = ? AND key = ?",
            ).use { statement ->
                statement.setObject(1, java.util.UUID.fromString(profileId))
                statement.setString(2, pluginId)
                statement.setString(3, key)
                statement.executeQuery().use { result ->
                    if (!result.next()) return null
                    return runCatching {
                        vault.decrypt(
                            com.minibot.control.security.EncryptedSecret(
                                ciphertext = result.getBytes("ciphertext"),
                                nonce = result.getBytes("nonce"),
                            ),
                        )
                    }.onFailure { logger.warn("解密插件密钥失败: {} {}", pluginId, key, it) }.getOrNull()
                }
            }
        }
    }

    fun deleteSecret(profileId: String, pluginId: String, key: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "DELETE FROM cloud_plugin_secrets WHERE profile_id = ? AND plugin_id = ? AND key = ?",
            ).use { statement ->
                statement.setObject(1, java.util.UUID.fromString(profileId))
                statement.setString(2, pluginId)
                statement.setString(3, key)
                statement.executeUpdate()
            }
        }
    }

    fun listSecretKeys(profileId: String, pluginId: String): List<String> {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT key FROM cloud_plugin_secrets WHERE profile_id = ? AND plugin_id = ? ORDER BY key",
            ).use { statement ->
                statement.setObject(1, java.util.UUID.fromString(profileId))
                statement.setString(2, pluginId)
                statement.executeQuery().use { result ->
                    val keys = mutableListOf<String>()
                    while (result.next()) keys += result.getString("key")
                    return keys
                }
            }
        }
    }

    private fun ResultSet.toInstalledPlugin() = InstalledPlugin(
        pluginId = getString("plugin_id"),
        version = getString("version"),
        name = getString("name"),
        description = getString("description"),
        manifestJson = getString("manifest_json"),
        installDir = getString("install_dir"),
        packageSha256 = getString("package_sha256"),
        contentSha256 = getString("content_sha256"),
        enabled = getBoolean("enabled"),
        source = getString("source"),
        installedAt = getObject("installed_at", java.time.OffsetDateTime::class.java)?.toInstant()?.toString()
            ?: Instant.now().toString(),
        lastError = getString("last_error"),
    )
}