package com.lumen.app.ui.library

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.lumen.app.data.db.entity.ExternalOpenEntity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class OtherAppsSectionTest {

    @get:Rule
    val rule = createComposeRule()

    private val pdf = ExternalOpenEntity("content://mail/1", "invoice.pdf", lastOpenedAt = 1, persisted = true)

    // @spec LIB-OTH-001, LIB-OTH-002, LIB-OTH-003
    @Test
    fun section_showsOnceThereIsAPdf_andOpensOrRemovesIt() {
        var pdfs by mutableStateOf(emptyList<ExternalOpenEntity>())
        var selected by mutableStateOf(false)
        val opened = mutableListOf<String>()
        rule.setContent {
            LazyColumn {
                val shown = otherAppsItems(
                    pdfs, selected, customTitles = emptyMap(),
                    onSelect = { selected = it },
                    onOpen = { opened += it.docUri },
                    onRemove = { pdfs = pdfs - it },
                )
                if (!shown) item { Text("the library") }
            }
        }
        rule.onNodeWithText("Your folders").assertDoesNotExist()

        pdfs = listOf(pdf)
        rule.onNodeWithText("the library").assertIsDisplayed()
        rule.onNodeWithText("invoice.pdf").assertDoesNotExist()

        rule.onNodeWithText("Other apps (1)").performClick()
        rule.onNodeWithText("the library").assertDoesNotExist()
        rule.onNodeWithText("invoice.pdf").performClick()
        assertEquals(listOf("content://mail/1"), opened)

        // The last one leaves: back to the library, although the section is still selected.
        rule.onNodeWithText("invoice.pdf").performTouchInput { longClick() }
        rule.onNodeWithText("Remove from Lumen").performClick()
        rule.onNodeWithText("the library").assertIsDisplayed()
        rule.onNodeWithText("Your folders").assertDoesNotExist()
    }
}
