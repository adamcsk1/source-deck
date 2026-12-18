package com.adamcsk1.sourcedeck.control

import org.junit.Assert.*
import org.junit.Test

class InputTest {
    @Test fun onlyNumericHdmiPortsAreEligibleForReturn() {
        for (id in listOf("HDMI_1", "hdmi2", "HDMI_12")) assertTrue(id, Input(id, "", null, null).hdmi)
        for (id in listOf("HDMI", "HDMI_", "HDMI_SETTINGS", "HDMI_1_APP", "HDMI_0", "HDMI_01", "HDMI_123")) {
            assertFalse(id, Input(id, "", null, null).hdmi)
        }
    }

    @Test fun onlyPrivateUnambiguousIpv4AddressesPass() {
        listOf("192.168.1.10", "10.0.0.1", "172.16.0.1", "172.31.255.254").forEach {
            assertTrue(it, isLocalAddress(it))
        }
        listOf(
            "8.8.8.8", "192.169.1.1", "172.32.0.1", "172.15.0.1", "10.0.0.256", "10.0.0.-1",
            "127.0.0.1", "0.0.0.0", "10.0.0.01", "10.0.+1.2", "10.0..1", "10.0.0", "10.0.0.1:3001",
            "10.0.0.1/", "10.0.0.1@site", "10.0.0.1.", "10.0.0.1\n", "tv.local", "",
        ).forEach { assertFalse(it, isLocalAddress(it)) }
    }

    @Test fun deviceMatchingHandlesAliasesAndPunctuation() {
        mapOf(
            "PS5" to Device.PLAYSTATION, "PS-4 Pro" to Device.PLAYSTATION,
            "My PlayStation 5" to Device.PLAYSTATION, "xBoX Series X" to Device.XBOX,
            "Series S" to Device.XBOX, "XBOX360" to Device.XBOX, "Switch 2" to Device.SWITCH,
            "Nintendo" to Device.SWITCH, "BluRayPlayer" to Device.BLU_RAY,
            "Blu-ray / DVD" to Device.BLU_RAY, "BD Player" to Device.BLU_RAY,
            "DVDPlayer" to Device.DVD, "FireTVStick" to Device.FIRE_TV,
            "Fire TV Cube" to Device.FIRE_TV, "Firestick" to Device.FIRE_TV,
            "APPLE TV 4K" to Device.APPLE_TV, "Chromecast" to Device.CAST,
            "Gaming PC" to Device.PC, "Laptop" to Device.LAPTOP, "AV Receiver" to Device.AUDIO,
            "Soundbar" to Device.AUDIO, "Set-Top_Box" to Device.CABLE, "STB" to Device.CABLE,
        ).forEach { (name, device) -> assertEquals(name, device, Device.recognize(name)) }
        for (name in listOf("BackupCtrl", "PS52", "FlipSwitch", "HDMI 3", "Apps", "TV")) {
            assertNull(name, Device.recognize(name))
        }
    }

    @Test fun customIconTakesPriorityAndUnknownInputsKeepPortIdentity() {
        val hdmi = Input("HDMI_2", "", null, null)
        assertEquals("HDMI 2", hdmi.title(null, null))
        assertEquals(Device.HDMI, hdmi.icon(null, null))
        assertEquals("Fire TV", hdmi.title(hdmi.id, null))
        assertEquals(Device.FIRE_TV, hdmi.icon(hdmi.id, Customization("Living room")))
        assertEquals(Device.XBOX, hdmi.icon(null, Customization("Xbox")))
        assertEquals(Device.PC, hdmi.icon(null, Customization("Xbox", Device.PC)))
        assertEquals(Device.AV, Input("AV1", "Player", null, false).icon(null, null))
        assertEquals(Device.INPUT, Input("RGB", "Player", null, true).icon(null, null))
    }

    @Test fun foregroundUsesExactAppIdWithLegacyPortFallback() {
        val one = Input("HDMI_1", "Stick", "lg.custom", true)
        val two = Input("HDMI_2", "Stick", null, true)
        val ports = listOf(one, two)
        assertEquals(one, ports.foreground("lg.custom"))
        assertEquals(two, ports.foreground("com.webos.app.hdmi2"))
        assertNull(ports.foreground("com.webos.app.hdmi12"))
        assertNull(ports.foreground(null))
        assertNull(ports.foreground("netflix"))
        assertNull(listOf(one, two.copy(appId = "lg.custom")).foreground("lg.custom"))
    }
}
