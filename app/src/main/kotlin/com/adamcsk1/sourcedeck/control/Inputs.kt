package com.adamcsk1.sourcedeck.control

fun isLocalAddress(address: String): Boolean {
    val parts = address.split('.')
    if (parts.size != 4) return false
    val octets = parts.map {
        val number = it.toIntOrNull() ?: return false
        if (number !in 0..255 || it != number.toString()) return false
        number
    }
    return when (octets[0]) {
        10 -> true
        172 -> octets[1] in 16..31
        192 -> octets[1] == 168
        else -> false
    }
}

enum class Device(val title: String) {
    PLAYSTATION("PlayStation"), XBOX("Xbox"), SWITCH("Nintendo Switch"),
    BLU_RAY("Blu-ray"), DVD("DVD"), FIRE_TV("Fire TV"), APPLE_TV("Apple TV"),
    CAST("Chromecast"), PC("Desktop"), LAPTOP("Laptop"), AUDIO("Audio receiver"),
    CABLE("Set-top box"), HDMI("HDMI"), AV("AV"), INPUT("Input");

    companion object {
        private val patterns = listOf(
            PLAYSTATION to """play\s*station\s*[1-6]?|ps\s*[1-6](?:\s*pro)?""",
            XBOX to """x\s*box(?:\s*(?:one|360|series\s*[xs]))?|series\s*[xs]""",
            SWITCH to """nintendo|switch(?:\s*2)?""",
            BLU_RAY to """blu\s*ray(?:\s*player)?|bd\s*player""",
            DVD to """dvd(?:\s*player)?""",
            FIRE_TV to """fire\s*(?:tv\s*)?(?:stick|cube)|fire\s*tv""",
            APPLE_TV to """apple\s*tv""",
            CAST to """chrome\s*cast|google\s*tv""",
            LAPTOP to """laptop|notebook|macbook""",
            PC to """pc|computer|desktop|mac\s*mini""",
            AUDIO to """sound\s*bar|avr|receiver|amplifier""",
            CABLE to """cable|satellite|stb|set\s*top\s*box""",
        ).map { (device, pattern) -> device to Regex("""\b(?:$pattern)\b""") }

        fun recognize(name: String): Device? {
            val words = name.lowercase().replace(Regex("""[^\p{L}\d]+"""), " ").trim()
            return patterns.firstOrNull { it.second.containsMatchIn(words) }?.first
        }
    }
}

data class Customization(val name: String = "", val icon: Device? = null)

private val hdmiId = Regex("""HDMI_?[1-9][0-9]?""", RegexOption.IGNORE_CASE)
internal fun isHdmiId(id: String) = hdmiId.matches(id)

data class Input(
    val id: String,
    val label: String,
    val appId: String?,
    val connected: Boolean?,
) {
    val port = id.replace('_', ' ').replace(Regex("""(?<=[a-zA-Z])(?=\d)"""), " ").uppercase()
    val hdmi = isHdmiId(id)

    fun title(home: String?, custom: Customization?): String =
        custom?.name?.ifBlank { null } ?: when {
            id == home -> Device.FIRE_TV.title
            label.isNotBlank() -> label
            else -> port
        }

    fun icon(home: String?, custom: Customization?): Device =
        custom?.icon ?: Device.recognize(title(home, custom)) ?: when {
            id == home -> Device.FIRE_TV
            hdmi -> Device.HDMI
            port.startsWith("AV") || port.startsWith("COMP") -> Device.AV
            else -> Device.INPUT
        }
}

fun List<Input>.foreground(appId: String?): Input? {
    if (appId.isNullOrBlank()) return null
    val matches = filter { it.appId == appId }
    if (matches.isNotEmpty()) return matches.singleOrNull()
    return singleOrNull { "com.webos.app.${it.id.replace("_", "")}".equals(appId, ignoreCase = true) }
}
