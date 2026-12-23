package de.finn.phonecast

import org.junit.Assert.*
import org.junit.Test

class AutoAllowTest {
    @Test fun onlyAFreshRequestSkipsTheQuestion() {
        assertFalse(freshRequest(1_000, 0))        // nobody asked
        assertTrue(freshRequest(1_000, 900))
        assertFalse(freshRequest(10_000, 900))     // too long ago
        assertFalse(freshRequest(900, 1_000))
    }
}
