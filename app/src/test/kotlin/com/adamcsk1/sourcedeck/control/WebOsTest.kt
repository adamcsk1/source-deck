package com.adamcsk1.sourcedeck.control

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.ProtocolException

class WebOsTest {
    @Test fun firstPairPromptsAndReconnectSuppliesSavedKey() {
        val first = JSONObject(WebOs.register(null))
        assertEquals("register", first.getString("type"))
        val payload = first.getJSONObject("payload")
        assertFalse(payload.has("client-key"))
        assertEquals("PROMPT", payload.getString("pairingType"))
        assertFalse(payload.getBoolean("forcePairing"))
        val reconnect = JSONObject(WebOs.register("saved")).getJSONObject("payload")
        assertEquals("saved", reconnect.getString("client-key"))
        for (registration in listOf(payload, reconnect)) {
            val array = registration.getJSONObject("manifest").getJSONArray("permissions")
            val permissions = List(array.length(), array::getString)
            assertTrue("tv/switchInput requires LAUNCH", permissions.contains("LAUNCH"))
            assertTrue(permissions.contains("CONTROL_INPUT_TV"))
            assertTrue(permissions.contains("READ_INPUT_DEVICE_LIST"))
            assertTrue(permissions.contains("CONTROL_TV_SCREEN"))
            assertFalse(permissions.contains("CONTROL_POWER"))
            assertFalse(permissions.contains("READ_INSTALLED_APPS"))
        }
    }

    @Test fun onlyExternalDevicesRequestedAndSwitchUsesPortId() {
        assertEquals("ssap://tv/getExternalInputList", JSONObject(WebOs.inputs()).getString("uri"))
        assertEquals("subscribe", JSONObject(WebOs.foreground()).getString("type"))
        val change = JSONObject(WebOs.switch("switch-8", "HDMI_3"))
        assertEquals("ssap://tv/switchInput", change.getString("uri"))
        assertEquals("switch-8", change.getString("id"))
        assertEquals("HDMI_3", change.getJSONObject("payload").getString("inputId"))
    }

    @Test fun foregroundCheckIsReadOnlyAndDistinctFromTheSubscription() {
        val id = "foreground-7"
        val check = JSONObject(WebOs.foreground(id))
        assertEquals("request", check.getString("type"))
        assertEquals(id, check.getString("id"))
        assertEquals(JSONObject(WebOs.foreground()).getString("uri"), check.getString("uri"))
        assertEquals(0, check.getJSONObject("payload").length())
        val packet = """{"type":"response","id":"$id","payload":{"appId":"console","receivedAt":999}}"""
        assertEquals(Reply.ForegroundCheck(id, Reply.Foreground("console", 123)), WebOs.parse(packet, 123))
        assertEquals(Reply.Rejected(id), response(id, """{"returnValue":false,"appId":"console"}"""))
        assertEquals(
            Reply.Rejected(id, receivedAt = 123, checkPermissionDenied = true),
            WebOs.parse("""{"type":"error","id":"$id","error":"401 insufficient permissions"}""", 123),
        )
        assertNull(response(id, """{"returnValue":"true","appId":"console"}"""))
    }

    @Test fun panelCommandsKeepTvActiveAndNeverChangeTheSource() {
        for (legacy in listOf(false, true)) {
            val base = if (legacy) "ssap://com.webos.service.tv.power" else "ssap://com.webos.service.tvpower/power"
            for (on in listOf(false, true)) {
                val command = JSONObject(WebOs.screen("screen-1", on, legacy))
                assertEquals("$base/${if (on) "turnOnScreen" else "turnOffScreen"}", command.getString("uri"))
                assertEquals("active", command.getJSONObject("payload").getString("standbyMode"))
                assertFalse(command.getJSONObject("payload").has("inputId"))
            }
        }
    }

