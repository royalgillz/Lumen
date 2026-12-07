package com.lumen.app.data.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadableTextTest {
    // A page whose glyphs map to no character must count as having no text, or it is
    // indexed as garbage and never sent to OCR.
    // @spec LIB-IDX-011
    @Test
    fun unmappedGlyphsAndControlCharacters_areNotText() {
        assertTrue(readableText("\uFFFD".repeat(80)).isBlank())
        assertEquals("b\nc\td", readableText("b\nc\td\u0000\u0007").trim())
        assertEquals("words must stay apart", "lease agreement", readableText("lease\uFFFDagreement"))
    }
}
