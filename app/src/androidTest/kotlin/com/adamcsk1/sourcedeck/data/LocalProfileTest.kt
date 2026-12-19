package com.adamcsk1.sourcedeck.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.adamcsk1.sourcedeck.control.Pairing
import com.adamcsk1.sourcedeck.control.Profile
import com.adamcsk1.sourcedeck.control.ProfileStore
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.UUID

class LocalProfileTest {
    private fun withStore(test: suspend (File, () -> ProfileStore.Session) -> Unit) = runBlocking {
        val alias = "sourcedeck.test.${UUID.randomUUID()}"
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "$alias.preferences_pb")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val deletion = ProfileDeletion()
        val store = PreferenceDataStoreFactory.create(corruptionHandler = deletion.onCorruption, scope = scope) { file }
        try {
            test(file) { LocalProfile(store, alias, deletion).Session() }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
            file.delete()
        }
    }

    @Test fun androidKeystoreProtectsStoredPairingAndForgetRemovesIt() = withStore { file, open ->
        val pairing = Pairing("fixture-pin", "fixture-client-key")
        open().save(Profile("10.0.0.1", pairing, "HDMI_2"))
        assertFalse(file.readText().contains(pairing.key))
        val reopened = open()
        assertEquals(pairing.key, reopened.load().pairing?.key)
        val stale = open()
        stale.load()
        assertTrue(reopened.save(Profile()))
        assertFalse(stale.save(Profile("10.0.0.1", pairing, "HDMI_2")))
        assertEquals(Profile(), reopened.load())
    }

    @Test fun truncatedPreferencesSurviveReadsAndWritesUntilConfirmedForget() = withStore { file, open ->
        val truncated = byteArrayOf(10, 8, 1)
        file.writeBytes(truncated)
        val profile = open()
        val next = Profile("10.0.0.2", Pairing("pin", "next-key"), "HDMI_1")
        assertTrue(runCatching { profile.load() }.exceptionOrNull() is CorruptionException)
        assertTrue(runCatching { profile.save(next) }.exceptionOrNull() is CorruptionException)
        assertArrayEquals(truncated, file.readBytes())
        profile.save(Profile())
        assertEquals(Profile(), profile.load())
        assertFalse(file.readBytes().contentEquals(truncated))
        profile.save(next)
        assertEquals(next.pairing!!.key, open().load().pairing?.key)
    }
}
