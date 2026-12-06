package com.lumen.app.ui.viewer

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** One on-screen page and the part of it the viewport shows, in page-local points. */
data class VisiblePage(val index: Int, val widthPt: Float, val heightPt: Float, val visible: PageRegion)

/** A sharp render to make: [region] of [page] at [scale]. [wantedScale] is what the
 *  zoom asked for; [scale] is lower only when the memory budget cannot hold it. */
data class TileRequest(val page: Int, val wantedScale: Float, val scale: Float, val region: PageRegion)

/**
 * The images the viewer holds, in two layers: a whole-page *base* at fit-to-width
 * resolution for every page near the viewport, and a sharp *tile* of just the
 * on-screen part of each visible page when zoomed past what the base resolves.
 *
 * Every request must be satisfiable and must stay satisfied, or draw → render →
 * redraw never ends and the page flashes. So eviction never takes a page in the
 * current window, each visible page has its own tile, and a tile that cannot fit
 * the budget loses resolution, never coverage.
 *
 * Free of Android types so the draw/render loop runs in JVM tests. Main thread only.
 */
// @spec VIEW-RENDER-001, VIEW-RENDER-002, VIEW-RENDER-003, VIEW-RENDER-004
class PageLayers<B : Any>(
    cacheBytes: Int,
    private val bytesOf: (B) -> Int,
    private val release: (B) -> Unit,
) {
    class Tile<B>(val wantedScale: Float, val region: PageRegion, val image: B)
    /** [quality] is the fraction of [scale] the image resolves: under 1 after a reduced retry. */
    private class Base<B>(val scale: Float, val quality: Float, val image: B)

    private val tileBudget = cacheBytes / 3
    private val baseBudget = cacheBytes - tileBudget
    /** Two half-visible pages, two prefetched ones, and a viewport's worth between them. */
    private val basePageCap = baseBudget / 6

    private val bases = HashMap<Int, Base<B>>()
    private val tiles = HashMap<Int, Tile<B>>()

    val bytes: Long
        get() = baseBytes() + tiles.values.sumOf { bytesOf(it.image).toLong() }

    fun base(page: Int): B? = bases[page]?.image
    fun tile(page: Int): Tile<B>? = tiles[page]

    fun baseScale(widthPt: Float, heightPt: Float, fitScale: Float): Float =
        OversizedPageMath.cappedScale(widthPt, heightPt, fitScale, MAX_DIM, basePageCap).coerceAtLeast(0.1f)

    /** True until [page] has a base made for [scale]; an outdated one keeps drawing meanwhile. */
    fun needsBase(page: Int, scale: Float): Boolean = bases[page]?.scale != scale

    /** Store a base, then evict pages outside [window], farthest first, to fit the budget. */
    fun putBase(page: Int, scale: Float, image: B, window: IntRange, quality: Float = 1f) {
        bases.put(page, Base(scale, quality, image))?.let { release(it.image) }
        while (baseBytes() > baseBudget) {
            val victim = bases.keys.filter { it !in window }.maxByOrNull { abs(it - window.first) } ?: return
            bases.remove(victim)?.let { release(it.image) }
        }
    }

    /**
     * The next sharp render the viewport needs, or null when it is settled. The budget
     * is split by visible area, so resolution is even across pages on screen together.
     */
    fun nextTile(
        shown: List<VisiblePage>,
        fitScale: Float,
        zoom: Float,
        skip: (page: Int, wantedScale: Float) -> Boolean = { _, _ -> false },
    ): TileRequest? {
        val wanted = fitScale * sharpZoom(zoom)
        val totalArea = shown.sumOf { it.visible.area }
        val halfPixel = 0.5f / (fitScale * zoom)
        for (p in shown) {
            if (p.visible.isEmpty || !needsTile(p, fitScale, wanted) || skip(p.index, wanted)) continue
            val tile = tiles[p.index]
            val covered = tile != null && OversizedPageMath.covers(tile.region, p.visible, slackPt = halfPixel)
            if (covered && tile.wantedScale >= wanted) continue
            val budget = tileBudget * (p.visible.area / totalArea)
            // Under the exact fit, and the byte count rounded up: a cropped region never covers.
            val scale = min(wanted, (sqrt(budget / (4.0 * p.visible.area)) * 0.995).toFloat())
            if (scale <= resolvedScale(p, fitScale)) continue
            val region = OversizedPageMath.regionForViewport(p.widthPt, p.heightPt, p.visible, scale, ceil(budget).toInt())
            return TileRequest(p.index, wanted, scale, region.snapToPixels(scale))
        }
        return null
    }

    fun putTile(request: TileRequest, image: B) {
        tiles.put(request.page, Tile(request.wantedScale, request.region, image))?.let { release(it.image) }
    }

    /** Drop tiles whose page left the screen or whose base is now sharp enough alone. */
    fun retainTiles(shown: List<VisiblePage>, fitScale: Float, zoom: Float) {
        if (tiles.isEmpty()) return
        val wanted = fitScale * sharpZoom(zoom)
        val keep = shown.filter { needsTile(it, fitScale, wanted) }.map { it.index }
        for (page in tiles.keys - keep.toSet()) tiles.remove(page)?.let { release(it.image) }
    }

    /** Memory pressure: give back the pages outside [window]. */
    // @spec VIEW-RENDER-006
    fun trimTo(window: IntRange) {
        for (page in bases.keys.filter { it !in window }) bases.remove(page)?.let { release(it.image) }
    }

    fun clearTiles() {
        tiles.values.forEach { release(it.image) }
        tiles.clear()
    }

    fun clear() {
        trimTo(IntRange.EMPTY)
        clearTiles()
    }

    private fun baseBytes(): Long = bases.values.sumOf { bytesOf(it.image).toLong() }

    private fun needsTile(p: VisiblePage, fitScale: Float, wanted: Float): Boolean =
        wanted > resolvedScale(p, fitScale) * OversizedPageMath.OVERSIZE_FACTOR

    private fun resolvedScale(p: VisiblePage, fitScale: Float): Float =
        baseScale(p.widthPt, p.heightPt, fitScale) * (bases[p.index]?.quality ?: 1f)

    private val PageRegion.area: Double get() = if (isEmpty) 0.0 else width.toDouble() * height

    /** Whole device pixels, so a tile lands exactly over the base it sharpens. */
    private fun PageRegion.snapToPixels(scale: Float) = PageRegion(
        floor(left * scale) / scale,
        floor(top * scale) / scale,
        ceil(right * scale) / scale,
        ceil(bottom * scale) / scale,
    )

    companion object {
        /** Hard cap on either side of a base image. */
        const val MAX_DIM = 4096f
        private const val ZOOM_STEP = 1.25

        /** [zoom] rounded up to a step, so a pinch re-renders per step, not per frame. */
        internal fun sharpZoom(zoom: Float): Float {
            if (zoom <= 1f) return 1f
            return ZOOM_STEP.pow(ceil(ln(zoom.toDouble()) / ln(ZOOM_STEP) - 1e-3)).toFloat()
        }
    }
}
