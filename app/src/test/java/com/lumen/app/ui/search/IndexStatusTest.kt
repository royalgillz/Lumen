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
import com.lumen.app.worker.finishedReadings
import com.lumen.app.worker.readingProgress
import com.lumen.app.worker.waitingBecause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
            listOf("1 of 3 PDFs ready", "1 still to be read", "Lumen goes on at its next check, or when you tap Index now."),
            indexStatusLines(listOf(ready, STATUS_PENDING, STATUS_ENCRYPTED), isIndexing = false),
        )
        assertEquals(
            listOf("0 of 2 PDFs ready", "Looking for new PDFs…"),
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

    // @spec SEARCH-STAT-009
    @Test
    fun lines_sayWhyReadingWaits() {
        fun reasons(
            isIndexing: Boolean = false, isPaused: Boolean = false, because: Int? = null,
            waitsForFolders: Boolean = false, vararg folders: String,
        ) =
            indexStatusLines(
                listOf(STATUS_INDEXED, STATUS_PENDING), isIndexing, isPaused = isPaused,
                waitingBecause = because, unreadableFolders = folders.toList(), waitsForFolders = waitsForFolders,
            ).drop(2)
        val quota = "Android limits how long apps may work in the background. Lumen goes on by itself."
        assertEquals(listOf(quota), reasons(because = WorkInfo.STOP_REASON_QUOTA))
        assertEquals(
            listOf("The reading was interrupted. Lumen goes on by itself."),
            reasons(because = WorkInfo.STOP_REASON_NOT_STOPPED),
        )
        assertEquals("another pass runs meanwhile", emptyList<String>(), reasons(isIndexing = true, because = WorkInfo.STOP_REASON_QUOTA))
        assertEquals(listOf("Reading is paused"), reasons(isPaused = true, because = WorkInfo.STOP_REASON_QUOTA))
        assertEquals(
            listOf("Lumen can't read “Card” now. Reinsert its SD card or add the folder again."),
            reasons(waitsForFolders = true, folders = arrayOf("Card")),
        )
        assertEquals(
            "the card is not what the PDFs of another folder wait for",
            listOf(
                "Lumen goes on at its next check, or when you tap Index now.",
                "Lumen can't read “Card” now. Reinsert its SD card or add the folder again.",
            ),
            reasons(folders = arrayOf("Card")),
        )
        assertEquals(
            listOf("No PDFs in your library yet", "Lumen can't read 2 folders now: A, B. Reinsert the SD card or add them again."),
            indexStatusLines(emptyList(), isIndexing = false, unreadableFolders = listOf("A", "B")),
        )
    }

    // @spec SEARCH-STAT-009
    @Test
    fun onlyWorkThatHadATry_waits() {
        fun work(state: WorkInfo.State, attempts: Int) =
            WorkInfo(UUID.randomUUID(), state, emptySet(), runAttemptCount = attempts, stopReason = WorkInfo.STOP_REASON_QUOTA)
        assertNull(listOf(work(WorkInfo.State.ENQUEUED, 0), work(WorkInfo.State.RUNNING, 2)).waitingBecause())
        assertNotNull(listOf(work(WorkInfo.State.SUCCEEDED, 1), work(WorkInfo.State.ENQUEUED, 1)).waitingBecause())
    }

    // @spec SEARCH-STAT-011
    @Test
    fun theLastLook_isToldInWords() {
        val minute = 60_000L
        fun ago(minutes: Long) = lastListedText(1_000, 1_000 + minutes * minute)?.removePrefix("Last looked for new PDFs ")
        assertEquals(
            listOf("just now", "1 minute ago", "59 minutes ago", "1 hour ago", "23 hours ago", "1 day ago", "9 days ago"),
            listOf(0L, 1, 59, 60, 24 * 60 - 1, 24 * 60, 9 * 24 * 60).map(::ago),
        )
        assertNull("never", lastListedText(0, minute))
        assertNull("the clock went back", lastListedText(2 * minute, minute))
    }

    // @spec SEARCH-STAT-001
    @Test
    fun theLantern_showsTheFirstLookThatApplies() {
        assertEquals(LanternLook.READING, lanternLook(true, true, true, true))
        assertEquals(LanternLook.PAUSED, lanternLook(false, true, true, true))
        assertEquals(LanternLook.NEEDS_YOU, lanternLook(false, false, true, true))
        assertEquals(LanternLook.FINISHED, lanternLook(false, false, false, true))
        assertEquals(LanternLook.IDLE, lanternLook(false, false, false, false))
    }

    // @spec SEARCH-STAT-001
    @Test
    fun onlyAReadingThatEndedByItself_isFinished() {
        val (a, b) = List(2) { UUID.randomUUID() }
        fun work(id: UUID, state: WorkInfo.State, attempts: Int = 0) = WorkInfo(id, state, emptySet(), runAttemptCount = attempts)
        fun finished(vararg emissions: List<WorkInfo>) = runBlocking { flowOf(*emissions).finishedReadings().toList() }.last()
        val done = WorkInfo.State.SUCCEEDED
        val running = WorkInfo.State.RUNNING
        assertEquals("finished before Lumen was opened", 0, finished(listOf(work(a, done))))
        assertEquals(1, finished(listOf(work(a, running), work(b, running)), listOf(work(a, done), work(b, running)), listOf(work(a, done), work(b, done))))
        assertEquals("told once", 1, finished(listOf(work(a, running)), listOf(work(a, done)), listOf(work(a, done))))
        assertEquals("stopped", 0, finished(listOf(work(a, running)), listOf(work(a, WorkInfo.State.CANCELLED))))
        assertEquals("one folder failed", 0, finished(listOf(work(a, running), work(b, running)), listOf(work(a, done), work(b, WorkInfo.State.FAILED))))
        assertEquals("waits", 0, finished(listOf(work(a, running)), listOf(work(a, WorkInfo.State.ENQUEUED, attempts = 1))))
        assertEquals("replaced and gone", 0, finished(listOf(work(a, running)), emptyList()))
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
