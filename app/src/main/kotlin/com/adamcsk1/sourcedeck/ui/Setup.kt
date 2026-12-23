package com.adamcsk1.sourcedeck.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.tv.material3.Text
import com.adamcsk1.sourcedeck.control.*

@Composable
fun SplitScreen(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    extra: @Composable ColumnScope.() -> Unit = {},
    controls: @Composable ColumnScope.() -> Unit,
) {
    Row(
        modifier.fillMaxSize().padding(horizontal = 60.dp, vertical = 30.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(64.dp),
    ) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Brand()
            Heading(title)
            Caption(description)
            extra()
        }
        val shape = RoundedCornerShape(16.dp)
        Column(
            Modifier.weight(1.05f).background(Panel, shape)
                .border(1.dp, Chalk.copy(alpha = 0.1f), shape)
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) { controls() }
    }
}

@Composable
fun NetworkAccess(denied: Boolean, request: () -> Unit, settings: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(Ink).verticalScroll(rememberScrollState()).padding(36.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Brand()
        Heading("Local network access")
        Caption(
            if (denied) "Access was denied. Try again or allow Nearby devices in App settings."
            else "Allow Nearby devices so SourceDeck can connect to your LG TV on this network.",
        )
        Action("Allow access", Modifier.initialFocus(), primary = true, onClick = request)
        Action("App settings", onClick = settings)
    }
}

@Composable
fun AddressScreen(state: DeckState, connect: (String) -> Unit) {
    var ip by remember { mutableStateOf(state.address) }
    var error by remember(state.problem) { mutableStateOf(state.problem) }
    fun type(key: Char) {
        error = null
        ip = editAddress(ip, key)
    }
    SplitScreen(
        title = "Connect your LG TV",
        description = "Enter the TV’s IP address. You’ll find it in the network settings on your LG TV. Both devices must be on the same local network.",
        modifier = Modifier.onPreviewKeyEvent {
            val event = it.nativeKeyEvent
            val key = when (event.keyCode) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> '0' + (event.keyCode - KeyEvent.KEYCODE_0)
                KeyEvent.KEYCODE_PERIOD -> '.'
                KeyEvent.KEYCODE_DEL -> '\b'
                else -> return@onPreviewKeyEvent false
            }
            if (event.action == KeyEvent.ACTION_DOWN) type(key)
            true
        },
        extra = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("TV IP ADDRESS", fontSize = 12.sp, letterSpacing = 1.5.sp, color = Mist)
                Text(
                    ip.ifEmpty { "192.168.1.20" }, color = if (ip.isEmpty()) Mist.copy(alpha = 0.7f) else Chalk,
                    fontSize = 29.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.sp,
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(Mist.copy(alpha = 0.5f)))
            }
            error?.let { Caption(it.message(), Warning) }
        },
    ) {
        listOf("123", "456", "789", ".0\b").forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                row.forEach { key ->
                    val label = when (key) {
                        '\b' -> "Delete"
                        '.' -> "Dot"
                        else -> key.toString()
                    }
                    Action(
                        if (key == '\b') "Del" else key.toString(),
                        Modifier.weight(1f).height(51.dp).initialFocus(key == '1')
                            .semantics { contentDescription = label },
                    ) { type(key) }
                }
            }
        }
        Action("Connect", Modifier.fillMaxWidth(), primary = true) {
            if (isLocalAddress(ip)) connect(ip) else error = Problem.ADDRESS
        }
        Action("Clear address", Modifier.fillMaxWidth()) { ip = ""; error = null }
    }
}

@Composable
fun SavingConnection(state: DeckState, deck: Deck) {
    if (state.savingRecovery) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Heading("Saving TV settings…") }
        return
    }
    SplitScreen(
        "Can’t save TV settings",
        "Save the pairing and return port before switching inputs or turning off the screen.",
    ) {
        Action("Retry save", Modifier.fillMaxWidth().initialFocus(), onClick = deck::retrySave)
        Action("Discard unsaved changes", Modifier.fillMaxWidth(), onClick = deck::load)
    }
}

