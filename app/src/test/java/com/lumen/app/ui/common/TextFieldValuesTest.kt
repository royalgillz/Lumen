package com.lumen.app.ui.common

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TextFieldValuesTest {

    @get:Rule
    val rule = createComposeRule()

    private var text by mutableStateOf("")

    // @spec SEARCH-UI-027
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun typingGoesOn_whereTheCursorBelongs() {
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            var value by rememberTextFieldValue(text)
            BasicTextField(value, onValueChange = { value = it; text = it.text })
        }
        val field = rule.onNode(hasSetTextAction())

        rule.runOnIdle { text = "claim" }
        field.performTextInput(" 2026")
        assertEquals("behind a text that was not typed", "claim 2026", text)

        restoration.emulateSavedInstanceStateRestore()
        field.performTextInput("7")
        assertEquals("behind the text after a turn", "claim 20267", text)

        field.performTextInputSelection(TextRange(5))
        restoration.emulateSavedInstanceStateRestore()
        field.performTextInput("s")
        assertEquals("in the middle after a turn", "claims 20267", text)
    }

    // The way the Search field does it: the text goes through the ViewModel.
    // @spec SEARCH-UI-027
    @Test
    fun lettersTypedBetweenTwoFrames_areKept() {
        val query = MutableStateFlow("")
        rule.setContent {
            val shown by query.collectAsState(Dispatchers.Main.immediate)
            var value by rememberTextFieldValue(shown)
            BasicTextField(value, onValueChange = { value = it; query.value = it.text })
        }
        val field = rule.onNode(hasSetTextAction())
        field.performTextInput("a")
        rule.mainClock.autoAdvance = false
        for (letters in listOf("b", "c", "d", "e", "f")) field.performTextInput(letters)
        rule.mainClock.advanceTimeByFrame()
        for (letters in listOf("g", "h", "i")) field.performTextInput(letters)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals("abcdefghi", query.value)
        field.assertTextEquals("abcdefghi")
    }
}
