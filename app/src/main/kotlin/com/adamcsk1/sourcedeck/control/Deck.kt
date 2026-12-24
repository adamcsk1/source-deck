package com.adamcsk1.sourcedeck.control

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

private const val INPUT_TIMEOUT = 8_000L
private const val MAX_FOREGROUND_REPORTS = 64
private const val COMMAND_TIMEOUT = 8_000L
// Allow two 20s WebSocket pings to detect a dead link after the acknowledgement timeout.
private const val RECOVERY_WINDOW = COMMAND_TIMEOUT + 40_000L
private const val REJECTION_WINDOW = 2_000L
private const val MAX_RETRIES = 3
private const val WAKE_FAILURE_LIMIT = 2

enum class Phase { LOADING, SETUP, CONNECTING, VERIFYING, PAIRING, READY, OFFLINE, FORGETTING, STALE }

enum class StorageFailure { LOAD, SAVE, DELETE }

enum class Discovery { LOADING, CURRENT, FAILED }

enum class Problem {
    ADDRESS, UNREACHABLE, CERTIFICATE, PAIRING, PROTOCOL, INPUTS, SWITCH, SWITCH_PERMISSION, SWITCH_TIMEOUT, TIMEOUT,
    SCREEN_OFF, SCREEN_ON, SCREEN_TIMEOUT
}

private fun IOException.connectionProblem(): Problem {
    val causes = generateSequence<Throwable>(this) { it.cause }
    return when {
        causes.any { it is SSLPeerUnverifiedException || it is CertificateException } -> Problem.CERTIFICATE
        // TLS providers also wrap transport drops before a certificate arrives in SSLHandshakeException.
        causes.any { it is EOFException || it is SocketException || it is SocketTimeoutException } -> Problem.UNREACHABLE
        causes.any { it is SSLHandshakeException } -> Problem.CERTIFICATE
        else -> Problem.UNREACHABLE
    }
}

private sealed interface Operation {
    data class Switch(val target: String) : Operation
    data class Return(val home: String) : Operation
    data object ScreenOff : Operation
    data object ScreenOn : Operation
}

private enum class InputAfterHome { NONE, UNRESOLVED, CONFIRMED }

private data class Pending(
    val operation: Operation,
    val replayUntil: Long? = null,
    val request: String? = null,
    val timedOut: Boolean = false,
    val retriesLeft: Int = MAX_RETRIES,
    val afterHome: InputAfterHome = InputAfterHome.NONE,
    val lateReplyOnly: Boolean = false,
) {
    val restoring get() = replayUntil != null
}

private data class RejectedSwitch(val action: Recovery.Return, val expiresAt: Long) {
    fun match(input: String?, home: String?, receivedAt: Long) =
        action.takeIf { receivedAt < expiresAt && input == it.away && home == it.home }
}

sealed interface SwitchDenial {
    data class Card(val target: String, val confirmBefore: Long) : SwitchDenial
    data object Return : SwitchDenial
}

data class DeckState(
    val profile: Profile = Profile(),
    val phase: Phase = Phase.LOADING,
    internal val knownInputs: List<Input> = emptyList(),
    val discovery: Discovery = Discovery.LOADING,
    val active: String? = null,
    val recovery: Recovery? = null,
    val repairingWake: Boolean = false,
    internal val issue: Problem? = null,
    internal val denial: SwitchDenial? = null,
    val storageFailure: StorageFailure? = null,
    internal val stored: Profile = Profile(),
    val savingRecovery: Boolean = false,
    internal val wakeProtected: Boolean = false,
    val address: String = profile.address,
    val certificate: String? = null,
    val retrySeconds: Int? = null,
) {
    // Connection errors take priority until the same pairing is ready again.
    val problem = issue ?: Problem.SWITCH_PERMISSION.takeIf { denial != null && phase == Phase.READY }
    val away get() = (recovery as? Recovery.Return)?.away
    val wakeDialog get() = recovery is Recovery.Wake
    val hasDialog get() = recovery != null
    internal val changingRecovery get() = savingRecovery || phase == Phase.FORGETTING
    val recoveryStored get() = stored.pairing != null && !savingRecovery && profile.sameRecovery(stored)
    val savedAddress get() = stored.address.ifEmpty { null }
    val canForget get() = !wakeProtected && !hasDialog && recoveryStored && address == savedAddress
    // Keep the last mapping for manual return, but only offer cards from the current connection.
    val inputs = if (discovery == Discovery.CURRENT) knownInputs else emptyList()
    val home = profile.home?.takeIf { id -> inputs.any { it.id == id && it.hdmi } }
    val visible = inputs.filter {
        profile.showDisconnected || it.connected != false || it.id == home || it.id == active
    }

    fun title(input: Input) = input.title(home, profile.custom[input.id])
    fun icon(input: Input) = input.icon(home, profile.custom[input.id])
}

