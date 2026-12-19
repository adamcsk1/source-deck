package com.adamcsk1.sourcedeck.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.adamcsk1.sourcedeck.control.Profile
import com.adamcsk1.sourcedeck.control.ProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

private val profileKey = byteArrayPreferencesKey("tv")
private val deletion = ProfileDeletion()
private val Context.settings by preferencesDataStore("sourcedeck", corruptionHandler = deletion.onCorruption)

/** DataStore reads before every edit. Only a confirmed Forget may replace an unreadable file. */
internal class ProfileDeletion {
    val access = ProfileStore.Access()
    private val forgetting = Mutex()
    val onCorruption = ReplaceFileCorruptionHandler<Preferences> { error ->
        if (!forgetting.isLocked) throw error
        emptyPreferences()
    }

    suspend fun remove(store: DataStore<Preferences>) {
        forgetting.withLock { store.edit { it.remove(profileKey) } }
    }
}

class LocalProfile internal constructor(
    private val store: DataStore<Preferences>,
    alias: String,
    private val reset: ProfileDeletion,
) : ProfileStore(reset.access) {
    constructor(context: Context) : this(context.applicationContext.settings, "sourcedeck.tv", deletion)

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

    override suspend fun read(): Profile = withContext(Dispatchers.IO) {
        store.data.first()[profileKey]?.let { cipher.decrypt(it) } ?: Profile()
    }

    override suspend fun write(profile: Profile): Unit = withContext(Dispatchers.IO) {
        if (profile == Profile()) return@withContext reset.remove(store)
        require(profile.address.isNotBlank())
        val encrypted = cipher.encrypt(profile)
        store.edit { it[profileKey] = encrypted }
    }
}
