package com.adamcsk1.sourcedeck.data

import com.adamcsk1.sourcedeck.control.*
import org.junit.Assert.*
import org.junit.Test
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator

class ProfileCipherTest {
    private val cipher = ProfileCipher(KeyGenerator.getInstance("AES").generateKey())
    private val profile = Profile(
        "192.168.10.2", Pairing("fingerprint", "test-pairing-value"), "HDMI_2", false,
        mapOf("HDMI_1" to Customization("Console 🕹", Device.XBOX), "HDMI_3" to Customization("Room")),
    )

    @Test fun encryptedProfileRoundTripsWithoutExposingPairingData() {
        val bytes = cipher.encrypt(profile)
        assertFalse(bytes.decodeToString().contains(profile.pairing!!.key))
        assertFalse(bytes.contentEquals(cipher.encrypt(profile)))
        val restored = cipher.decrypt(bytes)
        assertEquals(profile.pairing.key, restored.pairing!!.key)
        assertEquals(profile.pairing.fingerprint, restored.pairing.fingerprint)
        assertEquals(profile, restored.copy(pairing = profile.pairing))
    }

    @Test fun emptyOptionsStayUnset() {
        val initial = Profile("10.0.0.10")
        assertEquals(initial, cipher.decrypt(cipher.encrypt(initial)))
    }

    @Test fun wrongKeyTamperingAndTruncationFailClosed() {
        val bytes = cipher.encrypt(profile)
        val otherDevice = ProfileCipher(KeyGenerator.getInstance("AES").generateKey())
        assertThrows(GeneralSecurityException::class.java) { otherDevice.decrypt(bytes) }
        bytes[7] = bytes[7].inc()
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt(bytes) }
        assertThrows(IllegalArgumentException::class.java) { cipher.decrypt(ByteArray(8)) }
    }
}
