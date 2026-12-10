package com.lumen.app.data.repository

import androidx.room.withTransaction
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.text.TextNormalizer
import kotlinx.coroutines.flow.first
import java.io.ByteArrayOutputStream
import javax.inject.Inject

/** Brings the stored search text of older versions to the current form, from the page
 *  text already in the database. Runs once; a kill repeats at most one batch. */
// @spec SEARCH-IDX-003, SEARCH-IDX-004, SEARCH-IDX-005, SEARCH-IDX-006
class SearchTextUpgrade @Inject constructor(
    private val database: LumenDatabase,
    private val safRepository: SafRepository,
) {
    private val pageTextDao = database.pageTextDao()

    suspend fun run() {
        var done = safRepository.searchTextUpgradedTo.first()
        while (done != Long.MAX_VALUE) {
            val ids = pageTextDao.pageIdsAfter(done, BATCH)
            // Read and write in one transaction: the indexer may replace a page's text.
            database.withTransaction { ids.forEach { upgrade(it) } }
            done = ids.lastOrNull() ?: Long.MAX_VALUE
            safRepository.setSearchTextUpgradedTo(done)
        }
    }

    private suspend fun upgrade(pageId: Long) {
        try {
            val text = wholeText(pageId) ?: return
            pageTextDao.setTextNorm(pageId, TextNormalizer.indexText(text))
        } catch (_: OutOfMemoryError) {
            // A giant page keeps its old form; the rest of the library must go on.
        }
    }

    /** In parts, because a row larger than the 2 MB cursor window cannot be read at once. */
    private suspend fun wholeText(pageId: Long): String? {
        val bytes = ByteArrayOutputStream()
        do {
            val part = pageTextDao.textBytes(pageId, bytes.size() + 1, PART_BYTES) ?: return null
            bytes.write(part, 0, part.size)
        } while (part.size == PART_BYTES)
        return bytes.toString("UTF-8")
    }

    private companion object {
        const val BATCH = 25
        const val PART_BYTES = 1_000_000
    }
}
