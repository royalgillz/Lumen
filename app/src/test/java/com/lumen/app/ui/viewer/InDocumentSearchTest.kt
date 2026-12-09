package com.lumen.app.ui.viewer

import android.app.Application
import android.graphics.RectF
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.db.entity.PageTextEntity
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.pdf.PdfHighlighter
import com.lumen.app.data.repository.SearchRepository
import com.lumen.app.data.text.NormalizedMatcher
import com.lumen.app.domain.usecase.IndexExternalDocumentUseCase
import com.lumen.app.domain.usecase.KeepExternalAccessUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
        val indexExternal = IndexExternalDocumentUseCase(WorkManager.getInstance(app), db.documentDao())
        viewModel = PdfViewerViewModel(
            app,
            PdfHighlighter(app),
            SearchRepository(db.pageTextDao(), db.documentDao(), db.bookmarkDao(), Dispatchers.Default),
            saf,
            db.pageDao(),
            db.documentDao(),
            db.documentTitleDao(),
            db.externalOpenDao(),
            db.bookmarkDao(),
            indexExternal,
            KeepExternalAccessUseCase(
                app, db, db.externalOpenDao(), db.documentDao(), db.documentTitleDao(), db.renameDao(), saf, indexExternal,
            ),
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
