package com.lumen.app.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

/**
 * What a text field shows for [text], with a cursor that stays where it is when the phone is
 * turned, and stands behind a text that was not typed here, such as a recent search. A field
 * that is given only the text puts the cursor at its start in both cases.
 *
 * [text] must follow typing at once, or letters typed meanwhile are lost.
 */
// @spec SEARCH-UI-027
@Composable
fun rememberTextFieldValue(text: String): MutableState<TextFieldValue> {
    fun atEnd() = TextFieldValue(text, TextRange(text.length))
    val value = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(atEnd()) }
    if (value.value.text != text) value.value = atEnd()
    return value
}
