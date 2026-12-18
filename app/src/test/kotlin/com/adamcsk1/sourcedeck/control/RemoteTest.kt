package com.adamcsk1.sourcedeck.control

import org.junit.Assert.*
import org.junit.Test

class RemoteTest {
    @Test fun keypadSupportsManualAndAutomaticSeparators() {
        assertEquals("192.168.1.40", "192168.1.42\b0".fold("", ::editAddress))
        assertEquals("10.0.0.1", "..10..0.0.1.".fold("", ::editAddress))
        assertEquals("192.168.111.123", "1921681111234".fold("", ::editAddress))
        assertEquals("", "\b\b-".fold("", ::editAddress))
    }

    @Test fun heldButtonCannotActuateNewlyOpenedModal() {
        val card = SelectGuard()
        assertFalse(card.consume(down = true, repeated = false))
        assertTrue(card.consume(down = true, repeated = true))
        assertFalse(card.consume(down = false, repeated = false))
        val modal = SelectGuard()
        assertTrue(modal.consume(down = true, repeated = true))
        assertTrue(modal.consume(down = false, repeated = false))
        assertFalse(modal.consume(down = true, repeated = false))
        assertFalse(modal.consume(down = false, repeated = false))
        assertTrue(modal.consume(down = false, repeated = false))
    }
}
