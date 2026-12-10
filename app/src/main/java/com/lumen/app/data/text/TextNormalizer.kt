package com.lumen.app.data.text

import java.lang.Character.UnicodeScript
import java.text.Normalizer

/**
 * The single definition of what search sees of a text. The index
 * (`page_text.textNorm`), the query, the file names and [NormalizedMatcher] all
 * go through [align], so they cannot disagree about where a word starts or which
 * characters count.
 *
 * SQLite's unicode61 tokenizer still splits the result, but has nothing left to
 * decide: every character here is a letter or digit to it, an ASCII symbol, or a
 * space. That matters because it treats vowel signs as separators and folds only
 * letters with one accent, and its newer options are missing on API 26.
 */
// @spec SEARCH-NORM-001, SEARCH-NORM-004, SEARCH-NORM-005, SEARCH-NORM-006, SEARCH-NORM-007
object TextNormalizer {

    /** Deleted inside a word: `F-1` and `F1` are the same word. The last one is the
     *  zero-width non-joiner of Persian. `/` and `_` are deliberately absent: people
     *  search the parts of dates and snake_case names. */
    private const val JOINERS = "-\u2010\u2011–—.'’,:\u200C"

    /** These join only next to a digit (`1,000`, `10:30`); between letters they
     *  separate two words (`freedom—justice`, `Smith,John`). */
    private const val NUMBER_JOINERS = "—,:"

    /** Hyphens that a line break can follow, the soft hyphen included. */
    private const val WRAP_HYPHENS = "-\u2010\u00AD"

    /**
     * Separates words that the text does not separate with a space. ASCII, so every
     * tokenizer splits on it, and never whitespace to a `\s` regex: a query run such
     * as `合同` can still be recognised as one phrase.
     */
    const val GLUE = '\u001F'

    /** Vowel signs are moved here (plus their own code point): private-use characters
     *  are letters to unicode61. The first one is free, because no sign is U+0000. */
    private const val SIGNS = 0xF0000
    private val BARRIER = String(Character.toChars(SIGNS))

    // shortcut: a later part is indexed up to this length, so a longer query for the
    // middle of a joined run finds nothing. Raise it if such a query turns up.
    private const val MAX_PART = 40

    /** Case and accents folded, joiners deleted, one separator between words. */
    fun normalize(input: String): String = align(input).text.toString()

    /**
     * What is stored for a page: [normalize], then every later part of a joined word
     * (`2024` of `2019–2024`) once more at the end, where it cannot come between two
     * words of a phrase. The barrier keeps the parts from forming phrases themselves.
     */
    fun indexText(input: String): String {
        val aligned = align(input)
        val text = aligned.text
        val out = StringBuilder(text)
        for (start in aligned.starts) {
            if (start.isWord) continue
            var end = start.at
            while (end < text.length && end < start.at + MAX_PART && isWordChar(text[end])) end++
            if (end < text.length && text[end].isLowSurrogate()) end--
            out.append(' ').append(BARRIER).append(' ').append(text, start.at, end)
        }
        return out.toString()
    }

    /** True when [c] can disappear from inside a word. */
    fun isDeleted(c: Char): Boolean = c in JOINERS

    /** Whether [c], a character of normalized text, belongs to a word. */
    internal fun isWordChar(c: Char): Boolean = c.code >= 0x80 || c.isLetterOrDigit()

    /** Scripts written without spaces between words. Each of their characters is
     *  indexed as a word, and a run of them is searched as a phrase. */
    internal fun isUnspaced(codePoint: Int): Boolean =
        codePoint >= 0x0E00 && isWordCodePoint(codePoint) &&
            (codePoint in 0x3041..0x30FF || codePoint in 0xFF66..0xFF9F ||
                when (UnicodeScript.of(codePoint)) {
                    UnicodeScript.HAN, UnicodeScript.THAI, UnicodeScript.LAO,
                    UnicodeScript.KHMER, UnicodeScript.MYANMAR -> true
                    else -> false
                })

    /** A place where a search term may match: the start of a word, or of a later part
     *  of a joined word. */
    internal class Start(val at: Int, val isWord: Boolean)

    /** Normalized text, and for each of its characters the original characters
     *  `from[i]..to[i]` it came from. */
    internal class Aligned(val text: CharSequence, val from: IntArray, val to: IntArray, val starts: List<Start>)

