package com.lumen.app.ui.common

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PickFolderTest {

    private fun intent(sdk: Int, start: Uri? = null) = Build.VERSION.SDK_INT.let { real ->
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        try {
            PickFolder().createIntent(ApplicationProvider.getApplicationContext<Context>(), start)
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", real)
        }
    }

    private fun startOf(sdk: Int, start: Uri? = null) =
        intent(sdk, start).extras?.get(DocumentsContract.EXTRA_INITIAL_URI)?.toString()

    // @spec LIB-QPK-003
    @Test
    fun `Android 8 and 9 start at the phone's storage, newer versions where Android likes`() {
        val storage = "content://com.android.externalstorage.documents/document/primary%3A"
        assertEquals(storage, startOf(26))
        assertEquals(storage, startOf(28))
        assertEquals(null, startOf(29))
        assertTrue(intent(28).getBooleanExtra("android.content.extra.SHOW_ADVANCED", false))
        assertFalse(intent(29).hasExtra("android.content.extra.SHOW_ADVANCED"))
    }

    // @spec LIB-QPK-002, LIB-QPK-003
    @Test
    fun `a known place wins`() {
        val downloads = Uri.parse(quickPickInitialUriString("primary:Download"))
        assertEquals(downloads.toString(), startOf(26, downloads))
        assertEquals(downloads.toString(), startOf(35, downloads))
    }
}
