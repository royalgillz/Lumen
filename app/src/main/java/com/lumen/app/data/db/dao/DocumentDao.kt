package com.lumen.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.lumen.app.data.db.entity.DocumentEntity
import kotlinx.coroutines.flow.Flow

/**
 * Ephemeral visibility split (DB v14, LIB-EXT-003): documents with a non-null
 * `ephemeralExpiresAt` are externally-opened docs indexed under a rolling TTL.
 * They are SEARCH-visible (content and filename lanes keep them — that is the
 * point of indexing them) but LIBRARY-invisible: every list, count, folder
 * stat, recents feed, and scan-scoped query here filters them out so canonical
 * counts (LIB-CNT-001) and folder machinery never see a document that belongs
 * to no folder. The per-query classification lives in
 * docs/intent/library/library-design.md.
 */
@Dao
interface DocumentDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(doc: DocumentEntity): Long

    @Update
    suspend fun update(doc: DocumentEntity)

    /** Adds the documents Lumen has no row for yet. */
    // One transaction: `uri` is not unique, and two passes can overlap on a folder.
    // @spec LIB-IDX-018
    @Transaction
    suspend fun addMissing(docs: List<DocumentEntity>) =
        docs.forEach { if (getByUri(it.uri) == null) upsert(it) }

    // Library-facing: the Library/Documents lists never show ephemeral docs.
    // @spec LIB-EXT-003
    @Query("SELECT * FROM documents WHERE ephemeralExpiresAt IS NULL ORDER BY addedAt DESC")
    fun observeAll(): Flow<List<DocumentEntity>>

    // Identity lookups: id/URI-targeted, ephemeral-blind by design (the
    // ephemeral machinery itself needs them).
    @Query("SELECT * FROM documents WHERE id = :id")
    suspend fun getById(id: Long): DocumentEntity?

    @Query("SELECT * FROM documents WHERE uri = :uri LIMIT 1")
    suspend fun getByUri(uri: String): DocumentEntity?

    @Query("SELECT * FROM documents WHERE uri = :uri LIMIT 1")
    fun observeByUri(uri: String): Flow<DocumentEntity?>

    /** Only a row that is still being read: another pass may have finished it meanwhile. */
    // @spec LIB-IDX-026
    @Query("UPDATE documents SET status = 'pending' WHERE uri = :uri AND status = 'indexing'")
    suspend fun stopReading(uri: String)

    // @spec LIB-IDX-026
    @Query("UPDATE documents SET status = 'pending' WHERE treeUri = :treeUri AND status = 'indexing'")
    suspend fun stopReadingFolder(treeUri: String)

    @Query("UPDATE documents SET status = :status WHERE id = :id")
    suspend fun updateStatus(id: Long, status: String)

    @Query("UPDATE documents SET status = :status, pageCount = :pageCount, indexedAt = :indexedAt WHERE id = :id")
    suspend fun markIndexed(id: Long, status: String, pageCount: Int, indexedAt: Long)

    // --- Resumable indexing (DocumentIndexer) ---
    // @spec LIB-IDX-005, LIB-IDX-006

    @Query("UPDATE documents SET indexAttempts = :attempts WHERE id = :id")
    suspend fun setIndexAttempts(id: Long, attempts: Int)

    @Query("UPDATE documents SET indexAttempts = indexAttempts + 1 WHERE id = :id")
    suspend fun addIndexAttempt(id: Long)

    @Query("UPDATE documents SET indexAttempts = MAX(indexAttempts - 1, 0) WHERE id = :id")
    suspend fun removeIndexAttempt(id: Long)

    @Query("UPDATE documents SET indexAttempts = MIN(indexAttempts, :max) WHERE id = :id")
    suspend fun capIndexAttempts(id: Long, max: Int)

    // Everything the text stage learns, in one write: a non-zero pageCount is what
    // tells a later run that this stage is complete.
    @Query("UPDATE documents SET pageCount = :pageCount, derivedTitle = :title, author = :author WHERE id = :id")
    suspend fun finishText(id: Long, pageCount: Int, title: String, author: String?)

    @Query("UPDATE documents SET status = :status, indexAttempts = :attempts WHERE id = :id")
    suspend fun giveUp(id: Long, status: String, attempts: Int)

    @Query("SELECT * FROM documents WHERE treeUri = :treeUri AND ephemeralExpiresAt IS NULL")
    suspend fun getByTreeUri(treeUri: String): List<DocumentEntity>

    /**
     * The user asked for this document again. One that is indexed starts over; one
     * that failed keeps what it has and gets its unreadable pages and its attempts
     * back.
     */
    // @spec LIB-IDX-010
    @Transaction
    suspend fun requestReindex(id: Long) {
        deletePagesIfIndexed(id)
        retryFailedPages(id)
        markRequested(id)
    }

    @Query("DELETE FROM pages WHERE docId IN (SELECT id FROM documents WHERE id = :id AND status = 'indexed')")
    suspend fun deletePagesIfIndexed(id: Long)

    @Query("UPDATE pages SET ocrState = 1 WHERE docId = :id AND ocrState = 2")
    suspend fun retryFailedPages(id: Long)

    @Query(
        "UPDATE documents SET pageCount = CASE WHEN status = 'indexed' THEN 0 ELSE pageCount END, " +
            "indexAttempts = 0, status = 'pending' WHERE id = :id"
    )
    suspend fun markRequested(id: Long)

    @Query("DELETE FROM documents WHERE id = :id")
    suspend fun delete(id: Long)

    /**
     * Moves what the user attached to one copy of a file to the copy that stays. A page
     * bookmarked in both keeps both notes; a custom title already there stays. When the
     * folder [newTree] has no copy yet, the row itself becomes that copy.
     */
    // @spec LIB-DUP-003
    @Transaction
    suspend fun moveUserData(oldUri: String, newUri: String, newTree: String) {
        joinBookmarkNotes(oldUri, newUri)
        moveBookmarks(oldUri, newUri)
        moveTitle(oldUri, newUri)
        dropUnreadCopy(oldUri, newUri, newTree)
        keepLatestOpen(oldUri, newUri)
        moveRowIfMissing(oldUri, newUri, newTree)
    }

    @Query("""
        UPDATE bookmarks SET note = (
            SELECT CASE WHEN TRIM(COALESCE(bookmarks.note, '')) = '' THEN n.note
                        ELSE n.note || ' / ' || bookmarks.note END
            FROM bookmarks n WHERE n.docUri = :newUri AND n.pageNumber = bookmarks.pageNumber
        )
        WHERE docUri = :oldUri AND EXISTS (
            SELECT 1 FROM bookmarks n WHERE n.docUri = :newUri AND n.pageNumber = bookmarks.pageNumber
              AND TRIM(COALESCE(n.note, '')) != '' AND n.note != COALESCE(bookmarks.note, '')
        )
    """)
    suspend fun joinBookmarkNotes(oldUri: String, newUri: String)

    @Query("UPDATE OR REPLACE bookmarks SET docUri = :newUri WHERE docUri = :oldUri")
    suspend fun moveBookmarks(oldUri: String, newUri: String)

    @Query("UPDATE OR IGNORE document_titles SET docUri = :newUri WHERE docUri = :oldUri")
    suspend fun moveTitle(oldUri: String, newUri: String)

    @Query(
        "UPDATE documents SET lastOpenedAt = (SELECT MAX(d.lastOpenedAt) FROM documents d " +
            "WHERE d.uri IN (:oldUri, :newUri)) WHERE uri = :newUri"
    )
    suspend fun keepLatestOpen(oldUri: String, newUri: String)

    // A copy that is not finished yet must not stop one that is, nor one that is only listed
    // one with some text.
    // @spec LIB-DUP-003, LIB-IDX-018
    @Query(
        "DELETE FROM documents WHERE uri = :newUri AND treeUri = :newTree AND status = 'pending' " +
            "AND lastOpenedAt IS NULL AND EXISTS (SELECT 1 FROM documents o JOIN pages p ON p.docId = o.id " +
            "WHERE o.uri = :oldUri AND o.ephemeralExpiresAt IS NULL AND (o.status = 'indexed' " +
            "OR NOT EXISTS (SELECT 1 FROM pages WHERE docId = documents.id)))"
    )
    suspend fun dropUnreadCopy(oldUri: String, newUri: String, newTree: String)

    // Keeps the pages, the recognised text and the last-opened time.
    @Query(
        "UPDATE documents SET uri = :newUri, treeUri = :newTree WHERE uri = :oldUri " +
            "AND ephemeralExpiresAt IS NULL AND NOT EXISTS (SELECT 1 FROM documents WHERE uri = :newUri)"
    )
    suspend fun moveRowIfMissing(oldUri: String, newUri: String, newTree: String)

    /** Turns the row of a PDF from another app into the library row of its copy, unless the
     *  copy has been read already or the stored text is of a file of another size. */
    // @spec LIB-SAVE-002
    @Transaction
    suspend fun moveToLibrary(
        oldUri: String, newUri: String, tree: String, filename: String, lastModified: Long, size: Long, now: Long,
    ) {
        dropUnreadSavedCopy(oldUri, newUri, size)
        moveRowToLibrary(oldUri, newUri, tree, filename, lastModified, size, now)
    }

    // The folder pass lists every file before it reads the first.
    // @spec LIB-SAVE-002, LIB-IDX-018
    @Query(
        "DELETE FROM documents WHERE uri = :newUri AND status = 'pending' AND EXISTS (" +
            "SELECT 1 FROM documents o JOIN pages p ON p.docId = o.id WHERE o.uri = :oldUri " +
            "AND o.ephemeralExpiresAt IS NOT NULL AND o.sizeBytes = :size AND (o.status = 'indexed' " +
            "OR NOT EXISTS (SELECT 1 FROM pages WHERE docId = documents.id)))"
    )
    suspend fun dropUnreadSavedCopy(oldUri: String, newUri: String, size: Long)

    @Query(
        "UPDATE documents SET uri = :newUri, treeUri = :tree, filename = :filename, lastModified = :lastModified, " +
            "addedAt = :now, ephemeralExpiresAt = NULL, " +
            "status = CASE status WHEN 'indexing' THEN 'pending' ELSE status END " +
            "WHERE uri = :oldUri AND ephemeralExpiresAt IS NOT NULL AND sizeBytes = :size " +
            "AND NOT EXISTS (SELECT 1 FROM documents WHERE uri = :newUri)"
    )
    suspend fun moveRowToLibrary(
        oldUri: String, newUri: String, tree: String, filename: String, lastModified: Long, size: Long, now: Long,
    )

    /** Every document the user bookmarked or renamed, in the library or not. */
    @Query("SELECT docUri FROM bookmarks UNION SELECT docUri FROM document_titles")
    suspend fun userDataUris(): List<String>

    // Exact match on the owning tree — a bare prefix match over document URIs
    // also hits sibling folders whose id extends this one (Reports vs
    // Reports2). Schema-3-era rows carry treeUri = '' and are matched by URI
    // prefix instead, bounded at the '/document/' segment: every child URI is
    // "<treeUri>/document/<docId>", and a sibling's URI diverges before that
    // boundary, so the suffix can never match across folders.
    // Ephemeral docs belong to no folder tree (treeUri = '', document-form
    // URIs), so neither arm can match them in practice — the explicit
    // exclusion makes folder removal structurally unable to touch them.
    // @spec LIB-IDX-001, LIB-EXT-003
    @Query(
        "DELETE FROM documents WHERE ephemeralExpiresAt IS NULL AND (treeUri = :treeUri " +
            "OR (treeUri = '' AND instr(uri, :treeUri || '/document/') = 1))"
    )
    suspend fun deleteByTreeUri(treeUri: String)

    // Canonical library counts: ephemeral docs are never "a document in your
    // library", so they must not inflate the reconciled numbers.
    // @spec LIB-EXT-003
    @Query("SELECT COUNT(*) FROM documents WHERE status = 'indexed' AND ephemeralExpiresAt IS NULL")
    suspend fun countIndexed(): Int

    // Same predicate as countIndexed so the eval corpus stamp's two numbers
    // reconcile with each other and with every other indexed count.
    // @spec SEARCH-EVAL-008
    @Query("SELECT MAX(indexedAt) FROM documents WHERE status = 'indexed' AND ephemeralExpiresAt IS NULL")
    suspend fun maxIndexedAt(): Long?

    // @spec LIB-EXT-003
    @Query("SELECT COUNT(*) FROM documents WHERE status = 'indexed' AND ephemeralExpiresAt IS NULL")
    fun observeIndexedCount(): Flow<Int>

    // Most recently OPENED documents, for the Search home screen. Status-blind:
    // user recency reflects what the user did, not what indexed — an encrypted
    // document the user opened appears (tapping re-prompts for its password).
    // Library rows only: an ephemeral doc's recency lives in external_opens —
    // including it here would double-list the same document.
    // @spec LIB-EXT-003
    @Query(
        "SELECT * FROM documents WHERE lastOpenedAt IS NOT NULL AND ephemeralExpiresAt IS NULL " +
            "ORDER BY lastOpenedAt DESC LIMIT :limit"
    )
    fun observeRecentlyOpened(limit: Int = 8): Flow<List<DocumentEntity>>

    // Update-by-URI; returns the number of rows updated — 0 means no LIBRARY
    // row exists and the caller records the open in external_opens instead.
    // Ephemeral rows are excluded so an externally-opened doc keeps its recency
    // in external_opens even after the TTL indexer created a documents row —
    // a hit here would silently drop it from the recents feed.
    // @spec LIB-EXT-003
    @Query("UPDATE documents SET lastOpenedAt = :openedAt WHERE uri = :uri AND ephemeralExpiresAt IS NULL")
    suspend fun markOpened(uri: String, openedAt: Long): Int

    // Per-folder index-health numbers for the Library card: file, page, and
    // OCR-page counts grouped by tree URI. LEFT JOIN so zero-page documents count.
    // Ephemeral docs (treeUri = '') would otherwise surface as a ghost
    // empty-string folder row.
    // @spec LIB-EXT-003
    @Query("""
        SELECT d.treeUri AS treeUri,
               COUNT(DISTINCT d.id) AS files,
               COUNT(p.id) AS pages,
               COALESCE(SUM(CASE WHEN p.isOcr = 1 THEN 1 ELSE 0 END), 0) AS ocrPages
        FROM documents d
        LEFT JOIN pages p ON p.docId = d.id
        WHERE d.ephemeralExpiresAt IS NULL
        GROUP BY d.treeUri
    """)
    fun observeFolderStats(): Flow<List<FolderStatsRow>>

    @Query("UPDATE documents SET derivedTitle = :title WHERE id = :id")
    suspend fun updateDerivedTitle(id: Long, title: String)

    // The backfill's write — conditional so it can only fill a never-attempted
    // row: a metadata-derived title the indexer wrote after the backfill took
    // its work list must never be overwritten by a page-0 guess.
    // @spec LIB-TTL-013
    @Query("UPDATE documents SET derivedTitle = :title WHERE id = :id AND derivedTitle IS NULL")
    suspend fun updateDerivedTitleIfUnset(id: Long, title: String)

    // Never-attempted rows only — the one-time title backfill's work list.
    // Ephemeral docs stay included: their titles serve search-result rows, and
    // the backfill reads only stored text (no file access, so no grant risk).
    @Query("SELECT id, filename FROM documents WHERE derivedTitle IS NULL")
    suspend fun docsNeedingTitles(): List<DocTitleCandidate>

    // Library retry surface: a folder-scan retry pass must never adopt
    // ephemeral docs — their lifecycle belongs to the TTL indexer.
    // @spec LIB-EXT-003
    // Without those that need a password: they are as they should be.
    // @spec SEARCH-STAT-008
    @Query("SELECT uri FROM documents WHERE status = 'error' AND ephemeralExpiresAt IS NULL")
    fun observeFailedUris(): Flow<List<String>>

    @Query("SELECT * FROM documents WHERE (status = 'pending' OR status = 'error') AND ephemeralExpiresAt IS NULL")
    suspend fun getPendingOrError(): List<DocumentEntity>

    @Query("DELETE FROM documents")
    suspend fun deleteAll()

    // Token matching happens in Kotlin (SearchRepository): SQLite's lower() is
    // ASCII-only and instr() forces contiguous-phrase semantics, so the SQL only
    // narrows by status and folder filter.
    // Search-facing: ephemeral docs stay in the filename lane (that is the
    // point of indexing them); an active folder filter naturally excludes them
    // (treeUri = '' matches no chosen folder).
    // @spec LIB-EXT-003
    @Query("""
        SELECT d.id, d.uri, d.filename, d.treeUri, d.indexedAt,
               d.derivedTitle, dt.title AS customTitle
        FROM documents d
        LEFT JOIN document_titles dt ON dt.docUri = d.uri
        WHERE d.status = 'indexed'
          AND (:filterByFolder = 0 OR d.treeUri IN (:treeUris))
          AND (:minIndexedAt = 0 OR d.indexedAt >= :minIndexedAt)
    """)
    suspend fun indexedFilenameRows(filterByFolder: Int, treeUris: List<String>, minIndexedAt: Long): List<FilenameSearchRow>

    // Already ephemeral-safe: ephemeral docs carry treeUri = ''.
    @Query("SELECT DISTINCT treeUri FROM documents WHERE treeUri != ''")
    suspend fun distinctTreeUris(): List<String>

    // Scan scope for vanished-document cleanup (LibraryRepository) and the viewer's
    // library membership walk. Ephemeral docs belong to no tree; the explicit
    // exclusion makes the cleanup structurally unable to delete them.
    // @spec LIB-EXT-003
    @Query("SELECT id, uri FROM documents WHERE treeUri = :treeUri AND ephemeralExpiresAt IS NULL")
    suspend fun idUrisByTreeUri(treeUri: String): List<DocIdUri>

    // --- Ephemeral lifecycle (External Document Access) ---

    // Rolling TTL: the TTL indexer stamps this at index time and refreshes it
    // on every subsequent open of a still-accessible external doc. Conditional
    // on the row still being ephemeral, and returns the affected count: a
    // purge can reap the row between a caller's read and this write — the
    // caller falls through to a fresh pass on 0 — and a permanent library row
    // can never be demoted into the purge's reach.
    // @spec LIB-EXT-003, LIB-EXT-004
    @Query(
        """UPDATE documents SET ephemeralExpiresAt = MAX(ephemeralExpiresAt, :expiresAt)
           WHERE uri = :uri AND ephemeralExpiresAt IS NOT NULL"""
    )
    suspend fun setEphemeralExpiry(uri: String, expiresAt: Long): Int

    /** PDFs from other apps that have not been opened for 7 days. The second half finds
     *  lasting access without an index row: password-protected or failed documents. */
    // @spec LIB-EXT-004
    @Query("""
        SELECT uri FROM documents WHERE ephemeralExpiresAt IS NOT NULL AND ephemeralExpiresAt < :now
        UNION
        SELECT docUri FROM external_opens WHERE persisted = 1 AND lastOpenedAt < :openedBefore
          AND docUri NOT IN (SELECT uri FROM documents WHERE ephemeralExpiresAt IS NOT NULL)
    """)
    suspend fun expiredExternalUris(now: Long, openedBefore: Long): List<String>

    // Pages and their text go with the row; bookmarks and reading positions have no
    // foreign key and stay.
    // @spec LIB-EXT-004
    @Query("DELETE FROM documents WHERE uri = :uri AND ephemeralExpiresAt IS NOT NULL")
    suspend fun deleteEphemeral(uri: String)

    // @spec LIB-EXT-022
    @Query("SELECT * FROM documents WHERE ephemeralExpiresAt IS NOT NULL")
    suspend fun ephemeralDocuments(): List<DocumentEntity>

    // @spec VIEW-EXT-011
    @Query("SELECT uri FROM documents WHERE sizeBytes = :size AND uri != :exceptUri")
    suspend fun urisOfSize(size: Long, exceptUri: String): List<String>
}

data class FilenameSearchRow(
    val id: Long,
    val uri: String,
    val filename: String,
    val treeUri: String,
    val indexedAt: Long?,
    val derivedTitle: String?,
    val customTitle: String?,
)

data class DocIdUri(val id: Long, val uri: String)

data class DocTitleCandidate(
    val id: Long,
    val filename: String,
)

data class FolderStatsRow(
    val treeUri: String,
    val files: Int,
    val pages: Int,
    val ocrPages: Int,
)
