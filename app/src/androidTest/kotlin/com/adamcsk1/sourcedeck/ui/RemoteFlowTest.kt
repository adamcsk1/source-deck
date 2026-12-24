package com.adamcsk1.sourcedeck.ui

import android.os.SystemClock
import android.view.KeyEvent.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import com.adamcsk1.sourcedeck.control.*
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import javax.net.ssl.SSLHandshakeException

class RemoteFlowTest {
    @get:Rule val ui = createComposeRule()

    private val ports = listOf(
        Input("HDMI_1", "Console", "console", true),
        Input("HDMI_2", "Stick", "stick", true),
    )
    private val commands = mutableListOf<String>()
    private lateinit var deck: Deck
    private lateinit var tv: SimulatedTv
    private var denySwitch = false
    private var rejectWake = false
    private var prompt = false
    private var rejectDiscovery = false
    private var unreachable = false
    private var foregroundApp = "stick"
    private var inputs = ports
    private val store = object : ProfileStore() {
        var saved = Profile("10.0.0.1", Pairing("fixture", "paired"), "HDMI_2")
        var failSave = false
        override suspend fun read() = saved
        override suspend fun write(profile: Profile) {
            if (failSave) throw java.io.IOException()
            saved = profile
        }
    }

    private inner class SimulatedTv(val pin: String?, val key: String?) : TvLink {
        override val replies = Channel<Reply>(Channel.UNLIMITED)
        init {
            if (unreachable) replies.close() else replies.trySend(when {
                pin == null -> Reply.Certificate("a".repeat(64))
                prompt -> Reply.Prompt
                else -> Reply.Registered("paired")
            })
        }

        override fun send(message: String): Boolean {
            val packet = JSONObject(message)
            val id = packet.getString("id")
            val method = packet.getString("uri").substringAfterLast('/')
            val response = when (method) {
                "getForegroundAppInfo" -> checkNotNull(WebOs.parse(
                    """{"type":"response","id":"$id","payload":{"appId":"$foregroundApp"}}""",
                ))
                "getExternalInputList" -> if (rejectDiscovery) Reply.Rejected(id) else Reply.Sources(inputs)
                "switchInput" -> {
                    commands.add(packet.getJSONObject("payload").getString("inputId"))
                    if (denySwitch) Reply.Rejected(id, switchPermissionDenied = true) else Reply.Switched(id)
                }
                "turnOffScreen", "turnOnScreen" -> {
                    commands.add(method)
                    if (method == "turnOnScreen" && rejectWake) Reply.Rejected(id) else Reply.ScreenChanged(id)
                }
                else -> error("Unexpected method: $method")
            }
            return replies.trySend(response).isSuccess
        }

        override fun close() { replies.close() }
    }

    private fun launch(firstCard: String = "Console") {
        ui.setContent {
            val scope = rememberCoroutineScope()
            val controller = remember {
                Deck(scope, store, SystemClock::elapsedRealtime) { _, pin, key ->
                    SimulatedTv(pin, key).also { tv = it }
                }.also { deck = it }
            }
            MaterialTheme { SourceDeck(controller) }
        }
        ui.onNodeWithText(firstCard).assertIsFocused()
    }

    private fun press(vararg codes: Int) {
        for (code in codes) {
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(code)
            ui.waitForIdle()
        }
    }

    @Test fun networkDenialKeepsRetryAndSettingsReachableByRemote() {
        val denied = mutableStateOf(false)
        var settingsOpened = false
        ui.setContent {
            MaterialTheme {
                NetworkAccess(denied.value, request = { denied.value = true }, settings = { settingsOpened = true })
            }
        }
        ui.onNodeWithText("Allow access").assertIsFocused()
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Access was denied", substring = true).assertExists()
        ui.onNodeWithText("Allow access").assertIsFocused()
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        assertTrue(settingsOpened)
    }

