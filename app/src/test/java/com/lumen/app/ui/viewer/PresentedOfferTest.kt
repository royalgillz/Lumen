package com.lumen.app.ui.viewer

import com.lumen.app.data.fs.ExternalAccessOffer
import org.junit.Assert.assertEquals
import org.junit.Test

class PresentedOfferTest {

    // @spec LIB-EXT-021
    @Test
    fun everyOffer_isShownAsKeepingTheFile() {
        for (offer in ExternalAccessOffer.entries - ExternalAccessOffer.NONE) {
            assertEquals(ExternalAccessOffer.KEEP_FILE, presentedOffer(offer, locked = false))
        }
        assertEquals(ExternalAccessOffer.NONE, presentedOffer(ExternalAccessOffer.NONE, locked = false))
    }

    // @spec LIB-EXT-007
    @Test
    fun protectedPdf_getsNoOffer() {
        for (offer in ExternalAccessOffer.entries) {
            assertEquals(ExternalAccessOffer.NONE, presentedOffer(offer, locked = true))
        }
    }
}
