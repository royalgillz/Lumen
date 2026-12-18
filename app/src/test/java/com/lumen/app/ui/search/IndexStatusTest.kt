package com.lumen.app.ui.search

import androidx.work.WorkInfo
import androidx.work.workDataOf
import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_ENCRYPTED
import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_ERROR
import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_INDEXED
import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_INDEXING
import com.lumen.app.data.db.entity.DocumentEntity.Companion.STATUS_PENDING
import com.lumen.app.ui.library.libraryGridColumns
import com.lumen.app.worker.IndexWorker
import com.lumen.app.worker.readingProgress
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class IndexStatusTest {

    // @spec SEARCH-STAT-002
    @Test
    fun lines_sayWhatIsReady_andWhatIsMissing() {
        val ready = STATUS_INDEXED
        assertEquals(listOf("No PDFs in your library yet"), indexStatusLines(emptyList(), isIndexing = false))
        assertEquals(listOf("Looking for your PDFs…"), indexStatusLines(emptyList(), isIndexing = true))
        assertEquals(
            listOf("Reading a PDF from another app…"),
            indexStatusLines(emptyList(), isIndexing = true, readsFolders = false),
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
            listOf("0 of 2 PDFs ready", "Looking for new PDFs…", "2 files need attention"),
            indexStatusLines(listOf(STATUS_ERROR, STATUS_ENCRYPTED), isIndexing = true),
        )
        assertEquals(
            listOf("1 of 2 PDFs ready", "1 still to be read", "Reading is paused"),
            indexStatusLines(listOf(ready, STATUS_PENDING), isIndexing = false, isPaused = true),
        )
        assertEquals(listOf("Reading is paused"), indexStatusLines(emptyList(), isIndexing = false, isPaused = true))
        assertEquals(listOf("All 2 PDFs ready", "Looking for new PDFs…"), indexStatusLines(listOf(ready, ready), isIndexing = true))
        assertEquals(
            listOf("1 of 2 PDFs ready", "1 still to be read", "Reading a PDF from another app…"),
            indexStatusLines(listOf(ready, STATUS_PENDING), isIndexing = true, readsFolders = false),
        )
    }

    // @spec SEARCH-STAT-005
    @Test
    fun theCount_isTheOneBeingRead_overAllFolders() {
        fun pass(id: UUID, state: WorkInfo.State, finished: Int, total: Int) = WorkInfo(
            id, state, emptySet(),
            progress = workDataOf(IndexWorker.KEY_PROGRESS to finished, IndexWorker.KEY_TOTAL to total),
        )
        fun texts(vararg emissions: List<WorkInfo>) =
            runBlocking { flowOf(*emissions).readingProgress().toList() }.drop(1).map(::indexingText)
        val (big, small) = List(2) { UUID.randomUUID() }
        val running = WorkInfo.State.RUNNING
        val listing = WorkInfo(UUID.randomUUID(), running, emptySet())
        // The numbers of a finished pass are gone, as WorkManager does it.
        fun ended(id: UUID, state: WorkInfo.State) = WorkInfo(id, state, emptySet())
        // A PDF from another app is no folder: the finished folders leave the count.
        val external = WorkInfo(UUID.randomUUID(), running, setOf(IndexWorker.EXTERNAL_TAG))
        assertEquals("Indexing…", texts(listOf(pass(small, running, 1, 2), external), listOf(ended(small, WorkInfo.State.SUCCEEDED), external)).last())
        // A second pass of a folder does not count it twice.
        fun ofFolder(info: WorkInfo) = WorkInfo(info.id, info.state, setOf(IndexWorker.FOLDER_TAG + "a"), progress = info.progress)
        assertEquals("Indexing 14 of 52…", texts(
            listOf(ofFolder(pass(small, running, 11, 12)), pass(big, running, 3, 40)),
            listOf(ofFolder(ended(small, WorkInfo.State.SUCCEEDED)), pass(big, running, 3, 40)),
            listOf(ofFolder(ended(small, WorkInfo.State.SUCCEEDED)), ofFolder(pass(UUID.randomUUID(), running, 10, 12)), pass(big, running, 3, 40)),
        ).last())

        assertEquals(
            listOf("Indexing…", "Indexing 5 of 40…", "Indexing 2 of 2…"),
            texts(listOf(listing), listOf(listing, pass(big, running, 4, 40)), listOf(pass(small, running, 2, 2))),
        )
        assertEquals(
            "it goes on when the smaller folder is done, and starts anew with the next pass",
            listOf("Indexing 17 of 52…", "Indexing 18 of 52…", "Indexing…", "Indexing 1 of 40…"),
            texts(
                listOf(pass(big, running, 5, 40), pass(small, running, 11, 12)),
                listOf(pass(big, running, 5, 40), ended(small, WorkInfo.State.SUCCEEDED)),
                listOf(ended(big, WorkInfo.State.SUCCEEDED), ended(small, WorkInfo.State.SUCCEEDED)),
                listOf(pass(big, running, 0, 40), ended(small, WorkInfo.State.SUCCEEDED)),
            ),
        )
        assertEquals(
            "a stopped folder is not read any more",
            "Indexing 6 of 40…",
            texts(
                listOf(pass(big, running, 5, 40), pass(small, running, 1, 12)),
                listOf(pass(big, running, 5, 40), ended(small, WorkInfo.State.CANCELLED)),
            ).last(),
        )
        assertEquals(
            listOf("3 of 4 PDFs ready", "Indexing 2 of 4…"),
            indexStatusLines(List(3) { STATUS_INDEXED } + STATUS_INDEXING, isIndexing = true, progress = 1 to 4),
        )
    }

    // @spec LIB-GRID-002
    @Test
    fun gridColumns_followTheWidth() {
        assertEquals(listOf(2, 2, 2, 3, 5), listOf(320, 411, 539, 600, 915).map(::libraryGridColumns))
    }
}
