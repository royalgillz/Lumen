package com.lumen.app.worker

import android.net.Uri
import androidx.room.withTransaction
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.db.entity.PageTextEntity
import com.lumen.app.data.db.entity.mergeForReindex
import com.lumen.app.data.fs.PdfFile
import com.lumen.app.data.ocr.OcrPage
import com.lumen.app.data.ocr.OcrPageReader
import com.lumen.app.data.pdf.PdfTextExtractor
import com.lumen.app.data.text.TextNormalizer
import com.lumen.app.domain.model.DocumentTitles
import com.lumen.app.ui.common.ThumbnailCache
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Indexes one PDF in two stages, both saved as they go, so an interruption at any
 * point costs a batch of text or one scanned page and never the whole document:
 *
 *  1. every page's own text, saved [TEXT_BATCH] pages at a time; `pageCount` is set
 *     when the last page is in, and pages with next to no text are marked pending;
 *  2. each pending page is rendered and recognised, and saved on its own.
 *
 * A native crash or a low-memory kill cannot be caught, only noticed afterwards.
 * `indexAttempts` goes up before each unit of work and back down after it, so a
 * count that survives is the number of times the process died inside that unit.
 */
// @spec LIB-IDX-005, LIB-IDX-006, LIB-IDX-007
class DocumentIndexer internal constructor(
    private val database: LumenDatabase,
    private val extractText: suspend (
        uri: Uri, firstPage: Int, lowMemory: Boolean, onPage: suspend (Int, String) -> Unit,
    ) -> PdfTextExtractor.Outcome,
    private val readPages: suspend (
        uri: Uri, pages: List<Int>, onPage: suspend (Int, suspend () -> OcrPage?) -> Unit,
    ) -> Boolean,
    private val turn: Mutex = oneAtATime,
) {
    @Inject constructor(database: LumenDatabase, extractor: PdfTextExtractor, reader: OcrPageReader) :
        this(database, extractor::extract, reader::readPages)

    private val documentDao = database.documentDao()
    private val pageDao = database.pageDao()
    private val pageTextDao = database.pageTextDao()

    /** Throws when the file cannot be opened right now; unfinished work saved so far is kept.
     *  An indexed document loses its text first, so check that it opens.
     *  With [textOnly], a document with pages to recognise stops before them, stays pending
     *  and returns false; every other outcome is final and returns true. */
    // @spec LIB-IDX-019
    suspend fun index(
        file: PdfFile,
        treeUri: String,
        redoBefore: Long = 0L,
        ephemeralExpiresAt: Long? = null,
        textOnly: Boolean = false,
    ): Boolean {
        val uri = file.uri.toString()
        val existing = documentDao.getByUri(uri)
        if (!needsIndexing(existing, file, redoBefore)) return true

        // Unfinished work on the same contents is continued, never repeated.
        val unfinished = existing?.takeIf {
            it.status != DocumentEntity.STATUS_INDEXED && it.hasContentsOf(file)
        }
        val docId: Long
        if (unfinished != null) {
            docId = unfinished.id
            // One that needs a password still does: it stays in the list of those.
            // @spec SEARCH-STAT-010
            if (unfinished.status != DocumentEntity.STATUS_ENCRYPTED) {
                documentDao.updateStatus(docId, DocumentEntity.STATUS_INDEXING)
            }
        } else {
            if (existing != null) ThumbnailCache.forget(uri)
            // REPLACE drops the old row's pages with it. The merge preserves identity
            // and user recency; this pass owns the extraction columns.
            // @spec LIB-TTL-009
            docId = documentDao.upsert(
                mergeForReindex(
                    existing,
                    DocumentEntity(
                        uri = uri,
                        filename = file.filename,
                        treeUri = treeUri,
                        status = DocumentEntity.STATUS_INDEXING,
                        lastModified = file.lastModified,
                        sizeBytes = file.sizeBytes,
                        // Only seeds a fresh row, so no library surface ever
                        // glimpses an ephemeral document mid-index.
                        // @spec LIB-EXT-014
                        ephemeralExpiresAt = ephemeralExpiresAt,
                    ),
                )
            )
        }

        val deaths = unfinished?.indexAttempts ?: 0
        if (unfinished == null || unfinished.pageCount == 0) {
            val failure = saveText(docId, file, deaths)
            if (failure != null) {
                documentDao.updateStatus(docId, failure)
                return true
            }
            documentDao.setIndexAttempts(docId, 0)
            if (textOnly && pageDao.pendingOcr(docId).isNotEmpty()) {
                documentDao.updateStatus(docId, DocumentEntity.STATUS_PENDING)
                return false
            }
            readPendingPages(docId, file.uri, deaths = 0)
        } else {
            readPendingPages(docId, file.uri, deaths)
        }
        finish(docId, file.filename)
        return true
    }

    /** Stage 1. Null when every page is saved, else the status to record. */
    private suspend fun saveText(docId: Long, file: PdfFile, deaths: Int): String? {
        if (deaths >= MAX_ATTEMPTS) return DocumentEntity.STATUS_ERROR
        val batch = ArrayList<PageEntity>()
        val texts = ArrayList<String>()

        suspend fun saveBatch() {
            if (batch.isEmpty()) return
            database.withTransaction {
                val ids = pageDao.insertAll(batch)
                ids.zip(texts).forEach { (pageId, text) -> insertText(pageId, text) }
                documentDao.setIndexAttempts(docId, 1)
            }
            batch.clear()
            texts.clear()
        }

        return unitOfWork(docId) {
            // After a death inside PdfBox, read with the engine that does not hold
            // the whole file in memory.
            val outcome = extractText(file.uri, pageDao.countPages(docId), deaths > 0) { index, text ->
                batch += PageEntity(
                    docId = docId,
                    pageNumber = index,
                    wordCount = countWords(text),
                    ocrState = if (text.trim().length < MIN_CHARS_TEXT_PDF) PageEntity.OCR_PENDING else PageEntity.OCR_NONE,
                )
                texts += text
                if (batch.size >= TEXT_BATCH) saveBatch()
            }
            when (outcome) {
                is PdfTextExtractor.Outcome.Done -> {
                    saveBatch()
                    // Title and author are written here, not at the end: the PDF's own
                    // metadata is only at hand in this stage, which a resume skips.
                    // @spec LIB-TTL-008, LIB-TTL-012
                    val firstPageText =
                        if (pageDao.pendingOcr(docId).firstOrNull()?.pageNumber == 0) null
                        else pageTextDao.pageZeroText(docId)
                    documentDao.finishText(
                        id = docId,
                        pageCount = pageDao.countPages(docId),
                        title = DocumentTitles.deriveTitle(outcome.title, firstPageText, file.filename),
                        author = DocumentTitles.sanitizeAuthor(outcome.author),
                    )
                    null
                }
                PdfTextExtractor.Outcome.Encrypted -> DocumentEntity.STATUS_ENCRYPTED
                PdfTextExtractor.Outcome.Unreadable -> DocumentEntity.STATUS_ERROR
            }
        }
    }

    /** Stage 2. */
    private suspend fun readPendingPages(docId: Long, uri: Uri, deaths: Int) {
        var pending = pageDao.pendingOcr(docId)
        if (pending.isEmpty()) return
        // The page that was being read each time the process died is given up, so the
        // rest can finish. If giving up pages does not help, opening the file is what
        // kills it: stop reading scans from it.
        if (deaths >= MAX_ATTEMPTS) {
            val lost = if (deaths >= 2 * MAX_ATTEMPTS) pending else pending.take(1)
            lost.forEach { pageDao.setOcrState(it.id, PageEntity.OCR_FAILED) }
            pending = pending - lost.toSet()
            if (pending.isEmpty()) return
        }
        val byNumber = pending.associateBy { it.pageNumber }
        // Opening the file can kill the process too, so that is counted as well, but not
        // the wait for a turn between pages.
        documentDao.addIndexAttempt(docId)
        val readable = try {
            readPages(uri, pending.map { it.pageNumber }) { number, read ->
                documentDao.removeIndexAttempt(docId)
                try {
                    unitOfWork(docId) { savePage(docId, byNumber.getValue(number), read()) }
                } finally {
                    withContext(NonCancellable) { documentDao.addIndexAttempt(docId) }
                }
            }
        } finally {
            withContext(NonCancellable) {
                documentDao.removeIndexAttempt(docId)
                // Still alive: whatever ended this pass, the next page did not kill it,
                // and must not be given up unread by the pass after this one.
                documentDao.capIndexAttempts(docId, MAX_ATTEMPTS - 1)
            }
        }
        if (!readable) pageDao.failPendingOcr(docId)
    }

    // @spec LIB-IDX-008
    private suspend fun savePage(docId: Long, page: PageEntity, read: OcrPage?) {
        database.withTransaction {
            if (read == null) {
                pageDao.setOcrState(page.id, PageEntity.OCR_FAILED)
            } else {
                // A page can hold a few real characters and still need recognition;
                // whichever source found more is the one worth searching.
                val own = pageTextDao.textForPage(page.id).orEmpty()
                val better = read.text.trim().length > own.trim().length
                if (better) insertText(page.id, read.text)
                pageDao.update(
                    page.copy(
                        isOcr = better,
                        ocrState = PageEntity.OCR_NONE,
                        wordCount = countWords(if (better) read.text else own),
                        wordBoxesJson = if (better) read.wordBoxesJson else null,
                    )
                )
            }
            documentDao.setIndexAttempts(docId, 1)
        }
    }

    private suspend fun finish(docId: Long, filename: String) {
        val doc = documentDao.getById(docId) ?: return
        if (doc.pageCount > 0 && pageDao.failedOcrCount(docId) == doc.pageCount && pageTextDao.countForDocument(docId) == 0) {
            // Nothing at all could be read. Wait for the user to ask again instead of
            // repeating it on every rescan.
            documentDao.giveUp(docId, DocumentEntity.STATUS_ERROR, MAX_ATTEMPTS)
            return
        }
        if (doc.derivedTitle.isNullOrEmpty()) {
            documentDao.updateDerivedTitle(
                docId, DocumentTitles.deriveTitle(null, pageTextDao.pageZeroText(docId), filename),
            )
        }
        documentDao.markIndexed(docId, DocumentEntity.STATUS_INDEXED, doc.pageCount, System.currentTimeMillis())
    }

    // Blank pages get no search row; page-level text lets multi-word queries match
    // across line breaks.
    // @spec SEARCH-NORM-003
    private suspend fun insertText(pageId: Long, text: String) {
        if (text.isNotBlank()) {
            pageTextDao.insert(PageTextEntity(pageId, text, TextNormalizer.indexText(text)))
        }
    }

    /**
     * Counted inside the lock, so a document that is only waiting for its turn is
     * never blamed for the one that crashed. Uncounted by one, not reset: after a
     * REPLACE two workers can briefly overlap on a row.
     */
    // @spec LIB-IDX-006, LIB-IDX-009
    private suspend fun <T> unitOfWork(docId: Long, block: suspend () -> T): T = turn.withLock {
        currentCoroutineContext().ensureActive()
        documentDao.addIndexAttempt(docId)
        try {
            block()
        } finally {
            withContext(NonCancellable) { documentDao.removeIndexAttempt(docId) }
        }
    }

    companion object {
        /** Process deaths in one unit of work before that unit is given up. */
        const val MAX_ATTEMPTS = 3
        private const val TEXT_BATCH = 50

        /** Pages with fewer characters of their own are treated as scanned. */
        private const val MIN_CHARS_TEXT_PDF = 50

        /** Folder and single-document workers run side by side; only one PDF body or
         *  page image may be in memory at a time. First come, first served. */
        private val oneAtATime = Mutex()

        private fun countWords(text: String): Int = text.trim().split(WHITESPACE).count { it.isNotEmpty() }
        private val WHITESPACE = "\\s+".toRegex()
    }
}

