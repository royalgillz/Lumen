package com.lumen.app.domain.model

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Hand-off channel for search requests arriving from launcher surfaces
 * (static shortcut, widget, ACTION_PROCESS_TEXT): MainActivity submits, and the
 * search screen that is shown applies the request. Requests are never cleared:
 * the screen remembers the id it handled, and a freshness window keeps a screen
 * that appears much later (process restore, a Lumen left behind another app) from
 * acting on an old one.
 */
object PendingSearch {
    data class Request(val query: String, val id: Long, val elapsedAt: Long)

    /** Ids must be unique across process restarts — a restored consumer's
     *  saved last-handled id must never collide with a fresh submission. */
    private val counter = AtomicLong(System.currentTimeMillis())
    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    /** [query] may be empty — that means "open search, ready to type". */
    fun submit(query: String) {
        _request.value = Request(query, counter.incrementAndGet(), SystemClock.elapsedRealtime())
    }

    /** True while the request is recent enough to act on. */
    fun isFresh(request: Request, now: Long = SystemClock.elapsedRealtime()): Boolean =
        now - request.elapsedAt <= FRESHNESS_WINDOW_MS

    private const val FRESHNESS_WINDOW_MS = 5_000L
}
