package com.mini.bot.feature.cloud.data

import android.content.Context

/**
 * 云端会话的本地指针。
 *
 * 记录「侧边栏当前浏览哪个云端容器、哪个工作区、哪条会话」。会话正文以控制面为准，
 * 不在这里缓存；记住指针是为了重开 App 后仍落回同一个云端容器，而不是退回本地。
 */
class CloudSessionPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 上次浏览的云端容器 profile id；本地容器或从未选过时为 null。 */
    fun containerProfileId(): String? = prefs.getString(KEY_CONTAINER_ID, null)?.takeIf { it.isNotBlank() }

    /** 与 [containerProfileId] 配套的显示名，容器列表拉回来之前先用它占位。 */
    fun containerName(): String = prefs.getString(KEY_CONTAINER_NAME, null).orEmpty()

    /** 上次停留的云端工作区；为空时启动按服务端默认工作区走。 */
    fun workspaceId(): String? = prefs.getString(KEY_WORKSPACE_ID, null)?.takeIf { it.isNotBlank() }

    fun workspaceName(): String = prefs.getString(KEY_WORKSPACE_NAME, null).orEmpty()

    /** 上次打开的云端会话，用于“打开最近会话”偏好下精确恢复；失效时自动退回该工作区最近一条。 */
    fun sessionId(): String? = prefs.getString(KEY_SESSION_ID, null)?.takeIf { it.isNotBlank() }

    fun saveWorkspace(id: String, name: String) {
        prefs.edit()
            .putString(KEY_WORKSPACE_ID, id)
            .putString(KEY_WORKSPACE_NAME, name)
            .apply()
    }

    fun saveSession(id: String) {
        prefs.edit().putString(KEY_SESSION_ID, id).apply()
    }

    fun clearSession() {
        prefs.edit().remove(KEY_SESSION_ID).apply()
    }

    fun clearWorkspace() {
        prefs.edit()
            .remove(KEY_WORKSPACE_ID)
            .remove(KEY_WORKSPACE_NAME)
            .remove(KEY_SESSION_ID)
            .apply()
    }

    fun saveContainer(profileId: String, name: String) {
        prefs.edit()
            .putString(KEY_CONTAINER_ID, profileId)
            .putString(KEY_CONTAINER_NAME, name)
            .apply()
    }

    fun clearContainer() {
        prefs.edit()
            .remove(KEY_CONTAINER_ID)
            .remove(KEY_CONTAINER_NAME)
            .remove(KEY_WORKSPACE_ID)
            .remove(KEY_WORKSPACE_NAME)
            .remove(KEY_SESSION_ID)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "cloud_sessions"
        const val KEY_CONTAINER_ID = "container_profile_id"
        const val KEY_CONTAINER_NAME = "container_name"
        const val KEY_WORKSPACE_ID = "workspace_id"
        const val KEY_WORKSPACE_NAME = "workspace_name"
        const val KEY_SESSION_ID = "session_id"
    }
}
