package com.lumen.app.ui.theme

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SystemBarsRoboTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun darkIcons() = rule.runOnIdle {
        val window = rule.activity.window
        WindowCompat.getInsetsController(window, window.decorView)
            .run { isAppearanceLightStatusBars to isAppearanceLightNavigationBars }
    }

    private fun callsItselfLight(): Boolean {
        val theme = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().resources.newTheme()
        theme.applyStyle(com.lumen.app.R.style.Theme_Lumen, true)
        return theme.obtainStyledAttributes(intArrayOf(android.R.attr.isLightTheme)).use { it.getBoolean(0, true) }
    }

    // @spec SET-APPEAR-010
    @Test
    @Config(qualifiers = "night")
    fun darkLumen_isNotLightToAndroid() = assertEquals(false, callsItselfLight())

    @Test
    fun lightLumen_isLightToAndroid() = assertEquals(true, callsItselfLight())

    // @spec SET-APPEAR-008
    @Test
    @Config(qualifiers = "night")
    fun bothBars_followLumensTheme_notTheSystems() {
        val dark = mutableStateOf(false)
        rule.setContent { LumenTheme(darkTheme = dark.value) {} }
        assertEquals(true to true, darkIcons())

        rule.runOnIdle { dark.value = true }
        assertEquals(false to false, darkIcons())
    }
}
