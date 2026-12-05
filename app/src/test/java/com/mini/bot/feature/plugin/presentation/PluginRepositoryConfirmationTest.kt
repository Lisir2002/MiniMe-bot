package com.mini.bot.feature.plugin.presentation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PluginRepositoryConfirmationTest {

    @Test
    fun shortGitHubRepositoryMatchesFullAddress() {
        assertEquals(
            normalizeRepositoryInput("https://github.com/wxichen/minibot-plugins"),
            normalizeRepositoryInput("wxichen/minibot-plugins")
        )
    }

    @Test
    fun differentRepositoryDoesNotMatch() {
        assertNotEquals(
            normalizeRepositoryInput("wxichen/minibot-plugins"),
            normalizeRepositoryInput("wxichen/other-plugin")
        )
    }
}
