package com.lumen.app.data.repository

import android.content.Context
import android.provider.DocumentsContract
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
        folder: String? = null,
        title: String? = null,
    ) {
        val docId = db.documentDao().upsert(
            DocumentEntity(uri = "content://d/$filename", filename = filename, status = status, indexedAt = indexedAt, derivedTitle = title,
                treeUri = folder?.let { DocumentsContract.buildTreeDocumentUri("docs", it).toString() }.orEmpty())
        )
        pages.forEachIndexed { i, text ->
            val pageId = db.pageDao().insert(PageEntity(docId = docId, pageNumber = i))
            db.pageTextDao().insert(PageTextEntity(pageId, text, TextNormalizer.indexText(text)))
        }
    }

    private suspend fun search(query: String, sort: SortOrder = SortOrder.RELEVANCE): SearchRepository.Output =
        SearchRepository(db.pageTextDao(), db.documentDao(), db.bookmarkDao(), Dispatchers.Default)
            .search(query, FtsQuerySanitizer.sanitize(query)!!, SearchFilters(sortOrder = sort))

    // The title can come from the file's title field and stand on no page.
    // @spec SEARCH-QRY-004
    @Test
    fun theAutomaticTitle_isFound() = runBlocking {
        add("DOC-20260428-WA0006.pdf", "monthly rent", title = "Lease Meyer")
        add("other.pdf", "something else")
        assertEquals(listOf("DOC-20260428-WA0006.pdf"), files(search("lease meyer")))
    }

    // A folder added on its own keeps its PDFs when the folder around it is added too.
    // @spec SEARCH-FLT-002
    @Test
    fun aFolderFilter_includesTheLibraryFoldersInsideIt() = runBlocking {
        add("outer.pdf", "walrus", folder = "primary:Documents")
        add("inner.pdf", "walrus", folder = "primary:Documents/School")
        add("other.pdf", "walrus", folder = "primary:Documents2")
        suspend fun inFolder(id: String) = SearchRepository(db.pageTextDao(), db.documentDao(), db.bookmarkDao(), Dispatchers.Default)
            .search("walrus", FtsQuerySanitizer.sanitize("walrus")!!, SearchFilters(folderIds = setOf(id))).results.map { it.filename }.toSet()
        assertEquals(setOf("outer.pdf", "inner.pdf"), inFolder("primary:Documents"))
        assertEquals(setOf("inner.pdf"), inFolder("primary:Documents/School"))
        assertEquals(setOf("outer.pdf", "inner.pdf", "other.pdf"), inFolder("primary:"))
    }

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

    // @spec SEARCH-SOME-001, SEARCH-SOME-003
    @Test
    fun missingWords_areNamedAsTyped() = runBlocking {
        add("a.pdf", "transcript of the walrus chapter bankruptcy")
        repeat(4) { add("other$it.pdf", "an otter") }
        fun missing(query: String) = runBlocking { someWords(query).map { it.someWords!!.missing } }
        assertEquals(listOf(listOf("3.5", "4.0")), missing("3.5/4.0 transcript"))
        assertEquals("a symbol is in no index", listOf(listOf("fasting")), missing("walrus >= fasting"))
        assertEquals("a single digit is asked for", listOf(listOf("7")), missing("chapter 7 bankruptcy"))
    }

    // @spec SEARCH-QRY-017
    @Test
    fun filename_isFoundWithItsExtension() = runBlocking {
        for (name in listOf("invoice.pdf", "Bank statement May.pdf", "report (1).pdf", "March .pdf", "contract.pdf.signed.pdf")) add(name, "a page")
        for (query in listOf("invoice.pdf", "Bank statement May.PDF", "\"bank statement may.pdf\"", "report (1).pdf", "March .pdf", "contract.pdf.signed.pdf", "contract.pdf.signed")) {
            assertEquals(query, 1, search(query).results.size)
        }
        assertEquals("the extension alone names no file", listOf("contract.pdf.signed.pdf"), files(search("pdf")))
    }

    // @spec SEARCH-QRY-017
    @Test
    fun aFullFileName_isNeverCutFromTheList() = runBlocking {
        repeat(210) { add("20250000_%03d.pdf".format(it)) }
        add("5.pdf")
        assertEquals("5.pdf", files(search("5.PDF")).first())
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

    private suspend fun someWords(query: String, filters: SearchFilters = SearchFilters()): List<SearchResult> {
        val repository = SearchRepository(db.pageTextDao(), db.documentDao(), db.bookmarkDao(), Dispatchers.Default)
        val exact = repository.search(query, FtsQuerySanitizer.sanitize(query)!!, filters)
        return repository.searchSomeWords(query, filters, exact)
    }

    // @spec SEARCH-SOME-001, SEARCH-SOME-002, SEARCH-SOME-003, SEARCH-SOME-005
    @Test
    fun pagesWithSomeOfTheWords_bestFirst_sayWhatTheyLack() = runBlocking {
        add("fees.pdf", "to start with, a long page of the rules and then the visa fee for students in R&D")
        add("visa.pdf", "the visa office")
        add("all.pdf", "the visa fee to work here")
        add("other.pdf", *Array(12) { "the weather to come" })

        val found = someWords("the Visa fee, to work")
        assertEquals("the page with every word is a result already", listOf("fees.pdf", "visa.pdf"), found.map { it.filename })
        assertEquals(listOf(listOf("work"), listOf("fee", "work")), found.map { it.someWords!!.missing })
        assertEquals("Visa", found[1].someWords!!.found)
        assertEquals(setOf("Visa", "fee"), found[0].someWords!!.found.split(" ").toSet())
        val snippet = found[0].snippet
        assertEquals(listOf("visa", "fee"), found[0].snippetHighlights.map { snippet.substring(it) })
        assertTrue("cut around the rare words, not the first \"to\": $snippet", snippet.startsWith("…"))

        // The search inside the opened PDF must find the page again.
        for (row in found) {
            val again = db.pageTextDao().searchPagesInDocument(FtsQuerySanitizer.sanitize(row.someWords!!.found)!!, row.uri)
            assertEquals(listOf(row.pageNumber), again)
        }
        assertEquals("a word with a symbol in it stays one word", listOf("fees.pdf"), someWords("r&d walrus").map { it.filename })
    }

    // @spec SEARCH-SOME-003, SEARCH-SOME-005
    @Test
    fun singleLettersAndDigits_areNamedAsMissing_butFindNoPage() = runBlocking {
        add("vitamins.pdf", "vitamin and dosage")
        add("seven.pdf", "only the 7 here")
        add("other.pdf", *Array(12) { "the weather to come" })

        val letter = someWords("vitamin K dosage").single()
        assertEquals("vitamins.pdf" to listOf("K"), letter.filename to letter.someWords!!.missing)
        val digit = someWords("vitamin 7").single()
        assertEquals("vitamins.pdf" to listOf("7"), digit.filename to digit.someWords!!.missing)

        // A digit still tells which of many pages is the best.
        add("contents.pdf", *Array(12) { "chapter" })
        add("book.pdf", "a long page of the book that begins with chapter 7 and goes on for a while")
        add("more.pdf", *Array(20) { "the weather to come" })
        val best = someWords("chapter 7 eigenvalues").first()
        assertEquals("book.pdf" to listOf("eigenvalues"), best.filename to best.someWords!!.missing)
    }

    // @spec SEARCH-SOME-001
    @Test
    fun noPagesWithSomeOfTheWords_whereTheyWouldNotHelp() = runBlocking {
        add("visa.pdf", "the visa office")
        add("other.pdf", *Array(12) { "the weather to come" })
        for (query in listOf("lawyer", "\"visa lawyer\"", "the lawyer", "l visa")) {
            assertEquals(query, emptyList<SearchResult>(), someWords(query))
        }
        assertEquals(emptyList<SearchResult>(), someWords("visa lawyer", SearchFilters(sortOrder = SortOrder.FILENAME)))
        assertEquals(emptyList<SearchResult>(), someWords("visa lawyer", SearchFilters(folderIds = setOf("gone"))))
        assertEquals(1, someWords("visa lawyer").size)
    }
}
