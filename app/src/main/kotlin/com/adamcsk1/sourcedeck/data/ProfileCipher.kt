package com.adamcsk1.sourcedeck.data

import com.adamcsk1.sourcedeck.control.*
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ProfileCipher(private val key: SecretKey) {
    fun encrypt(profile: Profile): ByteArray {
        val custom = JSONObject()
        profile.custom.forEach { (id, value) ->
            custom.put(id, JSONObject().put("name", value.name).put("icon", value.icon?.name))
        }
        val data = JSONObject()
            .put("address", profile.address).put("fingerprint", profile.pairing?.fingerprint)
            .put("key", profile.pairing?.key).put("home", profile.home)
            .put("showDisconnected", profile.showDisconnected).put("custom", custom)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV_SIZE)
        return cipher.iv + cipher.doFinal(data.toString().toByteArray())
    }

    fun decrypt(bytes: ByteArray): Profile {
        require(bytes.size > IV_SIZE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_SIZE))
        val data = JSONObject(cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE).decodeToString())
        val address = data.getString("address")
        require(isLocalAddress(address))
        val custom = data.getJSONObject("custom")
        return Profile(
            address = address,
            pairing = if (data.has("key")) Pairing(data.getString("fingerprint"), data.getString("key")) else null,
            home = data.optString("home").ifBlank { null },
            showDisconnected = data.optBoolean("showDisconnected", true),
            custom = custom.keys().asSequence().associateWith { id ->
                val value = custom.getJSONObject(id)
                Customization(value.optString("name"), Device.entries.find { it.name == value.optString("icon") })
            },
        )
    }

    private companion object {
        const val IV_SIZE = 12
    }
}
