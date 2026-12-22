package fyi.slot.konkr.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotifierOwnersTest {
    private val keep = NotifierOwners.Owner.KEEP_ALIVE
    private val rom = NotifierOwners.Owner.ROM

    @Test fun lastOwnerRemovesAnEarlierOneDetaches() {
        for ((first, last) in listOf(keep to rom, rom to keep)) {
            val owners = NotifierOwners()
            owners.add(keep)
            owners.add(rom)
            assertEquals(NotifierOwners.End.DETACH, owners.remove(first))
            assertFalse(owners.isEmpty())
            assertEquals(NotifierOwners.End.REMOVE, owners.remove(last))
            assertTrue(owners.isEmpty())
        }
    }

    @Test fun addingTwiceAndRemovingTwice() {
        val owners = NotifierOwners()
        assertEquals(NotifierOwners.End.NONE, owners.remove(rom))
        owners.add(rom)
        owners.add(rom)
        assertEquals(NotifierOwners.End.REMOVE, owners.remove(rom))
        assertEquals(NotifierOwners.End.NONE, owners.remove(rom))
    }

    @Test fun holdsAreCounted() {
        val holds = HoldCount()
        assertFalse(holds.held(0))
        holds.hold(0)
        holds.hold(5)
        holds.release()
        assertTrue(holds.held(10))
        holds.release()
        assertFalse(holds.held(10))
        holds.release()
        holds.hold(20)
        assertTrue(holds.held(20))
    }

    @Test fun holdsEndAfterTenMinutesAtTheLatest() {
        val holds = HoldCount()
        val limit = HoldCount.MAX_MS
        assertEquals(10L * 60 * 1000, limit)
        holds.hold(100)
        holds.hold(100 + limit - 1) // a later hold does not move the limit
        assertEquals(1L, holds.remaining(100 + limit - 1))
        assertFalse(holds.held(100 + limit))
        assertEquals(0L, holds.remaining(100 + limit))
        // A hold after the limit starts over; one release ends it.
        holds.hold(100 + limit + 1)
        assertEquals(limit, holds.remaining(100 + limit + 1))
        holds.release()
        assertFalse(holds.held(100 + limit + 2))
    }

    @Test fun oneUpdateASecond() {
        val throttle = NotifyThrottle()
        assertEquals(0L, throttle.delay(0))
        throttle.sent(0)
        assertEquals(1_000L, throttle.delay(0))
        assertEquals(1L, throttle.delay(999))
        assertEquals(0L, throttle.delay(1_000))
    }
}