    @Test fun longPortsKeepTheirNumbersInCaptionsAndFallbackTitles() {
        val named = Input("RECEIVER_COMPONENT_INPUT_1", "AV Receiver", "receiver1", false)
        val unnamed = Input("RECEIVER_COMPONENT_INPUT_2", "", "receiver2", true)
        inputs = ports + listOf(named, unnamed)
        launch()
        for (port in listOf(named.port, unnamed.port)) {
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(port, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(port, TextOverflow.MiddleEllipsis, layouts.single().layoutInput.overflow)
        }
    }

    @Test fun scrollingFocusKeepsActiveAndDisconnectedLabelsOnTheirInputs() {
        inputs = ports + (3..6).map { Input("HDMI_$it", "Player $it", "player$it", it != 4) }
        launch()
        press(KEYCODE_DPAD_RIGHT)
        val active = ui.onNode(hasText("Fire TV") and hasText("Active"))
        active.assertIsFocused()
        ui.onNodeWithText("Current input").assertExists()
        press(KEYCODE_DPAD_LEFT, KEYCODE_DPAD_DOWN)
        ui.onNode(hasText("Player 4") and hasText("Disconnected")).assertIsFocused()
        active.assertIsNotFocused()
        press(KEYCODE_DPAD_DOWN)
        ui.onNodeWithText("Screen Off").assertIsFocused()
        press(KEYCODE_DPAD_UP, KEYCODE_DPAD_UP)
        ui.onNodeWithText("Console").assertIsFocused()
        active.assertIsNotFocused()
        assertTrue(commands.isEmpty())
    }

    @Test fun okHintFollowsFocusBetweenScreenOffAndSettings() {
        launch()
        press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT)
        ui.onNodeWithText("Screen Off").assertIsFocused()
        val screenHint = ui.onNodeWithText("Turn off screen", substring = true)
        screenHint.assertExists()
        press(KEYCODE_DPAD_UP)
        ui.onNodeWithText("Settings").assertIsFocused()
        ui.onNodeWithText("Open settings").assertExists()
        screenHint.assertDoesNotExist()
        press(KEYCODE_DPAD_DOWN)
        ui.onNodeWithText("Screen Off").assertIsFocused()
        screenHint.assertExists()
        assertTrue(commands.isEmpty())
    }

