package com.lumen.app.data.repository

import android.net.Uri
import android.provider.DocumentsContract
import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.fs.isInside
import com.lumen.app.data.db.dao.BookmarkDao
import com.lumen.app.data.db.dao.DocumentDao
import com.lumen.app.data.db.dao.NoteSearchRow
import com.lumen.app.data.db.dao.PageSearchRow
import com.lumen.app.data.db.dao.PageTextDao
import com.lumen.app.data.db.dao.SearchDocumentRow
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.text.NormalizedMatcher
import com.lumen.app.data.text.QueryQuotes
import com.lumen.app.data.text.SnippetBuilder
import com.lumen.app.data.text.TextNormalizer
import com.lumen.app.di.ComputeDispatcher
import com.lumen.app.domain.model.DocumentTitles
import com.lumen.app.domain.model.ScorerVariant
import com.lumen.app.domain.model.SearchFilters
import com.lumen.app.domain.model.SearchResult
import com.lumen.app.domain.model.SomeWords
import com.lumen.app.domain.model.SortOrder
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

@Singleton
class SearchRepository @Inject constructor(
    private val pageTextDao: PageTextDao,
    private val documentDao: DocumentDao,
    private val bookmarkDao: BookmarkDao,
    @ComputeDispatcher private val computeDispatcher: CoroutineDispatcher,
) {
    data class Output(val results: List<SearchResult>, val isTruncated: Boolean)

    /**
     * Content search runs against the page-level FTS index: one result row per
     * matching PAGE, with every query token somewhere on that page (line breaks
     * don't matter). Relevance is computed from FTS4 matchinfo (SearchRanking —
     * BM25 or the legacy hit count, per [variant]) plus a boost when the
     * document's name also contains query words.
     *
     * The whole body runs on the compute dispatcher: blob parsing, scoring,
     * sorting, and snippet building are CPU work; Room only takes the SQL
     * itself off-main.
     */
    // @spec SEARCH-RANK-008
    suspend fun search(
        rawQuery: String,
        sanitizedQuery: String,
        filters: SearchFilters = SearchFilters(),
        variant: ScorerVariant = ScorerVariant.DEFAULT,
    ): Output = withContext(computeDispatcher) {
        // Folder filter is expressed as tree *document IDs*; documents store full
        // tree URI strings. Resolve the selected IDs to the matching URI strings so
        // the filter can run inside the SQL, before the row cap.
        val filterByFolder = filters.folderIds.isNotEmpty()
        val selectedTreeUris = if (filterByFolder) {
            filteredTreeUris(filters)
        } else {
            emptyList()
        }
        if (filterByFolder && selectedTreeUris.isEmpty()) return@withContext Output(emptyList(), false)

        val minIndexedAt = filters.indexedWithin.cutoffMillis()

        // Everything a row shows about its document. One read per search: there are
        // far fewer documents than matching pages.
        val documents = pageTextDao.searchDocuments(
            filterByFolder = if (filterByFolder) 1 else 0,
            treeUris = selectedTreeUris,
            minIndexedAt = minIndexedAt,
        )
        val documentsById = documents.associateBy { it.id }

        // Every match, not a sample: the sort below must see the page it would put
        // first, whenever that page was indexed.
        // @spec SEARCH-RANK-010
        val rows = pageTextDao.searchPages(
            query = sanitizedQuery,
            filterByFolder = if (filterByFolder) 1 else 0,
            treeUris = selectedTreeUris,
            ocrOnly = if (filters.ocrOnly) 1 else 0,
            minIndexedAt = minIndexedAt,
            limit = MATCH_LIMIT + 1,
        )
        val contentTruncated = rows.size > MATCH_LIMIT

        // Filename matching shares content search's definition of "matches":
        // the query parses through the same FtsQuerySanitizer path as the
        // MATCH expression (so "802.11b/g" splits identically and quoted
        // phrases group identically in both lanes), and both sides pass
        // through TextNormalizer, so "I20" finds
        // "I-20.pdf" and "resume" finds "Résumé.pdf". The extension is
        // stripped first — merging name and extension would let "pdf" match
        // every file and create boundary artifacts ("20p").
        // @spec SEARCH-QRY-006, SEARCH-QRY-011, SEARCH-QRY-014
        val queryPhrases = FtsQuerySanitizer.parsePhrases(rawQuery).distinct()

        // Which matchinfo phrases each query phrase became: FTS4 makes one phrase
        // of a quoted segment and one of every part of a word.
        var ftsPhraseCount = 0
        val ftsPhrases = queryPhrases.map { phrase ->
            val first = ftsPhraseCount
            ftsPhraseCount += if (phrase.size == 1) NormalizedMatcher.termsOf(phrase[0]).size else 1
            first until ftsPhraseCount
        }

        // matchinfo is parsed once per row and reused for both the relevance score
        // and the per-result hitCount — badge and ranking can never disagree.
        // A quoted phrase is ONE matchinfo phrase, so it counts once per adjacent
        // occurrence, never once per word.
        // @spec SEARCH-CNT-002, SEARCH-RANK-002
        val nameBoosts = HashMap<Long, Double>()
        val contentHits = rows.take(MATCH_LIMIT).mapNotNull { page ->
            val document = documentsById[page.docId] ?: return@mapNotNull null
            val stats = SearchRanking.parse(page.matchInfo)
            // How many pages contain a phrase is the same in every row, so one row's
            // stats serve the whole document.
            // @spec SEARCH-RANK-006
            val nameBoost = nameBoosts.getOrPut(document.id) {
                val names = nameBoostTargets(document)
                queryPhrases.indices.sumOf { i ->
                    if (SearchRanking.boostsName(names, queryPhrases[i])) {
                        SearchRanking.nameBoost(stats, ftsPhrases[i])
                    } else {
                        0.0
                    }
                }
            }
            val rank = RankedRow(
                score = SearchRanking.score(stats, nameBoost, variant),
                rawHits = stats?.totalHits ?: 0,
                filename = document.filename,
                pageNumber = page.pageNumber,
            )
            ContentHit(page, document, rank)
        }

        // @spec SEARCH-RANK-001, SEARCH-RANK-003
        val contentSorted = when (filters.sortOrder) {
            SortOrder.RELEVANCE -> contentHits
                .sortedWith(compareBy(SearchRanking.orderComparator()) { it.rank })
            SortOrder.FILENAME -> contentHits
                .sortedWith(compareBy({ it.document.filename.lowercase() }, { it.page.pageNumber }))
            SortOrder.MOST_RECENT -> contentHits
                .sortedWith(
                    compareByDescending<ContentHit> { it.document.indexedAt ?: 0L }
                        .thenBy { it.page.pageNumber }
                )
        }
        val contentShown = contentSorted.take(RESULT_LIMIT)
        // @spec SEARCH-CNT-003
        val hitsAndPages = contentHits.groupingBy { it.document.id }
            .fold(0 to 0) { (hits, pages), hit -> hits + hit.rank.rawHits to pages + 1 }

        // Filename search complements content search. Skip when OCR-only filter is
        // active. Token matching runs in Kotlin because SQLite's lower() is
        // ASCII-only and instr() would force contiguous-phrase semantics; here each
        // token may appear anywhere in the folded basename, while a quoted phrase
        // must appear adjacently.
        // @spec SEARCH-QRY-004
        // Names are kept without the extension, so one that is typed goes too.
        val namePhrases = FtsQuerySanitizer.parsePhrases(rawQuery.replace(PDF_EXTENSION, "")).distinct()
        val filenameMatches = if (filters.ocrOnly || namePhrases.isEmpty()) {
            emptyList()
        } else {
            // Only the pages that stay in the list however many filename and note rows
            // come before them.
            val shownDocIds = contentShown.take(RESULT_LIMIT - FILENAME_LEAD_LIMIT - NOTE_MATCH_LIMIT)
                .mapTo(HashSet()) { it.document.id }
            documents.filter { row ->
                row.id !in shownDocIds && nameMatchTargets(row).let { targets ->
                    namePhrases.all { phrase -> targets.any { nameContains(it, phrase) } }
                }
            }
        }
        val filenameSorted = when (filters.sortOrder) {
            SortOrder.RELEVANCE, SortOrder.FILENAME -> filenameMatches.sortedBy { it.filename.lowercase() }
            SortOrder.MOST_RECENT -> filenameMatches.sortedByDescending { it.indexedAt ?: 0L }
        }.let { sorted ->
            // The list is cut: the file whose whole name was typed must be in it.
            // @spec SEARCH-QRY-017
            val typed = TextNormalizer.normalize(rawQuery.replace("\"", "").trim())
            sorted.sortedByDescending { TextNormalizer.normalize(it.filename) == typed }
        }

        // Bookmark notes live outside both FTS tables; they get the same
        // Kotlin-side lane as filenames, but with NormalizedMatcher semantics —
        // notes are prose like page text, not identifiers like filenames — so a
        // quoted phrase stays adjacent here too.
        // @spec SEARCH-NOTE-001
        val noteMatches = if (filters.ocrOnly || queryPhrases.isEmpty()) {
            emptyList()
        } else {
            bookmarkDao.noteSearchRows(
                filterByFolder = if (filterByFolder) 1 else 0,
                treeUris = selectedTreeUris,
                minIndexedAt = minIndexedAt,
            )
                .filter { row -> NormalizedMatcher.matchesAllPhrases(row.note, rawQuery) }
        }
        val noteSorted = when (filters.sortOrder) {
            SortOrder.RELEVANCE, SortOrder.FILENAME ->
                noteMatches.sortedWith(compareBy({ it.filename.lowercase() }, { it.pageNumber }))
            SortOrder.MOST_RECENT -> noteMatches
                .sortedWith(
                    compareByDescending<NoteSearchRow> { it.indexedAt ?: 0L }
                        .thenBy { it.pageNumber }
                )
        }

        // Filename matches go first: when the query names a document, that document
        // is almost always what the user wants, and appending them after content
        // matches let the 200-row cap silently drop them. Only the first few,
        // though: a name shared by hundreds of files ("Scan_…") must leave room for
        // the pages that contain the word, and the rest of them follow those.
        // @spec SEARCH-QRY-015
        val filenameRows = filenameSorted.take(RESULT_LIMIT).map { row ->
            SearchResult(
                // Negative synthetic IDs prevent key collisions with page IDs.
                lineId = -row.id,
                docId = row.id,
                uri = row.uri,
                filename = row.filename,
                displayTitle = DocumentTitles.displayTitle(row.customTitle, row.derivedTitle, row.filename),
                pageNumber = 0,
                lineNumber = 0,
                snippet = filenameMatchText(row.status),
                isOcr = false,
                folderName = treeUriToFolderName(row.treeUri, row.uri),
                isFilenameMatch = true,
            )
        }
        val combined = buildList {
            addAll(filenameRows.take(FILENAME_LEAD_LIMIT))
            // Note matches rank between the lanes: a note is the user's own
            // annotation — more intentional than body text — but a document
            // named by the query is still the strongest signal.
            // @spec SEARCH-NOTE-002, SEARCH-NOTE-003
            addAll(noteSorted.take(NOTE_MATCH_LIMIT).map { row ->
                val spans = NormalizedMatcher.findMatches(row.note, rawQuery)
                val snippet = SnippetBuilder.build(row.note, spans)
                SearchResult(
                    // Offset keeps synthetic note keys clear of the filename
                    // rows' -docId keys.
                    lineId = -(NOTE_KEY_OFFSET + row.bookmarkId),
                    docId = row.docId,
                    uri = row.docUri,
                    filename = row.filename,
                    displayTitle = DocumentTitles.displayTitle(row.customTitle, row.derivedTitle, row.filename),
                    pageNumber = row.pageNumber,
                    lineNumber = 0,
                    snippet = snippet.text,
                    snippetHighlights = snippet.highlights,
                    isOcr = false,
                    folderName = treeUriToFolderName(row.treeUri, row.docUri),
                    isNoteMatch = true,
                    // The text of the document may match too, below the pages listed here.
                    docHitCount = hitsAndPages[row.docId]?.first ?: 0,
                    docPageCount = hitsAndPages[row.docId]?.second ?: 0,
                )
            })
            addAll(contentShown.map { hit ->
                // The snippet is filled from original text below, displayed rows only.
                pageResult(hit).copy(
                    // The viewer computes exact rects itself and starts at the first
                    // occurrence — a per-line rank could never index token rects
                    // reliably (a line with two hits is one FTS row).
                    occurrenceOnPage = 0,
                    hitCount = hit.rank.rawHits,
                    docHitCount = hitsAndPages.getValue(hit.document.id).first,
                    docPageCount = hitsAndPages.getValue(hit.document.id).second,
                )
            })
            addAll(filenameRows.drop(FILENAME_LEAD_LIMIT))
        }

        val results = buildSnippets(combined.take(RESULT_LIMIT), rawQuery)
        val truncated = contentTruncated ||
            contentSorted.size + filenameSorted.size + noteSorted.size > results.size
        return@withContext Output(results, truncated)
    }

    /**
     * The best pages that hold only some of the words of [rawQuery]; none where they would
     * not help: for one word, a quoted phrase, a sorted list, or when [exact] is full.
     */
    // @spec SEARCH-SOME-001, SEARCH-SOME-002, SEARCH-SOME-003
    suspend fun searchSomeWords(
        rawQuery: String,
        filters: SearchFilters,
        exact: Output,
    ): List<SearchResult> = withContext(computeDispatcher) {
        if (exact.isTruncated || filters.sortOrder != SortOrder.RELEVANCE ||
            QueryQuotes.segments(rawQuery).any { it.quoted }
        ) return@withContext emptyList()
        val typedWords = rawQuery.replace(FtsQuerySanitizer.SEPARATORS, " ").split(WHITESPACE)
            .flatMap { typed ->
                val phrases = FtsQuerySanitizer.parsePhrases(typed)
                phrases.map { QueryWord(if (phrases.size == 1) typed.trim { c -> c in PUNCTUATION } else it.joinToString(""), it) }
            }
            .distinctBy { it.phrase }
            // A symbol such as ">=" is in no index.
            .filter { word -> word.phrase.any { NormalizedMatcher.termsOf(it).isNotEmpty() } }
        // One Latin letter starts a word on nearly every page.
        val words = typedWords.filterNot {
            it.phrase.size == 1 && it.phrase[0].length == 1 && !it.phrase[0][0].isDigit() &&
                !TextNormalizer.isUnspaced(it.phrase[0].codePointAt(0))
        }
        if (words.size < 2) return@withContext emptyList()

        val treeUris = filteredTreeUris(filters)
        if (filters.folderIds.isNotEmpty() && treeUris.isEmpty()) return@withContext emptyList()
        val filterByFolder = if (filters.folderIds.isEmpty()) 0 else 1
        val minIndexedAt = filters.indexedWithin.cutoffMillis()
        suspend fun pages(words: List<QueryWord>, limit: Int) = pageTextDao.searchPages(
            query = FtsQuerySanitizer.anyOf(words.map { it.phrase }),
            filterByFolder = filterByFolder,
            treeUris = treeUris,
            ocrOnly = if (filters.ocrOnly) 1 else 0,
            minIndexedAt = minIndexedAt,
            limit = limit,
        )

        // Any row tells how many pages hold each word.
        val stats = pages(words, limit = 1).firstOrNull()?.let { SearchRanking.parse(it.matchInfo) }
            ?.takeIf { it.phraseDf.size == words.size } ?: return@withContext emptyList()
        val pagesWith = words.indices.associate { words[it] to stats.phraseDf[it] }
        val common = words.filter { pagesWith.getValue(it) * 2 > stats.rowCount }.toSet()
        // Rarest first, as many as fit in what a search ranks: past that, FTS4 would hand
        // over the newest pages and not the best.
        val used = mutableListOf<QueryWord>()
        // The viewer cannot search for a single digit, so that only helps to rank.
        // @spec SEARCH-SOME-005
        val (digits, rare) = (words - common).filter { pagesWith.getValue(it) > 0 }
            .sortedBy { pagesWith.getValue(it) }.partition { !FtsQuerySanitizer.canSearch(it.typed) }
        if (rare.isEmpty()) return@withContext emptyList()
        for (word in rare + digits) {
            if (used.isNotEmpty() && (used + word).sumOf { pagesWith.getValue(it) } > MATCH_LIMIT) break
            used += word
        }
        val searchable = used.indices.filter { used[it] in rare }

        val documents = pageTextDao.searchDocuments(filterByFolder, treeUris, minIndexedAt).associateBy { it.id }
        val listed = exact.results.mapTo(HashSet()) { it.lineId }
        val best = pages(used, MATCH_LIMIT).filter { it.pageId !in listed }.mapNotNull { page ->
            val document = documents[page.docId] ?: return@mapNotNull null
            val match = SearchRanking.parse(page.matchInfo)
            if (match != null && searchable.none { match.phraseTf[it] > 0 }) return@mapNotNull null
            val score = SearchRanking.score(match, nameBoost = 0.0, ScorerVariant.BM25)
            // More of the words first: BM25 alone can put a short page with one word over a long one with two.
            (match?.phraseTf?.count { it > 0 } ?: 0) to
                ContentHit(page, document, RankedRow(score, match?.totalHits ?: 0, document.filename, page.pageNumber))
        }.sortedWith(compareByDescending<Pair<Int, ContentHit>> { it.first }.thenBy(SearchRanking.orderComparator()) { it.second.rank })
            .take(SOME_WORDS_LIMIT).map { it.second }

        val textById = pageTextDao.textsForPages(best.map { it.page.pageId }).associate { it.pageId to it.text }
        best.mapNotNull { hit ->
            val text = textById[hit.page.pageId] ?: return@mapNotNull null
            val spans = typedWords.associateWith { NormalizedMatcher.findMatches(text, listOf(it.phrase.flatMap(NormalizedMatcher::termsOf))) }
            val found = used.filter { spans.getValue(it).isNotEmpty() }
            val missing = typedWords.filter { spans.getValue(it).isEmpty() }
            // Around the rarest word: the first one on the page is often a word like "to".
            val snippet = SnippetBuilder.build(
                text, found.flatMap { spans.getValue(it) }, around = found.firstOrNull()?.let { spans.getValue(it).first() },
            )
            pageResult(hit).copy(
                snippet = snippet.text,
                snippetHighlights = snippet.highlights,
                someWords = SomeWords(
                    found = found.ifEmpty { used }.joinToString(" ") { it.typed },
                    missing = (missing - common).ifEmpty { missing }.map { it.typed },
                ),
            )
        }
    }

    /** One word as the user [typed] it, and as [FtsQuerySanitizer.parsePhrases] reads it. */
    private data class QueryWord(val typed: String, val phrase: List<String>)

    /** The result row of a page, still without its snippet and counts. */
    private fun pageResult(hit: ContentHit) = SearchResult(
        // Page-granularity results: the stable row key is the page id.
        lineId = hit.page.pageId,
        docId = hit.document.id,
        uri = hit.document.uri,
        filename = hit.document.filename,
        displayTitle = DocumentTitles.displayTitle(
            hit.document.customTitle, hit.document.derivedTitle, hit.document.filename,
        ),
        pageNumber = hit.page.pageNumber,
        lineNumber = 0,
        snippet = "",
        isOcr = hit.page.isOcr,
        folderName = treeUriToFolderName(hit.document.treeUri, hit.document.uri),
    )

    /**
     * Second phase of the search: snippets come from ORIGINAL page text (the
     * FTS column holds normalized text), built in Kotlin for just the displayed
     * rows. Spans come from NormalizedMatcher, so what's bold is exactly what
     * matched; when the matcher finds nothing despite the FTS hit, the row
     * keeps a start-of-page snippet rather than being dropped.
     */
    // @spec SEARCH-SNIP-003, SEARCH-MATCH-004
    private suspend fun buildSnippets(
        results: List<SearchResult>,
        rawQuery: String,
    ): List<SearchResult> {
        val pageIds = results.filter { !it.isFilenameMatch && !it.isNoteMatch }.map { it.lineId }
        if (pageIds.isEmpty()) return results
        val textById = pageTextDao.textsForPages(pageIds).associate { it.pageId to it.text }
        val phrases = NormalizedMatcher.phrasesOf(rawQuery)
        // Side by side: a common word fills the list, and the results wait for all of it.
        return coroutineScope {
            results.map { result ->
                async {
                    val text = if (result.isFilenameMatch || result.isNoteMatch) null else textById[result.lineId]
                    if (text == null) {
                        result
                    } else {
                        val snippet = SnippetBuilder.of(text, phrases)
                        result.copy(snippet = snippet.text, snippetHighlights = snippet.highlights)
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun searchPagesInDocument(sanitizedQuery: String, docUri: String): List<Int> =
        pageTextDao.searchPagesInDocument(sanitizedQuery, docUri)

    /** A matching page with its document and its place under RELEVANCE. */
    private data class ContentHit(
        val page: PageSearchRow,
        val document: SearchDocumentRow,
        val rank: RankedRow,
    )

    /** The second line of a filename row. When the text of the file is not in the
     *  index it says why, because no other search can find the file. */
    // @spec SEARCH-QRY-013
    private fun filenameMatchText(status: String): String = when (status) {
        DocumentEntity.STATUS_INDEXED -> "Name matches your query."
        DocumentEntity.STATUS_ENCRYPTED -> "Name matches your query. Needs a password."
        DocumentEntity.STATUS_ERROR -> "Name matches your query. Its text could not be read."
        else -> "Name matches your query. Not indexed yet."
    }

    /** One phrase against one name target: single tokens keep the lane's
     *  contains semantics; a quoted phrase must appear adjacently. */
    // @spec SEARCH-QRY-011
    private fun nameContains(target: String, phrase: List<String>): Boolean =
        if (phrase.size == 1) target.contains(phrase[0])
        else NormalizedMatcher.containsAdjacent(target, phrase)

    /** The document-name match targets of SEARCH-QRY-004: the extension-stripped
     *  normalized basename, plus the normalized title the document is shown with. */
    // @spec SEARCH-QRY-014
    private fun nameMatchTargets(row: SearchDocumentRow): List<String> =
        shownNames(row).map(TextNormalizer::normalize).filter { it.isNotEmpty() }

    // An automatic title can come from the file's title field, which no page needs to contain.
    private fun shownNames(row: SearchDocumentRow): List<String> =
        listOfNotNull(row.filename.substringBeforeLast('.'), row.customTitle ?: row.derivedTitle)

    /** The name-boost targets: those, and the same names with the punctuation that
     *  normalization deletes as spaces, so "lease" starts a word of "2024-lease.pdf". */
    // @spec SEARCH-RANK-006
    private fun nameBoostTargets(row: SearchDocumentRow): List<String> =
        nameMatchTargets(row) + shownNames(row).map { name ->
            TextNormalizer.normalize(
                name.map { if (TextNormalizer.isDeleted(it)) ' ' else it }.joinToString("")
            )
        }

    private companion object {
        /** Final result-list cap. */
        const val RESULT_LIMIT = 200

        /** Most matching pages ranked per keystroke: about 1 MB, and few enough rows
         *  for one cursor window (a second one runs the whole query again). Only a
         *  word on more pages than this loses any, the ones indexed longest ago. */
        const val MATCH_LIMIT = 10_000

        /** How many filename-match rows come before the notes and pages. */
        const val FILENAME_LEAD_LIMIT = 50

        /** Cap on note-match rows: notes are few, and a runaway match set must
         *  not crowd content rows out of the shared result cap. */
        const val NOTE_MATCH_LIMIT = 50

        /** Keeps note rows' synthetic negative keys clear of the filename
         *  rows' -docId keys. */
        const val NOTE_KEY_OFFSET = 1_000_000_000L

        /** How many pages with only some of the words are listed. */
        const val SOME_WORDS_LIMIT = 10

        val WHITESPACE = Regex("\\s+")
        val PDF_EXTENSION = Regex("""(?<=[^\s"]\s?)\.pdf(?!\S*\w)""", RegexOption.IGNORE_CASE)

        /** What stands around a typed word but is not part of it. */
        const val PUNCTUATION = ",.;:!?()[]\"'“”‘’"
    }

    // @spec SEARCH-UI-007
    private fun treeUriToFolderName(treeUri: String, uri: String): String {
        // An old library row can lack its folder; its own address still names one.
        if (treeUri.isBlank()) return if ("/tree/" in uri) "" else "From another app"
        return try {
            val parsed = Uri.parse(treeUri)
            val docId = runCatching { DocumentsContract.getTreeDocumentId(parsed) }.getOrNull()
            if (!docId.isNullOrBlank()) {
                // docId is typically "primary:DCIM/Camera" or "SD1234-5678:Downloads"
                val path = docId.substringAfter(':').ifEmpty { docId }
                val name = path.substringAfterLast('/')
                if (name.isNotBlank()) return name
            }
            // Fallback: extract last meaningful segment from the URI path segments
            parsed.pathSegments
                .lastOrNull { it.isNotBlank() }
                ?.substringAfterLast(':')
                ?.substringAfterLast('/')
                ?.ifBlank { null }
                ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    /** The library folders of the filter, and those inside them: a folder added on its own
     *  keeps its PDFs when the folder around it is added too. */
    // @spec SEARCH-FLT-002
    private suspend fun filteredTreeUris(filters: SearchFilters): List<String> =
        documentDao.distinctTreeUris().filter { treeUri ->
            val id = treeUriToFolderId(treeUri)
            filters.folderIds.any { it == id || isInside(id, it) }
        }

    private fun treeUriToFolderId(treeUri: String): String {
        if (treeUri.isBlank()) return ""
        return runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(treeUri)) }
            .getOrDefault(treeUri)
    }
}
