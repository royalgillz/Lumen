package com.lumen.app.ui.viewer

import android.graphics.RectF
import android.util.Patterns
import kotlin.math.max

/** Where a tap on a page leads. */
sealed interface LinkTarget {
    /** An address for another app. [ask]: the reader should see it before it opens. */
    data class Address(val uri: String, val ask: Boolean = false) : LinkTarget

    /** A place in this PDF; [y] in points from the top of the page, null for its top. */
    data class Page(val index: Int, val y: Float? = null) : LinkTarget

    /** Another file, which Lumen has no permission to look for. */
    data object OtherFile : LinkTarget

    /** Its destination does not exist, or could do more than open an address. */
    data object Dead : LinkTarget
}

private val SCHEME = Regex("^([a-z][a-z0-9+.-]+):", RegexOption.IGNORE_CASE)
private val WEB_HOST = Regex(
    """^(www\.[^\s/]+|([a-z0-9-]+\.)+(com|org|net|edu|gov|info))([/?#:]\S*)?$""", RegexOption.IGNORE_CASE,
)
internal val OPENS_AT_ONCE = setOf("http", "https", "mailto", "tel", "sms", "geo", "ftp")
private val NEVER_OPENED = setOf("content", "javascript", "data", "intent", "android-app")

/**
 * What the address of a link annotation, as MuPDF reports it, stands for; null when it is a
 * place in this PDF. MuPDF puts "file://" before an address without a scheme
 * ("www.example.com"), and reports a link to another file as "file:other.pdf#page=3".
 */
// @spec VIEW-LINK-001, VIEW-LINK-002, VIEW-LINK-003
internal fun linkTargetOf(uri: String): LinkTarget? {
    val address = uri.trim()
    val scheme = SCHEME.find(address)?.groupValues?.get(1)?.lowercase() ?: return null
    if (scheme == "file") {
        val rest = address.drop("file:".length).trimStart('/').trim()
        return when {
            rest.startsWith("#") -> null
            WEB_HOST.matches(rest) -> LinkTarget.Address("http://$rest")
            SCHEME.containsMatchIn(rest) && !rest.startsWith("file:", ignoreCase = true) -> linkTargetOf(rest)
            else -> LinkTarget.OtherFile
        }
    }
    return if (scheme in NEVER_OPENED) LinkTarget.Dead
    else LinkTarget.Address(address, ask = scheme !in OPENS_AT_ONCE)
}

/** The web or mail address that [word] of the page's text is, for pages that print one without
 *  making it a link. It may go on in the next line, so the reader sees it first. */
// @spec VIEW-LINK-004
internal fun printedAddress(word: String): LinkTarget.Address? {
    val around = "()<>[]{}\"'“”‘’«»,;:!?."
    var text = word.trimStart { it in around }
    // A bracket that the address itself opens belongs to it: ".../Mercury_(planet)".
    while (text.isNotEmpty() && text.last() in around &&
        !(text.last() == ')' && text.count { it == '(' } >= text.count { it == ')' })
    ) text = text.dropLast(1)
    val uri = when {
        Regex("""^https?://[^\s/]+\.\S+""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> text
        Regex("""^www\.[^\s/.]+\.\S+""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "http://$text"
        Patterns.EMAIL_ADDRESS.matcher(text).matches() -> "mailto:$text"
        else -> return null
    }
    return LinkTarget.Address(uri, ask = true)
}

/** The link at a point of the page: the smallest one that holds it, else the nearest within
 *  [reach]. A line of text is far thinner than a finger. */
// @spec VIEW-LINK-005
internal fun List<MuPdfPageRenderer.LinkInfo>.linkAt(x: Float, y: Float, reach: Float): MuPdfPageRenderer.LinkInfo? {
    fun distance(b: RectF): Float {
        val dx = max(0f, max(b.left - x, x - b.right))
        val dy = max(0f, max(b.top - y, y - b.bottom))
        return dx * dx + dy * dy
    }
    return filter { distance(it.bounds) == 0f }.minByOrNull { it.bounds.width() * it.bounds.height() }
        ?: minByOrNull { distance(it.bounds) }?.takeIf { distance(it.bounds) <= reach * reach }
}