    @Test fun failedWakeKeepsOnlyScreenOnFocusedEvenAfterBack() {
        launch()
        press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT)
        ui.onNodeWithText("Screen Off").assertIsFocused()
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Screen On").assertIsFocused()
        ui.onNodeWithText("Cancel").assertDoesNotExist()
        ui.onNodeWithText("Return to Fire TV").assertDoesNotExist()
        ui.runOnIdle { rejectWake = true }
        press(KEYCODE_DPAD_CENTER, KEYCODE_BACK)
        ui.onNodeWithText("Screen On").assertIsFocused()
        ui.runOnIdle { rejectWake = false }
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Screen Off").assertIsFocused()
        assertEquals(listOf("turnOffScreen", "turnOnScreen", "turnOnScreen"), commands)
    }

    @Test fun repeatedWakeDenialOpensRepairAndPairAgainRequiresFreshOk() {
        launch()
        ui.runOnIdle { rejectWake = true }
        press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER, KEYCODE_DPAD_CENTER, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Restore screen control").assertExists()
        ui.onNodeWithText("Try again").assertIsFocused()
        press(KEYCODE_DPAD_DOWN)
        ui.onNodeWithText("Pair again").assertIsFocused()
        ui.runOnIdle { rejectWake = false }
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Screen On").assertIsFocused()
        ui.onNodeWithText("Cancel").assertDoesNotExist()
        assertEquals(listOf("turnOffScreen", "turnOnScreen", "turnOnScreen"), commands)
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Screen On").assertDoesNotExist()
    }

    @Test fun backDuringAutomaticRenewalKeepsRepairAndRequiresNewScreenOnPress() {
        launch()
        press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Screen On").assertIsFocused()
        ui.runOnIdle {
            prompt = true
            deck.connect(store.saved.address)
        }
        ui.onNodeWithText("Approve on your TV").assertExists()
        press(KEYCODE_BACK)
        ui.onNodeWithText("Restore screen control").assertExists()
        ui.onNodeWithText("Try again").assertIsFocused()
        ui.runOnIdle { prompt = false }
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Screen On").assertIsFocused()
        assertEquals(listOf("turnOffScreen"), commands)
        press(KEYCODE_DPAD_CENTER)
        assertEquals(listOf("turnOffScreen", "turnOnScreen"), commands)
    }

    private fun approvePinnedRenewal() {
        ui.onNodeWithText("Pair again").assertIsFocused()
        ui.runOnIdle { prompt = true }
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Approve on your TV").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals("fixture", tv.pin)
            assertNull(tv.key)
            denySwitch = false
            rejectDiscovery = false
            inputs = ports
            tv.replies.trySend(Reply.Registered("renewed")).getOrThrow()
        }
        ui.onNodeWithText("Console").assertIsFocused()
        ui.onNodeWithText("Pair again", substring = true).assertDoesNotExist()
        assertEquals("fixture", store.saved.pairing?.fingerprint)
        assertEquals("renewed", store.saved.pairing?.key)
    }

    @Test fun deniedSwitchAllowsPinnedPairAgainWithoutReplayingSwitch() {
        denySwitch = true
        launch()
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Return to Fire TV").assertDoesNotExist()
        ui.onNodeWithText("Pair again", substring = true).assertIsDisplayed()
        press(KEYCODE_DPAD_UP, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Fire TV input").assertIsFocused()
        repeat(5) { press(KEYCODE_DPAD_DOWN) }
        approvePinnedRenewal()
        assertEquals(listOf("HDMI_1"), commands)
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Return to Fire TV").assertIsFocused()
        assertEquals(listOf("HDMI_1", "HDMI_1"), commands)
    }

    private fun denyReturnFromConsole() {
        launch()
        press(KEYCODE_DPAD_CENTER)
        ui.runOnIdle {
            tv.replies.trySend(Reply.Foreground("console")).getOrThrow()
            denySwitch = true
        }
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Return to Fire TV").assertIsFocused()
    }

    @Test fun deniedReturnShowsPairingAdviceOnceAfterManualReturn() {
        denyReturnFromConsole()
        ui.runOnIdle { tv.replies.trySend(Reply.Foreground("stick")).getOrThrow() }
        ui.onNodeWithText("Return to Fire TV").assertDoesNotExist()
        ui.onNodeWithText("Pair again", substring = true).assertIsDisplayed()
        press(KEYCODE_DPAD_UP, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Fire TV input").assertIsFocused()
        press(KEYCODE_BACK)
        ui.onNodeWithText("Console").assertIsFocused()
        ui.onNodeWithText("Pair again", substring = true).assertDoesNotExist()
        assertEquals(listOf("HDMI_1", "HDMI_2"), commands)
    }

    @Test fun deniedReturnOffersPinnedRenewalWhenDiscoveryFails() {
        denyReturnFromConsole()
        ui.runOnIdle {
            rejectDiscovery = true
            deck.connect(store.saved.address)
        }
        ui.onNodeWithText("Can’t refresh sources").assertIsDisplayed()
        ui.onNodeWithText("denied input switching", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Refresh sources").assertIsFocused()
        press(KEYCODE_DPAD_DOWN)
        approvePinnedRenewal()
        assertEquals(listOf("HDMI_1", "HDMI_2"), commands)
    }

    @Test fun missingSavedPortAllowsRefreshAndPinnedRenewalWithoutChoosingConsole() {
        denyReturnFromConsole()
        ui.runOnIdle {
            inputs = ports.take(1)
            deck.connect(store.saved.address)
        }
        ui.onNodeWithText("Return to Fire TV").assertIsFocused()
        press(KEYCODE_BACK)
        ui.onNodeWithText("Refresh sources").assertIsFocused()
        ui.onNodeWithText("denied input switching", substring = true).assertIsDisplayed()
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Refresh sources").assertIsFocused()
        assertEquals("HDMI_2", store.saved.home)
        press(KEYCODE_DPAD_DOWN)
        approvePinnedRenewal()
        assertEquals("HDMI_2", store.saved.home)
        assertEquals(listOf("HDMI_1", "HDMI_2"), commands)
    }

    @Test fun missingSavedPortStillAllowsDeliberateManualChoice() {
        inputs = ports.take(1)
        launch("Refresh sources")
        ui.onNodeWithText("Pair again").assertDoesNotExist()
        assertEquals("HDMI_2", store.saved.home)
        press(KEYCODE_DPAD_DOWN)
        ui.onNodeWithText("HDMI 1").assertIsFocused()
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Fire TV").assertIsFocused()
        assertEquals("HDMI_1", store.saved.home)
        assertTrue(commands.isEmpty())
    }

    @Test fun settingsCenterLabelsWithTheirValuesAndOmitEmptySpacing() {
        val longName = "Living room game console with surround sound and a Blu-ray player"
        inputs = listOf(ports[0].copy(label = longName), ports[1].copy(label = "HDMI 2"))
        launch(longName)
        press(KEYCODE_DPAD_UP, KEYCODE_DPAD_CENTER)

        fun textBounds(text: String) = ui.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        fun assertCentered(label: String, value: String? = null) {
            val button = ui.onNodeWithText(label).assertIsFocused().fetchSemanticsNode().boundsInRoot
            val title = textBounds(label)
            val end = value?.let(::textBounds)
            if (end != null) assertEquals(with(ui.density) { 10.dp.toPx() }, end.left - title.right, 2f)
            assertEquals(button.center.x, (title.left + (end ?: title).right) / 2, 1f)
        }

        assertCentered("Fire TV input", "HDMI 2")
        press(KEYCODE_DPAD_CENTER)
        assertCentered("HDMI 2")
        val layouts = mutableListOf<TextLayoutResult>()
        ui.onNodeWithText(longName, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().isLineEllipsized(0))

        press(KEYCODE_BACK, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN)
        assertCentered("Show disconnected", "On")
        press(KEYCODE_DPAD_CENTER)
        assertCentered("Show disconnected", "Off")
        press(KEYCODE_DPAD_UP, KEYCODE_DPAD_CENTER, KEYCODE_DPAD_CENTER)
        assertCentered("Icon", "Automatic")
        assertTrue(commands.isEmpty())
    }

    @Test fun firstManualChoiceAndSettingsFocusTheExpectedPort() {
        store.saved = store.saved.copy(home = null)
        launch("HDMI 1")
        ui.onNodeWithText("Refresh sources").assertDoesNotExist()
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Console").assertIsFocused()
        press(KEYCODE_DPAD_UP, KEYCODE_DPAD_CENTER, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("HDMI 2").assertIsFocused()
        ui.onNodeWithText("Refresh sources").assertDoesNotExist()
        assertTrue(commands.isEmpty())
    }

    @Test fun freshOkReturnsAndBackDismissesWithoutAnExtraSwitch() {
        launch()
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Return to Fire TV").assertIsFocused()
        assertEquals(listOf("HDMI_1"), commands)
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Console").assertIsFocused()
        press(KEYCODE_DPAD_CENTER, KEYCODE_BACK)
        ui.onNodeWithText("Return to Fire TV").assertDoesNotExist()
        assertEquals(listOf("HDMI_1", "HDMI_2", "HDMI_1"), commands)
    }

    @Test fun manualReturnWithNoSubscriptionEventsClosesDialogWithoutSendingReturn() {
        launch()
        press(KEYCODE_DPAD_CENTER)
        ui.runOnIdle { foregroundApp = "console" }
        ui.mainClock.advanceTimeBy(5_100)
        ui.onNodeWithText("Return to Fire TV").assertIsFocused()
        ui.runOnIdle { foregroundApp = "stick" }
        ui.mainClock.advanceTimeBy(5_000)
        ui.onNodeWithText("Return to Fire TV").assertDoesNotExist()
        ui.onNodeWithText("Console").assertIsFocused()
        ui.runOnIdle { assertEquals("HDMI_2", deck.state.value.active) }
        assertEquals(listOf("HDMI_1"), commands)
    }

    @Test fun settingsReconnectWithEmptyInputsShowsRefresh() {
        launch()
        press(KEYCODE_DPAD_UP, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Fire TV input").assertIsFocused()
        ui.runOnIdle {
            tv.close()
            inputs = emptyList()
            deck.connect(store.saved.address)
        }
        ui.onNodeWithText("Refresh sources").assertIsFocused()
        ui.onNodeWithText("No HDMI inputs").assertExists()
    }

    @Test fun missingHdmiAllowsConfirmedForgetAndDefaultsToCancel() {
        inputs = emptyList()
        launch("Refresh sources")
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Saved LG TV  ·  10.0.0.1").assertExists()
        ui.onNodeWithText("Cancel").assertIsFocused()
        press(KEYCODE_BACK)
        assertNotNull(store.saved.pairing)
        ui.onNodeWithText("Refresh sources").assertIsFocused()
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Connect your LG TV").assertExists()
        assertEquals(Profile(), store.saved)
    }

    @Test fun activeWakeProtectsAnAlreadyOpenForgetConfirmation() {
        inputs = emptyList()
        launch("Refresh sources")
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Cancel").assertIsFocused()
        val scope = MainScope()
        try {
            val other = ui.runOnIdle {
                inputs = ports
                Deck(scope, store, SystemClock::elapsedRealtime) { _, pin, key -> SimulatedTv(pin, key) }
            }
            ui.runOnIdle { other.turnScreenOff() }
            ui.onNodeWithText("Wake the TV first").assertExists()
            ui.onNodeWithText("Forget TV").assertDoesNotExist()
            ui.onNodeWithText("Cancel").assertIsFocused()
            ui.runOnIdle { other.turnScreenOn() }
            ui.onNodeWithText("Forget TV").assertExists()
            ui.onNodeWithText("Cancel").assertIsFocused()
            assertNotNull(store.saved.pairing)
        } finally {
            scope.cancel()
        }
    }

    @Test fun recoveryWithRejectedDiscoveryOffersRefreshInsteadOfStaleCards() {
        launch()
        press(KEYCODE_DPAD_CENTER)
        ui.runOnIdle {
            rejectDiscovery = true
            deck.connect(store.saved.address)
        }
        ui.onNodeWithText("Return to Fire TV").assertIsFocused()
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Can’t refresh sources").assertExists()
        ui.onNodeWithText("Refresh sources").assertIsFocused()
        ui.onNodeWithText("Pair again").assertDoesNotExist()
        ui.onNodeWithText("Console").assertDoesNotExist()
        ui.runOnIdle { rejectDiscovery = false }
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Console").assertIsFocused()
        assertEquals(listOf("HDMI_1", "HDMI_2"), commands)
    }

    @Test fun reconnectCountdownKeepsTryAgainFocusedAndPausesDuringForget() {
        launch()
        ui.runOnIdle {
            unreachable = true
            tv.close()
        }
        ui.mainClock.advanceTimeBy(7_200)
        ui.onNodeWithText("Reconnecting in 10 seconds…").assertIsDisplayed()
        ui.onNodeWithText("Try again").assertIsFocused()
        ui.mainClock.advanceTimeBy(1_000)
        ui.onNodeWithText("Reconnecting in 9 seconds…").assertIsDisplayed()
        ui.onNodeWithText("Try again").assertIsFocused()
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Forget this TV?").assertExists()
        ui.runOnIdle { unreachable = false }
        ui.mainClock.advanceTimeBy(11_000)
        ui.onNodeWithText("Cancel").assertIsFocused()
        press(KEYCODE_BACK)
        ui.onNodeWithText("Try again").assertIsFocused()
        press(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Console").assertIsFocused()
        assertTrue(commands.isEmpty())
    }

    @Test fun offlineForgetDefaultsToCancelAndPreservesSavedPairingOnBack() {
        launch()
        ui.runOnIdle { tv.replies.close(SSLHandshakeException("changed")) }
        ui.onNodeWithText("Try again").assertIsFocused()
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Forget this TV?").assertExists()
        ui.onNodeWithText("Saved LG TV  ·  10.0.0.1").assertExists()
        ui.onNodeWithText("Cancel").assertIsFocused()
        press(KEYCODE_BACK)
        ui.onNodeWithText("Try again").assertIsFocused()
        assertEquals("fixture", store.saved.pairing?.fingerprint)
    }

    @Test fun disconnectedReplacementStillOffersDiscardAndRestoresOriginalCards() {
        store.saved = store.saved.copy(custom = mapOf("HDMI_1" to Customization("Original")))
        store.failSave = true
        launch("Original")
        ui.runOnIdle { deck.connect("10.0.0.2") }
        ui.onNodeWithText("Cancel").assertIsFocused()
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Retry save").assertIsFocused()
        ui.runOnIdle { tv.close() }
        ui.runOnIdle { assertEquals(Phase.OFFLINE, deck.state.value.phase) }
        ui.onNodeWithText("Discard unsaved changes").assertExists()
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Original").assertIsFocused()
        assertEquals("10.0.0.1", deck.state.value.profile.address)
    }

    @Test fun certificateChangeRequiresDeliberateFingerprintConfirmation() {
        launch()
        ui.runOnIdle { tv.replies.close(SSLHandshakeException("changed")) }
        ui.onNodeWithText("Try again").assertIsFocused()
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Cancel").assertIsFocused()
        assertEquals("fixture", store.saved.pairing?.fingerprint)
        press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("Console").assertIsFocused()
        assertEquals("a".repeat(64), store.saved.pairing?.fingerprint)
    }
}
