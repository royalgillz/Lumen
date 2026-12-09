package com.lumen.app

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.ComponentName
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExternalPdfIntentTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    // @spec NAV-020
    @Test
    fun anyOneSourceSayingPdf_isEnough() {
        val opaque = "content://mail/attachments/123"
        assertTrue(looksLikePdf("application/pdf", null, opaque))
        assertTrue(looksLikePdf("application/pdf", "application/octet-stream", opaque))
        assertTrue(looksLikePdf(null, "application/PDF", opaque))
        assertTrue(looksLikePdf(null, null, "content://files/Report.PDF"))
        assertFalse(looksLikePdf(null, "application/octet-stream", opaque))
        assertFalse(looksLikePdf("text/plain", null, opaque))
    }

    // @spec NAV-020
    @Test
    fun onlyFilesLumenCanRead_areOffered() {
        fun handler(uri: String) = context.packageManager.resolveActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), "application/pdf").setPackage(context.packageName),
            0,
        )
        assertNotNull(handler("content://mail/attachments/123"))
        assertNull(handler("file:///sdcard/Download/a.pdf"))
    }

    // @spec NAV-018
    @Test
    fun launches_reuseTheOpenScreen() {
        val info = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, info.launchMode)
    }
}
