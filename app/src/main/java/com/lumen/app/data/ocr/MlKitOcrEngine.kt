package com.lumen.app.data.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MlKitOcrEngine @Inject constructor() : OcrEngine {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    /** Held until ML Kit itself is done with an image, not merely until we stop
     *  waiting: its tasks cannot be cancelled, and each one owns a full-size copy. */
    private val idle = Semaphore(1)

    override suspend fun recognize(bitmap: Bitmap): OcrResult? {
        // Polled rather than acquired under a timeout, which could fire just after
        // the permit was granted and lose it for good.
        var waited = 0L
        while (!idle.tryAcquire()) {
            if (waited >= TIMEOUT_MS) throw OcrBusyException()
            delay(BUSY_POLL_MS)
            waited += BUSY_POLL_MS
        }
        // A copy, because fromBitmap does not make one: after a timeout the abandoned
        // task keeps reading its image while the caller recycles the original.
        // @spec LIB-IDX-004
        val copy = try {
            bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false)
        } catch (_: OutOfMemoryError) {
            null
        }
        if (copy == null) {
            idle.release()
            return null
        }
        val result = CompletableDeferred<OcrResult?>()
        try {
            recognizer.process(InputImage.fromBitmap(copy, 0)).addOnCompleteListener { task ->
                copy.recycle()
                idle.release()
                result.complete(if (task.isSuccessful) task.result.toOcrResult() else null)
            }
        } catch (_: Throwable) {
            copy.recycle()
            idle.release()
            return null
        }
        return withTimeoutOrNull(TIMEOUT_MS) { result.await() }
    }

    private fun Text.toOcrResult() = OcrResult(
        text = text,
        words = textBlocks.flatMap { it.lines }.flatMap { it.elements }.mapNotNull { element ->
            element.boundingBox?.takeIf { element.text.isNotBlank() }?.let { OcrWord(element.text, it) }
        },
    )

    private companion object {
        /** Long, because giving up loses the page: a slow phone can need well over 30
         *  seconds for one full page. */
        const val TIMEOUT_MS = 120_000L
        const val BUSY_POLL_MS = 100L
    }
}
