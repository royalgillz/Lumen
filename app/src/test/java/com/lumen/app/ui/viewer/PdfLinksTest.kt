package com.lumen.app.ui.viewer

import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PdfLinksTest {

    // @spec VIEW-LINK-001
    @Test
    fun ordinaryAddresses_openAtOnce() {
        for (uri in listOf("https://a.org/x", "HTTP://a.org", "mailto:a@b.org", "tel:+1", "sms:+1", "geo:1,2")) {
            assertEquals(LinkTarget.Address(uri), linkTargetOf(uri))
        }
        assertEquals("an address any other app takes is shown first",
            LinkTarget.Address("whatsapp://send?text=x", ask = true), linkTargetOf("whatsapp://send?text=x"))
    }

    // MuPDF puts "file://" before an address written without its scheme.
    // @spec VIEW-LINK-001
    @Test
    fun aWebAddressWithoutItsScheme_isStillOne() {
        assertEquals(LinkTarget.Address("http://www.example.com"), linkTargetOf("file://www.example.com"))
        assertEquals(LinkTarget.Address("http://example.org/page?x=1"), linkTargetOf("file://example.org/page?x=1"))
        assertEquals(LinkTarget.Address("https://a.org"), linkTargetOf("file:// https://a.org"))
    }

    // @spec VIEW-LINK-002, VIEW-LINK-003
    @Test
    fun placesAndOtherFiles_areToldApart() {
        for (place in listOf("#page=3", "#nameddest=intro", "file:#page=3")) assertNull(place, linkTargetOf(place))
        for (file in listOf("file:other.pdf#page=3", "file:///sdcard/a.pdf", "file://notes.txt")) {
            assertEquals(file, LinkTarget.OtherFile, linkTargetOf(file))
        }
        for (uri in listOf("javascript:alert(1)", "content://x/y", "intent:#Intent;end", "file:javascript:x")) {
            assertEquals(uri, LinkTarget.Dead, linkTargetOf(uri))
        }
    }

    // @spec VIEW-LINK-004
    @Test
    fun printedAddresses_areFound_withoutThePunctuationAround() {
        fun address(word: String) = printedAddress(word)?.uri
        assertEquals("https://a.org/x", address("(https://a.org/x),"))
        assertEquals("http://www.example.com", address("www.example.com."))
        assertEquals("mailto:help@example.com", address("<help@example.com>;"))
        assertEquals("https://a.org/x", address("(https://a.org/x)."))
        assertEquals("mailto:help@example.com", address("help@example.com)."))
        for (word in listOf("https://en.wikipedia.org/wiki/Mercury_(planet)", "(https://en.wikipedia.org/wiki/Mercury_(planet)).")) {
            assertEquals("https://en.wikipedia.org/wiki/Mercury_(planet)", address(word))
        }
        for (word in listOf("e.g.", "www.", "3.14", "a@b", "report.pdf", "https://")) assertNull(word, address(word))
    }

    // @spec VIEW-LINK-005
    @Test
    fun theSmallestLinkUnderTheFinger_elseTheNearest() {
        fun link(page: Int, l: Float, t: Float, r: Float, b: Float) =
            MuPdfPageRenderer.LinkInfo(RectF(l, t, r, b), LinkTarget.Page(page))
        val links = listOf(link(1, 0f, 0f, 500f, 500f), link(2, 100f, 100f, 200f, 110f), link(3, 100f, 600f, 200f, 610f))
        fun at(x: Float, y: Float) = links.linkAt(x, y, reach = 8f)?.target
        assertEquals(LinkTarget.Page(2), at(150f, 105f))
        assertEquals(LinkTarget.Page(1), at(150f, 115f))
        assertEquals(LinkTarget.Page(3), at(150f, 595f))
        assertNull(at(150f, 580f))
    }
}
