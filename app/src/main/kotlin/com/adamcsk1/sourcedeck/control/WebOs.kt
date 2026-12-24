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
    data class Foreground(val appId: String?, val receivedAt: Long? = null) : Reply
    data class ForegroundCheck(val request: String, val report: Foreground) : Reply
    data class Switched(val request: String) : Reply
    data class ScreenChanged(val request: String) : Reply
    data class Rejected(
        val request: String,
        val missingService: Boolean = false,
        val receivedAt: Long? = null,
        val switchPermissionDenied: Boolean = false,
        val checkPermissionDenied: Boolean = false,
    ) : Reply
}

object WebOs {
    const val REGISTER = "pair"
    const val INPUTS = "inputs"
    const val FOREGROUND = "foreground"
    internal const val MAX_MESSAGE_BYTES = 64 * 1024
    private const val MAX_CONTAINERS = 192
    internal const val MAX_DEVICES = 64
    private const val MAX_APP_ID = 256
    private const val MAX_KEY = 512

    fun register(key: String?): String {
        // Some webOS versions require LAUNCH for tv/switchInput, even for HDMI ports.
        val permissions = JSONArray(
            listOf(
                "READ_INPUT_DEVICE_LIST", "CONTROL_INPUT_TV", "LAUNCH",
                "READ_APP_STATUS", "READ_RUNNING_APPS", "CONTROL_TV_SCREEN",
            ),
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

    fun foreground(id: String = FOREGROUND) =
        request(id, "com.webos.applicationManager/getForegroundAppInfo", subscribe = id == FOREGROUND)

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

    fun parse(text: String, receivedAt: Long? = null): Reply? {
        if (text.length > MAX_MESSAGE_BYTES || text.utf8Size() > MAX_MESSAGE_BYTES) {
            throw ProtocolException("TV response exceeds protocol limits")
        }
        if (!checkContainers(text)) return null
        val message = try {
            JSONObject(text)
        } catch (_: JSONException) {
            return null
        }
        val id = (message.opt("id") as? String).orEmpty()
        if (id.length > 64) return null
        val type = message.opt("type") as? String ?: return null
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
        if (type != "response" && type != "error") return null
        // webOS 4.x can report this error even though the legacy panel command succeeded.
        if (id.startsWith("screen-legacy-") && payload?.opt("errorCode") == "POWER_ERROR_0005") {
            return Reply.ScreenChanged(id)
        }
        val result = payload?.opt("returnValue")
        if (type == "error" || result == false) {
            val error = message.optString("error")
            return Reply.Rejected(
                id, missingService = error.startsWith("404 "), receivedAt = receivedAt,
                switchPermissionDenied = id.startsWith("switch-") && error.startsWith("401 "),
                checkPermissionDenied = id.startsWith("$FOREGROUND-") && error.startsWith("401 "),
            )
        }
        if (payload == null) return null
        if (payload.has("returnValue") && result !is Boolean) {
            // An invalid command acknowledgement proves neither success nor failure.
            return if (id == INPUTS || id == FOREGROUND || id == REGISTER) Reply.Rejected(id) else null
        }
        return when (id) {
            REGISTER -> if (payload.opt("pairingType") == "PROMPT") Reply.Prompt else null
            INPUTS -> payload.optJSONArray("devices")?.takeIf { it.length() <= MAX_DEVICES }
                ?.let { Reply.Sources(decodeInputs(it)) }
                ?: Reply.Rejected(id)
            FOREGROUND -> Reply.Foreground(payload.appId(), receivedAt)
            else -> when {
                id.startsWith("$FOREGROUND-") -> Reply.ForegroundCheck(id, Reply.Foreground(payload.appId(), receivedAt))
                result != true -> null
                id.startsWith("switch-") -> Reply.Switched(id)
                id.startsWith("screen-") -> Reply.ScreenChanged(id)
                else -> null
            }
        }
    }

    // Android's recursive JSONObject accepts comments and single quotes. Reject those extensions
    // so the pre-parse limit and the parser agree about which brackets are string content.
    private fun checkContainers(text: String): Boolean {
        var containers = 0
        var quoted = false
        var escaped = false
        var previous = ':'
        for (c in text) {
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') quoted = false
                continue
            }
            when (c) {
                ' ', '\t', '\r', '\n' -> continue
                '/', '#', '\'' -> return false
                '"' -> {
                    if (previous !in "{[:,") return false
                    quoted = true
                }
                '[', '{' -> if (++containers > MAX_CONTAINERS) throw ProtocolException("TV response exceeds protocol limits")
            }
            previous = c
        }
        return !quoted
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
