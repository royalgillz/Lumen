package com.lumen.app.data.fs

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File

/**
 * Creates `Download/Lumen-pdfs`, where Lumen saves PDFs from other apps when the user asks
 * for it. Android lets an app into a folder inside Download, but not into Download itself.
 *
 *  1. Direct `mkdirs()` under the public Downloads directory: from Android 11 on that needs
 *     no permission and leaves nothing behind.
 *  2. Else one small "Read me.txt" via MediaStore, which only creates a folder together with
 *     a file. Looked up first, so there is never a second one.
 */
// @spec LIB-EXT-011
object LumenPdfsFolder {

    const val FOLDER_NAME = "Lumen-pdfs"

    /** MediaStore RELATIVE_PATH (stored with a trailing slash on disk). */
    const val MEDIA_STORE_RELATIVE_PATH = "Download/$FOLDER_NAME"

    /** External-storage-provider document id of the folder. */
    const val DOCUMENT_ID = "primary:Download/$FOLDER_NAME"

    const val README_NAME = "Read me.txt"
    const val README_CONTENT = "Move PDFs here and Lumen will index them."

    /** Makes sure the folder exists, returning whether it is available. Never throws. */
    @RequiresApi(29)
    fun ensureExists(context: Context): Boolean {
        if (runCatching { ensureViaFile() }.getOrDefault(false)) return true
        return runCatching { ensureViaMediaStore(context) }.getOrDefault(false)
    }

    private fun ensureViaFile(): Boolean {
        val downloads =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                ?: return false
        val dir = File(downloads, FOLDER_NAME)
        if (dir.isDirectory) return true
        dir.mkdirs()
        return dir.isDirectory // verify, don't trust mkdirs' return alone
    }

    @RequiresApi(29)
    private fun ensureViaMediaStore(context: Context): Boolean {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        // Idempotency: the readme is only a vehicle for the folder — if one is
        // already indexed at this path the folder exists; never insert twice.
        resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
            arrayOf(README_NAME, "$MEDIA_STORE_RELATIVE_PATH/"),
            null,
        )?.use { cursor ->
            if (cursor.count > 0) return true
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, README_NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, MEDIA_STORE_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val item = resolver.insert(collection, values) ?: return false
        val written = runCatching {
            resolver.openOutputStream(item)?.use { out ->
                out.write(README_CONTENT.toByteArray(Charsets.UTF_8))
                true
            } == true
        }.getOrDefault(false)
        if (!written) {
            runCatching { resolver.delete(item, null, null) }
            return false
        }
        resolver.update(
            item,
            ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
            null,
            null,
        )
        return true
    }
}
