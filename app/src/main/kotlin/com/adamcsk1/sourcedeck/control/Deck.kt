package com.adamcsk1.sourcedeck.control

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import javax.net.ssl.SSLException

enum class Phase { LOADING, SETUP, CONNECTING, PAIRING, READY, OFFLINE }

enum class Problem {
    ADDRESS, STORAGE, UNREACHABLE, CERTIFICATE, PAIRING, INPUTS, SWITCH, TIMEOUT, SCREEN_OFF, SCREEN_ON, SCREEN_TIMEOUT
}

data class DeckState(
    val profile: Profile = Profile(),
    val phase: Phase = Phase.LOADING,
    val inputs: List<Input> = emptyList(),
    val active: String? = null,
    val away: String? = null,
    val wakeDialog: Boolean = false,
    val problem: Problem? = null,
) {
    val hasDialog get() = away != null || wakeDialog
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
    private val store: ProfileStore,
    private val open: (String, Pairing?) -> TvLink,
) {
    private val mutable = MutableStateFlow(DeckState())
    val state = mutable.asStateFlow()
    private var screen: DeckState
        get() = mutable.value
        set(value) { mutable.value = value }

    private val saves = Channel<Profile>(Channel.CONFLATED)
    private var connection: Job? = null
    private var link: TvLink? = null
    private var foreground: String? = null
    private var observedAway = false
    private var restoring = false
    private var legacyPanel = false
    private var nextRequest = 0L
    private var pending: String? = null
    private var deadline: Job? = null

    init {
        scope.launch {
            for (profile in saves) {
                try {
                    store.save(profile)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    screen = screen.copy(problem = Problem.STORAGE)
                }
            }
        }
        scope.launch {
            val saved = try {
                store.load()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                screen = DeckState(phase = Phase.SETUP, problem = Problem.STORAGE)
                return@launch
            }
            screen = DeckState(saved, Phase.SETUP)
            if (saved.address.isNotEmpty()) connect(saved.address)
        }
    }

    fun connect(address: String, pairAgain: Boolean = false) {
        if (!isLocalAddress(address)) {
            screen = screen.copy(problem = Problem.ADDRESS)
            return
        }
        connection?.cancel()
        clearPending()
        val sameTV = address == screen.profile.address
        val profile = when {
            !sameTV -> Profile(address)
            pairAgain -> screen.profile.copy(pairing = null)
            else -> screen.profile
        }
        if (!sameTV || pairAgain) {
            restoring = false
            legacyPanel = false
            screen = DeckState(profile, Phase.CONNECTING)
        }
        connection = scope.launch {
            var retries = 0
            while (isActive) {
                screen = screen.copy(phase = Phase.CONNECTING, problem = null)
                foreground = null
                observedAway = screen.away != null
                val issue = try {
                    open(address, screen.profile.pairing).use { socket ->
                        link = socket
                        runSession(socket) { retries = 0 }
                    }
                } catch (_: SSLException) {
                    Problem.CERTIFICATE
                } catch (_: IOException) {
                    Problem.UNREACHABLE
                } catch (_: java.security.GeneralSecurityException) {
                    Problem.CERTIFICATE
                }
                clearPending()
                screen = screen.copy(phase = Phase.OFFLINE, problem = issue)
                if (issue != Problem.UNREACHABLE || screen.profile.pairing == null || retries >= 3) break
                delay(1_000L shl retries++)
            }
        }
    }

    private suspend fun runSession(socket: TvLink, ready: () -> Unit): Problem {
        val registered = withTimeoutOrNull(60_000) {
            for (reply in socket.replies) {
                when (reply) {
                    is Reply.Registered -> return@withTimeoutOrNull reply
                    Reply.Prompt -> screen = screen.copy(phase = Phase.PAIRING)
                    is Reply.Rejected -> break
                    else -> continue
                }
            }
            null
        } ?: return Problem.PAIRING
        val key = registered.key ?: screen.profile.pairing?.key ?: return Problem.PAIRING
        val pin = socket.fingerprint ?: return Problem.CERTIFICATE
        if (key != screen.profile.pairing?.key) save(screen.profile.copy(pairing = Pairing(pin, key)))
        if (!socket.send(WebOs.foreground()) || !socket.send(WebOs.inputs())) return Problem.UNREACHABLE
        val loaded = withTimeoutOrNull(8_000) {
            for (reply in socket.replies) {
                when (reply) {
                    is Reply.Sources -> {
                        acceptInputs(reply.inputs)
                        return@withTimeoutOrNull true
                    }
                    is Reply.Foreground -> acceptForeground(reply.appId)
                    is Reply.Rejected -> if (reply.request == WebOs.INPUTS) return@withTimeoutOrNull false
                    else -> Unit
                }
            }
            false
        }
        if (loaded != true) return Problem.INPUTS
        ready()
        if (restoring) {
            if (screen.wakeDialog) turnScreenOn() else returnToFireTV()
        }
        for (reply in socket.replies) {
            when (reply) {
                is Reply.Foreground -> acceptForeground(reply.appId)
                is Reply.Sources -> acceptInputs(reply.inputs)
                is Reply.Switched -> if (reply.request == pending) finishSwitch()
                is Reply.ScreenChanged -> if (reply.request == pending) {
                    clearPending()
                    screen = screen.copy(wakeDialog = !restoring, problem = null)
                    restoring = false
                }
                is Reply.Rejected -> when (reply.request) {
                    pending -> if (screen.wakeDialog && reply.missingService && !legacyPanel) {
                        // Some TVs only wake through the same legacy service that blanked the panel.
                        legacyPanel = true
                        sendPanel()
                    } else failCommand()
                    WebOs.INPUTS -> screen = screen.copy(problem = Problem.INPUTS)
                }
                else -> Unit
            }
        }
        return Problem.UNREACHABLE
    }

    private fun acceptInputs(inputs: List<Input>) {
        screen = screen.copy(phase = Phase.READY, inputs = inputs, problem = null)
        acceptForeground(foreground)
    }

    private fun acceptForeground(appId: String?) {
        foreground = appId
        val active = screen.inputs.foreground(appId)
        screen = screen.copy(active = active?.id)
        if (screen.profile.home == null && active?.hdmi == true && screen.away == null) {
            chooseHome(active.id)
        }
        if (screen.away == null || active == null) return
        if (active.id != screen.home) {
            observedAway = true
        } else if (observedAway || restoring) {
            cancelReturn()
        }
    }

    fun chooseHome(id: String) {
        if (screen.inputs.any { it.hdmi && it.id == id }) save(screen.profile.copy(home = id))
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
        screen = screen.copy(profile = profile)
        saves.trySend(profile)
    }

    fun select(id: String) {
        if (screen.phase != Phase.READY || screen.home == null || screen.hasDialog || pending != null) return
        if (id == screen.active || screen.inputs.none { it.id == id }) return
        observedAway = false
        restoring = id == screen.home
        screen = screen.copy(away = id.takeUnless { restoring }, problem = null)
        sendSwitch(id)
    }

    fun returnToFireTV() {
        if (screen.away == null || (restoring && pending != null)) return
        restoring = true
        if (screen.phase == Phase.OFFLINE) connect(screen.profile.address)
        if (screen.phase == Phase.READY) {
            val home = screen.home
            if (home == null) failCommand() else sendSwitch(home)
        }
    }

    fun turnScreenOff() {
        if (screen.phase != Phase.READY || screen.hasDialog || pending != null) return
        restoring = false
        screen = screen.copy(wakeDialog = true, problem = null)
        sendPanel()
    }

    fun turnScreenOn() {
        if (!screen.wakeDialog || (restoring && pending != null)) return
        restoring = true
        when (screen.phase) {
            Phase.OFFLINE -> connect(screen.profile.address)
            Phase.READY -> sendPanel()
            else -> Unit
        }
    }

    private fun sendPanel() {
        val prefix = if (legacyPanel) "screen-legacy-" else "screen-"
        val request = "$prefix${++nextRequest}"
        sendCommand(request, WebOs.screen(request, on = restoring, legacy = legacyPanel))
    }

    private fun sendSwitch(id: String) {
        val request = "switch-${++nextRequest}"
        sendCommand(request, WebOs.switch(request, id))
    }

    private fun sendCommand(request: String, message: String) {
        clearPending()
        pending = request
        if (link?.send(message) != true) {
            failCommand()
            return
        }
        deadline = scope.launch {
            delay(8_000)
            // The TV may have acted even without an acknowledgement. Keep the blind action available.
            pending = null
            restoring = false
            screen = screen.copy(problem = if (screen.wakeDialog) Problem.SCREEN_TIMEOUT else Problem.TIMEOUT)
        }
    }

    private fun finishSwitch() {
        val target = if (restoring) screen.home else screen.away
        clearPending()
        if (restoring) cancelReturn()
        screen = screen.copy(active = target, problem = null)
    }

    private fun failCommand() {
        clearPending()
        screen = if (screen.wakeDialog) {
            screen.copy(wakeDialog = restoring, problem = if (restoring) Problem.SCREEN_ON else Problem.SCREEN_OFF)
        } else {
            screen.copy(away = if (restoring) screen.away else null, problem = Problem.SWITCH)
        }
        restoring = false
    }

    private fun clearPending() {
        deadline?.cancel()
        pending = null
    }

    fun cancelReturn() {
        clearPending()
        restoring = false
        screen = screen.copy(away = null, wakeDialog = false, problem = null)
    }

    fun editConnection() {
        connection?.cancel()
        clearPending()
        restoring = false
        legacyPanel = false
        screen = DeckState(screen.profile, Phase.SETUP)
    }

    fun forget() {
        editConnection()
        screen = DeckState(phase = Phase.SETUP)
        saves.trySend(Profile())
    }
}
