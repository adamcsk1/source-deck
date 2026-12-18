package com.adamcsk1.sourcedeck.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.adamcsk1.sourcedeck.control.Pairing
import com.adamcsk1.sourcedeck.control.Profile
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.UUID

class LocalProfileTest {
    @Test fun androidKeystoreProtectsStoredPairingAndForgetRemovesIt() = runBlocking {
        val alias = "sourcedeck.test.${UUID.randomUUID()}"
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "$alias.preferences_pb")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        try {
            val pairing = Pairing("fixture-pin", "fixture-client-key")
            LocalProfile(store, alias).save(Profile("10.0.0.1", pairing, "HDMI_2"))
            assertFalse(file.readText().contains(pairing.key))
            val reopened = LocalProfile(store, alias)
            assertEquals(pairing.key, reopened.load().pairing?.key)
            reopened.save(Profile())
            assertEquals(Profile(), reopened.load())
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
            file.delete()
        }
    }
}
