package com.adamcsk1.sourcedeck.control

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

@OptIn(ExperimentalCoroutinesApi::class)
class DeckTest {
    private val address = "192.168.1.40"
    private val stick = Input("HDMI_2", "HDMI 2", "tv.stick", true)
    private val game = Input("HDMI_1", "PS5", "tv.game", true)
    private val pc = Input("HDMI_3", "PC", "tv.pc", true)
    private val av = Input("AV_1", "DVD", "tv.av", false)
    private val sources = Reply.Sources(listOf(game, stick, av))
    private val remapped = Reply.Sources(listOf(game.copy(appId = stick.appId), stick.copy(appId = game.appId)))
    private val correctedConsole = Reply.Sources(listOf(game.copy(appId = av.appId), stick, av.copy(appId = "new.av")))
    private val home = Reply.Foreground(stick.appId)
    private val away = Reply.Foreground(game.appId)
    private val registered = Reply.Registered("saved")
    private var peerFingerprint = "pin"
    private val store = Memory()
    private val recovery = MutableStateFlow<SavedRecovery?>(null)
    private val links = mutableListOf<Link>()
    private val link get() = links.last()
    private lateinit var deck: Deck
    private val state get() = deck.state.value

    private class Memory : ProfileStore() {
        var saved = Profile()
        var broken = false
        var saving: CompletableDeferred<Unit>? = null
        override suspend fun read(): Profile = if (broken) throw IOException() else saved
        override suspend fun write(profile: Profile) {
            saving?.await()
            if (broken) throw IOException()
            saved = profile
        }
    }

    private class Link(val pin: String?, val key: String?) : TvLink {
        override val replies = Channel<Reply>(Channel.UNLIMITED)
        val commands = mutableListOf<JSONObject>()
        val switches get() = commands.filter { it.getString("uri") == "ssap://tv/switchInput" }
            .map { it.getJSONObject("payload").getString("inputId") }
        val foregroundChecks get() = commands.filter {
            it.getString("type") == "request" && it.getString("uri").endsWith("/getForegroundAppInfo")
        }.map { it.getString("id") }
        var writable = true
        var closed = false
        override fun send(message: String): Boolean {
            if (writable) commands.add(JSONObject(message))
            return writable
        }
        override fun close() {
            closed = true
            replies.close()
        }
    }

    private fun TestScope.start(task: MutableStateFlow<SavedRecovery?> = recovery) {
        deck = Deck(backgroundScope, store, testScheduler::currentTime, task) { _, pin, key ->
            Link(pin, key).apply {
                if (pin == null) {
                    assertNull(key)
                    replies.trySend(Reply.Certificate(peerFingerprint))
                } else links.add(this)
            }
        }
        runCurrent()
    }

    private fun TestScope.inject(vararg replies: Reply) {
        replies.forEach { link.replies.trySend(it).getOrThrow() }
        runCurrent()
    }

    private fun TestScope.enroll(ip: String = address) {
        deck.connect(ip)
        runCurrent()
        assertEquals(Phase.VERIFYING, state.phase)
        deck.trustCertificate("pin")
        runCurrent()
    }

    private fun TestScope.ready() {
        start()
        enroll()
        inject(registered, home, sources)
    }

    @Test fun firstPairHandlesBothArrivalOrdersAndRemembersHome() = runTest {
        start()
        assertEquals(Phase.SETUP, state.phase)
        deck.connect("bad")
        assertEquals(Problem.ADDRESS, state.problem)
        assertTrue(links.isEmpty())
        enroll()
        inject(Reply.Prompt)
        assertEquals(Phase.PAIRING, state.phase)
        inject(registered, sources)
        assertNull(state.home)
        deck.select(game.id)
        assertTrue(link.switches.isEmpty())
        inject(home)
        assertEquals(Phase.READY, state.phase)
        assertEquals(stick.id, state.home)
        assertEquals("saved", store.saved.pairing!!.key)
        assertEquals("pin", store.saved.pairing!!.fingerprint)
        assertEquals(stick.id, store.saved.home)
        assertEquals(Device.FIRE_TV, state.icon(stick))
        inject(away)
        assertEquals(stick.id, state.home)
    }

    @Test fun unavailableForegroundDoesNotBlockManualHdmiSelection() = runTest {
        start()
        enroll()
        inject(registered, Reply.Rejected(WebOs.FOREGROUND), sources)
        deck.chooseHome(av.id)
        assertNull(state.home)
        deck.chooseHome(stick.id)
        inject(away)
        assertEquals(stick.id, state.home)
        assertEquals(game.id, state.active)
        inject(Reply.Sources(listOf(av)))
        assertNull(state.home)
        assertNull(state.active)
    }

    @Test fun ambiguousCanonicalAppIdRequiresManualReturnPort() = runTest {
        start()
        enroll()
        val app = "com.webos.app.hdmi1"
        val duplicate = Reply.Sources(listOf(game.copy(appId = app), stick.copy(appId = app)))
        inject(registered, Reply.Foreground(app), duplicate)
        assertNull(store.saved.home)
        assertNull(state.active)
        deck.turnScreenOff()
        assertFalse(state.hasDialog)
        deck.chooseHome(stick.id)
        runCurrent()
        assertEquals(stick.id, store.saved.home)
    }

    @Test fun onlyInitialForegroundCanIdentifyTheFireTv() = runTest {
        start()
        enroll()
        inject(registered, Reply.Foreground(null), away, sources)
        assertNull(state.home)
        inject(home)
        assertNull(state.home)
        assertNull(store.saved.home)
        deck.chooseHome(stick.id)
        assertEquals(stick.id, state.home)
    }

    @Test fun lateForegroundCannotOverrideManualSetupAfterDiscoveryTimeout() = runTest {
        start()
        enroll()
        inject(registered, sources)
        advanceTimeBy(8_001)
        assertEquals(Phase.READY, state.phase)
        inject(away)
        assertNull(state.home)
    }

    @Test fun blindReturnUsesStoredPortAndIgnoresDuplicateOrStaleReplies() = runTest {
        ready()
        deck.select(stick.id)
        deck.select("invalid")
        assertTrue(link.switches.isEmpty())
        deck.select(game.id)
        deck.select(av.id)
        assertEquals(game.id, state.away)
        inject(home, Reply.Switched("switch-1"))
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        deck.returnToFireTV()
        inject(Reply.Rejected("switch-1"))
        assertEquals(listOf(game.id, stick.id), link.switches)
        assertEquals(game.id, state.away)
        inject(Reply.Switched("switch-2"))
        assertNull(state.away)
        assertEquals(stick.id, state.active)
    }

    @Test fun freshOkCanReturnBeforeOutboundAcknowledgement() = runTest {
        ready()
        deck.select(game.id)
        deck.returnToFireTV()
        inject(Reply.Switched("switch-1"), Reply.Switched("switch-2"))
        assertEquals(listOf(game.id, stick.id), link.switches)
        assertNull(state.away)
        assertEquals(stick.id, state.active)
    }

    @Test fun staleHomeDuringRapidReturnCannotHideRejectedReturn() = runTest {
        ready()
        deck.select(game.id)
        deck.returnToFireTV()
        inject(home, away, Reply.Rejected("switch-2"))
        assertEquals(game.id, state.away)
        assertEquals(Problem.SWITCH, state.problem)
        deck.returnToFireTV()
        inject(Reply.Switched("switch-3"))
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
    }

    @Test fun reconnectDoesNotInventDepartureAndReturnUsesVerifiedPort() = runTest {
        ready()
        deck.select(game.id)
        link.replies.close()
        advanceTimeBy(1_001)
        inject(registered, home, Reply.Sources(listOf(game)), away)
        assertEquals(game.id, state.away)
        assertNull(state.home)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
        inject(Reply.Switched("switch-2"))
        assertFalse(state.hasDialog)
    }

    @Test fun panelOffAndOnUseOnlyPanelCommandsAndKeepTheSelectedInput() = runTest {
        ready()
        val initial = state
        deck.turnScreenOn()
        deck.turnScreenOff()
        deck.turnScreenOff()
        assertTrue(state.wakeDialog)
        assertNull(state.away)
        inject(Reply.ScreenChanged("screen-1"), home)
        deck.select(game.id)
        deck.returnToFireTV()
        assertTrue(state.wakeDialog)
        deck.turnScreenOn()
        deck.turnScreenOn()
        inject(Reply.ScreenChanged("screen-2"))
        assertEquals(initial, state)
        assertEquals(
            listOf("turnOffScreen", "turnOnScreen"),
            link.commands.drop(2).map { it.getString("uri").substringAfterLast('/') },
        )
    }

