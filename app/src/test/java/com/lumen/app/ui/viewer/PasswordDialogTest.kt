package com.lumen.app.ui.viewer

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PasswordDialogTest {

    @get:Rule
    val rule = createComposeRule()

    // @spec VIEW-LOCK-002
    @Test
    fun thePassword_isHidden_keptFromTheKeyboard_andSubmittedByItsGoKey() {
        val submitted = mutableListOf<String>()
        rule.setContent { PasswordDialog(wrongPassword = true, onSubmit = { submitted += it }, onDismiss = {}) }
        rule.onNodeWithText("Incorrect password. Try again.").assertExists()
        val field = rule.onNode(hasSetTextAction())
        field.performTextInput("Secret7")
        fun shown() = field.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text
        assertEquals("•••••••", shown())

        val view = (field.fetchSemanticsNode().root as ViewRootForTest).view
        val editor = EditorInfo().also { info -> rule.runOnIdle { view.onCreateInputConnection(info) } }
        assertEquals(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            editor.inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION),
        )

        rule.onNodeWithContentDescription("Show password").performClick()
        assertEquals("Secret7", shown())
        field.performImeAction()
        assertEquals(listOf("Secret7"), submitted)
    }
}
