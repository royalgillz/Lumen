package com.lumen.app.ui.viewer

import android.app.Activity
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.util.SizeF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/** Drives the real view with touches; without a renderer the pages stay blank. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class PdfDocumentViewTest {

    private val slide = SizeF(960f, 540f)
    private val a4 = SizeF(595f, 842f)
    private val a3Landscape = SizeF(1191f, 842f)

    private val activity: Activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val reported = mutableListOf<Int>()
    private var gliding = false

    private fun view(w: Int = 1080, h: Int = 2000): PdfDocumentView = PdfDocumentView(activity).also {
        it.setListener(object : PdfDocumentView.Listener {
            override fun onPageChanged(currentPage: Int, totalPages: Int) { reported += currentPage }
            override fun onSingleTap() = Unit
            override fun onExternalLinkTap(uri: String) = Unit
            override fun onInternalLinkTap(pageIndex: Int) = Unit
            override fun onZoomChanged(zoom: Float) = Unit
            override fun onScrollActivityChanged(active: Boolean) { gliding = active }
        })
        activity.setContentView(it, ViewGroup.LayoutParams(w, h))
        idle(50)
        assertEquals(w to h, it.width to it.height)
    }

    // @spec VIEW-RENDER-009
    @Test
    fun `a key press does not tint the pages`() = assertFalse(view().defaultFocusHighlightEnabled)

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun PdfDocumentView.values() = FloatArray(9).also {
        val field = PdfDocumentView::class.java.getDeclaredField("matrix").apply { isAccessible = true }
        (field.get(this) as Matrix).getValues(it)
    }
    private val PdfDocumentView.scale get() = values()[Matrix.MSCALE_X]
    private val PdfDocumentView.tx get() = values()[Matrix.MTRANS_X]
    private val PdfDocumentView.ty get() = values()[Matrix.MTRANS_Y]

    /** Top of [page] on screen, for pages of one [size] stacked vertically. */
    private fun PdfDocumentView.topOf(page: Int, size: SizeF) = ty + page * (size.height + 6f) * scale

    private fun PdfDocumentView.touch(action: Int, x: Float, y: Float, at: Long, down: Long) {
        val e = MotionEvent.obtain(down, at, action, x, y, 0)
        dispatchTouchEvent(e)
        e.recycle()
    }

    /** A drag through [points] that lets go without a fling, or with one of ([vx], [vy])
     *  px/s: Robolectric's VelocityTracker does not measure the speed of these events. */
    private fun PdfDocumentView.drag(vararg points: Pair<Float, Float>, vx: Float = 0f, vy: Float = 0f) {
        val t = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, points[0].first, points[0].second, t, t)
        for ((i, p) in points.withIndex().drop(1)) {
            touch(MotionEvent.ACTION_MOVE, p.first, p.second, t + i * 10, t)
        }
        if (vx != 0f || vy != 0f) {
            PdfDocumentView::class.java
                .getDeclaredMethod("startFling", Float::class.java, Float::class.java)
                .apply { isAccessible = true }.invoke(this, vx, vy)
        } else {
            touch(MotionEvent.ACTION_CANCEL, points.last().first, points.last().second, t + points.size * 10, t)
        }
    }

    private fun line(from: Float, to: Float) = Array(11) { from + (to - from) * it / 10 to 900f }

    private fun highlight(page: Int, top: Float, left: Float = 50f, size: SizeF = a4) = mapOf(
        page to PdfDocumentView.PageHighlightSet(
            listOf(RectF(left, top, left + 40f, top + 12f)), size.width, size.height,
        ),
    )

    // @spec VIEW-PAGE-001
    @Test
    fun jump_reportsItsTarget_whenSeveralPagesFitOnScreen() {
        val v = view()
        v.showPages(List(20) { slide })
        assertEquals(listOf(0), reported)
        // Pages 18 to 20 share the last screen: page 18 stops at the very end too.
        for (page in listOf(7, 17, 19, 0)) {
            v.jumpToPage(page, animate = false)
            assertEquals(page, v.currentPageIndex())
            assertEquals(page, reported.last())
        }
    }

    // @spec VIEW-PAGE-001
    @Test
    fun jump_keepsItsTarget_whenTheToolbarResizesTheView() {
        val v = view()
        v.showPages(List(20) { slide })
        v.jumpToPage(19, animate = false)
        v.layoutParams = v.layoutParams.apply { height = 1800 }
        idle(50)
        assertEquals(1800, v.height)
        assertEquals(19, reported.last())
    }

    // @spec VIEW-PAGE-001
    @Test
    fun scrolling_reportsTheFirstPageAtLeastHalfOnScreen() {
        val v = view()
        v.showPages(List(20) { slide })
        v.drag(500f to 1500f, 500f to 1450f, 500f to 1300f)
        assertTrue(v.topOf(0, slide) < 0f)
        assertEquals(0, reported.last())
        v.drag(500f to 1500f, 500f to 1450f, 500f to 1200f)
        assertEquals(1, reported.last())
    }

    // @spec VIEW-PAGE-001
    @Test
    fun scrollingToTheEnd_reportsTheLastPage_alsoOnceTheToolbarIsBack() {
        val v = view()
        v.showPages(List(20) { slide })
        v.jumpToPage(16, animate = false)
        v.drag(500f to 1500f, 500f to 1400f, 500f to 400f)
        assertEquals(19, reported.last())
        v.layoutParams = v.layoutParams.apply { height = 1800 }
        idle(50)
        assertEquals(1800, v.height)
        assertEquals(19, reported.last())
        v.drag(500f to 500f, 500f to 600f, 500f to 1100f)
        assertTrue(reported.last() < 19)
    }

    // @spec VIEW-PAGE-001
    @Test
    fun scrolling_whenZoomedIn_reportsThePageAtTheCentre() {
        val v = view()
        v.showPages(List(20) { a4 })
        v.jumpToPage(4, animate = false)
        v.zoomBy(8f)
        idle(400)
        v.drag(500f to 900f, 500f to 850f, 500f to 700f)
        assertEquals(4, v.currentPageIndex())
    }

    // @spec VIEW-ZOOM-001
    @Test
    fun doubleTap_zoomsToTheMiddleStep() {
        val v = view()
        v.showPages(List(5) { a4 })
        val t = SystemClock.uptimeMillis()
        v.touch(MotionEvent.ACTION_DOWN, 500f, 900f, t, t)
        v.touch(MotionEvent.ACTION_UP, 500f, 900f, t + 30, t)
        v.touch(MotionEvent.ACTION_DOWN, 500f, 900f, t + 130, t + 130)
        v.touch(MotionEvent.ACTION_UP, 500f, 900f, t + 160, t + 130)
        idle(400)
        assertEquals(PdfDocumentView.ZOOM_MID, v.currentZoom(), 0.01f)
    }

    // @spec VIEW-ZOOM-001
    @Test
    fun heldSecondTap_doesNotSelectText() {
        val v = view()
        v.showPages(List(5) { a4 })
        val detector = PdfDocumentView::class.java.getDeclaredField("gestureDetector")
            .apply { isAccessible = true }.get(v) as GestureDetector
        val t = SystemClock.uptimeMillis()
        v.touch(MotionEvent.ACTION_DOWN, 500f, 900f, t, t)
        assertTrue(detector.isLongpressEnabled)
        v.touch(MotionEvent.ACTION_UP, 500f, 900f, t + 30, t)
        v.touch(MotionEvent.ACTION_DOWN, 500f, 900f, t + 130, t + 130)
        assertFalse(detector.isLongpressEnabled)
        v.touch(MotionEvent.ACTION_UP, 500f, 900f, t + 160, t + 130)
        idle(1000)
        v.touch(MotionEvent.ACTION_DOWN, 500f, 900f, t + 1200, t + 1200)
        assertTrue(detector.isLongpressEnabled)
    }

    // @spec VIEW-PAGE-005
    @Test
    fun zoomingBackOut_inHorizontalMode_settlesOnAPage() {
        val v = view()
        v.setScrollHorizontal(true)
        v.showPages(List(10) { a4 })
        v.jumpToPage(3, animate = false)
        val settled = v.tx
        v.zoomBy(8f, focusX = 900f)
        idle(400)
        v.resetZoom()
        idle(800)
        assertEquals(1f, v.currentZoom(), 0.01f)
        assertEquals(settled, v.tx, 0.5f)
    }

    // @spec VIEW-PAGE-002
    @Test
    fun nextMatchOnAnotherPage_isShownAndReported() {
        val v = view()
        v.showPages(List(30) { slide })
        v.jumpToPage(12)
        v.setHighlights(highlight(12, top = 20f, size = slide), 12, 0)
        idle(400)
        assertEquals(12, reported.last())
        assertTrue(v.topOf(12, slide) + 20f * v.scale in 0f..v.height.toFloat())
    }

    // @spec VIEW-PAGE-002
    @Test
    fun matchVisibleBeforeTheJump_isStillVisibleAfterIt() {
        val v = view(w = 2000, h = 1000)
        v.showPages(List(10) { a4 })
        v.jumpToPage(3, animate = false)
        v.drag(500f to 900f, 500f to 850f, 500f to 0f)
        val top = 500f
        assertTrue(v.topOf(3, a4) + top * v.scale in 0f..1000f)
        v.jumpToPage(3)
        v.setHighlights(highlight(3, top), 3, 0)
        idle(400)
        assertTrue(v.topOf(3, a4) + top * v.scale in 0f..1000f)
    }

    // @spec VIEW-PAGE-002
    @Test
    fun matchThatArrivesBeforeThePageSizes_isShownOnceTheyLoad() {
        val v = view(w = 2000, h = 1000)
        v.setHighlights(highlight(0, top = 700f), 0, 0)
        v.showPages(List(10) { a4 })
        assertTrue(v.topOf(0, a4) + 700f * v.scale in 0f..1000f)
        assertEquals(listOf(0), reported)
    }

    // @spec VIEW-PAGE-002, VIEW-SESS-001
    @Test
    fun matchOnAnotherPage_doesNotMoveTheReader_whenTheDocumentIsRestored() {
        val v = view(w = 2000, h = 1000)
        v.setHighlights(highlight(6, top = 700f), 6, 0)
        v.showPages(List(10) { a4 })
        v.setHighlights(highlight(6, top = 700f), 6, 0)
        assertEquals(0f, v.ty, 0.5f)
    }

    // @spec VIEW-SESS-001
    @Test
    fun highlightsWithoutPan_stayPutUntilTheOccurrenceChanges() {
        val v = view(w = 2000, h = 1000)
        v.showPages(List(10) { a4 })
        v.setHighlights(highlight(6, top = 700f), 6, 0, allowPan = false)
        v.setHighlights(highlight(6, top = 700f), 6, 0)
        assertEquals(0f, v.ty, 0.5f)
        v.setHighlights(highlight(7, top = 700f), 7, 0)
        assertEquals(7, reported.last())
    }

    // @spec VIEW-PAGE-003
    @Test
    fun zoomedJump_landsOnThePage_whenPageWidthsDiffer() {
        val v = view()
        v.showPages(List(10) { if (it == 5) a3Landscape else a4 })
        v.zoomBy(4f, focusX = 0f)
        idle(400)
        v.jumpToPage(3, animate = false)
        val left = v.tx + (a3Landscape.width - a4.width) / 2f * v.scale
        assertTrue("left edge at $left", left <= 0.5f)
        assertTrue(left + a4.width * v.scale >= v.width - 0.5f)
    }

    // @spec VIEW-PAGE-003
    @Test
    fun zoomedJump_keepsTheSidewaysPosition() {
        val v = view()
        v.showPages(List(10) { a4 })
        v.zoomBy(3f)
        idle(400)
        val before = v.tx
        assertTrue(before < -100f)
        v.jumpToPage(6, animate = false)
        assertEquals(before, v.tx, 0.5f)
    }

    // @spec VIEW-PAGE-004
    @Test
    fun openingPastTheEnd_showsAndReportsTheLastPage() {
        val v = view(w = 2000, h = 1000)
        PdfDocumentView::class.java.getDeclaredField("pendingInitialPage")
            .apply { isAccessible = true }.setInt(v, 119)
        v.showPages(List(10) { a4 })
        assertEquals(listOf(9), reported)
    }

    // @spec VIEW-PAGE-005
    @Test
    fun longSwipe_turnsExactlyOnePage() {
        val v = view()
        v.setScrollHorizontal(true)
        v.showPages(List(10) { a4 })
        v.jumpToPage(3, animate = false)
        v.drag(*line(1000f, 200f), vx = -2000f)
        idle(400)
        assertEquals(4, v.currentPageIndex())
        v.drag(*line(100f, 900f), vx = 2000f)
        idle(400)
        assertEquals(3, v.currentPageIndex())
    }

    // @spec VIEW-PAGE-005
    @Test
    fun flickBackAfterALongDrag_returnsToTheStartPage() {
        val v = view()
        v.setScrollHorizontal(true)
        v.showPages(List(10) { a4 })
        v.jumpToPage(3, animate = false)
        v.drag(*line(1000f, 100f), *line(100f, 300f), vx = 2000f)
        idle(400)
        assertEquals(3, v.currentPageIndex())
    }

    // @spec VIEW-PAGE-001
    @Test
    fun tapInHorizontalMode_keepsThePage_whenSeveralFitOnScreen() {
        val v = view(w = 2000, h = 800)
        v.setScrollHorizontal(true)
        v.showPages(List(10) { a4 })
        v.drag(500f to 500f)
        idle(400)
        assertEquals(listOf(0), reported)
    }

    // @spec VIEW-PAGE-001
    @Test
    fun changingTheScrollMode_keepsThePage() {
        val v = view()
        v.showPages(List(20) { slide })
        v.jumpToPage(8, animate = false)
        v.drag(500f to 900f, 500f to 880f, 500f to 870f)
        v.setScrollHorizontal(true)
        assertEquals(8, v.currentPageIndex())
        v.setScrollHorizontal(false)
        assertEquals(8, v.currentPageIndex())
    }

    // @spec VIEW-PAGE-006
    @Test
    fun jump_stopsARunningFling() {
        val v = view()
        v.showPages(List(200) { a4 })
        // The scroller's clock never runs backwards, not even when a new test resets the time.
        idle(60_000)
        v.drag(500f to 1900f, 500f to 1800f, 500f to 1500f, vy = -8000f)
        assertTrue(gliding)
        v.jumpToPage(2)
        assertFalse(gliding)
        idle(400)
        assertEquals(0f, v.topOf(2, a4), 1f)
    }

    // @spec VIEW-PAGE-007
    @Test
    fun scrollbar_survivesAVeryShortWindow() {
        val v = view(h = 30)
        v.showPages(List(20) { a4 })
        v.drag(500f to 25f, 500f to 15f, 500f to 2f)
        idle(200)
        v.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(1080, 30, android.graphics.Bitmap.Config.ARGB_8888)))
        // Grab the thumb, so the page bubble is drawn too.
        val t = SystemClock.uptimeMillis()
        v.touch(MotionEvent.ACTION_DOWN, 1078f, 3f, t, t)
        v.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(1080, 30, android.graphics.Bitmap.Config.ARGB_8888)))
    }
}
