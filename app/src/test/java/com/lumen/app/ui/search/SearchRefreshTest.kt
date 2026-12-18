package com.lumen.app.ui.search

import android.app.Application
import android.os.Looper
import android.provider.DocumentsContract
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lumen.app.WorkManagerRule
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.DocumentTitleEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.db.entity.PageTextEntity
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.repository.SearchRepository
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.domain.model.IndexedWithin
import com.lumen.app.domain.model.SearchFilters
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.IndexExternalDocumentUseCase
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import com.lumen.app.domain.usecase.KeepExternalAccessUseCase
import com.lumen.app.domain.usecase.SearchUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Shown results follow the library, and how often they are checked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class SearchRefreshTest {

    @get:Rule
    val work = WorkManagerRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val screen = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val searches = AtomicInteger()
    private lateinit var db: LumenDatabase
    private lateinit var saf: SafRepository
    private lateinit var viewModel: SearchViewModel
    private lateinit var newViewModel: () -> SearchViewModel
    private val savedState = SavedStateHandle()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(app, LumenDatabase::class.java).allowMainThreadQueries()
            .setQueryCallback({ sql, _ -> if ("MATCH" in sql) searches.incrementAndGet() }, Runnable::run)
            .build()
        saf = SafRepository(
            app,
            PreferenceDataStoreFactory.create(scope = appScope) {
                File.createTempFile("search", ".preferences_pb").also { it.delete() }
            },
        )
        val external = ExternalDocuments(app, db.documentDao(), db.externalOpenDao(), saf, work.workManager)
        val repository = SearchRepository(db.pageTextDao(), db.documentDao(), db.bookmarkDao(), Dispatchers.Default)
        newViewModel = { SearchViewModel(
            app,
            SearchUseCase(repository),
            db.documentDao(),
            db.documentTitleDao(),
            db.externalOpenDao(),
            work.workManager,
            saf,
            KeepExternalAccessUseCase(
                app, db, db.externalOpenDao(), db.documentDao(), saf,
                IndexExternalDocumentUseCase(work.workManager, db.documentDao()), external,
                IndexLibraryUseCase(LibraryRepository(saf, db.documentDao()), work.workManager, external),
            ),
            external,
            appScope,
            savedState,
        ) }
        viewModel = newViewModel()
    }

    @After
    fun tearDown() {
        screen.cancel()
        viewModel.viewModelScope.cancel()
        appScope.cancel()
        db.close()
    }

    /** Lets the main thread and its clock run until [condition] holds. */
    private fun await(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition() && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue(what, condition())
    }

    private fun idle(seconds: Int) = repeat(seconds * 20) {
        shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        Thread.sleep(5)
    }

    // @spec SEARCH-UI-016
    @Test
    fun shownResults_followALibraryThatChanges_withoutALoadingState() {
        screen.launch { viewModel.results.collect {} }
        viewModel.query.value = "walrus"
        await("the search starts") { viewModel.isSearching.value }
        await("and finds nothing yet") { !viewModel.isSearching.value }
        assertTrue(viewModel.results.value.isEmpty())
        val loading = mutableListOf<Boolean>()
        screen.launch { viewModel.isSearching.collect { loading += it } }

        val docId = runBlocking {
            val id = db.documentDao().upsert(
                DocumentEntity(uri = "content://d/a", filename = "a.pdf", status = DocumentEntity.STATUS_PENDING)
            )
            val page = db.pageDao().insert(PageEntity(docId = id, pageNumber = 0))
            db.pageTextDao().insert(PageTextEntity(page, "a walrus", "a walrus"))
            db.documentDao().updateStatus(id, DocumentEntity.STATUS_INDEXED)
            id
        }
        await("an indexed document appears") { viewModel.results.value.size == 1 }

        runBlocking { db.documentTitleDao().upsert(DocumentTitleEntity("content://d/a", "New name")) }
        await("a new name appears") { viewModel.results.value.single().displayTitle == "New name" }

        runBlocking { db.documentDao().delete(docId) }
        await("a removed document goes") { viewModel.results.value.isEmpty() }
        assertFalse("the list never went back to loading", loading.drop(1).contains(true))
    }

    // Android ended the app while a result was open.
    // @spec SEARCH-UI-028
    @Test
    fun theSearchAndItsFilters_areThereAgain_afterTheAppWasEnded() {
        runBlocking { saf.addFolder(docs) }
        idle(1)
        viewModel.query.value = "walrus"
        val filters = SearchFilters(folderIds = setOf("primary:Docs"), indexedWithin = IndexedWithin.THIS_WEEK)
        viewModel.filters.value = filters
        idle(1)
        viewModel.viewModelScope.cancel()

        viewModel = newViewModel()

        assertEquals("walrus", viewModel.query.value)
        assertEquals(filters, viewModel.filters.value)
        await("it runs again") { viewModel.shownSearch.value?.first == "walrus" }
    }

    private val docs = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:Docs")

    // @spec SEARCH-FLT-001
    @Test
    fun aFolderThatIsRemoved_leavesTheFilter() {
        val other = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:Other")
        runBlocking { saf.addFolder(docs); saf.addFolder(other) }
        idle(1)
        viewModel.filters.value = SearchFilters(folderIds = setOf("primary:Docs", "primary:Other"), ocrOnly = true)
        idle(1)
        runBlocking { saf.removeFolder(docs) }
        await("only the folder that is left") { viewModel.filters.value.folderIds == setOf("primary:Other") }
        assertTrue("the other filters stay", viewModel.filters.value.ocrOnly)
    }

    // The rows on screen are still the old ones while the next search runs.
    // @spec SEARCH-UI-025
    @Test
    fun theRowsKeepTheWordsTheyWereFoundWith() {
        screen.launch { viewModel.results.collect {} }
        viewModel.query.value = "walrus"
        await("the search has run") { viewModel.shownSearch.value?.first == "walrus" }
        viewModel.query.value = "walrus tusk"
        assertEquals("walrus", viewModel.shownSearch.value?.first)
        await("then the next") { viewModel.shownSearch.value?.first == "walrus tusk" }
    }

    // @spec SEARCH-UI-016
    @Test
    fun theIndexersOwnBookkeeping_doesNotRepeatTheSearch() {
        val id = runBlocking { db.documentDao().upsert(DocumentEntity(uri = "content://d/a", filename = "a.pdf")) }
        val visit = screen.launch { viewModel.results.collect {} }
        viewModel.query.value = "walrus"
        idle(seconds = 3)
        val before = searches.get()
        assertTrue("the search ran", before > 0)

        repeat(5) {
            runBlocking { db.documentDao().addIndexAttempt(id) }
            idle(seconds = 3)
        }
        assertEquals(before, searches.get())

        runBlocking { db.documentTitleDao().upsert(DocumentTitleEntity("content://d/a", "New name")) }
        await("a title is a change") { searches.get() == before + 1 }

        visit.cancel()
        idle(seconds = 3)
        screen.launch { viewModel.results.collect {} }
        await("coming back refreshes") { searches.get() == before + 2 }
    }

    // @spec SEARCH-UI-016
    @Test
    fun aBurstOfChanges_isFollowedAtOnceThenSparsely_andNeverMissesTheLast() {
        val burst = flow {
            repeat(50) { i ->
                emit(i)
                delay(100)
            }
        }

        val seen = mutableListOf<Int>()
        // Not runTest: it fails on what earlier tests' database threads threw.
        val clock = TestScope()
        clock.launch { burst.atMostEvery(2_000).toList(seen) }
        clock.testScheduler.advanceUntilIdle()

        assertEquals(0, seen.first())
        assertEquals(49, seen.last())
        assertEquals(4, seen.size)
    }

    private fun add(name: String, text: String) = runBlocking {
        val id = db.documentDao().upsert(DocumentEntity(uri = "content://d/$name", filename = name, status = DocumentEntity.STATUS_INDEXED))
        val page = db.pageDao().insert(PageEntity(docId = id, pageNumber = 0))
        db.pageTextDao().insert(PageTextEntity(page, text, text))
        id
    }

    // The list keeps its place only when all of it is there at once.
    // @spec SEARCH-UI-028
    @Test
    fun afterTheAppWasEnded_bothPartsOfTheListComeTogether() {
        add("full.pdf", "walrus diet")
        add("part.pdf", "a walrus")
        repeat(3) { add("other$it.pdf", "something else") }
        viewModel.query.value = "walrus diet"
        idle(1)
        viewModel.viewModelScope.cancel()

        viewModel = newViewModel()
        val seen = mutableListOf<Int>()
        screen.launch { viewModel.results.collect { if (it.isNotEmpty()) seen += viewModel.someWords.value.size } }
        await("the results") { seen.isNotEmpty() }
        assertEquals(1, seen.first())
    }

    // @spec SEARCH-SOME-004
    @Test
    fun pagesWithSomeOfTheWords_arriveWithTheEmptyList_andFollowTheLibrary() {
        val walrus = add("a.pdf", "a walrus")
        repeat(3) { add("other$it.pdf", "something else") }
        screen.launch { viewModel.results.collect {} }
        val seen = mutableListOf<Int>()
        viewModel.query.value = "walrus diet"
        await("the search starts") { viewModel.isSearching.value }
        screen.launch { viewModel.isSearching.collect { if (!it) seen += viewModel.someWords.value.size } }
        await("and ends") { seen.isNotEmpty() }
        assertEquals("no moment without them", 1, seen.first())
        assertTrue(viewModel.results.value.isEmpty())

        runBlocking { db.documentDao().delete(walrus) }
        await("a removed PDF leaves") { viewModel.someWords.value.isEmpty() }
    }
}
