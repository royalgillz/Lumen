package com.lumen.app.data.pdf

import android.graphics.RectF
import androidx.test.core.app.ApplicationProvider
import com.artifex.mupdf.fitz.Quad
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PdfHighlighterTest {

    private val highlighter = PdfHighlighter(ApplicationProvider.getApplicationContext())

    /** 10 pt wide characters from [left], 12 pt high at [top]; one more for the line break. */
    private fun line(text: String, left: Float, top: Float): List<Quad> =
        List(text.length + 1) { i ->
            val x = left + i * 10f
            Quad(x, top, x + 10f, top, x, top + 12f, x + 10f, top + 12f)
        }

    // The end of line 1 and the start of line 2, not both lines from edge to edge.
    // @spec VIEW-MATCH-001
    @Test
    fun aMatchThatWraps_getsOneRectPerLine() {
        val text = "the annual \nreport said\n"
        val quads = line("the annual ", 300f, 100f) + line("report said", 50f, 120f)

        val rects = highlighter.lineRects(text, quads, 4..17, offsetX = 0f, offsetY = 0f)

        assertEquals(listOf(RectF(339f, 100f, 401f, 112f), RectF(49f, 120f, 111f, 132f)), rects)
    }

    // @spec VIEW-MATCH-001
    @Test
    fun aMatchOnOneLine_getsOneRect() {
        val rects = highlighter.lineRects("F-1 visa\n", line("F-1 visa", 20f, 10f), 0..2, offsetX = 5f, offsetY = 10f)
        assertEquals(listOf(RectF(14f, 0f, 46f, 12f)), rects)
    }

    // A wrapped match counts once, so the next one starts two rects further on.
    // @spec VIEW-MATCH-001
    @Test
    fun firstRect_followsTheRectsOfEarlierOccurrences() {
        val r = RectF(0f, 0f, 1f, 1f)
        val page = PdfHighlighter.PageHighlights(0, listOf(listOf(r), listOf(r, r), listOf(r)), 100f, 100f)
        assertEquals(listOf(0, 1, 3), (0..2).map(page::firstRectOf))
        assertEquals(-1, page.firstRectOf(-1))
        assertEquals(-1, page.firstRectOf(3))
    }
}
