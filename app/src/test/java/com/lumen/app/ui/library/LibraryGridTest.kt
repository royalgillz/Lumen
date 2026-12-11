package com.lumen.app.ui.library

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import com.lumen.app.data.db.entity.DocumentEntity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class LibraryGridTest {

    @get:Rule
    val rule = createComposeRule()

    // @spec LIB-GRID-003
    @Test
    fun turningThePhone_keepsTheDocumentsInView() {
        val documents = List(101) {
            DocumentEntity(id = it + 1L, uri = "content://docs/$it", filename = "file $it.pdf", treeUri = "content://docs")
        }
        var columns by mutableIntStateOf(2)
        val tester = StateRestorationTester(rule)
        tester.setContent {
            LazyColumn(Modifier.fillMaxSize().testTag("list")) {
                libraryDocumentsItems(
                    visibleDocuments = documents,
                    bookmarkCounts = emptyMap(),
                    customTitles = emptyMap(),
                    lastPages = emptyMap(),
                    bookmarkedOnly = false,
                    gridColumns = columns,
                    sortOrder = LibrarySortOrder.NAME,
                    onToggleBookmarkedOnly = {},
                    onToggleGrid = {},
                    onSetSortOrder = {},
                    onTapDocument = {},
                    onLongPressDocument = {},
                    onRetryDocument = {},
                )
            }
        }
        // Item 0 is the header; the last document ends a row that is not full.
        rule.onNodeWithTag("list").performScrollToIndex(101)
        rule.onNodeWithText("file 100.pdf").assertIsDisplayed()

        rule.onNodeWithTag("list").performScrollToIndex(61)
        rule.onNodeWithText("file 60.pdf").assertIsDisplayed()
        // The last document of the row at the top stays, so turning to and fro settles.
        for ((turned, stays) in listOf(5 to 61, 2 to 64, 5 to 65, 2 to 69, 5 to 69, 2 to 69)) {
            columns = turned
            tester.emulateSavedInstanceStateRestore()
            rule.onNodeWithText("file $stays.pdf").assertIsDisplayed()
        }
    }
}
