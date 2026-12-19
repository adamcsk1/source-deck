package com.adamcsk1.sourcedeck.control

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable

class Pairing(val fingerprint: String, val key: String)

data class Profile(
    val address: String = "",
    val pairing: Pairing? = null,
    val home: String? = null,
    val showDisconnected: Boolean = true,
    val custom: Map<String, Customization> = emptyMap(),
) {
    internal fun sameRecovery(other: Profile) =
        address == other.address && home == other.home &&
            pairing?.fingerprint == other.pairing?.fingerprint && pairing?.key == other.pairing?.key
}

abstract class ProfileStore(private val file: Access = Access()) {
    // All handles to the same single-process DataStore share this lock and revision.
    class Access {
        internal val lock = Mutex()
        internal val revision = MutableStateFlow(0L)
    }

    protected abstract suspend fun read(): Profile
    protected abstract suspend fun write(profile: Profile)

    inner class Session {
        private var loaded = file.revision.value
        val current get() = loaded == file.revision.value

        suspend fun watch(invalidate: () -> Unit) {
            file.revision.collect { if (!current) invalidate() }
        }

        suspend fun load() = file.lock.withLock {
            loaded = file.revision.value
            read()
        }

        suspend fun save(profile: Profile): Boolean = file.lock.withLock {
            if (!current) return false
            // Activity teardown must not interrupt revision publication after a disk commit.
            withContext(NonCancellable) {
                write(profile)
                file.revision.value = ++loaded
            }
            true
        }
    }
}

interface TvLink : Closeable {
    val replies: ReceiveChannel<Reply>
    fun send(message: String): Boolean
}
