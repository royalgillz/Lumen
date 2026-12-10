package com.lumen.app.domain.usecase

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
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
    private val saf = SafRepository(context, InMemoryPreferences())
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
            IndexLibraryUseCase(LibraryRepository(saf, db.documentDao()), work.workManager),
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
        saf, db.pageDao(), db.documentDao(), db.documentTitleDao(), db.externalOpenDao(), db.bookmarkDao(),
        IndexExternalDocumentUseCase(work.workManager, db.documentDao()), keep, external, appScope,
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
