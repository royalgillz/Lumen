package com.lumen.app.ui.viewer

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.util.SizeF
import android.view.ActionMode
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.core.animation.doOnEnd
import androidx.core.view.ViewCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Custom Android View that draws an entire PDF onto a single Canvas through a
 * single Matrix. Pan and pinch transform the matrix; pages are rendered as
 * Bitmaps via [MuPdfPageRenderer] and blitted at matrix-mapped page rects.
 *
 * The whole document is one continuous canvas, so panning across page edges
 * is just a translate — no per-page-pager handoff. Horizontal mode lays the
 * pages out side-by-side instead of stacked.
 */
class PdfDocumentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onPageChanged(currentPage: Int, totalPages: Int)
        fun onSingleTap()
        fun onLinkTap(target: LinkTarget)
        /** Every page of which something is on screen, reported while drawing. */
        fun onPagesShown(pages: IntRange) = Unit
        fun onZoomChanged(zoom: Float)
        /** True while the fast-scroll thumb is being dragged or a fling is
         *  running — the chrome layer yields to the thumb during scroll. */
        fun onScrollActivityChanged(active: Boolean) {}
        fun onSelectionChanged(active: Boolean) {}
    }

    private var listener: Listener? = null
    private var renderer: MuPdfPageRenderer? = null

    private val matrix = Matrix()
    private val matrixValues = FloatArray(9)
    private val inverseMatrix = Matrix()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var pageSizes: List<SizeF> = emptyList()
    /** In-flight page-size load for the current renderer; cancelled on swap so a
     *  stale load can't publish the old document's layout against the new one. */
    private var pageSizesJob: Job? = null
    /** doc-space y-offset (vertical) or x-offset (horizontal) for the top-left of each page. */
    private var pageOffsets: FloatArray = FloatArray(0)
    private var docContentWidth = 0f
    private var docContentHeight = 0f
    private var fitScale = 1f
    private var scrollHorizontal = false
    private var pendingInitialPage = 0
    private var pageCount = 0
    /** True once the matrix has been positioned for the current document, so resizes
     *  preserve the user's zoom/scroll instead of snapping back to the initial page. */
    private var hasPositioned = false
    /** The page the view was last sent to, or -1 once the reader has moved the view.
     *  It counts as the current page meanwhile: near the end of the document, or
     *  with short pages, position alone would name a neighbour. */
    private var jumpTarget = -1

    /** [jumpTarget] was reached at a match or a link's target, not at the top of the page. */
    private var jumpedToMatch = false

    /** How far below the top of [jumpTarget] a link led. */
    private var jumpY: Float? = null

    /** Zoom, and the document point at the centre of the screen. Both hold for any size of view.
     *  A link's target is not in the centre but at the top edge, so that is kept as [jumpY]. */
    class Position(
        val horizontal: Boolean, val zoom: Float, val x: Float, val y: Float, val jumpY: Float? = null,
    )

    /** Where to go instead of the initial page, until the view is positioned. */
    private var pendingPosition: Position? = null

    /** The place to give to the view that follows this one; null when the page alone says it. */
    // @spec VIEW-SESS-004
    fun position(): Position? {
        if (!hasPositioned) return pendingPosition
        if (jumpTarget >= 0 && !jumpedToMatch && abs(currentZoom() - 1f) < 0.01f) return null
        val center = viewportCenterDoc()
        val atEnd = !scrollHorizontal && jumpTarget < 0 && isAtEnd()
        return Position(
            scrollHorizontal, currentZoom(), center[0], if (atEnd) docContentHeight else center[1],
            jumpY.takeIf { jumpTarget >= 0 },
        )
    }

    /** What a scroll offset millions of pixels long was too coarse to take of the last drag step. */
    private var dragRestX = 0f
    private var dragRestY = 0f

    /**
     * Device-aware cache budget. Bitmap pixels live in the native heap (API 26+),
     * which `largeHeap` does not bound, so a fixed ceiling is the bug pattern this
     * whole effort is removing. Derive from [ActivityManager.getLargeMemoryClass]
     * as a device-tier proxy (it governs Dalvik, not these native pixels, so it is
     * a tier signal — not a hard bound) and clamp to a sane band.
     */
    private val cacheMaxBytes: Int = run {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val largeClassMb = am?.largeMemoryClass ?: 96
        val quarterMb = (largeClassMb * 0.25f).toInt()
        quarterMb.coerceIn(CACHE_FLOOR_MB, CACHE_CEIL_MB) * 1024 * 1024
    }

    /** Every image on screen: whole-page bases plus sharp on-screen tiles. */
    private val layers = PageLayers<Bitmap>(
        cacheMaxBytes,
        bytesOf = { it.byteCount },
        release = { it.recycle() },
    )
    /** Pages whose base is on screen or prefetched; eviction never touches them. */
    private var layerWindow: IntRange = IntRange.EMPTY
    private val baseRenders = HashMap<Int, Job>()
    /** Failed attempts per page; each retry halves the resolution, then gives up
     *  until the page is scrolled away and back. */
    private val baseFailures = HashMap<Int, Int>()
    /** One sharp render at a time, never cancelled by panning: a cancelled native
     *  render still runs to the end, so restarting per frame would never finish one. */
    private var tileJob: Job? = null
    private val tileFailures = HashMap<Int, Float>()

    /** Per-page link lists, prefetched for visible pages so tap hit-testing is
     *  synchronous. Probing on tap had to wait on the document mutex behind any
     *  in-flight render, which made the controls toggle feel dead during heavy
     *  rendering. Small lists; cleared per document. */
    private val linkCache = HashMap<Int, List<MuPdfPageRenderer.LinkInfo>>()
    private val linkFetchesInFlight = HashSet<Int>()

    // ── Text selection (long-press → word → drag handles → floating menu) ────
    /** Optional word source that can serve scanned/OCR pages (no text layer);
     *  when unset, selection falls back to the renderer's structured text. */
    var wordProvider: (suspend (Int) -> List<MuPdfPageRenderer.WordBox>)? = null
    private val wordCache = HashMap<Int, List<MuPdfPageRenderer.WordBox>>()
    private var selectionPage = -1
    /** Word-range math lives in the JVM-testable model; the view owns only the
     *  gesture and draw wiring around it. */
    private var selection: TextSelectionModel? = null
        set(value) {
            val changed = (value == null) != (field == null)
            field = value
            if (changed) listener?.onSelectionChanged(value != null)
        }
    /** Which handle the finger holds mid-drag (null = no drag). The model can
     *  swap the role mid-drag when a handle crosses its counterpart. */
    private var draggingSelectionStart: Boolean? = null

    /** Where the Back gesture is kept off the handles now. */
    private var handleRects = emptyList<Rect>()
    private var actionMode: ActionMode? = null
    /** True while the floating menu is intentionally re-anchored (handle drag);
     *  suppresses the destroy callback's selection clear. */
    private var actionModeRestarting = false
    private val selectionPaint = Paint().apply {
        color = Color.argb(80, 0x2A, 0x4D, 0x3A) // translucent ForestGreen
        style = Paint.Style.FILL
    }
    private val selectionHandlePaint = Paint().apply {
        color = Color.argb(235, 0x2A, 0x4D, 0x3A)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val handlePath = Path()

    /** One page's highlight rects, in page-pt coordinates. */
    data class PageHighlightSet(
        val rects: List<RectF>,
        val pageWidthPts: Float,
        val pageHeightPts: Float,
    )

    /** Highlights for every computed match page — visible neighbours paint too,
     *  not just the centre page. */
    private var highlightsByPage: Map<Int, PageHighlightSet> = emptyMap()
    /** Page holding the actively-focused occurrence, or -1. */
    private var highlightActivePage: Int = -1
    /** Index into the active page's rects of the focused occurrence, or -1. */
    private var highlightActiveIndex: Int = -1
    /** Rectangles of the active match: one per text line it covers. */
    private var highlightActiveCount: Int = 1
    /** Last (page, index) auto-panned to, so map growth doesn't re-pan. */
    private var lastEnsuredActivePage: Int = -1
    private var lastEnsuredActiveIndex: Int = -1

    private val bgPaint = Paint().apply { color = 0xFF_141414.toInt() }
    private val pagePaint = Paint().apply { color = Color.WHITE; isAntiAlias = false }
    private val dividerPaint = Paint().apply {
        color = 0x33_FFFFFF.toInt()
        strokeWidth = context.resources.displayMetrics.density * 1f
    }
    private val highlightPaint = Paint().apply {
        color = Color.argb(89, 0xD4, 0xA2, 0x4C)
        style = Paint.Style.FILL
    }
    private val highlightActivePaint = Paint().apply {
        color = Color.argb(150, 0xD4, 0xA2, 0x4C)
        style = Paint.Style.FILL
    }
    private val highlightActiveStroke = Paint().apply {
        color = Color.argb(255, 0xB5, 0x7E, 0x1F)
        style = Paint.Style.STROKE
        strokeWidth = context.resources.displayMetrics.density * 1.5f
        isAntiAlias = true
    }
    private val bitmapPaint = Paint().apply { isFilterBitmap = true; isAntiAlias = false }

    // ── Fast-scroll thumb (Drive-style) ───────────────────────────────────────
    private val scrollThumbPaint = Paint().apply {
        color = 0xCC_9E9E9E.toInt()
        isAntiAlias = true
    }
    private val scrollThumbActivePaint = Paint().apply {
        color = 0xFF_D4A24C.toInt() // AmberAccent
        isAntiAlias = true
    }
    private val bubblePaint = Paint().apply {
        color = 0xF0_2A4D3A.toInt() // ForestGreen, near-opaque
        isAntiAlias = true
    }
    private val bubbleTextPaint = Paint().apply {
        color = Color.WHITE
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
        textSize = context.resources.displayMetrics.scaledDensity * 14f
    }
    private val density = context.resources.displayMetrics.density
    /** 0..1 alpha for the auto-hiding thumb. */
    private var scrollbarAlpha = 0f
    private var scrollbarAnimator: ValueAnimator? = null
    private var isDraggingThumb = false
    private var thumbGrabOffsetY = 0f
    private val hideScrollbarRunnable = Runnable { fadeScrollbar(false) }

    private val scaleDetector: ScaleGestureDetector
    private val gestureDetector: GestureDetector
    private val scroller = OverScroller(context, DecelerateInterpolator())
    private var flingJob: Runnable? = null

    /** This touch stopped a fling; it is no tap on what happened to be under the finger. */
    private var stoppedFling = false

    /** What the listener was told last. */
    private var pagesShown = IntRange.EMPTY
    private var animator: ValueAnimator? = null
    /** Page under the viewport centre when the finger went down. */
    private var dragStartPage = 0
    /** True once the current touch has scaled the page. */
    private var scaledThisTouch = false

    private var lastEmittedPage = -1
    private var lastEmittedZoom = -1f
    /** Debounced page announcement for screen readers — a fling crosses many
     *  pages; only the one it settles on should be spoken. */
    private var announcePageRunnable: Runnable? = null

    private val tmpRect = RectF()
    private val tmpPagePt = FloatArray(2)

    init {
        setBackgroundColor(0xFF_141414.toInt())
        scaleDetector = ScaleGestureDetector(context, ScaleListener())
        gestureDetector = GestureDetector(context, GestureListener())
        // Handles no keys. With focus the pages were tinted grey after a key press, and
        // closing them passed the focus on to the search field, which opened the keyboard.
        // @spec VIEW-RENDER-009
        isFocusable = false
    }

    fun setListener(l: Listener?) {
        listener = l
    }

    // @spec VIEW-PILL-004
    private var scrollActivityReported = false
    private fun emitScrollActivity() {
        val active = isDraggingThumb || flingJob != null
        if (active != scrollActivityReported) {
            scrollActivityReported = active
            listener?.onScrollActivityChanged(active)
        }
    }

    /** Stop a running fling or animation where it is. */
    // @spec VIEW-PAGE-006
    private fun stopMotion() {
        scroller.forceFinished(true)
        flingJob?.let { removeCallbacks(it) }
        flingJob = null
        emitScrollActivity()
        animator?.cancel()
    }

    /**
     * Theme the canvas surround. The background was hardcoded dark, which clashed
     * with the light theme (and contradicted the Drive-style neutral-surround
     * decision). The host passes Material colours on composition.
     */
    fun setCanvasColors(background: Int, divider: Int) {
        if (bgPaint.color == background && dividerPaint.color == divider) return
        bgPaint.color = background
        dividerPaint.color = divider
        setBackgroundColor(background)
        invalidate()
    }

    fun setRenderer(renderer: MuPdfPageRenderer?, initialPage: Int, position: Position? = null) {
        // The host wires the same document from both the view factory and a state
        // effect; starting over would blank the pages and drop the highlights.
        if (renderer != null && renderer === this.renderer) return
        // Drop everything tied to the previous document.
        cancelAllRenders()
        pageSizesJob?.cancel()
        pageSizesJob = null
        layers.clear()
        stopMotion()
        matrix.reset()
        hasPositioned = false
        jumpTarget = -1

        this.renderer = renderer
        linkCache.clear()
        pagesShown = IntRange.EMPTY
        linkFetchesInFlight.clear()
        pendingInitialPage = initialPage
        pendingPosition = position
        pageSizes = emptyList()
        pageOffsets = FloatArray(0)
        docContentWidth = 0f
        docContentHeight = 0f
        pageCount = renderer?.pageCount ?: 0
        lastEmittedPage = -1
        lastEmittedZoom = -1f
        highlightsByPage = emptyMap()
        highlightActivePage = -1
        highlightActiveIndex = -1
        lastEnsuredActivePage = -1
        lastEnsuredActiveIndex = -1
        wordCache.clear()
        dismissSelection()

        if (renderer != null) {
            pageSizesJob = scope.launch { loadPageSizes(renderer) }
        }
        invalidate()
    }

    fun setScrollHorizontal(horizontal: Boolean) {
        if (scrollHorizontal == horizontal) return
        stopMotion()
        val anchorPage = currentPageIndex()
        scrollHorizontal = horizontal
        if (pageSizes.isNotEmpty() && width > 0 && height > 0) {
            val zoom = currentZoom().coerceIn(ZOOM_MIN, ZOOM_MAX)
            relayoutPages()
            setMatrix(zoom, 0f, 0f)
            jumpToPage(anchorPage, animate = false)
        }
        invalidate()
    }

    /** With [allowPan] false the active occurrence is painted but the view stays put,
     *  now and on later calls that repeat the same occurrence. */
    fun setHighlights(
        byPage: Map<Int, PageHighlightSet>,
        activePage: Int,
        activeIndex: Int = -1,
        activeCount: Int = 1,
        allowPan: Boolean = true,
    ) {
        highlightsByPage = byPage
        highlightActivePage = activePage
        highlightActiveCount = activeCount
        val activeRects = byPage[activePage]?.rects.orEmpty()
        highlightActiveIndex =
            if (activeRects.isEmpty()) -1 else activeIndex.coerceIn(-1, activeRects.size - 1)
        // The reader stepped to a match before the document had its position.
        if (!hasPositioned && allowPan) pendingPosition = null
        // Until the document has its position, positionInitially decides on the pan.
        if (hasPositioned || !allowPan) panToNewActiveHighlight(allowPan)
        invalidate()
    }

    /**
     * Auto-pan only when the ACTIVE occurrence changes. The background count
     * pass updates the map page by page; panning on every update would yank
     * the viewport back to the match while the user scrolls elsewhere.
     */
    private fun panToNewActiveHighlight(allowPan: Boolean) {
        if (highlightActivePage == lastEnsuredActivePage &&
            highlightActiveIndex == lastEnsuredActiveIndex
        ) return
        lastEnsuredActivePage = highlightActivePage
        lastEnsuredActiveIndex = highlightActiveIndex
        if (allowPan) ensureActiveHighlightVisible()
    }

    fun clearHighlight() {
        if (highlightsByPage.isEmpty() && highlightActivePage < 0) return
        highlightsByPage = emptyMap()
        highlightActivePage = -1
        highlightActiveIndex = -1
        lastEnsuredActivePage = -1
        lastEnsuredActiveIndex = -1
        invalidate()
    }

    /**
     * Pan (never zoom) so the active occurrence is brought into the viewport when
     * it is currently off-screen — mirrors the browser Ctrl+F "scroll to current
     * match" behaviour.
     */
    // @spec VIEW-PAGE-002
    private fun ensureActiveHighlightVisible() {
        val idx = highlightActiveIndex
        val activeSet = highlightsByPage[highlightActivePage] ?: return
        if (idx < 0 || idx >= activeSet.rects.size) return
        if (highlightActivePage !in 0 until pageCount) return
        if (pageSizes.isEmpty() || width == 0 || height == 0) return
        val pageSize = pageSizes.getOrNull(highlightActivePage) ?: return
        // Judge visibility from where the jump to the match page ends, not from mid-way.
        // A zoom that ends may start the settle on a page, hence the loop.
        while (animator?.isRunning == true) animator?.end()
        stopMotion()
        val docRect = docRectForPage(highlightActivePage, pageSize)
        val sx = if (activeSet.pageWidthPts > 0f) pageSize.width / activeSet.pageWidthPts else 1f
        val sy = if (activeSet.pageHeightPts > 0f) pageSize.height / activeSet.pageHeightPts else 1f
        val r = activeSet.rects[idx]
        tmpRect.set(
            docRect.left + r.left * sx,
            docRect.top + r.top * sy,
            docRect.left + r.right * sx,
            docRect.top + r.bottom * sy,
        )
        matrix.mapRect(tmpRect)
        val fullyVisible = tmpRect.top >= 0f && tmpRect.bottom <= height &&
            tmpRect.left >= 0f && tmpRect.right <= width
        if (fullyVisible) return
        val dx = width / 2f - tmpRect.centerX()
        val dy = height / 2f - tmpRect.centerY()
        matrix.postTranslate(dx, dy)
        clampMatrix()
        jumpTarget = highlightActivePage
        jumpedToMatch = true
        jumpY = null
        maybeEmitPageChange()
    }

    /** Shows page [index] from its top, or from [y] points below it. */
    // @spec VIEW-PAGE-001, VIEW-PAGE-003, VIEW-LINK-006
    fun jumpToPage(index: Int, animate: Boolean = true, y: Float? = null) {
        if (index !in 0 until pageCount) return
        // Page navigation clears the selection; the same-page settle of the
        // horizontal snap is not navigation and keeps it.
        // @spec VIEW-SEL-006
        if (selection != null && index != selectionPage) dismissSelection()
        if (pageSizes.isEmpty() || pageOffsets.isEmpty() || width == 0 || height == 0) {
            pendingInitialPage = index
            pendingPosition = null
            return
        }
        stopMotion()
        jumpTarget = index
        jumpedToMatch = y != null
        jumpY = y
        maybeEmitPageChange()
        val offset = pageOffsets[index]
        val below = (y ?: 0f).coerceIn(0f, pageSizes[index].height)
        val zoom = currentZoom()
        val targetTx: Float
        val targetTy: Float
        if (scrollHorizontal) {
            val pageWidth = pageSizes[index].width
            val scaledPageW = pageWidth * fitScale * zoom
            targetTx = -(offset * fitScale * zoom) + max(0f, (width - scaledPageW) / 2f)
            val top = docRectForPage(index, pageSizes[index]).top + below
            targetTy = clampedTy(zoom, if (y == null) currentTy() else -top * fitScale * zoom)
        } else {
            // Keep the reader's sideways position, moved only as far as it takes for
            // the page to fill the screen, or to be wholly on it when narrower.
            val docRect = docRectForPage(index, pageSizes[index])
            val leftAligned = -docRect.left * fitScale * zoom
            val rightAligned = width - docRect.right * fitScale * zoom
            targetTx = currentTx().coerceIn(min(leftAligned, rightAligned), max(leftAligned, rightAligned))
            targetTy = -((offset + below) * fitScale * zoom)
        }
        if (animate) {
            animateMatrixTo(zoom, targetTx, targetTy)
        } else {
            setMatrix(zoom, targetTx, targetTy)
            clampMatrix()
            invalidate()
        }
    }

    /** Back to a [place] this view was at, on page [index]. */
    // @spec VIEW-LINK-007
    fun returnTo(index: Int, place: Position?) {
        val spot = place?.takeIf { it.horizontal == scrollHorizontal }
        if (pageOffsets.isEmpty() || width == 0 || height == 0) {
            pendingInitialPage = index
            pendingPosition = spot
            return
        }
        if (index !in 0 until pageCount) return
        stopMotion()
        dismissSelection()
        if (spot == null) {
            // The page as it opens, not at the zoom used meanwhile.
            setMatrix(1f, 0f, 0f)
            jumpToPage(index, animate = false)
        } else {
            jumpTarget = index
            jumpedToMatch = true
            jumpY = null
            restoreView(spot.zoom, spot.x, spot.y)
            spot.jumpY?.let { jumpToPage(index, animate = false, y = it) }
            invalidate()
            maybeEmitPageChange()
        }
        maybeEmitZoomChange()
    }

    fun zoomBy(factor: Float, focusX: Float = width / 2f, focusY: Float = height / 2f) {
        val current = currentZoom()
        val target = (current * factor).coerceIn(ZOOM_MIN, ZOOM_MAX)
        if (abs(target - current) < 1e-3f) return
        animateZoom(target, focusX, focusY)
    }

    fun resetZoom() {
        if (abs(currentZoom() - 1f) < 1e-3f) return
        animateZoom(1f, width / 2f, height / 2f)
    }

    /**
     * The page the view was last sent to or, once the reader has moved the view, the
     * first page whose middle is on screen. A page too tall for that counts while it
     * holds the viewport centre. At the end of the document it is the last page.
     * Horizontal pages settle centred, so there the centre always decides.
     */
    // @spec VIEW-PAGE-001
    fun currentPageIndex(): Int {
        if (jumpTarget >= 0) return jumpTarget
        var page = centerPageIndex()
        if (scrollHorizontal) return page
        if (isAtEnd()) return pageCount - 1
        val top = -currentTy() / (fitScale * currentZoom())
        while (page > 0 && pageOffsets[page - 1] + pageSizes[page - 1].height / 2f >= top) page--
        return page
    }

    /** Vertical mode: a document longer than the screen is scrolled to its very end. */
    private fun isAtEnd(viewHeight: Int = height): Boolean {
        val endTy = viewHeight - docContentHeight * fitScale * currentZoom()
        return endTy < -1f && currentTy() <= endTy + 1f
    }

    private fun centerPageIndex(): Int {
        if (pageOffsets.isEmpty()) return 0
        val zoom = currentZoom()
        val centerDocCoord = if (scrollHorizontal) {
            (-currentTx() + width / 2f) / (fitScale * zoom)
        } else {
            (-currentTy() + height / 2f) / (fitScale * zoom)
        }
        // Find the page whose [offset, offset+size] contains centerDocCoord.
        var lo = 0
        var hi = pageOffsets.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (pageOffsets[mid] <= centerDocCoord) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun currentZoom(): Float {
        matrix.getValues(matrixValues)
        val rawScale = matrixValues[Matrix.MSCALE_X]
        if (fitScale <= 0f) return 1f
        return rawScale / fitScale
    }

    // ── View overrides ────────────────────────────────────────────────────────

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0 || pageSizes.isEmpty()) return
        if (!hasPositioned) {
            // First real layout: open at the requested page, zoom 1.
            relayoutPages()
            positionInitially()
        } else {
            // A page turn still running holds the scale of the old size.
            // @spec VIEW-PAGE-008
            if (jumpTarget >= 0 && animator?.isRunning == true) animator?.end()
            // Later resizes (e.g. the toolbar auto-hiding) must NOT reset the user's
            // zoom — preserve the zoom and keep the same doc point centred.
            val zoom = currentZoom().coerceIn(ZOOM_MIN, ZOOM_MAX)
            val center = viewportCenterDoc()
            // A reader at the end stays there, or the toolbar would undo the last page.
            val atEnd = !scrollHorizontal && jumpTarget < 0 && isAtEnd(oldh)
            relayoutPages()
            // The first and last page lie at the edge of the view, not around its centre.
            // @spec VIEW-PAGE-008
            val x = if (scrollHorizontal && jumpTarget >= 0 && zoom <= SNAP_ZOOM_MAX) {
                pageOffsets[jumpTarget] + pageSizes[jumpTarget].width / 2f
            } else center[0]
            restoreView(zoom, x, if (atEnd) docContentHeight else center[1])
            // A link's target is at the top edge, which the bar and the keyboard move.
            // @spec VIEW-LINK-006
            if (!scrollHorizontal && jumpTarget >= 0) jumpY?.let { jumpToPage(jumpTarget, animate = false, y = it) }
            invalidate()
            maybeEmitPageChange()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.registerComponentCallbacks(memoryCallbacks)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        actionMode?.finish()
        runCatching { context.unregisterComponentCallbacks(memoryCallbacks) }
        stopMotion()
        announcePageRunnable?.let { removeCallbacks(it) }
        announcePageRunnable = null
        removeCallbacks(hideScrollbarRunnable)
        scrollbarAnimator?.cancel()
        scope.cancel()
        layers.clear()
    }

    /**
     * Give memory back in the order the reader would miss it least: off-screen
     * pages, then (once hidden) sharp tiles, then everything. What is being looked
     * at is never dropped — re-rendering it would flash and need the memory again.
     */
    // @spec VIEW-RENDER-006
    private val memoryCallbacks = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            when {
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> layers.clear()
                level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                    layers.trimTo(layerWindow)
                    layers.clearTiles()
                }
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> layers.trimTo(layerWindow)
            }
            trimDecodeStore(
                empty = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            )
            invalidate()
        }

        @Deprecated("Required by ComponentCallbacks")
        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) { /* no-op */ }

        @Deprecated("Required by ComponentCallbacks")
        override fun onLowMemory() {
            layers.trimTo(layerWindow)
            trimDecodeStore(empty = true)
            invalidate()
        }
    }

    /** MuPDF keeps up to 256 MB of decoded images and fonts in native memory. */
    // @spec VIEW-RENDER-008
    private fun trimDecodeStore(empty: Boolean) {
        scope.launch(Dispatchers.IO) {
            if (empty) com.artifex.mupdf.fitz.Context.emptyStore()
            else com.artifex.mupdf.fitz.Context.shrinkStore(50)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val interrupted = animator?.isRunning == true
            stoppedFling = flingJob != null || interrupted
            stopMotion()
            if (interrupted) {
                jumpTarget = -1
                maybeEmitPageChange()
            }
            dragStartPage = centerPageIndex()
            scaledThisTouch = false
            gestureDetector.setIsLongpressEnabled(true)
        }
        // Selection handles claim the touch before any pan/scroll gesture can;
        // a drag starting off a handle behaves exactly as without a selection.
        // @spec VIEW-SEL-004
        if (handleSelectionHandleTouch(event)) return true
        // Fast-scroll thumb takes priority over pan/zoom when grabbed.
        if (handleThumbTouch(event)) return true

        var handled = scaleDetector.onTouchEvent(event)
        // Also during a pinch, which can end while both fingers are still moving: the first
        // scroll after it would otherwise make up for the whole pinch in one jump.
        // @spec VIEW-ZOOM-002
        handled = gestureDetector.onTouchEvent(event) || handled
        if (event.action == MotionEvent.ACTION_DOWN) {
            // A short document's pages may never leave the window, so a touch also
            // earns failed renders another try.
            // @spec VIEW-RENDER-007
            baseFailures.clear()
            tileFailures.clear()
            invalidate()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            // Drag released without a fling (onFling already ran if there was one,
            // setting flingJob or the pager animator) — settle on the nearest page.
            if (!scaleDetector.isInProgress && flingJob == null &&
                animator?.isRunning != true && !isDraggingThumb
            ) {
                maybeSnapHorizontal()
            }
        }
        return handled || super.onTouchEvent(event)
    }

    private fun maybeSnapHorizontal() {
        if (!scrollHorizontal) return
        if (pageCount == 0 || pageOffsets.isEmpty()) return
        if (currentZoom() > SNAP_ZOOM_MAX) return
        // A plain tap leaves a settled page alone.
        if (jumpTarget >= 0) return
        jumpToPage(currentPageIndex(), animate = true)
    }

    private fun handleThumbTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (thumbIsScrollable() && scrollbarAlpha > 0.05f && thumbHitRect().contains(event.x, event.y)) {
                    isDraggingThumb = true
                    emitScrollActivity()
                    thumbGrabOffsetY = event.y - thumbTopPx()
                    parent?.requestDisallowInterceptTouchEvent(true)
                    removeCallbacks(hideScrollbarRunnable)
                    fadeScrollbar(true)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDraggingThumb) {
                    val track = (height - thumbHeightPx()).coerceAtLeast(1f)
                    val newTop = (event.y - thumbGrabOffsetY).coerceIn(0f, track)
                    scrollToProgress(newTop / track)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDraggingThumb) {
                    isDraggingThumb = false
                    emitScrollActivity()
                    parent?.requestDisallowInterceptTouchEvent(false)
                    pokeScrollbar()
                    invalidate()
                    return true
                }
            }
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pageSizes.isEmpty() || pageCount == 0 || fitScale <= 0f) {
            canvas.drawColor(bgPaint.color)
            return
        }
        canvas.drawColor(bgPaint.color)

        val zoom = currentZoom()
        val visible = visiblePageRange()
        if (visible != pagesShown) {
            pagesShown = visible
            listener?.onPagesShown(visible)
        }
        // Preload a small neighbourhood for smooth scroll.
        val firstPrefetch = max(0, visible.first - 1)
        val lastPrefetch = min(pageCount - 1, visible.last + 1)

        layerWindow = firstPrefetch..lastPrefetch
        cancelOffscreenRenders()

        val shown = visible.map { i ->
            val size = pageSizes[i]
            VisiblePage(i, size.width, size.height, visibleRegion(docRectForPage(i, size), size))
        }
        layers.retainTiles(shown, fitScale, zoom)

        for (i in visible) {
            val docRect = docRectForPage(i, pageSizes[i])
            tmpRect.set(docRect)
            matrix.mapRect(tmpRect)
            canvas.drawRect(tmpRect, pagePaint)
            layers.base(i)?.let { canvas.drawBitmap(it, null, tmpRect, bitmapPaint) }
            // Drawn even while out of date: its region says where it belongs, so
            // a stale tile is softer or partial, never misplaced.
            layers.tile(i)?.let { tile ->
                tmpRect.set(tile.region.left, tile.region.top, tile.region.right, tile.region.bottom)
                tmpRect.offset(docRect.left, docRect.top)
                matrix.mapRect(tmpRect)
                canvas.drawBitmap(tile.image, null, tmpRect, bitmapPaint)
            }
            drawHighlightsForPage(canvas, i, docRect)
            if (i == selectionPage) drawSelection(canvas, docRect)
            // After its picture: links of pages that only flew by would keep the renderer busy.
            if (layers.base(i) != null) prefetchLinks(i)
        }
        // Visible pages queue for the renderer ahead of their off-screen neighbours.
        for (i in visible) scheduleBaseRender(i)
        for (i in layerWindow) scheduleBaseRender(i)
        scheduleTileRender(shown, zoom)
        drawScrollbar(canvas)
        keepBackGestureOffHandles()
    }

    /** The on-screen part of a page, in page-local points. */
    private fun visibleRegion(docRect: RectF, size: SizeF): PageRegion {
        matrix.getValues(matrixValues)
        val s = matrixValues[Matrix.MSCALE_X]
        val left = -matrixValues[Matrix.MTRANS_X] / s - docRect.left
        val top = -matrixValues[Matrix.MTRANS_Y] / s - docRect.top
        return PageRegion(
            left = left.coerceIn(0f, size.width),
            top = top.coerceIn(0f, size.height),
            right = (left + width / s).coerceIn(0f, size.width),
            bottom = (top + height / s).coerceIn(0f, size.height),
        )
    }

    private fun drawHighlightsForPage(canvas: Canvas, pageIndex: Int, docPageRect: RectF) {
        val set = highlightsByPage[pageIndex] ?: return
        if (set.rects.isEmpty()) return
        val pageW = pageSizes.getOrNull(pageIndex)?.width ?: return
        val pageH = pageSizes.getOrNull(pageIndex)?.height ?: return
        // Map page-pt rects → doc-space (translate by page origin) → screen via matrix.
        // Highlights are reported in the same point space MuPDF used for rendering;
        // they may have been computed against a slightly different page size if the
        // PDF reports cropbox != mediabox. Scale to the renderer's bounds.
        val sx = if (set.pageWidthPts > 0f) pageW / set.pageWidthPts else 1f
        val sy = if (set.pageHeightPts > 0f) pageH / set.pageHeightPts else 1f
        val isActivePage = pageIndex == highlightActivePage
        for ((i, rect) in set.rects.withIndex()) {
            tmpRect.set(
                docPageRect.left + rect.left * sx,
                docPageRect.top + rect.top * sy,
                docPageRect.left + rect.right * sx,
                docPageRect.top + rect.bottom * sy,
            )
            matrix.mapRect(tmpRect)
            if (isActivePage && highlightActiveIndex >= 0 && i - highlightActiveIndex in 0 until highlightActiveCount) {
                canvas.drawRect(tmpRect, highlightActivePaint)
                canvas.drawRect(tmpRect, highlightActiveStroke)
            } else {
                canvas.drawRect(tmpRect, highlightPaint)
            }
        }
    }

    // ── Layout & coordinate helpers ───────────────────────────────────────────

    private suspend fun loadPageSizes(renderer: MuPdfPageRenderer) {
        val sizes = renderer.allPageSizes()
        // Identity guard (like prefetchLinks / the word cache): a load that
        // outraced its cancellation on swap must not leave the old document's
        // sizes against the new document's pageCount — onDraw and jumpToPage
        // would index past the shorter list.
        if (this@PdfDocumentView.renderer !== renderer) return
        showPages(sizes)
    }

    internal fun showPages(sizes: List<SizeF>) {
        pageSizes = sizes
        pageCount = sizes.size
        relayoutPages()
        // The view may not have been laid out yet — onSizeChanged will position once
        // we have a real width/height.
        if (width > 0 && height > 0 && !hasPositioned) positionInitially()
        invalidate()
    }

    /** Open at the requested page, zoom 1, and at the tapped match when there is one; or where
     *  the view before this one was. */
    // @spec VIEW-PAGE-002, VIEW-PAGE-004, VIEW-SESS-004
    private fun positionInitially() {
        setMatrix(zoom = 1f, tx = 0f, ty = 0f)
        clampMatrix()
        // The file may have fewer pages now than when the page was saved.
        val position = pendingPosition?.takeIf { it.horizontal == scrollHorizontal }
        pendingPosition = null
        if (position == null) {
            jumpToPage(pendingInitialPage.coerceIn(0, pageCount - 1), animate = false)
        } else {
            restoreView(position.zoom, position.x, position.y)
            position.jumpY?.let { jumpToPage(pendingInitialPage.coerceIn(0, pageCount - 1), animate = false, y = it) }
            maybeEmitPageChange()
        }
        maybeEmitZoomChange()
        hasPositioned = true
        // After rotation or a restore the reader may have left the match's page.
        panToNewActiveHighlight(allowPan = position == null && highlightActivePage == jumpTarget)
    }

    private fun relayoutPages() {
        val n = pageSizes.size
        if (n == 0 || width == 0 || height == 0) return

        val gapPts = GAP_PTS
        val offsets = FloatArray(n)
        var maxWidthPts = 0f
        var maxHeightPts = 0f
        if (scrollHorizontal) {
            var cursor = 0f
            for (i in 0 until n) {
                offsets[i] = cursor
                val sz = pageSizes[i]
                cursor += sz.width + if (i < n - 1) gapPts else 0f
                maxWidthPts = max(maxWidthPts, sz.width)
                maxHeightPts = max(maxHeightPts, sz.height)
            }
            docContentWidth = cursor
            docContentHeight = maxHeightPts
        } else {
            var cursor = 0f
            for (i in 0 until n) {
                offsets[i] = cursor
                val sz = pageSizes[i]
                cursor += sz.height + if (i < n - 1) gapPts else 0f
                maxWidthPts = max(maxWidthPts, sz.width)
                maxHeightPts = max(maxHeightPts, sz.height)
            }
            docContentWidth = maxWidthPts
            docContentHeight = cursor
        }
        pageOffsets = offsets

        // fitScale: pick a base zoom such that "zoom = 1" fits the page snugly.
        fitScale = if (scrollHorizontal) {
            min(width.toFloat() / maxWidthPts, height.toFloat() / maxHeightPts)
        } else {
            width.toFloat() / maxWidthPts
        }
        if (fitScale <= 0f || !fitScale.isFinite()) fitScale = 1f
        // Layout only — callers position the matrix so zoom/scroll can be preserved
        // across resizes.
    }

    /** The doc-space point currently at the centre of the viewport. */
    private fun viewportCenterDoc(): FloatArray {
        matrix.getValues(matrixValues)
        val sx = matrixValues[Matrix.MSCALE_X]
        val tx = matrixValues[Matrix.MTRANS_X]
        val ty = matrixValues[Matrix.MTRANS_Y]
        if (sx <= 0f) return floatArrayOf(0f, 0f)
        return floatArrayOf((width / 2f - tx) / sx, (height / 2f - ty) / sx)
    }

    /** Restore [zoom] with the doc point ([docX], [docY]) centred in the viewport. */
    private fun restoreView(zoom: Float, docX: Float, docY: Float) {
        val scale = fitScale * zoom
        matrix.reset()
        matrix.postScale(scale, scale)
        matrix.postTranslate(width / 2f - docX * scale, height / 2f - docY * scale)
        clampMatrix()
    }

    private fun docRectForPage(pageIndex: Int, pageSize: SizeF): RectF {
        return if (scrollHorizontal) {
            val x = pageOffsets[pageIndex]
            val y = (docContentHeight - pageSize.height) / 2f
            RectF(x, y, x + pageSize.width, y + pageSize.height)
        } else {
            val y = pageOffsets[pageIndex]
            val x = (docContentWidth - pageSize.width) / 2f
            RectF(x, y, x + pageSize.width, y + pageSize.height)
        }
    }

    private fun visiblePageRange(): IntRange {
        if (pageOffsets.isEmpty()) return IntRange.EMPTY
        val zoom = currentZoom()
        val scale = fitScale * zoom
        if (scale <= 0f) return IntRange.EMPTY
        val viewportLo: Float
        val viewportHi: Float
        if (scrollHorizontal) {
            viewportLo = -currentTx() / scale
            viewportHi = (-currentTx() + width) / scale
        } else {
            viewportLo = -currentTy() / scale
            viewportHi = (-currentTy() + height) / scale
        }
        val first = findFirstPageOverlapping(viewportLo)
        val last = findLastPageOverlapping(viewportHi)
        if (first > last) return IntRange.EMPTY
        return first..last
    }

    private fun findFirstPageOverlapping(docCoord: Float): Int {
        // First page i such that pageOffsets[i] + pageSpan[i] >= docCoord.
        // Linear scan is fine — pageOffsets is small (rarely > 1000) and onDraw
        // already iterates a similar range.
        for (i in pageOffsets.indices) {
            val span = if (scrollHorizontal) pageSizes[i].width else pageSizes[i].height
            if (pageOffsets[i] + span >= docCoord) return i
        }
        return pageOffsets.size - 1
    }

    private fun findLastPageOverlapping(docCoord: Float): Int {
        for (i in pageOffsets.indices.reversed()) {
            if (pageOffsets[i] <= docCoord) return i
        }
        return 0
    }

    private fun currentTx(): Float {
        matrix.getValues(matrixValues)
        return matrixValues[Matrix.MTRANS_X]
    }

    private fun currentTy(): Float {
        matrix.getValues(matrixValues)
        return matrixValues[Matrix.MTRANS_Y]
    }

    private fun setMatrix(zoom: Float, tx: Float, ty: Float) {
        matrix.reset()
        matrix.postScale(fitScale * zoom, fitScale * zoom)
        matrix.postTranslate(tx, ty)
    }

    private fun clampMatrix() {
        matrix.getValues(matrixValues)
        val scale = matrixValues[Matrix.MSCALE_X]
        val tx = matrixValues[Matrix.MTRANS_X]
        val ty = matrixValues[Matrix.MTRANS_Y]
        val docPixW = docContentWidth * scale
        val docPixH = docContentHeight * scale
        val newTx = if (docPixW <= width) (width - docPixW) / 2f else tx.coerceIn(width - docPixW, 0f)
        val newTy = if (docPixH <= height) (height - docPixH) / 2f else ty.coerceIn(height - docPixH, 0f)
        if (newTx != tx || newTy != ty) {
            matrix.postTranslate(newTx - tx, newTy - ty)
        }
    }

    private fun clampedTy(zoom: Float, ty: Float): Float {
        val scale = fitScale * zoom
        val docPixH = docContentHeight * scale
        return if (docPixH <= height) (height - docPixH) / 2f else ty.coerceIn(height - docPixH, 0f)
    }

    // ── Fast-scroll thumb geometry ────────────────────────────────────────────
    //
    // The thumb only applies to vertical mode (the continuous-canvas case). It maps
    // the visible window's position within the whole document height to a draggable
    // handle on the right edge; dragging translates the matrix proportionally.

    /** 0..1 scroll progress of the viewport top within the scrollable range. */
    private fun scrollProgress(): Float {
        matrix.getValues(matrixValues)
        val scale = matrixValues[Matrix.MSCALE_X]
        val docPixH = docContentHeight * scale
        val range = docPixH - height
        if (range <= 0f) return 0f
        val ty = matrixValues[Matrix.MTRANS_Y]
        return (-ty / range).coerceIn(0f, 1f)
    }

    private fun thumbHeightPx(): Float {
        matrix.getValues(matrixValues)
        val scale = matrixValues[Matrix.MSCALE_X]
        val docPixH = docContentHeight * scale
        if (docPixH <= height) return 0f
        val ideal = height * (height / docPixH)
        // A split-screen window can be shorter than the minimum thumb.
        val maxH = height * 0.9f
        return ideal.coerceIn(min(THUMB_MIN_H_DP * density, maxH), maxH)
    }

    private fun thumbTopPx(): Float {
        val track = height - thumbHeightPx()
        return track * scrollProgress()
    }

    private fun thumbIsScrollable(): Boolean {
        if (scrollHorizontal) return false
        matrix.getValues(matrixValues)
        val scale = matrixValues[Matrix.MSCALE_X]
        return docContentHeight * scale > height + 1f
    }

    private fun thumbHitRect(): RectF {
        val w = THUMB_W_DP * density
        val top = thumbTopPx()
        // Generous horizontal touch slop so the thin thumb is grabbable.
        return RectF(width - w * 3f, top, width.toFloat(), top + thumbHeightPx())
    }

    /** Scroll the document so the viewport top sits at [progress] (0..1). */
    private fun scrollToProgress(progress: Float) {
        matrix.getValues(matrixValues)
        val scale = matrixValues[Matrix.MSCALE_X]
        val docPixH = docContentHeight * scale
        val range = docPixH - height
        if (range <= 0f) return
        val targetTy = -(progress.coerceIn(0f, 1f) * range)
        val curTy = matrixValues[Matrix.MTRANS_Y]
        jumpTarget = -1
        matrix.postTranslate(0f, targetTy - curTy)
        clampMatrix()
        invalidate()
        maybeEmitPageChange()
    }

    /** Show the thumb, then schedule it to fade after an idle delay. */
    private fun pokeScrollbar() {
        if (!thumbIsScrollable()) return
        fadeScrollbar(true)
        removeCallbacks(hideScrollbarRunnable)
        if (!isDraggingThumb) postDelayed(hideScrollbarRunnable, SCROLLBAR_IDLE_MS)
    }

    private fun fadeScrollbar(show: Boolean) {
        val target = if (show) 1f else 0f
        if (scrollbarAlpha == target && scrollbarAnimator == null) return
        scrollbarAnimator?.cancel()
        scrollbarAnimator = ValueAnimator.ofFloat(scrollbarAlpha, target).apply {
            duration = if (show) 120 else 280
            addUpdateListener {
                scrollbarAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun drawScrollbar(canvas: Canvas) {
        if (!thumbIsScrollable() || scrollbarAlpha <= 0.01f) return
        val w = THUMB_W_DP * density
        val margin = THUMB_MARGIN_DP * density
        val top = thumbTopPx()
        val h = thumbHeightPx()
        val left = width - w - margin
        val radius = w / 2f
        val paint = if (isDraggingThumb) scrollThumbActivePaint else scrollThumbPaint
        val savedAlpha = paint.alpha
        paint.alpha = (savedAlpha * scrollbarAlpha).toInt()
        canvas.drawRoundRect(left, top, left + w, top + h, radius, radius, paint)
        paint.alpha = savedAlpha

        // Page bubble while dragging.
        if (isDraggingThumb && pageCount > 0) {
            val label = "p. ${currentPageIndex() + 1}"
            val padH = 14f * density
            val padV = 8f * density
            val textW = bubbleTextPaint.measureText(label)
            val bubbleW = textW + padH * 2
            val bubbleH = (bubbleTextPaint.descent() - bubbleTextPaint.ascent()) + padV * 2
            val bubbleRight = left - 8f * density
            val bubbleLeft = bubbleRight - bubbleW
            val bubbleTop = (top + h / 2f - bubbleH / 2f).coerceIn(0f, max(0f, height - bubbleH))
            canvas.drawRoundRect(
                bubbleLeft, bubbleTop, bubbleRight, bubbleTop + bubbleH,
                bubbleH / 2f, bubbleH / 2f, bubblePaint,
            )
            val textY = bubbleTop + padV - bubbleTextPaint.ascent()
            canvas.drawText(label, bubbleLeft + bubbleW / 2f, textY, bubbleTextPaint)
        }
    }

    // ── Gestures ──────────────────────────────────────────────────────────────

    private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaledThisTouch = true
            jumpTarget = -1
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val factor = detector.scaleFactor
            val current = currentZoom()
            val target = (current * factor).coerceIn(ZOOM_MIN, ZOOM_MAX)
            val effective = if (current == 0f) factor else target / current
            matrix.postScale(effective, effective, detector.focusX, detector.focusY)
            clampMatrix()
            invalidate()
            maybeEmitZoomChange()
            // Selection rects are page-space and transform with the matrix; only
            // the floating menu needs re-anchoring.
            // @spec VIEW-SEL-006
            actionMode?.invalidateContentRect()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            maybeEmitPageChange()
        }
    }

    private inner class GestureListener : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            dragRestX = 0f
            dragRestY = 0f
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            handleLongPressSelection(e.x, e.y)
        }

        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float,
        ): Boolean {
            if (scaleDetector.isInProgress) return true
            jumpTarget = -1
            val dx = dragRestX - distanceX
            val dy = dragRestY - distanceY
            val tx = currentTx()
            val ty = currentTy()
            matrix.postTranslate(dx, dy)
            dragRestX = dx - (currentTx() - tx)
            dragRestY = dy - (currentTy() - ty)
            clampMatrix()
            invalidate()
            maybeEmitPageChange()
            pokeScrollbar()
            // @spec VIEW-SEL-006
            actionMode?.invalidateContentRect()
            return true
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float,
        ): Boolean {
            startFling(velocityX, velocityY)
            return true
        }

        // Runs before the detector arms the long press of this touch: a held second
        // tap is a zoom, not a text selection.
        // @spec VIEW-ZOOM-001
        override fun onDoubleTap(e: MotionEvent): Boolean {
            gestureDetector.setIsLongpressEnabled(false)
            return true
        }

        // On release, not on the second press: until then the touch may still turn
        // into the double-tap-and-drag zoom of ScaleGestureDetector.
        // @spec VIEW-ZOOM-001
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            if (e.actionMasked != MotionEvent.ACTION_UP || scaledThisTouch) return true
            val cur = currentZoom()
            val target = when {
                cur < ZOOM_MID - 0.05f -> ZOOM_MID
                cur < ZOOM_MAX - 0.05f -> ZOOM_MAX
                else -> ZOOM_MIN
            }
            animateZoom(target, e.x, e.y)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            // @spec VIEW-LINK-005
            if (stoppedFling) return true
            // An active selection is dismissed by the first tap, nothing else.
            // @spec VIEW-SEL-006
            if (selection != null) {
                dismissSelection()
                return true
            }
            // Inverse-map the tap point into doc-space, find which page (if any) it's on,
            // and check for link hits at that page-point.
            if (!matrix.invert(inverseMatrix)) {
                listener?.onSingleTap()
                return true
            }
            tmpPagePt[0] = e.x; tmpPagePt[1] = e.y
            inverseMatrix.mapPoints(tmpPagePt)
            val docX = tmpPagePt[0]
            val docY = tmpPagePt[1]
            val hitPage = pageAtDocPoint(docX, docY)
            if (hitPage < 0) {
                listener?.onSingleTap()
                return true
            }
            val pageSize = pageSizes[hitPage]
            val pageRect = docRectForPage(hitPage, pageSize)
            val pageX = docX - pageRect.left
            val pageY = docY - pageRect.top
            val cached = linkCache[hitPage]
            if (cached != null) {
                // Prefetched — decide synchronously so the tap response is instant.
                dispatchTap(hitPage, cached, pageX, pageY)
            } else {
                tryHandleLinkTap(hitPage, pageX, pageY)
            }
            return true
        }
    }

    // ── Text selection ────────────────────────────────────────────────────────

    // @spec VIEW-SEL-001
    private fun handleLongPressSelection(screenX: Float, screenY: Float) {
        val r = renderer ?: return
        if (!matrix.invert(inverseMatrix)) return
        tmpPagePt[0] = screenX; tmpPagePt[1] = screenY
        inverseMatrix.mapPoints(tmpPagePt)
        val hitPage = pageAtDocPoint(tmpPagePt[0], tmpPagePt[1])
        if (hitPage < 0) return
        val pageRect = docRectForPage(hitPage, pageSizes[hitPage])
        val px = tmpPagePt[0] - pageRect.left
        val py = tmpPagePt[1] - pageRect.top
        scope.launch {
            val words = wordsOf(hitPage, r)
            // Identity guard (like prefetchLinks): a word load that outraced a
            // document swap must not select against the new document's pages.
            if (this@PdfDocumentView.renderer !== r) return@launch
            if (words.isEmpty()) return@launch
            val model = TextSelectionModel(
                words.map { w ->
                    TextSelectionModel.Word(
                        w.text, w.rect.left, w.rect.top, w.rect.right, w.rect.bottom, w.line,
                    )
                },
            )
            if (!model.selectWordAt(px, py, slop = 2f)) return@launch
            selectionPage = hitPage
            selection = model
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            invalidate()
            startSelectionActionMode()
        }
    }

    private suspend fun wordsOf(page: Int, r: MuPdfPageRenderer): List<MuPdfPageRenderer.WordBox> =
        wordCache[page] ?: (wordProvider?.invoke(page) ?: r.wordsForPage(page)).also {
            // A scanned page has no words until it has been read.
            // @spec VIEW-SEL-009
            if (it.isNotEmpty() && renderer === r) wordCache[page] = it
        }

    /**
     * A touch starting on a selection handle drives the drag and never reaches
     * the pan/zoom detectors; anywhere else the event flows through untouched.
     * The drag point is mapped into the selection page's coordinates, so the
     * selection can never leave its page. The drag latch is
     * [draggingSelectionStart], deliberately independent of [selection]: an
     * externally-triggered clear mid-drag (page jump, document swap, search
     * activation) must not leak the rest of the touch stream to the gesture
     * detectors, which would read the remaining MOVEs as a pan and jump the
     * viewport — the latched stream is consumed until UP/CANCEL.
     */
    // @spec VIEW-SEL-002, VIEW-SEL-004, VIEW-SEL-007
    private fun handleSelectionHandleTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (selection == null) return false
                val hit = hitTestHandle(event.x, event.y) ?: return false
                draggingSelectionStart = hit
                parent?.requestDisallowInterceptTouchEvent(true)
                // The floating menu would sit over the drag; re-anchored on release.
                finishActionModeKeepingSelection()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dragging = draggingSelectionStart ?: return false
                // Selection cleared externally mid-drag: keep consuming the
                // latched stream, just stop extending.
                val model = selection ?: return true
                val p = screenToSelectionPagePoint(event.x, event.y) ?: return true
                val idx = model.indexNear(p[0], p[1])
                if (idx >= 0) {
                    draggingSelectionStart = model.dragHandle(dragging, idx)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingSelectionStart != null) {
                    draggingSelectionStart = null
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    if (selection != null) startSelectionActionMode()
                    return true
                }
            }
        }
        return false
    }

    /** Which handle a screen point grabs (true = start), within a generous
     *  touch radius around the teardrop body; null when neither. */
    private fun hitTestHandle(x: Float, y: Float): Boolean? {
        val slop = HANDLE_TOUCH_RADIUS_DP * density
        var best: Boolean? = null
        var bestDist = Float.MAX_VALUE
        for (start in booleanArrayOf(true, false)) {
            val (cx, cy) = handleCenterScreen(start) ?: continue
            val dx = x - cx
            val dy = y - cy
            val d = dx * dx + dy * dy
            if (d <= slop * slop && d < bestDist) {
                bestDist = d
                best = start
            }
        }
        return best
    }

    private fun handleCenterScreen(start: Boolean): FloatArray? = handleAnchorScreen(start)?.also {
        val r = HANDLE_RADIUS_DP * density
        it[0] += if (start) -r else r
        it[1] += r
    }

    /** Screen-space anchor of a handle: the outer bottom corner of the start /
     *  end word, mapped through the page origin and the view matrix. */
    private fun handleAnchorScreen(start: Boolean): FloatArray? {
        val model = selection ?: return null
        val w = (if (start) model.startWord() else model.endWord()) ?: return null
        val pageSize = pageSizes.getOrNull(selectionPage) ?: return null
        val docRect = docRectForPage(selectionPage, pageSize)
        tmpPagePt[0] = docRect.left + if (start) w.left else w.right
        tmpPagePt[1] = docRect.top + w.bottom
        matrix.mapPoints(tmpPagePt)
        return floatArrayOf(tmpPagePt[0], tmpPagePt[1])
    }

    /** Screen point → page-pt coordinates of the selection page (the result may
     *  lie outside the page bounds; the model clamps in reading order). */
    private fun screenToSelectionPagePoint(x: Float, y: Float): FloatArray? {
        if (!matrix.invert(inverseMatrix)) return null
        val pageSize = pageSizes.getOrNull(selectionPage) ?: return null
        tmpPagePt[0] = x; tmpPagePt[1] = y
        inverseMatrix.mapPoints(tmpPagePt)
        val docRect = docRectForPage(selectionPage, pageSize)
        return floatArrayOf(tmpPagePt[0] - docRect.left, tmpPagePt[1] - docRect.top)
    }

    private fun startSelectionActionMode() {
        finishActionModeKeepingSelection()
        actionMode = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, MENU_COPY, 0, android.R.string.copy)
                menu.add(Menu.NONE, MENU_SHARE, 1, "Share")
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            // @spec VIEW-SEL-005
            override fun onActionItemClicked(mode: ActionMode, item: android.view.MenuItem): Boolean {
                return when (item.itemId) {
                    MENU_COPY -> {
                        copySelection()
                        mode.finish()
                        true
                    }
                    MENU_SHARE -> {
                        shareSelection()
                        mode.finish()
                        true
                    }
                    else -> false
                }
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                actionMode = null
                if (!actionModeRestarting) clearSelection()
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val r = selectionScreenRect()
                if (r != null) {
                    outRect.set(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
                } else {
                    outRect.set(0, 0, width, height)
                }
            }
        }, ActionMode.TYPE_FLOATING)
    }

    /** Finish the floating menu without letting its destroy callback clear the
     *  selection — used mid-drag and when re-anchoring. */
    private fun finishActionModeKeepingSelection() {
        val mode = actionMode ?: return
        actionModeRestarting = true
        try {
            mode.finish()
        } finally {
            actionModeRestarting = false
        }
    }

    private fun selectionScreenRect(): RectF? {
        val model = selection ?: return null
        val boxes = model.selectionBoxes()
        if (boxes.isEmpty()) return null
        val pageSize = pageSizes.getOrNull(selectionPage) ?: return null
        val docRect = docRectForPage(selectionPage, pageSize)
        var out: RectF? = null
        for (b in boxes) {
            val r = RectF(
                docRect.left + b.left,
                docRect.top + b.top,
                docRect.left + b.right,
                docRect.top + b.bottom,
            )
            matrix.mapRect(r)
            if (out == null) out = r else out.union(r)
        }
        return out
    }

    // @spec VIEW-SEL-003
    private fun drawSelection(canvas: Canvas, docPageRect: RectF) {
        val model = selection ?: return
        for (b in model.selectionBoxes()) {
            tmpRect.set(
                docPageRect.left + b.left,
                docPageRect.top + b.top,
                docPageRect.left + b.right,
                docPageRect.top + b.bottom,
            )
            matrix.mapRect(tmpRect)
            canvas.drawRect(tmpRect, selectionPaint)
        }
        drawSelectionHandle(canvas, docPageRect, start = true, model)
        drawSelectionHandle(canvas, docPageRect, start = false, model)
    }

    /** Near the edge of the screen Android takes a sideways drag for its Back gesture. */
    // @spec VIEW-SEL-004
    private fun keepBackGestureOffHandles() {
        if (selection == null && handleRects.isEmpty()) return
        val reach = HANDLE_TOUCH_RADIUS_DP * density
        val rects = listOf(true, false).mapNotNull { start ->
            handleCenterScreen(start)?.let { (x, y) ->
                Rect((x - reach).toInt(), (y - reach).toInt(), (x + reach).toInt(), (y + reach).toInt())
            }
        }
        if (rects == handleRects) return
        handleRects = rects
        ViewCompat.setSystemGestureExclusionRects(this, rects)
    }

    /** Material-style teardrop: a circle hanging below the word's bottom corner
     *  plus the square quadrant joining it to the anchor point. The start handle
     *  hangs down-left of the selection, the end handle down-right. */
    private fun drawSelectionHandle(
        canvas: Canvas,
        docPageRect: RectF,
        start: Boolean,
        model: TextSelectionModel,
    ) {
        val w = (if (start) model.startWord() else model.endWord()) ?: return
        tmpPagePt[0] = docPageRect.left + if (start) w.left else w.right
        tmpPagePt[1] = docPageRect.top + w.bottom
        matrix.mapPoints(tmpPagePt)
        val ax = tmpPagePt[0]
        val ay = tmpPagePt[1]
        val r = HANDLE_RADIUS_DP * density
        val cx = ax + if (start) -r else r
        val cy = ay + r
        handlePath.reset()
        handlePath.addCircle(cx, cy, r, Path.Direction.CW)
        if (start) {
            handlePath.addRect(ax - r, ay, ax, ay + r, Path.Direction.CW)
        } else {
            handlePath.addRect(ax, ay, ax + r, ay + r, Path.Direction.CW)
        }
        canvas.drawPath(handlePath, selectionHandlePaint)
    }

    // @spec VIEW-SEL-005
    private fun copySelection() {
        val text = selection?.selectedText()?.takeIf { it.isNotEmpty() } ?: return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Lumen", text))
    }

    // @spec VIEW-SEL-005
    private fun shareSelection() {
        val text = selection?.selectedText()?.takeIf { it.isNotEmpty() } ?: return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching {
            context.startActivity(
                Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun clearSelection() {
        if (selectionPage < 0 && selection == null) return
        selectionPage = -1
        selection = null
        draggingSelectionStart = null
        invalidate()
    }

    /** Finish the action mode if showing (its destroy callback clears the
     *  selection), else clear directly. */
    private fun dismissSelection() {
        val mode = actionMode
        if (mode != null) mode.finish() else clearSelection()
    }

    /** Host-driven clear — in-document search activation must not compete with
     *  an active selection for the reader's attention. */
    // @spec VIEW-SEL-006
    fun clearTextSelection() = dismissSelection()

    /** Follows the link at ([x], [y]) of [page]; without one, the address printed there. */
    // @spec VIEW-LINK-004, VIEW-LINK-005
    private fun dispatchTap(page: Int, links: List<MuPdfPageRenderer.LinkInfo>, x: Float, y: Float) {
        val reach = LINK_REACH_DP * resources.displayMetrics.density / (fitScale * currentZoom())
        links.linkAt(x, y, reach)?.let {
            listener?.onLinkTap(it.target)
            return
        }
        fun addressIn(words: List<MuPdfPageRenderer.WordBox>) = words
            .mapNotNull { word -> printedAddress(word.text)?.let { MuPdfPageRenderer.LinkInfo(word.rect, it) } }
            .linkAt(x, y, reach)?.target
        val known = wordCache[page]
        val address = known?.let(::addressIn)
        if (address != null) listener?.onLinkTap(address) else listener?.onSingleTap()
        // The controls do not wait for the text of the page.
        val r = renderer
        if (known == null && r != null) scope.launch {
            val found = addressIn(wordsOf(page, r))
            if (found != null && renderer === r) listener?.onLinkTap(found)
        }
    }

    private fun prefetchLinks(pageIndex: Int) {
        val r = renderer ?: return
        if (linkCache.containsKey(pageIndex)) return
        if (!linkFetchesInFlight.add(pageIndex)) return
        scope.launch {
            val links = r.linksForPage(pageIndex)
            linkFetchesInFlight.remove(pageIndex)
            if (this@PdfDocumentView.renderer === r) {
                linkCache[pageIndex] = links
            }
        }
    }

    private fun pageAtDocPoint(x: Float, y: Float): Int {
        for (i in pageOffsets.indices) {
            val sz = pageSizes[i]
            val rect = docRectForPage(i, sz)
            if (x >= rect.left && x <= rect.right && y >= rect.top && y <= rect.bottom) return i
        }
        return -1
    }

    private fun tryHandleLinkTap(pageIndex: Int, pageX: Float, pageY: Float) {
        val r = renderer ?: run { listener?.onSingleTap(); return }
        scope.launch {
            val links = r.linksForPage(pageIndex)
            if (this@PdfDocumentView.renderer === r) {
                linkCache[pageIndex] = links
            }
            dispatchTap(pageIndex, links, pageX, pageY)
        }
    }

    /** The next page in the direction of a fling from where the drag left the view, and
     *  at most one page from where the drag began. */
    private fun pageAfterFling(forward: Boolean): Int {
        val center = (-currentTx() + width / 2f) / (fitScale * currentZoom())
        fun middle(page: Int) = pageOffsets[page] + pageSizes[page].width / 2f
        val next = if (forward) {
            pageOffsets.indices.firstOrNull { middle(it) > center } ?: (pageCount - 1)
        } else {
            pageOffsets.indices.lastOrNull { middle(it) < center } ?: 0
        }
        return next.coerceIn(dragStartPage - 1, dragStartPage + 1)
    }

    private fun startFling(velocityX: Float, velocityY: Float) {
        if (pageOffsets.isEmpty()) return
        // Horizontal mode at fit zoom behaves as a pager: a decisive fling turns
        // exactly one page; anything gentler settles on the nearest page.
        // @spec VIEW-PAGE-005
        if (scrollHorizontal && currentZoom() <= SNAP_ZOOM_MAX) {
            val target = if (abs(velocityX) > PAGE_FLING_VELOCITY_DP * density) {
                pageAfterFling(forward = velocityX < 0f)
            } else {
                currentPageIndex()
            }
            jumpToPage(target, animate = true)
            return
        }
        matrix.getValues(matrixValues)
        val tx = matrixValues[Matrix.MTRANS_X].toInt()
        val ty = matrixValues[Matrix.MTRANS_Y].toInt()
        val scale = matrixValues[Matrix.MSCALE_X]
        val docPixW = (docContentWidth * scale).toInt()
        val docPixH = (docContentHeight * scale).toInt()
        val minTx = if (docPixW <= width) tx else width - docPixW
        val maxTx = if (docPixW <= width) tx else 0
        val minTy = if (docPixH <= height) ty else height - docPixH
        val maxTy = if (docPixH <= height) ty else 0
        scroller.fling(tx, ty, velocityX.toInt(), velocityY.toInt(), minTx, maxTx, minTy, maxTy)
        val job = object : Runnable {
            override fun run() {
                if (scroller.computeScrollOffset()) {
                    matrix.getValues(matrixValues)
                    val curX = matrixValues[Matrix.MTRANS_X]
                    val curY = matrixValues[Matrix.MTRANS_Y]
                    matrix.postTranslate(scroller.currX - curX, scroller.currY - curY)
                    clampMatrix()
                    invalidate()
                    maybeEmitPageChange()
                    actionMode?.invalidateContentRect()
                    ViewCompat.postOnAnimation(this@PdfDocumentView, this)
                } else {
                    flingJob = null
                    emitScrollActivity()
                    maybeSnapHorizontal()
                }
            }
        }
        flingJob = job
        emitScrollActivity()
        ViewCompat.postOnAnimation(this, job)
    }

    private fun animateZoom(targetZoom: Float, focusX: Float, focusY: Float) {
        stopMotion()
        val startScale = (currentZoom() * fitScale)
        val endScale = (targetZoom * fitScale)
        if (abs(startScale - endScale) < 1e-3f) return
        jumpTarget = -1
        animator = ValueAnimator.ofFloat(startScale, endScale).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            var prev = startScale
            addUpdateListener { v ->
                val s = v.animatedValue as Float
                val factor = s / prev
                prev = s
                matrix.postScale(factor, factor, focusX, focusY)
                clampMatrix()
                invalidate()
                maybeEmitZoomChange()
                maybeEmitPageChange()
                actionMode?.invalidateContentRect()
            }
            // Back at a whole page: settle on one. A cancelled zoom ends here too, but
            // the touch or jump that cancelled it decides where the view goes.
            doOnEnd { if (animatedFraction == 1f) maybeSnapHorizontal() }
            start()
        }
    }

    private fun animateMatrixTo(targetZoom: Float, targetTx: Float, targetTy: Float) {
        matrix.getValues(matrixValues)
        val startScale = matrixValues[Matrix.MSCALE_X]
        val endScale = fitScale * targetZoom
        val startTx = matrixValues[Matrix.MTRANS_X]
        val startTy = matrixValues[Matrix.MTRANS_Y]
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240
            interpolator = DecelerateInterpolator()
            addUpdateListener { v ->
                val t = v.animatedValue as Float
                val s = startScale + (endScale - startScale) * t
                val tx = startTx + (targetTx - startTx) * t
                val ty = startTy + (targetTy - startTy) * t
                matrix.reset()
                matrix.postScale(s, s)
                matrix.postTranslate(tx, ty)
                clampMatrix()
                invalidate()
                maybeEmitZoomChange()
            }
            start()
        }
    }

    // ── Page rendering scheduling ─────────────────────────────────────────────

    // The render coroutines use Dispatchers.Main, not Main.immediate: they start
    // after onDraw returns, so a job is always registered before it can finish.

    // @spec VIEW-RENDER-005, VIEW-RENDER-007
    private fun scheduleBaseRender(pageIndex: Int) {
        val r = renderer ?: return
        val size = pageSizes[pageIndex]
        val scale = layers.baseScale(size.width, size.height, fitScale)
        val failures = baseFailures[pageIndex] ?: 0
        if (pageIndex in baseRenders || failures >= MAX_BASE_ATTEMPTS || !layers.needsBase(pageIndex, scale)) return
        baseRenders[pageIndex] = scope.launch(Dispatchers.Main) {
            val quality = 1f / (1 shl failures)
            val bitmap = r.renderPage(pageIndex, scale * quality)
            baseRenders.remove(pageIndex)
            if (bitmap == null) {
                baseFailures[pageIndex] = failures + 1
            } else {
                baseFailures.remove(pageIndex)
                layers.putBase(pageIndex, scale, bitmap, layerWindow, quality)
            }
            invalidate()
        }
    }

    // @spec VIEW-BIG-001, VIEW-RENDER-003
    private fun scheduleTileRender(shown: List<VisiblePage>, zoom: Float) {
        val r = renderer ?: return
        if (tileJob != null) return
        val request = layers.nextTile(shown, fitScale, zoom) { page, wanted -> tileFailures[page] == wanted } ?: return
        tileJob = scope.launch(Dispatchers.Main) {
            val region = request.region
            val bitmap = r.renderRegion(
                request.page, request.scale, region.left, region.top, region.right, region.bottom,
            )
            tileJob = null
            if (bitmap == null) {
                tileFailures[request.page] = request.wantedScale
            } else {
                layers.putTile(request, bitmap)
            }
            invalidate()
        }
    }

    private fun cancelAllRenders() {
        for (job in baseRenders.values) job.cancel()
        baseRenders.clear()
        baseFailures.clear()
        tileJob?.cancel()
        tileJob = null
        tileFailures.clear()
    }

    /** Free the render queue of pages flung past before their turn came. */
    private fun cancelOffscreenRenders() {
        val renders = baseRenders.entries.iterator()
        while (renders.hasNext()) {
            val (page, job) = renders.next()
            if (page !in layerWindow) {
                job.cancel()
                renders.remove()
            }
        }
        baseFailures.keys.retainAll { it in layerWindow }
        tileFailures.keys.retainAll { it in layerWindow }
    }

    // ── Listener emit helpers ─────────────────────────────────────────────────

    private fun maybeEmitPageChange() {
        val p = currentPageIndex()
        if (p != lastEmittedPage) {
            lastEmittedPage = p
            listener?.onPageChanged(p, pageCount)
            contentDescription = "PDF document, page ${p + 1} of $pageCount"
            announcePageRunnable?.let { removeCallbacks(it) }
            val announce = Runnable {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                    as? AccessibilityManager
                if (am?.isEnabled == true) {
                    announceForAccessibility("Page ${p + 1} of $pageCount")
                }
            }
            announcePageRunnable = announce
            postDelayed(announce, PAGE_ANNOUNCE_DEBOUNCE_MS)
        }
    }

    private fun maybeEmitZoomChange() {
        val z = currentZoom()
        if (abs(z - lastEmittedZoom) > 0.01f) {
            lastEmittedZoom = z
            listener?.onZoomChanged(z)
        }
    }

    companion object {
        const val ZOOM_MIN = 1f
        const val ZOOM_MID = 3.25f
        const val ZOOM_MAX = 8f

        /** 1pt vertical gap between pages (vertical mode) or horizontal (horizontal mode). */
        private const val GAP_PTS = 6f

        /** Device-aware cache band, in MB (see [cacheMaxBytes]). Floor keeps a
         *  small-heap device usable; ceiling caps the standing native allocation. */
        private const val CACHE_FLOOR_MB = 24
        private const val CACHE_CEIL_MB = 96

        private const val MAX_BASE_ATTEMPTS = 3

        // Fast-scroll thumb
        private const val THUMB_W_DP = 6f
        /** How far beside a link a finger still means it. */
        private const val LINK_REACH_DP = 12f
        private const val THUMB_MARGIN_DP = 3f
        private const val THUMB_MIN_H_DP = 40f
        private const val SCROLLBAR_IDLE_MS = 1500L

        // Horizontal page snapping
        private const val SNAP_ZOOM_MAX = 1.05f
        private const val PAGE_FLING_VELOCITY_DP = 400f

        /** Debounce for the screen-reader page announcement. */
        private const val PAGE_ANNOUNCE_DEBOUNCE_MS = 600L

        private const val MENU_COPY = 1
        private const val MENU_SHARE = 2

        // Selection drag handles
        private const val HANDLE_RADIUS_DP = 9f
        /** Generous grab radius around a handle so the drag wins over pan. */
        private const val HANDLE_TOUCH_RADIUS_DP = 24f
    }
}
