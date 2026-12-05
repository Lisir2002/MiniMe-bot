package com.mini.bot.core.util

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.mini.bot.R
import com.mini.bot.feature.browser.presentation.LinkBrowserActivity
import com.mini.bot.feature.settings.data.repository.ExternalLinkChoice
import com.mini.bot.feature.settings.data.repository.GeneralSettingsRepository
import com.mini.bot.feature.settings.data.repository.LinkOpenMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 全 App 统一的链接打开入口。
 *
 * 偏好里选内置浏览器时直接进 [LinkBrowserActivity]；选外部浏览器时，默认弹一次
 * 「仅此次 / 始终」确认，选始终之后不再打扰。设置值在启动时订阅并缓存在内存里，
 * 点击路径上不需要挂起读 DataStore。
 */
object LinkOpener {
    @Volatile
    private var mode: LinkOpenMode = LinkOpenMode.INTERNAL

    @Volatile
    private var externalChoice: ExternalLinkChoice = ExternalLinkChoice.ASK

    private var repository: GeneralSettingsRepository? = null
    private var scope: CoroutineScope? = null

    fun bind(scope: CoroutineScope, repository: GeneralSettingsRepository) {
        this.scope = scope
        this.repository = repository
        scope.launch {
            repository.linkOpenModeFlow.collect { mode = it }
        }
        scope.launch {
            repository.externalLinkChoiceFlow.collect { externalChoice = it }
        }
    }

    /** 直接按当前偏好打开；供业务代码在点击时调用。 */
    fun open(context: Context, url: String) {
        val target = url.trim()
        if (target.isBlank()) return
        if (!target.startsWith("http://") && !target.startsWith("https://")) return
        when (mode) {
            LinkOpenMode.INTERNAL -> openInternal(context, target)
            LinkOpenMode.EXTERNAL ->
                if (externalChoice == ExternalLinkChoice.ALWAYS) openExternal(context, target)
                else confirmExternal(context, target)
        }
    }

    /** 聊天 Markdown 里的链接走这套：Compose 的 LocalUriHandler 会调到这里。 */
    fun uriHandler(context: Context): androidx.compose.ui.platform.UriHandler =
        object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) = open(context, uri)
        }

    private fun openInternal(context: Context, url: String) {
        runCatching { context.startActivity(LinkBrowserActivity.intent(context, url)) }
    }

    private fun openExternal(context: Context, url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun confirmExternal(context: Context, url: String) {
        val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
        // 插件这类只有 Application Context 的调用方弹不出对话框，直接交给系统浏览器。
        val dialogContext = context.activityOrNull() ?: run {
            openExternal(context, url)
            return
        }
        AlertDialog.Builder(dialogContext)
            .setTitle(R.string.link_open_external_title)
            .setMessage(
                context.getString(R.string.link_open_external_message) + "\n" + host.ifBlank { url },
            )
            .setPositiveButton(R.string.link_open_external_once) { _, _ -> openExternal(context, url) }
            .setNeutralButton(R.string.link_open_external_always) { _, _ ->
                scope?.launch { repository?.setExternalLinkChoice(ExternalLinkChoice.ALWAYS) }
                externalChoice = ExternalLinkChoice.ALWAYS
                openExternal(context, url)
            }
            .setNegativeButton(R.string.link_open_external_cancel, null)
            .show()
    }

    private fun Context.activityOrNull(): Activity? {
        var current: Context? = this
        while (current is android.content.ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }
}
