package com.mini.bot.feature.cloud.data

import android.content.Context

/**
 * 云端会话的本地指针。
 *
 * 只记录「某个容器 + 某个模型绑定」对应的最近会话 id，用来在重开页面时接着看同一段对话；
 * 会话正文以控制面为准，不在这里缓存。
 */
class CloudSessionPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun sessionId(profileId: String, bindingId: String): String? =
        prefs.getString(key(profileId, bindingId), null)?.takeIf { it.isNotBlank() }

    fun saveSessionId(profileId: String, bindingId: String, sessionId: String) {
        prefs.edit().putString(key(profileId, bindingId), sessionId).apply()
    }

    fun clearSessionId(profileId: String, bindingId: String) {
        prefs.edit().remove(key(profileId, bindingId)).apply()
    }

    private fun key(profileId: String, bindingId: String): String = "session_${profileId}_$bindingId"

    private companion object {
        const val PREFS_NAME = "cloud_sessions"
    }
}
