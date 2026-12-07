package com.lumen.app.data.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import com.artifex.mupdf.fitz.Document
import com.lumen.app.data.pdf.PdfPageRenderer
import com.lumen.app.data.pdf.PfdSeekableStream
import com.lumen.app.data.pdf.withMuPdfDocument
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** What recognition found on one page. Boxes are normalised to the page. */
class OcrPage(val text: String, val wordBoxesJson: String?)

/** Renders and recognises pages that carry little or no text of their own. */
class OcrPageReader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val renderer: PdfPageRenderer,
    private val mlKit: MlKitOcrEngine,
    private val tesseract: TesseractOcrEngine,
) {
    /**
     * Opens the PDF once and hands [onPage] each page with a function that reads it;
     * that returns null when this page cannot be read. Returns false when the PDF
     * itself cannot be parsed. Throws when the file cannot be opened at the moment
     * (storage removed, provider gone), so nothing is recorded as unreadable for a
     * reason that will pass.
     */
    // @spec LIB-IDX-008
    suspend fun readPages(
        uri: Uri,
        pages: List<Int>,
        onPage: suspend (pageIndex: Int, read: suspend () -> OcrPage?) -> Unit,
    ): Boolean {
        PfdSeekableStream.open(context, uri).close()
        // withMuPdfDocument turns every failure into null; these must reach the caller.
        var failure: Throwable? = null
        val done = withMuPdfDocument(context, uri) { doc ->
            try {
                for (index in pages) {
                    onPage(index) {
                        readPage(doc, index)
                            ?: run { PfdSeekableStream.open(context, uri).close(); null }
                    }
                }
            } catch (e: Throwable) {
                failure = e
            }
            true
        }
        failure?.let { throw it }
        if (done == null) PfdSeekableStream.open(context, uri).close()
        return done == true
    }

    // Normal pages are recognised whole. Pages too large for one image arrive as
    // strips: a word is kept by the strip owning its vertical centre, which drops the
    // duplicates in the overlap, and re-based to full-page pixels so stored boxes
    // stay page-normalised for the viewer's highlights.
    // @spec LIB-BIG-001
    private suspend fun readPage(doc: Document, pageIndex: Int): OcrPage? {
        var page: OcrPage? = null
        val words = ArrayList<OcrWord>()
        val complete = renderer.renderPieces(doc, pageIndex) { piece ->
            val found = recognize(piece.bitmap) ?: return@renderPieces false
            when (piece) {
                is PdfPageRenderer.OcrPiece.WholePage ->
                    page = OcrPage(
                        found.text,
                        OcrWordBoxes.encode(found.words, piece.bitmap.width, piece.bitmap.height),
                    )
                is PdfPageRenderer.OcrPiece.Strip -> {
                    val offsetY = piece.band.renderTopPt * piece.scale
                    for (word in found.words) {
                        val centerYPt = ((word.box.top + word.box.bottom) / 2f + offsetY) / piece.scale
                        if (!OcrStrips.keepsWord(piece.band, centerYPt)) continue
                        words += OcrWord(
                            word.text,
                            Rect(
                                word.box.left,
                                (word.box.top + offsetY).toInt(),
                                word.box.right,
                                (word.box.bottom + offsetY).toInt(),
                            ),
                        )
                    }
                    if (piece.band.isLast) {
                        page = OcrPage(
                            OcrStrips.assembleText(
                                words.map { Triple(it.text, it.box.top.toFloat(), it.box.bottom.toFloat()) },
                            ),
                            OcrWordBoxes.encode(
                                words,
                                (piece.pageWPt * piece.scale).toInt().coerceAtLeast(1),
                                (piece.pageHPt * piece.scale).toInt().coerceAtLeast(1),
                            ),
                        )
                    }
                }
            }
            true
        }
        return if (complete) page else null
    }

    private suspend fun recognize(bitmap: Bitmap): OcrResult? {
        val first = mlKit.recognize(bitmap)
        if (first != null && first.text.length >= MIN_OCR_CHARS) return first
        val second = tesseract.recognize(bitmap)
        return if ((second?.text?.length ?: -1) > (first?.text?.length ?: -1)) second else first
    }

    private companion object {
        /** Fewer characters than this from ML Kit and the fallback engine gets a try. */
        const val MIN_OCR_CHARS = 5
    }
}
