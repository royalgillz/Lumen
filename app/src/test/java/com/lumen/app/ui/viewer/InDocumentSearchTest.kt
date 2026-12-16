package com.lumen.app.ui.viewer

import android.app.Application
import android.graphics.RectF
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.db.entity.PageTextEntity
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.ocr.NormWord
import com.lumen.app.data.pdf.PdfHighlighter
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.data.repository.SearchRepository
import com.lumen.app.data.text.NormalizedMatcher
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.IndexExternalDocumentUseCase
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import com.lumen.app.domain.usecase.KeepExternalAccessUseCase
import com.lumen.app.domain.usecase.SaveToLumenPdfsUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * In-document search over a real index. The PDF itself cannot be opened here, so
 * every page matches without a place to highlight: the case of a page whose text
 * only the indexer could read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InDocumentSearchTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uri = "content://d/tree/t/document/a"
    private lateinit var db: LumenDatabase
    private lateinit var viewModel: PdfViewerViewModel

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(app, LumenDatabase::class.java).allowMainThreadQueries().build()
        val saf = SafRepository(
            app,
            PreferenceDataStoreFactory.create(scope = appScope) {
                File.createTempFile("viewer", ".preferences_pb").also { it.delete() }
            },
        )
        val work = WorkManager.getInstance(app)
        val indexExternal = IndexExternalDocumentUseCase(work, db.documentDao())
        val external = ExternalDocuments(app, db.documentDao(), db.externalOpenDao(), saf, work)
        val library = LibraryRepository(saf, db.documentDao())
        val indexLibrary = IndexLibraryUseCase(library, work, external)
        viewModel = PdfViewerViewModel(
            app,
            PdfHighlighter(app),
            SearchRepository(db.pageTextDao(), db.documentDao(), db.bookmarkDao(), Dispatchers.Default),
            saf,
            db.pageDao(),
            db.documentDao(),
            db.externalOpenDao(),
            db.bookmarkDao(),
            indexExternal,
            KeepExternalAccessUseCase(
                app, db, db.externalOpenDao(), db.documentDao(), saf, indexExternal, external, indexLibrary,
            ),
            external,
            SaveToLumenPdfsUseCase(app, saf, library, external, db.renameDao(), indexLibrary),
            indexLibrary,
            appScope,
        )
        runBlocking {
            val doc = db.documentDao().upsert(
                DocumentEntity(uri = uri, filename = "a.pdf", status = DocumentEntity.STATUS_INDEXED, pageCount = 10),
            )
            for (page in 0 until 10) {
                val text = if (page in setOf(2, 5, 9)) "walrus" else "otter"
                val id = db.pageDao().insert(PageEntity(docId = doc, pageNumber = page))
                db.pageTextDao().insert(PageTextEntity(id, text, text))
            }
        }
    }

    @After
    fun tearDown() {
        // A search still reading a closed database fails whichever test runs next.
        viewModel.viewModelScope.cancel()
        await("the searches end") { viewModel.viewModelScope.coroutineContext.job.isCompleted }
        appScope.cancel()
        db.close()
    }

    private fun await(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(5)
        assertTrue(what, condition())
    }

    // @spec VIEW-MATCH-008
    @Test
    fun pagesWithNothingToHighlight_areStillReachable() {
        viewModel.runInDocumentSearch(uri, "walrus")
        await("counting ends") { viewModel.runningSearch.value == 0 }
        assertEquals(listOf(2, 5, 9), viewModel.matchPages.value)
        assertEquals(0, viewModel.occurrenceTotal.value)
        assertEquals(2, viewModel.activePage.value)

        viewModel.nextOccurrence()
        await("next goes to p. 6") { viewModel.activePage.value == 5 }
        viewModel.prevOccurrence()
        await("previous goes back to p. 3") { viewModel.activePage.value == 2 }
        viewModel.prevOccurrence()
        await("and wraps to p. 10") { viewModel.activePage.value == 9 }
    }

    // @spec VIEW-MATCH-003
    @Test
    fun fallbackScan_findsAWordHyphenatedAcrossALineBreak() {
        val text = pageTextOf(
            listOf("of" to 0, "inter-" to 0, "national" to 1, "law" to 1)
                .map { (word, line) -> MuPdfPageRenderer.WordBox(word, RectF(), line) },
        )
        assertTrue(NormalizedMatcher.matchesAllPhrases(text, "\"of international law\""))
    }

    // The first pages are in the index, the rest is still being read.
    // @spec VIEW-MATCH-003
    @Test
    fun aHalfReadDocument_isNotSearchedInTheIndex() {
        runBlocking {
            val doc = db.documentDao().getByUri(uri)!!
            db.documentDao().update(doc.copy(status = DocumentEntity.STATUS_INDEXING, pageCount = 0))
        }
        viewModel.runInDocumentSearch(uri, "walrus")
        await("the search ends") { viewModel.runningSearch.value == 0 }
        // The open PDF would be searched instead; there is none here.
        assertEquals(emptyList<Int>(), viewModel.matchPages.value)
    }

    // @spec VIEW-SESS-001
    @Test
    fun aTappedPage_isFoundHoweverManyPagesMatch() {
        runBlocking {
            val doc = db.documentDao().getByUri(uri)!!
            for (page in 10 until 1300) {
                val id = db.pageDao().insert(PageEntity(docId = doc.id, pageNumber = page))
                db.pageTextDao().insert(PageTextEntity(id, "walrus", "walrus"))
            }
        }
        viewModel.runInDocumentSearch(uri, "walrus", preferredPage = 1250)
        await("the tapped page is active") { viewModel.activePage.value == 1250 }
        assertEquals(1293, viewModel.matchPages.value.size)
    }

    // @spec VIEW-MATCH-002
    @Test
    fun onAScannedPage_aWordIsFoundAcrossTheEndOfItsLine() {
        fun box(text: String, line: Int) = NormWord(text, 0f, line * 0.1f, 1f, line * 0.1f + 0.05f)
        val boxes = listOf(box("more", 0), box("infor-", 0), box("mation", 1), box("pre-", 1), box("war", 1))
        assertEquals(
            listOf(listOf("infor-", "mation")),
            ocrOccurrences(boxes, "information").map { hit -> hit.map { it.text } },
        )
        assertEquals("only at the end of a line", emptyList<Any>(), ocrOccurrences(boxes, "prewar"))
    }

    // @spec VIEW-MATCH-002
    @Test
    fun onAScannedPage_aPhraseIsHighlightedOnlyAsAWhole() {
        fun found(query: String, vararg boxes: String) =
            ocrOccurrences(boxes.map { NormWord(it, 0f, 0f, 1f, 1f) }, query).map { hit -> hit.map { it.text } }

        val page = arrayOf("Smith,J.", "January", "Smith", "J.", "John", "F-1")
        assertEquals(listOf(listOf("Smith,J."), listOf("Smith", "J.")), found("Smith,J", *page))
        assertEquals(listOf(listOf("Smith,J."), listOf("Smith")), found("smith", *page))
        assertEquals(listOf(listOf("John"), listOf("F-1")), found("f1 john", *page))
        assertEquals(listOf(listOf("Smith", "J.")), found("smith \"smith j\"", "Smith", "J."))
        assertEquals(listOf(listOf("visa/visas")), found("visa", "visa/visas", "advisa"))
    }

    // @spec VIEW-MATCH-006
    @Test
    fun aReplacedSearch_leavesTheNewOneRunningAndCorrect() {
        viewModel.runInDocumentSearch(uri, "walrus")
        val replaced = viewModel.runningSearch.value
        viewModel.runInDocumentSearch(uri, "otter")
        assertTrue("the new search is its own", viewModel.runningSearch.value != replaced)
        await("the new search ends") { viewModel.runningSearch.value == 0 }
        assertEquals(listOf(0, 1, 3, 4, 6, 7, 8), viewModel.matchPages.value)
    }

    // @spec VIEW-MATCH-006
    @Test
    fun clearingTheQuery_endsTheSearchAtOnce() {
        viewModel.runInDocumentSearch(uri, "walrus")
        assertTrue(viewModel.runningSearch.value != 0)
        viewModel.clearSearch()
        assertEquals(0, viewModel.runningSearch.value)
        assertEquals(emptyList<Int>(), viewModel.matchPages.value)
    }
}
