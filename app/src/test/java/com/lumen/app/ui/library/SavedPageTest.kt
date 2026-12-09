package com.lumen.app.ui.library

import android.net.Uri
import com.lumen.app.data.db.entity.DocumentEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedPageTest {

    private val doc = DocumentEntity(uri = "content://d/tree/t/document/a", filename = "a.pdf", pageCount = 40)
    private val positions = mapOf(Uri.encode(doc.uri) to 33)

    // @spec LIB-PRG-004
    @Test
    fun openPdf_startsAtTheSavedPage_withinTheDocument() {
        assertEquals(33, savedPageOf(doc, positions))
        assertEquals("never opened", 0, savedPageOf(doc, emptyMap()))
        assertEquals("the document became shorter", 9, savedPageOf(doc.copy(pageCount = 10), positions))
        assertEquals("page count not known", 33, savedPageOf(doc.copy(pageCount = 0), positions))
    }
}
