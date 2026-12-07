package com.lumen.app.data.pdf

import android.content.Context
import android.net.Uri
import com.artifex.mupdf.fitz.Document
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.FileNotFoundException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PdfTextExtractor @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    sealed interface Outcome {
        /** Every page was delivered. Title and author are the PDF's own metadata, if any. */
        data class Done(val title: String?, val author: String?) : Outcome
        data object Encrypted : Outcome
        data object Unreadable : Outcome
    }

    /**
     * Delivers the text of each page from [firstPage] (0-based) on, in order.
     *
     * PdfBox reads best but holds the whole file in the Java heap, twice over. Files
     * too big for that, files it cannot parse, and any file when [lowMemory] is set
     * are read by MuPDF, which loads one page at a time and repairs damaged files.
     * Throws when the file cannot be opened at all, which is a problem of access
     * rather than of the PDF.
     */
    // @spec LIB-IDX-011, LIB-TTL-012
    suspend fun extract(
        uri: Uri,
        firstPage: Int = 0,
        lowMemory: Boolean = false,
        onPage: suspend (pageIndex: Int, text: String) -> Unit,
    ): Outcome {
        val size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            ?: throw FileNotFoundException("Provider returned no descriptor for: $uri")
        var next = firstPage
        var storing = false
        val deliver: suspend (Int, String) -> Unit = { index, text ->
            currentCoroutineContext().ensureActive()
            storing = true
            onPage(index, readableText(text))
            storing = false
            next = index + 1
        }
        val heapShare = Runtime.getRuntime().maxMemory() / 3
        if (!lowMemory && size * 2 <= heapShare) {
            try {
                return readWithPdfBox(uri, firstPage, heapShare, deliver)
            } catch (e: CancellationException) {
                throw e
            } catch (_: InvalidPasswordException) {
                return Outcome.Encrypted
            } catch (e: Throwable) {
                // Failing to store a page says nothing about the PDF.
                if (storing) throw e
                // Damaged, or more than its share of the heap: MuPDF takes over at `next`.
            }
        }
        return readWithMuPdf(uri, next, deliver)
    }

    private suspend fun readWithPdfBox(
        uri: Uri,
        firstPage: Int,
        maxBytes: Long,
        onPage: suspend (Int, String) -> Unit,
    ): Outcome {
        val input = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException("$uri")
        // The limit also covers providers that do not report a size. Never the
        // temp-file mode: it would write the PDF into the app's own storage.
        return input.use { PDDocument.load(it, MemoryUsageSetting.setupMainMemoryOnly(maxBytes)) }.use { doc ->
            val stripper = PDFTextStripper()
            for (i in firstPage until doc.numberOfPages) {
                stripper.startPage = i + 1
                stripper.endPage = i + 1
                onPage(i, stripper.getText(doc))
            }
            Outcome.Done(
                runCatching { doc.documentInformation?.title }.getOrNull(),
                runCatching { doc.documentInformation?.author }.getOrNull(),
            )
        }
    }

    private suspend fun readWithMuPdf(uri: Uri, firstPage: Int, onPage: suspend (Int, String) -> Unit): Outcome {
        var locked = false
        return withMuPdfDocument(context, uri, onLocked = { locked = true }) { doc ->
            val pages = doc.countPages()
            if (pages <= 0) return Outcome.Unreadable
            for (i in firstPage until pages) {
                val text = MuPdfGate.withRenderPermit { muPdfText(doc, i) }
                // Stop here if the file itself has gone, instead of storing the rest
                // of its pages as empty.
                if (text == null) PfdSeekableStream.open(context, uri).close()
                onPage(i, text.orEmpty())
            }
            Outcome.Done(doc.getMetaData(Document.META_INFO_TITLE), doc.getMetaData(Document.META_INFO_AUTHOR))
        } ?: if (locked) Outcome.Encrypted else Outcome.Unreadable
    }

    private fun muPdfText(doc: Document, index: Int): String? {
        val page = runCatching { doc.loadPage(index) }.getOrNull() ?: return null
        return try {
            val text = page.toStructuredText("preserve-whitespace")
            try { text.asText().orEmpty() } finally { text.destroy() }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { page.destroy() }
        }
    }
}

/** Glyphs that map to no character come out as U+FFFD or control codes. Left in, a page
 *  of them looks like text and is never sent to OCR. A space takes their place, because
 *  the glyph is often the space itself. */
// @spec LIB-IDX-011
internal fun readableText(raw: String): String =
    raw.replace(UNREADABLE, " ")

private val UNREADABLE = Regex("[\\x00-\\x08\\x0B-\\x1F\\x7F-\\x9F\\uFFFD]+")
