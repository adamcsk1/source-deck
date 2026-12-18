package com.adamcsk1.sourcedeck.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.adamcsk1.sourcedeck.control.Profile
import com.adamcsk1.sourcedeck.control.ProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

private val Context.settings by preferencesDataStore("sourcedeck")

class LocalProfile internal constructor(private val store: DataStore<Preferences>, alias: String) : ProfileStore {
    constructor(context: Context) : this(context.applicationContext.settings, "sourcedeck.tv")

    private val profileKey = byteArrayPreferencesKey("tv")
    private val cipher by lazy {
        val provider = "AndroidKeyStore"
        val keys = KeyStore.getInstance(provider).apply { load(null) }
        val key = keys.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", provider).run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
        ProfileCipher(key)
    }

    override suspend fun load(): Profile = withContext(Dispatchers.IO) {
        store.data.first()[profileKey]?.let { cipher.decrypt(it) } ?: Profile()
    }

    override suspend fun save(profile: Profile): Unit = withContext(Dispatchers.IO) {
        val encrypted = if (profile.address.isBlank()) null else cipher.encrypt(profile)
        store.edit {
            if (encrypted == null) it.remove(profileKey) else it[profileKey] = encrypted
        }
        Unit
    }
}
