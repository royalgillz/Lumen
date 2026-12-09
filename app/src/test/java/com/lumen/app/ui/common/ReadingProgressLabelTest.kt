package com.lumen.app.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Reading-progress line for library and recents rows: saved page is 0-indexed
 * and displays as page + 1 (project convention), the percent is floored, the
 * last page is named instead, and documents without a usable page count show nothing.
 */
class ReadingProgressLabelTest {

    // @spec LIB-PRG-001
    @Test
    fun label_displaysPagePlusOneAndFlooredPercent() {
        // Saved page 33 (0-indexed) = shown page 34; 34*100/120 floors to 28.
        assertEquals("Page 34 of 120 · 28%", readingProgressLabel(33, 120))
    }

    // @spec LIB-PRG-001
    @Test
    fun label_lastPageOfDocumentIsNamed() {
        assertEquals("Page 120 of 120 · last page", readingProgressLabel(119, 120))
        assertEquals("Page 1 of 1 · last page", readingProgressLabel(0, 1))
    }

    // A re-index can shrink a document past a stale saved position — the shown
    // page clamps to the current count.
    // @spec LIB-PRG-001
    @Test
    fun label_clampsStalePositionsBeyondTheCurrentPageCount() {
        assertEquals("Page 120 of 120 · last page", readingProgressLabel(500, 120))
    }

    // @spec LIB-PRG-001
    @Test
    fun label_isNullWithoutAUsablePageCount() {
        assertNull(readingProgressLabel(3, 0))
        assertNull(readingProgressLabel(3, -1))
    }

    // @spec LIB-PRG-001
    @Test
    fun label_isNullForANegativeSavedPage() {
        assertNull(readingProgressLabel(-1, 120))
    }

    // @spec LIB-PRG-001
    @Test
    fun label_firstPageOfALongDocumentFloorsToZeroPercent() {
        assertEquals("Page 1 of 120 · 0%", readingProgressLabel(0, 120))
    }

    // @spec LIB-PRG-003
    @Test
    fun continueReading_isDroppedWhenNothingIsLeftToRead() {
        assertEquals("Continue reading · Page 2 of 97 · 2%", continueReadingLabel(1, 97))
        assertEquals("Page 2 of 2 · last page", continueReadingLabel(1, 2))
        assertEquals("Page 2 of 2 · last page", continueReadingLabel(9, 2))
        assertNull(continueReadingLabel(1, 0))
    }
}
