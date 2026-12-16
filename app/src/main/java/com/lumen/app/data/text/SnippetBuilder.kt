package com.lumen.app.data.text

/** Plain snippet text plus highlight ranges into it. Markup is applied at
 *  render time; copy/share uses [text] as-is. */
data class Snippet(val text: String, val highlights: List<IntRange>)

/**
 * Builds result snippets from original page text (never normalized text),
 * windowing ~18 words around the first matched span with ellipses. Replaces
 * SQL `snippet()`, which after the textNorm migration would display normalized
 * text ("80211" where the page says "802.11").
 */
// @spec SEARCH-SNIP-001, SEARCH-SNIP-002, SEARCH-SNIP-005, SEARCH-MATCH-004
object SnippetBuilder {

    private const val ELLIPSIS = "…"

    /** Most characters shown before the match: a row has two short lines, and in
     *  text without spaces one "word" is a whole line. */
    private const val MAX_LEAD = 30

    private const val WINDOW_WORDS = 18

    /** How much of a page is read first. */
    private const val HEAD = 1_000

    /**
     * The snippet around the first match of [phrases] in [original]. Matching costs time for
     * every character, and 200 pages wait for it in a search; the first match is mostly near
     * the top, so the rest of the page is read only when it is not.
     */
    // @spec SEARCH-SNIP-006
    fun of(original: String, phrases: List<List<NormalizedMatcher.Term>>): Snippet {
        if (original.length > HEAD) {
            val head = original.take(HEAD).dropLastWhile { !it.isWhitespace() }
            val spans = NormalizedMatcher.findMatches(head, phrases)
            // Enough words behind the match that neither the window nor a match in it is cut.
            if (spans.isNotEmpty() && wordRanges(head).count { it.first > spans[0].first } > 2 * WINDOW_WORDS) {
                return build(head, spans)
            }
        }
        return build(original, NormalizedMatcher.findMatches(original, phrases))
    }

    /**
     * Windows around the first of [spans] (indices into [original]). With no
     * spans — FTS matched but the matcher found nothing (SEARCH-MATCH-004) —
     * returns a start-of-page window with no highlights; never signals "drop
     * the row". The window can be put around another of the spans, [around].
     */
    fun build(
        original: String,
        spans: List<IntRange>,
        windowWords: Int = WINDOW_WORDS,
        around: IntRange? = spans.minByOrNull { it.first },
    ): Snippet {
        val words = wordRanges(original)
        if (words.isEmpty()) return Snippet("", emptyList())

        val sorted = mergeOverlapping(spans)
        var startWord: Int
        var endWord: Int
        if (around == null) {
            startWord = 0
            endWord = minOf(words.lastIndex, windowWords - 1)
        } else {
            val anchor = words.indexOfFirst { it.last >= around.first }
                .let { if (it < 0) words.lastIndex else it }
            val half = (windowWords - 1) / 2
            startWord = anchor - half
            endWord = anchor + half
            if (startWord < 0) {
                endWord -= startWord
                startWord = 0
            }
            if (endWord > words.lastIndex) {
                startWord -= endWord - words.lastIndex
                endWord = words.lastIndex
            }
            startWord = startWord.coerceAtLeast(0)
        }

        val from = around?.let { trimLead(original, words[startWord].first, it.first) }
            ?: words[startWord].first
        val to = words[endWord].last
        val prefix = if (from > 0) ELLIPSIS else ""
        val suffix = if (to < original.length - 1) ELLIPSIS else ""
        // One space for each line break or tab, so highlight positions stay valid.
        val body = original.substring(from, to + 1).map { if (it.isWhitespace()) ' ' else it }.joinToString("")
        val text = prefix + body + suffix

        val offset = prefix.length - from
        val highlights = sorted.mapNotNull { span ->
            val s = maxOf(span.first, from)
            val e = minOf(span.last, to)
            if (s <= e) (s + offset)..(e + offset) else null
        }
        return Snippet(text, highlights)
    }

    /** Moves the window start [from] to within [MAX_LEAD] characters of [match]:
     *  to the next word if there is one, else into the unbroken text. */
    // @spec SEARCH-SNIP-005
    private fun trimLead(original: String, from: Int, match: Int): Int {
        val earliest = match - MAX_LEAD
        if (from >= earliest) return from
        return (earliest..match).firstOrNull { original[it - 1].isWhitespace() && !original[it].isWhitespace() }
            ?: if (original[earliest].isLowSurrogate()) earliest + 1 else earliest
    }

    /** Sorts spans and merges overlapping/contained ones (a query token that is
     *  a prefix of another matches the same word twice) so no character is
     *  highlighted — and at render time re-emitted — more than once. Adjacent
     *  but disjoint spans stay separate occurrences. */
    // @spec SEARCH-SNIP-004
    private fun mergeOverlapping(spans: List<IntRange>): List<IntRange> {
        if (spans.size < 2) return spans
        val sorted = spans.sortedWith(compareBy({ it.first }, { it.last }))
        val merged = mutableListOf(sorted[0])
        for (span in sorted.subList(1, sorted.size)) {
            val last = merged.last()
            if (span.first <= last.last) {
                if (span.last > last.last) merged[merged.lastIndex] = last.first..span.last
            } else {
                merged.add(span)
            }
        }
        return merged
    }

    /** Ranges of whitespace-delimited words. */
    private fun wordRanges(s: String): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var start = -1
        for (i in s.indices) {
            if (s[i].isWhitespace()) {
                if (start >= 0) ranges.add(start until i)
                start = -1
            } else if (start < 0) {
                start = i
            }
        }
        if (start >= 0) ranges.add(start until s.length)
        return ranges.map { it.first..it.last }
    }
}
