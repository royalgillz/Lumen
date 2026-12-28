package com.lumen.app.domain.model

import com.lumen.app.ui.common.quantity

/**
 * The canonical count model: one status-bucketed query over `documents` feeds
 * every displayed count. Invariant: total = indexed + locked + failed + pending.
 * Displayed together, buckets read as one sentence so the relationship is
 * explicit — never as disconnected tiles the user must reconcile.
 */
// @spec LIB-CNT-001, LIB-CNT-002, LIB-CNT-003, LIB-CNT-004
data class LibraryCounts(
    val total: Int,
    val indexed: Int,
    /** Needs a password. Nothing is wrong with it, so it is not [failed]. */
    val locked: Int,
    val failed: Int,
    val pending: Int,
) {
    /**
     * "313 documents · 311 indexed · 1 locked · 1 failed" — zero buckets omitted;
     * "313 documents · all indexed" when all of them are;
     * null when the library is empty (the empty state replaces the sentence).
     */
    fun summarySentence(): String? {
        if (total == 0) return null
        val parts = mutableListOf(quantity(total, "document"))
        if (locked == 0 && failed == 0 && pending == 0) {
            parts.add("all indexed")
        } else {
            parts.add("$indexed indexed")
            if (locked > 0) parts.add("$locked locked")
            if (failed > 0) parts.add("$failed failed")
            if (pending > 0) parts.add("$pending pending")
        }
        return parts.joinToString(" · ")
    }
}

/**
 * The index-health card's line about PDFs that are locked or failed: names the
 * cause when they all share one ("1 file needs a password"), goes generic when causes
 * mix ("3 files need attention"), and is absent when there are none.
 */
// @spec LIB-HLTH-002
fun indexWarningLine(encryptedCount: Int, errorCount: Int): String? = when {
    encryptedCount == 0 && errorCount == 0 -> null
    errorCount == 0 ->
        "${quantity(encryptedCount, "file")} ${if (encryptedCount == 1) "needs" else "need"} a password"
    encryptedCount == 0 -> "${quantity(errorCount, "file")} failed to index"
    // Mixed causes imply at least two files, so the verb is always plural.
    else -> "${quantity(encryptedCount + errorCount, "file")} need attention"
}
