package com.lumen.app.domain.usecase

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
import com.lumen.app.WorkManagerRule
import com.lumen.app.data.db.LumenDatabase
import com.lumen.app.data.db.entity.BookmarkEntity
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.db.entity.DocumentTitleEntity
import com.lumen.app.data.db.entity.ExternalOpenEntity
import com.lumen.app.data.db.entity.PageEntity
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.repository.InMemoryPreferences
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.domain.usecase.SaveToLumenPdfsUseCase.Companion.FOLDER
import com.lumen.app.domain.usecase.SaveToLumenPdfsUseCase.Result
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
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
import java.io.File
import java.io.FileNotFoundException

/** "Save to Lumen-pdfs": the copy, and what moves to it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SaveToLumenPdfsUseCaseTest {

    @get:Rule
    val work = WorkManagerRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val saf = SafRepository(context, InMemoryPreferences())
    private lateinit var db: LumenDatabase
    private lateinit var library: LibraryRepository
    private lateinit var external: ExternalDocuments
    private lateinit var save: SaveToLumenPdfsUseCase

    private val mail = Uri.parse("content://mail/7")
    private val download = DocumentsContract.buildTreeDocumentUri(FOLDER.authority, "primary:Download")

    @Before
    fun open() {
        Phone.root = File(context.cacheDir, "phone").apply { deleteRecursively() }
        Phone.full = false
        Phone.file("Download/Lumen-pdfs").mkdirs()
        Robolectric.setupContentProvider(Phone::class.java, FOLDER.authority)
        db = Room.inMemoryDatabaseBuilder(context, LumenDatabase::class.java).allowMainThreadQueries().build()
        library = LibraryRepository(saf, db.documentDao())
        external = ExternalDocuments(context, db.documentDao(), db.externalOpenDao(), saf, work.workManager)
        save = SaveToLumenPdfsUseCase(context, saf, library, external, db.renameDao(), IndexLibraryUseCase(library, work.workManager, external))
        attachment("january")
    }

    @After
    fun close() = db.close()

    private fun attachment(text: String) = Robolectric.setupContentProvider(Mail::class.java, "mail").also { Mail.text = text; Mail.gone = false }

    private fun inFolder(name: String, tree: Uri = FOLDER) =
        DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Download/Lumen-pdfs/$name").toString()

    private fun files() = Phone.file("Download/Lumen-pdfs").listFiles()!!.associate { it.name to it.readText() }

    private suspend fun kept(size: Long, status: String = DocumentEntity.STATUS_INDEXED) = db.documentDao().upsert(
        DocumentEntity(
            uri = mail.toString(), filename = "bill.pdf", status = status, sizeBytes = size, pageCount = 1,
            ephemeralExpiresAt = Long.MAX_VALUE,
        )
    ).also {
        db.externalOpenDao().upsert(ExternalOpenEntity(mail.toString(), "bill.pdf", lastOpenedAt = 50, persisted = true))
    }

    private fun passes(tree: Uri = FOLDER) = work.workManager.getWorkInfosForUniqueWork("index_$tree").get().size

    // @spec LIB-SAVE-001
    @Test
    fun withoutTheFolder_itIsAskedFor_andNothingIsWritten() = runBlocking {
        assertEquals(Result.NeedsFolder, save(mail, "bill.pdf"))
        assertEquals(Result.WrongFolder, save(mail, "bill.pdf", picked = download))
        assertEquals(emptyMap<String, String>(), files())
        assertEquals(emptySet<Uri>(), library.folders.first().toSet())
    }

    // @spec LIB-SAVE-001, LIB-SAVE-002
    @Test
    fun theCopy_takesOverWhatLumenHasOfThePdf() = runBlocking {
        val id = kept(size = 7)
        db.pageDao().insert(PageEntity(docId = id, pageNumber = 0))
        db.bookmarkDao().insert(BookmarkEntity(docUri = mail.toString(), pageNumber = 3, createdAt = 1L))
        saf.saveLastPage(mail.toString(), 4)

        assertEquals(Result.Saved(inFolder("bill.pdf"), wasThere = false), save(mail, "bill.pdf", picked = FOLDER))

        assertEquals(mapOf("bill.pdf" to "january"), files())
        assertEquals("shown in Settings", setOf(FOLDER), library.folders.first().toSet())
        val row = db.documentDao().getByUri(inFolder("bill.pdf"))!!
        assertEquals("its text is not read twice", id, row.id)
        assertEquals(DocumentEntity.STATUS_INDEXED, row.status)
        assertEquals(FOLDER.toString(), row.treeUri)
        assertNull("no longer temporary", row.ephemeralExpiresAt)
        assertEquals(50L, row.lastOpenedAt)
        assertEquals(listOf(3), db.bookmarkDao().observeForDocument(row.uri).first().map { it.pageNumber })
        assertEquals(4, saf.getLastPage(row.uri))
        assertNull(db.documentDao().getByUri(mail.toString()))
        assertNull(db.externalOpenDao().getByUri(mail.toString()))
        assertEquals("the folder is read afterwards", 1, passes())

        // From now on nothing is asked.
        attachment("february")
        assertEquals(Result.Saved(inFolder("bill (1).pdf"), wasThere = false), save(mail, "bill.pdf"))
        assertEquals(mapOf("bill.pdf" to "january", "bill (1).pdf" to "february"), files())
    }

    // @spec LIB-SAVE-002
    @Test
    fun textOfAnotherFile_isNotKept() = runBlocking {
        kept(size = 99)
        save(mail, "bill.pdf", picked = FOLDER)
        assertEquals(DocumentEntity.STATUS_PENDING, db.documentDao().getByUri(inFolder("bill.pdf"))!!.status)
        assertNull(db.documentDao().getByUri(mail.toString()))
    }

    // @spec LIB-SAVE-003
    @Test
    fun theSameFile_isSavedOnce() = runBlocking {
        Phone.file("Download/Lumen-pdfs/other.pdf").writeText("decembe")
        Phone.file("Download/Lumen-pdfs/old name.pdf").writeText("january")
        kept(size = 7)

        val result = save(mail, "bill.pdf", picked = FOLDER)

        assertEquals(Result.Saved(inFolder("old name.pdf"), wasThere = true), result)
        assertEquals(setOf("other.pdf", "old name.pdf"), files().keys)
        assertEquals("old name.pdf", db.documentDao().getByUri(inFolder("old name.pdf"))!!.filename)
    }

    // Android keeps deleted files in their folder for 30 days.
    // @spec LIB-SAVE-003
    @Test
    fun aCopyInAndroidsTrash_isNotACopy() = runBlocking {
        Phone.file("Download/Lumen-pdfs/.trashed-1999999999-bill.pdf").writeText("january")
        assertEquals(Result.Saved(inFolder("bill.pdf"), wasThere = false), save(mail, "bill.pdf", picked = FOLDER))
        assertEquals("january", files()["bill.pdf"])
    }

    // @spec LIB-SAVE-002
    @Test
    fun whatADeletedFileOfThatNameLeft_doesNotGoToTheNewOne() = runBlocking {
        val copy = inFolder("bill.pdf")
        db.documentDao().upsert(DocumentEntity(uri = copy, filename = "bill.pdf", treeUri = FOLDER.toString()))
        db.documentTitleDao().upsert(DocumentTitleEntity(copy, "Last year"))
        db.bookmarkDao().insert(BookmarkEntity(docUri = copy, pageNumber = 9, createdAt = 1L))
        saf.saveLastPage(copy, 9)
        val id = kept(size = 7)

        save(mail, "bill.pdf", picked = FOLDER)

        assertEquals(id, db.documentDao().getByUri(copy)!!.id)
        assertNull(db.documentTitleDao().getTitle(copy))
        assertEquals(emptyList<BookmarkEntity>(), db.bookmarkDao().observeForDocument(copy).first())
        assertNull(saf.getLastPage(copy))
    }

    // @spec LIB-SAVE-002, LIB-IDX-018
    @Test
    fun aCopyThatIsOnlyListed_getsTheTextThatWasRead() = runBlocking {
        Phone.file("Download/Lumen-pdfs/bill.pdf").writeText("january")
        db.documentDao().addMissing(
            listOf(DocumentEntity(uri = inFolder("bill.pdf"), filename = "bill.pdf", treeUri = FOLDER.toString()))
        )
        val id = kept(size = 7)
        db.pageDao().insert(PageEntity(docId = id, pageNumber = 0))

        assertEquals(Result.Saved(inFolder("bill.pdf"), wasThere = true), save(mail, "bill.pdf", picked = FOLDER))

        val row = db.documentDao().getByUri(inFolder("bill.pdf"))!!
        assertEquals(id to DocumentEntity.STATUS_INDEXED, row.id to row.status)
    }

    // The reader can leave during a save, come back and tap again.
    // @spec LIB-SAVE-003
    @Test
    fun savingTwiceAtOnce_makesOneCopy() = runBlocking {
        library.addFolder(FOLDER)
        kept(size = 7)
        val results = List(2) { async { save(mail, "bill.pdf") } }.awaitAll()
        assertEquals(
            setOf(false, true).map { Result.Saved(inFolder("bill.pdf"), wasThere = it) }.toSet(), results.toSet(),
        )
        assertEquals(setOf("bill.pdf"), files().keys)

        Mail.gone = true
        assertEquals(Result.Saved(inFolder("bill.pdf"), wasThere = true), save(mail, "bill.pdf"))
    }

    // @spec LIB-SAVE-003
    @Test
    fun aCopyCutOffWithTheApp_isNoPdf_andGoesWithTheNextSave() = runBlocking {
        Phone.file("Download/Lumen-pdfs/bill.pdf.lumen-part").writeText("janu")
        save(mail, "bill.pdf", picked = FOLDER)
        assertEquals(mapOf("bill.pdf" to "january"), files())
    }

    // Shared storage ignores letter case, but Android compares the ids it gives out exactly.
    // @spec LIB-SAVE-005
    @Test
    fun aFolderSpelledInSmallLetters_isTheSameFolder() = runBlocking {
        Phone.file("Download/Lumen-pdfs").delete()
        Phone.file("Download/lumen-pdfs").mkdirs()
        val small = DocumentsContract.buildTreeDocumentUri(FOLDER.authority, "primary:Download/lumen-pdfs")
        fun copy(tree: Uri, name: String) =
            DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Download/lumen-pdfs/$name").toString()

        assertEquals(Result.Saved(copy(small, "bill.pdf"), wasThere = false), save(mail, "bill.pdf", picked = small))
        assertEquals(setOf(small), library.folders.first().toSet())
        attachment("february")
        assertEquals(Result.Saved(copy(small, "may.pdf"), wasThere = false), save(mail, "may.pdf"))

        // Inside a library folder it keeps the spelling the folder pass finds.
        library.removeFolder(small)
        library.addFolder(download)
        attachment("march")
        assertEquals(Result.Saved(copy(download, "june.pdf"), wasThere = false), save(mail, "june.pdf"))
    }

    // @spec LIB-SAVE-004
    @Test
    fun aFailedCopy_leavesNothing_andKeepsThePdf() = runBlocking {
        kept(size = 7)
        Phone.full = true
        assertEquals(Result.Failed, save(mail, "bill.pdf", picked = FOLDER))
        assertEquals(emptyMap<String, String>(), files())
        assertNotNull(db.documentDao().getByUri(mail.toString()))
        assertNotNull(db.externalOpenDao().getByUri(mail.toString()))
    }

    // @spec LIB-SAVE-001
    @Test
    fun aDeletedFolderThatCannotBeMadeAgain_isAskedFor() = runBlocking {
        save(mail, "bill.pdf", picked = FOLDER)
        Phone.file("Download/Lumen-pdfs").deleteRecursively()
        assertEquals(Result.NeedsFolder, save(mail, "bill.pdf"))
    }

    // @spec LIB-SAVE-001, LIB-DUP-001
    @Test
    fun insideALibraryFolder_noSecondFolderIsListed() = runBlocking {
        library.addFolder(download)
        Phone.file("Download/Lumen-pdfs").deleteRecursively()

        assertEquals(Result.Saved(inFolder("bill.pdf", download), wasThere = false), save(mail, "bill.pdf"))

        assertEquals(setOf(download), library.folders.first().toSet())
        assertEquals(download.toString(), db.documentDao().getByUri(inFolder("bill.pdf", download))!!.treeUri)
        assertEquals(1, passes(download))
    }

    // Folders added by older versions are read-only.
    // @spec LIB-SAVE-001
    @Test
    fun aReadOnlyFolder_isAskedForOnce() = runBlocking {
        library.addFolder(download)
        context.contentResolver.releasePersistableUriPermission(
            download, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        assertEquals(Result.NeedsFolder, save(mail, "bill.pdf"))
        assertTrue(save(mail, "bill.pdf", picked = FOLDER) is Result.Saved)
        assertEquals(setOf(download), library.folders.first().toSet())

        // Settings shows one folder, so removing it must end the other permission too.
        assertTrue(saf.hasWritePermission(FOLDER))
        library.removeFolder(download)
        assertFalse(saf.hasPersistedPermission(FOLDER))
    }

    /** The attachment another app offers. */
    class Mail : ContentProvider() {
        override fun onCreate() = true
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (gone) throw SecurityException("the permission has ended")
            val file = File.createTempFile("mail", ".pdf").apply { writeText(text) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

        companion object {
            var text = ""
            var gone = false
        }
    }

    /** Android's own files app, over a temporary folder. */
    class Phone : ContentProvider() {
        override fun onCreate() = true

        private fun of(uri: Uri): File {
            val id = DocumentsContract.getDocumentId(uri)
            if ("$id/".startsWith(DocumentsContract.getTreeDocumentId(uri) + "/")) return file(id.removePrefix("primary:"))
            throw SecurityException("outside the folder")
        }

        override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor {
            val columns = p ?: arrayOf(
                Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
            )
            val file = of(uri).takeIf { it.exists() } ?: throw FileNotFoundException()
            val files = if (uri.lastPathSegment == "children") file.listFiles()!!.toList() else listOf(file)
            return MatrixCursor(columns).apply {
                files.forEach { f ->
                    addRow(columns.map {
                        when (it) {
                            Document.COLUMN_DOCUMENT_ID -> "primary:" + f.relativeTo(root).invariantSeparatorsPath
                            Document.COLUMN_DISPLAY_NAME -> f.name
                            Document.COLUMN_SIZE -> f.length()
                            else -> f.lastModified()
                        }
                    }.toTypedArray())
                }
            }
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            @Suppress("DEPRECATION")
            val uri = extras!!.getParcelable<Uri>("uri")!!
            if (method == "android:deleteDocument") of(uri).delete()
            if (method != "android:createDocument" && method != "android:renameDocument") return Bundle()
            val name = extras.getString(Document.COLUMN_DISPLAY_NAME)!!
            val rename = method == "android:renameDocument"
            val dir = of(uri).let { if (rename) it.parentFile!! else it }
            var made = File(dir, name)
            var n = 1
            while (made.exists()) made = File(dir, name.replace(".pdf", " (${n++}).pdf"))
            when {
                rename -> of(uri).renameTo(made)
                extras.getString(Document.COLUMN_MIME_TYPE) == Document.MIME_TYPE_DIR -> made.mkdir()
                else -> made.createNewFile()
            }
            val id = "primary:" + made.relativeTo(root).invariantSeparatorsPath
            return Bundle().apply { putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(uri, id)) }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (full && mode != "r") throw FileNotFoundException("no space")
            return ParcelFileDescriptor.open(of(uri), ParcelFileDescriptor.parseMode(mode))
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

        companion object {
            lateinit var root: File
            var full = false
            fun file(path: String) = File(root, path)
        }
    }
}
