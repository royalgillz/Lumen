package com.lumen.app.worker

import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.ProgressUpdater
import androidx.work.WorkInfo
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.google.common.util.concurrent.ListenableFuture
import com.lumen.app.R
import com.lumen.app.WorkManagerRule
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.ExternalOpenEntity
import com.lumen.app.data.fs.PdfScanner
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.ocr.OcrPage
import com.lumen.app.data.pdf.PdfTextExtractor
import com.lumen.app.data.repository.InMemoryPreferences
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.domain.usecase.AddFolderUseCase
import com.lumen.app.domain.usecase.ExternalDocuments
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

/** Whole passes over a fake folder with two files and one subfolder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IndexWorkerTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: LumenDatabase
    private lateinit var saf: SafRepository
    private lateinit var library: LibraryRepository
    private lateinit var external: ExternalDocuments

    @get:Rule
    val work = WorkManagerRule()

    private val folder = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "vol:Docs")
    private val inner = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "vol:Docs/Work")
    private val a = file(folder, "vol:Docs/a.pdf")
    private val b = file(folder, "vol:Docs/b.pdf")
    private val c = file(folder, "vol:Docs/Work/c.pdf")

    private val read = mutableListOf<String>()
    /** Files whose pages are images, with how many they have. */
    private val scans = mutableMapOf<String, Int>()
    /** An ordinary file with one empty page. */
    private var blankPage: String? = null
    private var onRead: suspend (String) -> Unit = {}

    @Before
    fun open() {
        Robolectric.setupContentProvider(FakeFolder::class.java, AUTHORITY)
        db = Room.inMemoryDatabaseBuilder(context, LumenDatabase::class.java).allowMainThreadQueries().build()
        saf = SafRepository(context, InMemoryPreferences())
        library = LibraryRepository(saf, db.documentDao())
        external = ExternalDocuments(context, db.documentDao(), db.externalOpenDao(), saf, work.workManager)
        runBlocking { library.addFolder(folder) }
    }

    @After
    fun close() {
        FakeFolder.unplugged = false
        FakeFolder.signedOut = false
        FakeFolder.emptied = false
        db.close()
    }

    // @spec LIB-IDX-016
    @Test
    fun reindexingOneDocument_readsOnlyThatOne() {
        run(IndexWorker.buildRequest(folder))
        assertEquals(setOf(a, b, c), read.toSet())

        read.clear()
        onRead = { assertEquals("searchable until its turn", DocumentEntity.STATUS_INDEXED, status(b)) }
        run(IndexWorker.buildRequest(folder, force = true, onlyDocUri = a))

        assertEquals(listOf(a), read)
        assertEquals(DocumentEntity.STATUS_INDEXED, status(a))
    }

    // A folder on the network that is signed out lists nothing, which is not "all deleted".
    // @spec LIB-IDX-022
    @Test
    fun aFolderThatCouldNotBeListedCompletely_losesNothing() {
        run(IndexWorker.buildRequest(folder))
        // @spec SEARCH-STAT-011
        assertTrue(runBlocking { saf.lastListedAt.first() } > 0)
        runBlocking { saf.setLastListedAt(5L) }
        FakeFolder.signedOut = true
        run(IndexWorker.buildRequest(folder))
        assertEquals(setOf(a, b, c), uris())
        assertEquals("not a complete look", 5L, runBlocking { saf.lastListedAt.first() })

        FakeFolder.signedOut = false
        FakeFolder.emptied = true
        run(IndexWorker.buildRequest(folder))
        assertEquals("a complete listing clears", emptySet<String>(), uris())
    }

    // After a failure Android lets a pass wait, for hours at worst.
    // @spec SEARCH-STAT-003
    @Test
    fun indexNow_replacesAPassThatWaits() {
        val index = IndexLibraryUseCase(library, work.workManager, external)
        fun pass() = work.workManager.getWorkInfosForUniqueWork("index_$folder").get().single().id
        runBlocking { index() }
        val waiting = pass()
        runBlocking { index() }
        assertEquals(waiting, pass())
        runBlocking { index(ExistingWorkPolicy.REPLACE) }
        assertNotEquals(waiting, pass())
    }

    // @spec SEARCH-STAT-003, LIB-IDX-010
    @Test
    fun indexNow_doesNotLoseAReindexThatWaits() {
        run(IndexWorker.buildRequest(folder))
        val name = "index_$folder"
        val redo = IndexWorker.buildRequest(folder, force = true, onlyDocUri = b)
        work.workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, redo).result.get()

        runBlocking { IndexLibraryUseCase(library, work.workManager, external)(ExistingWorkPolicy.REPLACE) }

        val now = work.workManager.getWorkInfosForUniqueWork(name).get().single()
        assertNotEquals(redo.id, now.id)
        read.clear()
        run(IndexWorker.sameRedo(folder, now.tags)!!)
        assertEquals(listOf(b), read)
        assertNull(IndexWorker.sameRedo(folder, IndexWorker.buildRequest(folder).tags))
    }

    // @spec LIB-IDX-026
    @Test
    fun paused_nothingIsRead_untilResumed() {
        val index = IndexLibraryUseCase(library, work.workManager, external)
        fun pass() = work.workManager.getWorkInfosForUniqueWork("index_$folder").get().last()
        run(IndexWorker.buildRequest(folder))
        read.clear()
        val redo = IndexWorker.buildRequest(folder, force = true, onlyDocUri = b)
        work.workManager.enqueueUniqueWork("index_$folder", ExistingWorkPolicy.KEEP, redo).result.get()

        // A second tap finds nothing left to keep.
        runBlocking { repeat(2) { index.pause() } }
        assertEquals(WorkInfo.State.CANCELLED, pass().state)
        run(IndexWorker.buildRequest(folder, force = true))
        assertEquals(emptyList<String>(), read)

        runBlocking { index.resume() }
        run(IndexWorker.sameRedo(folder, pass().tags)!!)
        assertEquals("the re-index that was under way goes on", listOf(b), read)

        val resumed = pass().id
        runBlocking { index.resume() }
        assertEquals("nothing to resume", resumed, pass().id)
    }

    // @spec LIB-IDX-026, LIB-EXT-003
    @Test
    fun aPdfFromAnotherApp_openedWhilePaused_isReadOnceReadingGoesOn() {
        val index = IndexLibraryUseCase(library, work.workManager, external)
        val lent = DocumentsContract.buildDocumentUri(AUTHORITY, "vol:Docs/lent.pdf")
        val now = System.currentTimeMillis()
        val request = IndexWorker.buildExternalRequest(lent, "lent.pdf", openedAt = now)
        runBlocking {
            db.externalOpenDao().upsert(ExternalOpenEntity("$lent", "lent.pdf", lastOpenedAt = now, persisted = true))
            index.pause()
        }
        run(request)
        assertEquals(emptyList<String>(), read)
        // Lumen has it, only not its text.
        // @spec LIB-EXT-029
        val listed = runBlocking { db.documentDao().getByUri("$lent")!! }
        assertEquals(DocumentEntity.STATUS_PENDING to now + IndexWorker.EPHEMERAL_TTL_MS, listed.status to listed.ephemeralExpiresAt)

        val shown = context.getSystemService(NotificationManager::class.java)
        shown.notify(PAUSED_NOTIFICATION_ID, readingNotification(context, "Reading is paused", "", ReadingButton.RESUME))
        // Any way out of the pause, here a folder that is added.
        runBlocking { AddFolderUseCase(library, work.workManager, index)(DocumentsContract.buildTreeDocumentUri(AUTHORITY, "vol:Other")) }
        assertEquals(0, shadowOf(shown).size())
        assertEquals(1, work.workManager.getWorkInfosForUniqueWork("index_external_$lent").get().size)
        run(request)
        assertEquals(listOf("$lent"), read)
        val row = runBlocking { db.documentDao().getByUri("$lent")!! }
        assertEquals(DocumentEntity.STATUS_INDEXED to true, row.status to (row.ephemeralExpiresAt!! >= now + IndexWorker.EPHEMERAL_TTL_MS))

        // Nothing is left to read, so nothing is started.
        work.workManager.cancelAllWork().result.get()
        runBlocking { index.pause(); index.resume() }
        assertTrue(work.workManager.getWorkInfosForUniqueWork("index_external_$lent").get().all { it.state.isFinished })
    }

    // @spec LIB-IDX-026, LIB-IDX-027
    @Test
    fun aFileWhoseReadingIsStopped_waits_andIsNoCrash() {
        onRead = { if (it == b) throw CancellationException() }
        runCatching { run(IndexWorker.buildRequest(folder)) }
        assertEquals(DocumentEntity.STATUS_PENDING, status(b))
        assertEquals(0, runBlocking { db.documentDao().getByUri(b)!!.indexAttempts })

        onRead = {}
        run(IndexWorker.buildRequest(folder))
        assertEquals(List(3) { DocumentEntity.STATUS_INDEXED }, listOf(a, b, c).map { status(it) })
    }

    // @spec LIB-IDX-010
    @Test
    fun askingTwiceForAReindex_doesNotStartItOver() = runBlocking {
        val index = IndexLibraryUseCase(library, work.workManager, external)
        fun waiting() = work.workManager.getWorkInfosForUniqueWork("index_$folder").get()
            .filterNot { it.state.isFinished }.map { IndexWorker.redoTag(it.tags) }
        val one = IndexWorker.buildRequest(folder, force = true, onlyDocUri = b)
        work.workManager.enqueueUniqueWork("index_$folder", ExistingWorkPolicy.KEEP, one).result.get()

        index.reindex(folder)
        val first = waiting().single()
        assertTrue("the whole folder, not only the one document", first!!.endsWith(" "))
        Thread.sleep(5)
        index.reindex(folder)
        assertEquals("files that are done stay done", listOf(first), waiting())
    }

    // @spec LIB-IDX-026
    @Test
    fun aFileLeftByADeadApp_waitsLikeTheOthers() {
        runBlocking {
            db.documentDao().upsert(
                DocumentEntity(
                    uri = a, filename = "a.pdf", treeUri = "$folder", status = DocumentEntity.STATUS_INDEXING,
                    lastModified = 1, sizeBytes = 1, indexAttempts = 1,
                )
            )
        }
        var seen: Pair<String, Int>? = null
        onRead = { if (it == b) seen = runBlocking { db.documentDao().getByUri(a)!! }.run { status to indexAttempts } }
        run(IndexWorker.buildRequest(folder))
        assertEquals(DocumentEntity.STATUS_PENDING to 1, seen)
        assertEquals(DocumentEntity.STATUS_INDEXED, status(a))
    }

    // @spec LIB-IDX-027
    @Test
    fun stop_endsAllReading_untilTheNextCheck() = runBlocking {
        val saf = SafRepository(context, InMemoryPreferences())
        val index = IndexLibraryUseCase(LibraryRepository(saf, db.documentDao()), work.workManager, external)
        listOf("index_$folder", "index_external_x").forEach {
            work.workManager.enqueueUniqueWork(it, ExistingWorkPolicy.KEEP, IndexWorker.buildRequest(folder)).result.get()
        }
        index.stop()
        val left = work.workManager.getWorkInfosByTag(IndexWorker.TAG).get()
        assertEquals(List(2) { WorkInfo.State.CANCELLED }, left.map { it.state })
        assertTrue(saf.lastAutoRescanAt.first() > 0)
        assertNull("a stop is no pause", saf.readingPaused.first())
    }

    // @spec LIB-IDX-025
    @Test
    fun theNotificationsButtons_areSymbolsWithANameToRead() {
        val shown = readingNotification(context, "Indexing PDFs", "1 / 2", ReadingButton.PAUSE, ReadingButton.STOP)
        assertEquals(listOf("Pause", "Stop"), shown.actions.map { it.title.toString() })
        assertEquals(
            listOf(R.drawable.ic_notification_pause, R.drawable.ic_notification_stop),
            shown.actions.map { it.getIcon().resId },
        )
        assertArrayEquals(intArrayOf(0, 1), shown.extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS))
        assertNull("with a session it would become a media player", shown.extras.get(Notification.EXTRA_MEDIA_SESSION))
    }

    // @spec NAV-024
    @Test
    fun aFolderThatCannotBeRead_isTriedAgainAtTheNextStart() {
        runBlocking { library.setLastAutoRescanAt(5L) }
        run(IndexWorker.buildRequest(DocumentsContract.buildTreeDocumentUri("com.lumen.test.gone", "sd:")))
        assertEquals(0L, runBlocking { saf.lastAutoRescanAt.first() })
    }

    // @spec LIB-IDX-018
    @Test
    fun everyFileIsListed_beforeTheFirstIsRead() {
        val seen = mutableListOf<List<String?>>()
        onRead = { seen += listOf(a, b, c).map { status(it) } }

        repeat(2) { run(IndexWorker.buildRequest(folder)) }

        val (done, now, waits) = listOf("indexed", "indexing", "pending")
        assertEquals(listOf(listOf(now, waits, waits), listOf(done, now, waits), listOf(done, done, now)), seen)
        assertEquals("one row each", 3, runBlocking { db.documentDao().observeAll().first().size })
    }

    // @spec LIB-IDX-019, LIB-IDX-016
    @Test
    fun textComesFirst_thenScans_shortestFirst() {
        scans += mapOf(a to 3, b to 1)
        run(IndexWorker.buildRequest(folder))
        assertEquals(listOf(a, b, c, "scan $b", "scan $a"), read)
        assertEquals(List(3) { DocumentEntity.STATUS_INDEXED }, listOf(a, b, c).map { status(it) })

        // Read again: a scan stays searchable while it waits.
        read.clear()
        onRead = { if (it == c) assertEquals(DocumentEntity.STATUS_INDEXED, status(a)) }
        run(IndexWorker.buildRequest(folder, force = true))
        assertEquals(listOf(c, b, "scan $b", a, "scan $a"), read)
        // A failed check in onRead leaves that file as an error.
        assertEquals(List(3) { DocumentEntity.STATUS_INDEXED }, listOf(a, b, c).map { status(it) })
    }

    // @spec LIB-IDX-019, LIB-IDX-016
    @Test
    fun readAgain_aPdfWithABlankPage_isOutOfSearchOnlyForItsOwnTurn() {
        blankPage = a
        run(IndexWorker.buildRequest(folder))
        assertEquals(listOf(a, b, c, "scan $a"), read)

        read.clear()
        onRead = { if (it != a) assertEquals(DocumentEntity.STATUS_INDEXED, status(a)) }
        run(IndexWorker.buildRequest(folder, force = true))
        assertEquals(listOf(a, "scan $a", b, c), read)
        // A failed check in onRead leaves that file as an error.
        assertEquals(List(3) { DocumentEntity.STATUS_INDEXED }, listOf(a, b, c).map { status(it) })
    }

    // @spec LIB-IDX-019
    @Test
    fun failedInTheTextPart_andRetriedMeanwhile_isNotReadAgainByThisPass() {
        onRead = { uri ->
            if (uri == a) error("cannot be read")
            if (uri == b) db.documentDao().requestReindex(db.documentDao().getByUri(a)!!.id)
        }
        run(IndexWorker.buildRequest(folder))
        assertEquals(listOf(a, b, c), read)
        assertEquals("left to the pass Retry has queued", DocumentEntity.STATUS_PENDING, status(a))
    }

    // @spec LIB-IDX-019
    @Test
    fun interruptedDuringAScan_onlyTheScansAreLeft() {
        scans += mapOf(a to 2)
        onRead = { if (read.last().startsWith("scan")) throw CancellationException("stopped") }
        assertThrows(CancellationException::class.java) { run(IndexWorker.buildRequest(folder)) }
        assertEquals(listOf("indexed", "indexed"), listOf(b, c).map { status(it) })

        read.clear()
        onRead = {}
        run(IndexWorker.buildRequest(folder))
        assertEquals(listOf("scan $a"), read)
        assertEquals(DocumentEntity.STATUS_INDEXED, status(a))
    }

    // @spec LIB-DUP-002, LIB-DUP-003
    @Test
    fun folderInsideTheLibraryFolder_isReadOnce_andComesBackWhenItIsRemoved() {
        runBlocking { library.addFolder(inner) }
        run(IndexWorker.buildRequest(folder))
        run(IndexWorker.buildRequest(inner))
        assertEquals(listOf(a, b, file(inner, "vol:Docs/Work/c.pdf")).sorted(), read.sorted())

        runBlocking { library.removeFolder(inner) }
        run(IndexWorker.buildRequest(folder))

        assertEquals(setOf(a, b, c), uris())
        assertEquals("its text moved along", 3, read.size)
    }

    // @spec LIB-IDX-007
    @Test
    fun indexedFileThatCannotBeOpened_keepsItsText() {
        run(IndexWorker.buildRequest(folder))
        read.clear()
        FakeFolder.unplugged = true

        run(IndexWorker.buildRequest(folder, force = true))

        assertEquals(emptyList<String>(), read)
        assertEquals(DocumentEntity.STATUS_INDEXED, status(a))
        assertEquals(1, runBlocking { db.pageTextDao().countForDocument(db.documentDao().getByUri(a)!!.id) })
    }

    // @spec LIB-IDX-015
    @Test
    fun removingTheFolderDuringAPass_leavesNoDocumentBehind() {
        onRead = { uri ->
            library.removeFolder(folder)
            // The write that was already under way when the folder went.
            db.documentDao().upsert(DocumentEntity(uri = uri, filename = "a.pdf", treeUri = folder.toString()))
            throw CancellationException("cancelled")
        }

        assertThrows(CancellationException::class.java) { run(IndexWorker.buildRequest(folder)) }

        assertEquals(emptySet<String>(), uris())
    }

    // @spec LIB-EXT-022
    @Test
    fun keptPdf_whoseFolderIsAdded_isLeftToTheFolder() {
        val kept = DocumentsContract.buildDocumentUri(AUTHORITY, "vol:Docs/a.pdf").toString()
        runBlocking {
            db.documentDao().upsert(
                DocumentEntity(
                    uri = kept, filename = "a.pdf", status = DocumentEntity.STATUS_INDEXED,
                    ephemeralExpiresAt = Long.MAX_VALUE,
                )
            )
        }
        onRead = { assertEquals("searchable until then", DocumentEntity.STATUS_INDEXED, status(kept)) }

        run(IndexWorker.buildRequest(folder))

        assertEquals(null, status(kept))
        assertEquals(DocumentEntity.STATUS_INDEXED, status(a))
    }

    private fun file(tree: Uri, id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()

    private fun status(uri: String) = runBlocking { db.documentDao().getByUri(uri)?.status }

    private fun uris() = runBlocking { db.documentDao().observeAll().first().map { it.uri }.toSet() }

    private fun run(request: OneTimeWorkRequest) = runBlocking {
        val indexer = DocumentIndexer(
            database = db,
            extractText = { uri, _, _, onPage ->
                read += uri.toString()
                onRead(uri.toString())
                val scanned = scans[uri.toString()] ?: 0
                repeat(scanned) { onPage(it, "") }
                if (uri.toString() == blankPage) onPage(1, "")
                if (scanned == 0) onPage(0, "Enough text of its own to be a page that needs no recognition at all.")
                PdfTextExtractor.Outcome.Done(null, null)
            },
            readPages = { uri, pages, onPage ->
                read += "scan $uri"
                onRead(uri.toString())
                val words = if (uri.toString() == blankPage) "" else "recognised words"
                pages.forEach { page -> onPage(page) { OcrPage(words, null) } }
                true
            },
            turn = Mutex(),
        )
        val direct = Executor { it.run() }
        val params = WorkerParameters(
            UUID.randomUUID(), request.workSpec.input, emptyList(), WorkerParameters.RuntimeExtras(), 0, 0,
            direct, EmptyCoroutineContext, WorkManagerTaskExecutor(direct),
            NoFactory,
            ProgressUpdater { _, _, _ -> Done }, ForegroundUpdater { _, _, _ -> Done },
        )
        IndexWorker(context, params, PdfScanner(context), indexer, db.documentDao(), db.pageDao(), library, external).doWork()
    }

    private object NoFactory : WorkerFactory() {
        override fun createWorker(
            appContext: Context, workerClassName: String, workerParameters: WorkerParameters,
        ): ListenableWorker? = null
    }

    private object Done : ListenableFuture<Void?> {
        override fun cancel(mayInterruptIfRunning: Boolean) = false
        override fun isCancelled() = false
        override fun isDone() = true
        override fun get(): Void? = null
        override fun get(timeout: Long, unit: TimeUnit): Void? = null
        override fun addListener(listener: Runnable, executor: Executor) = executor.execute(listener)
    }

    class FakeFolder : ContentProvider() {
        override fun onCreate() = true

        override fun query(
            uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?,
        ): Cursor {
            val cursor = MatrixCursor(
                arrayOf(
                    Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
                    Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE,
                )
            )
            if (signedOut) cursor.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "Signed out") }
            if (signedOut || emptied) return cursor
            when (DocumentsContract.getDocumentId(uri)) {
                "vol:Docs" -> {
                    cursor.addRow(arrayOf<Any>("vol:Docs/a.pdf", "a.pdf", "application/pdf", 1L, 1L))
                    cursor.addRow(arrayOf<Any>("vol:Docs/b.pdf", "b.pdf", "application/pdf", 1L, 1L))
                    cursor.addRow(arrayOf<Any>("vol:Docs/Work", "Work", Document.MIME_TYPE_DIR, 1L, 0L))
                }
                "vol:Docs/lent.pdf" ->
                    cursor.addRow(arrayOf<Any>("vol:Docs/lent.pdf", "lent.pdf", "application/pdf", 1L, 1L))
                "vol:Docs/Work" ->
                    cursor.addRow(arrayOf<Any>("vol:Docs/Work/c.pdf", "c.pdf", "application/pdf", 1L, 1L))
            }
            return cursor
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (unplugged) throw FileNotFoundException()
            return ParcelFileDescriptor.open(File.createTempFile("folder", ".pdf"), ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0

        companion object {
            var unplugged = false
            var signedOut = false
            var emptied = false
        }
    }

    private companion object {
        const val AUTHORITY = "com.lumen.test.folder"
    }
}
