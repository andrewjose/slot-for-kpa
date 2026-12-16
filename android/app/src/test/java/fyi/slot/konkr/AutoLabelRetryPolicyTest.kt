package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLabelRetryPolicyTest {
    @Test fun transientArtworkRetriesWithBackoffAndStopsAtFourAttempts() {
        val policy = AutoLabelRetryPolicy()
        val uri = "content://roms/game.gba"
        assertTrue(policy.ready(uri, 1000L))
        assertTrue(policy.transient(uri, 1000L))
        assertFalse(policy.ready(uri, 12_999L))
        assertTrue(policy.ready(uri, 13_000L))
        assertTrue(policy.transient(uri, 13_000L))
        assertFalse(policy.ready(uri, 52_999L))
        assertTrue(policy.ready(uri, 53_000L))
        assertTrue(policy.transient(uri, 53_000L))
        assertEquals(120_000L, policy.waitMs(uri, 53_000L))
        assertTrue(policy.ready(uri, 173_000L))
        assertFalse(policy.transient(uri, 173_000L))
        assertFalse(policy.pending(uri))
        assertFalse(policy.ready(uri, 999_999L))
    }

    @Test fun confirmedMissingAndSuccessfulLabelsAreNeverRetried() {
        val p = AutoLabelRetryPolicy()
        p.finished("officially-missing")
        p.finished("already-saved")
        assertFalse(p.pending("officially-missing"))
        assertFalse(p.ready("already-saved", 999_999L))
        assertEquals(Long.MAX_VALUE,
            p.nextDelayMs(listOf("officially-missing", "already-saved"), 1L))
    }

    @Test fun deferredArtDoesNotBlockFreshItemsAndDoesNotBurnMoreBudget() {
        val p = AutoLabelRetryPolicy()
        assertTrue(p.transient("network-timeout", 0L))
        assertEquals(0L, p.nextDelayMs(listOf("network-timeout", "new-game"), 0L))
        assertEquals(12_000L, p.nextDelayMs(listOf("network-timeout"), 0L))
        assertEquals(1, p.failedAttempts("network-timeout"))
        assertFalse(p.ready("network-timeout", 100L))
        assertEquals(1, p.failedAttempts("network-timeout"))
    }

    @Test fun successfulIndexRevalidatesWithoutCarryingOldFailures() {
        val p = AutoLabelRetryPolicy()
        assertTrue(p.transient("@official-art-index", 0L))
        assertFalse(p.ready("@official-art-index", 100L))
        p.reset("@official-art-index")
        assertTrue(p.ready("@official-art-index", 100L))
        assertEquals(0, p.failedAttempts("@official-art-index"))
    }

    @Test fun interruptionsDoNotConsumeRetries() {
        val p = AutoLabelRetryPolicy()
        // No transient() on interrupted I/O or foreground loss.
        assertTrue(p.ready("interrupted-game", 100_000L))
        assertEquals(0, p.failedAttempts("interrupted-game"))
    }

    private fun exhaust(p: AutoLabelRetryPolicy, key: String) {
        var now = 0L
        while (p.transient(key, now)) now += 1_000_000L
    }

    @Test fun anExhaustedCartGetsAFreshBudgetWhenAPassStartsLater() {
        val p = AutoLabelRetryPolicy()
        exhaust(p, "slow")
        assertFalse(p.pending("slow"))
        assertEquals(1, p.rearmExhausted(10_000L))
        assertTrue(p.pending("slow"))
        assertTrue(p.ready("slow", 10_000L))
        assertEquals(0, p.failedAttempts("slow"))
    }

    @Test fun confirmedMissingAndSavedCartsAreNeverRearmed() {
        val p = AutoLabelRetryPolicy()
        p.finished("not-found")
        exhaust(p, "slow")
        assertEquals(1, p.rearmExhausted(10_000L))
        assertFalse(p.pending("not-found"))
    }

    @Test fun rearmsAreSpacedAndCappedSoThereIsNoStorm() {
        val p = AutoLabelRetryPolicy()
        var now = 1_000L
        for (round in 1..AutoLabelRetryPolicy.MAX_REARMS) {
            exhaust(p, "slow")
            assertEquals(1, p.rearmExhausted(now))
            exhaust(p, "slow")
            // Too soon after the last one.
            assertEquals(0, p.rearmExhausted(now + AutoLabelRetryPolicy.MIN_REARM_GAP_MS - 1))
            now += AutoLabelRetryPolicy.MIN_REARM_GAP_MS
        }
        // The budget of re-arms is used up for this process.
        exhaust(p, "slow")
        assertEquals(0, p.rearmExhausted(now + 10 * AutoLabelRetryPolicy.MIN_REARM_GAP_MS))
        assertFalse(p.pending("slow"))
    }

    @Test fun redoAllLabelsAndOneGameRescrapeResetTheirState() {
        val p = AutoLabelRetryPolicy()
        exhaust(p, "slow")
        p.reset("slow")
        assertTrue(p.pending("slow"))
        exhaust(p, "a")
        p.forgetAll()
        assertEquals(0, p.rearmExhausted(1L))
        assertTrue(p.pending("a"))
    }
}
