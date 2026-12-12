package com.lumen.app.ui.viewer

import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Streams the original PDF bytes from the source straight into the print
 * spooler's file: the PDF is already print-ready, and no copy touches app
 * storage. The framework calls in on the main thread, so the bytes move on IO.
 */
// @spec VIEW-PRINT-001
internal class PdfPrintAdapter(
    private val name: String,
    private val openSource: (CancellationSignal?) -> InputStream?,
) : PrintDocumentAdapter() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes?,
        cancellationSignal: CancellationSignal?,
        callback: LayoutResultCallback,
        extras: Bundle?,
    ) {
        if (cancellationSignal?.isCanceled == true) {
            callback.onLayoutCancelled()
            return
        }
        val info = PrintDocumentInfo.Builder(name)
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .build()
        callback.onLayoutFinished(info, newAttributes != oldAttributes)
    }

    override fun onWrite(
        pages: Array<out PageRange>?,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal?,
        callback: WriteResultCallback,
    ) {
        // Undispatched: cancelled before its first dispatch, the job would never
        // run and the callback would never be answered.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) {
                    openSource(cancellationSignal)!!.use { input ->
                        FileOutputStream(destination.fileDescriptor).use { copyWhileActive(input, it) }
                    }
                }
                callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
            } catch (e: CancellationException) {
                callback.onWriteCancelled()
                throw e
            } catch (_: Exception) {
                if (cancellationSignal?.isCanceled == true) callback.onWriteCancelled()
                else callback.onWriteFailed("Couldn't print this PDF. It may be password-protected or damaged.")
            }
        }
        cancellationSignal?.setOnCancelListener { job.cancel() }
    }

    override fun onFinish() {
        scope.cancel()
    }
}

/** [InputStream.copyTo] that stops between buffers once the calling job is cancelled. */
internal suspend fun copyWhileActive(input: InputStream, output: OutputStream) {
    val buffer = ByteArray(64 * 1024)
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buffer)
        if (n < 0) return
        output.write(buffer, 0, n)
    }
}
