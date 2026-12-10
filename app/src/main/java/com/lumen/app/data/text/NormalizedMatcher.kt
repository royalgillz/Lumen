package com.lumen.app.data.text

import com.lumen.app.data.db.FtsQuerySanitizer

/**
 * Locates query occurrences in *original* text with the same semantics the FTS
 * index uses: both read a text through [TextNormalizer], so they agree on where a
 * word starts and which characters count. A term is anchored there and extends to
 * the rest of the word. A phrase matches as ONE adjacent occurrence — a single
 * span — mirroring the FTS4 phrase term the sanitizer emits. Every user-visible
 * match — snippet spans, viewer highlight rects, in-document search — comes from
 * this matcher, so the surfaces agree.
 *
 * A symbol inside a word ("R&D", "C++") splits it into parts, and FTS4 extends
 * only the part its `*` touches: see [Term.exact].
 */
// @spec SEARCH-MATCH-001, SEARCH-MATCH-002, SEARCH-MATCH-003, SEARCH-MATCH-005, SEARCH-MATCH-006
object NormalizedMatcher {

    /**
     * One folded query term. An [exact] one must be a whole word of the text, the
     * rest may also be the start of a longer word. Exact are the parts of a word
     * with a symbol in it that a symbol follows, and its one-letter parts: "C++"
     * must not find every word that starts with c.
     */
    // @spec SEARCH-QRY-012
    data class Term(val text: String, val exact: Boolean)

    /**
     * Spans (indices into [original]) of every occurrence of every phrase of
     * [rawQuery], in document order. A span covers the full original-text
     * range of the matched characters, including deleted punctuation and
     * line-wrap hyphens the match crossed; a multi-word phrase yields one span
     * from its first word's start to its last word's matched end.
     */
    fun findMatches(original: String, rawQuery: String): List<IntRange> = findMatches(original, phrasesOf(rawQuery))

    fun findMatches(original: String, phrases: List<List<Term>>): List<IntRange> {
        if (phrases.isEmpty() || original.isEmpty()) return emptyList()
        val text = TextNormalizer.align(original)
        return phrases.flatMap { occurrences(text, it) }.distinct().sortedBy { it.first }
    }

    /**
     * True when every phrase of [rawQuery] occurs at least once in [original]
     * — the implicit-AND semantics of the MATCH expression, applied to text
     * that lives outside the FTS index (bookmark notes).
     */
    // @spec SEARCH-NOTE-001
    fun matchesAllPhrases(original: String, rawQuery: String): Boolean {
        val phrases = phrasesOf(rawQuery)
        if (phrases.isEmpty() || original.isEmpty()) return false
        val text = TextNormalizer.align(original)
        return phrases.all { occurrences(text, it).any() }
    }

    /** Phrases of [rawQuery] as FTS4 reads the MATCH expression: the parts of a lone word
     *  with a symbol in it are separate terms, inside a phrase they are further words. */
    fun phrasesOf(rawQuery: String): List<List<Term>> =
        FtsQuerySanitizer.parsePhrases(rawQuery).flatMap { phrase ->
            val terms = phrase.flatMap(::termsOf)
            if (phrase.size == 1) terms.map { listOf(it) } else listOf(terms)
        }.filter { it.isNotEmpty() }.distinct()

    /** Terms of [word], one word of a query as [FtsQuerySanitizer] returns it. */
    // @spec SEARCH-QRY-012
    fun termsOf(word: String): List<Term> {
        val pieces = word.split(SYMBOLS)
        val parts = pieces.filter { it.isNotEmpty() }
        return parts.mapIndexed { i, part ->
            Term(part, exact = pieces.size > 1 && (part.length == 1 || i < parts.lastIndex || pieces.last().isEmpty()))
        }
    }

    /**
     * Filename-lane phrase test: whether [tokens] appear adjacently in the
     * already-normalized [target]. The first token may start mid-word (the
     * filename lane's contains semantics, SEARCH-QRY-004); each later token must
     * start the immediately following word.
     */
    // @spec SEARCH-QRY-011
    fun containsAdjacent(target: String, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return false
        if (tokens.size == 1) return target.contains(tokens[0])
        val gap = "[^\\s${TextNormalizer.GLUE}]*[\\s${TextNormalizer.GLUE}]+"
        return Regex(tokens.joinToString(gap) { Regex.escape(it) }).containsMatchIn(target)
    }

    // A phrase starts only at whole words: the later parts of joined words are indexed
    // apart from the words around them.
    private fun occurrences(text: TextNormalizer.Aligned, phrase: List<Term>): Sequence<IntRange> =
        text.starts.indices.asSequence()
            .filter { phrase.size == 1 || text.starts[it].isWord }
            .mapNotNull { first ->
                val end = matchEnd(text, first, phrase)
                if (end < 0) null else text.from[text.starts[first].at]..text.to[end]
            }

    /** Index in the normalized text of the last character of [phrase] matched from the
     *  start numbered [first], or -1. */
    private fun matchEnd(text: TextNormalizer.Aligned, first: Int, phrase: List<Term>): Int {
        var start = first
        var end = -1
        for ((i, term) in phrase.withIndex()) {
            if (i > 0) {
                do start++ while (start < text.starts.size && !text.starts[start].isWord)
                if (start == text.starts.size) return -1
            }
            val at = text.starts[start].at
            if (!text.text.startsWith(term.text, at)) return -1
            end = at + term.text.length
            if (term.exact && end < text.text.length && TextNormalizer.isWordChar(text.text[end])) return -1
        }
        return end - 1
    }

    /** Every ASCII character that is not part of a (folded) word. */
    private val SYMBOLS = Regex("[\\x00-/:-`\\{-\\x7F]+")
}