/**
 * Whether a pass has work to do for [file]. [redoBefore] is when the user asked for a
 * re-index (0 for an ordinary scan): documents finished since then are not redone when
 * that pass is interrupted and starts again.
 */
// @spec LIB-IDX-003, LIB-IDX-010
internal fun needsIndexing(existing: DocumentEntity?, file: PdfFile, redoBefore: Long): Boolean = when {
    existing == null || !existing.hasContentsOf(file) -> true
    // A time in the future comes from a clock that was wrong.
    existing.status == DocumentEntity.STATUS_INDEXED ->
        redoBefore > 0 && (existing.indexedAt ?: 0L) !in redoBefore..System.currentTimeMillis()
    existing.status == DocumentEntity.STATUS_ERROR -> existing.indexAttempts < DocumentIndexer.MAX_ATTEMPTS
    else -> true
}

// Some providers report neither a time nor a size. A finished document is then read
// again on every scan, but unfinished work counts as the same file: starting over would
// also forget how often the app died on it.
private fun DocumentEntity.hasContentsOf(file: PdfFile): Boolean {
    val noSignal = lastModified == 0L && sizeBytes == 0L && file.lastModified == 0L && file.sizeBytes == 0L
    return if (noSignal) status != DocumentEntity.STATUS_INDEXED
    else sameFileContents(lastModified, sizeBytes, file.lastModified, file.sizeBytes)
}
