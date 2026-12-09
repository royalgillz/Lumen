package com.lumen.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lumen.app.data.db.entity.DocumentTitleEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface DocumentTitleDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(title: DocumentTitleEntity)

    // Reset to automatic = the row disappears; resolution falls through to
    // derivedTitle / filename.
    @Query("DELETE FROM document_titles WHERE docUri = :docUri")
    suspend fun delete(docUri: String)

    // Consumed as a docUri → title map alongside bookmarkCounts.
    @Query("SELECT * FROM document_titles")
    fun observeAll(): Flow<List<DocumentTitleEntity>>

    /**
     * Emits after every write to a table that search results are built from. The
     * number means nothing and may repeat: a rename changes no count.
     */
    // @spec SEARCH-UI-016
    @Query(
        "SELECT (SELECT COUNT(*) FROM documents) + (SELECT COUNT(*) FROM document_titles) + " +
            "(SELECT COUNT(*) FROM bookmarks)"
    )
    fun observeSearchSources(): Flow<Int>

    /**
     * All that a search reads about documents, titles and notes, one line per row. Equal
     * after a write that changes no result, like the indexer's own bookkeeping.
     */
    // @spec SEARCH-UI-016
    @Query(
        "SELECT d.id || ' ' || d.uri || ' ' || d.status || ' ' || COALESCE(d.indexedAt, 0) || ' ' || " +
            "d.filename || ' ' || COALESCE(d.derivedTitle, '') || ' ' || COALESCE(t.title, '') " +
            "FROM documents d LEFT JOIN document_titles t ON t.docUri = d.uri " +
            "UNION ALL SELECT id || ' ' || docUri || ' ' || pageNumber || ' ' || note " +
            "FROM bookmarks WHERE note != ''"
    )
    suspend fun searchSources(): List<String>

    @Query("SELECT * FROM document_titles")
    suspend fun getAll(): List<DocumentTitleEntity>

    @Query("SELECT title FROM document_titles WHERE docUri = :docUri")
    suspend fun getTitle(docUri: String): String?
}
