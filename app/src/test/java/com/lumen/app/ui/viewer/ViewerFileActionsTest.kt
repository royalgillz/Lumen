package com.lumen.app.ui.viewer

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import com.lumen.app.data.fs.savePdfCopy

/** Save a copy, print streaming and external links. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ViewerFileActionsTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val resolver = app.contentResolver
    private val src: Uri = Uri.parse("content://$AUTHORITY/tree/t/document/source")
    private val dest: Uri = Uri.parse("content://$AUTHORITY/document/copy")

    @Before
    fun setUp() {
        FakeDocsProvider.deleted.clear()
        FakeDocsProvider.destSize = 0
        FakeDocsProvider.destFile = null
        Robolectric.setupContentProvider(FakeDocsProvider::class.java, AUTHORITY)
    }

    /** A source that breaks after some bytes. */
    private fun breakingSource() = object : InputStream() {
        private var reads = 0
        override fun read(): Int = throw IOException("gone")
        override fun read(b: ByteArray): Int = if (reads++ < 2) b.size else throw IOException("gone")
    }

    // @spec VIEW-COPY-001
    @Test
    fun aCompleteCopy_isKept() {
        val out = ByteArrayOutputStream()
        shadowOf(resolver).registerInputStream(src, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        shadowOf(resolver).registerOutputStream(dest, out)
        assertTrue(savePdfCopy(resolver, src, dest))
        assertArrayEquals(byteArrayOf(1, 2, 3), out.toByteArray())
        assertEquals(emptyList<Uri>(), FakeDocsProvider.deleted)
    }

    // @spec VIEW-COPY-001
    @Test
    fun aCopyOverALongerFile_leavesNothingOfIt() {
        val file = File.createTempFile("copy", ".pdf").apply { writeBytes(ByteArray(10) { 9 }) }
        FakeDocsProvider.destFile = file
        FakeDocsProvider.destSize = 10
        shadowOf(resolver).registerInputStream(src, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        assertTrue(savePdfCopy(resolver, src, dest))
        assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
        file.delete()
    }

    // @spec VIEW-COPY-001
    @Test
    fun aSourceThatFailsOnItsFirstRead_leavesAnExistingFileAlone() {
        shadowOf(resolver).registerInputStream(src, object : InputStream() {
            override fun read(): Int = throw IOException("gone")
            override fun read(b: ByteArray): Int = throw IOException("gone")
        })
        shadowOf(resolver).registerOutputStream(dest, ByteArrayOutputStream())
        FakeDocsProvider.destSize = 10
        assertFalse(savePdfCopy(resolver, src, dest))
        assertEquals(emptyList<Uri>(), FakeDocsProvider.deleted)
    }

    // @spec VIEW-COPY-001
    @Test
    fun aCopyThatBreaksHalfway_isDeleted() {
        shadowOf(resolver).registerInputStream(src, breakingSource())
        shadowOf(resolver).registerOutputStream(dest, ByteArrayOutputStream())
        assertFalse(savePdfCopy(resolver, src, dest))
        assertEquals(listOf(dest), FakeDocsProvider.deleted)
    }

    // The source cannot be opened: the picker's new empty file goes, a file the
    // reader already had stays.
    // @spec VIEW-COPY-001
    @Test
    fun beforeAnythingIsWritten_onlyAnEmptyFileIsDeleted() {
        assertFalse(savePdfCopy(resolver, src, dest))
        assertEquals(listOf(dest), FakeDocsProvider.deleted)

        FakeDocsProvider.deleted.clear()
        FakeDocsProvider.destSize = 10
        assertFalse(savePdfCopy(resolver, src, dest))
        assertEquals(emptyList<Uri>(), FakeDocsProvider.deleted)
    }

    // @spec VIEW-COPY-001
    @Test
    fun thePdfItself_isNeverOverwritten() {
        val out = ByteArrayOutputStream()
        val same = Uri.parse("content://$AUTHORITY/document/source")
        shadowOf(resolver).registerInputStream(src, ByteArrayInputStream(byteArrayOf(1)))
        shadowOf(resolver).registerOutputStream(same, out)
        assertFalse(savePdfCopy(resolver, src, same))
        assertEquals(0, out.size())
        assertEquals(emptyList<Uri>(), FakeDocsProvider.deleted)
    }

    // @spec VIEW-PRINT-001
    @Test
    fun printStream_stopsOnceCancelled() = runBlocking {
        var reads = 0
        val job = launch(Dispatchers.Default) {
            val self = coroutineContext.job
            val endless = object : InputStream() {
                override fun read(): Int = 0
                override fun read(b: ByteArray): Int {
                    if (++reads == 3) self.cancel()
                    return b.size
                }
            }
            copyWhileActive(endless, ByteArrayOutputStream())
        }
        withTimeout(10_000) { job.join() }
        assertEquals(3, reads)
    }

    // @spec VIEW-PRINT-001
    @Test
    fun printStream_copiesEveryByte() = runBlocking {
        val bytes = ByteArray(150_000) { it.toByte() }
        val out = ByteArrayOutputStream()
        copyWhileActive(ByteArrayInputStream(bytes), out)
        assertArrayEquals(bytes, out.toByteArray())
    }

    // @spec VIEW-LINK-001
    @Test
    fun externalLink_keepsItsOwnScheme() {
        for (link in listOf("ftp://host/file", "https://host/page", "mailto:a@b.c")) {
            handleExternalLink(app, link) { throw AssertionError("no app for $link") }
            assertEquals(link, shadowOf(app).nextStartedActivity.dataString)
        }
    }

    // Android matches schemes case-sensitively, so no browser takes "HTTP://".
    // @spec VIEW-LINK-001
    @Test
    fun externalLink_lowercasesItsScheme() {
        handleExternalLink(app, "HTTP://host/Page") { throw AssertionError("no app") }
        assertEquals("http://host/Page", shadowOf(app).nextStartedActivity.dataString)
    }

    class FakeDocsProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (method == "android:deleteDocument") {
                @Suppress("DEPRECATION")
                extras?.getParcelable<Uri>("uri")?.let { deleted += it }
            }
            return Bundle()
        }

        override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor =
            MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>(destSize)) }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? =
            destFile?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.parseMode(mode)) }
                ?: super.openFile(uri, mode)

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int = 0

        companion object {
            val deleted = mutableListOf<Uri>()
            var destSize = 0
            var destFile: File? = null
        }
    }

    private companion object {
        const val AUTHORITY = "com.lumen.test.copies"
    }
}
