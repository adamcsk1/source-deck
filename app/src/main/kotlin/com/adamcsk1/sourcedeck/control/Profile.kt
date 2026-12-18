package com.adamcsk1.sourcedeck.control

import kotlinx.coroutines.channels.ReceiveChannel
import java.io.Closeable

class Pairing(val fingerprint: String, val key: String)

data class Profile(
    val address: String = "",
    val pairing: Pairing? = null,
    val home: String? = null,
    val showDisconnected: Boolean = true,
    val custom: Map<String, Customization> = emptyMap(),
)

interface ProfileStore {
    suspend fun load(): Profile
    suspend fun save(profile: Profile)
}

interface TvLink : Closeable {
    val replies: ReceiveChannel<Reply>
    val fingerprint: String?
    fun send(message: String): Boolean
}
