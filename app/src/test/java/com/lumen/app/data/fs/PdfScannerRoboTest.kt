package com.lumen.app.data.fs

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.util.Timer
import kotlin.concurrent.schedule

/**
 * A null children cursor is a dead/unavailable provider, not an empty
 * directory: the scan must fail loudly (never return a partial listing) so
 * IndexWorker's vanished-document cleanup cannot mistake it for "all files
 * deleted" and wipe the folder's index.
 */
// @spec LIB-IDX-002
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PdfScannerRoboTest {

    private lateinit var scanner: PdfScanner
    private val treeUri: Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "root")

    @Before
    fun setUp() {
        FakeDocsProvider.responses.clear()
        Robolectric.setupContentProvider(FakeDocsProvider::class.java, AUTHORITY)
        scanner = PdfScanner(ApplicationProvider.getApplicationContext<Context>())
    }

    @Test
    fun nullRootCursor_throwsInsteadOfReturningEmpty() {
        // No response registered for "root" — the provider answers null.
        assertThrows(ScanFailedException::class.java) {
            scanner.scanTree(treeUri)
        }
    }

    @Test
    fun nullSubfolderCursor_failsWholeScan_neverPartialListing() {
        FakeDocsProvider.responses["root"] = {
            cursorOf(
                row("a.pdf", "a.pdf", "application/pdf", 123L, 10L),
                row("sub", "Sub", DocumentsContract.Document.MIME_TYPE_DIR, 0L, 0L),
            )
        }
        // No response for "sub": the subfolder query answers null mid-walk.
        assertThrows(ScanFailedException::class.java) {
            scanner.scanTree(treeUri)
        }
    }

    @Test
    fun successfulWalk_returnsPdfsIncludingSubfolders() {
        FakeDocsProvider.responses["root"] = {
            cursorOf(
                row("a.pdf", "a.pdf", "application/pdf", 123L, 10L),
                row("sub", "Sub", DocumentsContract.Document.MIME_TYPE_DIR, 0L, 0L),
            )
        }
        FakeDocsProvider.responses["sub"] = {
            cursorOf(row("b.pdf", "b.pdf", "application/pdf", 456L, 20L))
        }

        val found = scanner.scanTree(treeUri).files

        assertEquals(listOf("a.pdf", "b.pdf"), found.map { it.filename }.sorted())
    }

    // Android renames a deleted file where it is, and removes it 30 days later.
    // @spec LIB-IDX-021
    @Test
    fun deletedAndUnfinishedFiles_areLeftOut() {
        FakeDocsProvider.responses["root"] = {
            cursorOf(
                row("1", ".trashed-1999999999-a.pdf", "application/pdf", 123L, 10L),
                row("2", ".pending-1999999999-b.pdf", "application/pdf", 123L, 10L),
                row("3", "c.pdf", "application/pdf", 123L, 10L),
            )
        }
        assertEquals(listOf("c.pdf"), scanner.scanTree(treeUri).files.map { it.filename })
    }

    // @spec LIB-DUP-002
    @Test
    fun skippedFolders_areLeftOut_withEverythingInThem() {
        FakeDocsProvider.responses["root"] = {
            cursorOf(
                row("a.pdf", "a.pdf", "application/pdf", 123L, 10L),
                row("sub", "Sub", DocumentsContract.Document.MIME_TYPE_DIR, 0L, 0L),
            )
        }
        FakeDocsProvider.responses["sub"] = {
            cursorOf(row("b.pdf", "b.pdf", "application/pdf", 456L, 20L))
        }

        val found = scanner.scanTree(treeUri, skip = listOf(DocumentsContract.buildTreeDocumentUri(AUTHORITY, "sub"))).files

        assertEquals(listOf("a.pdf"), found.map { it.filename })
    }

    // The system storage provider answers null for a folder that is gone.
    // @spec LIB-IDX-014
    @Test
    fun folderDeletedFromInternalStorage_scansAsEmpty() {
        val tree = storageTree("primary:Reports")
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)

        assertEquals(PdfListing(emptyList(), complete = true), scanner.scanTree(tree))
        assertTrue("so a re-index may clear it", scanner.canScan(tree))

        val folder = File(Environment.getExternalStorageDirectory(), "Reports").apply { mkdirs() }
        assertThrows("the folder is there, the provider is not", ScanFailedException::class.java) {
            scanner.scanTree(tree)
        }
        folder.delete()
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_UNMOUNTED)
        assertThrows(ScanFailedException::class.java) { scanner.scanTree(tree) }
    }

    // @spec LIB-IDX-014
    @Test
    fun missingSdCard_isNeverADeletedFolder() {
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        assertThrows(ScanFailedException::class.java) {
            scanner.scanTree(storageTree("1A2B-3C4D:Reports"))
        }
        // @spec LIB-IDX-016
        assertFalse(scanner.canScan(storageTree("1A2B-3C4D:Reports")))
    }

    // Providers for files on the network answer with what they know and load the rest.
    // @spec LIB-IDX-022
    @Test
    fun aFolderThatIsStillLoading_isReadWhenItHasLoaded() {
        val notify = Uri.parse("content://$AUTHORITY/loading")
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        var asked = 0
        FakeDocsProvider.responses["root"] = {
            if (asked++ == 0) {
                Timer().schedule(300) { resolver.notifyChange(notify, null) }
                cursorOf().loading().apply { setNotificationUri(resolver, notify) }
            } else {
                cursorOf(row("a.pdf", "a.pdf", "application/pdf", 123L, 10L))
            }
        }
        val found = scanner.scanTree(treeUri)
        assertEquals(listOf("a.pdf"), found.files.map { it.filename })
        assertTrue(found.complete)
        assertEquals(2, asked)
    }

    // A phone or reader on USB sends a message for every few files.
    // @spec LIB-IDX-022
    @Test
    fun aFolderThatLoadsInManySteps_isWaitedFor() {
        val notify = Uri.parse("content://$AUTHORITY/loading")
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        val files = mutableListOf<Array<Any>>()
        FakeDocsProvider.responses["root"] = {
            files += row("${files.size}.pdf", "${files.size}.pdf", "application/pdf", 123L, 10L)
            val now = cursorOf(*files.toTypedArray())
            if (files.size < 12) {
                Timer().schedule(50) { resolver.notifyChange(notify, null) }
                now.loading().setNotificationUri(resolver, notify)
            }
            now
        }
        val found = scanner.scanTree(treeUri)
        assertEquals(12, found.files.size)
        assertTrue(found.complete)
    }

    // @spec LIB-IDX-022
    @Test
    fun aFolderThatNeverFinishesLoading_isIncomplete_andCostsItsWaitOnce() {
        var asked = 0
        FakeDocsProvider.responses["root"] = {
            cursorOf(
                row("a.pdf", "a.pdf", "application/pdf", 123L, 10L),
                row("sub", "Sub", DocumentsContract.Document.MIME_TYPE_DIR, 0L, 0L),
            ).loading()
        }
        FakeDocsProvider.responses["sub"] = {
            asked++
            cursorOf(row("b.pdf", "b.pdf", "application/pdf", 456L, 20L)).loading()
        }
        val found = scanner.scanTree(treeUri, loadingTimeoutMs = 50)
        assertEquals(listOf("a.pdf", "b.pdf"), found.files.map { it.filename })
        assertFalse(found.complete)
        assertEquals("no wait in the second folder", 1, asked)
    }

    // @spec LIB-IDX-022
    @Test
    fun aFolderThatReportsAnError_isIncomplete() {
        FakeDocsProvider.responses["root"] = {
            cursorOf().apply { extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "Signed out") } }
        }
        assertEquals(PdfListing(emptyList(), complete = false), scanner.scanTree(treeUri))
    }

    // -- fixture plumbing ---------------------------------------------------

    private fun storageTree(id: String): Uri {
        Robolectric.setupContentProvider(FakeDocsProvider::class.java, ExternalAccessOffers.EXTERNAL_STORAGE_AUTHORITY)
        return DocumentsContract.buildTreeDocumentUri(ExternalAccessOffers.EXTERNAL_STORAGE_AUTHORITY, id)
    }

    private fun row(docId: String, name: String, mime: String, modified: Long, size: Long) =
        arrayOf<Any>(docId, name, mime, modified, size)

    private fun MatrixCursor.loading() =
        apply { extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) } }

    private fun cursorOf(vararg rows: Array<Any>): MatrixCursor {
        val cursor = MatrixCursor(
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE,
            )
        )
        rows.forEach { cursor.addRow(it) }
        return cursor
    }

    /** Answers children queries from [responses] keyed by parent document id;
     *  an unregistered id answers null, like a dead provider. */
    class FakeDocsProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<String>?,
            selection: String?,
            selectionArgs: Array<String>?,
            sortOrder: String?,
        ): Cursor? {
            // .../tree/<treeId>/document/<docId>/children
            val segments = uri.pathSegments
            val docId = segments[segments.indexOf("document") + 1]
            return responses[docId]?.invoke()
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<String>?,
        ): Int = 0

        companion object {
            val responses = mutableMapOf<String, () -> Cursor?>()
        }
    }

    private companion object {
        const val AUTHORITY = "com.lumen.test.docs"
    }
}
