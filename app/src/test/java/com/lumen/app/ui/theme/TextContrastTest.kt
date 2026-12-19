package com.lumen.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

/** Small text needs a contrast of at least 4.5 to 1 against what it sits on. */
class TextContrastTest {

    private fun contrast(text: Color, background: Color): Double {
        val a = text.luminance() + 0.05
        val b = background.luminance() + 0.05
        return maxOf(a, b) / minOf(a, b)
    }

    private fun assertReadable(name: String, text: Color, background: Color) {
        val ratio = contrast(text, background)
        assertTrue("$name is only $ratio to 1", ratio >= 4.5)
    }

    private fun check(name: String, scheme: ColorScheme) {
        val surfaces = listOf(
            scheme.surface, scheme.surfaceVariant, scheme.surfaceContainerLow, scheme.surfaceContainer,
            scheme.surfaceContainerHigh, scheme.surfaceContainerHighest,
        )
        surfaces.forEach { surface ->
            assertReadable("$name warning", scheme.secondary, surface)
            assertReadable("$name caption", scheme.onSurfaceVariant, surface)
        }
        // @spec SET-APPEAR-009
        assertReadable("$name message", scheme.inverseOnSurface, scheme.inverseSurface)
        assertReadable("$name message button", scheme.inversePrimary, scheme.inverseSurface)
        assertTrue("$name message button is green", scheme.inversePrimary.run { green > red && green > blue })
        // Page tags sit on a wash of their own colour.
        val pageTag = scheme.secondary.copy(alpha = 0.12f).compositeOver(scheme.surface)
        assertReadable("$name page tag", scheme.secondary, pageTag)
    }

    // @spec SET-APPEAR-007
    @Test
    fun lightScheme_smallTextIsReadable() = check("light", LightColorScheme)

    // @spec SET-APPEAR-007
    @Test
    fun darkScheme_smallTextIsReadable() = check("dark", DarkColorScheme)
}
