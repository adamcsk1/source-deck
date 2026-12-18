package com.adamcsk1.sourcedeck.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Text
import com.adamcsk1.sourcedeck.control.*

@Composable
private fun Modifier.freshSelect(): Modifier {
    val guard = remember { SelectGuard() }
    return onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A -> guard.consume(event.action == KeyEvent.ACTION_DOWN, event.repeatCount > 0)
            else -> false
        }
    }
}

@Composable
fun SourceDeck(deck: Deck) {
    val state by deck.state.collectAsState()
    var settings by remember { mutableStateOf(false) }
    val connecting = state.phase == Phase.CONNECTING || state.phase == Phase.PAIRING
    BackHandler(connecting && state.away == null) { deck.editConnection() }
    Box(
        Modifier.fillMaxSize().freshSelect().background(
            Brush.linearGradient(listOf(Color(0xFF11243B), Ink, Color(0xFF080C18))),
        ),
    ) {
        when {
            state.phase == Phase.SETUP -> AddressScreen(state) { deck.connect(it) }
            state.phase != Phase.READY && state.away == null -> ConnectionScreen(state, deck)
            settings -> Settings(state, deck) { settings = false }
            state.home == null && state.away == null -> {
                if (state.inputs.any { it.hdmi }) HomePicker(state, deck::chooseHome)
                else NoPorts(state, deck)
            }
            else -> Sources(state, { settings = true }, deck::select)
        }
        if (state.away != null) {
            ReturnDialog(state, deck::returnToFireTV, deck::cancelReturn)
        }
    }
}

@Composable
private fun ReturnDialog(state: DeckState, onReturn: () -> Unit, cancel: () -> Unit) {
    val view = LocalView.current
    DisposableEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    val target = state.inputs.find { it.id == state.away }
    val device = target?.let(state::icon) ?: Device.INPUT
    Dialog(onDismissRequest = cancel) {
        Column(
            Modifier.width(420.dp).freshSelect().background(
                Brush.verticalGradient(listOf(lerp(Panel, device.accent, 0.85f), Panel, Ink)),
                RoundedCornerShape(24.dp),
            ).padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Image(painterResource(device.art), null, Modifier.size(60.dp))
            Text(
                target?.let(state::title) ?: "External input", fontSize = 24.sp, maxLines = 2,
                fontWeight = FontWeight.Bold, color = Color.White, textAlign = TextAlign.Center,
            )
            Text(
                state.problem?.message() ?: "Press OK on your Fire TV remote to switch back, even while another input is on screen.",
                color = if (state.problem == null) Color.White else Warning,
                textAlign = TextAlign.Center, fontSize = 15.sp, lineHeight = 21.sp,
            )
            Action("Return to Fire TV", Modifier.fillMaxWidth().initialFocus(), primary = true, onClick = onReturn)
            Action("Cancel", Modifier.fillMaxWidth(), onClick = cancel)
        }
    }
}
