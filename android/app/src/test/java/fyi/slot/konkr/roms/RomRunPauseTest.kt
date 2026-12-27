package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Test

class RomRunPauseTest {
    private val a = RomQueueItem("q1", "get", "snes/a.sfc", null, 100, null, null, "/x")
    private val b = a.copy(id = "q2", path = "snes/b.sfc")
    private fun pause(before: List<RomQueueItem>, after: List<RomQueueItem>) = RomRunPause.afterRun(RomRunPause.mark(before), RomRunPause.mark(after))

    @Test fun aRunThatMovedNothingWaits() {
        assertEquals(1_000L, pause(listOf(a, b), listOf(a, b)))
        // an error text alone is not progress
        assertEquals(1_000L, pause(listOf(a), listOf(a.copy(error = "Network problem; trying again"))))
    }

    @Test fun anItemDoneOrAnOffsetMovedGoesOnAtOnce() {
        assertEquals(0L, pause(listOf(a, b), listOf(a.copy(state = RomQState.DONE), b)))
        assertEquals(0L, pause(listOf(a, b), listOf(a.copy(offset = 16), b)))
        assertEquals(0L, pause(listOf(a, b), listOf(b)))
    }
}
