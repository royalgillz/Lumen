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
