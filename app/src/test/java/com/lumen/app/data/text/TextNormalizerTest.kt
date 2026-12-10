package com.lumen.app.data.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.Normalizer

class TextNormalizerTest {

    // @spec SEARCH-NORM-001
    @Test
    fun setP_charactersDeleted() {
        assertEquals("f1", TextNormalizer.normalize("F-1"))
        assertEquals("f1", TextNormalizer.normalize("F.1"))
        assertEquals("i20", TextNormalizer.normalize("I-20"))
        assertEquals("80211", TextNormalizer.normalize("802.11"))
        assertEquals("1000", TextNormalizer.normalize("1,000"))
        assertEquals("1030", TextNormalizer.normalize("10:30"))
        assertEquals("dont", TextNormalizer.normalize("don't"))
        assertEquals("dont", TextNormalizer.normalize("don’t"))
    }

    // @spec SEARCH-NORM-001
    @Test
    fun unicodeDashes_deleted() {
        assertEquals("f1", TextNormalizer.normalize("F‐1")) // U+2010 hyphen
        assertEquals("f1", TextNormalizer.normalize("F–1")) // en dash
        assertEquals("f1", TextNormalizer.normalize("F—1")) // em dash
    }

    // @spec SEARCH-NORM-001
    @Test
    fun lineWrapHyphenation_collapsedBeforePunctuationPass() {
        assertEquals("covid19", TextNormalizer.normalize("COVID-\n19"))
        assertEquals("covid19", TextNormalizer.normalize("COVID-\r\n19"))
        // A hyphen NOT followed by a newline is plain set-P deletion.
        assertEquals("covid19", TextNormalizer.normalize("COVID-19"))
    }

    // @spec SEARCH-NORM-001
    @Test
    fun slashAndUnderscore_preserved() {
        // '/' stays: deleting it would merge dates ("05/07/2026") and kill
        // component queries like "2026". '_' stays for the same token-merging reason.
        assertEquals("05/07/2026", TextNormalizer.normalize("05/07/2026"))
        assertEquals("file_name", TextNormalizer.normalize("file_name"))
    }

    // @spec SEARCH-NORM-001
    @Test
    fun caseIsFolded_whitespaceIsPreserved() {
        assertEquals("hello world", TextNormalizer.normalize("Hello World"))
        assertEquals("a  b\nc", TextNormalizer.normalize("a  b\nc"))
        // A bare newline (no preceding hyphen) is untouched.
        assertEquals("foo\nbar", TextNormalizer.normalize("foo\nbar"))
    }

    // @spec SEARCH-NORM-001
    @Test
    fun punctuationBetweenSpaces_deletedWithoutMergingWords() {
        // The '-' between spaces is deleted but the spaces still separate the words.
        assertEquals("foo  bar", TextNormalizer.normalize("foo - bar"))
    }

    // @spec SEARCH-NORM-001
    @Test
    fun emptyAndPunctuationOnly() {
        assertEquals("", TextNormalizer.normalize(""))
        assertTrue(TextNormalizer.normalize("-.-,:").none(TextNormalizer::isWordChar))
    }

    /** The parts [TextNormalizer.indexText] stores after the text itself. */
    private fun parts(text: String): List<String> {
        val stored = TextNormalizer.indexText(text)
        val main = TextNormalizer.normalize(text)
        assertTrue(stored.startsWith(main))
        return stored.substring(main.length).split(' ').filter { it.isNotEmpty() && it != BARRIER }
    }

    // @spec SEARCH-NORM-004
    @Test
    fun indexText_storesTheLaterPartsOfJoinedWords() {
        assertEquals("20192024 $BARRIER 2024", TextNormalizer.indexText("2019–2024"))
        assertEquals("f1 $BARRIER 1", TextNormalizer.indexText("F-1"))
        assertEquals("1000 $BARRIER 000", TextNormalizer.indexText("1,000"))
        assertEquals("a plain sentence", TextNormalizer.indexText("A plain sentence"))
    }

    // @spec SEARCH-NORM-001
    @Test
    fun dashCommaAndColonBetweenLetters_separateTwoWords() {
        for (text in listOf("freedom—justice", "Smith,John", "a:b")) {
            assertEquals(text, 2, TextNormalizer.normalize(text).split(TextNormalizer.GLUE).size)
            assertEquals(text, emptyList<String>(), parts(text))
        }
    }

    // @spec SEARCH-NORM-004
    @Test
    fun indexText_ofAVeryLongJoinedRun_staysSmall() {
        val run = (1..5_000).joinToString(",") { "7" }
        assertTrue(TextNormalizer.indexText(run).length < 50 * run.length)
    }

    // @spec SEARCH-NORM-004, SEARCH-NORM-006
    @Test
    fun indexText_neverCutsACharacterInTwo() {
        for (shift in listOf("", "क")) {
            val stored = TextNormalizer.indexText("x-$shift" + "कि".repeat(60))
            stored.forEachIndexed { i, c ->
                if (c.isHighSurrogate()) assertTrue(stored.getOrNull(i + 1)?.isLowSurrogate() == true)
                if (c.isLowSurrogate()) assertTrue(stored.getOrNull(i - 1)?.isHighSurrogate() == true)
            }
        }
    }

    // @spec SEARCH-NORM-005
    @Test
    fun charactersOfUnspacedScripts_areWordsOfTheirOwn() {
        assertEquals(listOf("合", "同", "a4"), TextNormalizer.normalize("合同A4").split(TextNormalizer.GLUE))
    }

    // @spec SEARCH-NORM-007
    @Test
    fun everyLetterAndSign_isTheSameComposedAndDecomposed() {
        for (cp in 0..0xFFFF) {
            if (!cp.toChar().isLetter() && Character.getType(cp) != Character.COMBINING_SPACING_MARK.toInt()) continue
            val composed = "x" + cp.toChar()
            val decomposed = Normalizer.normalize(composed, Normalizer.Form.NFD)
            assertEquals("%04X".format(cp), TextNormalizer.normalize(composed), TextNormalizer.normalize(decomposed))
        }
    }

    private companion object {
        val BARRIER = String(Character.toChars(0xF0000))
    }
}