    internal fun align(input: String): Aligned {
        val out = StringBuilder(input.length + 16)
        var from = IntArray(input.length + 16)
        var to = IntArray(input.length + 16)
        val starts = ArrayList<Start>()
        var inWord = false
        var unspaced = false
        var joined = false
        var filled = 0
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val wrap = wrapLength(input, i)
            val length = if (wrap > 0) wrap else clusterLength(input, i, cp)
            when {
                isWordCodePoint(cp) -> {
                    val alone = isUnspaced(cp)
                    if (!inWord || alone || unspaced) {
                        if (inWord) out.append(GLUE)
                        starts += Start(out.length, isWord = true)
                        unspaced = alone
                    } else if (joined) {
                        starts += Start(out.length, isWord = false)
                    }
                    if (length == Character.charCount(cp)) {
                        appendFolded(out, cp)
                    } else {
                        Normalizer.normalize(input.substring(i, i + length), Normalizer.Form.NFC)
                            .codePoints().forEach { appendFolded(out, it) }
                    }
                    inWord = true
                    joined = false
                }
                wrap > 0 || isIgnored(cp) -> Unit
                isJoiner(input, i) -> joined = inWord
                else -> {
                    inWord = false
                    out.append(
                        when {
                            Character.isSpaceChar(cp) -> ' '
                            // SQLite stops reading at U+0000, which old pages can contain.
                            cp in 1..0x7F && cp.toChar() !in NUMBER_JOINERS -> cp.toChar()
                            else -> GLUE
                        }
                    )
                }
            }
            if (out.length > from.size) {
                from = from.copyOf(out.length * 2)
                to = to.copyOf(out.length * 2)
            }
            for (k in filled until out.length) {
                from[k] = i
                to[k] = i + length - 1
            }
            filled = out.length
            i += length
        }
        return Aligned(out, from, to, starts)
    }

    /** Length of a hyphen plus the line break after it, else 0. */
    private fun wrapLength(s: String, i: Int): Int = when {
        s[i] !in WRAP_HYPHENS -> 0
        s.startsWith("\r\n", i + 1) -> 3
        s.startsWith("\n", i + 1) -> 2
        else -> 0
    }

    /** Length of the character [cp] at [i] together with the marks or jamo after it
     *  that Unicode also writes as one character with it (`か` + voicing mark = `が`). */
    // @spec SEARCH-NORM-007
    private fun clusterLength(s: String, i: Int, cp: Int): Int {
        val followers = when (cp) {
            in 0x3041..0x30FF -> '\u3099'..'\u309A'
            in 0x1100..0x11FF, in 0xAC00..0xD7A3 -> '\u1160'..'\u11FF'
            0x1025, 0x1026 -> '\u102E'..'\u102E' // the only such letter in Myanmar
            else -> return Character.charCount(cp)
        }
        var end = i + 1
        while (end < s.length && s[end] in followers) end++
        return end - i
    }

    private fun isJoiner(s: String, i: Int): Boolean = isDeleted(s[i]) &&
        (s[i] !in NUMBER_JOINERS || s.getOrNull(i - 1)?.isDigit() == true || s.getOrNull(i + 1)?.isDigit() == true)

    private fun isWordCodePoint(cp: Int): Boolean = Character.isLetterOrDigit(cp) ||
        when (Character.getType(cp).toByte()) {
            Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true // Ⅳ, 〇, m²
            else -> isMark(cp) && !isIgnored(cp)
        }

    private fun isMark(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
        else -> false
    }

    /** Accents, Arabic and Hebrew vowel points, and invisible characters (soft hyphen,
     *  joiners, direction marks). Not the zero-width space, which ends a word, nor the
     *  non-joiner (see [JOINERS]), nor the marks that are letters in their script:
     *  Indic vowel signs, Japanese voicing. */
    private fun isIgnored(cp: Int): Boolean = when {
        cp < 0x80 -> false
        Character.getType(cp).toByte() == Character.FORMAT -> cp != 0x200B && cp != 0x200C
        !isMark(cp) || cp == 0x3099 || cp == 0x309A -> false
        else -> when (UnicodeScript.of(cp)) {
            UnicodeScript.INHERITED, UnicodeScript.ARABIC, UnicodeScript.HEBREW -> true
            else -> false
        }
    }

    private fun appendFolded(out: StringBuilder, cp: Int) {
        when {
            cp < 0x80 -> out.append(cp.toChar().lowercaseChar())
            cp == 'đ'.code || cp == 'Đ'.code -> out.append('d') // has no decomposition
            // Kana and Hangul decompose into other letters, not into letter plus accent.
            (cp in 0x3040..0x30FF && !isMark(cp)) || cp in 0xAC00..0xD7A3 -> out.appendCodePoint(cp)
            else -> {
                val parts = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFD)
                var k = 0
                while (k < parts.length) {
                    val part = parts.codePointAt(k)
                    if (!isMark(part)) {
                        // Through upper case, so that ς and σ are one letter, as in unicode61.
                        out.appendCodePoint(Character.toLowerCase(Character.toUpperCase(part)))
                    } else if (!isIgnored(part)) {
                        out.appendCodePoint(SIGNS + part)
                    }
                    k += Character.charCount(part)
                }
            }
        }
    }
}
