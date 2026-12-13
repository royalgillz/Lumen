package com.lumen.app.worker

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.fs.PdfFile
import com.lumen.app.data.ocr.OcrBusyException
import com.lumen.app.data.ocr.OcrPage
import com.lumen.app.data.pdf.PdfTextExtractor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileNotFoundException

/**
 * The staged indexer against a real database, with the PDF and OCR engines replaced.
 * A process death is a coroutine that stops for good at the point of the crash: no
 * `finally` runs, nothing is cancelled, and a new indexer starts on the same database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
class DocumentIndexerTest {

    private lateinit var db: LumenDatabase

    // The fake PDF: text per page, "" = scanned.
    private var text = List(120) { "Page $it has plenty of its own text, far more than fifty characters." }
    private var ocr: suspend (Int) -> OcrPage? = { OcrPage("scanned words of page $it", null) }
    private var onText: suspend (Int) -> Unit = {}
    private var onOpenForOcr: suspend () -> Unit = {}
    private var outcome: PdfTextExtractor.Outcome = PdfTextExtractor.Outcome.Done("Lease Agreement", "A. Writer")
    private val textReads = mutableListOf<Int>()
    private val ocrReads = mutableListOf<Int>()
    private val lowMemoryRuns = mutableListOf<Boolean>()

    private val file = PdfFile(Uri.parse("content://d/tree/t/document/a"), "20260428_0012.pdf", 1_000L, 10L)
    private val uri = file.uri.toString()

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), LumenDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun close() = db.close()

    private fun indexer() = DocumentIndexer(
        database = db,
        extractText = { _, first, lowMemory, onPage ->
            lowMemoryRuns += lowMemory
            for (i in first until text.size) {
                onText(i)
                textReads += i
                onPage(i, text[i])
            }
            outcome
        },
        readPages = { _, pages, onPage ->
            onOpenForOcr()
            pages.forEach { i -> onPage(i) { ocrReads += i; ocr(i) } }
            true
        },
        turn = Mutex(),
    )

    private fun index(redoBefore: Long = 0L, f: PdfFile = file) = runBlocking { indexer().index(f, "content://d/tree/t", redoBefore) }

    /** Runs a pass that dies where one of the fakes calls [die]. */
    private fun indexUntilDeath(redoBefore: Long = 0L, f: PdfFile = file) = runBlocking {
        died = false
        val job = GlobalScope.launch(Dispatchers.IO) { indexer().index(f, "content://d/tree/t", redoBefore) }
        while (!died && job.isActive) delay(5)
        assertTrue("the pass was meant to die", died)
    }

    @Volatile private var died = false
    private suspend fun die(): Nothing { died = true; awaitCancellation() }

    private fun doc() = runBlocking { db.documentDao().getByUri(uri)!! }
    private fun pages() = runBlocking { db.pageDao().getByDocument(doc().id) }
    private fun hits(word: String) = runBlocking { db.pageTextDao().searchPagesInDocument(word, uri) }

    // @spec LIB-IDX-005
    @Test
    fun deathDuringOcr_continuesAtTheUnfinishedPage() {
        text = List(10) { "" }
        ocr = { if (it == 6) die() else OcrPage("walrus number $it", null) }
        indexUntilDeath()
        assertEquals(DocumentEntity.STATUS_INDEXING, doc().status)

        textReads.clear(); ocrReads.clear()
        ocr = { OcrPage("walrus number $it", null) }
        index()

        assertEquals(DocumentEntity.STATUS_INDEXED, doc().status)
        assertEquals("text is not read again", emptyList<Int>(), textReads)
        assertEquals(listOf(6, 7, 8, 9), ocrReads)
        assertEquals((0..9).toList(), hits("walrus"))
        assertEquals("the PDF's own title and author survive", "Lease Agreement", doc().derivedTitle)
        assertEquals("A. Writer", doc().author)
        assertEquals(0, doc().indexAttempts)
    }

    // @spec LIB-IDX-005
    @Test
    fun deathDuringTextExtraction_continuesAtTheLastSavedBatch() {
        onText = { if (it == 110) die() }
        indexUntilDeath()

        textReads.clear()
        onText = {}
        index()

        assertEquals((100..119).toList(), textReads)
        assertEquals((0..119).toList(), pages().map { it.pageNumber })
        assertEquals(120, doc().pageCount)
        assertEquals("reads the rest with the low-memory engine", listOf(false, true), lowMemoryRuns)
    }

    // @spec LIB-IDX-006
    @Test
    fun aPageThatKillsTheApp_isGivenUpAfterThreeDeaths_andTheRestIsIndexed() {
        text = List(5) { "" }
        ocr = { if (it == 2) die() else OcrPage("walrus", null) }
        repeat(3) { indexUntilDeath() }
        index()

        assertEquals(DocumentEntity.STATUS_INDEXED, doc().status)
        assertEquals(listOf(0, 1, 3, 4), hits("walrus"))
        assertEquals(PageEntity.OCR_FAILED, pages()[2].ocrState)
    }

    // @spec LIB-IDX-006, LIB-IDX-007
    @Test
    fun afterThreeDeaths_aPassThatEndsAlive_costsNoHealthyPage() {
        text = List(5) { "" }
        ocr = { if (it == 1) die() else OcrPage("walrus", null) }
        repeat(3) { indexUntilDeath() }

        // The storage card is out, then the recognizer is busy: neither is a death.
        onOpenForOcr = { throw FileNotFoundException() }
        assertThrows(FileNotFoundException::class.java) { index() }
        onOpenForOcr = {}
        ocr = { throw OcrBusyException() }
        assertThrows(OcrBusyException::class.java) { index() }
        assertTrue(needsIndexing(doc().copy(status = DocumentEntity.STATUS_ERROR), file, redoBefore = 0L))

        ocr = { OcrPage("walrus", null) }
        index()
        assertEquals(listOf(0, 2, 3, 4), hits("walrus"))
    }

    // @spec LIB-IDX-006
    @Test
    fun aKillerFileWithoutTimeOrSize_isStoppedToo() {
        val bare = file.copy(lastModified = 0L, sizeBytes = 0L)
        onText = { die() }
        repeat(3) { indexUntilDeath(f = bare) }
        index(f = bare)
        assertEquals(DocumentEntity.STATUS_ERROR, doc().status)
        assertTrue(!needsIndexing(doc(), bare, redoBefore = 0L))
    }

    // @spec LIB-IDX-006
    @Test
    fun aFileThatKillsTheAppWhenOpenedForOcr_stopsAfterSixDeaths() {
        text = List(300) { "" }
        onOpenForOcr = { die() }
        repeat(6) { indexUntilDeath() }
        index()

        assertEquals(DocumentEntity.STATUS_ERROR, doc().status)
        assertTrue("later scans leave it alone", !needsIndexing(doc(), file, redoBefore = 0L))
    }

    // @spec LIB-IDX-006, LIB-IDX-010
    @Test
    fun aFileThatKillsTheAppInTheTextStage_becomesAnError_untilAskedAgainOrReplaced() {
        onText = { die() }
        repeat(3) { indexUntilDeath() }
        index()
        assertEquals(DocumentEntity.STATUS_ERROR, doc().status)
        assertTrue(!needsIndexing(doc(), file, redoBefore = 0L))

        // A good copy put in its place is read at once.
        onText = {}
        val replaced = file.copy(lastModified = 2_000L)
        assertTrue(needsIndexing(doc(), replaced, redoBefore = 0L))

        runBlocking { db.documentDao().requestReindex(doc().id) }
        index()
        assertEquals(DocumentEntity.STATUS_INDEXED, doc().status)
    }

    // A storage card that is pulled out is not a damaged page.
    // @spec LIB-IDX-007
    @Test
    fun losingTheFileMidway_keepsThePagesPending() {
        text = List(5) { "" }
        ocr = { if (it == 2) throw FileNotFoundException() else OcrPage("walrus", null) }
        assertThrows(FileNotFoundException::class.java) { index() }

        assertEquals(listOf(0, 0, 1, 1, 1), pages().map { it.ocrState })
        assertEquals(0, doc().indexAttempts)

        ocr = { OcrPage("walrus", null) }
        index()
        assertEquals((0..4).toList(), hits("walrus"))
    }

    // @spec LIB-IDX-008
    @Test
    fun busyRecognizer_neverCountsAgainstThePage() {
        text = List(2) { "" }
        ocr = { throw OcrBusyException() }
        assertThrows(OcrBusyException::class.java) { index() }
        assertEquals(listOf(1, 1), pages().map { it.ocrState })
        assertEquals(0, doc().indexAttempts)
    }

    // @spec LIB-IDX-008
    @Test
    fun aPageThatCannotBeRead_doesNotHideTheOthers() {
        text = List(3) { "" }
        ocr = { if (it == 1) null else OcrPage("walrus", null) }
        index()
        assertEquals(DocumentEntity.STATUS_INDEXED, doc().status)
        assertEquals(listOf(0, 2, 0), pages().map { it.ocrState })
    }

    // The phone's date was ahead when the file was read.
    // @spec LIB-IDX-023
    @Test
    fun aDocumentReadInTheFuture_isReadAgainOnRequestOnly() {
        text = listOf("a walrus")
        index()
        val ahead = doc().copy(indexedAt = System.currentTimeMillis() + 86_400_000)
        assertTrue(!needsIndexing(ahead, file, redoBefore = 0L))
        assertTrue(needsIndexing(ahead, file, redoBefore = System.currentTimeMillis()))
        assertTrue("once per request", !needsIndexing(doc(), file, redoBefore = doc().indexedAt!!))
    }

    // @spec LIB-IDX-008, LIB-IDX-010
    @Test
    fun whenNoPageCanBeRead_itIsAnError_andRetryReadsThemAgain() {
        text = List(3) { "" }
        ocr = { null }
        index()
        assertEquals(DocumentEntity.STATUS_ERROR, doc().status)
        assertTrue(!needsIndexing(doc(), file, redoBefore = 0L))

        ocr = { OcrPage("walrus", null) }
        runBlocking { db.documentDao().requestReindex(doc().id) }
        index()
        assertEquals(DocumentEntity.STATUS_INDEXED, doc().status)
        assertEquals(listOf(0, 1, 2), hits("walrus"))
    }

    // @spec LIB-IDX-008, SEARCH-IDX-007
    @Test
    fun ocrReplacesAShortOwnText_andLeavesNothingBehindInSearch() {
        text = listOf("stampmark", "stampmark")
        ocr = { if (it == 0) OcrPage("a much longer recognised walrus sentence", "[]") else OcrPage("x", "[]") }
        index()

        assertEquals("old words must not stay searchable", listOf(1), hits("stampmark"))
        assertEquals(listOf(0), hits("walrus"))
        assertEquals(listOf(true, false), pages().map { it.isOcr })
    }

    // @spec LIB-IDX-010
    @Test
    fun reindexOfAFinishedDocument_readsItOnce_evenWhenInterrupted() {
        index()
        val asked = System.currentTimeMillis() + 1
        while (System.currentTimeMillis() <= asked) Thread.sleep(1)
        textReads.clear()
        onText = { if (it == 60) die() }
        indexUntilDeath(redoBefore = asked)
        onText = {}
        index(redoBefore = asked)
        assertEquals((0..59) + (50..119), textReads)
        textReads.clear()
        index(redoBefore = asked)
        assertEquals("already redone since it was asked for", emptyList<Int>(), textReads)
    }

    // @spec LIB-IDX-010
    @Test
    fun askingForOneIndexedDocumentAgain_startsItOver() {
        index()
        textReads.clear()
        runBlocking { db.documentDao().requestReindex(doc().id) }
        assertEquals(emptyList<PageEntity>(), pages())
        index()
        assertEquals(120, textReads.size)
        assertEquals(120, pages().size)
    }

    // @spec LIB-IDX-009
    @Test
    fun beingStopped_isNotADeath() = runBlocking {
        var waiting = false
        onText = { if (it == 60) { waiting = true; awaitCancellation() } }
        val job = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) { indexer().index(file, "content://d/tree/t") }
        while (!waiting) delay(5)
        job.cancelAndJoin()
        assertEquals(0, doc().indexAttempts)
        assertEquals(50, pages().size)
    }

    // @spec LIB-IDX-009
    @Test
    fun waitingForATurn_isNotCounted() = runBlocking {
        val turn = Mutex(locked = true)
        val waiting = DocumentIndexer(db, { _, _, _, _ -> outcome }, { _, _, _ -> true }, turn)
        val job = launch(Dispatchers.IO) { waiting.index(file, "content://d/tree/t") }
        while (db.documentDao().getByUri(uri) == null) delay(5)
        delay(50)
        assertEquals(0, doc().indexAttempts)
        job.cancelAndJoin()
    }

    // @spec LIB-IDX-005
    @Test
    fun changedContents_startOver() {
        text = List(4) { "" }
        ocr = { if (it == 2) die() else OcrPage("walrus", null) }
        indexUntilDeath()
        val oldId = doc().id
        textReads.clear()
        ocr = { OcrPage("ocelot", null) }
        index(f = file.copy(lastModified = 2_000L))
        assertEquals(4, textReads.size)
        assertEquals(emptyList<Int>(), hits("walrus"))
        assertEquals(oldId, doc().id)
        assertNotEquals(1_000L, doc().lastModified)
    }

    // What MIGRATION_14_15 leaves of a pass the old build did not finish.
    // @spec LIB-IDX-013
    @Test
    fun unfinishedRowsFromOlderBuilds_startOver() {
        for (f in listOf(file, file.copy(lastModified = 0L), file.copy(lastModified = 0L, sizeBytes = 0L))) {
            runBlocking {
                db.documentDao().deleteAll()
                val id = db.documentDao().upsert(
                    DocumentEntity(uri = uri, filename = "a.pdf", status = "indexing", lastModified = -1L, pageCount = 1)
                )
                db.pageDao().insert(PageEntity(docId = id, pageNumber = 0))
            }
            textReads.clear()
            index(f = f)
            assertEquals(120, textReads.size)
            assertEquals(120, pages().size)
        }
    }

    @Test
    fun lockedAndUnreadableFiles_keepTheirOwnStatus() {
        text = emptyList()
        outcome = PdfTextExtractor.Outcome.Encrypted
        index()
        assertEquals(DocumentEntity.STATUS_ENCRYPTED, doc().status)
        outcome = PdfTextExtractor.Outcome.Unreadable
        index()
        assertEquals(DocumentEntity.STATUS_ERROR, doc().status)
        assertTrue("an ordinary failure is tried again by the next scan", needsIndexing(doc(), file, 0L))
    }
}
