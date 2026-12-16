package de.finn.phonecast

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientTest {
    @Test fun cardSelectsOnlyTheNamedComputer() {
        assertTrue(matchesRecipient("mac", "Desk", "mac", "Desk"))
        assertFalse(matchesRecipient("mac", "Laptop", "mac", "Desk"))
        assertFalse(matchesRecipient("windows", "Desk", "mac", "Desk"))
    }

    @Test fun onlyAnUntargetedShareBroadcasts() {
        assertTrue(matchesRecipient("mac", "Desk", null, null))
        assertFalse(matchesRecipient("mac", "Desk", "mac", null))
        assertFalse(matchesRecipient("mac", "Desk", null, "Desk"))
    }
}
