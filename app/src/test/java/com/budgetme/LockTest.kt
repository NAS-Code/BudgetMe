package com.budgetme

import org.junit.Assert.*
import org.junit.Test

class LockTest {
    @Test fun locksOnAFreshStartAndAfterAMinuteAway() {
        assertTrue(shouldLock(on = true, unlocked = false, leftAt = null, now = 5_000))
        assertFalse(shouldLock(on = true, unlocked = true, leftAt = null, now = 9_000_000))       // still open
        assertFalse(shouldLock(on = true, unlocked = true, leftAt = 1_000, now = 1_000 + 59_999)) // quick app switch
        assertTrue(shouldLock(on = true, unlocked = true, leftAt = 1_000, now = 1_000 + 60_000))
        assertFalse(shouldLock(on = false, unlocked = false, leftAt = 1_000, now = 9_000_000))    // off
    }
}
