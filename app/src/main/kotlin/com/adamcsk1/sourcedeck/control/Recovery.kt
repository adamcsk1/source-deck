package com.adamcsk1.sourcedeck.control

import okio.ByteString.Companion.encodeUtf8
import java.io.Serializable

/** Task restoration can offer a recovery action, never replay an in-flight command. */
sealed interface Recovery : Serializable {
    data class Return(val away: String, val home: String, val departed: Boolean = false) : Recovery
    data class Wake(val legacy: Boolean) : Recovery
}

internal data class ForegroundReport(
    val appId: String,
    val receivedAt: Long,
    val cachedInput: String?,
    val beforeReturn: Boolean,
) : Serializable

internal data class ReturnEvidence(
    val original: Recovery.Return,
    val rejectedUntil: Long?,
    val reports: List<ForegroundReport>,
    private val inputApps: Map<String, String?>,
    private val guardApps: Map<String, String?>,
) : Serializable {
    // Older mappings can block a retry, but must never confirm a return during fallback.
    val cachedInputs get() = inputApps.asInputs()
    val replayGuardInputs get() = guardApps.asInputs()

    private fun Map<String, String?>.asInputs() = map { (id, appId) -> Input(id, "", appId, null) }
}

data class SavedRecovery private constructor(
    private val tv: String,
    internal val action: Recovery?,
    internal val evidence: ReturnEvidence?,
) : Serializable {
    fun restore(profile: Profile): Recovery? = forProfile(profile)?.action

    internal fun forProfile(profile: Profile): SavedRecovery? {
        if (tv != profile.identity()) return null
        if (action is Recovery.Return && (action.home != profile.home || !isHdmiId(action.home))) return null
        val home = evidence?.original?.home
        if (home != null && (home != profile.home || !isHdmiId(home))) return null
        return this
    }

    companion object {
        internal fun capture(profile: Profile, action: Recovery?, evidence: ReturnEvidence? = null): SavedRecovery? {
            if (action == null && evidence == null) return null
            return profile.identity()?.let { SavedRecovery(it, action, evidence) }
        }

        private fun Profile.identity() = pairing?.let { "$address:${it.fingerprint}".encodeUtf8().sha256().hex() }
    }
}