    @Test fun panelRepliesDistinguishUnsupportedEndpointFromRefusedCommand() {
        assertEquals(Reply.ScreenChanged("screen-1"), response("screen-1", """{"returnValue":true}"""))
        assertEquals(
            Reply.Rejected("screen-2", missingService = true),
            WebOs.parse("""{"type":"error","id":"screen-2","error":"404 no such service or method"}"""),
        )
        val error = """{"returnValue":false,"errorCode":"POWER_ERROR_0005"}"""
        assertEquals(Reply.Rejected("screen-1"), response("screen-1", error))
        assertEquals(Reply.ScreenChanged("screen-legacy-3"), response("screen-legacy-3", error))
        assertEquals(Reply.Rejected("screen-4"), WebOs.parse("""{"id":"screen-4","type":"error","error":"401 insufficient permissions"}"""))
    }

    @Test fun decodeExternalListPreservesNamesConnectivityAndOrder() {
        val packet = """
            {"id":"inputs","type":"response","payload":{"returnValue":true,"devices":[
              {"id":"HDMI_1","appId":"lg.one","label":" PS5 ","extendedName":"Console","connected":true},
              {"id":"HDMI_2","label":"HDMI 2","extendedName":"Xbox","connected":false},
              {"id":"AV_1","label":null}, {"id":"HDMI_1","label":"Duplicate"}, {"id":"HDMI_SETTINGS"},
              {"id":"com.netflix.app"}, {"id":"netflix","type":"app"}, {"id":"store","isApp":true},
              {"id":" "}, {"id":null}, null, 2, {"label":"Missing"}
            ]}}
        """
        assertEquals(
            Reply.Sources(listOf(
                Input("HDMI_1", "PS5", "lg.one", true),
                Input("HDMI_2", "Xbox", null, false),
                Input("AV_1", "", null, null),
            )),
            WebOs.parse(packet),
        )
        assertEquals(Reply.Sources(emptyList()), response("inputs", """{"devices":[]}"""))
        assertEquals(Reply.Rejected("inputs"), response("inputs", "{}"))
    }

    @Test fun onlyExplicitPairingPromptsRequireRemoteApproval() {
        assertNull(response("pair", """{"returnValue":true}"""))
        assertNull(response("pair", "{}"))
        assertEquals(Reply.Prompt, response("pair", """{"pairingType":"PROMPT"}"""))
        assertEquals(Reply.Prompt, response("pair", """{"returnValue":true,"pairingType":"PROMPT"}"""))
        assertEquals(Reply.Rejected("pair"), response("pair", """{"returnValue":false,"pairingType":"PROMPT"}"""))
    }

    @Test fun handlesPairingActivityAndCorrelatedSwitchResults() {
        assertEquals(Reply.Registered("abc"), WebOs.parse("""{"type":"registered","payload":{"client-key":"abc"}}"""))
        assertEquals(Reply.Foreground("lg.app"), response("foreground", """{"appId":"lg.app"}"""))
        assertEquals(Reply.Foreground(null), response("foreground", "{}"))
        assertEquals(Reply.Switched("switch-4"), response("switch-4", """{"returnValue":true}"""))
        assertEquals(Reply.Rejected("switch-2"), response("switch-2", """{"returnValue":false}"""))
        assertEquals(Reply.Rejected("pair"), WebOs.parse("""{"type":"error","id":"pair"}"""))
    }

    @Test fun malformedOrUnrelatedPacketsNeverCountAsSuccess() {
        assertNull(WebOs.parse("bad packet"))
        assertNull(WebOs.parse("""{"id":"switch-1","type":"response"}"""))
        assertNull(response("switch-1", "{}"))
        assertNull(response("other", """{"returnValue":true}"""))
    }

    @Test fun nonBooleanResultsCannotApproveDiscoveryOrCompleteCommands() {
        for (result in listOf("0", "1", "null", "\"true\"", "\"false\"", "{}", "[]")) {
            val payload = """{"returnValue":$result,"devices":[{"id":"HDMI_2"}],"appId":"tv.stick"}"""
            for (id in listOf("inputs", "foreground", "pair")) {
                assertEquals(Reply.Rejected(id), response(id, payload))
            }
            assertNull(response("screen-1", payload))
            assertNull(response("switch-2", payload))
        }
        assertNull(WebOs.parse("""{"type":"event","id":"screen-legacy-1","payload":{"errorCode":"POWER_ERROR_0005"}}"""))
        assertEquals(Reply.Sources(emptyList()), response("inputs", """{"devices":[]}"""))
        assertEquals(Reply.ScreenChanged("screen-1"), response("screen-1", """{"returnValue":true}"""))
    }

