package com.lumen.app.ui.viewer

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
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
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import androidx.test.core.app.ApplicationProvider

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
    private val taps = mutableListOf<Any>()
    private var shown = IntRange.EMPTY

    private fun view(w: Int = 1080, h: Int = 2000): PdfDocumentView = PdfDocumentView(activity).also {
        it.setListener(object : PdfDocumentView.Listener {
            override fun onPageChanged(currentPage: Int, totalPages: Int) { reported += currentPage }
            override fun onSingleTap() { taps += "page" }
            override fun onLinkTap(target: LinkTarget) { taps += target }
            override fun onZoomChanged(zoom: Float) = Unit
            override fun onPagesShown(pages: IntRange) { shown = pages }
            override fun onScrollActivityChanged(active: Boolean) { gliding = active }
        })
        activity.setContentView(it, ViewGroup.LayoutParams(w, h))
        idle(50)
        assertEquals(w to h, it.width to it.height)
    }

    // @spec VIEW-RENDER-009
    @Test
    fun `the pages never take the keyboard focus`() {
        val view = view()
        assertFalse(view.requestFocus())
        assertFalse(view.requestFocusFromTouch())
    }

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

    private fun PdfDocumentView.tap(x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, x, y, t, t)
        touch(MotionEvent.ACTION_UP, x, y, t + 20, t)
        idle(400)
    }

    @Suppress("UNCHECKED_CAST")
    private fun PdfDocumentView.linksOn(page: Int, vararg links: MuPdfPageRenderer.LinkInfo) {
        val field = PdfDocumentView::class.java.getDeclaredField("linkCache").apply { isAccessible = true }
        (field.get(this) as MutableMap<Int, List<MuPdfPageRenderer.LinkInfo>>)[page] = links.toList()
    }

    // @spec VIEW-LINK-005
    @Test
    fun aTapThatStopsAFling_followsNoLink() {
        val v = view()
        v.showPages(List(200) { a4 })
        val target = LinkTarget.Address("https://a.org")
        repeat(200) { v.linksOn(it, MuPdfPageRenderer.LinkInfo(RectF(0f, 0f, 595f, 842f), target)) }
        idle(60_000)
        v.drag(500f to 1900f, 500f to 1800f, 500f to 1500f, vy = -8000f)
        assertTrue(gliding)
        v.tap(500f, 1000f)
        assertFalse(gliding)
        assertEquals(emptyList<Any>(), taps)
        v.tap(500f, 1000f)
        assertEquals(listOf<Any>(target), taps)
    }

    // @spec VIEW-LINK-006, VIEW-LINK-007
    @Test
    fun aLinkLandsAtItsTarget_andBackIsWhereItWasTapped() {
        val v = view()
        v.showPages(List(20) { a4 })
        v.zoomBy(2f)
        idle(400)
        v.drag(500f to 1500f, 500f to 1300f, 500f to 900f)
        val left = v.position()!!
        val page = v.currentPageIndex()

        v.jumpToPage(9, animate = false, y = 300f)
        assertEquals(9, v.currentPageIndex())
        assertEquals(-300f * v.scale, v.topOf(9, a4), 1f)

        v.returnTo(page, left)
        val back = v.position()!!
        assertEquals(left.zoom, back.zoom, 0.01f)
        assertEquals(left.x, back.x, 0.1f)
        assertEquals(left.y, back.y, 0.1f)
        assertEquals(page, v.currentPageIndex())
    }

    // Half of the page is above the screen, so the page number moves on at the first touch.
    // @spec VIEW-LINK-007
    @Test
    fun aLinksPage_countsAsShown_untilItIsGone() {
        val v = view()
        v.showPages(List(20) { a4 })
        v.jumpToPage(9, animate = false, y = 600f)
        assertEquals(9, v.currentPageIndex())
        val place = v.position()
        v.drag(500f to 1500f, 500f to 1480f, 500f to 1460f)
        v.draw(Canvas(Bitmap.createBitmap(1080, 2000, Bitmap.Config.ARGB_8888)))
        assertEquals(10, v.currentPageIndex())
        assertTrue("$shown", 9 in shown)

        v.jumpToPage(15, animate = false)
        v.draw(Canvas(Bitmap.createBitmap(1080, 2000, Bitmap.Config.ARGB_8888)))
        assertFalse(9 in shown)
        v.returnTo(9, place)
        assertEquals("still the page the link led to", 9, v.currentPageIndex())
    }

    // @spec VIEW-LINK-007
    @Test
    fun backToAPageAsItOpened_dropsTheZoomUsedMeanwhile() {
        val v = view()
        v.showPages(List(20) { a4 })
        assertEquals(null, v.position())
        v.jumpToPage(9, animate = false, y = 300f)
        v.zoomBy(2f)
        idle(400)
        v.returnTo(0, null)
        assertEquals(1f, v.currentZoom(), 0.001f)
        assertEquals(0f, v.topOf(0, a4), 1f)
    }

    // The keyboard makes the view lower, and in this mode the page smaller.
    // @spec VIEW-PAGE-008
    @Test
    fun theKeyboard_leavesTheFirstAndLastPageInPlace_inHorizontalMode() {
        val v = view()
        v.setScrollHorizontal(true)
        v.showPages(List(4) { a4 })
        for (page in listOf(0, 3)) {
            v.jumpToPage(page, animate = false)
            val before = v.tx to v.scale
            for (h in listOf(1000, 2000)) {
                v.layoutParams = v.layoutParams.apply { height = h }
                idle(100)
            }
            assertEquals(before.first, v.tx, 1f)
            assertEquals(before.second, v.scale, 0.001f)
        }
    }

    // Pinching ends below 27 mm between the fingers, which most zoom-out pinches reach.
    // @spec VIEW-ZOOM-002
    @Test
    fun thePageDoesNotJump_whenAPinchEnds() {
        val v = view()
        v.showPages(List(20) { a4 })
        v.zoomBy(3f)
        idle(400)
        v.jumpToPage(5, animate = false)
        val t = SystemClock.uptimeMillis()
        fun fingers(action: Int, second: Float, at: Long) {
            val props = Array(2) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
            val coords = arrayOf(500f to 1900f, 500f to second).map { (x, y) ->
                MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
            }.toTypedArray()
            val e = MotionEvent.obtain(t, at, action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
            v.dispatchTouchEvent(e)
            e.recycle()
        }
        v.touch(MotionEvent.ACTION_DOWN, 500f, 1900f, t, t)
        fingers(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 300f, t + 10)
        val steps = (300..1880 step 20).map { it.toFloat() }
        var before = v.ty to v.scale
        var pinched = false
        steps.forEachIndexed { i, y ->
            fingers(MotionEvent.ACTION_MOVE, y, t + 20 + i * 10L)
            if (v.scale != before.second) pinched = true
            // Without a change of zoom the page moves no further than the fingers' middle did.
            else if (pinched) assertTrue("jumped ${v.ty - before.first} at $y", kotlin.math.abs(v.ty - before.first) <= 11f)
            before = v.ty to v.scale
        }
        assertTrue(pinched)
    }

    // The toolbar slides in during the page turn and makes the view lower.
    // @spec VIEW-PAGE-008
    @Test
    fun resizeDuringAPageTurn_leavesThePageFitted() {
        val v = view(w = 2000, h = 1000)
        v.setScrollHorizontal(true)
        v.showPages(List(5) { a4 })
        // Otherwise an animation runs to its end at once.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(15))
        try {
            v.jumpToPage(1)
            idle(60)
            v.layoutParams = v.layoutParams.apply { height = 800 }
            idle(60)
            assertEquals(800, v.height)
            idle(400)
        } finally {
            ShadowChoreographer.reset()
        }
        assertEquals(1f, v.currentZoom(), 0.001f)
        assertEquals(1, v.currentPageIndex())
    }

    // @spec VIEW-SESS-004
    @Test
    fun theNextView_opensWhereTheLastOneWas() {
        val upright = view()
        upright.showPages(List(20) { a4 })
        upright.jumpToPage(5, animate = false)
        assertEquals("a page as opened needs no place", null, upright.position())

        upright.zoomBy(2f)
        idle(400)
        upright.drag(500f to 1500f, 500f to 1300f, 500f to 900f)
        val left = upright.position()!!
        assertEquals(2f, left.zoom, 0.01f)

        val turned = view(w = 2000, h = 1000)
        turned.setRenderer(null, 0, left)
        assertEquals("a view that is taken away before it has pages", left, turned.position())
        turned.showPages(List(20) { a4 })
        val now = turned.position()!!
        assertEquals(listOf(left.zoom, left.x), listOf(now.zoom, now.x))
        assertEquals(left.y, now.y, 0.1f)
        assertEquals(5, turned.currentPageIndex())
    }

    // On a page taller than the screen the match can be far below the top.
    // @spec VIEW-SESS-004
    @Test
    fun theNextView_opensAtTheMatchTheLastOneShowed() {
        val tall = List(5) { SizeF(595f, 8000f) }
        val upright = view()
        upright.showPages(tall)
        upright.setHighlights(highlight(2, top = 6000f), 2, 0)
        assertEquals(2, upright.currentPageIndex())

        val turned = view(w = 2000, h = 1000)
        turned.setRenderer(null, 2, upright.position())
        turned.showPages(tall)
        turned.setHighlights(highlight(2, top = 6000f), 2, 0, allowPan = false)
        assertEquals(upright.position()!!.y, turned.position()!!.y, 0.5f)

        upright.jumpToPage(3, animate = false)
        assertEquals("the top of a page needs no place", null, upright.position())
    }

    // @spec VIEW-SESS-004, VIEW-LINK-006, VIEW-LINK-007
    @Test
    fun theNextView_opensAtTheTargetOfTheLastLink() {
        val pages = List(20) { a4 }
        val upright = view()
        upright.showPages(pages)
        upright.jumpToPage(9, animate = false, y = 600f)
        val turned = view(w = 2000, h = 1000)
        turned.setRenderer(null, 9, upright.position())
        turned.showPages(pages)
        assertEquals(9, turned.currentPageIndex())
        assertEquals(-600f * turned.scale, turned.topOf(9, a4), 1f)
        // The bar comes in over the first moments.
        turned.layoutParams = turned.layoutParams.apply { height = 850 }
        idle(50)
        assertEquals(850, turned.height)
        assertEquals(-600f * turned.scale, turned.topOf(9, a4), 1f)

        // Several pages fit side by side, so the last one is not in the middle.
        val wide = view(w = 2000, h = 1000)
        wide.setScrollHorizontal(true)
        wide.showPages(pages)
        wide.jumpToPage(19, animate = false, y = 300f)
        val narrow = view()
        narrow.setScrollHorizontal(true)
        narrow.setRenderer(null, 19, wide.position())
        narrow.showPages(pages)
        assertEquals(19, narrow.currentPageIndex())
        narrow.returnTo(39, wide.position())
        assertEquals("the file has fewer pages now", 19, narrow.currentPageIndex())
    }

    // @spec VIEW-SESS-004, VIEW-PAGE-001
    @Test
    fun aJumpBeforeTheViewIsLaidOut_winsOverTheOldPlace() {
        val turned = PdfDocumentView(ApplicationProvider.getApplicationContext())
        turned.setRenderer(null, 0, PdfDocumentView.Position(false, 2f, 300f, 500f))
        turned.showPages(List(20) { a4 })
        turned.jumpToPage(9)
        turned.layout(0, 0, 1000, 2000)
        assertEquals(9, turned.currentPageIndex())
    }

    // A float 40 million pixels down cannot take a step of one pixel.
    // @spec VIEW-PAGE-009
    @Test
    fun aSlowDragDeepInALongDocument_movesThePage() {
        val v = view()
        v.showPages(List(5000) { a4 })
        v.jumpToPage(4900, animate = false)
        v.zoomBy(5f)
        idle(400)
        val before = v.ty
        val t = SystemClock.uptimeMillis()
        v.touch(MotionEvent.ACTION_DOWN, 500f, 1000f, t, t)
        for (i in 1..100) v.touch(MotionEvent.ACTION_MOVE, 500f, 1000f - i * 1.5f, t + i * 10, t)
        v.touch(MotionEvent.ACTION_CANCEL, 500f, 850f, t + 1010, t)
        assertEquals(-150f, v.ty - before, 45f)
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
