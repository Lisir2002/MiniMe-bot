package com.mini.bot.feature.plugin.presentation

import androidx.compose.ui.graphics.Color
import com.mini.bot.core.theme.AppThemePreset
import org.junit.Assert.assertEquals
import org.junit.Test

class PluginThemeTokensTest {

    private val lightTheme = AppThemePreset.DEFAULT.light
    private val darkTheme = AppThemePreset.DEFAULT.dark

    @Test
    fun lightTextFields_useAppOutlineAndFocusedSurface() {
        val variables = PluginThemeTokens.variables(lightTheme.colorScheme, lightTheme.semanticColors, 1f)

        assertEquals("#E5E5EA", variables["--minibot-text-field-border"])
        assertEquals("#FFFFFF", variables["--minibot-text-field-focused-bg"])
        assertEquals("rgba(229,229,234,0.502)", variables["--minibot-text-field-disabled-border"])
        assertEquals("rgba(15,23,42,0.380)", variables["--minibot-text-field-disabled-text"])
    }

    @Test
    fun darkTextFields_useAppOutlineAlphaAndFocusedSurface() {
        val variables = PluginThemeTokens.variables(darkTheme.colorScheme, darkTheme.semanticColors, 1f)

        assertEquals("rgba(51,65,85,0.600)", variables["--minibot-text-field-border"])
        assertEquals("rgba(19,39,63,0.800)", variables["--minibot-text-field-focused-bg"])
        assertEquals("rgba(51,65,85,0.302)", variables["--minibot-text-field-disabled-border"])
        assertEquals("rgba(234,242,255,0.380)", variables["--minibot-text-field-disabled-text"])
    }

    @Test
    fun dialogs_followHighSurfaceInBothThemes() {
        val light = PluginThemeTokens.variables(lightTheme.colorScheme, lightTheme.semanticColors, 1f)
        val dark = PluginThemeTokens.variables(darkTheme.colorScheme, darkTheme.semanticColors, 1f)

        assertEquals("#EAF4FF", light["--minibot-dialog-surface"])
        assertEquals("#13273F", dark["--minibot-dialog-surface"])
    }

    @Test
    fun dialogSurface_followsCurrentColorScheme() {
        val scheme = lightTheme.colorScheme.copy(surfaceContainerHigh = Color(0xFFABCDEF))
        val variables = PluginThemeTokens.variables(scheme, lightTheme.semanticColors, 1f)

        assertEquals("#ABCDEF", variables["--minibot-dialog-surface"])
    }

    @Test
    fun textFieldTokens_followCurrentColorSchemeAndCardSurface() {
        val scheme = lightTheme.colorScheme.copy(
            outlineVariant = Color(0xFF123456),
            onSurface = Color(0xFF654321)
        )
        val semantic = lightTheme.semanticColors.copy(cardSurface = Color(0xFFF1F2F3))
        val variables = PluginThemeTokens.variables(scheme, semantic, 1.5f)

        assertEquals("#123456", variables["--minibot-text-field-border"])
        assertEquals("#F1F2F3", variables["--minibot-text-field-focused-bg"])
        assertEquals("rgba(18,52,86,0.502)", variables["--minibot-text-field-disabled-border"])
        assertEquals("rgba(101,67,33,0.380)", variables["--minibot-text-field-disabled-text"])
        assertEquals("1.50", variables["--minibot-font-scale"])
    }
}
