package com.adamcsk1.sourcedeck.control

import okio.ByteString.Companion.encodeUtf8
import java.io.Serializable

/** Only the action offered to the user survives task restoration, never an in-flight command. */
sealed interface Recovery : Serializable {
    data class Return(val away: String, val home: String, val departed: Boolean = false) : Recovery
    data class Wake(val legacy: Boolean) : Recovery
}

data class SavedRecovery(private val tv: String, private val action: Recovery) : Serializable {
    fun restore(profile: Profile): Recovery? {
        if (tv != profile.identity()) return null
        if (action is Recovery.Return && (action.home != profile.home || !isHdmiId(action.home))) return null
        return action
    }

    companion object {
        fun capture(profile: Profile, action: Recovery): SavedRecovery? =
            profile.identity()?.let { SavedRecovery(it, action) }

        private fun Profile.identity() = pairing?.let { "$address:${it.fingerprint}".encodeUtf8().sha256().hex() }
    }
}
