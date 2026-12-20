package com.lumen.app.ui.search

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.work.WorkInfo
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.worker.waitingBecause
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "xxhdpi")
class LanternTest {

    @get:Rule
    val rule = createComposeRule()

    // @spec SEARCH-STAT-001
    @Test
    fun everyLook_looksAndSoundsDifferent() {
        lateinit var screen: View
        rule.setContent {
            screen = LocalView.current
            Row { LanternLook.entries.forEach { StatusLogo(it, { 5 to 10 }, onClick = {}) } }
        }
        val looks = rule.onAllNodesWithContentDescription("Index status")
        rule.waitForIdle()
        val shown = rule.runOnUiThread {
            Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888).also { screen.draw(Canvas(it)) }
        }
        val pictures = LanternLook.entries.mapIndexed { i, look ->
            looks[i].assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, look.spoken))
            val at = looks[i].fetchSemanticsNode().boundsInRoot
            val (width, height) = at.width.toInt() to at.height.toInt()
            IntArray(width * height).also {
                shown.getPixels(it, 0, width, at.left.toInt(), at.top.toInt(), width, height)
            }.toList()
        }
        assertEquals(LanternLook.entries.size, pictures.toSet().size)
    }

    // @spec SEARCH-STAT-009
    @Test
    fun theReasonForWaiting_isTheOneAndroidGives() {
        val waits = WorkInfo(
            UUID.randomUUID(), WorkInfo.State.ENQUEUED, emptySet(),
            runAttemptCount = 1, stopReason = WorkInfo.STOP_REASON_QUOTA,
        )
        assertEquals(WorkInfo.STOP_REASON_QUOTA, listOf(waits).waitingBecause())
    }

    // @spec SEARCH-STAT-010
    @Test
    fun theProblemLine_opensTheList_withItsActions() {
        val done = mutableListOf<String>()
        rule.setContent {
            Column {
                ProblemsButton(
                    documents = listOf(
                        DocumentEntity(id = 1, uri = "content://d/1", filename = "good.pdf", status = DocumentEntity.STATUS_INDEXED),
                        DocumentEntity(id = 2, uri = "content://d/2", filename = "bad.pdf", status = DocumentEntity.STATUS_ERROR),
                        DocumentEntity(id = 3, uri = "content://d/3", filename = "locked.pdf", status = DocumentEntity.STATUS_ENCRYPTED),
                    ),
                    onOpenDocument = { done += "open ${it.filename}" },
                    onRetryDocument = { done += "retry ${it.filename}" },
                )
            }
        }
        rule.onNodeWithText("bad.pdf").assertDoesNotExist()
        rule.onNodeWithText("2 files need attention").performClick()
        rule.onNodeWithText("good.pdf").assertDoesNotExist()
        rule.onNodeWithContentDescription("Retry bad.pdf").performClick()
        rule.onNodeWithContentDescription("Enter password for locked.pdf").performClick()
        assertEquals(listOf("retry bad.pdf", "open locked.pdf"), done)
    }
}
