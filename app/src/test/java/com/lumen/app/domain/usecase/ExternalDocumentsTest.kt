package com.lumen.app.domain.usecase

import android.app.Application
import android.app.job.JobScheduler
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import com.lumen.app.WorkManagerRule
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.domain.model.SearchFilters
import com.lumen.app.data.db.entity.PageTextEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.db.dao.ExternalOpenDao
import com.lumen.app.data.db.entity.BookmarkEntity
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.DocumentTitleEntity
import com.lumen.app.data.db.entity.ExternalOpenEntity
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.pdf.PdfHighlighter
import com.lumen.app.data.repository.InMemoryPreferences
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.data.repository.SearchRepository
import com.lumen.app.ui.viewer.MSG_EXTERNAL_ACCESS_EXPIRED
import com.lumen.app.ui.viewer.PdfViewerViewModel
import com.lumen.app.worker.DocumentIndexer
import com.lumen.app.worker.IndexWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException

/** PDFs from other apps: keeping, recognising, handing over and forgetting them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExternalDocumentsTest {

    @get:Rule
    val work = WorkManagerRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    // Robolectric's Android grants every address; here only [grant] does.
    private val saf = SafRepository(
        object : ContextWrapper(context) {
            override fun checkUriPermission(uri: Uri?, pid: Int, uid: Int, modeFlags: Int) =
                PackageManager.PERMISSION_DENIED
        },
        InMemoryPreferences(),
    )
    private lateinit var db: LumenDatabase
    private lateinit var external: ExternalDocuments
    private lateinit var keep: KeepExternalAccessUseCase
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val mail = doc("mail")
    private val tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "vol:Docs")
    private val inLibrary = DocumentsContract.buildDocumentUriUsingTree(tree, "vol:Docs/a.pdf").toString()

    @Before
    fun open() {
        Robolectric.setupContentProvider(Files::class.java, AUTHORITY)
        db = Room.inMemoryDatabaseBuilder(context, LumenDatabase::class.java).allowMainThreadQueries().build()
        external = ExternalDocuments(context, db.documentDao(), db.externalOpenDao(), saf, work.workManager)
        keep = KeepExternalAccessUseCase(
            context, db, db.externalOpenDao(), db.documentDao(), saf,
            IndexExternalDocumentUseCase(work.workManager, db.documentDao()), external,
            IndexLibraryUseCase(LibraryRepository(saf, db.documentDao()), work.workManager, external),
        )
    }

    @After
    fun close() {
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
        Files.contents.clear()
        db.close()
    }

    private fun doc(id: String) = DocumentsContract.buildDocumentUri(AUTHORITY, id).toString()

    private suspend fun row(
        uri: String,
        expiresAt: Long? = null,
        treeUri: String = "",
        size: Long = 0,
        status: String = DocumentEntity.STATUS_INDEXED,
        attempts: Int = 0,
    ) = db.documentDao().upsert(
        DocumentEntity(
            uri = uri, filename = "a.pdf", treeUri = treeUri, status = status, sizeBytes = size,
            ephemeralExpiresAt = expiresAt, indexAttempts = attempts,
        )
    )

    private suspend fun opened(uri: String, at: Long, persisted: Boolean = true) =
        db.externalOpenDao().upsert(ExternalOpenEntity(uri, "a.pdf", lastOpenedAt = at, persisted = persisted))

    private fun grant(uri: String) = context.contentResolver.takePersistableUriPermission(
        Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION,
    )

    private fun hasGrant(uri: String) = saf.hasPersistedRead(Uri.parse(uri))

    private suspend fun bookmark(uri: String, page: Int, note: String? = null) =
        db.bookmarkDao().insert(BookmarkEntity(docUri = uri, pageNumber = page, note = note, createdAt = 1L))

    private suspend fun notes(uri: String) =
        db.bookmarkDao().observeForDocument(uri).first().associate { it.pageNumber to it.note }

    private fun viewer() = PdfViewerViewModel(
        context as Application, PdfHighlighter(context),
        SearchRepository(db.pageTextDao(), db.documentDao(), db.bookmarkDao(), Dispatchers.Default),
        saf, db.pageDao(), db.documentDao(), db.externalOpenDao(), db.bookmarkDao(),
        IndexExternalDocumentUseCase(work.workManager, db.documentDao()), keep, external,
        SaveToLumenPdfsUseCase(
            context, saf, LibraryRepository(saf, db.documentDao()), external, db.renameDao(),
            IndexLibraryUseCase(LibraryRepository(saf, db.documentDao()), work.workManager, external),
        ),
        IndexLibraryUseCase(LibraryRepository(saf, db.documentDao()), work.workManager, external),
        appScope,
    )

    private fun await(what: String, condition: suspend () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (runBlocking { condition() }) return
            assertTrue(what, System.currentTimeMillis() < end)
            Thread.sleep(5)
        }
    }

    // @spec LIB-EXT-017
    @Test
    fun sameContents_comparesEveryByte() {
        Files.contents += mapOf(
            "mail" to "same bytes", "copy" to "same bytes", "last" to "same byteZ", "prefix" to "same byte",
        )
        val a = Uri.parse(mail)
        assertEquals(true, external.sameContents(a, Uri.parse(doc("copy"))))
        assertEquals(false, external.sameContents(a, Uri.parse(doc("last"))))
        assertEquals(false, external.sameContents(a, Uri.parse(doc("prefix"))))
        assertEquals(false, external.sameContents(Uri.parse(doc("prefix")), a))
        assertNull(external.sameContents(a, Uri.parse(doc("gone"))))

        val slow = Uri.parse("content://slow/a")
        shadowOf(context.contentResolver).registerInputStreamSupplier(slow) {
            object : ByteArrayInputStream("same bytes".toByteArray()) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 3))
            }
        }
        assertEquals("a provider may return less than asked", true, external.sameContents(a, slow))
    }

    // @spec LIB-EXT-023
    @Test
    fun remove_forgetsRowsAndPermission_butNoUserData() = runBlocking {
        row(mail, expiresAt = Long.MAX_VALUE)
        opened(mail, at = 1)
        grant(mail)
        bookmark(mail, 3)

        external.remove(mail)

        assertNull(db.documentDao().getByUri(mail))
        assertNull(db.externalOpenDao().getByUri(mail))
        assertFalse(hasGrant(mail))
        assertEquals(setOf(3), notes(mail).keys)

        row(inLibrary, treeUri = tree.toString())
        external.remove(inLibrary)
        assertNotNull("a library document is not temporary", db.documentDao().getByUri(inLibrary))
    }

    // @spec LIB-EXT-004, LIB-EXT-015
    @Test
    fun forgetExpired_after7Days_unlessItIsBeingOpened() = runBlocking {
        val now = System.currentTimeMillis()
        val old = now - IndexWorker.EPHEMERAL_TTL_MS - 1
        val (expired, locked, fresh, opening) = listOf("expired", "locked", "fresh", "opening").map(::doc)
        row(expired, expiresAt = now - 1)
        row(fresh, expiresAt = now + 1)
        row(opening, expiresAt = now - 1)
        opened(locked, at = old)
        listOf(expired, locked, fresh).forEach(::grant)
        saf.takePersistableReadIfOffered(Uri.parse(opening), Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

        external.forgetExpired(now)

        assertEquals(setOf(fresh, opening), db.documentDao().ephemeralDocuments().map { it.uri }.toSet())
        assertNull(db.externalOpenDao().getByUri(locked))
        assertEquals(listOf(false, false, true, true), listOf(expired, locked, fresh, opening).map(::hasGrant))

        // Lumen can stay in memory for longer than that.
        external.forgetExpired(now + 2 * IndexWorker.EPHEMERAL_TTL_MS)
        assertFalse(hasGrant(opening))
    }

    // @spec LIB-EXT-003, LIB-EXT-004, SEARCH-SOME-001
    @Test
    fun theSearch_findsATemporaryPdf_untilItsSevenDaysEnd() = runBlocking {
        val now = System.currentTimeMillis()
        val day = 24 * 60 * 60 * 1000L
        suspend fun read(id: Long, text: String) =
            db.pageTextDao().insert(PageTextEntity(db.pageDao().insert(PageEntity(docId = id, pageNumber = 0)), text, text))
        read(row(mail, expiresAt = now + IndexWorker.EPHEMERAL_TTL_MS), "the walrus invoice")
        repeat(4) { read(row("$tree/document/$it", treeUri = "$tree"), "an otter") }
        opened(mail, at = now)
        grant(mail)
        val repository = SearchRepository(db.pageTextDao(), db.documentDao(), db.bookmarkDao(), Dispatchers.Default)
        suspend fun search(query: String): List<String> {
            val all = repository.search(query, FtsQuerySanitizer.sanitize(query)!!, SearchFilters())
            return (all.results + repository.searchSomeWords(query, SearchFilters(), all)).map { it.uri }
        }

        external.forgetExpired(now + 6 * day)
        for (query in listOf("walrus", "walrus invoice", "walrus passport")) assertEquals(query, listOf(mail), search(query))
        assertTrue(hasGrant(mail))

        external.forgetExpired(now + 7 * day + 1)
        for (query in listOf("walrus", "walrus invoice", "walrus passport")) assertEquals(query, emptyList<String>(), search(query))
        assertFalse(hasGrant(mail))
    }

    // @spec LIB-EXT-026, LIB-REC-007
    @Test
    fun keepRead_holdsALentPermission_untilThePdfIsForgotten() = runBlocking {
        val uri = Uri.parse(mail)
        repeat(2) { assertTrue(saf.keepRead(uri, 1_000)) }
        opened(mail, at = 1)
        grant(inLibrary)
        assertTrue(saf.keepRead(Uri.parse(inLibrary), 1_000))

        assertEquals("once, and only where nothing lasting is held", listOf(mail), saf.keptReadUris())
        val job = context.getSystemService(JobScheduler::class.java).allPendingJobs.single()
        assertEquals(1_000L, job.minLatencyMillis)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, job.clipGrantFlags)
        assertTrue("WorkManager numbers its jobs from 0", job.id < 0)

        external.remove(mail)
        assertEquals(emptyList<String>(), saf.keptReadUris())
    }

    // @spec LIB-EXT-026
    @Test
    fun keepRead_leavesRoomForOtherJobs() {
        repeat(50) { assertTrue(saf.keepRead(Uri.parse(doc("n$it")), 1_000)) }
        assertFalse(saf.keepRead(Uri.parse(mail), 1_000))
        assertTrue("one it has already", saf.keepRead(Uri.parse(doc("n0")), 1_000))
    }

    // @spec LIB-EXT-027
    @Test
    fun dropUnreachable_forgetsLostPermissions_andHidesMissingFiles() = runBlocking {
        val (ended, missing, fine) = listOf("ended", "missing", "fine").map(::doc)
        Files.contents["fine"] = "x"
        for (uri in listOf(ended, missing, fine)) {
            row(uri, expiresAt = Long.MAX_VALUE)
            opened(uri, at = 1)
            bookmark(uri, 3)
        }
        listOf(missing, fine).forEach(::grant)
        suspend fun listed() = db.externalOpenDao().observeRecent(ExternalOpenDao.ALL).first().map { it.docUri }

        external.dropUnreachable()

        assertEquals(listOf(fine), listed())
        assertEquals("nor in search", listOf(fine), db.documentDao().ephemeralDocuments().map { it.uri })
        assertNull(db.externalOpenDao().getByUri(ended))
        assertTrue(hasGrant(missing))
        assertEquals("bookmarks stay", setOf(3), notes(ended).keys)

        Files.contents["missing"] = "back again"
        external.dropUnreachable()
        assertEquals(setOf(missing, fine), listed().toSet())
        val again = work.workManager.getWorkInfosForUniqueWork("index_external_$missing").get()
        assertEquals("its text is read again", 1, again.size)
    }

    // @spec LIB-EXT-016
    @Test
    fun fileChanged_whenTheAddressHoldsAnotherPdf() = runBlocking {
        Files.contents["mail"] = "january"
        row(mail, expiresAt = Long.MAX_VALUE, size = 7)
        assertFalse(external.fileChanged(mail))

        Files.contents["mail"] = "february"
        assertTrue(external.fileChanged(mail))

        Files.contents.clear()
        assertFalse("cannot be read: keep the text", external.fileChanged(mail))
        assertFalse(external.fileChanged(doc("never indexed")))
    }

    // @spec LIB-EXT-003, LIB-EXT-022
    @Test
    fun handOver_movesWhatTheUserAttached() = runBlocking {
        row(mail, expiresAt = Long.MAX_VALUE)
        opened(mail, at = 50)
        row(inLibrary, treeUri = tree.toString())
        bookmark(mail, 1, "mine")
        bookmark(mail, 2)
        bookmark(inLibrary, 1, "there")
        db.documentTitleDao().upsert(DocumentTitleEntity(mail, "My title"))
        saf.saveLastPage(mail, 7)

        external.handOver(mail, inLibrary)

        assertEquals(mapOf(1 to "there / mine", 2 to null), notes(inLibrary))
        assertEquals("My title", db.documentTitleDao().getTitle(inLibrary))
        assertEquals(7, saf.getLastPage(inLibrary))
        assertEquals("stays in Recently opened", 50L, db.documentDao().getByUri(inLibrary)!!.lastOpenedAt)
        assertNull(db.documentDao().getByUri(mail))
        assertNull(db.externalOpenDao().getByUri(mail))
    }

    // Opened from the Files app before the folder listed it: Lumen could read it, so it was
    // never kept.
    // @spec LIB-EXT-028
    @Test
    fun handOverUserData_findsWhatWasAttachedBeforeTheFolderListedTheFile() = runBlocking {
        val before = doc("vol:Docs/a.pdf")
        bookmark(before, 1, "mine")
        saf.saveLastPage(before, 7)
        opened(before, at = 50, persisted = false)
        bookmark(doc("vol:Docs/b.pdf"), 2, "not in the folder")
        val open = viewer().apply { openDocument(before) }

        external.handOverUserData(tree.toString())
        assertEquals("the folder does not list it yet", mapOf(1 to "mine"), notes(before))

        row(inLibrary, treeUri = tree.toString(), status = DocumentEntity.STATUS_PENDING)
        external.handOverUserData(tree.toString())

        assertEquals(mapOf(1 to "mine"), notes(inLibrary))
        assertEquals(7, saf.getLastPage(inLibrary))
        assertEquals(50L, db.documentDao().getByUri(inLibrary)!!.lastOpenedAt)
        assertNull(db.externalOpenDao().getByUri(before))
        assertEquals(mapOf(2 to "not in the folder"), notes(doc("vol:Docs/b.pdf")))
        await("the viewer is sent to the library") { open.redirect.value != null }
    }

    // @spec LIB-EXT-028, VIEW-EXT-003
    @Test
    fun handOverUserData_takesTheLastOpeningAlone() = runBlocking {
        opened(doc("vol:Docs/a.pdf"), at = 9, persisted = false)
        row(inLibrary, treeUri = tree.toString())

        external.handOverUserData(tree.toString())

        assertEquals(9L, db.documentDao().getByUri(inLibrary)!!.lastOpenedAt)
    }

    // @spec LIB-EXT-028
    @Test
    fun handOverUserData_leavesAKeptPdfUntilItsTextIsRead() = runBlocking {
        val kept = doc("vol:Docs/a.pdf")
        row(kept, expiresAt = Long.MAX_VALUE)
        bookmark(kept, 1, "mine")
        Files.contents += mapOf("vol:Docs/a.pdf" to "not a real PDF")
        val open = viewer().apply { openDocument(kept) }
        await("the viewer is done") { open.documentState.value is PdfViewerViewModel.DocumentState.Failed }
        row(inLibrary, treeUri = tree.toString(), status = DocumentEntity.STATUS_PENDING)

        external.handOverUserData(tree.toString())

        assertNotNull(db.documentDao().getByUri(kept))
        assertEquals(mapOf(1 to "mine"), notes(kept))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("its bookmarks are not there yet", open.redirect.value)
    }

    // @spec LIB-EXT-028, VIEW-EXT-002
    @Test
    fun handOverUserData_leavesAnUnlockedPdfOpen() = runBlocking {
        val before = doc("vol:Docs/a.pdf")
        bookmark(before, 1, "mine")
        Files.contents += mapOf("vol:Docs/a.pdf" to "not a real PDF")
        val open = viewer().apply { openDocument(before, "password") }
        await("the viewer is done") { open.documentState.value is PdfViewerViewModel.DocumentState.Failed }
        row(inLibrary, treeUri = tree.toString(), status = DocumentEntity.STATUS_PENDING)

        external.handOverUserData(tree.toString())

        assertEquals(mapOf(1 to "mine"), notes(inLibrary))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("the password would be asked again", open.redirect.value)
    }

    // @spec LIB-EXT-022
    @Test
    fun handOver_toItself_changesNothing() = runBlocking {
        row(mail, expiresAt = Long.MAX_VALUE)
        bookmark(mail, 1, "mine")

        external.handOver(mail, mail)

        assertNotNull(db.documentDao().getByUri(mail))
        assertEquals(mapOf(1 to "mine"), notes(mail))
    }

    // @spec LIB-EXT-003
    @Test
    fun handOver_keepsThePageOfTheCopyReadLast() = runBlocking {
        row(inLibrary, treeUri = tree.toString())
        db.documentDao().markOpened(inLibrary, 100)
        opened(mail, at = 50)
        saf.saveLastPage(mail, 7)
        saf.saveLastPage(inLibrary, 2)

        external.handOver(mail, inLibrary)

        assertEquals(2, saf.getLastPage(inLibrary))
        assertEquals(100L, db.documentDao().getByUri(inLibrary)!!.lastOpenedAt)
    }

    // @spec VIEW-EXT-011
    @Test
    fun searchableCopyOf_goesByContents() = runBlocking {
        Files.contents += mapOf("mail" to "same bytes", "other" to "other byte", "vol:Docs/a.pdf" to "same bytes", "empty" to "")
        row(doc("other"), expiresAt = 1, size = 10)
        assertNull(external.searchableCopyOf(Uri.parse(mail)))

        row(inLibrary, treeUri = tree.toString(), size = 10)
        assertEquals(inLibrary, external.searchableCopyOf(Uri.parse(mail)))
        val id = db.documentDao().getByUri(inLibrary)!!.id
        for (status in listOf(DocumentEntity.STATUS_PENDING, DocumentEntity.STATUS_ENCRYPTED, DocumentEntity.STATUS_ERROR)) {
            db.documentDao().updateStatus(id, status)
            assertEquals("already in the library", inLibrary, external.searchableCopyOf(Uri.parse(mail)))
        }
        assertNull("size not known", external.searchableCopyOf(Uri.parse(doc("empty"))))
        assertNull(external.searchableCopyOf(Uri.parse(doc("gone"))))
    }

    // @spec LIB-EXT-022
    @Test
    fun handOverTo_recognisesAKeptPdfByItsContents() = runBlocking {
        Files.contents += mapOf("mail" to "same bytes", "other" to "other byte", "vol:Docs/a.pdf" to "same bytes")
        row(mail, expiresAt = Long.MAX_VALUE, size = 10)
        row(doc("other"), expiresAt = Long.MAX_VALUE, size = 10)
        val id = row(inLibrary, treeUri = tree.toString(), size = 10, status = DocumentEntity.STATUS_PENDING)

        external.handOverTo(tree.toString())
        assertNotNull("the folder cannot find it yet", db.documentDao().getByUri(mail))

        db.documentDao().updateStatus(id, DocumentEntity.STATUS_INDEXED)
        external.handOverTo(tree.toString())
        assertEquals(listOf(doc("other")), db.documentDao().ephemeralDocuments().map { it.uri })
    }

    // @spec LIB-EXT-022
    @Test
    fun handOverTo_givesAFailedPdfToAFailedCopy_butNeverAReadableOne() = runBlocking {
        Files.contents += mapOf("mail" to "same bytes", "vol:Docs/a.pdf" to "same bytes")
        val id = row(mail, expiresAt = Long.MAX_VALUE, size = 10)
        row(inLibrary, treeUri = tree.toString(), size = 10, status = DocumentEntity.STATUS_ERROR)
        bookmark(mail, 3)

        external.handOverTo(tree.toString())
        assertNotNull("its text can be searched", db.documentDao().getByUri(mail))

        db.documentDao().updateStatus(id, DocumentEntity.STATUS_ERROR)
        external.handOverTo(tree.toString())
        assertNull("listed once", db.documentDao().getByUri(mail))
        assertEquals(setOf(3), notes(inLibrary).keys)
    }

    // @spec LIB-EXT-025, VIEW-EXT-012
    @Test
    fun handOverTo_takesTheOpenViewerAlong() {
        Files.contents += mapOf("mail" to "same bytes", "vol:Docs/a.pdf" to "same bytes")
        val open = viewer().apply { openDocument(mail) }
        val other = viewer().apply { openDocument(doc("other")) }
        runBlocking {
            row(mail, expiresAt = Long.MAX_VALUE, size = 10)
            row(inLibrary, treeUri = tree.toString(), size = 10)
            external.handOverTo(tree.toString())
        }

        // The screen has not followed yet.
        open.toggleBookmark(4)
        open.noteCurrentPage(mail, 9)
        await("the bookmark goes to the copy") { notes(inLibrary).keys == setOf(4) }
        await("so does the page") { saf.getLastPage(inLibrary) == 9 }
        assertEquals(emptySet<Int>(), runBlocking { notes(mail) }.keys)

        await("the viewer is sent to the copy") { open.redirect.value != null }
        val redirect = open.redirect.value!!
        assertEquals(mail, redirect.docUri)
        assertEquals(KeepExternalAccessUseCase.Result.AlreadySearchable(inLibrary, sameDocument = true), redirect.result)
        assertNull("another document is open there", other.redirect.value)

        open.openDocument(doc("other"))
        assertNull(open.redirect.value)
    }

    // @spec LIB-EXT-025
    @Test
    fun openingAnOldAddressAgain_endsTheMove() = runBlocking {
        row(mail, expiresAt = Long.MAX_VALUE)
        external.handOver(mail, inLibrary)
        assertEquals(mapOf(mail to inLibrary), external.movedTo.value)

        viewer().openDocument(mail)

        assertEquals(emptyMap<String, String>(), external.movedTo.value)
    }

    // @spec LIB-EXT-019, VIEW-EXT-009
    @Test
    fun lostAccess_isExplainedOnEveryAttempt() {
        runBlocking {
            row(mail, expiresAt = Long.MAX_VALUE)
            opened(mail, at = 1)
        }
        val viewer = viewer()
        repeat(2) {
            viewer.openDocument(mail)
            await("fails") { viewer.documentState.value is PdfViewerViewModel.DocumentState.Failed }
            assertEquals(PdfViewerViewModel.DocumentState.Failed(MSG_EXTERNAL_ACCESS_EXPIRED), viewer.documentState.value)
            await("the dead rows go") {
                db.externalOpenDao().getByUri(mail) == null && db.documentDao().getByUri(mail) == null
            }
        }

        viewer.openDocument(inLibrary)
        await("fails") { viewer.documentState.value is PdfViewerViewModel.DocumentState.Failed }
        assertFalse(viewer.documentState.value == PdfViewerViewModel.DocumentState.Failed(MSG_EXTERNAL_ACCESS_EXPIRED))
    }

    // @spec LIB-EXT-004, VIEW-EXT-011
    @Test
    fun markOpened_underAnotherAddress_startsThe7DaysAgain() = runBlocking {
        row(mail, expiresAt = 1)
        opened(mail, at = 1)
        row(inLibrary, treeUri = tree.toString())

        external.markOpened(mail, now = 50)
        external.markOpened(inLibrary, now = 60)

        assertEquals(50 + IndexWorker.EPHEMERAL_TTL_MS, db.documentDao().getByUri(mail)!!.ephemeralExpiresAt)
        assertEquals(50L, db.externalOpenDao().getByUri(mail)!!.lastOpenedAt)
        val library = db.documentDao().getByUri(inLibrary)!!
        assertEquals(60L, library.lastOpenedAt)
        assertNull("stays a library document", library.ephemeralExpiresAt)
    }

    // @spec LIB-EXT-017
    @Test
    fun keep_sameAddress_keepsItInPlace() = runBlocking {
        opened(mail, at = 1, persisted = false)

        assertEquals(KeepExternalAccessUseCase.Result.Kept(mail), keep(mail, Uri.parse(mail)))

        assertTrue(db.externalOpenDao().getByUri(mail)!!.persisted)
        assertTrue(hasGrant(mail))
    }

    // @spec LIB-EXT-017
    @Test
    fun keep_sameContentsElsewhere_movesTheUsersDataThere() = runBlocking {
        Files.contents += mapOf("mail" to "same bytes", "saved" to "same bytes")
        opened(mail, at = 1)
        grant(mail)
        bookmark(mail, 1, "mine")
        saf.saveLastPage(mail, 7)
        val saved = doc("saved")

        assertEquals(KeepExternalAccessUseCase.Result.Rekeyed(saved), keep(mail, Uri.parse(saved)))

        assertEquals(listOf(saved), db.externalOpenDao().getAllUris())
        assertTrue(db.externalOpenDao().getByUri(saved)!!.persisted)
        assertEquals(mapOf(1 to "mine"), notes(saved))
        assertEquals(7, saf.getLastPage(saved))
        assertEquals(listOf(false, true), listOf(mail, saved).map(::hasGrant))
    }

    // @spec LIB-EXT-017
    @Test
    fun keep_otherContentsWithTheSameName_isAnotherDocument() = runBlocking {
        Files.contents += mapOf("mail" to "same bytes", "saved" to "other byte")
        opened(mail, at = 1, persisted = false)
        bookmark(mail, 1)

        val result = keep(mail, Uri.parse(doc("saved")), originalName = "saved")

        assertEquals(KeepExternalAccessUseCase.Result.DifferentDocument(doc("saved")), result)
        assertEquals(setOf(1), notes(mail).keys)
        assertTrue(db.externalOpenDao().getByUri(doc("saved"))!!.persisted)
    }

    // @spec LIB-EXT-017
    @Test
    fun keep_fileInALibraryFolder_opensTheLibrarysCopy() = runBlocking {
        Files.contents += mapOf("mail" to "same bytes", "vol:Docs/a.pdf" to "same bytes")
        saf.addFolder(tree)
        row(inLibrary, treeUri = tree.toString())
        row(mail, expiresAt = Long.MAX_VALUE)
        opened(mail, at = 1)
        bookmark(mail, 1)
        val picked = doc("vol:Docs/a.pdf")

        val result = keep(mail, Uri.parse(picked))

        assertEquals(KeepExternalAccessUseCase.Result.AlreadySearchable(inLibrary, sameDocument = true), result)
        assertFalse(hasGrant(picked))
        assertEquals(emptyList<String>(), db.externalOpenDao().getAllUris())
        assertNull(db.documentDao().getByUri(mail))
        assertEquals(setOf(1), notes(inLibrary).keys)
    }

    // @spec LIB-EXT-017
    @Test
    fun keep_fileNotYetInTheIndex_isReadAfterTheRunningPass() = runBlocking {
        saf.addFolder(tree)
        val name = "index_$tree"
        work.workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, IndexWorker.buildRequest(tree)).result.get()

        keep(mail, Uri.parse(doc("vol:Docs/a.pdf")))

        assertEquals(2, work.workManager.getWorkInfosForUniqueWork(name).get().size)
    }

    // @spec LIB-EXT-016
    @Test
    fun keep_givesAFailedDocumentItsAttemptsBack() = runBlocking {
        row(mail, expiresAt = 1, status = DocumentEntity.STATUS_ERROR, attempts = DocumentIndexer.MAX_ATTEMPTS)

        keep(mail, Uri.parse(mail))

        assertEquals(0, db.documentDao().getByUri(mail)!!.indexAttempts)
    }

    /** Documents by id, with [contents]; each one is named after its id. */
    class Files : ContentProvider() {
        override fun onCreate() = true

        override fun query(
            uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?,
        ): Cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
            addRow(arrayOf(DocumentsContract.getDocumentId(uri)))
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val text = contents[DocumentsContract.getDocumentId(uri)] ?: throw FileNotFoundException()
            val file = File.createTempFile("external", ".pdf").apply { writeText(text) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0

        companion object {
            val contents = mutableMapOf<String, String>()
        }
    }

    private companion object {
        const val AUTHORITY = "com.lumen.test.external"
    }
}
