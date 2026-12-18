package com.adamcsk1.sourcedeck.control

fun editAddress(address: String, key: Char): String = when {
    key == '\b' -> address.dropLast(1)
    key == '.' && address.lastOrNull()?.isDigit() == true && address.count { it == '.' } < 3 -> "$address."
    key !in '0'..'9' -> address
    address.substringAfterLast('.').length < 3 -> address + key
    address.count { it == '.' } < 3 -> "$address.$key"
    else -> address
}

/** A new window (especially the blind return dialog) must see its own fresh OK press. */
class SelectGuard {
    private var armed = false

    fun consume(down: Boolean, repeated: Boolean): Boolean {
        if (down && repeated) return true
        val ignore = !down && !armed
        armed = down
        return ignore
    }
}
