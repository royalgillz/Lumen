package com.lumen.app.data.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SnippetBuilderTest {

    private val words = (1..100).joinToString(" ") { "word$it" }

    // @spec SEARCH-SNIP-001
    @Test
    fun windowsAroundFirstSpan_withEllipses() {
        // Highlight "word50" in a 100-word page: the snippet is a bounded window
        // around it, elided at both ends.
        val start = words.indexOf("word50")
        val span = start until start + "word50".length
        val snippet = SnippetBuilder.build(words, listOf(span))

        assertTrue(snippet.text.contains("word50"))
        assertTrue(snippet.text.startsWith("…"))
        assertTrue(snippet.text.endsWith("…"))
        // ~18-word window, allow slack for implementation rounding — but far
        // from the whole page.
        val wordCount = snippet.text.trim('…').trim().split(Regex("\\s+")).size
        assertTrue("window too large: $wordCount words", wordCount in 10..24)
    }

    // @spec SEARCH-SNIP-001
    @Test
    fun spanAtTextStart_noLeadingEllipsis() {
        val snippet = SnippetBuilder.build(words, listOf(0 until "word1".length))
        assertFalse(snippet.text.startsWith("…"))
        assertTrue(snippet.text.contains("word1"))
    }

    // @spec SEARCH-SNIP-002
    @Test
    fun outputIsPlainText_highlightRangesMapIntoSnippet() {
        val text = "a valid F-1 visa is required"
        val start = text.indexOf("F-1")
        val snippet = SnippetBuilder.build(text, listOf(start until start + 3))

        // No markup of any kind in the text — copy/share uses it verbatim.
        assertFalse(snippet.text.contains("<"))
        assertEquals(1, snippet.highlights.size)
        assertEquals("F-1", snippet.text.substring(snippet.highlights[0]))
    }

    // @spec SEARCH-SNIP-002
    @Test
    fun multipleSpansInsideWindow_allHighlighted() {
        val text = "the F-1 visa and F-1 status"
        val spans = Regex("F-1").findAll(text).map { it.range }.toList()
        val snippet = SnippetBuilder.build(text, spans)
        assertEquals(2, snippet.highlights.size)
        snippet.highlights.forEach { assertEquals("F-1", snippet.text.substring(it)) }
    }

    // @spec SEARCH-SNIP-004
    @Test
    fun prefixTokenQuery_overlappingMatcherSpans_mergedToOneHighlight() {
        // "test" and "testing" both match at the start of "testing" — the two
        // matcher spans must render as one highlight, never "testtesting".
        val text = "testing the waters"
        val spans = NormalizedMatcher.findMatches(text, "test testing")
        val snippet = SnippetBuilder.build(text, spans)
        assertEquals(1, snippet.highlights.size)
        assertEquals("testing", snippet.text.substring(snippet.highlights[0]))
    }

    // @spec SEARCH-SNIP-004
    @Test
    fun prefixTokenQuery_runRunning_mergedToOneHighlight() {
        val text = "running the tests"
        val spans = NormalizedMatcher.findMatches(text, "run running")
        val snippet = SnippetBuilder.build(text, spans)
        assertEquals(1, snippet.highlights.size)
        assertEquals("running", snippet.text.substring(snippet.highlights[0]))
    }

    // @spec SEARCH-SNIP-004
    @Test
    fun identicalAndContainedSpans_mergedToOne() {
        val text = "alphabet soup"
        val snippet = SnippetBuilder.build(text, listOf(0..7, 0..7, 2..4))
        assertEquals(1, snippet.highlights.size)
        assertEquals("alphabet", snippet.text.substring(snippet.highlights[0]))
    }

    // @spec SEARCH-SNIP-004
    @Test
    fun partiallyOverlappingSpans_mergedToUnion() {
        val text = "alphabet soup"
        val snippet = SnippetBuilder.build(text, listOf(0..4, 3..7))
        assertEquals(1, snippet.highlights.size)
        assertEquals("alphabet", snippet.text.substring(snippet.highlights[0]))
    }

    // @spec SEARCH-SNIP-004
    @Test
    fun disjointSpans_evenAdjacent_staySeparate() {
        val text = "alphabet soup"
        // 0..3 and 4..7 touch but do not overlap — separate occurrences.
        val snippet = SnippetBuilder.build(text, listOf(0..3, 4..7, 9..12))
        assertEquals(3, snippet.highlights.size)
    }

    // @spec SEARCH-MATCH-005, SEARCH-SNIP-001
    @Test
    fun phraseSpanMidPage_highlightedAsOneRange() {
        val text = "$words invoice 4471 $words"
        val spans = NormalizedMatcher.findMatches(text, "\"invoice 4471\"")
        val snippet = SnippetBuilder.build(text, spans)
        assertEquals(1, snippet.highlights.size)
        assertEquals("invoice 4471", snippet.text.substring(snippet.highlights[0]))
    }

    // @spec SEARCH-MATCH-005, SEARCH-SNIP-001
    @Test
    fun phraseSpanAtPageEnd_windowClampsAndHighlightsWholePhrase() {
        // The phrase sits at the very end of the page: the window clamps to the
        // text boundary and the whole phrase stays inside it.
        val text = "$words invoice 4471"
        val spans = NormalizedMatcher.findMatches(text, "\"invoice 4471\"")
        val snippet = SnippetBuilder.build(text, spans)
        assertEquals(1, snippet.highlights.size)
        assertEquals("invoice 4471", snippet.text.substring(snippet.highlights[0]))
        assertFalse(snippet.text.endsWith("…"))
    }

    // @spec SEARCH-MATCH-005, SEARCH-SNIP-001
    @Test
    fun phraseSpanAtPageStart_noLeadingEllipsis_wholePhraseHighlighted() {
        val text = "invoice 4471 $words"
        val spans = NormalizedMatcher.findMatches(text, "\"invoice 4471\"")
        val snippet = SnippetBuilder.build(text, spans)
        assertFalse(snippet.text.startsWith("…"))
        assertEquals("invoice 4471", snippet.text.substring(snippet.highlights[0]))
    }

    // @spec SEARCH-MATCH-005, SEARCH-SNIP-004
    @Test
    fun phraseAndOverlappingToken_mergedToOneHighlight() {
        // "invoice" alone and the phrase both match at the same start — one
        // merged highlight covering the phrase, never a doubled render.
        val text = "pay invoice 4471 now"
        val spans = NormalizedMatcher.findMatches(text, "invoice \"invoice 4471\"")
        val snippet = SnippetBuilder.build(text, spans)
        assertEquals(1, snippet.highlights.size)
        assertEquals("invoice 4471", snippet.text.substring(snippet.highlights[0]))
    }

    // @spec SEARCH-SNIP-005
    @Test
    fun lineBreaksAndTabs_becomeSpaces_highlightStaysOnTheWord() {
        val text = "Bill to\r\nAddress\tCity\nInvoice\nNo\n4471\nTotal"
        val snippet = SnippetBuilder.build(text, NormalizedMatcher.findMatches(text, "4471"))
        assertFalse(snippet.text.any { it == '\n' || it == '\r' || it == '\t' })
        assertEquals("4471", snippet.text.substring(snippet.highlights.single()))
    }

    // @spec SEARCH-SNIP-005
    @Test
    fun longWordsBeforeTheMatch_areCutAtAWordStart() {
        val text = "internationalization ".repeat(8) + "short words then needle here"
        val snippet = SnippetBuilder.build(text, NormalizedMatcher.findMatches(text, "needle"))
        assertEquals("…short words then needle here", snippet.text)
        assertEquals("needle", snippet.text.substring(snippet.highlights.single()))
    }

    // @spec SEARCH-SNIP-005
    @Test
    fun textWithoutSpaces_isCutInsideTheLine() {
        val text = "漢".repeat(200) + "＄needle" + "字".repeat(20)
        val snippet = SnippetBuilder.build(text, NormalizedMatcher.findMatches(text, "needle"))
        assertTrue(snippet.highlights.single().first <= 31)
        assertEquals("needle", snippet.text.substring(snippet.highlights.single()))
    }

    // @spec SEARCH-MATCH-004
    @Test
    fun noSpans_startOfPageWindow_noHighlights() {
        val snippet = SnippetBuilder.build(words, emptyList())
        assertTrue(snippet.text.startsWith("word1 "))
        assertTrue(snippet.highlights.isEmpty())
    }

    // @spec SEARCH-SNIP-006
    @Test
    fun readingOnlyTheTopOfAPage_givesTheSameSnippet() {
        val random = Random(7)
        val words = listOf(
            "invoice", "in-\nvoice", "Invoices", "2019–2024", "R&D", "total", "amount\tdue", "l'été", "合同签订日期", "\n", "C++",
        ) + List(40) { "word$it" }
        val queries = listOf("invoice", "\"total invoice\"", "invoice total", "2024", "R&D", "ete", "合同", "word7 word8", "nothing", "C++")
        var short = 0
        repeat(3_000) {
            val from = random.nextInt(words.size)
            val text = List(random.nextInt(20, 700)) { words[random.nextInt(minOf(from, words.size - 10), words.size)] }.joinToString(" ")
            val phrases = NormalizedMatcher.phrasesOf(queries[random.nextInt(queries.size)])
            assertEquals(SnippetBuilder.build(text, NormalizedMatcher.findMatches(text, phrases)), SnippetBuilder.of(text, phrases))
            if (text.length < 1_000) short++
        }
        assertTrue("$short", short in 100..2_000)
    }
}
