package com.lumen.app.ui.library

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import com.lumen.app.data.db.dao.FolderStatsRow
import com.lumen.app.data.db.entity.DocumentEntity
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The library card and the rename dialog with TalkBack and with large text. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class IndexHealthCardTest {

    @get:Rule
    val rule = createComposeRule()

    private val done = mutableListOf<String>()

    private fun showCard(fontScale: Float) = rule.setContent {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
            IndexHealthCard(
                documents = listOf(
                    DocumentEntity(id = 1, uri = "content://d/1", filename = "good.pdf", status = DocumentEntity.STATUS_INDEXED),
                    DocumentEntity(id = 2, uri = "content://d/2", filename = "bad.pdf", status = DocumentEntity.STATUS_ERROR),
                    DocumentEntity(id = 3, uri = "content://d/3", filename = "locked.pdf", status = DocumentEntity.STATUS_ENCRYPTED),
                ),
                folderStats = MutableStateFlow(listOf(FolderStatsRow("", files = 3, pages = 9, ocrPages = 0))),
                onReindexFolder = { done += "reindex" },
                onOpenDocument = { done += "open ${it.filename}" },
                onRetryDocument = { done += "retry ${it.filename}" },
            )
        }
    }

    // @spec LIB-HLTH-007
    @Test
    fun everyButtonOfTheCard_isOneOfItsOwn_andSaysWhatItIsFor() {
        showCard(fontScale = 1f)
        // One that only needs a password is not counted as failed.
        // @spec LIB-CNT-001
        rule.onNodeWithText("3 documents · 1 indexed · 1 locked · 1 failed").assertIsDisplayed()
        rule.onNodeWithContentDescription("Expand index details").performClick()
        for (name in listOf("Re-index Documents", "Retry bad.pdf", "Enter password for locked.pdf")) {
            rule.onNodeWithContentDescription(name).assertHasClickAction().performClick()
        }
        assertEquals(listOf("reindex", "retry bad.pdf", "open locked.pdf"), done)
        rule.onNodeWithText("bad.pdf").performClick()
        rule.onNodeWithContentDescription("Retry bad.pdf").assertIsDisplayed()
    }

    // @spec LIB-HLTH-007
    @Test
    fun withLargeText_theFileNameKeepsItsRoom() {
        showCard(fontScale = 2f)
        rule.onNodeWithContentDescription("Expand index details").performClick()
        val name = rule.onNodeWithText("locked.pdf").getUnclippedBoundsInRoot()
        val button = rule.onNodeWithContentDescription("Enter password for locked.pdf").getUnclippedBoundsInRoot()
        assertTrue("$name / $button", button.top >= name.bottom)
    }

    // @spec LIB-REN-017
    @Test
    fun aFileNameThatCannotBe_saysWhy() {
        rule.setContent {
            RenameDocumentDialog(
                currentTitle = "Report",
                hasCustomTitle = false,
                onSave = {},
                onDismiss = {},
                fileRename = FileRenameUi(LibraryViewModel.FileRenameGate.Ready, inFlight = false, onRenameFile = {}, onRequestWriteGrant = {}),
            )
        }
        rule.onNodeWithText("Also rename the file on device").performClick()
        rule.onNodeWithText("Renames the actual PDF on your phone.").assertIsDisplayed()
        rule.onNodeWithText("Report").performTextReplacement("a/b")
        rule.onNodeWithText("A file name can't be empty or contain / or \\.").assertIsDisplayed()
        rule.onNodeWithText("Save").assertIsNotEnabled()
    }
}
