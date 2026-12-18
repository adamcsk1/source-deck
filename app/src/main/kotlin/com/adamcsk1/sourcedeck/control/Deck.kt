package com.adamcsk1.sourcedeck.control

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import javax.net.ssl.SSLException

enum class Phase { LOADING, SETUP, CONNECTING, PAIRING, READY, OFFLINE, FORGETTING }

enum class StorageFailure { LOAD, SAVE, DELETE }

enum class Problem {
    ADDRESS, UNREACHABLE, CERTIFICATE, PAIRING, INPUTS, SWITCH, TIMEOUT, SCREEN_OFF, SCREEN_ON, SCREEN_TIMEOUT
}

sealed interface Recovery {
    data class Return(val away: String, val home: String, val departed: Boolean = false) : Recovery
    data class Wake(val legacy: Boolean) : Recovery
}

private sealed interface Operation {
    data class Switch(val target: String) : Operation
    data class Return(val home: String) : Operation
    data object ScreenOff : Operation
    data object ScreenOn : Operation
}

private data class Pending(val operation: Operation, val request: String? = null) {
    val restoring get() = operation is Operation.Return || operation == Operation.ScreenOn
}

data class DeckState(
    val profile: Profile = Profile(),
    val phase: Phase = Phase.LOADING,
    val inputs: List<Input> = emptyList(),
    val active: String? = null,
    val recovery: Recovery? = null,
    val problem: Problem? = null,
    val storageFailure: StorageFailure? = null,
) {
    val away get() = (recovery as? Recovery.Return)?.away
    val wakeDialog get() = recovery is Recovery.Wake
    val hasDialog get() = recovery != null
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
    private var legacyPanel = false
    private var nextRequest = 0L
    private var pending: Pending? = null
    private var deadline: Job? = null

    init {
        scope.launch {
            for (profile in saves) {
                val deleting = profile.address.isEmpty()
                val failure = try {
                    store.save(profile)
                    null
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (deleting) StorageFailure.DELETE else StorageFailure.SAVE
                }
                if (deleting) {
                    screen = if (failure == null) DeckState(phase = Phase.SETUP)
                    else screen.copy(phase = Phase.OFFLINE, storageFailure = failure)
                } else if (screen.profile == profile && screen.phase != Phase.FORGETTING) {
                    screen = screen.copy(storageFailure = failure)
                }
            }
        }
        load()
    }

    fun load() {
        if (screen.phase != Phase.LOADING && screen.storageFailure !in listOf(StorageFailure.LOAD, StorageFailure.DELETE)) return
        screen = DeckState()
        scope.launch {
            val saved = try {
                store.load()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                screen = DeckState(phase = Phase.OFFLINE, storageFailure = StorageFailure.LOAD)
                return@launch
            }
            screen = DeckState(saved, Phase.SETUP)
            if (saved.address.isNotEmpty()) connect(saved.address)
        }
    }

    fun connect(address: String, pairAgain: Boolean = false) {
        if (screen.phase == Phase.FORGETTING || screen.phase == Phase.LOADING || screen.storageFailure == StorageFailure.LOAD) return
        if (!isLocalAddress(address)) {
            screen = screen.copy(problem = Problem.ADDRESS)
            return
        }
        connection?.cancel()
        disconnect()
        val sameTV = address == screen.profile.address
        val profile = when {
            !sameTV -> Profile(address)
            pairAgain -> screen.profile.copy(pairing = null)
            else -> screen.profile
        }
        if (!sameTV || pairAgain) {
            clearPending()
            legacyPanel = false
            screen = DeckState(profile, Phase.CONNECTING, storageFailure = screen.storageFailure)
        }
        connection = scope.launch {
            var retries = 0
            while (isActive) {
                screen = screen.copy(phase = Phase.CONNECTING, problem = null)
                foreground = null
                var stable: Job? = null
                val issue = try {
                    open(address, screen.profile.pairing).use { socket ->
                        runSession(socket) {
                            stable = launch {
                                delay(30_000)
                                retries = 0
                            }
                        }
                    }
                } catch (_: SSLException) {
                    Problem.CERTIFICATE
                } catch (_: IOException) {
                    Problem.UNREACHABLE
                } catch (_: java.security.GeneralSecurityException) {
                    Problem.CERTIFICATE
                } finally {
                    stable?.cancel()
                }
                disconnect()
                screen = screen.copy(phase = Phase.OFFLINE, problem = issue)
                if (issue != Problem.UNREACHABLE || screen.profile.pairing == null || retries >= 3) break
                delay(1_000L shl retries++)
            }
        }
    }

    private fun disconnect() {
        link = null
        deadline?.cancel()
        // Only replay an explicit OK to restore, never a switch away or a screen-off request.
        pending = pending?.takeIf { it.restoring }?.copy(request = null)
    }

    private suspend fun runSession(socket: TvLink, ready: () -> Unit): Problem {
        val registered = withTimeoutOrNull(60_000) {
            for (reply in socket.replies) {
                when (reply) {
                    is Reply.Registered -> return@withTimeoutOrNull reply
                    Reply.Prompt -> screen = screen.copy(phase = Phase.PAIRING)
                    is Reply.Rejected -> return@withTimeoutOrNull null
                    else -> continue
                }
            }
            throw IOException("TV disconnected during registration")
        } ?: return Problem.PAIRING
        val key = registered.key ?: screen.profile.pairing?.key ?: return Problem.PAIRING
        val pin = socket.fingerprint ?: return Problem.CERTIFICATE
        val firstPair = screen.profile.pairing == null && screen.profile.home == null
        if (key != screen.profile.pairing?.key) save(screen.profile.copy(pairing = Pairing(pin, key)))
        link = socket
        val recovering = screen.hasDialog
        if (recovering) {
            // A paired TV can restore the panel or the verified port without listing any inputs.
            screen = screen.copy(phase = Phase.READY)
            pending?.let { send(it.operation) }
        }
        if (!socket.send(WebOs.foreground()) || !socket.send(WebOs.inputs())) return Problem.UNREACHABLE
        if (!recovering && !loadInputs(socket, firstPair)) return Problem.INPUTS
        ready()
        for (reply in socket.replies) {
            when (reply) {
                is Reply.Foreground -> acceptForeground(reply.appId)
                is Reply.Sources -> acceptInputs(reply.inputs)
                is Reply.Switched -> complete(reply.request)
                is Reply.ScreenChanged -> complete(reply.request)
                is Reply.Rejected -> reject(reply)
                else -> Unit
            }
        }
        return Problem.UNREACHABLE
    }

    private suspend fun loadInputs(socket: TvLink, firstPair: Boolean): Boolean {
        var inputs: List<Input>? = null
        var initial: Reply.Foreground? = null
        withTimeoutOrNull(8_000) {
            for (reply in socket.replies) {
                when (reply) {
                    is Reply.Sources -> inputs = reply.inputs
                    is Reply.Foreground -> {
                        if (initial == null) initial = reply
                        foreground = reply.appId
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
        acceptInputs(ports)
        if (firstPair) ports.foreground(initial?.appId)?.takeIf { it.hdmi }?.let { chooseHome(it.id) }
        return true
    }

    private fun acceptInputs(inputs: List<Input>) {
        screen = screen.copy(phase = Phase.READY, inputs = inputs)
        acceptForeground(foreground)
    }

    private fun acceptForeground(appId: String?) {
        foreground = appId
        val active = screen.inputs.foreground(appId)
        screen = screen.copy(active = active?.id)
        val recovery = screen.recovery as? Recovery.Return ?: return
        if (active == null) return
        if (active.id != recovery.home) screen = screen.copy(recovery = recovery.copy(departed = true))
        else if (recovery.departed) cancelReturn()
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
        if (screen.phase == Phase.FORGETTING || profile.address.isEmpty()) return
        screen = screen.copy(profile = profile)
        saves.trySend(profile)
    }

    fun retrySave() {
        if (screen.storageFailure == StorageFailure.SAVE) save(screen.profile)
    }

    fun select(id: String) {
        val home = screen.home ?: return
        if (screen.phase != Phase.READY || screen.hasDialog || pending != null) return
        if (id == screen.active || screen.inputs.none { it.id == id }) return
        if (id != home) screen = screen.copy(recovery = Recovery.Return(id, home))
        send(Operation.Switch(id))
    }

    fun returnToFireTV() {
        val recovery = screen.recovery as? Recovery.Return ?: return
        restore(Operation.Return(recovery.home))
    }

    fun turnScreenOff() {
        if (screen.phase != Phase.READY || screen.hasDialog || pending != null) return
        screen = screen.copy(recovery = Recovery.Wake(legacyPanel))
        send(Operation.ScreenOff)
    }

    fun turnScreenOn() {
        if (screen.wakeDialog) restore(Operation.ScreenOn)
    }

    private fun restore(operation: Operation) {
        if (pending?.restoring == true && screen.phase != Phase.OFFLINE) return
        if (screen.phase == Phase.READY) send(operation)
        else {
            pending = Pending(operation)
            if (screen.phase == Phase.OFFLINE) connect(screen.profile.address)
        }
    }

    private fun send(operation: Operation) {
        clearPending()
        screen = screen.copy(problem = null)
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
        pending = Pending(operation, request)
        if (link?.send(message) != true) {
            reject(Reply.Rejected(request))
            return
        }
        deadline = scope.launch {
            delay(8_000)
            // The TV may have acted even without an acknowledgement. Keep the blind action available.
            pending = null
            screen = screen.copy(problem = if (screen.wakeDialog) Problem.SCREEN_TIMEOUT else Problem.TIMEOUT)
        }
    }

    private fun complete(request: String) {
        val operation = pending?.takeIf { it.request == request }?.operation ?: return
        clearPending()
        screen = when (operation) {
            is Operation.Switch -> screen.copy(active = operation.target)
            is Operation.Return -> screen.copy(active = operation.home, recovery = null)
            Operation.ScreenOff -> screen
            Operation.ScreenOn -> screen.copy(recovery = null)
        }
    }

    private fun reject(reply: Reply.Rejected) {
        val operation = pending?.takeIf { it.request == reply.request }?.operation ?: return
        if (screen.wakeDialog && reply.missingService && !legacyPanel) {
            legacyPanel = true
            screen = screen.copy(recovery = Recovery.Wake(true))
            send(operation)
            return
        }
        clearPending()
        screen = when (operation) {
            is Operation.Switch -> screen.copy(recovery = null, problem = Problem.SWITCH)
            is Operation.Return -> screen.copy(problem = Problem.SWITCH)
            Operation.ScreenOff -> screen.copy(recovery = null, problem = Problem.SCREEN_OFF)
            Operation.ScreenOn -> screen.copy(problem = Problem.SCREEN_ON)
        }
    }

    private fun clearPending() {
        deadline?.cancel()
        pending = null
    }

    fun cancelReturn() {
        if (screen.recovery !is Recovery.Return) return
        clearPending()
        screen = screen.copy(recovery = null, problem = null)
    }

    fun editConnection() {
        connection?.cancel()
        clearPending()
        link = null
        legacyPanel = false
        screen = DeckState(screen.profile, Phase.SETUP, storageFailure = screen.storageFailure)
    }

    fun forget() {
        if (screen.phase == Phase.FORGETTING) return
        editConnection()
        // Keep the previous profile until the serialized writer confirms deletion.
        screen = screen.copy(phase = Phase.FORGETTING, storageFailure = null)
        saves.trySend(Profile())
    }
}
