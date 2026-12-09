package com.lumen.app.ui.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

// @spec VIEW-FAIL-001
class OpenFailureTest {

    @Test
    fun libraryErrorText_neverReachesTheReader() {
        for (raw in listOf("no objects found", "cannot find version marker", "syntax error in content stream")) {
            val failure = openFailure(RuntimeException(raw))
            assertEquals("This PDF looks damaged and can't be opened.", failure.message)
            assertFalse(failure.canRetry)
        }
        assertEquals("This PDF looks damaged and can't be opened.", openFailure(null).message)
    }

    @Test
    fun failuresThatMayPass_offerARetry() {
        assertTrue(openFailure(IOException("read failed: EIO (I/O error)")).canRetry)
        assertTrue(openFailure(RuntimeException("java.io.IOException: read failed")).canRetry)
        assertTrue(openFailure(FileNotFoundException("Provider returned no descriptor")).canRetry)
        assertTrue(openFailure(OutOfMemoryError()).canRetry)
    }

    @Test
    fun failuresARetryCannotFix_offerNone() {
        assertFalse(openFailure(SecurityException("Permission Denial: reading provider")).canRetry)
        val pipe = openFailure(RuntimeException("java.io.IOException: Illegal seek"))
        assertFalse(pipe.canRetry)
        assertTrue(pipe.message.contains("Save it to your device"))
    }
}
