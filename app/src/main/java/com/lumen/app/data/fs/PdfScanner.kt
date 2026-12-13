package com.lumen.app.data.fs

import android.content.Context
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class PdfFile(
    val uri: Uri,
    val filename: String,
    val lastModified: Long,
    val sizeBytes: Long,
)

/** What a scan found. Not [complete] when a folder in the cloud or on the network had not
 *  finished listing: the files are there, but a missing one is not a deleted one. */
data class PdfListing(val files: List<PdfFile>, val complete: Boolean)

/** A directory the provider could not enumerate (null cursor). Fatal for the
 *  whole scan: the caller must abort rather than mistake it for "no files". */
class ScanFailedException(directoryUri: Uri) :
    Exception("Provider returned no cursor for $directoryUri")

/** Android keeps a deleted file in its folder for 30 days, and one that is still being
 *  downloaded, under such a name. */
// @spec LIB-IDX-021
internal fun isInAndroidsTrash(name: String): Boolean =
    name.startsWith(".trashed-") || name.startsWith(".pending-")

@Singleton
class PdfScanner @Inject constructor(
    @ApplicationContext private val context: Context
) {
    /** Recursively walks a SAF document tree and returns all PDF files found.
     *  A folder deleted from disk scans as empty (its index rows must empty out
     *  too); a provider that cannot enumerate a *live* tree aborts instead.
     *  Folders in [skip] are left out: they are library folders of their own.
     *  @throws ScanFailedException when any directory cannot be enumerated
     *  while the tree root still exists — never returns a partial listing. */
    // @spec LIB-DUP-002, LIB-IDX-022
    fun scanTree(
        treeUri: Uri,
        skip: Collection<Uri> = emptyList(),
        loadingTimeoutMs: Long = LOADING_TIMEOUT_MS,
    ): PdfListing {
        val skipIds = skip.map { DocumentsContract.getTreeDocumentId(it) }.toSet()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val walk = Walk(treeUri, skipIds, loadingTimeoutMs)
        return try {
            walk.collect(rootDocId)
            PdfListing(walk.files, walk.complete)
        } catch (e: ScanFailedException) {
            // Distinguish "folder deleted" from "provider unavailable": only a
            // verifiably-gone root may report empty (letting vanished-document
            // cleanup run); anything inconclusive aborts — wiping a live
            // folder's index over a provider hiccup costs a full re-extraction.
            if (rootExists(rootDocUri)) throw e else PdfListing(emptyList(), complete = true)
        }
    }

    /** Whether a pass could list this folder now: it answers, or it is verifiably deleted. */
    // @spec LIB-IDX-016
    fun canScan(treeUri: Uri): Boolean {
        val root = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        return try {
            context.contentResolver
                .query(root, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { true } ?: missingFromInternalStorage(root)
        } catch (_: java.io.FileNotFoundException) {
            true
        } catch (_: Exception) {
            false
        }
    }

    /** True unless the tree's root document is verifiably gone: a no-row result, a
     *  FileNotFoundException, or a null cursor for a folder missing from internal
     *  storage. Anything else is inconclusive (counts as existing, so the scan
     *  aborts upstream). */
    // @spec LIB-IDX-014
    private fun rootExists(rootDocUri: Uri): Boolean {
        return try {
            val cursor = context.contentResolver.query(
                rootDocUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null, null, null,
            ) ?: return !missingFromInternalStorage(rootDocUri)
            cursor.use { it.moveToFirst() }
        } catch (_: java.io.FileNotFoundException) {
            false
        } catch (_: Exception) {
            true
        }
    }

    // Android answers null for a deleted folder just as for an unavailable provider. Only
    // internal storage settles which it is: an SD card or USB drive may be unplugged.
    private fun missingFromInternalStorage(rootDocUri: Uri): Boolean {
        if (rootDocUri.authority != ExternalAccessOffers.EXTERNAL_STORAGE_AUTHORITY) return false
        val id = DocumentsContract.getDocumentId(rootDocUri)
        val volume = when (id.substringBefore(':')) {
            "primary" -> Environment.getExternalStorageDirectory()
            "home" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            else -> return false
        }
        return Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED &&
            volume.isDirectory && !File(volume, id.substringAfter(':')).exists()
    }

    private inner class Walk(val treeUri: Uri, val skipIds: Set<String>, val loadingTimeoutMs: Long) {
        val files = mutableListOf<PdfFile>()
        var complete = true

        // One folder that never finishes must not cost its waiting time again in every other.
        private var waits = true

        fun collect(parentDocId: String) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            children(childrenUri).use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val modCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val sizeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)

                while (cursor.moveToNext()) {
                    val docId = cursor.getString(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    val mime = cursor.getString(mimeCol) ?: continue

                    when {
                        isInAndroidsTrash(name) -> Unit

                        mime == DocumentsContract.Document.MIME_TYPE_DIR ->
                            if (docId !in skipIds) collect(docId)

                        mime == "application/pdf" || name.endsWith(".pdf", ignoreCase = true) ->
                            files += PdfFile(
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                                name,
                                cursor.getLong(modCol),
                                cursor.getLong(sizeCol),
                            )
                    }
                }
            }
        }

        /** The rows of one folder. A provider for files in the cloud or on the network may
         *  answer with what it knows so far and announce the rest, or an error. */
        private fun children(childrenUri: Uri): Cursor {
            var cursor = query(childrenUri)
            val start = System.nanoTime()
            while (cursor.isLoading() && waits) {
                // The cursor stays open meanwhile: closing it stops the loading.
                val changed = cursor.use { it.awaitChange(loadingTimeoutMs) }
                cursor = query(childrenUri)
                // By time, not by the number of messages: a phone or reader on USB sends one
                // for every few files.
                val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                if (cursor.isLoading() && (!changed || waited > LOADING_LIMIT_MS)) waits = false
            }
            if (cursor.isLoading() || cursor.extras?.getString(DocumentsContract.EXTRA_ERROR) != null) complete = false
            return cursor
        }

        // A null cursor is a dead/unavailable provider, NOT an empty directory —
        // treating it as empty would hand the caller an empty child set and let
        // vanished-document cleanup wipe the folder's (or subfolder's) index.
        // @spec LIB-IDX-002
        private fun query(childrenUri: Uri): Cursor =
            context.contentResolver.query(childrenUri, PROJECTION, null, null, null)
                ?: throw ScanFailedException(childrenUri)
    }

    private fun Cursor.isLoading() = extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true

    private fun Cursor.awaitChange(timeoutMs: Long): Boolean {
        val changed = CountDownLatch(1)
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) = changed.countDown()
        }
        registerContentObserver(observer)
        return try {
            changed.await(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            unregisterContentObserver(observer)
        }
    }

    private companion object {
        const val LOADING_TIMEOUT_MS = 15_000L
        const val LOADING_LIMIT_MS = 60_000L

        val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        )
    }
}
