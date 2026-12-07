package com.lumen.app.data.pdf

import android.graphics.Bitmap
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Page
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import com.lumen.app.data.ocr.OcrStrips
import javax.inject.Inject
import javax.inject.Singleton

/** Renders pages for text recognition. The viewer has its own renderer. */
@Singleton
class PdfPageRenderer @Inject constructor() {

    /** One delivery from [renderPieces]: a normal page rendered whole, or one
     *  full-width strip of a page too large for a single image (see [OcrStrips]).
     *  Strips of a page arrive top-to-bottom; the final one has `band.isLast`. */
    sealed class OcrPiece(val bitmap: Bitmap) {
        class WholePage(bitmap: Bitmap) : OcrPiece(bitmap)
        class Strip(
            bitmap: Bitmap,
            val band: OcrStrips.Band,
            val pageWPt: Float,
            val pageHPt: Float,
            val scale: Float,
        ) : OcrPiece(bitmap)
    }

    /**
     * Delivers page [pageIndex] of [doc] as [OcrPiece]s until [onPiece] returns
     * false. Returns true only when every piece was rendered and accepted; a page
     * with a piece missing must not pass for a page that was read. Every bitmap is
     * recycled right after the callback returns; do not retain it.
     */
    // @spec LIB-BIG-001, LIB-IDX-008
    suspend fun renderPieces(
        doc: Document,
        pageIndex: Int,
        onPiece: suspend (OcrPiece) -> Boolean,
    ): Boolean {
        val (wPt, hPt) = pageSizePt(doc, pageIndex) ?: return false
        val scale = OcrStrips.scaleFor(wPt, hPt)
        // null stands for the whole page.
        val bands = if (OcrStrips.needsStrips(wPt, hPt, scale)) OcrStrips.bandsFor(wPt, hPt, scale) else listOf(null)
        try {
            for (band in bands) {
                // Acquire per piece so a long OCR run can't hold the permit and
                // starve the viewer in between.
                val bitmap = MuPdfGate.withRenderPermit {
                    if (band == null) renderPageInternal(doc, pageIndex, scale)
                    else renderStripInternal(doc, pageIndex, scale, band.renderTopPt, band.renderBottomPt)
                } ?: return false
                val piece = if (band == null) OcrPiece.WholePage(bitmap) else OcrPiece.Strip(bitmap, band, wPt, hPt, scale)
                try {
                    if (!onPiece(piece)) return false
                } finally {
                    bitmap.recycle()
                }
            }
            return true
        } finally {
            // MuPDF keeps decoded images in a native cache of up to 256 MB, and each
            // scanned page is a new one that will not be asked for again.
            com.artifex.mupdf.fitz.Context.shrinkStore(50)
        }
    }

    private fun pageSizePt(doc: Document, pageIndex: Int): Pair<Float, Float>? {
        val page: Page = try {
            doc.loadPage(pageIndex)
        } catch (_: Throwable) {
            return null
        }
        return try {
            val b = page.bounds
            (b.x1 - b.x0) to (b.y1 - b.y0)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { page.destroy() }
        }
    }

    private fun renderPageInternal(doc: Document, pageIndex: Int, scale: Float): Bitmap? {
        val page: Page = try {
            doc.loadPage(pageIndex)
        } catch (_: Throwable) {
            return null
        }
        return try {
            val matrix = Matrix(scale, scale)
            // Native render straight into an opaque white-backed ARGB_8888 bitmap;
            // see MuPdfPageRenderer.renderPage for why no Pixmap round-trip.
            AndroidDrawDevice.drawPage(page, matrix)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { page.destroy() }
        }
    }

    /** Full-width band [topPt, bottomPt) of a page at [scale], patch-rendered:
     *  the ctm maps the whole page to device pixels and the draw device's
     *  origin is offset to the band, so only the band rasterises. */
    // @spec LIB-BIG-001
    private fun renderStripInternal(
        doc: Document,
        pageIndex: Int,
        scale: Float,
        topPt: Float,
        bottomPt: Float,
    ): Bitmap? {
        if (bottomPt <= topPt) return null
        val page: Page = try {
            doc.loadPage(pageIndex)
        } catch (_: Throwable) {
            return null
        }
        return try {
            val b = page.bounds
            val w = ((b.x1 - b.x0) * scale).toInt().coerceAtLeast(1)
            val h = ((bottomPt - topPt) * scale).toInt().coerceAtLeast(1)
            val ctm = Matrix(scale, 0f, 0f, scale, -b.x0 * scale, -b.y0 * scale)
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.WHITE)
            val dev = AndroidDrawDevice(bitmap, 0, (topPt * scale).toInt())
            try {
                page.run(dev, ctm, null)
                dev.close()
                bitmap
            } catch (_: Throwable) {
                bitmap.recycle()
                null
            } finally {
                runCatching { dev.destroy() }
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { page.destroy() }
        }
    }
}
