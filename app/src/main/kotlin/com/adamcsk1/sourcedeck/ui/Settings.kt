package com.adamcsk1.sourcedeck.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.adamcsk1.sourcedeck.control.*

private enum class Page { SETTINGS, HOME, INPUTS, CUSTOMIZE, FORGET }

@Composable
fun Settings(state: DeckState, deck: Deck, close: () -> Unit) {
    val first = state.inputs.firstOrNull() ?: return NoPorts(state, deck)
    var page by remember(state.inputs) { mutableStateOf(Page.SETTINGS) }
    var selected by remember(state.inputs) { mutableStateOf(first) }
    fun back() {
        when (page) {
            Page.SETTINGS -> close()
            Page.CUSTOMIZE -> page = Page.INPUTS
            else -> page = Page.SETTINGS
        }
    }
    BackHandler { back() }
    val wide = Modifier.fillMaxWidth()
    when (page) {
        Page.SETTINGS -> SplitScreen(
            "Settings",
            if (state.storageFailure == StorageFailure.SAVE) "Changes could not be saved on this Fire TV."
            else "Your LG TV is connected. Changes are saved on this Fire TV.",
            extra = { Caption("LG webOS  ·  ${state.profile.address}", Mint) },
        ) {
            val port = state.inputs.find { it.id == state.home }?.port
            if (state.storageFailure == StorageFailure.SAVE) Action("Retry save", wide, onClick = deck::retrySave)
            Action("Fire TV input", wide.initialFocus(), value = port) { page = Page.HOME }
            Action("Source names & icons", wide) { page = Page.INPUTS }
            Action("Show disconnected", wide, value = if (state.profile.showDisconnected) "On" else "Off") {
                deck.toggleDisconnected()
            }
            Action("Refresh sources", wide) {
                close()
                deck.connect(state.profile.address)
            }
            Action("Change TV address", wide) {
                close()
                deck.editConnection()
            }
            Action("Pair again", wide) {
                close()
                deck.connect(state.profile.address, pairAgain = true)
            }
            if (state.canForget) Action("Forget TV", wide) { page = Page.FORGET }
        }
        Page.HOME -> HomePicker(state) { deck.chooseHome(it); back() }
        Page.INPUTS -> SplitScreen("Source names & icons", "Choose an input to customize its card on this Fire TV.") {
            state.inputs.forEach { input ->
                Action(input.port, wide.initialFocus(selected.id == input.id), value = state.title(input)) {
                    selected = input
                    page = Page.CUSTOMIZE
                }
            }
        }
        Page.CUSTOMIZE -> EditSource(selected, state) {
            deck.customize(selected.id, it)
            back()
        }
        Page.FORGET -> ForgetConfirmation(state, deck, cancel = ::back)
    }
}

@Composable
fun ForgetConfirmation(state: DeckState, deck: Deck, failed: Boolean = false, cancel: () -> Unit) {
    BackHandler { cancel() }
    if (state.wakeProtected) {
        return SplitScreen("Wake the TV first", "Use Screen On in the other SourceDeck window before removing this pairing.") {
            Action("Cancel", Modifier.fillMaxWidth().initialFocus(), onClick = cancel)
        }
    }
    SplitScreen(
        "Forget this TV?",
        if (failed) "The saved profile could not be removed. Your pairing may still be on this Fire TV."
        else "This removes pairing, the return port and custom cards from this Fire TV.",
        extra = { state.savedAddress?.let { Caption("Saved LG TV  ·  $it", Mint) } },
    ) {
        Action("Cancel", Modifier.fillMaxWidth().initialFocus(), onClick = cancel)
        Action(if (failed) "Retry deletion" else "Forget TV", Modifier.fillMaxWidth()) { deck.forget(state.savedAddress) }
    }
}

@Composable
private fun EditSource(input: Input, state: DeckState, save: (Customization) -> Unit) {
    val stored = state.profile.custom[input.id]
    var name by remember { mutableStateOf(stored?.name.orEmpty()) }
    var icon by remember { mutableStateOf(stored?.icon) }
    val draft = Customization(name, icon)
    val preview = input.icon(state.home, draft)
    SplitScreen(
        input.port, "Enter a custom name or leave it blank to use the original. Press OK on Icon to cycle through designs.",
        extra = {
            Image(painterResource(preview.art), null, Modifier.size(64.dp))
            Caption(input.title(state.home, draft), Mint)
        },
    ) {
        val wide = Modifier.fillMaxWidth()
        val focus = LocalFocusManager.current
        var editing by remember { mutableStateOf(false) }
        BasicTextField(
            value = name, onValueChange = { name = it.take(40) }, singleLine = true,
            textStyle = TextStyle(color = Color.White, fontSize = 16.sp), cursorBrush = SolidColor(Mint),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Down) }),
            modifier = wide.onFocusChanged { editing = it.isFocused }
                .semantics { contentDescription = "Custom name" }
                .border(if (editing) 2.dp else 1.dp, if (editing) Mint else Mist, RoundedCornerShape(12.dp))
                .padding(14.dp),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (name.isBlank()) Text("Custom name", color = Mist, fontSize = 16.sp)
                    field()
                }
            },
        )
        Action("Icon", wide.initialFocus(), value = icon?.title ?: "Automatic") {
            icon = Device.entries.getOrNull((icon?.ordinal ?: -1) + 1)
        }
        Action("Save", wide, primary = true) { save(draft) }
        Action("Reset to default", wide) { save(Customization()) }
    }
}
