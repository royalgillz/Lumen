package com.lumen.app.data.repository

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.BookmarkEntity
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.db.entity.PageTextEntity
import com.lumen.app.data.text.TextNormalizer
import com.lumen.app.domain.model.SearchFilters
import com.lumen.app.domain.model.SearchResult
import com.lumen.app.domain.model.SortOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.Normalizer

/** Which pages and files a search finds, and which of them come first, against a
 *  real database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SearchRepositoryTest {

    private lateinit var db: LumenDatabase

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), LumenDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun close() = db.close()

    private suspend fun add(
        filename: String,
        vararg pages: String,
        status: String = DocumentEntity.STATUS_INDEXED,
        indexedAt: Long? = 1L,
    ) {
        val docId = db.documentDao().upsert(
            DocumentEntity(uri = "content://d/$filename", filename = filename, status = status, indexedAt = indexedAt)
        )
        pages.forEachIndexed { i, text ->
            val pageId = db.pageDao().insert(PageEntity(docId = docId, pageNumber = i))
            db.pageTextDao().insert(PageTextEntity(pageId, text, TextNormalizer.indexText(text)))
        }
    }

    private suspend fun search(query: String, sort: SortOrder = SortOrder.RELEVANCE): SearchRepository.Output =
        SearchRepository(db.pageTextDao(), db.documentDao(), db.bookmarkDao(), Dispatchers.Default)
            .search(query, FtsQuerySanitizer.sanitize(query)!!, SearchFilters(sortOrder = sort))

    private fun files(output: SearchRepository.Output) = output.results.map(SearchResult::filename)

    // @spec SEARCH-UI-007
    @Test
    fun aResultWithoutAFolder_saysWhereItIsFrom() = runBlocking {
        add("walrus.pdf")
        val oldRow = "content://d/tree/t/document/walrus-old"
        db.documentDao().upsert(
            DocumentEntity(uri = oldRow, filename = "walrus-old.pdf", status = DocumentEntity.STATUS_INDEXED, indexedAt = 1L)
        )

        val folders = search("walrus").results.associate { it.uri to it.folderName }
        assertEquals(mapOf("content://d/walrus.pdf" to "From another app", oldRow to ""), folders)
    }

    // @spec SEARCH-RANK-010
    @Test
    fun manyMatches_theNewestAndTheBestPageAreStillFirst() = runBlocking {
        db.withTransaction {
            repeat(7) { d ->
                add("old$d.pdf", *Array(100) { "invoice among plenty of other words on this page" }, indexedAt = d + 1L)
            }
            add("a-new.pdf", "invoice invoice invoice", indexedAt = 100L)
            // Keeps the word on fewer than half of the pages, or it would score nothing.
            add("other.pdf", *Array(800) { "something else entirely" })
        }

        assertEquals("a-new.pdf", files(search("invoice", SortOrder.MOST_RECENT)).first())
        assertEquals("old6.pdf", files(search("invoice", SortOrder.MOST_RECENT))[1])
        assertEquals("a-new.pdf", files(search("invoice", SortOrder.FILENAME)).first())

        val relevance = search("invoice")
        assertEquals("a-new.pdf", files(relevance).first())
        assertEquals(3, relevance.results.first().hitCount)
        assertEquals(200, relevance.results.size)
        assertTrue(relevance.isTruncated)
    }

    // @spec SEARCH-CNT-003
    @Test
    fun aDocumentWithMorePagesThanTheListHolds_countsThemAll() = runBlocking {
        db.withTransaction {
            add("long.pdf", *Array(300) { "invoice and once more invoice" })
            add("noted.pdf", *Array(3) { "a single invoice on this page among a good many other words" })
            add("other.pdf", *Array(400) { "something else entirely" })
            db.bookmarkDao().insert(
                BookmarkEntity(docUri = "content://d/noted.pdf", pageNumber = 0, note = "invoice due", createdAt = 1L)
            )
        }
        val results = search("invoice").results
        assertEquals(200, results.size)
        val noted = results.single { it.filename == "noted.pdf" }
        assertTrue("only its note has room in the list", noted.isNoteMatch)
        assertEquals(3 to 3, noted.docHitCount to noted.docPageCount)
        assertEquals(setOf(600 to 300), (results - noted).map { it.docHitCount to it.docPageCount }.toSet())
    }

    // @spec SEARCH-RANK-006
    @Test
    fun lettersInsideAName_doNotOutrankABetterPage() = runBlocking {
        add("Professional ethics.pdf", "the cost is one of many, and some capital was lost along the way to it")
        add("Corporate finance.pdf", "cost of capital: the cost of capital and the cost of capital again")
        add("Filler.pdf", *Array(10) { "nothing to see here" })

        assertEquals("Corporate finance.pdf", files(search("cost of capital")).first())
    }

    // @spec SEARCH-RANK-006
    @Test
    fun wordOfAHyphenatedName_isBoosted() = runBlocking {
        add("notes.pdf", "lease lease lease lease")
        add("2024-lease.pdf", "this lease begins in may and ends whenever the owner of the flat wants it to")
        add("Filler.pdf", *Array(10) { "nothing to see here" })

        assertEquals("2024-lease.pdf", files(search("lease")).first())
    }

    // @spec SEARCH-QRY-014
    @Test
    fun filename_isFoundWithoutItsAccents_andWhenStoredDecomposed() = runBlocking {
        add("Re\u0301sume\u0301.pdf", "a page")
        add("M\u00fcller.pdf", "a page")
        val korean = Normalizer.normalize("한국어 계약서.pdf", Normalizer.Form.NFD)
        add(korean, "a page")

        assertEquals(1, search("resume").results.size)
        assertEquals(1, search("r\u00e9sum\u00e9").results.size)
        assertEquals(listOf("M\u00fcller.pdf"), files(search("muller")))
        assertEquals(listOf(korean), files(search("계약서")))
    }

    // @spec SEARCH-QRY-014, SEARCH-QRY-016
    @Test
    fun chineseFilename_isFoundByAPartOfIt() = runBlocking {
        add("采购合同2026.pdf", "a page")
        add("同合.pdf", "a page")

        assertEquals(listOf("采购合同2026.pdf"), files(search("合同")))
    }

    // @spec SEARCH-QRY-013
    @Test
    fun filename_isFoundWhenTheTextIsNotIndexed_andSaysWhy() = runBlocking {
        add("Bank statement May.pdf", status = DocumentEntity.STATUS_ENCRYPTED, indexedAt = null)
        add("Bank statement June.pdf", status = DocumentEntity.STATUS_ERROR, indexedAt = null)
        add("Bank statement July.pdf", status = DocumentEntity.STATUS_PENDING, indexedAt = null)

        val snippets = search("bank statement").results.associate { it.filename to it.snippet }

        assertEquals(
            mapOf(
                "Bank statement May.pdf" to "Name matches your query. Needs a password.",
                "Bank statement June.pdf" to "Name matches your query. Its text could not be read.",
                "Bank statement July.pdf" to "Name matches your query. Not indexed yet.",
            ),
            snippets,
        )
    }

    // @spec SEARCH-QRY-015
    @Test
    fun manyMatchingFilenames_leaveRoomForPages() = runBlocking {
        db.withTransaction {
            repeat(230) { i -> add("Scan_${1000 + i}.pdf", "receipt") }
            add("Manual.pdf", "how to scan a page")
        }

        val output = search("scan")

        assertEquals(200, output.results.size)
        assertTrue(output.isTruncated)
        assertEquals("Scan_1000.pdf", output.results.first().filename)
        assertEquals("Manual.pdf", output.results[50].filename)
        assertEquals("Scan_1050.pdf", output.results[51].filename)
    }

    // @spec SEARCH-QRY-004
    @Test
    fun aNamedDocumentWhosePagesDoNotFit_isListedByName() = runBlocking {
        db.withTransaction {
            repeat(60) { i -> add("invoice-x$i.pdf", indexedAt = 1L) }
            add("other.pdf", *Array(179) { "invoice" }, indexedAt = 3L)
            add("invoice-acme.pdf", "invoice", indexedAt = 2L)
        }

        val output = search("invoice", SortOrder.MOST_RECENT)

        assertTrue("invoice-acme.pdf" in files(output))
        assertEquals(output.results.size, output.results.distinctBy { it.lineId }.size)
    }

    // @spec SEARCH-QRY-015
    @Test
    fun fewResults_areNotCalledTruncated() = runBlocking {
        repeat(60) { i -> add("Scan_${1000 + i}.pdf", "receipt") }

        val output = search("scan")

        assertEquals(60, output.results.size)
        assertFalse(output.isTruncated)
    }
}
