package com.lumen.app.data.pdf

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.StructStat
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.SeekableInputStream
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Adapts a [ParcelFileDescriptor] obtained from SAF to MuPDF's [SeekableInputStream].
 *
 * MuPDF opens the document lazily and seeks around to read objects on demand, so we
 * need real seek support rather than buffering the whole file into memory (which
 * could be hundreds of MB for OCR scans).
 *
 * The wrapper takes ownership of the [ParcelFileDescriptor]; [close] releases the
 * underlying fd. Callers must keep the stream alive for the lifetime of the
 * MuPDF [Document].
 */
class PfdSeekableStream private constructor(
    private val pfd: ParcelFileDescriptor,
    private val fis: FileInputStream,
) : SeekableInputStream, AutoCloseable {

    private val channel = fis.channel
    private var closed = false

    /** The file as it was when it was opened. */
    private val stat: StructStat? = runCatching { Os.fstat(pfd.fileDescriptor) }.getOrNull()

    /** Whether [later], the same document opened again, holds something else. */
    // @spec VIEW-SESS-003
    fun differsFrom(later: PfdSeekableStream): Boolean {
        val a = stat ?: return false
        val b = later.stat ?: return false
        return when {
            a.st_size != b.st_size -> true
            a.st_mtime == b.st_mtime -> false
            // Written over in place: this descriptor already shows the new contents.
            a.st_ino == b.st_ino && a.st_dev == b.st_dev -> true
            // Some apps write a new temporary file each time theirs is opened.
            else -> !sameBytes(later)
        }
    }

    // Reads by position: MuPDF may be using this stream at the same time.
    private fun sameBytes(other: PfdSeekableStream): Boolean {
        val mine = ByteBuffer.allocate(65_536)
        val theirs = ByteBuffer.allocate(65_536)
        var at = 0L
        while (true) {
            channel.fill(mine, at)
            other.channel.fill(theirs, at)
            if (mine != theirs) return false
            if (!mine.hasRemaining()) return true
            at += mine.remaining()
        }
    }

    private fun FileChannel.fill(buffer: ByteBuffer, from: Long) {
        buffer.clear()
        while (buffer.hasRemaining() && read(buffer, from + buffer.position()) >= 0) Unit
        buffer.flip()
    }

    override fun seek(offset: Long, whence: Int): Long {
        val newPos = when (whence) {
            SEEK_SET -> offset
            SEEK_CUR -> channel.position() + offset
            SEEK_END -> channel.size() + offset
            else -> throw IOException("Unknown whence: $whence")
        }
        if (newPos < 0) throw IOException("Negative seek position: $newPos")
        channel.position(newPos)
        return newPos
    }

    override fun position(): Long = channel.position()

    override fun read(buf: ByteArray): Int {
        val n = fis.read(buf)
        // MuPDF expects 0 (not -1) at EOF.
        return if (n < 0) 0 else n
    }

    override fun close() {
        if (closed) return
        closed = true
        // FileInputStream.close() releases the underlying fd; PFD.close() then no-ops.
        runCatching { fis.close() }
        runCatching { pfd.close() }
    }

    companion object {
        private const val SEEK_SET = 0
        private const val SEEK_CUR = 1
        private const val SEEK_END = 2

        @Throws(IOException::class)
        fun open(context: Context, uri: Uri): PfdSeekableStream {
            // A null descriptor means the provider couldn't serve the document
            // (gone, or the app it belongs to is unavailable) — that is access
            // loss, and it must classify as such: FileNotFoundException is what
            // isAccessLoss matches, so the expired-row handling and its
            // recovery UI engage instead of a raw "Cannot open URI" string.
            // @spec LIB-EXT-002
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw java.io.FileNotFoundException("Provider returned no descriptor for: $uri")
            val fis = FileInputStream(pfd.fileDescriptor)
            return PfdSeekableStream(pfd, fis)
        }
    }
}

/**
 * Opens a MuPDF [Document] from a SAF [Uri], runs [block], then guarantees the
 * document and its backing fd are closed. Returns null on any failure;
 * [onLocked] is called first when the failure is a missing or wrong password.
 * Cancellation is not a failure and is rethrown.
 *
 * Suitable for short-lived one-shot tasks (OCR page render, thumbnail, highlight
 * rect extraction). For the viewer session, hold the document open across many
 * page renders.
 *
 * The backing [PfdSeekableStream] must outlive the [Document] — MuPDF reads from
 * the stream lazily on every page load, so closing the stream too early causes
 * later loadPage() calls to fail.
 */
inline fun <R> withMuPdfDocument(
    context: Context,
    uri: Uri,
    password: String? = null,
    onLocked: () -> Unit = {},
    block: (Document) -> R,
): R? {
    val stream = try {
        PfdSeekableStream.open(context, uri)
    } catch (_: Exception) {
        return null
    }
    val doc: Document = try {
        Document.openDocument(stream, "application/pdf")
    } catch (_: Throwable) {
        stream.close()
        return null
    } ?: run {
        stream.close()
        return null
    }
    try {
        if (doc.needsPassword()) {
            if (password.isNullOrEmpty() || !doc.authenticatePassword(password)) {
                onLocked()
                return null
            }
        }
        return block(doc)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        return null
    } finally {
        runCatching { doc.destroy() }
        runCatching { stream.close() }
    }
}