@Composable
fun ConnectionScreen(state: DeckState, deck: Deck) {
    if (state.phase == Phase.STALE) {
        return SplitScreen("TV settings changed", "Reload the saved TV before continuing.") {
            Action("Reload settings", Modifier.fillMaxWidth().initialFocus(), onClick = deck::load)
        }
    }
    if (state.phase == Phase.FORGETTING) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Heading("Forgetting TV…") }
        return
    }
    if (state.storageFailure == StorageFailure.DELETE) {
        return ForgetConfirmation(state, deck, failed = true, cancel = deck::load)
    }
    var confirming by remember { mutableStateOf(false) }
    if (confirming) return ForgetConfirmation(state, deck) { confirming = false }
    if (state.storageFailure == StorageFailure.LOAD) {
        return SplitScreen("Can’t read TV settings", "Retry before replacing your saved pairing and cards.") {
            Action("Try again", Modifier.fillMaxWidth().initialFocus(), onClick = deck::load)
            Action("Forget TV", Modifier.fillMaxWidth()) { confirming = true }
        }
    }
    if (state.phase == Phase.LOADING) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Brand() }
        return
    }
    if (state.phase == Phase.VERIFYING) {
        val pin = checkNotNull(state.certificate)
        val replacing = state.profile.pairing != null
        return SplitScreen(
            if (replacing) "Replace saved TV?" else "Verify your TV",
            "Compare this SHA-256 fingerprint with the TV certificate from a trusted device. See the setup guide. Cancel if they differ.",
            extra = {
                Caption("LG webOS  ·  ${state.address}", Chalk)
                Caption(pin.uppercase().chunked(8).joinToString(" "))
                if (replacing) Caption("Pairing a different TV replaces your saved pairing and cards.", Warning)
            },
        ) {
            Action("Cancel", Modifier.fillMaxWidth().initialFocus(), onClick = deck::editConnection)
            Action("Fingerprint matches", Modifier.fillMaxWidth()) { deck.trustCertificate(pin) }
        }
    }
    val offline = state.phase == Phase.OFFLINE
    if (offline && !state.hasDialog) {
        LifecycleResumeEffect(deck) {
            deck.setRetryVisible(true)
            onPauseOrDispose { deck.setRetryVisible(false) }
        }
    }
    SplitScreen(
        title = when (state.phase) {
            Phase.PAIRING -> "Approve on your TV"
            Phase.OFFLINE -> if (state.repairingWake) "Restore screen control" else "Can’t connect"
            else -> "Connecting…"
        },
        description = when {
            !offline -> "Accept any connection request on your LG TV using the LG remote."
            state.problem == Problem.SCREEN_TIMEOUT -> "The TV did not confirm that the screen is on. Reconnect to try again."
            else -> state.problem?.message().orEmpty()
        },
        extra = {
            Caption("LG webOS  ·  ${state.address}", Chalk)
            state.retrySeconds?.let {
                Caption("Reconnecting in $it ${if (it == 1) "second" else "seconds"}…", Mint)
            }
            if (state.repairingWake) Caption("Use the LG remote to wake the TV. After reconnecting, press OK on Screen On.")
        },
    ) {
        if (offline) {
            Action("Try again", Modifier.fillMaxWidth().initialFocus(), onClick = deck::retryConnection)
            if (state.problem == Problem.CERTIFICATE) {
                Action("Review certificate", Modifier.fillMaxWidth(), onClick = deck::reviewCertificate)
            } else if (state.profile.address == state.address && state.profile.pairing != null) {
                Action("Pair again", Modifier.fillMaxWidth()) { deck.connect(state.address, pairAgain = true) }
            }
        }
        Action(if (offline) "Change TV address" else "Cancel", Modifier.fillMaxWidth().initialFocus(!offline)) {
            deck.editConnection()
        }
        if (offline && state.canForget) Action("Forget saved TV", Modifier.fillMaxWidth()) { confirming = true }
    }
}

@Composable
private fun RefreshSources(state: DeckState, deck: Deck) {
    Action("Refresh sources", Modifier.fillMaxWidth().initialFocus()) { deck.connect(state.profile.address) }
    if (state.problem == Problem.SWITCH_PERMISSION) {
        Caption("The TV denied input switching. Pair again to renew access.", Warning)
        Action("Pair again", Modifier.fillMaxWidth()) { deck.connect(state.profile.address, pairAgain = true) }
    }
}

@Composable
fun NoPorts(state: DeckState, deck: Deck) {
    if (state.discovery == Discovery.LOADING) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Heading("Refreshing sources…") }
        return
    }
    var confirming by remember(state.savedAddress) { mutableStateOf(false) }
    if (confirming && (state.canForget || state.wakeProtected)) return ForgetConfirmation(state, deck) { confirming = false }
    val failed = state.discovery == Discovery.FAILED
    SplitScreen(
        if (failed) "Can’t refresh sources" else "No HDMI inputs",
        if (failed) Problem.INPUTS.message()
        else "The TV didn’t report an HDMI port for Fire TV. Check the TV connection and refresh its external inputs.",
    ) {
        RefreshSources(state, deck)
        Action("Change TV address", Modifier.fillMaxWidth(), onClick = deck::editConnection)
        if (state.canForget) Action("Forget TV", Modifier.fillMaxWidth()) { confirming = true }
    }
}

@Composable
fun HomePicker(state: DeckState, deck: Deck, onChosen: () -> Unit = {}) {
    val missing = state.profile.home != null && state.home == null
    SplitScreen(
        "Where’s Fire TV?",
        if (missing) "Your saved Fire TV input is missing. Refresh sources or choose a new HDMI port if you moved Fire TV."
        else "Select the HDMI port your Fire TV is plugged into. SourceDeck will switch back to this port when you press OK.",
    ) {
        if (missing) RefreshSources(state, deck)
        state.inputs.filter { it.hdmi }.forEachIndexed { index, input ->
            Action(
                input.port, Modifier.fillMaxWidth().initialFocus(if (state.profile.home == null) index == 0 else input.id == state.home),
                value = input.label.takeUnless { it.equals(input.port, true) }.orEmpty(),
            ) {
                deck.chooseHome(input.id)
                onChosen()
            }
        }
    }
}
