package com.lumen.app.ui.search

import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_ENCRYPTED
import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_ERROR
import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_INDEXED
import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_INDEXING
import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_PENDING
import com.lumen.app.ui.library.libraryGridColumns
import org.junit.Assert.assertEquals
import org.junit.Test

class IndexStatusTest {

    // @spec SEARCH-STAT-002
    @Test
    fun lines_sayWhatIsReady_andWhatIsMissing() {
        val ready = STATUS_INDEXED
        assertEquals(listOf("No PDFs in your library yet"), indexStatusLines(emptyList(), isIndexing = false))
        assertEquals(listOf("Looking for your PDFs…"), indexStatusLines(emptyList(), isIndexing = true))
        assertEquals(
            listOf("Reading a PDF from another app…"),
            indexStatusLines(emptyList(), isIndexing = true, hasFolders = false),
        )
        assertEquals(listOf("Your PDF is ready"), indexStatusLines(listOf(ready), isIndexing = false))
        assertEquals(
            listOf("2 of 4 PDFs ready", "2 still being read"),
            indexStatusLines(listOf(ready, ready, STATUS_INDEXING, STATUS_PENDING), isIndexing = true),
        )
        assertEquals(
            listOf("1 of 3 PDFs ready", "1 still to be read", "1 file needs a password"),
            indexStatusLines(listOf(ready, STATUS_PENDING, STATUS_ENCRYPTED), isIndexing = false),
        )
        assertEquals(
            listOf("0 of 2 PDFs ready", "2 files need attention"),
            indexStatusLines(listOf(STATUS_ERROR, STATUS_ENCRYPTED), isIndexing = true),
        )
        assertEquals(
            listOf("1 of 2 PDFs ready", "1 still to be read", "Reading is paused"),
            indexStatusLines(listOf(ready, STATUS_PENDING), isIndexing = false, isPaused = true),
        )
    }

    // @spec LIB-GRID-002
    @Test
    fun gridColumns_followTheWidth() {
        assertEquals(listOf(2, 2, 2, 3, 5), listOf(320, 411, 539, 600, 915).map(::libraryGridColumns))
    }
}
