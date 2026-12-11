package com.lumen.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.lumen.app.data.db.entity.PageEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PageDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(page: PageEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(pages: List<PageEntity>): List<Long>

    @Query("SELECT * FROM pages WHERE docId = :docId ORDER BY pageNumber")
    suspend fun getByDocument(docId: Long): List<PageEntity>

    @Update
    suspend fun update(page: PageEntity)

    @Query("SELECT COUNT(*) FROM pages WHERE docId = :docId")
    suspend fun countPages(docId: Long): Int

    @Query("SELECT * FROM pages WHERE docId = :docId AND ocrState = 1 ORDER BY pageNumber")
    suspend fun pendingOcr(docId: Long): List<PageEntity>

    @Query("SELECT COUNT(*) FROM pages WHERE docId = :docId AND ocrState = 2")
    suspend fun failedOcrCount(docId: Long): Int

    /** Per document of a folder, the pages that recognition reads; documents without any, or
     *  whose text is not complete yet, are left out. */
    // @spec LIB-IDX-019
    @Query(
        "SELECT d.uri AS uri, COUNT(*) AS pages FROM pages p JOIN documents d ON d.id = p.docId " +
            "WHERE d.treeUri = :treeUri AND d.pageCount > 0 AND (p.isOcr = 1 OR p.ocrState = 1) GROUP BY d.id"
    )
    suspend fun scannedPages(treeUri: String): List<ScannedPages>

    @Query("UPDATE pages SET ocrState = :state WHERE id = :pageId")
    suspend fun setOcrState(pageId: Long, state: Int)

    @Query("UPDATE pages SET ocrState = 2 WHERE docId = :docId AND ocrState = 1")
    suspend fun failPendingOcr(docId: Long)

    @Query("SELECT COUNT(*) FROM pages WHERE docId = :docId AND isOcr = 1")
    suspend fun getOcrPageCount(docId: Long): Int

    @Query("""
        SELECT p.pageNumber AS pageNumber, p.wordBoxesJson AS wordBoxesJson
        FROM pages p
        JOIN documents d ON p.docId = d.id
        WHERE d.uri = :docUri AND p.isOcr = 1
          AND p.wordBoxesJson IS NOT NULL
          AND p.pageNumber IN (:pages)
    """)
    suspend fun ocrWordBoxes(docUri: String, pages: List<Int>): List<OcrPageBoxes>
}

data class ScannedPages(val uri: String, val pages: Int)

data class OcrPageBoxes(
    val pageNumber: Int,
    val wordBoxesJson: String?,
)
