package com.lumen.app.ui.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class PageLayersTest {

    private class Image(val bytes: Int) { var released = false }

    private val mb = 1024 * 1024
    private val gap = 6f
    private val pageCount = 30

    private data class Screen(val name: String, val w: Int, val h: Int, val cacheMb: Int)

    private val screens = listOf(
        Screen("720p low-memory phone", 720, 1600, 24),
        Screen("1080p phone", 1080, 2370, 96),
        Screen("QHD phone", 1440, 3120, 96),
        Screen("QHD phone, 256 MB class", 1440, 3120, 64),
        Screen("phone landscape", 2370, 1080, 96),
        Screen("11in tablet landscape", 2800, 1752, 96),
        Screen("11in tablet portrait", 1752, 2800, 96),
    )
    private val pages = listOf(960f to 540f, 612f to 792f, 595f to 842f, 612f to 15000f)
    private val zooms = listOf(1f, 1.2f, 1.5f, 2f, 2.4f, 2.51f, 2.86f, 3.25f, 4f, 5.1f, 8f)

    private fun images(cacheMb: Int) =
        PageLayers<Image>(cacheMb * mb, bytesOf = { it.bytes }, release = { it.released = true })

    /** The viewport's pages, laid out as the view does (vertical, fit to width). */
    private fun visibleAt(s: Screen, w: Float, h: Float, zoom: Float, topPage: Float): List<VisiblePage> {
        val scale = s.w / w * zoom
        val top = topPage * (h + gap)
        val bottom = top + s.h / scale
        return (0 until pageCount).mapNotNull { i ->
            val y = i * (h + gap)
            if (y + h < top || y > bottom) return@mapNotNull null
            VisiblePage(
                i, w, h,
                PageRegion(0f, max(0f, top - y), min(w, s.w / scale), min(h, bottom - y)),
            )
        }
    }

    /** Draw → render one missing image → redraw, until nothing is missing.
     *  Returns the render count; [limit] means it never settled. */
    private fun settle(
        layers: PageLayers<Image>, s: Screen, shown: List<VisiblePage>, zoom: Float, limit: Int = 60,
    ): Int {
        val fit = s.w / shown[0].widthPt
        val window = max(0, shown.first().index - 1)..min(pageCount - 1, shown.last().index + 1)
        fun bytes(wPt: Float, hPt: Float, scale: Float) =
            (wPt * scale).roundToInt() * (hPt * scale).roundToInt() * 4
        repeat(limit) { renders ->
            layers.retainTiles(shown, fit, zoom)
            val page = shown[0]
            val base = layers.baseScale(page.widthPt, page.heightPt, fit)
            val missing = window.firstOrNull { layers.needsBase(it, base) }
            if (missing != null) {
                layers.putBase(missing, base, Image(bytes(page.widthPt, page.heightPt, base)), window)
            } else {
                val r = layers.nextTile(shown, fit, zoom) ?: return renders
                layers.putTile(r, Image(bytes(r.region.width, r.region.height, r.scale)))
            }
        }
        return limit
    }

    private fun everyView(check: (String, Screen, List<VisiblePage>, Float) -> Unit) {
        for (s in screens) for ((w, h) in pages) for (z in zooms) for (step in 0..9) {
            val shown = visibleAt(s, w, h, z, topPage = 4 + step / 10f)
            if (shown.isNotEmpty()) check("${s.name} ${w}x$h zoom $z step $step", s, shown, z)
        }
    }

    // @spec VIEW-RENDER-001, VIEW-RENDER-002
    @Test
    fun everyScreenPageShapeZoomAndPosition_settlesWithEveryPageShown() = everyView { at, s, shown, z ->
        val layers = images(s.cacheMb)
        val renders = settle(layers, s, shown, z)
        assertTrue("$at: $renders renders", renders <= shown.size * 2 + 2)
        for (p in shown) {
            val base = layers.base(p.index)
            assertNotNull("$at: page ${p.index} blank", base)
            assertFalse("$at: page ${p.index} drawn after release", base!!.released)
        }
    }

    // @spec VIEW-RENDER-003
    @Test
    fun zoomedPages_areSharpAcrossTheWholeViewport() = everyView { at, s, shown, z ->
        val layers = images(s.cacheMb)
        settle(layers, s, shown, z)
        val fit = s.w / shown[0].widthPt
        for (p in shown.filterNot { it.visible.isEmpty }) {
            val base = layers.baseScale(p.widthPt, p.heightPt, fit)
            if (fit * z <= base * OversizedPageMath.OVERSIZE_FACTOR) continue
            val tile = layers.tile(p.index)
            assertNotNull("$at: page ${p.index} left soft", tile)
            assertTrue(
                "$at: tile misses part of the screen",
                OversizedPageMath.covers(tile!!.region, p.visible, slackPt = 0.5f / (fit * z)),
            )
            val area = shown.filterNot { it.visible.isEmpty }.sumOf { it.visible.width.toDouble() * it.visible.height }
            val affordable = sqrt(s.cacheMb * mb / 3 / (4 * area))
            val resolved = sqrt(tile.image.bytes / (4.0 * tile.region.width * tile.region.height))
            assertTrue("$at: tile at $resolved", resolved >= min((fit * z).toDouble(), affordable) * 0.95)
        }
    }

    // A page edge resting a hair inside the screen gets a budget of a few bytes.
    // @spec VIEW-RENDER-002
    @Test
    fun hairlineOfAPageOnScreen_stillSettles() {
        for (s in screens) for ((w, h) in pages) for (z in zooms) for (hair in listOf(0.001f, 0.004f, 0.01f, 0.05f, 0.3f, 1f)) {
            val scale = s.w / w * z
            val right = min(w, s.w / scale)
            val shown = listOf(
                VisiblePage(4, w, h, PageRegion(0f, h - hair, right, h)),
                VisiblePage(5, w, h, PageRegion(0f, 0f, right, min(h, s.h / scale))),
            )
            assertTrue("${s.name} ${w}x$h zoom $z hair $hair", settle(images(s.cacheMb), s, shown, z) < 60)
        }
    }

    // @spec VIEW-RENDER-007
    @Test
    fun pageRenderedAtReducedResolution_getsASharpTileAtFitWidth() {
        val s = screens[1]
        val shown = visibleAt(s, 612f, 792f, 1f, topPage = 4f)
        val fit = s.w / 612f
        val base = images(96).baseScale(612f, 792f, fit)
        for ((quality, sharpened) in listOf(1f to false, 0.5f to true)) {
            val layers = images(96)
            for (p in shown) layers.putBase(p.index, base, Image(mb), 3..6, quality)
            assertEquals(sharpened, layers.nextTile(shown, fit, 1f) != null)
        }
    }

    // @spec VIEW-RENDER-004
    @Test
    fun scrollingAndZooming_staysInsideTheMemoryBudget() {
        for (s in screens) for ((w, h) in pages) {
            val layers = images(s.cacheMb)
            for (z in zooms) for (step in 0..20) {
                val shown = visibleAt(s, w, h, z, topPage = 2 + step * 0.35f)
                if (shown.isEmpty()) continue
                assertTrue("${s.name} ${w}x$h zoom $z step $step never settles", settle(layers, s, shown, z) < 60)
                // One stale tile may still sit beside its fresh neighbours.
                val limit = s.cacheMb.toLong() * mb * 4 / 3
                assertTrue("${s.name} ${w}x$h zoom $z: ${layers.bytes / mb} MB", layers.bytes <= limit)
            }
        }
    }

    // @spec VIEW-RENDER-001
    @Test
    fun overBudget_evictsOnlyPagesOffScreen_farthestFirst() {
        val layers = images(3) // base budget 2 MB
        val old = Image(mb)
        layers.putBase(0, 1f, old, 0..1)
        layers.putBase(4, 1f, Image(mb), 4..6)
        layers.putBase(5, 1f, Image(mb), 4..6)
        assertTrue(old.released)
        layers.putBase(6, 1f, Image(mb), 4..6)
        for (p in 4..6) assertNotNull("visible page $p evicted", layers.base(p))
    }

    // @spec VIEW-RENDER-005
    @Test
    fun resolutionChange_keepsTheOldImageUntilTheNewOneLands() {
        val layers = images(96)
        val old = Image(mb)
        layers.putBase(3, 1f, old, 2..4)
        assertTrue(layers.needsBase(3, 2f))
        assertEquals(old, layers.base(3))
        layers.putBase(3, 2f, Image(mb), 2..4)
        assertTrue(old.released)
        assertFalse(layers.needsBase(3, 2f))
    }

    // @spec VIEW-RENDER-006
    @Test
    fun memoryPressure_neverDropsAPageOnScreen() {
        val layers = images(96)
        for (p in 0..5) layers.putBase(p, 1f, Image(mb), 0..5)
        val sharp = Image(mb)
        layers.putTile(TileRequest(3, 2f, 2f, PageRegion(0f, 0f, 1f, 1f)), sharp)
        layers.trimTo(2..4)
        assertNull(layers.base(0))
        for (p in 2..4) assertNotNull(layers.base(p))
        assertFalse(sharp.released)
        layers.clearTiles()
        assertTrue(sharp.released)
    }
}
