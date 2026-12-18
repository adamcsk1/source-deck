package com.adamcsk1.sourcedeck.control

import okio.utf8Size
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.ProtocolException

sealed interface Reply {
    // Supplied by the TLS handshake only, never by a webOS message.
    data class Certificate(val fingerprint: String) : Reply
    data object Prompt : Reply
    data class Registered(val key: String?) : Reply
    data class Sources(val inputs: List<Input>) : Reply
    data class Foreground(val appId: String?) : Reply
    data class Switched(val request: String) : Reply
    data class ScreenChanged(val request: String) : Reply
    data class Rejected(val request: String, val missingService: Boolean = false) : Reply
}

object WebOs {
    const val REGISTER = "pair"
    const val INPUTS = "inputs"
    const val FOREGROUND = "foreground"
    internal const val MAX_MESSAGE_BYTES = 64 * 1024
    private const val MAX_DEVICES = 64
    private const val MAX_APP_ID = 256
    private const val MAX_KEY = 512

    fun register(key: String?): String {
        val permissions = JSONArray(
            listOf("READ_INPUT_DEVICE_LIST", "CONTROL_INPUT_TV", "READ_APP_STATUS", "READ_RUNNING_APPS", "CONTROL_TV_SCREEN"),
        )
        val manifest = JSONObject().put("manifestVersion", 1)
            .put("appVersion", "1.0")
            .put("permissions", permissions)
        val payload = JSONObject().put("pairingType", "PROMPT")
            .put("forcePairing", false)
            .put("manifest", manifest)
            .put("client-key", key)
        return JSONObject().put("id", REGISTER).put("type", "register").put("payload", payload).toString()
    }

    fun inputs() = request(INPUTS, "tv/getExternalInputList")

    fun foreground() = request(FOREGROUND, "com.webos.applicationManager/getForegroundAppInfo", true)

    fun switch(request: String, inputId: String) =
        request(request, "tv/switchInput", payload = JSONObject().put("inputId", inputId))

    fun screen(id: String, on: Boolean, legacy: Boolean): String {
        val service = if (legacy) "com.webos.service.tv.power" else "com.webos.service.tvpower/power"
        val method = if (on) "turnOnScreen" else "turnOffScreen"
        return request(id, "$service/$method", payload = JSONObject().put("standbyMode", "active"))
    }

    private fun request(
        id: String,
        path: String,
        subscribe: Boolean = false,
        payload: JSONObject = JSONObject(),
    ): String = JSONObject()
        .put("type", if (subscribe) "subscribe" else "request")
        .put("id", id).put("uri", "ssap://$path").put("payload", payload).toString()

    fun parse(text: String): Reply? {
        // Android's recursive JSON parser has no depth limit. Bound containers before parsing.
        if (text.length > MAX_MESSAGE_BYTES || text.utf8Size() > MAX_MESSAGE_BYTES ||
            text.count { it == '[' || it == '{' } > 192
        ) throw ProtocolException("TV response exceeds protocol limits")
        val message = try {
            JSONObject(text)
        } catch (_: JSONException) {
            return null
        }
        val id = (message.opt("id") as? String).orEmpty()
        if (id.length > 64) return null
        val type = message.optString("type")
        val payload = message.optJSONObject("payload")
        if (type == "registered") {
            // Some webOS versions omit the ID. Never accept a conflicting ID or infer success from a stored key.
            if (message.has("id") && id != REGISTER) return null
            if (payload == null) return Reply.Rejected(REGISTER)
            val success = payload.opt("returnValue") == true
            if (payload.has("returnValue") && !success) return Reply.Rejected(REGISTER)
            val key = payload.text("client-key")
            if (key == null && (payload.has("client-key") || !success)) return Reply.Rejected(REGISTER)
            if (key != null && key.length > MAX_KEY) return Reply.Rejected(REGISTER)
            return Reply.Registered(key)
        }
        // webOS 4.x can report this error even though the legacy panel command succeeded.
        if (id.startsWith("screen-legacy-") && payload?.optString("errorCode") == "POWER_ERROR_0005") {
            return Reply.ScreenChanged(id)
        }
        if (type == "error" || payload?.optBoolean("returnValue", true) == false) {
            return Reply.Rejected(id, missingService = message.optString("error").startsWith("404 "))
        }
        if (type != "response" || payload == null) return null
        return when (id) {
            REGISTER -> Reply.Prompt
            INPUTS -> payload.optJSONArray("devices")?.takeIf { it.length() <= MAX_DEVICES }
                ?.let { Reply.Sources(decodeInputs(it)) }
                ?: Reply.Rejected(id)
            FOREGROUND -> Reply.Foreground(payload.appId())
            else -> when {
                !payload.optBoolean("returnValue") -> null
                id.startsWith("switch-") -> Reply.Switched(id)
                id.startsWith("screen-") -> Reply.ScreenChanged(id)
                else -> null
            }
        }
    }

    private val portId = Regex("""[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}""")

    private fun decodeInputs(devices: JSONArray): List<Input> = buildList {
        for (index in 0 until devices.length()) {
            val item = devices.optJSONObject(index) ?: continue
            val id = item.text("id")?.takeIf(portId::matches) ?: continue
            if (id.startsWith("HDMI", ignoreCase = true) && !isHdmiId(id)) continue
            if (item.optBoolean("isApp") || item.text("type").equals("app", true)) continue
            val label = item.text("label").orEmpty()
            val generic = label.isEmpty() || label.replace(" ", "").equals(id.replace("_", ""), true)
            val name = if (generic) item.text("extendedName") ?: label else label
            val connected = item.opt("connected") as? Boolean
            add(Input(id, name.take(80), item.appId(), connected))
        }
    }.distinctBy { it.id }

    private fun JSONObject.text(key: String) = (opt(key) as? String)?.trim()?.ifEmpty { null }
    private fun JSONObject.appId() = text("appId")?.takeIf { it.length <= MAX_APP_ID }
}