    @Test fun registrationRequiresCorrelatedSuccessEvenOnReconnect() {
        for (id in listOf("\"other\"", "\"\"", "null", "42")) {
            assertNull(WebOs.parse("""{"type":"registered","id":$id,"payload":{"client-key":"new"}}"""))
        }
        assertNull(WebOs.parse("""{"type":"registered","id":"unrelated"}"""))
        val denied = Reply.Rejected(WebOs.REGISTER)
        assertEquals(denied, WebOs.parse("""{"type":"registered","id":"pair"}"""))
        for (payload in listOf("null", "{}", """{"client-key":" "}""", """{"returnValue":"true"}""",
            """{"client-key":"abc","returnValue":false}""", """{"client-key":false,"returnValue":true}""")) {
            assertEquals(denied, WebOs.parse("""{"type":"registered","payload":$payload}"""))
        }
        assertEquals(Reply.Registered(null), WebOs.parse("""{"type":"registered","payload":{"returnValue":true}}"""))
        assertEquals(Reply.Registered("abc"), WebOs.parse("""{"type":"registered","id":"pair","payload":{"client-key":"abc"}}"""))
    }

    @Test fun oversizedMessagesAndDeepContainersFailBeforeJsonParsing() {
        assertThrows(ProtocolException::class.java) { WebOs.parse("x".repeat(65_537)) }
        assertThrows(ProtocolException::class.java) { WebOs.parse("é".repeat(32_769)) }
        assertThrows(ProtocolException::class.java) { WebOs.parse("[".repeat(1_000)) }
    }

    @Test fun bracketsInAll64DeviceNamesDoNotCountAgainstTheContainerLimit() {
        val label = """[A][B] "console" \ {input} / #1's \\"""
        val devices = (1..64).joinToString(",") { JSONObject().put("id", "HDMI_$it").put("label", label).toString() }
        val result = response("inputs", """{"devices":[$devices]}""") as Reply.Sources
        assertEquals(64, result.inputs.size)
        assertTrue(result.inputs.all { it.label == label })
    }

    @Test fun escapedQuotesCannotHideStructuralContainersOrBypassByteLimit() {
        fun packet(count: Int): String {
            val arrays = List(count) { "[]" }.joinToString(",")
            return """{"id":"foreground","type":"response","payload":{"appId":"a\"[b]\\","extra":[$arrays]}}"""
        }
        assertEquals(Reply.Foreground("a\"[b]\\"), WebOs.parse(packet(189).padEnd(65_536)))
        assertThrows(ProtocolException::class.java) { WebOs.parse(packet(190)) }
        assertThrows(ProtocolException::class.java) { WebOs.parse(packet(1).padEnd(65_537)) }
        assertNull(WebOs.parse("""{"type":"registered",/* comment */"payload":{"client-key":"x"}}"""))
        assertNull(WebOs.parse("""{'type':'registered','payload':{'client-key':'x'}}"""))
        assertNull(WebOs.parse("""{"id":"unterminated}"""))
    }

    @Test fun oversizedFieldsCannotBecomeCredentialsOrForegroundMatches() {
        val large = "x".repeat(513)
        val registration = """{"type":"registered","payload":{"client-key":"$large"}}"""
        assertEquals(Reply.Rejected(WebOs.REGISTER), WebOs.parse(registration))
        assertNull(response("switch-$large", """{"returnValue":true}"""))
        assertEquals(Reply.Foreground(null), response("foreground", """{"appId":"$large"}"""))
        val device = """{"id":"HDMI_1","appId":"$large"}"""
        val result = response("inputs", """{"devices":[$device]}""") as Reply.Sources
        assertNull(result.inputs.single().appId)
        val many = List(65) { device }.joinToString(",")
        assertEquals(Reply.Rejected(WebOs.INPUTS), response("inputs", """{"devices":[$many]}"""))
    }

    private fun response(id: String, payload: String) =
        WebOs.parse("""{"id":"$id","type":"response","payload":$payload}""")
}
