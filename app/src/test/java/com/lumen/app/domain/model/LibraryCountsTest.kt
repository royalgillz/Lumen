package com.lumen.app.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryCountsTest {

    // @spec LIB-CNT-002
    @Test
    fun allBucketsNonzero_oneSentence() {
        val counts = LibraryCounts(total = 313, indexed = 306, locked = 4, failed = 1, pending = 2)
        assertEquals("313 documents · 306 indexed · 4 locked · 1 failed · 2 pending", counts.summarySentence())
    }

    // @spec LIB-CNT-002
    @Test
    fun zeroBuckets_omitted() {
        val counts = LibraryCounts(total = 313, indexed = 312, locked = 0, failed = 1, pending = 0)
        assertEquals("313 documents · 312 indexed · 1 failed", counts.summarySentence())
        val locked = LibraryCounts(total = 15, indexed = 13, locked = 2, failed = 0, pending = 0)
        assertEquals("15 documents · 13 indexed · 2 locked", locked.summarySentence())
    }

    // @spec LIB-CNT-003
    @Test
    fun everythingIndexed_collapsesToAllIndexed() {
        val counts = LibraryCounts(total = 309, indexed = 309, locked = 0, failed = 0, pending = 0)
        assertEquals("309 documents · all indexed", counts.summarySentence())
    }

    // @spec LIB-CNT-003
    @Test
    fun singleDocument_singularNoun() {
        val counts = LibraryCounts(total = 1, indexed = 1, locked = 0, failed = 0, pending = 0)
        assertEquals("1 document · all indexed", counts.summarySentence())
    }

    // @spec LIB-CNT-004
    @Test
    fun emptyLibrary_noSentence() {
        assertNull(LibraryCounts(total = 0, indexed = 0, locked = 0, failed = 0, pending = 0).summarySentence())
    }
}
