package com.mini.bot.feature.cloud.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 侧边栏容器选择的持久化：重开 App 时靠它回到同一个云端容器。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class CloudSessionPrefsTest {

    private fun prefs(): CloudSessionPrefs =
        CloudSessionPrefs(ApplicationProvider.getApplicationContext<Context>())

    @Test
    fun savedContainerSurvivesNewInstance() {
        prefs().saveContainer("profile-1", "我的云端容器")

        val reopened = prefs()
        assertEquals("profile-1", reopened.containerProfileId())
        assertEquals("我的云端容器", reopened.containerName())
    }

    @Test
    fun clearFallsBackToLocal() {
        prefs().saveContainer("profile-1", "我的云端容器")
        prefs().clearContainer()

        val reopened = prefs()
        assertNull(reopened.containerProfileId())
        assertEquals("", reopened.containerName())
    }


    @Test
    fun savedWorkspaceAndSessionSurviveNewInstance() {
        prefs().saveContainer("profile-1", "我的云端容器")
        prefs().saveWorkspace("ws-1", "cloud-file")
        prefs().saveSession("session-1")

        val reopened = prefs()
        assertEquals("ws-1", reopened.workspaceId())
        assertEquals("cloud-file", reopened.workspaceName())
        assertEquals("session-1", reopened.sessionId())
    }

    @Test
    fun clearingSessionKeepsWorkspace() {
        prefs().saveWorkspace("ws-1", "cloud-file")
        prefs().saveSession("session-1")
        prefs().clearSession()

        val reopened = prefs()
        assertEquals("ws-1", reopened.workspaceId())
        assertNull(reopened.sessionId())
    }

    @Test
    fun clearingWorkspaceAlsoDropsSession() {
        prefs().saveWorkspace("ws-1", "cloud-file")
        prefs().saveSession("session-1")
        prefs().clearWorkspace()

        val reopened = prefs()
        assertNull(reopened.workspaceId())
        assertEquals("", reopened.workspaceName())
        assertNull(reopened.sessionId())
    }

    @Test
    fun blankIdIsTreatedAsLocal() {
        prefs().saveContainer("   ", "无名")

        assertNull(prefs().containerProfileId())
    }
}