/** All commands and incoming events run on the scope's main dispatcher. */
class Deck(
    private val scope: CoroutineScope,
    store: ProfileStore,
    private val nowMillis: () -> Long,
    private val savedRecovery: MutableStateFlow<SavedRecovery?> = MutableStateFlow(null),
    private val open: (address: String, pin: String?, key: String?) -> TvLink,
) {
    private val mutable = MutableStateFlow(DeckState())
    val state = mutable.asStateFlow()
    private var screen: DeckState
        get() = mutable.value
        set(value) {
            if (value.changingRecovery != mutable.value.changingRecovery) {
                storage.setChangingRecovery(value.changingRecovery)
            }
            if (value.recovery != mutable.value.recovery || value.knownInputs != mutable.value.knownInputs) saveRecovery(value)
            val wasWaking = mutable.value.wakeDialog
            mutable.value = value
            if (scope.isActive && (value.wakeDialog || wasWaking)) {
                val panel = when {
                    !value.wakeDialog -> null
                    pending?.operation == Operation.ScreenOff -> ProfileStore.Panel.TURNING_OFF
                    else -> ProfileStore.Panel.NEEDS_WAKE
                }
                storage.setPanel(panel)
            }
        }

    private val storage = store.Session()
    private val saves = Channel<Profile>(Channel.CONFLATED)
    private val retryVisible = MutableStateFlow(false)
    private var connection: Job? = null
    private var link: TvLink? = null
    private var lastCardPress = 0L
    private var lastCardApp: String? = null
    private var foreground: Reply.Foreground? = null
    private val foregroundReports = mutableListOf<ForegroundReport>()
    private var returnBeforeFallback: Recovery.Return? = null
    private var replayGuardInputs = emptyList<Input>()
    private var legacyPanel = false
    private var wakeFailures = 0
    private var nextRequest = 0L
    private var pending: Pending? = null
    // A late reply can confirm the result or explain a denial, never authorize another send.
    private val activeCommand get() = pending?.takeUnless { it.lateReplyOnly }
    private val unexpired get() = activeCommand?.takeIf { it.replayUntil == null || nowMillis() < it.replayUntil }
    private var rejectedSwitch: RejectedSwitch? = null
    private val cardDeadline get() = rejectedSwitch?.expiresAt ?: (screen.denial as? SwitchDenial.Card)?.confirmBefore
    private var ackTimeout: Job? = null

    init {
        scope.launch {
            storage.watchPanel { needsWake ->
                if (screen.wakeProtected != needsWake) screen = screen.copy(wakeProtected = needsWake)
            }
        }.invokeOnCompletion { storage.releasePanel() }
        scope.launch {
            storage.watch {
                // load() reads the latest revision under the writer lock before validating task recovery.
                if (screen.phase == Phase.LOADING || screen.phase == Phase.STALE) return@watch
                if (ensureCurrentProfile()) return@watch
                connection?.cancel()
                clearPending()
                link = null
                saves.tryReceive()
                // A failed read leaves no profile to compare. Retry validates the saved TV and port.
                if (screen.storageFailure != StorageFailure.LOAD) savedRecovery.value = null
                screen = DeckState(phase = Phase.STALE)
            }
        }
        scope.launch {
            for (profile in saves) {
                val deleting = profile.address.isEmpty()
                if (!deleting && profile != screen.profile) continue
                val failure = try {
                    when {
                        storage.save(profile) -> null
                        deleting && storage.current -> StorageFailure.DELETE
                        else -> continue
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (deleting) StorageFailure.DELETE else StorageFailure.SAVE
                }
                if (deleting) {
                    screen = if (failure == null) DeckState(phase = Phase.SETUP)
                    else screen.copy(phase = Phase.OFFLINE, storageFailure = failure)
                } else if (screen.phase != Phase.FORGETTING) {
                    // An older write can reach disk while a newer edit is queued.
                    val current = screen.profile == profile
                    screen = screen.copy(
                        stored = if (failure == null) profile else screen.stored,
                        savingRecovery = screen.savingRecovery && !current,
                        storageFailure = if (current) failure else screen.storageFailure,
                    )
                }
            }
        }.invokeOnCompletion { storage.setChangingRecovery(false) }
        load()
    }

    private fun activeRejection(at: Long) = rejectedSwitch?.takeIf { rejected ->
        at < rejected.expiresAt || foregroundReports.any { it.receivedAt < rejected.expiresAt }
    }

    private fun trackedRecovery(at: Long = nowMillis()) =
        screen.recovery ?: returnBeforeFallback ?: activeRejection(at)?.action

    private fun saveRecovery(value: DeckState = screen) {
        // A cached mapping can hide Return before the TV supplies the authoritative list.
        val rejected = activeRejection(nowMillis())
        val original = rejected?.action ?: returnBeforeFallback ?: value.recovery as? Recovery.Return
        val evidence = original?.let {
            ReturnEvidence(
                it, rejected?.expiresAt, foregroundReports.toList(),
                value.knownInputs.associate { input -> input.id to input.appId },
                replayGuardInputs.associate { input -> input.id to input.appId },
            )
        }
        savedRecovery.value = SavedRecovery.capture(value.profile, value.recovery, evidence)
    }

    // Registration or a fresh OK can run before the profile observer sees a committed edit.
    private fun ensureCurrentProfile(): Boolean {
        if (storage.current) return true
        val profile = screen.profile
        val stored = screen.stored
        if (!profile.sameTvAndPort(stored)) return false
        val rotating = profile.pairing?.key != stored.pairing?.key
        val action = trackedRecovery()
        if (!rotating && action == null) return false
        val latest = storage.refresh(stored, action) ?: return false
        // Never overwrite a newer key committed by another controller.
        val retryRotation = rotating && latest.pairing?.key == stored.pairing?.key
        val merged = if (retryRotation) latest.copy(pairing = profile.pairing) else latest
        screen = screen.copy(
            profile = merged, stored = latest, savingRecovery = retryRotation, storageFailure = null,
            denial = screen.denial?.takeIf { merged.sameRecovery(profile) },
        )
        if (retryRotation) saves.trySend(merged)
        return true
    }

    fun load() {
        if (screen.hasDialog || screen.savingRecovery) return
        if (screen.phase !in listOf(Phase.LOADING, Phase.STALE) && screen.storageFailure == null) return
        // Discarding an unsaved edit must revalidate the task just like process restoration.
        val snapshot = savedRecovery.value
        connection?.cancel()
        clearPending()
        link = null
        screen = DeckState()
        savedRecovery.value = snapshot
        scope.launch {
            val saved = try {
                storage.load()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                screen = DeckState(phase = Phase.OFFLINE, storageFailure = StorageFailure.LOAD, wakeProtected = storage.wakeRequired)
                return@launch
            }
            val task = savedRecovery.value?.forProfile(saved)
            if (task == null) savedRecovery.value = null
            task?.evidence?.let {
                replayGuardInputs = it.replayGuardInputs
                foregroundReports.addAll(it.reports)
                if (it.rejectedUntil != null) rejectedSwitch = RejectedSwitch(it.original, it.rejectedUntil)
                else if (it.reports.isNotEmpty()) returnBeforeFallback = it.original
            }
            val recovery = task?.action
            legacyPanel = (recovery as? Recovery.Wake)?.legacy == true
            screen = DeckState(
                saved, Phase.SETUP, knownInputs = task?.evidence?.cachedInputs.orEmpty(),
                recovery = recovery, stored = saved, wakeProtected = storage.wakeRequired,
            )
            if (saved.address.isNotEmpty()) connect(saved.address)
        }
    }

    fun connect(address: String, pairAgain: Boolean = false) {
        if (screen.storageFailure == StorageFailure.SAVE && address == screen.savedAddress && address != screen.profile.address) {
            load()
            return
        }
        val saved = screen.profile.takeIf { it.address == address }?.pairing
        startConnection(address, saved?.fingerprint, if (pairAgain) null else saved?.key)
    }

    fun retryConnection() {
        if (screen.phase == Phase.OFFLINE) connect(screen.address)
    }

    fun setRetryVisible(visible: Boolean) {
        retryVisible.value = visible
        if (!visible && screen.retrySeconds != null) screen = screen.copy(retrySeconds = null)
    }

    private suspend fun waitForRetry() {
        // A drop can race the write of a renewed key. Never count down against the old one.
        state.first { it.recoveryStored }
        do {
            retryVisible.first { it }
            for (seconds in 10 downTo 1) {
                screen = screen.copy(retrySeconds = seconds)
                delay(1_000)
                if (screen.retrySeconds == null) break
            }
        } while (screen.retrySeconds == null)
    }

    fun reviewCertificate() {
        if (screen.problem == Problem.CERTIFICATE) startConnection(screen.address, null, null)
    }

    fun trustCertificate(fingerprint: String) {
        if (screen.phase == Phase.VERIFYING && screen.certificate == fingerprint) {
            // A replacement certificate identifies a different TV. Never transfer its predecessor's wake.
            if (screen.repairingWake && fingerprint != screen.profile.pairing?.fingerprint) {
                screen = screen.copy(recovery = null, repairingWake = false)
            }
            startConnection(screen.address, fingerprint, null)
        }
    }

    private fun pairedProfile(address: String, pin: String?) =
        screen.profile.takeIf { it.address == address && it.pairing?.fingerprint == pin }

    private fun startConnection(address: String, pin: String?, key: String?) {
        if (!ensureCurrentProfile()) return clearPending()
        if (screen.phase == Phase.FORGETTING || screen.phase == Phase.LOADING || screen.storageFailure == StorageFailure.LOAD) return
        if (screen.hasDialog && (address != screen.profile.address || key == null && !screen.repairingWake)) return
        if (!isLocalAddress(address)) {
            screen = screen.copy(issue = Problem.ADDRESS)
            return
        }
        connection?.cancel()
        disconnect()
        if (key == null) {
            // A probe only reads the certificate. Check the approved pin again before registration.
            val reviewing = pin == null && address == screen.profile.address
            if ((reviewing || pairedProfile(address, pin) != null) &&
                savedRecovery.value?.forProfile(screen.profile)?.evidence != null
            ) {
                clearCommand()
            } else {
                clearPending()
                screen = screen.copy(knownInputs = emptyList(), active = null)
            }
            if (!screen.repairingWake) legacyPanel = false
        }
        val repairReason = screen.problem.takeIf { screen.repairingWake }
        screen = screen.copy(
            address = address, certificate = null, phase = Phase.CONNECTING, issue = repairReason, retrySeconds = null,
            denial = screen.denial?.takeIf { key != null },
        )
        connection = scope.launch {
            var retries = 0
            var clientKey = key
            while (isActive) {
                if (clientKey != null) clientKey = pairedProfile(address, pin)?.pairing?.key ?: clientKey
                screen = screen.copy(
                    phase = Phase.CONNECTING, active = null, issue = repairReason.takeIf { screen.repairingWake },
                    retrySeconds = null,
                )
                foreground = null
                var stable: Job? = null
                val issue = try {
                    open(address, pin, clientKey).use { socket ->
                        if (pin == null) {
                            val peer = withTimeoutOrNull(15_000) { socket.replies.receiveCatching().getOrNull() }
                            if (peer !is Reply.Certificate) return@use Problem.UNREACHABLE
                            screen = screen.copy(phase = Phase.VERIFYING, certificate = peer.fingerprint)
                            return@launch
                        }
                        runSession(socket, pin, clientKey, authenticated = { clientKey = it }) {
                            stable = launch {
                                delay(30_000)
                                retries = 0
                            }
                        }
                    }
                } catch (_: ProtocolException) {
                    Problem.PROTOCOL
                } catch (error: IOException) {
                    error.connectionProblem()
                } catch (_: java.security.GeneralSecurityException) {
                    Problem.CERTIFICATE
                } finally {
                    stable?.cancel()
                }
                disconnect()
                val canRetry = issue == Problem.UNREACHABLE && clientKey != null
                val fastRetry = canRetry && retries < MAX_RETRIES
                val repair = screen.wakeDialog && (screen.repairingWake || !fastRetry)
                val pairing = screen.phase == Phase.PAIRING
                if (repair) clearPending()
                screen = screen.copy(phase = Phase.OFFLINE, issue = issue, repairingWake = repair)
                if (fastRetry) {
                    delay(1_000L shl retries++)
                } else {
                    // Keep the fast retry budget exhausted until the session is stable again.
                    if (!canRetry || repair || pairing || pairedProfile(address, pin) == null) break
                    waitForRetry()
                    if (screen.hasDialog || !ensureCurrentProfile()) break
                }
            }
        }
    }

    private fun disconnect() {
        link = null
        ackTimeout?.cancel()
        // Only replay an explicit OK to restore, never a switch away or a screen-off request.
        pending = unexpired?.takeIf {
            it.restoring && it.retriesLeft > 0 && it.afterHome != InputAfterHome.CONFIRMED
        }?.copy(request = null)
    }

    private suspend fun runSession(
        socket: TvLink,
        pin: String,
        clientKey: String?,
        authenticated: (String) -> Unit,
        ready: () -> Unit,
    ): Problem {
        val registered = withTimeoutOrNull(60_000) {
            for (reply in socket.replies) {
                when (reply) {
                    is Reply.Registered -> return@withTimeoutOrNull reply
                    Reply.Prompt -> {
                        // Approval on the LG remote does not authorize replaying an earlier OK.
                        clearCommand()
                        screen = screen.copy(phase = Phase.PAIRING, repairingWake = screen.wakeDialog, denial = null)
                    }
                    is Reply.Rejected -> if (reply.request == WebOs.REGISTER) return@withTimeoutOrNull null
                    else -> continue
                }
            }
            throw IOException("TV disconnected during registration")
        } ?: return Problem.PAIRING
        val key = registered.key ?: clientKey ?: return Problem.PAIRING
        authenticated(key)
        val previous = pairedProfile(screen.address, pin)
        // An echo of the key sent before a concurrent renewal is not another rotation.
        val candidate = if (previous != null && (key == clientKey || previous.pairing?.key == key)) previous
            else (previous ?: Profile(screen.address)).copy(pairing = Pairing(pin, key))
        // The TV may already have revoked its old key. Only a new identity must wait for discovery.
        if (previous != null && candidate != previous) save(candidate)
        link = socket
        val recovering = trackedRecovery() != null
        if (recovering) {
            // A paired TV can restore the panel or the verified port without listing any inputs.
            if (screen.repairingWake) wakeFailures = 0
            screen = screen.copy(
                phase = Phase.READY, repairingWake = false, discovery = Discovery.LOADING, issue = null,
                active = null,
            )
            unexpired?.let { send(it.copy(retriesLeft = it.retriesLeft - 1)) }
        } else if (screen.phase == Phase.PAIRING) {
            screen = screen.copy(phase = Phase.CONNECTING)
        }
        if (!socket.send(WebOs.foreground()) || !socket.send(WebOs.inputs())) return Problem.UNREACHABLE
        if (!recovering && !loadInputs(socket, candidate, previous == null)) return Problem.INPUTS
        ready()
        return listen(socket)
    }

    private suspend fun listen(socket: TvLink): Problem = coroutineScope {
        // A one-shot check can fill a gap in the subscription, never override a newer report or OK.
        fun checkId(number: Long) = "${WebOs.FOREGROUND}-$number"
        var sequence = 0L
        var check: String? = null
        var commandAtCheck = 0L
        val checks = launch {
            state.map { it.recovery is Recovery.Return }.distinctUntilChanged().collectLatest { returning ->
                if (!returning) return@collectLatest
                while (isActive) {
                    delay(5_000)
                    // Back can run on the same tick, before the collector sees the dismissal.
                    if (screen.recovery !is Recovery.Return) break
                    val id = checkId(++sequence)
                    commandAtCheck = nextRequest
                    check = id
                    if (!socket.send(WebOs.foreground(id))) {
                        socket.close()
                        break
                    }
                }
            }
        }
        // Recovery commands must still receive replies while discovery is outstanding.
        val refresh = if (screen.discovery == Discovery.LOADING) launch {
            delay(INPUT_TIMEOUT)
            finishDiscovery(null)
        } else null
        try {
            for (reply in socket.replies) {
                when (reply) {
                    is Reply.Foreground -> {
                        check = null
                        acceptForeground(reply)
                    }
                    is Reply.ForegroundCheck -> {
                        if (reply.request != check) continue
                        check = null
                        val report = reply.report
                        if (commandAtCheck != nextRequest || report.appId == null) continue
                        // A rejection can hide Return while a timely departure is still in flight.
                        if (trackedRecovery(report.receivedAt ?: nowMillis()) is Recovery.Return) acceptForeground(report)
                    }
                    is Reply.Sources -> {
                        refresh?.cancel()
                        finishDiscovery(reply.inputs)
                    }
                    is Reply.Switched -> complete(reply.request)
                    is Reply.ScreenChanged -> complete(reply.request)
                    is Reply.Rejected -> {
                        // A newer reading supersedes the input, not a denial for this session.
                        val number = reply.request.substringAfter('-').toLongOrNull()
                        if (number != null && number in 1..sequence && reply.request == checkId(number)) {
                            if (reply.request == check) check = null
                            if (reply.missingService || reply.checkPermissionDenied) checks.cancel()
                            continue
                        }
                        if (reply.request == WebOs.INPUTS && screen.discovery == Discovery.LOADING) {
                            refresh?.cancel()
                            finishDiscovery(null)
                            continue
                        }
                        reject(reply)?.let { return@coroutineScope it }
                    }
                    else -> Unit
                }
            }
            Problem.UNREACHABLE
        } finally {
            checks.cancel()
            refresh?.cancel()
            if (isActive && screen.discovery == Discovery.LOADING) finishDiscovery(null)
        }
    }

    private suspend fun loadInputs(socket: TvLink, candidate: Profile, firstPair: Boolean): Boolean {
        var inputs: List<Input>? = null
        var initial: Reply.Foreground? = null
        withTimeoutOrNull(INPUT_TIMEOUT) {
            for (reply in socket.replies) {
                when (reply) {
                    is Reply.Sources -> inputs = reply.inputs
                    is Reply.Foreground -> {
                        if (initial == null) initial = reply
                        foreground = reply
                    }
                    is Reply.Rejected -> when (reply.request) {
                        WebOs.INPUTS -> return@withTimeoutOrNull
                        WebOs.FOREGROUND -> initial = Reply.Foreground(null)
                    }
                    else -> Unit
                }
                if (inputs != null && (!firstPair || initial != null)) return@withTimeoutOrNull
            }
            throw IOException("TV disconnected during input discovery")
        }
        val ports = inputs ?: return false
        // A failed enrollment must not displace a usable profile or its certificate pin.
        if (firstPair && screen.profile.pairing != null && ports.none { it.hdmi }) return false
        if (firstPair) save(candidate.copy(home = ports.foreground(initial?.appId)?.takeIf { it.hdmi }?.id))
        finishDiscovery(ports)
        return true
    }

    private fun List<Input>.appFor(port: String) = find { it.id == port }?.appId

    private fun List<Input>.identifies(port: String) = foreground(appFor(port))?.id == port

    private fun List<Input>.identifies(action: Recovery.Return) = identifies(action.away) && identifies(action.home)

    private fun List<Input>.refreshesCard(): Boolean {
        val card = (pending?.operation as? Operation.Switch)?.target ?: (screen.denial as? SwitchDenial.Card)?.target
            ?: return true
        // A partial list can omit the card and then repeat the app ID seen at selection.
        return appFor(card) != lastCardApp && identifies(card)
    }

    private fun retainReplayGuard(inputs: List<Input>, action: Recovery.Return) {
        // Consecutive lists can omit different ports. Only keep missing mappings, newest usable one first.
        val previous = screen.knownInputs
        val known = previous.filter { previous.identifies(it.id) }
        replayGuardInputs = (known + replayGuardInputs + previous.filter { it.appId == null })
            .distinctBy { it.id }
            .filterNot { inputs.identifies(it.id) }
            .sortedBy { it.id != action.home && it.id != action.away }
            .take(WebOs.MAX_DEVICES)
    }

    private fun finishDiscovery(inputs: List<Input>?) {
        val remapping = screen.discovery == Discovery.CURRENT && screen.active == null
        val refreshed = inputs != null && (screen.discovery != Discovery.CURRENT || inputs.refreshesCard())
        screen = if (inputs == null) screen.copy(discovery = Discovery.FAILED) else {
            // An older mapping may veto an automatic switch, never confirm one.
            val action = trackedRecovery() as? Recovery.Return
            if (action != null) retainReplayGuard(inputs, action)
            val app = foreground?.appId
            // Until a later app maps to a port, keep the acknowledged input if it still exists.
            val active = inputs.foreground(app)?.id ?: screen.active?.takeIf { id ->
                screen.knownInputs.foreground(app) == null && inputs.any { it.id == id }
            }
            screen.copy(phase = Phase.READY, discovery = Discovery.CURRENT, knownInputs = inputs, active = active)
        }
        if (!screen.hasDialog) screen.active?.let { confirmCard(it, foreground?.receivedAt ?: nowMillis()) }
        if (foregroundReports.isNotEmpty()) {
            guardReturnReplay(inputs)
            resolveReturn(refreshed)
        } else if (remapping && screen.active != null && screen.recovery is Recovery.Return) {
            // A second list can disambiguate the latest foreground app.
            foreground?.let(::acceptForeground)
        }
    }

    private fun acceptForeground(reply: Reply.Foreground) {
        val receivedAt = reply.receivedAt ?: nowMillis()
        // A fresh Return can replace the pending switch before queued foreground reports arrive.
        if (receivedAt < lastCardPress) return
        val appId = reply.appId
        foreground = reply
        val observed = screen.knownInputs.foreground(appId)?.id
        screen = screen.copy(active = observed.takeIf { screen.discovery == Discovery.CURRENT })
        if (!screen.hasDialog) screen.active?.let { confirmCard(it, receivedAt) }
        val action = trackedRecovery(receivedAt) as? Recovery.Return ?: return
        if (appId == null) return
        val beforeReturn = pending?.replayUntil?.let { receivedAt < it - RECOVERY_WINDOW } == true
        rememberForeground(ForegroundReport(appId, receivedAt, observed, beforeReturn), action)
        guardReturnReplay()
        if (screen.discovery != Discovery.LOADING) return resolveReturn()
        // Offer blind Return immediately, but wait for the refreshed list to confirm departure.
        val provisional = rejectedSwitch?.match(observed, screen.profile.home, receivedAt) ?: return
        screen = screen.copy(recovery = provisional, issue = null)
    }

    private fun ForegroundReport.guardInput() = cachedInput ?: replayGuardInputs.foreground(appId)?.id

    private fun guardReturnReplay(refreshed: List<Input>? = null) {
        val attempt = pending ?: return
        val operation = attempt.operation as? Operation.Return ?: return
        if (attempt.afterHome == InputAfterHome.CONFIRMED) return
        // A late list may identify an earlier report. Only a change *after* home vetoes retries.
        var departed = (rejectedSwitch?.action ?: returnBeforeFallback ?: screen.recovery as? Recovery.Return)?.departed == true
        var home = false
        var afterHome = InputAfterHome.NONE
        for (report in foregroundReports) {
            val input = refreshed?.foreground(report.appId)?.id ?: report.guardInput()
            when {
                input == null -> if (home) afterHome = InputAfterHome.UNRESOLVED
                input == operation.home -> {
                    if (departed && !report.beforeReturn) home = true
                    afterHome = InputAfterHome.NONE
                }
                home -> {
                    afterHome = InputAfterHome.CONFIRMED
                    break
                }
                else -> departed = true
            }
        }
        if (afterHome != attempt.afterHome) pending = attempt.copy(afterHome = afterHome)
    }

    private fun rememberForeground(report: ForegroundReport, action: Recovery.Return) {
        val reports = foregroundReports
        val previous = reports.lastOrNull()
        if (previous?.appId == report.appId && previous.beforeReturn == report.beforeReturn) return
        // Only the first occurrence can establish the earliest departure, and the last can prove return.
        val first = reports.indexOfFirst { it.appId == report.appId }
        if (first >= 0) {
            val last = reports.indexOfLast { it.appId == report.appId }
            if (last != first) reports.removeAt(last)
        }
        if (reports.size == MAX_FOREGROUND_REPORTS) {
            // Only reports inside the original window can prove a remapped departure.
            val deadline = cardDeadline
            val overlay = reports.indexOfFirst {
                it !== reports.first() && it.guardInput() == null && (deadline == null || it.receivedAt >= deadline)
            }
            if (overlay < 0 && deadline != null && report.receivedAt >= deadline && report.guardInput() == null) return
            val departure = reports.firstOrNull {
                val input = it.guardInput()
                if (deadline != null) input == action.away else input != null && input != action.home
            }
            val home = reports.lastOrNull { it.guardInput() == action.home }
            val discard = if (overlay >= 0) overlay else reports.indexOfLast { it !== departure && it !== home }
            reports.removeAt(discard)
        }
        reports += report
        if (screen.discovery != Discovery.CURRENT) saveRecovery()
    }

    private fun resolveReturn(refreshed: Boolean = false) {
        // Replay observations, never commands, from the same starting point for cached and late lists.
        val current = screen.discovery == Discovery.CURRENT
        val rejected = rejectedSwitch
        val original = if (rejected == null) returnBeforeFallback ?: screen.recovery as? Recovery.Return else null
        var action = original
        if (!current) returnBeforeFallback = original
        var unresolved = -1
        var beforeUnresolved: Recovery.Return? = null
        for ((index, report) in foregroundReports.withIndex()) {
            val input = if (current) screen.knownInputs.foreground(report.appId)?.id else report.cachedInput
            if (input == null) {
                if (current && unresolved < 0 && (action != null || rejected != null && report.receivedAt < rejected.expiresAt)) {
                    unresolved = index
                    beforeUnresolved = action
                }
                continue
            }
            if (action == null) {
                action = rejected?.match(input, screen.profile.home, report.receivedAt) ?: continue
                unresolved = -1
            }
            // Confirm the requested port before an overlay can replace the foreground.
            if (current) confirmCard(input, report.receivedAt)
            if (input != action.home) action = action.copy(departed = true)
            else if (action.departed) {
                // A later unresolved app may be another input, even if this list omits its port.
                if (report.beforeReturn && (index != foregroundReports.lastIndex || pending?.operation is Operation.Return)) continue
                if (current) cancelReturn()
                else if (activeCommand?.operation !is Operation.Return) dismissReturn()
                return
            }
        }
        if (current) {
            if (action != null) rejectedSwitch = null
            val deadline = cardDeadline
            // A stale list can map the selected app to another port, even behind an overlay.
            val recheckCard = !refreshed && (pending?.operation is Operation.Switch ||
                deadline != null && foregroundReports.any { it.receivedAt < deadline })
            val incomplete = recheckCard || unresolved >= 0 && when {
                action != null -> !screen.knownInputs.identifies(action)
                rejected != null -> !screen.knownInputs.identifies(rejected.action.away)
                else -> false
            }
            when {
                recheckCard -> retainReportsFrom(0, original)
                incomplete -> retainReportsFrom(unresolved, beforeUnresolved)
                else -> clearReports()
            }
            if (action == null) {
                if (pending?.operation is Operation.Return) clearCommand(keepReply = incomplete)
                if (screen.recovery is Recovery.Return) dismissReturn()
                return
            }
        }
        val reinstated = rejected != null && action != null && !screen.hasDialog
        screen = screen.copy(recovery = action, issue = if (reinstated) null else screen.issue)
    }

    private fun retainReportsFrom(first: Int, original: Recovery.Return?) {
        // A later list must replay these in order, starting before the first unknown app.
        returnBeforeFallback = original
        foregroundReports.subList(0, first).clear()
        foregroundReports.replaceAll { it.copy(cachedInput = screen.knownInputs.foreground(it.appId)?.id) }
        saveRecovery()
    }

    fun chooseHome(id: String) {
        if (screen.inputs.none { it.hdmi && it.id == id }) return
        if (screen.profile.home != id) cancelReturn()
        save(screen.profile.copy(home = id))
    }

    fun customize(id: String, custom: Customization) {
        if (screen.inputs.none { it.id == id }) return
        val cleaned = custom.copy(name = custom.name.trim().take(40))
        val updated = if (cleaned == Customization()) screen.profile.custom - id
            else screen.profile.custom + (id to cleaned)
        save(screen.profile.copy(custom = updated))
    }

    fun toggleDisconnected() = save(screen.profile.copy(showDisconnected = !screen.profile.showDisconnected))

    private fun save(profile: Profile) {
        if (screen.phase == Phase.FORGETTING || profile.address.isEmpty()) return
        screen = screen.copy(
            profile = profile,
            denial = screen.denial?.takeIf { profile.sameRecovery(screen.profile) },
            savingRecovery = screen.savingRecovery || !profile.sameRecovery(screen.stored),
        )
        saves.trySend(profile)
    }

    fun retrySave() {
        if (screen.storageFailure == StorageFailure.SAVE) save(screen.profile)
    }

    private fun confirmCard(input: String, receivedAt: Long) {
        val denial = screen.denial as? SwitchDenial.Card
        if (denial != null && denial.target == input && receivedAt < denial.confirmBefore) {
            screen = screen.copy(denial = null)
        }
        val attempt = pending ?: return
        val selection = attempt.operation as? Operation.Switch ?: return
        if (selection.target != input) return
        if (screen.hasDialog) finishAwayCard() else complete(attempt)
    }

    private fun finishAwayCard() {
        clearCommand()
        if (screen.issue == Problem.TIMEOUT) screen = screen.copy(issue = null)
    }

    fun select(id: String) {
        if (!storage.canDepart) return
        val home = screen.home ?: return
        if (screen.phase != Phase.READY || screen.hasDialog || activeCommand != null) return
        if (id == screen.active) return
        val selected = screen.inputs.find { it.id == id } ?: return
        if (id != home) {
            if (!screen.recoveryStored) return
            screen = screen.copy(recovery = Recovery.Return(id, home))
        }
        lastCardPress = nowMillis()
        lastCardApp = selected.appId
        foreground = null
        send(Pending(Operation.Switch(id)))
    }

    fun returnToFireTV() {
        val recovery = screen.recovery as? Recovery.Return ?: return
        restore(Operation.Return(recovery.home))
    }

    private fun canTurnScreenOff() =
        ensureCurrentProfile() && storage.canDepart && screen.home != null && screen.recoveryStored

    fun turnScreenOff() {
        if (screen.phase != Phase.READY || screen.hasDialog || activeCommand != null || !canTurnScreenOff()) return
        wakeFailures = 0
        send(Pending(Operation.ScreenOff))
    }

    fun turnScreenOn() {
        if (screen.wakeDialog && !screen.repairingWake) restore(Operation.ScreenOn)
    }

    private fun restore(operation: Operation) {
        if (screen.phase == Phase.PAIRING) return
        val attempt = unexpired
        if (attempt?.restoring == true && !attempt.timedOut && screen.phase != Phase.OFFLINE) return
        val command = Pending(operation, replayUntil = nowMillis() + RECOVERY_WINDOW)
        if (operation is Operation.Return && foregroundReports.isNotEmpty()) {
            // Already processed reports predate this OK even when the clock reads the same millisecond.
            foregroundReports.replaceAll { it.copy(beforeReturn = true) }
            saveRecovery()
        }
        if (screen.phase == Phase.READY) send(command)
        else {
            pending = command
            if (screen.phase == Phase.OFFLINE) connect(screen.profile.address)
        }
    }

    private fun send(command: Pending) {
        val operation = command.operation
        // A Return request can straddle the departure and home reports awaiting discovery.
        if (operation is Operation.Return) clearCommand() else clearPending()
        if (!ensureCurrentProfile()) return
        val prefix = when (operation) {
            is Operation.Switch, is Operation.Return -> "switch-"
            else -> if (legacyPanel) "screen-legacy-" else "screen-"
        }
        val request = "$prefix${++nextRequest}"
        val message = when (operation) {
            is Operation.Switch -> WebOs.switch(request, operation.target)
            is Operation.Return -> WebOs.switch(request, operation.home)
            else -> WebOs.screen(request, on = operation == Operation.ScreenOn, legacy = legacyPanel)
        }
        val attempt = command.copy(request = request, timedOut = false)
        pending = attempt
        screen = screen.copy(
            issue = null, denial = null,
            recovery = if (operation == Operation.ScreenOff) Recovery.Wake(legacyPanel) else screen.recovery,
        )
        if (link?.send(message) != true) {
            // A refused enqueue is a dead link, not a TV rejection. Reuse the bounded reconnect loop.
            if (attempt.restoring) link?.close() else reject(Reply.Rejected(request), sent = false)
            return
        }
        ackTimeout = scope.launch {
            delay(COMMAND_TIMEOUT)
            if (needsWakeRepair(attempt)) {
                connection?.cancel()
                link = null
                pending = null
                screen = screen.copy(phase = Phase.OFFLINE, repairingWake = true, issue = Problem.SCREEN_TIMEOUT)
                return@launch
            }
            // Keep the request ID for a late reply without blocking the next OK or allowing retries.
            if (operation is Operation.Switch) {
                pending = attempt.copy(lateReplyOnly = true)
                screen = screen.copy(issue = if (screen.hasDialog) Problem.TIMEOUT else Problem.SWITCH_TIMEOUT)
                return@launch
            }
            pending = if (attempt.restoring) pending?.copy(timedOut = true) else null
            screen = screen.copy(issue = if (screen.wakeDialog) Problem.SCREEN_TIMEOUT else Problem.TIMEOUT)
        }
    }

    private fun needsWakeRepair(attempt: Pending): Boolean {
        // A late rejection of a timed-out request is still just one failure.
        if (attempt.operation != Operation.ScreenOn || attempt.timedOut) return false
        wakeFailures++
        return wakeFailures >= WAKE_FAILURE_LIMIT
    }

    private fun complete(request: String) {
        pending?.takeIf { it.request == request }?.let(::complete)
    }

    private fun complete(attempt: Pending) {
        val operation = attempt.operation
        val recovery = screen.recovery
        // Only a newer departure or an unresolved report can supersede an outgoing switch reply.
        if (operation is Operation.Switch && recovery is Recovery.Return &&
            (recovery.departed || foregroundReports.any { it.cachedInput == null })
        ) return finishAwayCard()
        clearPending()
        if (attempt.afterHome == InputAfterHome.CONFIRMED) return dismissReturn()
        // Only a newer app seen after returning home can still change the acknowledged port.
        if (operation is Operation.Switch || operation is Operation.Return && attempt.afterHome == InputAfterHome.NONE) {
            foreground = null
        }
        screen = when (operation) {
            is Operation.Switch -> screen.copy(active = operation.target, issue = null)
            is Operation.Return -> screen.copy(active = operation.home, recovery = null, issue = null)
            Operation.ScreenOff -> screen
            Operation.ScreenOn -> screen.copy(recovery = null, issue = null)
        }
    }

    private fun reject(reply: Reply.Rejected, sent: Boolean = true): Problem? {
        val attempt = pending?.takeIf { it.request == reply.request } ?: return null
        val receivedAt = reply.receivedAt ?: nowMillis()
        // The timeout can run while a timely card rejection is queued on the main thread.
        val timelyCard = attempt.operation is Operation.Switch && receivedAt < lastCardPress + COMMAND_TIMEOUT
        if (attempt.lateReplyOnly && !reply.switchPermissionDenied && !timelyCard) {
            // Retire the rejected request ID, but keep the card target for input confirmation.
            if (attempt.operation is Operation.Switch) pending = attempt.copy(request = null)
            else clearCommand()
            return null
        }
        if (!attempt.lateReplyOnly && unexpired == null) return null
        if (screen.wakeDialog && reply.missingService && !legacyPanel && (attempt.restoring || canTurnScreenOff())) {
            legacyPanel = true
            screen = screen.copy(recovery = Recovery.Wake(true))
            send(attempt)
            return null
        }
        if (needsWakeRepair(attempt)) return Problem.SCREEN_ON
        // A corrected list can still identify a foreground report received before the rejection.
        clearCommand()
        screen = when (attempt.operation) {
            is Operation.Switch -> {
                val action = screen.recovery as? Recovery.Return
                val expiresAt = receivedAt + REJECTION_WINDOW
                if (sent && action != null && !action.departed) {
                    // webOS may announce the actual departure just after rejecting the switch.
                    rejectedSwitch = RejectedSwitch(action, expiresAt)
                }
                screen.copy(
                    recovery = action?.takeIf { it.departed },
                    issue = if (reply.switchPermissionDenied) null else Problem.SWITCH,
                    denial = if (reply.switchPermissionDenied) SwitchDenial.Card(attempt.operation.target, expiresAt) else null,
                )
            }
            is Operation.Return -> screen.copy(
                issue = if (reply.switchPermissionDenied) null else Problem.SWITCH,
                denial = if (reply.switchPermissionDenied) SwitchDenial.Return else null,
            )
            Operation.ScreenOff -> screen.copy(recovery = null, issue = Problem.SCREEN_OFF)
            Operation.ScreenOn -> screen.copy(issue = Problem.SCREEN_ON)
        }
        // Failed discovery defers cached home reports while Return is in flight.
        if (attempt.operation is Operation.Return && screen.discovery == Discovery.FAILED && foregroundReports.isNotEmpty()) {
            resolveReturn()
        }
        return null
    }

    private fun clearCommand(keepReply: Boolean = false) {
        ackTimeout?.cancel()
        pending = if (keepReply) pending?.copy(lateReplyOnly = true) else null
    }

    private fun clearPending() {
        clearCommand()
        replayGuardInputs = emptyList()
        if (rejectedSwitch == null && foregroundReports.isEmpty()) return
        rejectedSwitch = null
        clearReports()
    }

    private fun clearReports() {
        foregroundReports.clear()
        returnBeforeFallback = null
        val saved = savedRecovery.value?.evidence ?: return
        if (saved.reports.isNotEmpty() || saved.rejectedUntil != null) saveRecovery()
    }

    fun cancelReturn() {
        // A report received before the rejection deadline may still be queued after it expires.
        if (rejectedSwitch == null && trackedRecovery() !is Recovery.Return) return
        clearPending()
        dismissReturn()
    }

    private fun dismissReturn() {
        val issue = screen.issue.takeUnless { it == Problem.SWITCH || it == Problem.TIMEOUT }
        screen = screen.copy(recovery = null, issue = issue)
    }

    fun dismissSwitchPermissionNotice() {
        if (!screen.hasDialog && screen.problem == Problem.SWITCH_PERMISSION) {
            screen = screen.copy(denial = null)
        }
    }

    fun editConnection() {
        connection?.cancel()
        clearPending()
        link = null
        if (screen.repairingWake && screen.phase != Phase.OFFLINE) {
            screen = screen.copy(phase = Phase.OFFLINE, certificate = null, issue = screen.problem ?: Problem.PAIRING)
            return
        }
        legacyPanel = false
        screen = screen.copy(
            phase = Phase.SETUP, knownInputs = emptyList(), active = null, recovery = null, repairingWake = false,
            issue = null, denial = null, certificate = null, retrySeconds = null,
        )
    }

    fun forget(expectedAddress: String? = screen.savedAddress) {
        if (!storage.current || storage.wakeRequired) return
        if (screen.phase == Phase.FORGETTING || screen.hasDialog || expectedAddress != screen.savedAddress) return
        if (!screen.canForget && screen.storageFailure !in listOf(StorageFailure.LOAD, StorageFailure.DELETE)) return
        savedRecovery.value = null
        editConnection()
        // Keep the previous profile until the serialized writer confirms deletion.
        screen = screen.copy(phase = Phase.FORGETTING, storageFailure = null)
        saves.trySend(Profile())
    }
}
