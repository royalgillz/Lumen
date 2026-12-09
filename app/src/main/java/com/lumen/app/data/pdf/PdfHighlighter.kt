package com.lumen.app.data.pdf

import android.content.Context
import android.graphics.RectF
import android.net.Uri
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Quad
import com.artifex.mupdf.fitz.StructuredText
import com.lumen.app.data.text.NormalizedMatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PdfHighlighter @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    data class PageHighlights(
        val pageIndex: Int,
        /** One entry per match; a match that wraps has one rect per line. */
        val occurrences: List<List<RectF>>,
        val pageWidthPts: Float,
        val pageHeightPts: Float,
    ) {
        /** Where [occurrence] starts in the flattened rects, or -1 when there is none. */
        fun firstRectOf(occurrence: Int): Int =
            if (occurrence in occurrences.indices) occurrences.take(occurrence).sumOf { it.size } else -1
    }

    /**
     * Compute highlight rectangles for [keyword] on [pageIndex] of the PDF at [uri].
     * Uses MuPDF's structured-text extractor; rects are in page-point coordinates
     * and already account for the page's rotation (MuPDF reports bboxes in the
     * page's rendered coordinate space).
     */
    suspend fun findOnPage(
        uri: Uri,
        pageIndex: Int,
        keyword: String,
        password: String? = null,
    ): PageHighlights {
        if (keyword.isBlank()) return empty(pageIndex)
        return withMuPdfDocument(context, uri, password) { doc ->
            extractForPage(doc, pageIndex, keyword)
        } ?: empty(pageIndex)
    }

    /**
     * Same extraction against an already-open [doc]. NOT gated — the caller must
     * hold the render permit and serialise document access (see
     * MuPdfPageRenderer.withDocumentGated), which is what makes this the cheap
     * path: no per-page document reopen and reparse.
     */
    fun findOnPageInDocument(doc: Document, pageIndex: Int, keyword: String): PageHighlights {
        if (keyword.isBlank()) return empty(pageIndex)
        return extractForPageLocked(doc, pageIndex, keyword)
    }

    // Gated: toStructuredText allocates native memory proportional to page complexity,
    // so it must share the single render permit with bitmap rasterisation.
    private suspend fun extractForPage(doc: Document, pageIndex: Int, keyword: String): PageHighlights =
        MuPdfGate.withRenderPermit { extractForPageLocked(doc, pageIndex, keyword) }

    private fun extractForPageLocked(doc: Document, pageIndex: Int, keyword: String): PageHighlights {
        if (pageIndex !in 0 until doc.countPages()) return empty(pageIndex)
        val page = runCatching { doc.loadPage(pageIndex) }.getOrNull() ?: return empty(pageIndex)
        return try {
            val bounds = page.bounds
            val pageWidthPts = bounds.x1 - bounds.x0
            val pageHeightPts = bounds.y1 - bounds.y0
            val stext = runCatching { page.toStructuredText("preserve-whitespace") }.getOrNull()
                ?: return PageHighlights(pageIndex, emptyList(), pageWidthPts, pageHeightPts)
            try {
                val occurrences = extractOccurrences(stext, keyword, bounds.x0, bounds.y0)
                PageHighlights(pageIndex, occurrences, pageWidthPts, pageHeightPts)
            } finally {
                runCatching { stext.destroy() }
            }
        } catch (_: OutOfMemoryError) {
            empty(pageIndex)
        } catch (_: Throwable) {
            empty(pageIndex)
        } finally {
            runCatching { page.destroy() }
        }
    }

    private fun empty(pageIndex: Int) = PageHighlights(pageIndex, emptyList(), 0f, 0f)

    /**
     * Walks the structured-text tree once, building a parallel buffer of
     * original code points and per-code-unit [Quad] references, then hands the
     * buffer to [NormalizedMatcher] — the same matcher the results list used to
     * claim the match, so what the viewer highlights is exactly what matched
     * (token-start anchoring, prefix extension, punctuation-insensitive:
     * "F1" lights up "F-1"). Every occurrence of every query token is
     * highlighted (union semantics); a match fully contained inside another
     * (from prefix-of-each-other tokens) is dropped.
     *
     * Handles ligature glyphs (fi, fl, ffi…) and supplementary characters
     * (surrogate pairs) by recording one quad per UTF-16 code unit produced.
     */
    // @spec VIEW-MATCH-001, VIEW-MATCH-004
    private fun extractOccurrences(
        stext: StructuredText,
        keyword: String,
        offsetX: Float,
        offsetY: Float,
    ): List<List<RectF>> {
        val buffer = StringBuilder()
        val quads = ArrayList<Quad>(256)

        val blocks = runCatching { stext.blocks }.getOrNull() ?: return emptyList()
        for (block in blocks) {
            if (block == null) continue
            val lines = runCatching { block.lines }.getOrNull() ?: continue
            for (line in lines) {
                if (line == null) continue
                val chars = runCatching { line.chars }.getOrNull() ?: continue
                for (ch in chars) {
                    if (ch == null) continue
                    val cp = ch.c
                    val quad = ch.quad ?: continue
                    buffer.appendCodePoint(cp)
                    repeat(Character.charCount(cp)) { quads.add(quad) }
                }
                // Synthetic newline between lines: still a token separator, but
                // lets the matcher collapse line-wrap hyphenation ("COVID-\n19")
                // into one match spanning both lines. Quads list grows in
                // parallel so the index alignment is preserved.
                buffer.append('\n')
                quads.add(SENTINEL_QUAD)
            }
        }

        val haystack = buffer.toString()
        if (haystack.isEmpty()) return emptyList()

        val matches = NormalizedMatcher.findMatches(haystack, keyword)
            .filter { it.last < quads.size }
        if (matches.isEmpty()) return emptyList()

        // Reading order; longest-first at equal starts so containment is caught
        // by a single max-end sweep.
        val ordered = matches.sortedWith(compareBy({ it.first }, { -it.last }))
        val occurrences = ArrayList<List<RectF>>(ordered.size)
        var maxEnd = -1
        for (m in ordered) {
            if (m.last <= maxEnd) continue
            maxEnd = m.last
            occurrences.add(lineRects(haystack, quads, m, offsetX, offsetY))
        }
        return occurrences
    }

    /** One rect per line that [match] touches; lines are separated by '\n' in [text]. */
    internal fun lineRects(
        text: String,
        quads: List<Quad>,
        match: IntRange,
        offsetX: Float,
        offsetY: Float,
    ): List<RectF> {
        val rects = ArrayList<RectF>(1)
        var start = match.first
        while (start <= match.last) {
            val end = text.indexOf('\n', start).let { if (it < 0 || it > match.last) match.last + 1 else it }
            // Spaces at a line's end carry quads too, and a blank line has nothing else.
            val glyphs = (start until end).filterNot { text[it].isWhitespace() }
            if (glyphs.isNotEmpty()) rects.add(unionRect(quads, glyphs, offsetX, offsetY))
            start = end + 1
        }
        return rects
    }

    private fun unionRect(
        quads: List<Quad>,
        glyphs: List<Int>,
        offsetX: Float,
        offsetY: Float,
    ): RectF {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in glyphs) {
            val q = quads[i]
            val xs = floatArrayOf(q.ul_x, q.ur_x, q.ll_x, q.lr_x)
            val ys = floatArrayOf(q.ul_y, q.ur_y, q.ll_y, q.lr_y)
            for (x in xs) { if (x < minX) minX = x; if (x > maxX) maxX = x }
            for (y in ys) { if (y < minY) minY = y; if (y > maxY) maxY = y }
        }
        // 1pt padding on the horizontal axis mirrors the pre-MuPDF rect inflation
        // so the amber highlight visibly overhangs the glyph edges.
        return RectF(
            minX - 1f - offsetX,
            minY - offsetY,
            maxX + 1f - offsetX,
            maxY - offsetY,
        )
    }

    private companion object {
        // Marker Quad inserted between lines so index alignment is preserved.
        val SENTINEL_QUAD = Quad(
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
        )
    }
}
