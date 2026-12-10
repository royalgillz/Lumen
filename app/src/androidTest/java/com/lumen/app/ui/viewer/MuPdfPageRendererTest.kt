package com.lumen.app.ui.viewer

import android.content.Context
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MuPdfPageRendererTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    // @spec VIEW-SESS-003
    @Test
    fun isOutdated_onceTheFileIsReplacedOrRewritten() = runBlocking {
        val file = File(context.cacheDir, "outdated.pdf")
        val uri = Uri.fromFile(file)
        for (replace in listOf(true, false)) {
            write(file, pages = 1)
            val open = (MuPdfPageRenderer.open(context, uri) as MuPdfPageRenderer.OpenResult.Ok).renderer
            assertFalse(open.isOutdated(context, uri))
            if (replace) {
                // Some apps write their file anew each time it is opened.
                val bytes = file.readBytes()
                file.delete()
                file.writeBytes(bytes)
                file.setLastModified(1_000_000)
                assertFalse("same contents", open.isOutdated(context, uri))
                file.delete()
            }
            write(file, pages = 2)
            assertTrue("replaced: $replace", open.isOutdated(context, uri))
            file.delete()
            assertFalse("gone: keep what is shown", open.isOutdated(context, uri))
            open.close()
        }
    }

    private fun write(file: File, pages: Int) = PdfDocument().run {
        repeat(pages) { finishPage(startPage(PdfDocument.PageInfo.Builder(100, 100, it + 1).create())) }
        file.outputStream().use(::writeTo)
        close()
    }
}