    @Test fun rapidWakeIgnoresLateOffAcknowledgementAndRetriesOnFailure() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        inject(Reply.ScreenChanged("screen-1"), Reply.Rejected("screen-2"))
        assertTrue(state.wakeDialog)
        assertEquals(Problem.SCREEN_ON, state.problem)
        deck.turnScreenOn()
        inject(Reply.ScreenChanged("screen-3"))
        assertFalse(state.hasDialog)
        assertNull(state.problem)
    }

    @Test fun rejectedWakeRegistrationCanRenewPermissionsButNeedsFreshOk() = runTest {
        ready()
        deck.turnScreenOff()
        inject(Reply.Rejected("screen-1", missingService = true), Reply.ScreenChanged("screen-legacy-2"))
        link.close()
        runCurrent()
        deck.turnScreenOn()
        runCurrent()
        inject(Reply.Rejected(WebOs.REGISTER))
        assertTrue(state.repairingWake)
        deck.turnScreenOn()
        deck.connect("10.0.0.9", pairAgain = true)
        assertEquals(Phase.OFFLINE, state.phase)
        deck.connect(address, pairAgain = true)
        runCurrent()
        assertEquals("pin", link.pin)
        assertNull(link.key)
        inject(Reply.Prompt, Reply.Registered("renewed"))
        assertFalse(state.repairingWake)
        assertTrue(state.wakeDialog)
        assertEquals(2, link.commands.size)
        deck.turnScreenOn()
        assertEquals("ssap://com.webos.service.tv.power/turnOnScreen", link.commands.last().getString("uri"))
    }

    @Test fun changedCertificateDuringWakeNeverTransfersRecoveryToReplacement() = runTest {
        store.saved = Profile(address, Pairing("old-pin", "saved"), stick.id)
        start()
        inject(registered, home, sources)
        deck.turnScreenOff()
        deck.turnScreenOn()
        link.replies.close(SSLHandshakeException("changed"))
        runCurrent()
        assertTrue(state.repairingWake)
        deck.reviewCertificate()
        runCurrent()
        assertEquals(Phase.VERIFYING, state.phase)
        deck.trustCertificate("pin")
        runCurrent()
        assertNull(link.key)
        inject(registered, home, sources)
        assertFalse(state.hasDialog)
        assertFalse(state.repairingWake)
        assertNull(recovery.value)
        assertEquals(2, link.commands.size)
    }

    @Test fun repeatedWakeDenialOffersRepairWithoutRetryLoop() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        inject(Reply.Rejected("screen-2"))
        assertFalse(state.repairingWake)
        deck.turnScreenOn()
        inject(Reply.Rejected("screen-2"), Reply.Rejected("screen-3"))
        assertTrue(state.repairingWake)
        advanceTimeBy(60_000)
        assertEquals(1, links.size)
        deck.connect(address)
        runCurrent()
        inject(registered)
        assertTrue(state.wakeDialog)
        assertEquals(2, link.commands.size)
    }

    @Test fun exhaustedTransportRetriesLeaveWakeInRepairWithoutQueuedOk() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        repeat(4) {
            link.replies.close(IOException())
            advanceTimeBy(5_000)
        }
        assertEquals(4, links.size)
        assertEquals(Problem.UNREACHABLE, state.problem)
        assertTrue(state.repairingWake)
        deck.turnScreenOn()
        runCurrent()
        assertEquals(4, links.size)
        deck.connect(address)
        runCurrent()
        inject(registered)
        assertEquals(2, link.commands.size)
        assertFalse(state.repairingWake)
        assertNull(state.problem)
        deck.turnScreenOn()
        assertTrue(link.commands.last().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun consecutiveWakeDenialsSurviveTransportReconnect() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        inject(Reply.Rejected("screen-2"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, home, sources)
        deck.turnScreenOn()
        inject(Reply.Rejected("screen-3"))
        assertTrue(state.repairingWake)
        assertEquals(Problem.SCREEN_ON, state.problem)
    }

    @Test fun timedOutWakeAndItsLateDenialCountOnceThenSecondTimeoutOpensRepair() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        advanceTimeBy(8_001)
        inject(Reply.Rejected("screen-2"))
        assertFalse(state.repairingWake)
        deck.turnScreenOn()
        advanceTimeBy(8_001)
        assertTrue(state.repairingWake)
        assertTrue(link.closed)
        assertEquals(Problem.SCREEN_TIMEOUT, state.problem)
        assertNotNull(recovery.value)
    }

    @Test fun automaticPromptRequiresFreshOkAfterApprovalEvenWithoutRejection() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        link.close()
        advanceTimeBy(1_001)
        inject(Reply.Prompt)
        assertTrue(state.repairingWake)
        deck.turnScreenOn()
        inject(Reply.Registered("renewed"))
        assertEquals(2, link.commands.size)
        assertTrue(state.wakeDialog)
        assertFalse(state.repairingWake)
        deck.turnScreenOn()
        assertTrue(link.commands.last().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun cancellingRenewalPreservesLegacyWakeAndDoesNotReplayOldOk() = runTest {
        ready()
        deck.turnScreenOff()
        inject(Reply.Rejected("screen-1", missingService = true), Reply.ScreenChanged("screen-legacy-2"))
        link.close()
        advanceTimeBy(1_001)
        inject(Reply.Rejected(WebOs.REGISTER))
        deck.connect(address, pairAgain = true)
        runCurrent()
        inject(Reply.Prompt)
        deck.editConnection()
        assertEquals(Phase.OFFLINE, state.phase)
        assertTrue(state.repairingWake)
        assertEquals(Recovery.Wake(true), recovery.value?.restore(store.saved))
        deck.connect(address)
        runCurrent()
        inject(registered)
        assertEquals(2, link.commands.size)
        deck.turnScreenOn()
        assertEquals("ssap://com.webos.service.tv.power/turnOnScreen", link.commands.last().getString("uri"))
    }

    @Test fun cancellingReturnPreservesCertificateFailureAndReviewAction() = runTest {
        ready()
        deck.select(game.id)
        link.replies.close(SSLHandshakeException("changed"))
        runCurrent()
        deck.cancelReturn()
        assertEquals(Problem.CERTIFICATE, state.problem)
        deck.reviewCertificate()
        runCurrent()
        assertEquals(Phase.VERIFYING, state.phase)
    }

    @Test fun unsupportedPanelServiceFallsBackOnceAndUsesSameServiceToWake() = runTest {
        ready()
        deck.turnScreenOff()
        inject(Reply.Rejected("screen-1", missingService = true))
        assertEquals("ssap://com.webos.service.tv.power/turnOffScreen", link.commands.last().getString("uri"))
        inject(Reply.ScreenChanged("screen-legacy-2"))
        deck.turnScreenOn()
        assertEquals("ssap://com.webos.service.tv.power/turnOnScreen", link.commands.last().getString("uri"))
        inject(Reply.ScreenChanged("screen-legacy-3"))
        assertFalse(state.wakeDialog)
        deck.turnScreenOff()
        inject(Reply.Rejected("screen-legacy-4", missingService = true))
        assertFalse(state.wakeDialog)
        assertEquals(Problem.SCREEN_OFF, state.problem)
    }

    @Test fun panelDenialClosesDialogWithoutFallbackAndCannotInterruptSwitch() = runTest {
        ready()
        deck.turnScreenOff()
        inject(Reply.Rejected("screen-1"))
        assertEquals(Problem.SCREEN_OFF, state.problem)
        assertFalse(state.hasDialog)
        deck.select(game.id)
        deck.turnScreenOff()
        assertEquals(game.id, state.away)
        assertFalse(state.wakeDialog)
        assertEquals(4, link.commands.size)
    }

    @Test fun missingPanelAckAndDisconnectPreserveBlindWakeAcrossReconnect() = runTest {
        ready()
        deck.turnScreenOff()
        advanceTimeBy(8_001)
        assertEquals(Problem.SCREEN_TIMEOUT, state.problem)
        deck.cancelReturn()
        assertTrue(state.wakeDialog)
        link.replies.close(IOException())
        runCurrent()
        deck.turnScreenOn()
        runCurrent()
        inject(registered)
        assertEquals("ssap://com.webos.service.tvpower/power/turnOnScreen", link.commands.first().getString("uri"))
        inject(Reply.Rejected(WebOs.INPUTS))
        inject(Reply.ScreenChanged("screen-2"))
        assertFalse(state.hasDialog)
        assertEquals(Discovery.FAILED, state.discovery)
        assertTrue(state.inputs.isEmpty())
        assertTrue(link.switches.isEmpty())
    }

    @Test fun authenticatedWakeWorksWhileInputDiscoveryIsSilent() = runTest {
        ready()
        deck.turnScreenOff()
        inject(Reply.ScreenChanged("screen-1"))
        link.replies.close()
        advanceTimeBy(1_001)
        deck.turnScreenOn()
        inject(registered)
        assertEquals("ssap://com.webos.service.tvpower/power/turnOnScreen", link.commands.first().getString("uri"))
        inject(Reply.ScreenChanged("screen-2"))
        assertFalse(state.hasDialog)
        assertEquals(Discovery.LOADING, state.discovery)
        advanceTimeBy(8_001)
        assertEquals(Discovery.FAILED, state.discovery)
        deck.select(game.id)
        deck.turnScreenOff()
        assertFalse(state.hasDialog)
        inject(home, sources)
        assertEquals(Discovery.CURRENT, state.discovery)
        assertEquals(stick.id, state.active)
    }

    @Test fun failedRecoveryDiscoveryCannotMaskReturnErrorOrPreventRetry() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        link.close()
        advanceTimeBy(1_001)
        inject(registered)
        deck.returnToFireTV()
        inject(Reply.Rejected("switch-2"), Reply.Rejected(WebOs.INPUTS))
        assertEquals(Problem.SWITCH, state.problem)
        assertEquals(Discovery.FAILED, state.discovery)
        deck.returnToFireTV()
        inject(Reply.Switched("switch-3"))
        assertFalse(state.hasDialog)
        assertEquals(Discovery.FAILED, state.discovery)
        assertEquals(listOf(stick.id, stick.id), link.switches)
        deck.connect(address)
        runCurrent()
        inject(registered, sources, home)
        assertEquals(Discovery.CURRENT, state.discovery)
        assertEquals(stick.id, state.home)
    }

    @Test fun delayedDiscoveryCannotUndoConfirmedReturnOrBlockNextSwitch() = runTest {
        ready()
        deck.select(game.id)
        inject(away, Reply.Switched("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away)
        deck.returnToFireTV()
        inject(Reply.Switched("switch-2"), sources)
        assertEquals(stick.id, state.active)
        deck.select(game.id)
        assertEquals(listOf(stick.id, game.id), link.switches)
        inject(Reply.Switched("switch-3"), sources)
        assertEquals(game.id, state.active)
        inject(away, home)
        assertFalse(state.hasDialog)
        assertEquals(stick.id, state.active)
    }

    @Test fun departureBeforeOkAndHomeBeforeListPreventReplayOverLaterInput() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Switched("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
        inject(home, sources, Reply.Foreground(av.appId))
        assertEquals(av.id, state.active)
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    private fun TestScope.returnDuringDiscovery() {
        ready()
        deck.select(game.id)
        inject(away, Reply.Switched("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun homeThenOtherInputBeforeDisconnectVetoesAutomaticReturn() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Foreground("settings"), Reply.Foreground(av.appId))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(Reply.Foreground(av.appId), sources)
        assertEquals(av.id, state.active)
        assertFalse(state.hasDialog)
    }

    @Test fun missingHomeBetweenReturnAndManualChangeCannotRearmReplay() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Sources(listOf(game, av)), Reply.Foreground(av.appId))
        assertEquals(av.id, state.active)
        advanceTimeBy(45_998)
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(Reply.Foreground(av.appId), sources)
        assertEquals(av.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun emptyListBeforeHomeCannotHideLaterManualInput() = runTest {
        returnDuringDiscovery()
        inject(Reply.Sources(emptyList()), home, Reply.Foreground(av.appId))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(sources)
        assertFalse(state.hasDialog)
    }

    @Test fun incompleteListCannotEraseProvisionalDepartureFromReplayGuard() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Switched("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, Reply.Sources(emptyList()))
        deck.returnToFireTV()
        inject(home, Reply.Foreground(av.appId))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(sources)
        assertFalse(state.hasDialog)
    }

    private fun TestScope.returnWithUnresolvedDeparture(partial: List<Input>) {
        ready()
        deck.select(game.id)
        inject(Reply.Switched("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, Reply.Sources(partial))
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
        inject(home, Reply.Foreground(pc.appId))
        assertEquals(pc.id, state.active)
    }

    @Test fun missingDeparturePortCannotReplayReturnOverManualSelection() = runTest {
        returnWithUnresolvedDeparture(listOf(stick, pc))
        advanceTimeBy(45_998)
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(Reply.Foreground(pc.appId), Reply.Sources(listOf(game, stick, pc)))
        assertEquals(pc.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun ambiguousDeparturePortCannotLetLateSuccessReplaceManualSelection() = runTest {
        returnWithUnresolvedDeparture(listOf(game, stick, pc, av.copy(appId = game.appId)))
        inject(Reply.Switched("switch-2"))
        assertEquals(pc.id, state.active)
        assertNull(recovery.value)
    }

    @Test fun correctedDeparturePortResolvesEarlierHomeAndManualSelection() = runTest {
        returnWithUnresolvedDeparture(listOf(stick, pc))
        assertTrue(state.hasDialog)
        inject(Reply.Sources(listOf(game, stick, pc)))
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
        assertEquals(pc.id, state.active)
    }

    @Test fun newPortIdentifiedAfterManualSelectionStopsReplay() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Foreground(pc.appId))
        advanceTimeBy(8_001)
        inject(Reply.Sources(listOf(game, pc)))
        assertEquals(pc.id, state.active)
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(Reply.Foreground(pc.appId), Reply.Sources(listOf(game, stick, pc)))
        assertEquals(pc.id, state.active)
        assertFalse(state.hasDialog)
    }

    @Test fun newPortIdentifiedAfterManualSelectionSurvivesLateSuccess() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Foreground("settings"), Reply.Foreground(pc.appId))
        inject(Reply.Sources(listOf(game, pc)), Reply.Switched("switch-2"))
        assertEquals(pc.id, state.active)
        assertNull(recovery.value)
    }

    @Test fun newPortDiscoveredAfterReturnSuccessBecomesActive() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Foreground(pc.appId), Reply.Switched("switch-2"))
        assertNull(recovery.value)
        inject(Reply.Sources(listOf(game, stick, pc)))
        assertEquals(pc.id, state.active)
        assertFalse(state.hasDialog)
        deck.select(stick.id)
        assertEquals(listOf(stick.id, stick.id), link.switches)
    }

    @Test fun unresolvedAppAfterReturnSurvivesPartialListUntilIdentified() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Foreground(pc.appId), Reply.Switched("switch-2"), sources)
        assertEquals(stick.id, state.active)
        inject(Reply.Sources(listOf(game, stick, pc)))
        assertEquals(pc.id, state.active)
        assertNull(state.problem)
    }

    @Test fun unknownAppBeforeHomeCannotOverrideConfirmedReturn() = runTest {
        returnDuringDiscovery()
        inject(Reply.Foreground(pc.appId), Reply.Switched("switch-2"))
        inject(Reply.Sources(listOf(game, stick, pc)))
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
    }

    @Test fun newerForegroundSupersedesUnknownAppAfterReturnSuccess() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Foreground(pc.appId), Reply.Switched("switch-2"), away)
        inject(Reply.Sources(listOf(game, stick, pc)))
        assertEquals(game.id, state.active)
        assertNull(recovery.value)
    }

    @Test fun newlyIdentifiedPortBeforeHomeDoesNotVetoRetry() = runTest {
        returnDuringDiscovery()
        inject(Reply.Foreground(pc.appId), home, Reply.Foreground("settings"))
        inject(Reply.Sources(listOf(game, pc)))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun successivePartialListsRetainNewPortForReplayPrevention() = runTest {
        returnDuringDiscovery()
        inject(Reply.Sources(listOf(game, pc)), home, Reply.Sources(emptyList()))
        inject(Reply.Foreground(pc.appId))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(Reply.Foreground(pc.appId), Reply.Sources(listOf(game, stick, pc)))
        assertEquals(pc.id, state.active)
        assertFalse(state.hasDialog)
    }

    @Test fun restoredNewPortSurvivesAnotherPartialListAndLateSuccess() = runTest {
        returnDuringDiscovery()
        inject(Reply.Sources(listOf(game, pc)))
        val task = recreateTask()
        inject(registered, Reply.Sources(listOf(game)))
        deck.returnToFireTV()
        inject(home, Reply.Foreground(pc.appId), Reply.Switched("switch-1"))
        inject(Reply.Sources(listOf(game, stick, pc)))
        assertEquals(pc.id, state.active)
        assertNull(task.value)
    }

    @Test fun refreshingOriginalPortsCannotEraseThirdPortFromReplayGuard() = runTest {
        returnDuringDiscovery()
        inject(Reply.Sources(listOf(game, pc)), sources, Reply.Sources(emptyList()))
        inject(home, Reply.Foreground(pc.appId))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun portChurnBoundsSavedMappingsWithoutLosingHome() = runTest {
        returnDuringDiscovery()
        val extras = (1..64).map { Input("AV_$it", "", "av.$it", true) }
        inject(Reply.Sources(extras), Reply.Sources(listOf(game, pc)))
        assertTrue(recovery.value!!.evidence!!.replayGuardInputs.size <= WebOs.MAX_DEVICES)
        inject(home, Reply.Foreground(pc.appId))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun ambiguousHomeSurvivesOverlayAndTaskRestoreUntilVerified() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Sources(listOf(game.copy(appId = stick.appId), stick)), Reply.Foreground("settings"))
        assertTrue(state.hasDialog)
        val task = recreateTask()
        inject(registered, Reply.Rejected(WebOs.INPUTS))
        assertTrue(state.hasDialog)
        inject(sources)
        assertFalse(state.hasDialog)
        assertNull(task.value)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun restoredEmptyListStillGuardsFreshReturnAgainstManualChanges() = runTest {
        returnDuringDiscovery()
        inject(Reply.Sources(emptyList()))
        val task = recreateTask()
        inject(registered)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
        inject(home, Reply.Foreground(pc.appId), Reply.Sources(listOf(game, pc)))
        link.close()
        advanceTimeBy(1_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(Reply.Foreground(pc.appId), Reply.Sources(listOf(game, stick, pc)))
        assertEquals(pc.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(task.value)
    }

    @Test fun restoredReplayGuardCannotConfirmHomeOrSuppressOverlayRetry() = runTest {
        returnDuringDiscovery()
        inject(Reply.Sources(emptyList()))
        recreateTask()
        inject(registered, home, Reply.Rejected(WebOs.INPUTS))
        assertTrue(state.hasDialog)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        inject(home, Reply.Foreground("settings"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun incompleteListAndOverlayAloneDoNotVetoReplay() = runTest {
        returnDuringDiscovery()
        inject(Reply.Sources(emptyList()), home, Reply.Foreground("settings"))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun timeoutCannotRearmReturnAfterManualInputChange() = runTest {
        returnDuringDiscovery()
        inject(Reply.Rejected(WebOs.INPUTS), home, Reply.Foreground(av.appId))
        advanceTimeBy(8_001)
        link.close()
        advanceTimeBy(39_998)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(sources)
        assertNull(recovery.value)
    }

    @Test fun overlayAfterCachedHomeAloneDoesNotCancelExplicitReturn() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Foreground("com.webos.app.launcher"))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun staleHomeBeforeFirstDepartureDoesNotVetoReplay() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered)
        deck.returnToFireTV()
        inject(home, away)
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun delayedReportsFromBeforeOkCannotVetoReplay() = runTest {
        returnDuringDiscovery()
        inject(home.copy(receivedAt = 1_000), Reply.Foreground(av.appId, receivedAt = 1_000))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun lateReturnSuccessKeepsNewerManualInputSelectable() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Foreground(av.appId), Reply.Switched("switch-2"), sources)
        assertEquals(av.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
        deck.select(stick.id)
        assertEquals(listOf(stick.id, stick.id), link.switches)
    }

    @Test fun lateSuccessClearsTimeoutWithoutReplacingManualInput() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Sources(listOf(game, av)), Reply.Foreground(av.appId))
        advanceTimeBy(8_001)
        assertEquals(Problem.TIMEOUT, state.problem)
        inject(Reply.Switched("switch-2"))
        assertEquals(av.id, state.active)
        assertNull(state.problem)
        assertNull(recovery.value)
        inject(sources)
        assertEquals(av.id, state.active)
    }

    @Test fun preOkManualInputCannotOverrideConfirmedReturn() = runTest {
        returnDuringDiscovery()
        inject(home.copy(receivedAt = 1_000), Reply.Foreground(av.appId, receivedAt = 1_000))
        inject(Reply.Switched("switch-2"), sources)
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
    }

    private fun TestScope.returnAfterManualSelection() {
        reconnectWithCachedHome()
        inject(Reply.Foreground(av.appId))
        advanceTimeBy(100)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun earlierManualSelectionCannotSwallowReturnRejectionAfterList() = runTest {
        returnAfterManualSelection()
        inject(sources, Reply.Rejected("switch-2"))
        assertEquals(av.id, state.active)
        assertEquals(Problem.SWITCH, state.problem)
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id, stick.id), link.switches)
    }

    @Test fun earlierManualSelectionCannotEraseRejectionBeforeList() = runTest {
        returnAfterManualSelection()
        inject(Reply.Rejected("switch-2"), sources)
        assertEquals(Problem.SWITCH, state.problem)
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        inject(home)
        assertFalse(state.hasDialog)
    }

    @Test fun rejectedReturnSurvivesListOmittingLatestPreOkPort() = runTest {
        returnAfterManualSelection()
        inject(Reply.Rejected("switch-2"), Reply.Sources(listOf(game, stick)))
        assertEquals(Problem.SWITCH, state.problem)
        assertEquals(game.id, state.away)
        inject(sources)
        assertEquals(av.id, state.active)
        assertEquals(Problem.SWITCH, state.problem)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id, stick.id), link.switches)
    }

    @Test fun unknownPreOkPortKeepsReturnFailureAcrossDiscoveryTimeout() = runTest {
        reconnectWithCachedHome()
        inject(Reply.Foreground(pc.appId))
        deck.returnToFireTV()
        inject(Reply.Rejected("switch-2"))
        advanceTimeBy(8_001)
        assertEquals(game.id, state.away)
        assertEquals(Problem.SWITCH, state.problem)
        inject(Reply.Sources(listOf(game, stick, pc)))
        assertEquals(pc.id, state.active)
        assertEquals(Problem.SWITCH, state.problem)
    }

    @Test fun listAfterTaskRestoreKeepsRejectedReturnNewerThanManualSelection() = runTest {
        returnAfterManualSelection()
        inject(Reply.Rejected("switch-2"))
        val task = recreateTask()
        inject(registered, sources)
        assertEquals(game.id, state.away)
        assertEquals(state.recovery, task.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
    }

    @Test fun preOkReportsDeliveredAfterOkCannotHideSuccessfulReturn() = runTest {
        returnDuringDiscovery()
        inject(home.copy(receivedAt = 1_000), Reply.Foreground(av.appId, receivedAt = 1_000))
        inject(sources, Reply.Switched("switch-2"))
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
    }

    @Test fun preOkHomeAndManualSelectionCannotCancelRetryOnDisconnect() = runTest {
        returnAfterManualSelection()
        inject(sources)
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun repeatedHomeAcrossOkStillBlocksReplayAfterNewManualSelection() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(1)
        deck.returnToFireTV()
        inject(home, Reply.Foreground(av.appId))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(sources)
        assertFalse(state.hasDialog)
    }

    @Test fun earlierManualSelectionInSameMillisecondCannotVetoFreshOk() = runTest {
        reconnectWithCachedHome()
        inject(Reply.Foreground(av.appId))
        deck.returnToFireTV()
        inject(sources, Reply.Switched("switch-2"))
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
    }

    @Test fun rejectedReturnKeepsHomeReportForDelayedInputList() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        link.close()
        advanceTimeBy(1_001)
        inject(registered)
        deck.returnToFireTV()
        inject(home, Reply.Rejected("switch-2"))
        assertEquals(Problem.SWITCH, state.problem)
        inject(sources)
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun returnRejectionAfterDiscoveryFailureRechecksManualHome() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Rejected(WebOs.INPUTS))
        assertTrue(state.hasDialog)
        inject(Reply.Rejected("switch-2"))
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        inject(sources)
        assertNull(recovery.value)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun returnRejectionAfterInputTimeoutStillAllowsLateCorrection() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(7_999)
        deck.returnToFireTV()
        advanceTimeBy(2)
        assertTrue(state.hasDialog)
        inject(Reply.Rejected("switch-2"))
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        inject(remapped)
        assertEquals(game.id, state.away)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun returnRejectionBeforeDiscoveryFailureAlsoDismissesManualHome() = runTest {
        returnDuringDiscovery()
        inject(home, Reply.Rejected("switch-2"), Reply.Rejected(WebOs.INPUTS))
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun failedDiscoveryAndRejectedReturnStillOfferRetryWhenAway() = runTest {
        returnDuringDiscovery()
        inject(Reply.Rejected(WebOs.INPUTS), Reply.Rejected("switch-2"))
        assertEquals(game.id, state.away)
        assertEquals(Problem.SWITCH, state.problem)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id, stick.id), link.switches)
    }

    @Test fun discoveryDropsConfirmedInputIfPortDisappears() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Switched("switch-1"), Reply.Sources(listOf(stick)))
        assertNull(state.active)
        assertEquals(game.id, state.away)
    }

    @Test fun oldDiscoveryTimeoutCannotInvalidateAReconnectedList() = runTest {
        ready()
        deck.turnScreenOff()
        link.close()
        advanceTimeBy(1_001)
        inject(registered)
        link.close()
        advanceTimeBy(2_001)
        inject(registered, sources)
        advanceTimeBy(9_000)
        assertEquals(Discovery.CURRENT, state.discovery)
        assertTrue(state.wakeDialog)
    }

    @Test fun restoredLegacyWakeWaitsForFreshOkAndClearsAfterSuccess() = runTest {
        ready()
        deck.turnScreenOff()
        inject(Reply.Rejected("screen-1", missingService = true), Reply.ScreenChanged("screen-legacy-2"))
        deck.turnScreenOn()
        start()
        inject(registered, sources, home)
        assertTrue(state.wakeDialog)
        assertEquals(2, link.commands.size)
        deck.turnScreenOn()
        assertEquals("ssap://com.webos.service.tv.power/turnOnScreen", link.commands.last().getString("uri"))
        inject(Reply.ScreenChanged("screen-legacy-1"))
        assertNull(recovery.value)
    }

    @Test fun restoredReturnUsesSamePortButNeverReplaysTheOldCommand() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        start()
        inject(registered, sources, away)
        assertEquals(game.id, state.away)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
        inject(home)
        assertNull(recovery.value)
    }

    private fun TestScope.recreateTask(saved: SavedRecovery? = recovery.value): MutableStateFlow<SavedRecovery?> {
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(saved) }
        val snapshot = ObjectInputStream(bytes.toByteArray().inputStream()).use { it.readObject() as SavedRecovery? }
        return MutableStateFlow(snapshot).also { start(it) }
    }

    @Test fun restoredCachedDismissalWaitsForRemapAndFreshOk() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(8_001)
        assertFalse(state.hasDialog)
        val task = recreateTask()
        inject(registered, home)
        assertFalse(state.hasDialog)
        inject(remapped)
        assertEquals(game.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id, true), task.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
        inject(Reply.Switched("switch-1"))
        assertNull(task.value)
    }

    @Test fun restoredCachedDepartureIsNotProofOfReturnOnRemap() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, Reply.Rejected(WebOs.INPUTS))
        val task = recreateTask()
        inject(registered, away, remapped)
        assertEquals(stick.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id), task.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
    }

    @Test fun restoredDepartureRecognizesHomeIfDiscoveryFailsAgain() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, Reply.Rejected(WebOs.INPUTS))
        deck.returnToFireTV()
        val task = recreateTask()
        inject(registered, home)
        assertTrue(state.hasDialog)
        assertTrue(link.switches.isEmpty())
        inject(Reply.Rejected(WebOs.INPUTS))
        assertFalse(state.hasDialog)
        assertTrue(state.inputs.isEmpty())
        inject(sources)
        assertNull(task.value)
    }

    @Test fun restoredVerifiedDepartureCanUseCachedHomeAfterTimeout() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        val task = recreateTask()
        inject(registered, home)
        assertTrue(state.hasDialog)
        advanceTimeBy(8_001)
        assertFalse(state.hasDialog)
        inject(remapped)
        assertEquals(game.id, state.away)
        deck.cancelReturn()
        assertNull(task.value)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun restoredRejectionCanRecognizeFirstReportOnlyWithinOriginalWindow() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Rejected("switch-1"))
        val rejection = recovery.value
        advanceTimeBy(1_999)
        val timely = recreateTask(rejection)
        inject(registered, away, sources)
        assertEquals(Recovery.Return(game.id, stick.id, true), timely.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
        advanceTimeBy(1)
        val expired = recreateTask(rejection)
        inject(registered, away, sources)
        assertFalse(state.hasDialog)
        assertNull(expired.value)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun restoredProvisionalRejectionCanStillBeDisproved() = runTest {
        reconnectAfterRejection()
        inject(away)
        assertTrue(state.hasDialog)
        val task = recreateTask()
        advanceTimeBy(2_000)
        inject(registered, away, remapped)
        assertFalse(state.hasDialog)
        assertNull(task.value)
        deck.returnToFireTV()
        assertTrue(link.switches.isEmpty())
    }

    @Test fun restoredTimelyDepartureCanBeVerifiedWithoutAnotherForeground() = runTest {
        reconnectAfterRejection()
        inject(home)
        advanceTimeBy(8_001)
        val task = recreateTask()
        inject(registered, remapped)
        assertEquals(Recovery.Return(game.id, stick.id, true), task.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
    }

    @Test fun hiddenReturnCannotTransferToAnotherPortOrCertificate() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(8_001)
        val original = store.saved
        assertNotNull(recovery.value)
        for (replacement in listOf(original.copy(home = game.id), original.copy(pairing = Pairing("other", "saved")))) {
            store.saved = replacement
            val task = recreateTask()
            inject(registered, home, remapped)
            assertNull(task.value)
            assertFalse(state.hasDialog)
            assertTrue(link.switches.isEmpty())
        }
    }

    @Test fun pendingCardCommitCannotEraseRecoveryDuringTaskLoad() = runTest {
        ready()
        val wake = Recovery.Wake(true)
        val back = Recovery.Return(game.id, stick.id, departed = true)
        val wakeTask = MutableStateFlow(SavedRecovery.capture(store.saved, wake))
        val returnTask = MutableStateFlow(SavedRecovery.capture(store.saved, back))
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.toggleDisconnected()
        runCurrent()
        start(wakeTask)
        val waking = deck
        start(returnTask)
        gate.complete(Unit)
        runCurrent()
        assertEquals(wake, waking.state.value.recovery)
        assertEquals(back, state.recovery)
        assertFalse(waking.state.value.profile.showDisconnected)
        assertFalse(state.profile.showDisconnected)
        assertEquals(wake, wakeTask.value?.restore(store.saved))
        assertEquals(back, returnTask.value?.restore(store.saved))
    }

    @Test fun taskLoadValidatesReturnAgainstNewlyCommittedPort() = runTest {
        ready()
        val task = MutableStateFlow(SavedRecovery.capture(store.saved, Recovery.Return(game.id, stick.id)))
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.chooseHome(game.id)
        runCurrent()
        start(task)
        gate.complete(Unit)
        runCurrent()
        assertEquals(game.id, state.profile.home)
        assertFalse(state.hasDialog)
        assertNull(task.value)
    }

    @Test fun taskStateIsDiscardedForAnotherTvOrPort() = runTest {
        ready()
        deck.select(game.id)
        val saved = recovery.value!!
        val invalid = store.saved.copy(home = "HDMI_SETTINGS")
        val legacy = SavedRecovery.capture(invalid, Recovery.Return(game.id, "HDMI_SETTINGS"))
        assertNull(legacy!!.restore(invalid))
        assertNull(saved.restore(store.saved.copy(home = game.id)))
        assertNull(saved.restore(store.saved.copy(address = "10.0.0.9")))
        store.saved = store.saved.copy(pairing = Pairing("different", "other"))
        start()
        inject(registered, sources, home)
        assertNull(recovery.value)
        assertFalse(state.hasDialog)
    }

    @Test fun manualReturnRequiresEvidenceOfDeparture() = runTest {
        ready()
        deck.select(game.id)
        inject(home)
        assertEquals(game.id, state.away)
        inject(away, home, Reply.Switched("switch-1"))
        assertNull(state.away)
        assertEquals(stick.id, state.active)
        assertEquals(listOf(game.id), link.switches)
    }

    private fun checkedInput(input: Input, id: String = link.foregroundChecks.last()) =
        checkNotNull(WebOs.parse("""{"type":"response","id":"$id","payload":{"appId":"${input.appId}"}}"""))

    @Test fun silentSubscriptionStillDetectsManualReturnWithoutAnotherSwitch() = runTest {
        ready()
        advanceTimeBy(12_000)
        assertTrue(link.foregroundChecks.isEmpty())
        deck.select(game.id)
        inject(Reply.Switched("switch-1"))
        advanceTimeBy(4_999)
        assertTrue(link.foregroundChecks.isEmpty())
        advanceTimeBy(2)
        assertEquals(1, link.foregroundChecks.size)
        inject(checkedInput(stick))
        assertEquals(Recovery.Return(game.id, stick.id), state.recovery)
        advanceTimeBy(5_000)
        inject(checkedInput(game))
        assertEquals(Recovery.Return(game.id, stick.id, departed = true), state.recovery)
        advanceTimeBy(5_000)
        inject(checkedInput(stick))
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
        assertEquals(stick.id, state.active)
        advanceTimeBy(15_000)
        assertEquals(3, link.foregroundChecks.size)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun onlyLatestCheckCanConfirmReturnAndLiveReportsTakePriority() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        advanceTimeBy(10_001)
        val (first, second) = link.foregroundChecks
        assertNotEquals(first, second)
        inject(checkedInput(stick, first))
        assertTrue(state.hasDialog)
        inject(Reply.Foreground(av.appId), checkedInput(stick, second))
        assertEquals(av.id, state.active)
        assertTrue(state.hasDialog)
        advanceTimeBy(5_000)
        inject(checkedInput(stick))
        assertFalse(state.hasDialog)
        assertEquals(stick.id, state.active)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun checkBeforeFreshOkCannotHideLaterReturnDenial() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        advanceTimeBy(5_001)
        deck.returnToFireTV()
        inject(checkedInput(stick), Reply.Rejected("switch-2"))
        assertEquals(Problem.SWITCH, state.problem)
        assertTrue(state.hasDialog)
        advanceTimeBy(5_000)
        inject(checkedInput(stick))
        assertNull(state.problem)
        assertFalse(state.hasDialog)
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun checkReceivedBeforeRejectionDeadlineRestoresBlindReturnEvenIfProcessedLate() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(5_001)
        val check = link.foregroundChecks.single()
        val rejectedAt = testScheduler.currentTime
        inject(deniedSwitch("switch-1"))
        assertFalse(state.hasDialog)
        advanceTimeBy(2_100)
        inject(Reply.ForegroundCheck(check, away.copy(receivedAt = rejectedAt + 1_999)))
        assertEquals(Recovery.Return(game.id, stick.id, departed = true), state.recovery)
        assertEquals(game.id, state.active)
        assertNull(state.problem)
        assertEquals(listOf(game.id), link.switches)
        deck.returnToFireTV()
        assertEquals(listOf(game.id, stick.id), link.switches)
        inject(home)
        assertFalse(state.hasDialog)
    }

    @Test fun checkAtRejectionDeadlineCannotReopenReturn() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(5_001)
        inject(Reply.Rejected("switch-1"))
        advanceTimeBy(2_000)
        inject(checkedInput(game))
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH, state.problem)
        deck.returnToFireTV()
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun rejectionReceivedBeforeCardTimeoutStillAllowsTimelyCheckWhenBothAreQueued() = runTest {
        ready()
        advanceTimeBy(500)
        val pressed = testScheduler.currentTime
        deck.select(game.id)
        advanceTimeBy(9_999)
        assertEquals(Problem.TIMEOUT, state.problem)
        inject(Reply.Rejected("switch-1", receivedAt = pressed + 7_999))
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH, state.problem)
        inject(Reply.ForegroundCheck(link.foregroundChecks.single(), away.copy(receivedAt = pressed + 9_998)))
        assertEquals(Recovery.Return(game.id, stick.id, departed = true), state.recovery)
        assertNull(state.problem)
        advanceTimeBy(5_001)
        inject(checkedInput(stick))
        assertFalse(state.hasDialog)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun genericRejectionAtCardTimeoutPreservesBlindReturn() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(8_001)
        inject(Reply.Rejected("switch-1", receivedAt = 8_000))
        assertEquals(Problem.TIMEOUT, state.problem)
        assertTrue(state.hasDialog)
        deck.returnToFireTV()
        inject(Reply.Switched("switch-2"))
        assertFalse(state.hasDialog)
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun checkCanConfirmTimedOutCardAfterRejectionRetiresItsRequest() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(8_001)
        inject(Reply.Rejected("switch-1"), Reply.Switched("switch-1"))
        assertEquals(stick.id, state.active)
        assertEquals(Problem.TIMEOUT, state.problem)
        inject(checkedInput(game))
        assertEquals(game.id, state.active)
        assertNull(state.problem)
        assertTrue(state.hasDialog)
        inject(home)
        assertFalse(state.hasDialog)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun cancelRetiresChecksEvenDuringAnotherSwitchOrScreenOff() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(5_001)
        val stale = checkedInput(game)
        deck.cancelReturn()
        deck.select(game.id)
        inject(stale, home)
        assertEquals(Recovery.Return(game.id, stick.id), state.recovery)
        deck.cancelReturn()
        deck.turnScreenOff()
        inject(Reply.ScreenChanged("screen-3"))
        advanceTimeBy(20_000)
        assertTrue(state.wakeDialog)
        assertEquals(1, link.foregroundChecks.size)
        assertEquals(listOf(game.id, game.id), link.switches)
    }

    @Test fun cancellingAtCheckDeadlineDoesNotSendAfterDialogCloses() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(5_000)
        deck.cancelReturn()
        runCurrent()
        assertTrue(link.foregroundChecks.isEmpty())
    }

    @Test fun cancelRetiresQueuedCheckEvenAfterRejectionWindowElapsed() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(5_001)
        val rejectedAt = testScheduler.currentTime
        advanceTimeBy(2_000)
        inject(Reply.Rejected("switch-1", receivedAt = rejectedAt))
        val check = Reply.ForegroundCheck(link.foregroundChecks.single(), away.copy(receivedAt = rejectedAt + 1_999))
        link.replies.trySend(check).getOrThrow()
        deck.cancelReturn()
        runCurrent()
        assertFalse(state.hasDialog)
        inject(check.report)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
        deck.returnToFireTV()
        advanceTimeBy(10_001)
        assertEquals(1, link.foregroundChecks.size)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun unavailableCheckLeavesSubscriptionAndBlindReturnUsable() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        advanceTimeBy(5_001)
        inject(Reply.Rejected(link.foregroundChecks.single(), missingService = true))
        advanceTimeBy(15_000)
        assertEquals(1, link.foregroundChecks.size)
        assertNull(state.problem)
        assertTrue(state.hasDialog)
        deck.returnToFireTV()
        inject(home)
        assertFalse(state.hasDialog)
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    private fun deniedCheck(id: String) =
        checkNotNull(WebOs.parse("""{"type":"error","id":"$id","error":"401 insufficient permissions"}"""))

    @Test fun deniedForegroundCheckStopsOnlyPollingUntilReauthentication() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        advanceTimeBy(5_001)
        inject(deniedCheck(link.foregroundChecks.single()))
        advanceTimeBy(60_000)
        assertEquals(1, link.foregroundChecks.size)
        assertNull(state.problem)
        assertTrue(state.hasDialog)
        inject(home)
        assertFalse(state.hasDialog)
        deck.select(game.id)
        inject(away)
        advanceTimeBy(10_001)
        assertEquals(1, link.foregroundChecks.size)
        assertEquals(listOf(game.id, game.id), link.switches)
        link.close()
        advanceTimeBy(7_000)
        assertTrue(link.commands.isEmpty())
        inject(registered, sources)
        advanceTimeBy(5_001)
        inject(checkedInput(stick))
        assertFalse(state.hasDialog)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun liveInputUpdateDoesNotMaskCheckPermissionDenial() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(5_001)
        inject(away, deniedCheck(link.foregroundChecks.single()))
        advanceTimeBy(10_000)
        assertEquals(1, link.foregroundChecks.size)
        deck.returnToFireTV()
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun onlyDenialOfAnIssuedCheckStopsPollingEvenIfDelayed() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        advanceTimeBy(5_001)
        inject(Reply.Rejected(link.foregroundChecks.single()), deniedCheck("foreground-99"))
        advanceTimeBy(10_000)
        assertEquals(3, link.foregroundChecks.size)
        inject(deniedCheck(link.foregroundChecks[1]))
        advanceTimeBy(10_000)
        assertEquals(3, link.foregroundChecks.size)
        inject(home)
        assertFalse(state.hasDialog)
    }

    @Test fun droppedCheckReconnectsBeforeCheckingAgainAndNeverRepeatsDeparture() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        link.writable = false
        advanceTimeBy(5_001)
        assertTrue(link.closed)
        assertEquals(Phase.OFFLINE, state.phase)
        advanceTimeBy(7_000)
        assertEquals(2, links.size)
        assertTrue(link.commands.isEmpty())
        inject(registered)
        advanceTimeBy(5_001)
        inject(checkedInput(stick))
        assertTrue(state.hasDialog)
        inject(sources)
        assertFalse(state.hasDialog)
        assertEquals(stick.id, state.active)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun queuedDepartureBeforeCardPressCannotCloseBlindReturn() = runTest {
        ready()
        advanceTimeBy(100)
        link.replies.trySend(away.copy(receivedAt = 99)).getOrThrow()
        deck.select(game.id)
        inject(home, Reply.Switched("switch-1"), away)
        assertEquals(game.id, state.active)
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun releaseAndFreshOkDoNotMakePreSelectionDepartureValid() = runTest {
        ready()
        advanceTimeBy(100)
        deck.select(game.id)
        deck.returnToFireTV()
        inject(away.copy(receivedAt = 99), home, away, Reply.Rejected("switch-2"))
        assertEquals(game.id, state.away)
        assertEquals(Problem.SWITCH, state.problem)
        deck.returnToFireTV()
        assertEquals(listOf(game.id, stick.id, stick.id), link.switches)
    }

    @Test fun lateListCannotReinterpretAppFromBeforeSelectionAsDeparture() = runTest {
        ready()
        inject(Reply.Foreground("old.console", receivedAt = 0))
        advanceTimeBy(1)
        deck.select(game.id)
        inject(Reply.Sources(listOf(game.copy(appId = "old.console"), stick)), home)
        assertEquals(Recovery.Return(game.id, stick.id), state.recovery)
        inject(Reply.Foreground("old.console"), home)
        assertFalse(state.hasDialog)
    }

    @Test fun staleHomeReportDoesNotDisableFireTvCardAfterTimeout() = runTest {
        ready()
        inject(away)
        advanceTimeBy(100)
        deck.select(stick.id)
        inject(home.copy(receivedAt = 99))
        advanceTimeBy(8_001)
        assertEquals(game.id, state.active)
        deck.select(stick.id)
        assertEquals(listOf(stick.id, stick.id), link.switches)
    }

    @Test fun cancelNeverSendsAnotherSwitch() = runTest {
        ready()
        deck.select(game.id)
        deck.cancelReturn()
        inject(Reply.Switched("switch-1"), away)
        deck.returnToFireTV()
        assertNull(state.away)
        assertEquals(listOf(game.id), link.switches)
        deck.select(stick.id)
        inject(Reply.Switched("switch-2"))
        assertEquals(stick.id, state.active)
    }

    @Test fun foregroundConfirmsFireTvCardBeforeTimeoutWithoutSwitchReply() = runTest {
        ready()
        inject(away)
        deck.select(stick.id)
        advanceTimeBy(7_999)
        inject(home)
        advanceTimeBy(2)
        assertEquals(stick.id, state.active)
        assertNull(state.problem)
        assertFalse(state.hasDialog)
        deck.select(game.id)
        assertEquals(listOf(stick.id, game.id), link.switches)
    }

    @Test fun lateForegroundClearsCardTimeoutWithoutOfferingReturn() = runTest {
        ready()
        inject(away)
        deck.select(stick.id)
        advanceTimeBy(8_000)
        runCurrent()
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH_TIMEOUT, state.problem)
        inject(Reply.Foreground("settings"))
        assertEquals(Problem.SWITCH_TIMEOUT, state.problem)
        inject(home)
        assertEquals(stick.id, state.active)
        assertNull(state.problem)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun lateHomeCardRejectionDoesNotMaskConfirmationOfTheSelectedPort() = runTest {
        ready()
        inject(away)
        deck.select(stick.id)
        advanceTimeBy(8_001)
        inject(Reply.Rejected("switch-1"), Reply.Switched("switch-1"), Reply.Foreground(av.appId))
        assertEquals(Problem.SWITCH_TIMEOUT, state.problem)
        inject(home)
        assertEquals(stick.id, state.active)
        assertNull(state.problem)
        assertFalse(state.hasDialog)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun lateHomeCardAcknowledgementClearsOnlyItsOwnTimeout() = runTest {
        ready()
        inject(away)
        deck.select(stick.id)
        advanceTimeBy(8_001)
        inject(Reply.Switched("switch-1"))
        assertEquals(stick.id, state.active)
        assertNull(state.problem)
        inject(away)
        deck.select(stick.id)
        advanceTimeBy(8_001)
        deck.select(av.id)
        inject(Reply.Switched("switch-2"))
        assertEquals(game.id, state.active)
        assertEquals(av.id, state.away)
        assertEquals(listOf(stick.id, stick.id, av.id), link.switches)
    }

    @Test fun staleHomeBeforeCardPressCannotConfirmNewSwitch() = runTest {
        ready()
        inject(away)
        advanceTimeBy(100)
        deck.select(stick.id)
        inject(home.copy(receivedAt = 99), away)
        advanceTimeBy(8_001)
        assertEquals(Problem.SWITCH_TIMEOUT, state.problem)
        inject(home)
        assertNull(state.problem)
    }

    @Test fun laterListCanConfirmHomeCardWithoutAnotherForeground() = runTest {
        ready()
        inject(away)
        deck.select(stick.id)
        inject(Reply.Foreground("new.stick"))
        advanceTimeBy(8_001)
        assertEquals(Problem.SWITCH_TIMEOUT, state.problem)
        inject(Reply.Sources(listOf(game, stick.copy(appId = "new.stick"))))
        assertEquals(stick.id, state.active)
        assertNull(state.problem)
    }

    @Test fun outgoingRejectionDismissesButRejectedReturnCanBeRetried() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Rejected("switch-1"))
        assertEquals(Problem.SWITCH, state.problem)
        assertNull(state.away)
        deck.select(game.id)
        inject(away, Reply.Switched("switch-2"))
        deck.returnToFireTV()
        inject(Reply.Rejected("switch-3"))
        assertEquals(game.id, state.away)
        assertEquals(Problem.SWITCH, state.problem)
        deck.returnToFireTV()
        inject(home)
        assertNull(state.away)
        assertEquals(listOf(game.id, game.id, stick.id, stick.id), link.switches)
    }

    private fun TestScope.deniedSwitch(id: String) = checkNotNull(WebOs.parse(
        """{"type":"error","id":"$id","error":"401 insufficient permissions","payload":{}}""",
        testScheduler.currentTime,
    ))

    @Test fun switchPermissionDenialPreservesReturnIfTheTvStillChangesInputs() = runTest {
        ready()
        deck.select(game.id)
        inject(deniedSwitch("switch-1"))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertFalse(state.hasDialog)
        assertEquals(stick.id, state.active)

        inject(away)
        assertEquals(game.id, state.away)
        assertNull(state.problem)
        deck.returnToFireTV()
        inject(deniedSwitch("switch-2"))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertEquals(game.id, state.away)
        inject(home)
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertEquals(listOf(game.id, stick.id), link.switches)

        deck.select(game.id)
        assertNull(state.problem)
        assertEquals(listOf(game.id, stick.id, game.id), link.switches)
    }

    @Test fun cancelAfterDeniedReturnKeepsAdviceUntilSettingsOpen() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Switched("switch-1"))
        deck.returnToFireTV()
        inject(deniedSwitch("switch-2"))
        deck.cancelReturn()
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        deck.dismissSwitchPermissionNotice()
        inject(home)
        assertNull(state.problem)
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun deniedCardSurvivesReconnectAndRefreshWithoutReplayingSwitch() = runTest {
        ready()
        deck.select(game.id)
        inject(deniedSwitch("switch-1"))
        link.close()
        runCurrent()
        assertEquals(Problem.UNREACHABLE, state.problem)
        advanceTimeBy(1_001)
        inject(registered, home, sources)
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        advanceTimeBy(1_000)
        deck.connect(address)
        runCurrent()
        inject(registered, home, sources)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        deck.dismissSwitchPermissionNotice()
        assertNull(state.problem)
        assertEquals(listOf(game.id), links.flatMap { it.switches })
    }

    @Test fun cachedTargetCannotClearCardDenialIfFreshListDisprovesIt() = runTest {
        ready()
        deck.select(game.id)
        inject(deniedSwitch("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, remapped)
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        inject(home)
        assertEquals(game.id, state.away)
        assertNull(state.problem)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun rotatedKeyClearsDeniedCardWithoutRetry() = runTest {
        ready()
        deck.select(game.id)
        inject(deniedSwitch("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(Reply.Registered("renewed"), home, sources)
        assertEquals("renewed", store.saved.pairing?.key)
        assertNull(state.problem)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun returnDenialSurvivesReconnectAndRefreshUntilSettingsOpen() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        deck.returnToFireTV()
        inject(deniedSwitch("switch-2"))
        link.close()
        runCurrent()
        assertEquals(Problem.UNREACHABLE, state.problem)
        advanceTimeBy(1_001)
        inject(registered, away, sources, home)
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        deck.connect(address)
        runCurrent()
        inject(registered, home, sources)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        deck.dismissSwitchPermissionNotice()
        assertNull(state.problem)
        assertEquals(listOf(game.id, stick.id), links.flatMap { it.switches })
    }

    @Test fun repeatedProvisionalDepartureCannotEraseNewerReturnDenial() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        inject(deniedSwitch("switch-2"), away)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        inject(sources, home)
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun renewedPairingRetiresPermissionNoticeWithoutRetryingReturn() = runTest {
        returnDuringDiscovery()
        inject(deniedSwitch("switch-2"), Reply.Rejected(WebOs.INPUTS), home)
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        deck.connect(address, pairAgain = true)
        runCurrent()
        assertEquals("pin", link.pin)
        assertNull(link.key)
        inject(Reply.Prompt, Reply.Registered("renewed"), home, sources)
        assertNull(state.problem)
        assertEquals("renewed", store.saved.pairing?.key)
        assertEquals(listOf(game.id, stick.id), links.flatMap { it.switches })
    }

    @Test fun deniedReturnCannotMaskCertificateChangeOrFollowReplacementTv() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        deck.returnToFireTV()
        inject(deniedSwitch("switch-2"))
        link.replies.close(SSLHandshakeException("changed"))
        runCurrent()
        deck.cancelReturn()
        assertEquals(Problem.CERTIFICATE, state.problem)
        peerFingerprint = "replacement"
        deck.reviewCertificate()
        runCurrent()
        assertEquals(Phase.VERIFYING, state.phase)
        deck.trustCertificate(peerFingerprint)
        runCurrent()
        assertNull(link.key)
        inject(Reply.Registered("new"), home, sources)
        assertEquals(Phase.READY, state.phase)
        assertNull(state.problem)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun successfulRetryClearsReturnPermissionDenial() = runTest {
        ready()
        deck.select(game.id)
        inject(away, Reply.Switched("switch-1"))
        deck.returnToFireTV()
        inject(deniedSwitch("switch-2"))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        advanceTimeBy(48_001)
        assertEquals(listOf(game.id, stick.id), link.switches)
        deck.returnToFireTV()
        inject(Reply.Switched("switch-3"), home)
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        assertEquals(listOf(game.id, stick.id, stick.id), link.switches)
    }

    @Test fun permissionDenialAfterTargetForegroundKeepsReturnWithoutWarning() = runTest {
        ready()
        deck.select(game.id)
        inject(away, deniedSwitch("switch-1"))
        assertEquals(game.id, state.active)
        assertNull(state.problem)
        advanceTimeBy(8_001)
        assertNull(state.problem)
        assertEquals(Recovery.Return(game.id, stick.id, true), recovery.value?.restore(store.saved))
        deck.returnToFireTV()
        inject(home)
        assertFalse(state.hasDialog)
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun overlayCannotReviveDenialAfterConfirmedSwitch() = runTest {
        ready()
        deck.select(game.id)
        inject(away, Reply.Foreground("settings"), deniedSwitch("switch-1"))
        assertNull(state.active)
        assertNull(state.problem)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        inject(away, home)
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun refreshedListCanConfirmTargetBehindOverlayBeforeLateDenial() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Sources(listOf(stick)), away, Reply.Foreground("settings"))
        inject(sources, deniedSwitch("switch-1"))
        assertNull(state.problem)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        deck.returnToFireTV()
        inject(deniedSwitch("switch-2"))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun deniedSwitchKeepsUnmappedDepartureUntilCorrectedList() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Sources(listOf(stick)), away, deniedSwitch("switch-1"))
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        advanceTimeBy(500)
        inject(sources)
        assertEquals(game.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        assertNull(state.problem)
        advanceTimeBy(8_001)
        assertNull(state.problem)
        assertEquals(listOf(game.id), link.switches)
        deck.returnToFireTV()
        assertEquals(listOf(game.id, stick.id), link.switches)
        inject(home)
        assertNull(recovery.value)
    }

    @Test fun unresolvedDepartureBeforeRejectionSurvivesOverlayAndTaskRestore() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Sources(listOf(stick)), away, Reply.Foreground("settings"), Reply.Rejected("switch-1"))
        advanceTimeBy(2_001)
        val task = recreateTask()
        inject(registered, sources)
        assertEquals(Recovery.Return(game.id, stick.id, true), task.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun changedAppBeforeDenialCanBeIdentifiedBehindOverlay() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Foreground("new.console"), Reply.Foreground("settings"), deniedSwitch("switch-1"))
        advanceTimeBy(2_001)
        inject(Reply.Sources(listOf(game.copy(appId = "new.console"), stick)))
        assertNull(state.active)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        assertNull(state.problem)
        deck.returnToFireTV()
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun changedAppAfterDenialUsesOriginalReceiptTimeWhenListArrivesLate() = runTest {
        ready()
        deck.select(game.id)
        inject(deniedSwitch("switch-1"))
        advanceTimeBy(2_001)
        inject(Reply.Foreground("new.console", receivedAt = 1_999))
        inject(Reply.Sources(listOf(game.copy(appId = "new.console"), stick)))
        assertEquals(game.id, state.active)
        assertEquals(game.id, state.away)
        assertNull(state.problem)
        inject(home)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun correctedAppCannotQualifyAReportAtTheDeadline() = runTest {
        ready()
        deck.select(game.id)
        inject(deniedSwitch("switch-1"), Reply.Foreground("settings"))
        advanceTimeBy(2_000)
        inject(Reply.Foreground("new.console"), Reply.Sources(listOf(game.copy(appId = "new.console"), stick)))
        assertEquals(game.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
    }

    @Test fun unrelatedDepartureDoesNotHideSwitchPermissionDenial() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Foreground(av.appId), deniedSwitch("switch-1"))
        assertEquals(av.id, state.active)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertEquals(game.id, state.away)
    }

    @Test fun correctedPortClearsCardDenialEvenWithReturnOpen() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Foreground(av.appId), deniedSwitch("switch-1"))
        advanceTimeBy(2_001)
        inject(correctedConsole)
        assertEquals(game.id, state.active)
        assertNull(state.problem)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        inject(home)
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun correctedPortBehindOverlayRetiresSwitchBeforeDenial() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Foreground(av.appId), Reply.Foreground("settings"), sources, correctedConsole)
        inject(deniedSwitch("switch-1"))
        assertNull(state.active)
        assertNull(state.problem)
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        inject(deniedSwitch("switch-2"))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun correctedPortRestoresReturnOnlyForTimelyReportsAfterDenial() = runTest {
        ready()
        deck.select(game.id)
        inject(deniedSwitch("switch-1"))
        advanceTimeBy(2_001)
        inject(Reply.Foreground(av.appId, receivedAt = 1_999), Reply.Foreground("settings"))
        inject(Reply.Sources(listOf(stick, av)), sources, correctedConsole)
        assertNull(state.problem)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        inject(home, sources)
        deck.select(game.id)
        inject(deniedSwitch("switch-2"))
        advanceTimeBy(2_000)
        inject(Reply.Foreground(av.appId), correctedConsole)
        assertEquals(game.id, state.active)
        assertFalse(state.hasDialog)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertEquals(listOf(game.id, game.id), link.switches)
    }

    @Test fun timelyTargetAfterOtherInputClearsOnlyTheCardDenial() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Foreground(av.appId), deniedSwitch("switch-1"))
        advanceTimeBy(500)
        inject(away)
        assertNull(state.problem)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        inject(home)
        assertNull(state.problem)
        assertFalse(state.hasDialog)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun cardNoticeUsesReceiptTimeEvenWhenAnotherInputAlreadyOpenedReturn() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Foreground(av.appId))
        val denial = deniedSwitch("switch-1")
        advanceTimeBy(2_100)
        inject(denial, away.copy(receivedAt = 2_000))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        inject(home)
        deck.select(game.id)
        inject(Reply.Foreground(av.appId), deniedSwitch("switch-2"))
        advanceTimeBy(2_100)
        inject(away.copy(receivedAt = 4_099))
        assertNull(state.problem)
        deck.returnToFireTV()
        inject(deniedSwitch("switch-3"), home)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertEquals(listOf(game.id, game.id, stick.id), link.switches)
    }

    @Test fun correctedListClearsCardDenialBeforeResolvingLaterManualHome() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Foreground(av.appId), deniedSwitch("switch-1"))
        inject(Reply.Sources(listOf(stick, av)), away, Reply.Foreground("settings"))
        advanceTimeBy(2_001)
        inject(sources, home)
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun timelyHomeCardConfirmationClearsDenialWithoutInventingReturn() = runTest {
        ready()
        inject(away)
        deck.select(stick.id)
        inject(deniedSwitch("switch-1"))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        advanceTimeBy(500)
        inject(home)
        assertNull(state.problem)
        assertFalse(state.hasDialog)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun lateSwitchRejectionCannotUndoObservedDeparture() = runTest {
        ready()
        deck.select(game.id)
        inject(away, Reply.Rejected("switch-1"))
        assertEquals(game.id, state.away)
        assertNull(state.problem)
        deck.returnToFireTV()
        assertEquals(listOf(game.id, stick.id), link.switches)
        inject(home)
        assertNull(recovery.value)
    }

    @Test fun departureAfterRejectionReinstatesOnlyTheRequestedReturn() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Rejected("switch-1"))
        advanceTimeBy(50)
        inject(Reply.Foreground(av.appId))
        assertFalse(state.hasDialog)
        inject(away)
        assertEquals(Recovery.Return(game.id, stick.id, true), recovery.value?.restore(store.saved))
        deck.returnToFireTV()
        assertEquals(listOf(game.id, stick.id), link.switches)
        inject(home)
        assertFalse(state.hasDialog)
    }

    @Test fun rejectedSwitchRecognizesDepartureAfterSameTvReconnectBeforeDiscovery() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Rejected("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(away)
        assertFalse(state.hasDialog)
        inject(registered, away)
        assertEquals(Recovery.Return(game.id, stick.id, false), recovery.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
        advanceTimeBy(2_000)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
        inject(Reply.Switched("switch-2"), sources)
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
    }

    private fun TestScope.reconnectAfterRejection() {
        ready()
        deck.select(game.id)
        inject(Reply.Rejected("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered)
    }

    @Test fun timelyDepartureCanBeMappedAfterRejectionWindowCloses() = runTest {
        reconnectAfterRejection()
        inject(home)
        assertFalse(state.hasDialog)
        advanceTimeBy(999)
        inject(home, remapped)
        assertEquals(game.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id, true), recovery.value?.restore(store.saved))
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun mainThreadDelayCannotDisqualifyTimelyForeground() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Rejected("switch-1", receivedAt = 0))
        advanceTimeBy(2_020)
        inject(away.copy(receivedAt = 1_999))
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
    }

    @Test fun delayedRejectionHandlingCannotExtendWindow() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(30)
        inject(Reply.Rejected("switch-1", receivedAt = 0))
        advanceTimeBy(1_971)
        inject(away.copy(receivedAt = 2_001))
        assertEquals(game.id, state.active)
        assertFalse(state.hasDialog)
    }

    @Test fun delayedListCannotQualifyDepartureReportedAtRejectionDeadline() = runTest {
        reconnectAfterRejection()
        inject(Reply.Foreground(av.appId))
        advanceTimeBy(999)
        inject(home, remapped)
        assertEquals(game.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun freshListRetractsCachedDepartureThatWasActuallyHome() = runTest {
        reconnectAfterRejection()
        inject(away)
        assertTrue(state.hasDialog)
        inject(remapped)
        assertEquals(stick.id, state.active)
        assertNull(recovery.value!!.restore(store.saved))
        deck.returnToFireTV()
        assertTrue(link.switches.isEmpty())
        inject(home)
        assertEquals(game.id, state.away)
    }

    @Test fun ambiguousListRetractsProvisionalReturnAfterRejection() = runTest {
        reconnectAfterRejection()
        inject(away)
        advanceTimeBy(2_000)
        inject(Reply.Sources(listOf(game, stick.copy(appId = game.appId))))
        assertNull(state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value!!.restore(store.saved))
        deck.returnToFireTV()
        assertTrue(link.switches.isEmpty())
        inject(sources)
        assertEquals(game.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun missingPortRetainsTimelyDepartureAcrossReconnectAndOverlay() = runTest {
        reconnectAfterRejection()
        inject(away, Reply.Sources(listOf(stick)), Reply.Foreground("settings"))
        assertFalse(state.hasDialog)
        link.close()
        advanceTimeBy(2_001)
        inject(registered, away, sources)
        assertEquals(game.id, state.away)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun emptyListCannotAuthorizeReplayOrLoseEvidenceOnTaskRestore() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        inject(Reply.Sources(emptyList()))
        assertFalse(state.hasDialog)
        advanceTimeBy(8_001)
        assertNull(state.problem)
        val task = recreateTask()
        inject(registered, Reply.Rejected(WebOs.INPUTS))
        assertFalse(state.hasDialog)
        inject(sources)
        assertEquals(Recovery.Return(game.id, stick.id, true), task.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
    }

    @Test fun hiddenReturnAcceptsLateSuccessWithoutTimeoutOrReopening() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        inject(Reply.Sources(emptyList()))
        advanceTimeBy(8_001)
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        inject(Reply.Switched("switch-2"), sources)
        assertEquals(stick.id, state.active)
        assertNull(recovery.value)
        assertFalse(state.hasDialog)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun matchingReturnSuccessAfterListCorrectionStillCompletes() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        inject(Reply.Sources(listOf(game, stick.copy(appId = game.appId))), sources)
        assertEquals(game.id, state.away)
        inject(Reply.Switched("switch-2"))
        assertFalse(state.hasDialog)
        assertEquals(stick.id, state.active)
        assertNull(recovery.value)
    }

    @Test fun hiddenReturnRejectionRetiresOnlyTheMatchingRequest() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        inject(Reply.Sources(emptyList()), Reply.Rejected("switch-2"), Reply.Switched("switch-2"))
        assertNull(state.problem)
        inject(sources)
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id, stick.id), link.switches)
    }

    @Test fun emptyListCannotHideAPermissionReplyToAnExplicitReturn() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        inject(Reply.Sources(emptyList()), deniedSwitch("switch-1"))
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        inject(deniedSwitch("switch-2"), Reply.Switched("switch-2"))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertFalse(state.hasDialog)
        inject(sources, home)
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertFalse(state.hasDialog)
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun latePermissionReplyExplainsHomeCardTimeoutUntilAnotherCommand() = runTest {
        ready()
        inject(away)
        deck.select(stick.id)
        advanceTimeBy(8_001)
        assertEquals(Problem.SWITCH_TIMEOUT, state.problem)
        inject(deniedSwitch("switch-1"))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertFalse(state.hasDialog)
        deck.select(av.id)
        inject(deniedSwitch("switch-1"))
        assertEquals(av.id, state.away)
        assertNull(state.problem)
        assertEquals(listOf(stick.id, av.id), link.switches)
    }

    @Test fun hiddenReturnCannotReplayOrConsumeFreshOkAfterReconnect() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        inject(Reply.Sources(listOf(stick)))
        link.close()
        advanceTimeBy(2_001)
        inject(registered, sources)
        assertTrue(link.switches.isEmpty())
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        inject(Reply.Switched("switch-2"))
        assertEquals(game.id, state.away)
        assertEquals(listOf(stick.id), link.switches)
        inject(Reply.Switched("switch-3"))
        assertFalse(state.hasDialog)
    }

    @Test fun hiddenReturnCannotBlockOrOverrideANewCard() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        inject(Reply.Sources(listOf(stick, av)))
        deck.select(av.id)
        inject(Reply.Switched("switch-2"), Reply.Switched("switch-3"), sources)
        assertEquals(listOf(stick.id, av.id), link.switches)
        assertEquals(av.id, state.active)
        assertEquals(av.id, state.away)
    }

    @Test fun lateResolutionAfterMissingPortHonorsInterveningManualReturn() = runTest {
        reconnectAfterRejection()
        inject(away, Reply.Sources(listOf(stick)), home, Reply.Foreground("launcher"))
        advanceTimeBy(2_000)
        inject(sources)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
        deck.returnToFireTV()
        assertTrue(link.switches.isEmpty())
    }

    @Test fun cancelWhileDepartureIsUnresolvedPreventsLaterReinstatement() = runTest {
        reconnectAfterRejection()
        inject(away, Reply.Sources(emptyList()))
        advanceTimeBy(2_000)
        deck.cancelReturn()
        inject(sources)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun changingAndRestoringPortDoesNotReviveUnresolvedDeparture() = runTest {
        reconnectAfterRejection()
        val other = Input("HDMI_3", "PC", "tv.pc", true)
        inject(away, Reply.Sources(listOf(stick, other)))
        deck.chooseHome(other.id)
        runCurrent()
        deck.chooseHome(stick.id)
        runCurrent()
        inject(sources)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun disprovedProvisionalReturnCannotTimeOutOverAnotherInput() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
        inject(remapped)
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
        advanceTimeBy(8_001)
        assertNull(state.problem)
        deck.select(game.id)
        assertEquals(listOf(stick.id, game.id), link.switches)
    }

    @Test fun confirmedHomeClearsElapsedReturnTimeout() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(Problem.TIMEOUT, state.problem)
        inject(remapped)
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun confirmedHomeClearsReturnRejectionButNotUnrelatedSwitchFailure() = runTest {
        reconnectAfterRejection()
        inject(away)
        deck.returnToFireTV()
        inject(Reply.Rejected("switch-2"))
        assertEquals(Problem.SWITCH, state.problem)
        inject(remapped)
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        deck.select(game.id)
        inject(Reply.Rejected("switch-3"), away)
        assertEquals(Problem.SWITCH, state.problem)
    }

    @Test fun rejectedSwitchWithFailedDiscoveryRecognizesManualReturnAfterWindow() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Rejected("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, Reply.Rejected(WebOs.INPUTS))
        assertEquals(game.id, state.away)
        assertEquals(Recovery.Return(game.id, stick.id, true), recovery.value?.restore(store.saved))
        advanceTimeBy(2_000)
        inject(home)
        assertFalse(state.hasDialog)
        assertNull(recovery.value!!.restore(store.saved))
        assertEquals(Discovery.FAILED, state.discovery)
        assertTrue(state.inputs.isEmpty())
        deck.returnToFireTV()
        assertTrue(link.switches.isEmpty())
        inject(sources)
        assertNull(recovery.value)
    }

    @Test fun manualReturnRequiresDepartureAndSurvivesTwoMissingPortLists() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, home)
        assertTrue(state.hasDialog)
        inject(away)
        advanceTimeBy(8_001)
        link.close()
        advanceTimeBy(2_001)
        inject(registered, home)
        assertTrue(state.hasDialog)
        advanceTimeBy(7_999)
        assertTrue(state.hasDialog)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(Discovery.FAILED, state.discovery)
        assertFalse(state.hasDialog)
        assertTrue(state.inputs.isEmpty())
        assertTrue(link.switches.isEmpty())
    }

    private fun TestScope.reconnectWithCachedHome() {
        ready()
        deck.select(game.id)
        inject(away)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, home)
    }

    @Test fun cachedHomeCannotDismissReturnBeforeRemappedInputsArrive() = runTest {
        reconnectWithCachedHome()
        assertTrue(state.hasDialog)
        inject(remapped)
        assertEquals(game.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id, true), recovery.value?.restore(store.saved))
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun lateRemapRestoresReturnDismissedByCachedHomeAtTimeout() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(Discovery.FAILED, state.discovery)
        assertFalse(state.hasDialog)
        inject(remapped)
        assertEquals(game.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id, true), recovery.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun disconnectBeforeListKeepsReturnCorrectableOnNextConnection() = runTest {
        reconnectWithCachedHome()
        link.close()
        advanceTimeBy(2_001)
        inject(registered, remapped, home)
        assertEquals(game.id, state.active)
        assertEquals(game.id, state.away)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun permissionPromptKeepsUnverifiedReturnButRequiresFreshOk() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(8_001)
        link.close()
        advanceTimeBy(2_001)
        inject(Reply.Prompt, Reply.Registered("renewed"), remapped, home)
        assertEquals(game.id, state.away)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun explicitPairAgainKeepsHiddenReturnOnSamePinnedTv() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(8_001)
        link.close()
        advanceTimeBy(2_001)
        inject(Reply.Rejected(WebOs.REGISTER))
        assertEquals(Problem.PAIRING, state.problem)
        assertFalse(state.hasDialog)
        deck.connect(address, pairAgain = true)
        runCurrent()
        assertEquals("pin", link.pin)
        assertNull(link.key)
        inject(Reply.Prompt, Reply.Registered("renewed"), home, remapped)
        assertEquals("renewed", store.saved.pairing?.key)
        assertEquals(game.id, state.away)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    private fun TestScope.reviewAfterCachedReturn(fingerprint: String = "pin") {
        reconnectWithCachedHome()
        advanceTimeBy(8_001)
        link.close()
        advanceTimeBy(2_001)
        link.replies.close(SSLHandshakeException("handshake failed"))
        runCurrent()
        assertEquals(Problem.CERTIFICATE, state.problem)
        assertFalse(state.hasDialog)
        val connections = links.size
        peerFingerprint = fingerprint
        deck.reviewCertificate()
        runCurrent()
        assertEquals(Phase.VERIFYING, state.phase)
        assertEquals(connections, links.size)
        assertEquals(peerFingerprint, state.certificate)
    }

    @Test fun reviewingSameCertificateKeepsHiddenReturnButRequiresNewOk() = runTest {
        reviewAfterCachedReturn()
        deck.trustCertificate("wrong")
        assertEquals(Phase.VERIFYING, state.phase)
        deck.trustCertificate("pin")
        runCurrent()
        assertEquals("pin", link.pin)
        assertNull(link.key)
        inject(Reply.Prompt, Reply.Registered("renewed"), home, remapped)
        assertEquals(game.id, state.away)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun verifiedReplacementCannotInheritHiddenReturn() = runTest {
        reviewAfterCachedReturn("replacement")
        deck.trustCertificate(peerFingerprint)
        runCurrent()
        assertNull(link.key)
        assertNull(recovery.value)
        inject(registered, home, sources, away)
        assertEquals(peerFingerprint, store.saved.pairing?.fingerprint)
        assertFalse(state.hasDialog)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun discardFailedKeySaveRevalidatesHiddenReturnEvenAfterReadFailure() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        link.close()
        advanceTimeBy(1_001)
        store.broken = true
        inject(Reply.Registered("renewed"), home)
        advanceTimeBy(8_001)
        assertFalse(state.hasDialog)
        assertEquals(StorageFailure.SAVE, state.storageFailure)
        deck.load()
        runCurrent()
        assertEquals(StorageFailure.LOAD, state.storageFailure)
        store.broken = false
        deck.load()
        runCurrent()
        assertEquals("saved", link.key)
        inject(registered, remapped, home)
        assertEquals(game.id, state.away)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun pairingDifferentAddressDiscardsHiddenReturnBeforeApproval() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(8_001)
        enroll("10.0.0.9")
        assertNull(recovery.value)
        inject(registered, home, remapped)
        assertFalse(state.hasDialog)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun cachedDepartureCannotDoubleAsReturnWhenLateListRemapsOneReport() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, Reply.Rejected(WebOs.INPUTS), away)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        inject(remapped)
        assertEquals(stick.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id), recovery.value?.restore(store.saved))
        inject(home, away)
        assertFalse(state.hasDialog)
    }

    @Test fun staleTimeoutCannotConsumeInFlightReturnOrItsRejection() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(7_999)
        deck.returnToFireTV()
        inject(home)
        advanceTimeBy(2)
        assertTrue(state.hasDialog)
        inject(remapped, Reply.Rejected("switch-2"))
        assertEquals(Problem.SWITCH, state.problem)
        assertEquals(game.id, state.active)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id, stick.id), link.switches)
    }

    @Test fun confirmedReturnBeforeLateRemapCannotReopen() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(7_999)
        deck.returnToFireTV()
        advanceTimeBy(2)
        inject(Reply.Switched("switch-2"), remapped)
        assertEquals(stick.id, state.active)
        assertNull(recovery.value)
        assertFalse(state.hasDialog)
    }

    @Test fun cancelledReturnStaysClosedAfterFailedDiscoveryAndLateRemap() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, Reply.Rejected(WebOs.INPUTS))
        deck.cancelReturn()
        inject(remapped)
        assertNull(recovery.value)
        assertFalse(state.hasDialog)
    }

    @Test fun lateListCanStillValidateTimelyDepartureAfterRejectionAndTimeout() = runTest {
        reconnectAfterRejection()
        inject(home)
        advanceTimeBy(8_001)
        assertFalse(state.hasDialog)
        inject(remapped)
        assertEquals(Recovery.Return(game.id, stick.id, true), recovery.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
    }

    @Test fun lateListCanStillDisproveRejectedSwitchAfterDiscoveryTimeout() = runTest {
        reconnectAfterRejection()
        inject(away)
        advanceTimeBy(8_001)
        assertTrue(state.hasDialog)
        inject(remapped)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun singleForegroundCannotCountAsDepartureAndReturnAcrossRemap() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, remapped)
        assertEquals(stick.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id, false), recovery.value?.restore(store.saved))
        inject(home, away)
        assertFalse(state.hasDialog)
    }

    @Test fun foregroundBeforeAmbiguousListCannotDismissReturn() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, home, Reply.Sources(listOf(stick, game.copy(appId = stick.appId))))
        assertNull(state.active)
        assertTrue(state.hasDialog)
        inject(sources)
        assertFalse(state.hasDialog)
    }

    @Test fun bothForegroundEventsBeforeFailedDiscoveryStillConfirmManualReturn() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, home)
        assertTrue(state.hasDialog)
        inject(Reply.Rejected(WebOs.INPUTS))
        assertFalse(state.hasDialog)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun bothForegroundEventsBeforeRemapUseFreshPortIds() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, home, away, away)
        assertTrue(state.hasDialog)
        inject(remapped)
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun settingsBetweenDepartureAndReturnCannotHideRemappedInputs() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, home, Reply.Foreground("com.webos.app.settings"), away, remapped)
        assertEquals(stick.id, state.active)
        assertNull(recovery.value)
        deck.returnToFireTV()
        assertTrue(link.switches.isEmpty())
    }

    @Test fun overlayAfterManualReturnDoesNotLeaveReturnOpenOnFailedDiscovery() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, home, Reply.Foreground("com.webos.app.settings"), Reply.Rejected(WebOs.INPUTS))
        assertNull(state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value!!.restore(store.saved))
        deck.returnToFireTV()
        assertTrue(link.switches.isEmpty())
        inject(sources)
        assertNull(recovery.value)
    }

    @Test fun overlayFloodCannotReopenManualReturnAfterDiscoveryFailure() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, away, home, Reply.Rejected(WebOs.INPUTS))
        assertFalse(state.hasDialog)
        repeat(100) {
            inject(Reply.Foreground("overlay.$it"))
            assertFalse("Overlay $it reopened Return", state.hasDialog)
        }
        inject(sources)
        deck.returnToFireTV()
        assertTrue(link.switches.isEmpty())
    }

    @Test fun overlaysCannotEvictFreshHomeWhenMissingFromPartialList() = runTest {
        reconnectWithCachedHome()
        deck.returnToFireTV()
        inject(Reply.Sources(listOf(game, av)), home)
        repeat(64) { inject(Reply.Foreground("overlay.$it")) }
        inject(Reply.Foreground(av.appId))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        inject(sources)
        assertFalse(state.hasDialog)
    }

    @Test fun restoredGuardKeepsHomeThroughOverlaysAndLateSuccess() = runTest {
        returnDuringDiscovery()
        inject(Reply.Sources(emptyList()))
        val task = recreateTask()
        inject(registered)
        deck.returnToFireTV()
        inject(home)
        repeat(100) { inject(Reply.Foreground("overlay.$it")) }
        inject(Reply.Foreground(av.appId), Reply.Switched("switch-1"), sources)
        assertEquals(av.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(task.value)
    }

    @Test fun overlaysCannotEraseCachedDepartureAndHomeBeforeCorrection() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Switched("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, Reply.Foreground("settings"), away, Reply.Sources(emptyList()))
        deck.returnToFireTV()
        inject(home)
        repeat(65) { inject(Reply.Foreground("overlay.$it")) }
        inject(Reply.Foreground(av.appId), sources)
        assertEquals(av.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun overlayFloodCannotEraseTimelyDepartureAfterRejection() = runTest {
        reconnectAfterRejection()
        inject(Reply.Foreground(av.appId), away)
        advanceTimeBy(8_001)
        repeat(100) {
            inject(Reply.Foreground("overlay.$it"))
            assertEquals(game.id, state.away)
        }
        inject(sources)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun overlayEvictionKeepsFirstTimelyCopyOfRemappedHome() = runTest {
        reconnectAfterRejection()
        inject(Reply.Foreground("settings"), home, Reply.Foreground("launcher"))
        advanceTimeBy(999)
        inject(home)
        repeat(61) { inject(Reply.Foreground("overlay.$it")) }
        inject(home, remapped)
        assertEquals(game.id, state.active)
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun unknownTimelyAppSurvivesOverlayFloodAndTaskRestoration() = runTest {
        reconnectAfterRejection()
        val console = Reply.Foreground("new.console")
        inject(Reply.Foreground("settings"), console, Reply.Sources(emptyList()))
        advanceTimeBy(2_000)
        repeat(100) { inject(Reply.Foreground("overlay.$it")) }
        val task = recreateTask()
        inject(registered, Reply.Sources(listOf(game.copy(appId = console.appId), stick)))
        assertEquals(Recovery.Return(game.id, stick.id, true), task.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
    }

    @Test fun lateOverlayCannotReplaceLastTimelyReportInFullHistory() = runTest {
        reconnectAfterRejection()
        repeat(63) { inject(Reply.Foreground("early.$it")) }
        inject(Reply.Foreground("new.console"))
        advanceTimeBy(999)
        inject(Reply.Foreground("late.overlay"), Reply.Sources(listOf(game.copy(appId = "new.console"), stick)))
        assertEquals(Recovery.Return(game.id, stick.id, true), state.recovery)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun overlayEvictionCannotQualifyFirstDepartureAtDeadline() = runTest {
        reconnectAfterRejection()
        inject(Reply.Foreground("settings"))
        advanceTimeBy(999)
        inject(home)
        repeat(100) { inject(Reply.Foreground("overlay.$it")) }
        inject(home, remapped)
        assertEquals(game.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun repeatingOverlaysPreserveUnmappedDepartureAndLaterHome() = runTest {
        ready()
        deck.select(game.id)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, home, Reply.Foreground("new.console"))
        repeat(100) { inject(Reply.Foreground("settings"), Reply.Foreground("launcher")) }
        inject(home, Reply.Sources(listOf(game.copy(appId = "new.console"), stick)))
        assertEquals(stick.id, state.active)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun freshAmbiguousPortListSupersedesPreviousReturnMapping() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        link.close()
        advanceTimeBy(1_001)
        val ambiguous = Reply.Sources(listOf(stick, game.copy(appId = stick.appId)))
        inject(registered, ambiguous, home)
        assertTrue(state.hasDialog)
        link.close()
        advanceTimeBy(2_001)
        inject(registered, home)
        assertTrue(state.hasDialog)
        inject(sources)
        assertFalse(state.hasDialog)
    }

    @Test fun reconnectCannotExtendRejectionWindowOrTransferItToAnotherTv() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Rejected("switch-1"))
        link.close()
        advanceTimeBy(1_001)
        inject(registered, sources)
        advanceTimeBy(999)
        inject(away)
        assertFalse(state.hasDialog)
        inject(home)
        deck.select(game.id)
        inject(Reply.Rejected("switch-2"))
        enroll("10.0.0.9")
        inject(registered, home, sources, away)
        assertFalse(state.hasDialog)
        assertNull(recovery.value)
    }

    @Test fun cancelledExpiredOrSupersededRejectionNeverReopensReturn() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Rejected("switch-1"))
        deck.cancelReturn()
        inject(away)
        assertFalse(state.hasDialog)
        inject(home)
        deck.select(game.id)
        inject(Reply.Rejected("switch-2"))
        advanceTimeBy(2_001)
        inject(away)
        assertFalse(state.hasDialog)
        inject(home)
        deck.select(game.id)
        inject(Reply.Rejected("switch-3"))
        deck.turnScreenOff()
        inject(away)
        assertTrue(state.wakeDialog)
    }

    @Test fun delayedDisconnectReplaysOnlyExplicitReturnAfterAuthentication() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        deck.returnToFireTV()
        advanceTimeBy(20_000)
        assertEquals(Problem.TIMEOUT, state.problem)
        link.close()
        advanceTimeBy(1_001)
        assertTrue(link.commands.isEmpty())
        inject(registered)
        assertEquals(listOf(stick.id), link.switches)
        inject(Reply.Switched("switch-3"))
        assertFalse(state.hasDialog)
    }

    @Test fun cardCommitJustBeforeAuthenticationCannotSwallowQueuedWake() = runTest {
        ready()
        val editor = deck
        start(MutableStateFlow(null))
        inject(registered, home, sources)
        deck.turnScreenOff()
        deck.turnScreenOn()
        link.close()
        advanceTimeBy(1_001)
        editor.toggleDisconnected()
        inject(registered, home, sources)
        assertFalse(state.profile.showDisconnected)
        assertTrue(link.commands.first().getString("uri").endsWith("turnOnScreen"))
        deck.turnScreenOn()
        assertEquals(3, link.commands.size)
        inject(Reply.ScreenChanged("screen-3"))
        assertFalse(state.hasDialog)
    }

    @Test fun cardCommitJustBeforeAuthenticationKeepsReturnRetryableAfterEightSeconds() = runTest {
        ready()
        val editor = deck
        start(MutableStateFlow(null))
        inject(registered, home, sources)
        deck.select(game.id)
        deck.returnToFireTV()
        link.close()
        advanceTimeBy(1_001)
        editor.customize(game.id, Customization("Console"))
        inject(registered, away, sources)
        assertEquals("Console", state.title(game))
        assertEquals(listOf(stick.id), link.switches)
        advanceTimeBy(8_001)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id, stick.id), link.switches)
    }

    @Test fun portChangeJustBeforeAuthenticationStillBlocksQueuedReturn() = runTest {
        ready()
        val editor = deck
        start(MutableStateFlow(null))
        inject(registered, home, sources)
        deck.select(game.id)
        deck.returnToFireTV()
        link.close()
        advanceTimeBy(1_001)
        editor.chooseHome(game.id)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        assertEquals(Phase.STALE, state.phase)
    }

    @Test fun disconnectBeforeExpiryCannotReplayReturnAfterSlowRegistration() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        deck.returnToFireTV()
        advanceTimeBy(47_000)
        link.close()
        advanceTimeBy(59_001)
        inject(registered)
        assertTrue(link.switches.isEmpty())
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun offlineWakeExpiresWhileWaitingForItsFirstRegistration() = runTest {
        ready()
        deck.turnScreenOff()
        link.close()
        runCurrent()
        deck.turnScreenOn()
        advanceTimeBy(48_000)
        inject(registered)
        assertEquals(2, link.commands.size)
        assertTrue(state.wakeDialog)
        deck.turnScreenOn()
        assertTrue(link.commands.last().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun expiredMissingServiceReplyCannotSendOrSelectLegacyWake() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        advanceTimeBy(120_000)
        inject(Reply.Rejected("screen-2", missingService = true))
        assertEquals(4, link.commands.size)
        assertEquals(Recovery.Wake(false), recovery.value?.restore(store.saved))
        deck.turnScreenOn()
        assertEquals("ssap://com.webos.service.tvpower/power/turnOnScreen", link.commands.last().getString("uri"))
    }

    @Test fun reconnectAndLegacyFallbackCannotRestartWakeWindow() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        link.close()
        advanceTimeBy(1_001)
        inject(registered)
        advanceTimeBy(46_000)
        inject(Reply.Rejected("screen-3", missingService = true))
        val legacy = "ssap://com.webos.service.tv.power/turnOnScreen"
        assertEquals(legacy, link.commands.last().getString("uri"))
        link.close()
        advanceTimeBy(2_001)
        inject(registered)
        assertEquals(2, link.commands.size)
        deck.turnScreenOn()
        assertEquals(legacy, link.commands.last().getString("uri"))
    }

    @Test fun lateWakeSuccessClearsTimeoutUnlessAnotherOkSupersededIt() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        advanceTimeBy(8_001)
        inject(Reply.ScreenChanged("screen-2"))
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        deck.turnScreenOff()
        deck.turnScreenOn()
        advanceTimeBy(8_001)
        deck.turnScreenOn()
        inject(Reply.ScreenChanged("screen-4"))
        assertTrue(state.wakeDialog)
        inject(Reply.ScreenChanged("screen-5"))
        assertFalse(state.hasDialog)
    }

    @Test fun oldTimedOutWakeDoesNotReplayOnUnrelatedDisconnect() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        advanceTimeBy(60_000)
        link.close()
        advanceTimeBy(1_001)
        inject(registered)
        assertEquals(2, link.commands.size)
        assertTrue(state.wakeDialog)
        deck.turnScreenOn()
        assertTrue(link.commands.last().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun refusedWakeEnqueueReplaysOnceAfterRegistration() = runTest {
        ready()
        deck.turnScreenOff()
        inject(Reply.ScreenChanged("screen-1"))
        link.writable = false
        deck.turnScreenOn()
        deck.turnScreenOn()
        advanceTimeBy(1_001)
        assertEquals(2, links.size)
        assertTrue(link.commands.isEmpty())
        inject(registered)
        assertEquals("ssap://com.webos.service.tvpower/power/turnOnScreen", link.commands.first().getString("uri"))
        assertEquals(3, link.commands.size)
        inject(Reply.ScreenChanged("screen-3"))
        assertFalse(state.wakeDialog)
    }

    @Test fun okBetweenSocketCloseAndDisconnectHandlingStillReturns() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        link.writable = false
        link.close()
        deck.returnToFireTV()
        advanceTimeBy(1_001)
        inject(registered)
        assertEquals(listOf(stick.id), link.switches)
        inject(Reply.Switched("switch-3"))
        assertFalse(state.hasDialog)
    }

    @Test fun permissionReplyAtCardTimeoutStillExplainsTheFailedSwitch() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(Problem.TIMEOUT, state.problem)
        assertEquals(game.id, state.away)
        inject(deniedSwitch("switch-1"))
        assertEquals(Problem.SWITCH_PERMISSION, state.problem)
        assertFalse(state.hasDialog)
        advanceTimeBy(1_999)
        inject(away)
        assertEquals(game.id, state.away)
        assertNull(state.problem)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun lateTargetRetiresOnlyItsOwnCardTimeout() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(8_001)
        inject(away, deniedSwitch("switch-1"))
        assertNull(state.problem)
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        advanceTimeBy(8_001)
        inject(away, deniedSwitch("switch-1"))
        assertEquals(Problem.TIMEOUT, state.problem)
        inject(home)
        assertFalse(state.hasDialog)
        assertNull(state.problem)
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun lateCardSuccessWithoutForegroundKeepsFireTvSelectableAfterCancel() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(Problem.TIMEOUT, state.problem)
        inject(Reply.Switched("switch-1"), sources)
        assertEquals(game.id, state.active)
        assertNull(state.problem)
        assertEquals(game.id, state.away)
        deck.cancelReturn()
        deck.select(stick.id)
        assertEquals(listOf(game.id, stick.id), link.switches)
    }

    @Test fun cardSuccessJustBeforeTimeoutAlsoRespectsManualSelection() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(7_999)
        inject(Reply.Foreground(av.appId), Reply.Switched("switch-1"), sources)
        advanceTimeBy(2)
        assertEquals(av.id, state.active)
        assertNull(state.problem)
        inject(home)
        assertFalse(state.hasDialog)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun cardSuccessKeepsManualSelectionUntilItsPortIsListed() = runTest {
        ready()
        deck.select(game.id)
        inject(Reply.Foreground(pc.appId), Reply.Switched("switch-1"))
        inject(Reply.Sources(listOf(game, stick, pc)))
        assertEquals(pc.id, state.active)
        inject(home)
        assertFalse(state.hasDialog)
        assertEquals(listOf(game.id), link.switches)
    }

    @Test fun lateCardSuccessCannotReplaceAnotherObservedInput() = runTest {
        ready()
        deck.select(game.id)
        advanceTimeBy(8_001)
        inject(Reply.Foreground(av.appId), Reply.Switched("switch-1"))
        assertEquals(av.id, state.active)
        assertNull(state.problem)
        assertEquals(game.id, state.away)
        link.close()
        advanceTimeBy(1_001)
        inject(registered, sources)
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun timeoutPreservesBlindReturnAndSendFailureAllowsRetry() = runTest {
        ready()
        link.writable = false
        deck.select(game.id)
        assertNull(state.away)
        assertEquals(Problem.SWITCH, state.problem)
        link.writable = true
        deck.select(game.id)
        advanceTimeBy(8_001)
        assertEquals(Problem.TIMEOUT, state.problem)
        assertEquals(game.id, state.away)
        deck.returnToFireTV()
        inject(Reply.Switched("switch-3"))
        assertNull(state.away)
        assertNull(state.problem)
    }

    @Test fun offlineOkReconnectsAndQueuesExactlyOneReturn() = runTest {
        ready()
        deck.select(game.id)
        inject(away)
        val old = link
        old.replies.close(IOException())
        runCurrent()
        assertEquals(Phase.OFFLINE, state.phase)
        deck.returnToFireTV()
        runCurrent()
        assertTrue(old.closed)
        assertEquals("saved", link.key)
        inject(Reply.Rejected(WebOs.INPUTS), Reply.Rejected("switch-1"))
        assertEquals(Phase.CONNECTING, state.phase)
        assertTrue(link.commands.isEmpty())
        inject(Reply.Registered(null), away, sources)
        assertEquals(listOf(stick.id), link.switches)
        inject(home)
        assertNull(state.away)
    }

    @Test fun networkFailuresRetryWithBackoffAndStopAfterThreeRetries() = runTest {
        ready()
        repeat(4) {
            link.replies.close(IOException())
            runCurrent()
            advanceTimeBy(10_000)
        }
        assertEquals(4, links.size)
        assertEquals(Phase.OFFLINE, state.phase)
        assertEquals(Problem.UNREACHABLE, state.problem)
    }

    private fun TestScope.exhaustFastRetries() {
        ready()
        repeat(3) { attempt ->
            link.close()
            advanceTimeBy((1_000L shl attempt) + 1)
            assertEquals(attempt + 2, links.size)
        }
        link.close()
        runCurrent()
        assertEquals(Phase.OFFLINE, state.phase)
        deck.setRetryVisible(true)
        runCurrent()
    }

    @Test fun visibleNetworkFailureCountsDownAndRetriesOncePerTenSeconds() = runTest {
        exhaustFastRetries()
        for (seconds in 10 downTo 1) {
            assertEquals(seconds, state.retrySeconds)
            assertEquals(4, links.size)
            advanceTimeBy(1_000)
            runCurrent()
        }
        assertEquals(5, links.size)
        assertEquals("pin", link.pin)
        assertEquals("saved", link.key)
        assertNull(state.retrySeconds)
        deck.retryConnection()
        runCurrent()
        assertEquals(5, links.size)
        link.close()
        advanceTimeBy(9_999)
        assertEquals(1, state.retrySeconds)
        assertEquals(5, links.size)
        advanceTimeBy(2)
        assertEquals(6, links.size)
        inject(registered, home, sources)
        assertEquals(Phase.READY, state.phase)
        assertNull(state.retrySeconds)
        assertTrue(link.switches.isEmpty())
        advanceTimeBy(30_001)
        link.close()
        advanceTimeBy(1_001)
        assertEquals(7, links.size)
    }

    @Test fun hidingRetryStopsCountdownAndManualRetryCancelsItsDeadline() = runTest {
        exhaustFastRetries()
        advanceTimeBy(9_999)
        deck.setRetryVisible(false)
        advanceTimeBy(20_000)
        assertNull(state.retrySeconds)
        assertEquals(4, links.size)
        deck.setRetryVisible(true)
        runCurrent()
        assertEquals(10, state.retrySeconds)
        advanceTimeBy(9_999)
        deck.retryConnection()
        runCurrent()
        assertNull(state.retrySeconds)
        assertEquals(5, links.size)
        inject(registered, home, sources)
        advanceTimeBy(20_000)
        assertEquals(Phase.READY, state.phase)
        assertEquals(5, links.size)
    }

    @Test fun slowRetryWaitsForRotatedKeySaveThenCountsTenSeconds() = runTest {
        exhaustFastRetries()
        advanceTimeBy(10_001)
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        inject(Reply.Registered("rotated"), home, sources)
        link.close()
        advanceTimeBy(15_000)
        assertTrue(state.savingRecovery)
        assertNull(state.retrySeconds)
        assertEquals(5, links.size)
        gate.complete(Unit)
        runCurrent()
        assertTrue(state.recoveryStored)
        assertEquals(10, state.retrySeconds)
        advanceTimeBy(9_999)
        assertEquals(5, links.size)
        advanceTimeBy(2)
        assertEquals(6, links.size)
        assertEquals("rotated", link.key)
        assertEquals("pin", link.pin)
        inject(Reply.Registered(null), home, sources)
        assertEquals(Phase.READY, state.phase)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun failedCredentialSaveRequiresSuccessfulRetryAndVisibleScreen() = runTest {
        exhaustFastRetries()
        advanceTimeBy(10_001)
        deck.setRetryVisible(false)
        store.broken = true
        inject(Reply.Registered("rotated"))
        link.close()
        advanceTimeBy(15_000)
        assertEquals(StorageFailure.SAVE, state.storageFailure)
        assertNull(state.retrySeconds)
        store.broken = false
        deck.retrySave()
        advanceTimeBy(15_000)
        assertTrue(state.recoveryStored)
        assertNull(state.retrySeconds)
        assertEquals(5, links.size)
        deck.setRetryVisible(true)
        runCurrent()
        assertEquals(10, state.retrySeconds)
    }

    @Test fun approvedPromptAllowsSlowRetryEvenBeforeDiscovery() = runTest {
        exhaustFastRetries()
        advanceTimeBy(10_001)
        inject(Reply.Prompt, Reply.Registered("renewed"))
        assertTrue(state.recoveryStored)
        link.close()
        runCurrent()
        assertEquals(10, state.retrySeconds)
        advanceTimeBy(10_001)
        assertEquals("renewed", link.key)
        inject(Reply.Prompt)
        link.close()
        advanceTimeBy(15_000)
        assertEquals(Phase.OFFLINE, state.phase)
        assertNull(state.retrySeconds)
        assertEquals(6, links.size)
    }

    @Test fun editingTheAddressCancelsAutomaticRetries() = runTest {
        exhaustFastRetries()
        deck.editConnection()
        advanceTimeBy(20_000)
        assertEquals(Phase.SETUP, state.phase)
        assertNull(state.retrySeconds)
        assertEquals(4, links.size)
    }

    @Test fun visibleFailureNeverRestartsPairingOrCertificateReview() = runTest {
        ready()
        deck.connect(address, pairAgain = true)
        runCurrent()
        link.close()
        runCurrent()
        deck.setRetryVisible(true)
        advanceTimeBy(30_000)
        assertEquals(Problem.UNREACHABLE, state.problem)
        assertEquals(2, links.size)
        deck.retryConnection()
        runCurrent()
        link.replies.close(SSLPeerUnverifiedException("unverified"))
        advanceTimeBy(30_000)
        assertEquals(Problem.CERTIFICATE, state.problem)
        assertEquals(3, links.size)
        assertNull(state.retrySeconds)
    }

    @Test fun establishedTlsReadFailureReauthenticatesBeforeReplayingWake() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        link.replies.close(SSLException("Read error: Connection reset by peer"))
        runCurrent()
        assertEquals(Problem.UNREACHABLE, state.problem)
        assertFalse(state.repairingWake)
        advanceTimeBy(1_001)
        assertEquals(2, links.size)
        assertTrue(link.commands.isEmpty())
        assertEquals("pin", link.pin)
        inject(registered)
        assertTrue(link.commands.first().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun tlsHandshakeTransportFailuresRetryWithoutDiscardingWakeOrPin() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        listOf(EOFException(), SocketException(), SocketTimeoutException()).forEachIndexed { index, cause ->
            link.replies.close(SSLHandshakeException("interrupted").apply { initCause(cause) })
            runCurrent()
            assertEquals(Problem.UNREACHABLE, state.problem)
            assertFalse(state.repairingWake)
            advanceTimeBy((1_000L shl index) + 1)
            assertEquals(index + 2, links.size)
            assertEquals("pin", link.pin)
            assertTrue(link.commands.isEmpty())
        }
        inject(registered)
        assertTrue(link.commands.first().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun certificateFailureTakesPrecedenceOverNestedTransportFailure() = runTest {
        ready()
        val error = SSLHandshakeException("verification failed")
        error.initCause(CertificateException("unverified", EOFException()))
        link.replies.close(error)
        advanceTimeBy(10_000)
        assertEquals(Problem.CERTIFICATE, state.problem)
        assertEquals(1, links.size)
    }

    @Test fun peerVerificationAndWrappedPinFailuresNeverRetry() = runTest {
        ready()
        link.replies.close(SSLPeerUnverifiedException("unverified"))
        advanceTimeBy(60_000)
        assertEquals(1, links.size)
        assertEquals(Problem.CERTIFICATE, state.problem)
        deck.connect(address)
        runCurrent()
        link.replies.close(SSLException("TLS failed", CertificateException("changed")))
        advanceTimeBy(60_000)
        assertEquals(2, links.size)
        assertEquals(Problem.CERTIFICATE, state.problem)
    }

    @Test fun invalidProtocolDoesNotTriggerReconnectLoop() = runTest {
        ready()
        link.replies.close(java.net.ProtocolException())
        advanceTimeBy(60_000)
        assertEquals(1, links.size)
        assertEquals(Problem.PROTOCOL, state.problem)
    }

    @Test fun cleanDropsDuringRegistrationAndDiscoveryAreTransportFailures() = runTest {
        ready()
        link.replies.close()
        advanceTimeBy(1_001)
        link.replies.close()
        advanceTimeBy(2_001)
        assertEquals(3, links.size)
        inject(registered)
        link.replies.close()
        advanceTimeBy(4_001)
        assertEquals(4, links.size)
        inject(registered, home, sources)
        assertEquals(Phase.READY, state.phase)
    }

    @Test fun shortReadySessionsCannotResetBackoffButStableSessionsDo() = runTest {
        ready()
        repeat(3) { attempt ->
            link.replies.close()
            advanceTimeBy((1_000L shl attempt) + 1)
            assertEquals(attempt + 2, links.size)
            inject(registered, home, sources)
        }
        advanceTimeBy(30_001)
        link.replies.close()
        advanceTimeBy(1_001)
        assertEquals(5, links.size)
        inject(registered, home, sources)
        repeat(2) {
            link.replies.close()
            advanceTimeBy(5_000)
            inject(registered, home, sources)
        }
        link.replies.close()
        advanceTimeBy(60_000)
        assertEquals(7, links.size)
        assertEquals(Phase.OFFLINE, state.phase)
    }

    @Test fun certificateChangeRequiresExplicitRepairAndNeverSendsPreviousKeyToNewIp() = runTest {
        store.saved = Profile(address, Pairing("original", "old"), stick.id)
        start()
        assertEquals("old", link.key)
        link.replies.close(SSLHandshakeException("changed"))
        advanceTimeBy(20_000)
        assertEquals(1, links.size)
        assertEquals(Problem.CERTIFICATE, state.problem)
        deck.connect(address, pairAgain = true)
        runCurrent()
        assertEquals("original", link.pin)
        assertNull(link.key)
        inject(registered, sources)
        assertEquals(stick.id, state.home)
        enroll("10.0.0.2")
        assertNull(link.key)
        assertNull(state.home)
    }

    @Test fun replacingCertificateRequiresSeparateReviewAndMatchingFingerprint() = runTest {
        store.saved = Profile(address, Pairing("old-pin", "old"), stick.id)
        start()
        link.replies.close(SSLHandshakeException("changed"))
        runCurrent()
        deck.reviewCertificate()
        runCurrent()
        assertEquals(Phase.VERIFYING, state.phase)
        deck.trustCertificate("other")
        runCurrent()
        assertEquals(1, links.size)
        deck.trustCertificate("pin")
        runCurrent()
        assertEquals("pin", link.pin)
        assertNull(link.key)
        assertEquals("old-pin", store.saved.pairing!!.fingerprint)
        inject(registered, home, sources)
        assertEquals("pin", store.saved.pairing!!.fingerprint)
    }

    @Test fun rotatedKeyIsUsedEvenIfFirstPostRegistrationSendFails() = runTest {
        ready()
        deck.turnScreenOff()
        deck.turnScreenOn()
        link.close()
        advanceTimeBy(1_001)
        link.writable = false
        inject(Reply.Registered("rotated"))
        assertEquals("rotated", store.saved.pairing?.key)
        advanceTimeBy(2_001)
        assertEquals("rotated", link.key)
        assertEquals("pin", link.pin)
        assertTrue(link.commands.isEmpty())
        inject(Reply.Registered(null))
        assertTrue(link.commands.first().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun cardCommitDuringKeyRotationPreservesWakeAndBothWrites() = runTest {
        ready()
        val editor = deck
        val task = MutableStateFlow<SavedRecovery?>(null)
        start(task)
        inject(registered, home, sources)
        deck.turnScreenOff()
        inject(Reply.ScreenChanged("screen-1"))
        link.close()
        advanceTimeBy(1_001)
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        editor.toggleDisconnected()
        runCurrent()
        inject(Reply.Registered("rotated"))
        gate.complete(Unit)
        runCurrent()
        assertEquals(Phase.READY, state.phase)
        assertEquals("rotated", store.saved.pairing?.key)
        assertFalse(store.saved.showDisconnected)
        assertTrue(state.recoveryStored)
        assertEquals(Recovery.Wake(false), task.value?.restore(store.saved))
        deck.turnScreenOn()
        assertTrue(link.commands.last().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun delayedDiscoveryCannotRevertCardsMergedWithRotatedKey() = runTest {
        ready()
        val editor = deck
        start(MutableStateFlow(null))
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        editor.customize(game.id, Customization("Console"))
        runCurrent()
        inject(Reply.Registered("rotated"))
        gate.complete(Unit)
        runCurrent()
        inject(home, sources)
        assertEquals("rotated", store.saved.pairing?.key)
        assertEquals("Console", store.saved.custom[game.id]?.name)
        assertEquals(store.saved, state.profile)
    }

    @Test fun sameTvRenewalSurvivesRejectedDiscoveryAndRestart() = runTest {
        ready()
        deck.customize(game.id, Customization("Console"))
        deck.connect(address, pairAgain = true)
        runCurrent()
        assertNull(link.key)
        inject(Reply.Prompt, Reply.Registered("renewed"), Reply.Rejected(WebOs.INPUTS))
        assertEquals(Problem.INPUTS, state.problem)
        assertEquals("renewed", store.saved.pairing?.key)
        start()
        assertEquals("renewed", link.key)
        inject(Reply.Registered(null), sources)
        assertEquals(stick.id, state.home)
        assertEquals("Console", state.title(game))
    }

    @Test fun failedAddressChangesNeverReplaceTrustedPinOrCards() = runTest {
        ready()
        deck.customize(game.id, Customization("Console"))
        runCurrent()
        val saved = store.saved
        val other = "10.0.0.2"
        enroll(other)
        inject(registered, Reply.Rejected(WebOs.INPUTS))
        assertEquals(Problem.INPUTS, state.problem)
        assertEquals(saved, store.saved)
        enroll(other)
        inject(registered, home, Reply.Sources(emptyList()))
        assertEquals(Problem.INPUTS, state.problem)
        assertEquals(saved, state.profile)
        enroll(other)
        val settings = Input("HDMI_SETTINGS", "Settings", "settings", true)
        inject(registered, Reply.Foreground("settings"), Reply.Sources(listOf(settings)))
        assertEquals(Problem.INPUTS, state.problem)
        assertEquals(saved, store.saved)
        deck.editConnection()
        deck.connect(address)
        runCurrent()
        assertEquals("pin", link.pin)
        assertEquals("saved", link.key)
        inject(registered, sources)
        assertEquals("Console", state.title(game))
        enroll(other)
        inject(registered, home, sources)
        assertEquals(other, store.saved.address)
        assertTrue(store.saved.custom.isEmpty())
    }

    @Test fun failedPairingOrSourceListGivesActionableErrors() = runTest {
        start()
        enroll()
        inject(Reply.Rejected(WebOs.REGISTER))
        assertEquals(Problem.PAIRING, state.problem)
        enroll()
        inject(Reply.Registered(null))
        assertEquals(Problem.PAIRING, state.problem)
        enroll()
        inject(registered, Reply.Rejected(WebOs.INPUTS))
        assertEquals(Problem.INPUTS, state.problem)
        enroll()
        inject(registered)
        advanceTimeBy(8_001)
        assertEquals(Problem.INPUTS, state.problem)
    }

    @Test fun preferencesFilterSourcesAndForgetClearsAllState() = runTest {
        ready()
        deck.toggleDisconnected()
        assertEquals(listOf(game, stick), state.visible)
        inject(Reply.Foreground(av.appId))
        assertEquals(3, state.visible.size)
        deck.customize(game.id, Customization("  Bedroom  ", Device.SWITCH))
        deck.customize("bogus", Customization("Unknown"))
        assertEquals("Bedroom", state.title(game))
        assertEquals(Device.SWITCH, state.icon(game))
        deck.customize(game.id, Customization())
        assertTrue(state.profile.custom.isEmpty())
        assertEquals("PS5", state.title(game))
        deck.forget()
        runCurrent()
        assertEquals(Profile(), store.saved)
        assertEquals(Phase.SETUP, state.phase)
        assertTrue(link.closed)
    }

    @Test fun brokenEncryptedStorageIsRecoverableAndNotSilentlyOverwritten() = runTest {
        val original = Profile(address, Pairing("pin", "saved"), stick.id)
        store.saved = original
        store.broken = true
        start()
        assertEquals(StorageFailure.LOAD, state.storageFailure)
        deck.connect(address)
        runCurrent()
        assertTrue(links.isEmpty())
        store.broken = false
        deck.load()
        runCurrent()
        inject(registered, home, sources)
        assertNull(state.storageFailure)
        assertEquals(original, store.saved)
        assertEquals(Phase.READY, state.phase)
    }

    @Test fun editsDuringFailedTaskLoadPreserveSameTvWakeUntilSuccessfulRead() = runTest {
        ready()
        val editor = deck
        store.broken = true
        val task = recreateTask(SavedRecovery.capture(store.saved, Recovery.Wake(true)))
        assertEquals(StorageFailure.LOAD, state.storageFailure)
        store.broken = false
        editor.toggleDisconnected()
        runCurrent()
        editor.chooseHome(game.id)
        runCurrent()
        assertEquals(Phase.STALE, state.phase)
        deck.load()
        runCurrent()
        inject(registered, sources)
        assertEquals(game.id, state.home)
        assertEquals(Recovery.Wake(true), state.recovery)
        assertEquals(state.recovery, task.value?.restore(store.saved))
        assertEquals(2, link.commands.size)
        deck.turnScreenOn()
        assertEquals("ssap://com.webos.service.tv.power/turnOnScreen", link.commands.last().getString("uri"))
    }

    @Test fun cardEditDuringFailedReadPreservesHiddenReturn() = runTest {
        reconnectWithCachedHome()
        advanceTimeBy(8_001)
        val hidden = recovery.value
        start(MutableStateFlow(null))
        inject(registered, home, sources)
        val editor = deck
        store.broken = true
        val task = recreateTask(hidden)
        assertEquals(StorageFailure.LOAD, state.storageFailure)
        store.broken = false
        editor.toggleDisconnected()
        runCurrent()
        deck.load()
        runCurrent()
        inject(registered, home, remapped)
        assertFalse(state.profile.showDisconnected)
        assertEquals(Recovery.Return(game.id, stick.id, true), task.value?.restore(store.saved))
        assertTrue(link.switches.isEmpty())
        deck.returnToFireTV()
        assertEquals(listOf(stick.id), link.switches)
    }

    @Test fun portChangeDuringFailedReadStillInvalidatesReturnOnReload() = runTest {
        ready()
        val editor = deck
        store.broken = true
        val task = recreateTask(SavedRecovery.capture(store.saved, Recovery.Return(game.id, stick.id, true)))
        store.broken = false
        editor.chooseHome(game.id)
        runCurrent()
        deck.load()
        runCurrent()
        inject(registered, sources)
        assertEquals(game.id, state.home)
        assertNull(task.value)
        assertFalse(state.hasDialog)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun confirmedForgetAfterLoadFailureCanBeRetried() = runTest {
        store.saved = Profile(address, Pairing("pin", "saved"), stick.id)
        store.broken = true
        start()
        assertEquals(StorageFailure.LOAD, state.storageFailure)
        deck.forget(null)
        runCurrent()
        assertEquals(StorageFailure.DELETE, state.storageFailure)
        assertEquals(address, store.saved.address)
        store.broken = false
        deck.forget(null)
        runCurrent()
        assertEquals(Profile(), store.saved)
        assertEquals(Phase.SETUP, state.phase)
    }

    @Test fun anotherControllersCardEditPreservesBlindReturnAndPendingWake() = runTest {
        ready()
        val original = deck
        val firstLink = link
        start()
        inject(registered, home, sources)
        original.select(game.id)
        firstLink.replies.trySend(away)
        runCurrent()
        deck.customize(game.id, Customization("Console"))
        runCurrent()
        assertEquals(game.id, original.state.value.away)
        assertEquals("Console", original.state.value.title(game))
        assertEquals(Recovery.Return(game.id, stick.id, true), recovery.value?.restore(store.saved))
        original.returnToFireTV()
        assertEquals(listOf(game.id, stick.id), firstLink.switches)
        firstLink.replies.trySend(Reply.Switched("switch-2"))
        runCurrent()
        original.turnScreenOff()
        original.turnScreenOn()
        deck.toggleDisconnected()
        runCurrent()
        assertFalse(firstLink.closed)
        assertEquals(Recovery.Wake(false), recovery.value?.restore(store.saved))
        firstLink.replies.trySend(Reply.ScreenChanged("screen-4"))
        runCurrent()
        assertFalse(original.state.value.hasDialog)
        assertFalse(original.state.value.profile.showDisconnected)
    }

    @Test fun changedReturnPortKeepsAnotherControllersLegacyWakeProtected() = runTest {
        ready()
        val waking = deck
        val first = link
        waking.turnScreenOff()
        inject(Reply.Rejected("screen-1", missingService = true), Reply.ScreenChanged("screen-legacy-2"))
        start(MutableStateFlow(null))
        inject(registered, home, sources)
        deck.chooseHome(game.id)
        runCurrent()
        assertEquals(game.id, waking.state.value.profile.home)
        assertEquals(Recovery.Wake(true), recovery.value?.restore(store.saved))
        assertFalse(state.canForget)
        waking.turnScreenOn()
        assertEquals("ssap://com.webos.service.tv.power/turnOnScreen", first.commands.last().getString("uri"))
    }

    @Test fun anotherControllersKeyRotationKeepsWakeAndUpdatesAutomaticReconnect() = runTest {
        ready()
        val waking = deck
        val first = link
        waking.turnScreenOff()
        inject(Reply.ScreenChanged("screen-1"))
        start(MutableStateFlow(null))
        inject(Reply.Registered("rotated"), home, sources)
        assertTrue(waking.state.value.wakeDialog)
        assertFalse(state.canForget)
        first.close()
        advanceTimeBy(1_001)
        assertEquals("rotated", link.key)
        inject(Reply.Registered(null))
        assertEquals(2, link.commands.size)
        waking.turnScreenOn()
        assertTrue(link.commands.last().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun registrationWithOldKeyCannotUndoAnotherControllersRotationDuringReturn() = runTest {
        ready()
        val returning = deck
        deck.select(game.id)
        inject(away)
        link.close()
        advanceTimeBy(1_001)
        val reconnect = link
        start(MutableStateFlow(null))
        inject(Reply.Registered("rotated"), away, sources)
        assertEquals(Recovery.Return(game.id, stick.id, true), recovery.value?.restore(store.saved))
        reconnect.replies.trySend(registered).getOrThrow()
        runCurrent()
        assertEquals("rotated", store.saved.pairing?.key)
        assertEquals("rotated", returning.state.value.profile.pairing?.key)
        returning.returnToFireTV()
        assertEquals(listOf(stick.id), reconnect.switches)
    }

    @Test fun anotherControllersReplacementNeverInheritsWake() = runTest {
        ready()
        val waking = deck
        val first = link
        waking.turnScreenOff()
        inject(Reply.ScreenChanged("screen-1"))
        start(MutableStateFlow(null))
        inject(registered, home, sources)
        enroll("10.0.0.8")
        inject(registered, home, sources)
        assertEquals(Phase.STALE, waking.state.value.phase)
        assertNull(recovery.value)
        assertTrue(first.closed)
        assertTrue(state.canForget)
    }

    @Test fun changedReturnPortInvalidatesAnotherControllersBlindReturn() = runTest {
        ready()
        val original = deck
        start()
        inject(registered, home, sources)
        original.select(game.id)
        deck.chooseHome(game.id)
        runCurrent()
        assertEquals(Phase.STALE, original.state.value.phase)
        assertNull(recovery.value)
    }

    @Test fun refreshingCardsDuringWakeCannotAuthorizeAnOlderQueuedEdit() = runTest {
        ready()
        val original = deck
        start()
        inject(registered, home, sources)
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.customize(game.id, Customization("Console"))
        runCurrent()
        original.toggleDisconnected()
        runCurrent()
        original.turnScreenOff()
        gate.complete(Unit)
        runCurrent()
        assertTrue(original.state.value.wakeDialog)
        assertTrue(store.saved.showDisconnected)
        assertEquals("Console", store.saved.custom[game.id]?.name)
        assertEquals(store.saved, original.state.value.profile)
    }

    @Test fun staleControllerCannotDeleteReplacementOrUseOldRecovery() = runTest {
        ready()
        val original = deck
        val firstLink = link
        start()
        inject(registered, home, sources)
        enroll("10.0.0.8")
        inject(registered, home, sources)
        assertTrue(firstLink.closed)
        assertEquals(Phase.STALE, original.state.value.phase)
        assertFalse(original.state.value.recoveryStored)
        original.forget(address)
        original.turnScreenOff()
        original.select(game.id)
        runCurrent()
        assertFalse(original.state.value.hasDialog)
        assertEquals("10.0.0.8", store.saved.address)
        original.load()
        runCurrent()
        assertEquals("10.0.0.8", original.state.value.address)
        assertTrue(original.state.value.recoveryStored)
    }

    @Test fun concurrentEditCannotResurrectForgottenPairing() = runTest {
        ready()
        val original = deck
        start()
        inject(registered, home, sources)
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.forget(address)
        runCurrent()
        original.toggleDisconnected()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(Phase.STALE, original.state.value.phase)
        assertEquals(Profile(), store.saved)
    }

    @Test fun pendingForgetBlocksOtherControllersBeforeAndDuringDeletion() = runTest {
        ready()
        val original = deck
        val firstLink = link
        start()
        inject(registered, home, sources)
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.forget(address)
        original.turnScreenOff()
        runCurrent()
        assertEquals(Phase.FORGETTING, state.phase)
        original.select(game.id)
        original.turnScreenOff()
        val duringDelete = original.state.value
        gate.complete(Unit)
        runCurrent()
        assertFalse(duringDelete.hasDialog)
        assertEquals(2, firstLink.commands.size)
        assertEquals(Phase.STALE, original.state.value.phase)
        assertEquals(Profile(), store.saved)
    }

    @Test fun failedConcurrentPortChangeReleasesDepartureGuard() = runTest {
        ready()
        val original = deck
        val firstLink = link
        start()
        inject(registered, home, sources)
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.chooseHome(game.id)
        runCurrent()
        original.select(game.id)
        store.broken = true
        gate.complete(Unit)
        runCurrent()
        assertTrue(firstLink.switches.isEmpty())
        assertEquals(StorageFailure.SAVE, state.storageFailure)
        original.turnScreenOff()
        assertTrue(original.state.value.wakeDialog)
        assertTrue(firstLink.commands.last().getString("uri").endsWith("turnOffScreen"))
    }

    @Test fun cardCommitJustBeforeScreenOffRejectionKeepsLegacyFallback() = runTest {
        ready()
        val editor = deck
        val task = MutableStateFlow<SavedRecovery?>(null)
        start(task)
        inject(registered, home, sources)
        deck.turnScreenOff()
        editor.toggleDisconnected()
        inject(Reply.Rejected("screen-1", missingService = true))
        assertEquals(Phase.READY, state.phase)
        assertFalse(state.profile.showDisconnected)
        assertEquals(Recovery.Wake(true), task.value?.restore(store.saved))
        assertEquals("ssap://com.webos.service.tv.power/turnOffScreen", link.commands.last().getString("uri"))
        inject(Reply.ScreenChanged("screen-legacy-2"))
        deck.turnScreenOn()
        assertEquals("ssap://com.webos.service.tv.power/turnOnScreen", link.commands.last().getString("uri"))
    }

    @Test fun pendingPortSaveBlocksLegacyScreenOffFallback() = runTest {
        ready()
        val editor = deck
        start(MutableStateFlow(null))
        inject(registered, home, sources)
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.turnScreenOff()
        editor.chooseHome(game.id)
        inject(Reply.Rejected("screen-1", missingService = true))
        gate.complete(Unit)
        runCurrent()
        assertEquals(game.id, store.saved.home)
        assertEquals(3, link.commands.size)
        assertFalse(state.wakeDialog)
    }

    @Test fun pendingForgetAlsoBlocksLegacyScreenOffFallback() = runTest {
        ready()
        val original = deck
        val firstLink = link
        start()
        inject(registered, home, sources)
        original.turnScreenOff()
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.forget(address)
        runCurrent()
        firstLink.replies.trySend(Reply.Rejected("screen-1", missingService = true))
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(3, firstLink.commands.size)
        assertEquals(Profile(), store.saved)
    }

    @Test fun confirmedScreenOffBlocksForgetInAnotherTaskUntilWakeSucceeds() = runTest {
        ready()
        val other = deck
        val task = MutableStateFlow<SavedRecovery?>(null)
        start(task)
        inject(registered, home, sources)
        deck.turnScreenOff()
        inject(Reply.ScreenChanged("screen-1"))
        other.forget(address)
        runCurrent()
        assertFalse(other.state.value.canForget)
        assertNotNull(store.saved.pairing)
        assertEquals(Recovery.Wake(false), task.value?.restore(store.saved))
        deck.turnScreenOn()
        inject(Reply.Rejected("screen-2"))
        assertFalse(other.state.value.canForget)
        deck.turnScreenOn()
        inject(Reply.ScreenChanged("screen-3"))
        assertTrue(other.state.value.canForget)
        other.forget(address)
        runCurrent()
        assertEquals(Profile(), store.saved)
    }

    @Test fun forgetRacingUnconfirmedScreenOffCannotDeleteAfterTimeoutOrLaterWake() = runTest {
        ready()
        val other = deck
        start(MutableStateFlow(null))
        inject(registered, home, sources)
        deck.turnScreenOff()
        other.forget(address)
        runCurrent()
        assertEquals(Phase.FORGETTING, other.state.value.phase)
        advanceTimeBy(8_001)
        assertTrue(state.wakeDialog)
        assertNotNull(store.saved.pairing)
        assertEquals(StorageFailure.DELETE, other.state.value.storageFailure)
        deck.turnScreenOn()
        inject(Reply.ScreenChanged("screen-2"))
        assertNotNull(store.saved.pairing)
        assertFalse(state.wakeDialog)
    }

    @Test fun closingScreenOffOwnerBeforeTimeoutRejectsForgetAndKeepsWakeRestorable() = runTest {
        ready()
        val other = deck
        val task = MutableStateFlow<SavedRecovery?>(null)
        val owner = TestScope(testScheduler)
        owner.start(task)
        inject(registered, home, sources)
        deck.turnScreenOff()
        other.forget(address)
        advanceTimeBy(7_999)
        assertEquals(Phase.FORGETTING, other.state.value.phase)
        owner.backgroundScope.cancel()
        runCurrent()
        assertTrue(link.closed)
        assertEquals(StorageFailure.DELETE, other.state.value.storageFailure)
        assertEquals(Recovery.Wake(false), task.value?.restore(store.saved))
        start(task)
        inject(registered)
        assertTrue(state.wakeDialog)
        assertFalse(other.state.value.canForget)
        deck.turnScreenOn()
        inject(Reply.ScreenChanged("screen-1"))
        assertNotNull(store.saved.pairing)
        other.forget(address)
        runCurrent()
        assertEquals(Profile(), store.saved)
    }

    private fun TestScope.queueForgetBehindCardSave(owner: TestScope = this): Pair<Deck, CompletableDeferred<Unit>> {
        ready()
        val other = deck
        owner.start(MutableStateFlow(null))
        inject(registered, home, sources)
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        other.toggleDisconnected()
        runCurrent()
        deck.turnScreenOff()
        assertTrue(state.wakeDialog)
        other.forget(address)
        assertEquals(Phase.FORGETTING, other.state.value.phase)
        return other to gate
    }

    @Test fun confirmedOffAndQuickWakeInvalidateForgetQueuedBehindCardSave() = runTest {
        val (other, gate) = queueForgetBehindCardSave()
        inject(Reply.ScreenChanged("screen-1"))
        deck.turnScreenOn()
        inject(Reply.ScreenChanged("screen-2"))
        assertFalse(state.wakeDialog)
        gate.complete(Unit)
        runCurrent()
        assertNotNull(store.saved.pairing)
        assertEquals(StorageFailure.DELETE, other.state.value.storageFailure)
        other.forget(address)
        runCurrent()
        assertEquals(Profile(), store.saved)
    }

    @Test fun timedOutOffInvalidatesQueuedForgetEvenAfterLeavingRepair() = runTest {
        val (other, gate) = queueForgetBehindCardSave()
        advanceTimeBy(8_001)
        assertEquals(Problem.SCREEN_TIMEOUT, state.problem)
        deck.turnScreenOn()
        inject(Reply.Rejected("screen-2"))
        deck.turnScreenOn()
        inject(Reply.Rejected("screen-3"))
        assertTrue(state.repairingWake)
        deck.editConnection()
        gate.complete(Unit)
        runCurrent()
        assertNotNull(store.saved.pairing)
        assertEquals(StorageFailure.DELETE, other.state.value.storageFailure)
    }

    @Test fun ownerTeardownInvalidatesForgetQueuedBehindCardSave() = runTest {
        val owner = TestScope(testScheduler)
        val (other, gate) = queueForgetBehindCardSave(owner)
        owner.backgroundScope.cancel()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertFalse(store.saved.showDisconnected)
        assertNotNull(store.saved.pairing)
        assertEquals(StorageFailure.DELETE, other.state.value.storageFailure)
    }

    @Test fun originalAddressAfterFailedReplacementReloadsItsPinAndCards() = runTest {
        ready()
        deck.customize(game.id, Customization("Original"))
        runCurrent()
        enroll("10.0.0.8")
        store.broken = true
        inject(registered, home, sources)
        link.close()
        runCurrent()
        store.broken = false
        deck.editConnection()
        deck.connect(address)
        runCurrent()
        assertEquals("saved", link.key)
        inject(registered, home, sources)
        assertEquals("Original", state.title(game))
    }

    @Test fun failedReplacementCannotHideScreenOrDeletePreviouslySavedTv() = runTest {
        ready()
        val original = store.saved
        val other = "10.0.0.2"
        enroll(other)
        inject(registered, Reply.Rejected(WebOs.INPUTS))
        assertFalse(state.canForget)
        deck.forget()
        assertEquals(Phase.OFFLINE, state.phase)
        store.broken = true
        enroll(other)
        inject(registered, home, sources)
        assertEquals(StorageFailure.SAVE, state.storageFailure)
        assertFalse(state.recoveryStored)
        assertFalse(state.canForget)
        deck.select(game.id)
        deck.turnScreenOff()
        deck.forget()
        assertEquals(2, link.commands.size)
        assertFalse(state.hasDialog)
        store.broken = false
        deck.load()
        runCurrent()
        assertEquals(original, store.saved)
        assertEquals(address, state.address)
        inject(registered, home, sources)
        assertTrue(state.canForget)
        deck.forget(other)
        assertEquals(Phase.READY, state.phase)
    }

    @Test fun pendingAndFailedReturnPortWritesBlockOnlyOutboundActions() = runTest {
        ready()
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.chooseHome(game.id)
        runCurrent()
        assertTrue(state.savingRecovery)
        deck.turnScreenOff()
        deck.select(av.id)
        assertFalse(state.hasDialog)
        assertEquals(2, link.commands.size)
        store.broken = true
        gate.complete(Unit)
        runCurrent()
        assertFalse(state.recoveryStored)
        deck.select(av.id)
        assertTrue(link.switches.isEmpty())
        store.broken = false
        deck.retrySave()
        runCurrent()
        assertTrue(state.recoveryStored)
        deck.select(av.id)
        assertEquals(listOf(av.id), link.switches)
        assertNotNull(recovery.value?.restore(store.saved))
    }

    @Test fun revertingPortStillWaitsForEarlierInFlightWrite() = runTest {
        ready()
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.chooseHome(game.id)
        runCurrent()
        deck.chooseHome(stick.id)
        deck.turnScreenOff()
        assertFalse(state.hasDialog)
        gate.complete(Unit)
        runCurrent()
        assertEquals(stick.id, store.saved.home)
        assertTrue(state.recoveryStored)
    }

    @Test fun failedRenewalSaveCannotBlockAnExistingWake() = runTest {
        ready()
        deck.turnScreenOff()
        link.close()
        advanceTimeBy(1_001)
        store.broken = true
        inject(Reply.Registered("renewed"))
        assertFalse(state.recoveryStored)
        deck.turnScreenOn()
        assertTrue(link.commands.last().getString("uri").endsWith("turnOnScreen"))
    }

    @Test fun failedCardSaveSurvivesInputUpdatesAndCommandSuccessUntilRetried() = runTest {
        ready()
        store.broken = true
        deck.customize(game.id, Customization("Console"))
        runCurrent()
        assertEquals(StorageFailure.SAVE, state.storageFailure)
        deck.turnScreenOff()
        assertTrue(state.wakeDialog)
        inject(Reply.ScreenChanged("screen-1"), sources)
        assertEquals(StorageFailure.SAVE, state.storageFailure)
        deck.turnScreenOn()
        inject(Reply.ScreenChanged("screen-2"))
        store.broken = false
        deck.retrySave()
        runCurrent()
        assertEquals(state.profile, store.saved)
        assertNull(state.storageFailure)
    }

    @Test fun forgetWaitsForWritesAndExposesFailedDeletionForRetry() = runTest {
        ready()
        val gate = CompletableDeferred<Unit>()
        store.saving = gate
        deck.toggleDisconnected()
        runCurrent()
        deck.forget()
        deck.connect(address)
        deck.toggleDisconnected()
        runCurrent()
        assertEquals(Phase.FORGETTING, state.phase)
        assertNotNull(state.profile.pairing)
        assertTrue(link.closed)
        store.broken = true
        gate.complete(Unit)
        runCurrent()
        assertEquals(StorageFailure.DELETE, state.storageFailure)
        assertNotNull(state.profile.pairing)
        assertNotNull(store.saved.pairing)
        store.broken = false
        deck.forget()
        runCurrent()
        assertEquals(DeckState(phase = Phase.SETUP), state)
        assertEquals(Profile(), store.saved)
    }

    @Test fun cancelledPairingCannotReplaceTheNextConnection() = runTest {
        start()
        enroll()
        inject(Reply.Prompt)
        val first = link
        deck.editConnection()
        enroll("10.0.0.4")
        assertTrue(first.closed)
        assertTrue(first.replies.trySend(registered).isFailure)
        inject(home, Reply.Prompt)
        advanceTimeBy(60_001)
        assertEquals(Problem.PAIRING, state.problem)
        assertEquals(Profile(), store.saved)
    }

    @Test fun reconnectAfterCleanCloseRecognizesManualReturnWithoutExtraSwitch() = runTest {
        ready()
        deck.select(game.id)
        inject(away, Reply.Switched("switch-1"))
        link.replies.close()
        advanceTimeBy(1_001)
        assertEquals(2, links.size)
        inject(registered, Reply.Switched("switch-1"), sources, home)
        assertEquals(stick.id, state.active)
        assertNull(state.away)
        assertTrue(link.switches.isEmpty())
    }

    @Test fun failedCertificateInitializationDoesNotRetryOrRegister() = runTest {
        val controller = Deck(backgroundScope, store, testScheduler::currentTime) { _, _, _ ->
            throw java.security.KeyStoreException()
        }
        runCurrent()
        controller.connect(address)
        runCurrent()
        assertEquals(Problem.CERTIFICATE, controller.state.value.problem)
        assertEquals(Phase.OFFLINE, controller.state.value.phase)
        assertEquals(Profile(), store.saved)
    }
}
