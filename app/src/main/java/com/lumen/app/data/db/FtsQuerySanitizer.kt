package com.lumen.app.data.db

import com.lumen.app.data.text.NormalizedMatcher
import com.lumen.app.data.text.QueryQuotes
import com.lumen.app.data.text.TextNormalizer

// @spec SEARCH-QRY-001, SEARCH-QRY-002, SEARCH-QRY-003, SEARCH-QRY-005, SEARCH-QRY-007, SEARCH-QRY-008, SEARCH-QRY-009, SEARCH-QRY-010
object FtsQuerySanitizer {
    /**
     * Turns raw user input into a safe FTS4 MATCH expression against the
     * normalized index column: FTS metacharacters and `/` become spaces, the
     * remainder is TextNormalizer-normalized (so "F-1" → "f1"), and each
     * distinct token becomes "token*" joined by a single space.
     *
     * A double-quoted segment with two or more tokens becomes an FTS4 phrase
     * of prefix terms ("invoice* 4471*") — adjacency, not implicit AND. Inner
     * tokens sanitize and normalize exactly like unquoted ones; prefix terms
     * inside a phrase are FTS4-only syntax, which is what the app requires
     * anyway. A quoted single token is identical to the plain token, and an
     * unbalanced quote is stripped (QueryQuotes degrades its remainder to
     * unquoted tokens).
     *
     * The join MUST be a space, not " AND ": whether SQLite is compiled with the
     * enhanced FTS4 query syntax is device-dependent, and under the standard
     * syntax "AND" is a LITERAL search term — it would match (and highlight) the
     * word "and" in documents. A bare space means implicit AND under BOTH syntaxes.
     *
     * Returns null when no search should run: no usable tokens, or only single
     * characters of a script written with spaces.
     */
    fun sanitize(input: String): String? {
        val phrases = parsePhrases(input)
        // One Chinese or Thai character is a word; one Latin letter starts most of the index.
        if (phrases.none { phrase -> phrase.any { it.length >= 2 || TextNormalizer.isUnspaced(it.codePointAt(0)) } }) return null
        // Emitting a term twice would double its matchinfo counts. Words are already
        // folded, so equal terms are equal strings.
        return phrases.distinct().joinToString(" ") { phrase ->
            if (phrase.size == 1) prefixTerm(phrase[0])
            else phrase.joinToString(" ", prefix = "\"", postfix = "\"") { prefixTerm(it) }
        }
    }

    /** An expression for pages holding at least one of [phrases] (as [parsePhrases] returns
     *  them). Each is one phrase to FTS4: OR binds looser than a space only in one of its two
     *  syntaxes, so a word with a symbol in it ("R&D") is quoted. */
    // @spec SEARCH-SOME-002
    fun anyOf(phrases: List<List<String>>): String = phrases.joinToString(" OR ") { phrase ->
        if (phrase.size == 1 && NormalizedMatcher.termsOf(phrase[0]).size == 1) prefixTerm(phrase[0])
        else phrase.joinToString(" ", prefix = "\"", postfix = "\"") { prefixTerm(it) }
    }

    /** Whether [input] is worth searching for; every screen asks here. */
    // @spec SEARCH-QRY-005
    fun canSearch(input: String): Boolean = sanitize(input) != null

    // A star after the last part of R&D or C++ would match every word starting with it.
    // @spec SEARCH-QRY-012
    private fun prefixTerm(token: String): String =
        if (NormalizedMatcher.termsOf(token).lastOrNull()?.exact == true) token else "$token*"

    /**
     * The query as a list of normalized phrases: each balanced double-quoted
     * segment is one phrase (its tokens must be adjacent), and so is each
     * unquoted run typed without a space. Order of appearance preserved, no dedupe —
     * shared with the filename lane so both lanes group tokens identically.
     */
    fun parsePhrases(input: String): List<List<String>> =
        QueryQuotes.segments(input).flatMap { segment ->
            val runs = runs(segment.text)
            // An FTS4 phrase of symbols only matches no page.
            (if (segment.quoted) listOf(runs.flatten()) else runs)
                .filter { it.size == 1 || it.any { word -> word.any(TextNormalizer::isWordChar) } }
        }

    /**
     * The normalized query tokens [sanitize] builds its expression from, without
     * the FTS syntax. Flat: quotes act as plain separators here.
     */
    fun tokenize(input: String): List<String> = runs(input).flatten()

    /** The words of [input], grouped by what was typed without a space: `合同` is two
     *  words to the index but one phrase to the user. */
    // @spec SEARCH-QRY-016
    private fun runs(input: String): List<List<String>> =
        TextNormalizer.normalize(input.replace(SEPARATORS, " "))
            .split(WHITESPACE)
            .map { run -> run.split(TextNormalizer.GLUE).filter { it.isNotEmpty() } }
            .filter { it.isNotEmpty() }

    /** FTS metacharacters, `/`, and what ends a sentence: "visa?" is the word visa, not a
     *  name with a symbol in it like C++. */
    internal val SEPARATORS = Regex("""["*()^/?!;？！；]""")
    private val WHITESPACE = Regex("\\s+")
}
