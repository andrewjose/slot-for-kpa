package fyi.slot.konkr

import fyi.slot.konkr.LabelPassGate.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabelPassGateTest {
    private fun pass(gate: LabelPassGate, endMs: Long, due: Long? = null, noNetwork: Boolean = false) {
        gate.began()
        gate.ended(endMs, due, noNetwork)
    }

    @Test fun aHundredCallbacksWithNothingDueStartNoPass() {
        val gate = LabelPassGate()
        pass(gate, 0)
        for (i in 1..100) assertFalse(gate.shouldStart(Reason.NETWORK_SEEN, i * 600L))
        assertNull(gate.refusedWaitMs(60_000))
        assertNull(gate.takeRefused())
    }

    @Test fun aCallbackStartsOneAfterADeferredPassOrWhenTheNextTryIsDue() {
        val deferred = LabelPassGate()
        pass(deferred, 0, noNetwork = true)
        assertTrue(deferred.shouldStart(Reason.NETWORK_SEEN, 100))
        val waiting = LabelPassGate()
        pass(waiting, 0, due = 60_000)
        assertFalse(waiting.shouldStart(Reason.NETWORK_SEEN, 59_999))
        assertTrue(waiting.shouldStart(Reason.NETWORK_SEEN, 60_000))
    }

    @Test fun theReasonsWithSomethingToDoAlwaysStart() {
        val gate = LabelPassGate()
        for (reason in listOf(Reason.LIBRARY, Reason.GAME_ENDED, Reason.TIMER, Reason.RESCRAPE, Reason.REDO,
            Reason.NETWORK_BACK)) {
            assertTrue(gate.shouldStart(reason, 0))
            gate.began()
            assertTrue(gate.shouldStart(reason, 1))
            gate.ended(2, null)
        }
    }

    @Test fun spacedStartsAreThreeSecondsApartAndARefusedOneRunsOnceLater() {
        val gate = LabelPassGate()
        assertTrue(gate.shouldStart(Reason.FOREGROUND, 0))
        pass(gate, 500)
        assertFalse(gate.shouldStart(Reason.FOREGROUND, 1_000))
        assertEquals(2_000L, gate.refusedWaitMs(1_000))
        assertEquals(Reason.FOREGROUND, gate.takeRefused())
        assertNull(gate.takeRefused())
        assertTrue(gate.shouldStart(Reason.FOREGROUND, 3_000))
    }

    @Test fun aPassCoversWhatWasRefusedBeforeIt() {
        val gate = LabelPassGate()
        assertTrue(gate.shouldStart(Reason.FOREGROUND, 0))
        assertFalse(gate.shouldStart(Reason.FOREGROUND, 10))
        gate.began()
        assertNull(gate.takeRefused())
    }

    @Test fun aCallbackDuringAPassThatFoundNoNetworkIsAskedAgain() {
        val gate = LabelPassGate()
        gate.began()
        assertFalse(gate.shouldStart(Reason.NETWORK_SEEN, 10))
        assertNull(gate.refusedWaitMs(10))
        gate.ended(20, null, noNetwork = true)
        assertEquals(0L, gate.refusedWaitMs(20))
        assertTrue(gate.shouldStart(gate.takeRefused()!!, 20))
    }

    @Test fun aLossIsReportedOnce() {
        val gate = LabelPassGate()
        assertEquals(Reason.NETWORK_SEEN, gate.networkReason())
        gate.networkLost()
        assertEquals(Reason.NETWORK_BACK, gate.networkReason())
        assertEquals(Reason.NETWORK_SEEN, gate.networkReason())
    }

    @Test fun aPassThatFoundNoNetworkLetsOneCallbackStartAnother() {
        val gate = LabelPassGate()
        gate.began()
        gate.ended(0, 10_000, offline = true)
        assertTrue(gate.shouldStart(Reason.NETWORK_SEEN, 4_000))
        gate.began()
        gate.ended(5_000, 35_000, offline = true)
        // Once per streak: callbacks in bursts don't become a loop.
        assertFalse(gate.shouldStart(Reason.NETWORK_SEEN, 9_000))
        assertNull(gate.takeRefused())
        gate.began()
        gate.ended(36_000, null)
        gate.began()
        gate.ended(40_000, 100_000, offline = true)
        assertTrue(gate.shouldStart(Reason.NETWORK_SEEN, 44_000))
    }
}
