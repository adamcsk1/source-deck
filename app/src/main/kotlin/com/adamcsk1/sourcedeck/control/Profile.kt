package com.adamcsk1.sourcedeck.control

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class Pairing(val fingerprint: String, val key: String)

data class Profile(
    val address: String = "",
    val pairing: Pairing? = null,
    val home: String? = null,
    val showDisconnected: Boolean = true,
    val custom: Map<String, Customization> = emptyMap(),
) {
    internal fun sameTvAndPort(other: Profile) =
        address == other.address && home == other.home && pairing?.fingerprint == other.pairing?.fingerprint

    internal fun sameRecovery(other: Profile) = sameTvAndPort(other) && pairing?.key == other.pairing?.key
}

abstract class ProfileStore(private val file: Access = Access()) {
    internal class Revision(val profile: Profile)
    internal enum class Panel { TURNING_OFF, NEEDS_WAKE }

    // All handles to the same single-process DataStore share this lock and revision.
    class Access {
        internal val lock = Mutex()
        internal val revision = MutableStateFlow<Revision?>(null)
        internal val changingRecovery = ConcurrentHashMap.newKeySet<Session>()
        internal val panels = MutableStateFlow<Map<Session, Panel>>(emptyMap())
        internal val wakeRevision = AtomicLong()
    }

    protected abstract suspend fun read(): Profile
    protected abstract suspend fun write(profile: Profile)

    inner class Session {
        private var loaded = file.revision.value
        private var wakeAtReservation = file.wakeRevision.get()
        val current get() = loaded === file.revision.value
        val canDepart get() = file.changingRecovery.isEmpty() && current
        val wakeRequired get() = Panel.NEEDS_WAKE in file.panels.value.values

        internal fun setPanel(panel: Panel?) {
            // A quick wake can clear the panel before a queued Forget reaches the writer.
            if (panel == Panel.NEEDS_WAKE && file.panels.value[this] != panel) file.wakeRevision.incrementAndGet()
            file.panels.update { owners ->
                when {
                    owners[this] == panel -> owners
                    panel == null -> owners - this
                    else -> owners + (this to panel)
                }
            }
        }

        internal fun releasePanel() {
            // Losing the controller is not a rejection of Screen Off. Invalidate queued confirmations.
            if (file.panels.value[this] == Panel.TURNING_OFF) file.wakeRevision.incrementAndGet()
            setPanel(null)
        }

        suspend fun watchPanel(changed: (Boolean) -> Unit) {
            file.panels.collect { changed(Panel.NEEDS_WAKE in it.values) }
        }

        // Reserve before queuing a write, including time spent waiting for an earlier card save.
        fun setChangingRecovery(changing: Boolean) {
            if (changing) {
                wakeAtReservation = file.wakeRevision.get()
                file.changingRecovery.add(this)
            } else file.changingRecovery.remove(this)
        }

        suspend fun watch(invalidate: () -> Unit) {
            file.revision.collect { if (!current) invalidate() }
        }

        fun refresh(profile: Profile, action: Recovery?): Profile? {
            val latest = file.revision.value ?: return null
            if (!profile.sameRecovery(latest.profile)) {
                if (action == null || SavedRecovery.capture(profile, action)?.restore(latest.profile) == null) return null
            }
            loaded = latest
            return latest.profile
        }

        suspend fun load() = file.lock.withLock {
            loaded = file.revision.value
            read()
        }

        suspend fun save(profile: Profile): Boolean {
            // A card refresh while waiting for the lock cannot authorize an older edit.
            val expected = loaded
            val deleting = profile.address.isEmpty()
            // Wait for Screen Off outside the disk lock. A timeout protects the pairing like success.
            if (deleting) {
                val owners = file.panels.first { it.isEmpty() || Panel.NEEDS_WAKE in it.values }
                if (owners.isNotEmpty()) return false
            }
            return file.lock.withLock {
                if (expected !== file.revision.value) return false
                if (deleting && file.panels.value.isNotEmpty()) return false
                if (deleting && wakeAtReservation != file.wakeRevision.get()) return false
                // Activity teardown must not interrupt revision publication after a disk commit.
                withContext(NonCancellable) {
                    write(profile)
                    loaded = Revision(profile)
                    file.revision.value = loaded
                }
                true
            }
        }
    }
}

interface TvLink : Closeable {
    val replies: ReceiveChannel<Reply>
    fun send(message: String): Boolean
}
