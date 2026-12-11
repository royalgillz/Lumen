package com.lumen.app.data.fs

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.lumen.app.ui.viewer.SafDocumentUris
import java.io.FileOutputStream

/** Streams the PDF into [dest], a file the system picker returned. False when it failed. */
// @spec VIEW-COPY-001
fun savePdfCopy(resolver: ContentResolver, src: Uri, dest: Uri): Boolean {
    // The picker also lets the reader choose the open PDF itself.
    val destId = SafDocumentUris.documentIdOf(dest.toString())
    if (destId != null && src.authority == dest.authority &&
        destId == SafDocumentUris.documentIdOf(src.toString())
    ) return false
    var written = 0L
    return try {
        resolver.openInputStream(src)!!.use { input ->
            val buffer = ByteArray(64 * 1024)
            // Read before the destination is opened, so a source that fails at once leaves it alone.
            var n = input.read(buffer)
            check(n > 0) { "empty source" }
            // "rw" keeps the old bytes until they are overwritten: the destination may be the
            // open PDF under another provider's URI, which "wt" would empty before it is read.
            val output = runCatching { resolver.openFileDescriptor(dest, "rw") }.getOrNull()
                ?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
                ?: resolver.openOutputStream(dest, "wt")!!
            output.use { out ->
                while (n >= 0) {
                    out.write(buffer, 0, n)
                    written += n
                    n = input.read(buffer)
                }
                // Cut off what is left of a longer file that was there before.
                (out as? FileOutputStream)?.channel?.let { if (it.size() > written) it.truncate(written) }
                // Shared storage can accept every write and report a full disk only here.
                // @spec LIB-SAVE-003
                if (out is FileOutputStream) try {
                    Os.fsync(out.fd)
                } catch (e: ErrnoException) {
                    // Pipes and some cloud providers cannot do this.
                    if (e.errno != OsConstants.EINVAL) throw e
                }
            }
        }
        true
    } catch (_: Exception) {
        // The reader may have picked a file that already existed; one we have not
        // written to yet is deleted only when it is the picker's new empty file.
        val leftover = written > 0L || runCatching {
            resolver.query(dest, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                it.moveToFirst() && !it.isNull(0) && it.getLong(0) == 0L
            } == true
        }.getOrDefault(false)
        if (leftover) runCatching { DocumentsContract.deleteDocument(resolver, dest) }
        false
    }
}
