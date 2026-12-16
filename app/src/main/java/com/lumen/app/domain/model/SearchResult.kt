package com.lumen.app.domain.model

data class SearchResult(
    val lineId: Long,
    val docId: Long,
    val uri: String,
    val filename: String,
    // What the document is called on screen (customTitle > derivedTitle >
    // filename); filename stays for file operations and the caption.
    val displayTitle: String,
    // 0-indexed internally; display as pageNumber + 1
    val pageNumber: Int,
    val lineNumber: Int,
    // Plain snippet text — no markup; copy/share uses it verbatim.
    val snippet: String,
    // Match spans within [snippet]; bold/highlight styling is applied at render time.
    val snippetHighlights: List<IntRange> = emptyList(),
    val isOcr: Boolean,
    val folderName: String,
    val isFilenameMatch: Boolean = false,
    // True when the match is a bookmark note, not page content: [snippet] holds
    // the note text and [pageNumber] is the bookmark's page. UI badges on this.
    val isNoteMatch: Boolean = false,
    // 0-based rank of this match among matches on the same page, in reading order.
    // Lets the viewer open with the correct occurrence highlighted, not the first.
    val occurrenceOnPage: Int = 0,
    // Number of query-token hits on the page (0 for filename-only matches).
    val hitCount: Int = 0,
    // The same for all matching pages of the document, also those the list has no room for.
    val docHitCount: Int = 0,
    val docPageCount: Int = 0,
    // Set when the page has only some of the words.
    val someWords: SomeWords? = null,
)

/** [found] are the words of the query to look for on the page, [missing] those it does not have. */
data class SomeWords(val found: String, val missing: List<String>)
