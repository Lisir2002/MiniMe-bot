package com.mini.bot.feature.cloud.data

import android.content.Context

/**
 * 云端会话的本地指针。
 *
 * 只记录「侧边栏当前浏览哪个云端容器」。会话正文以控制面为准，不在这里缓存；
 * 记住容器是为了重开 App 后侧边栏仍停在同一个云端容器上，而不是退回本地。
 */
class CloudSessionPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 上次浏览的云端容器 profile id；本地容器或从未选过时为 null。 */
    fun containerProfileId(): String? = prefs.getString(KEY_CONTAINER_ID, null)?.takeIf { it.isNotBlank() }

    /** 与 [containerProfileId] 配套的显示名，容器列表拉回来之前先用它占位。 */
    fun containerName(): String = prefs.getString(KEY_CONTAINER_NAME, null).orEmpty()

    fun saveContainer(profileId: String, name: String) {
        prefs.edit()
            .putString(KEY_CONTAINER_ID, profileId)
            .putString(KEY_CONTAINER_NAME, name)
            .apply()
    }

    fun clearContainer() {
        prefs.edit().remove(KEY_CONTAINER_ID).remove(KEY_CONTAINER_NAME).apply()
    }

    private companion object {
        const val PREFS_NAME = "cloud_sessions"
        const val KEY_CONTAINER_ID = "container_profile_id"
        const val KEY_CONTAINER_NAME = "container_name"
    }
}
