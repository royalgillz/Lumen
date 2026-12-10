package com.lumen.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lumen.app.data.db.entity.PageTextEntity

@Dao
interface PageTextDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(pageText: PageTextEntity)

    // Caller must sanitize :query first — bare `"` or `*` throws a SQLiteException.
    //
    // One light row per matching PAGE (all tokens somewhere on the page): every
    // match is fetched and ranked in Kotlin on each keystroke, so what a result
    // shows comes from searchDocuments and textsForPages. FTS4 walks its rows
    // backwards without sorting, so a match set past :limit loses its oldest pages.
    // @spec SEARCH-RANK-010
    @Query("""
        SELECT p.id AS pageId, p.docId, p.pageNumber, p.isOcr,
               matchinfo(page_text_fts, 'pcnalx') AS matchInfo
        FROM page_text_fts
        JOIN pages     AS p ON page_text_fts.rowid = p.id
        JOIN documents AS d ON p.docId = d.id
        WHERE page_text_fts MATCH :query
          AND d.status = 'indexed'
          AND (:filterByFolder = 0 OR d.treeUri IN (:treeUris))
          AND (:ocrOnly = 0 OR p.isOcr = 1)
          AND (:minIndexedAt = 0 OR d.indexedAt >= :minIndexedAt)
        ORDER BY page_text_fts.rowid DESC
        LIMIT :limit
    """)
    suspend fun searchPages(
        query: String,
        filterByFolder: Int,
        treeUris: List<String>,
        ocrOnly: Int,
        minIndexedAt: Long,
        limit: Int,
    ): List<PageSearchRow>

    // What a result row says about its document, and what the filename lane matches.
    // Whatever the status: a file that is locked, unreadable or still waiting can
    // be found by name. Token matching happens in Kotlin (SearchRepository):
    // SQLite's lower() is ASCII-only.
    // @spec SEARCH-QRY-004, SEARCH-QRY-013
    @Query("""
        SELECT d.id, d.uri, d.filename, d.treeUri, d.status, d.indexedAt,
               d.derivedTitle, dt.title AS customTitle
        FROM documents d
        LEFT JOIN document_titles dt ON dt.docUri = d.uri
        WHERE (:filterByFolder = 0 OR d.treeUri IN (:treeUris))
          AND (:minIndexedAt = 0 OR d.indexedAt >= :minIndexedAt)
    """)
    suspend fun searchDocuments(filterByFolder: Int, treeUris: List<String>, minIndexedAt: Long): List<SearchDocumentRow>

    // Page-0 text for title derivation (indexing recomputes; backfill fills NULLs).
    // Only its start: a title is in the first lines, and a row larger than the 2 MB
    // cursor window cannot be read at all.
    @Query("""
        SELECT substr(t.text, 1, 4000) FROM page_text t
        JOIN pages p ON t.pageId = p.id
        WHERE p.docId = :docId AND p.pageNumber = 0
        LIMIT 1
    """)
    suspend fun pageZeroText(docId: Long): String?

    @Query("SELECT text FROM page_text WHERE pageId = :pageId")
    suspend fun textForPage(pageId: Long): String?

    @Query("SELECT COUNT(*) FROM page_text t JOIN pages p ON t.pageId = p.id WHERE p.docId = :docId")
    suspend fun countForDocument(docId: Long): Int

    @Query("SELECT pageId FROM page_text WHERE pageId > :after ORDER BY pageId LIMIT :limit")
    suspend fun pageIdsAfter(after: Long, limit: Int): List<Long>

    // Bytes, because substr() of a text stops at a U+0000, which older versions could store.
    @Query("SELECT substr(CAST(text AS BLOB), :from, :count) FROM page_text WHERE pageId = :pageId")
    suspend fun textBytes(pageId: Long, from: Int, count: Int): ByteArray?

    @Query("UPDATE page_text SET textNorm = :textNorm WHERE pageId = :pageId")
    suspend fun setTextNorm(pageId: Long, textNorm: String)

    // Original text for the displayed rows only — snippets are built in Kotlin
    // from original text (the FTS column holds normalized text), and fetching
    // the whole candidate pool would move megabytes per keystroke.
    // Capped for the same cursor-window reason as pageZeroText.
    // @spec SEARCH-SNIP-003
    @Query("SELECT pageId, substr(text, 1, 500000) AS text FROM page_text WHERE pageId IN (:pageIds)")
    suspend fun textsForPages(pageIds: List<Long>): List<PageTextRow>

    @Query("""
        SELECT p.pageNumber
        FROM page_text_fts
        JOIN page_text AS t ON page_text_fts.rowid = t.pageId
        JOIN pages     AS p ON t.pageId = p.id
        JOIN documents AS d ON p.docId = d.id
        WHERE page_text_fts MATCH :query
          AND d.uri = :docUri
        ORDER BY p.pageNumber
    """)
    suspend fun searchPagesInDocument(query: String, docUri: String): List<Int>
}

class PageSearchRow(
    val pageId: Long,
    val docId: Long,
    val pageNumber: Int,
    val isOcr: Boolean,
    val matchInfo: ByteArray?,
)

data class SearchDocumentRow(
    val id: Long,
    val uri: String,
    val filename: String,
    val treeUri: String,
    val status: String,
    val indexedAt: Long?,
    val derivedTitle: String?,
    val customTitle: String?,
)

data class PageTextRow(
    val pageId: Long,
    val text: String,
)
