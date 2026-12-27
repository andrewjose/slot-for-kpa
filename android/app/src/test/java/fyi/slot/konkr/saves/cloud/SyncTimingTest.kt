package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.concurrent.thread

class SyncTimingTest {
    private fun timer(): PassTimer = PassTimer { 0L }.apply {
        add(PassTimer.Kind.LIST, 880, 15)
        add(PassTimer.Kind.SURVEY, 310, 12)
        add(PassTimer.Kind.STAT, 41, 3)
        add(PassTimer.Kind.SAVE, 65, 2)
        add(PassTimer.Kind.SLOTS, 190, 4)
        add(PassTimer.Kind.ROM, 22, 4)
        add(PassTimer.Kind.DAV, 610, 9)
        add(PassTimer.Kind.READ, 3300, 61)
    }

    @Test fun theStatesLine() = assertEquals(
        "STATES_PASS full=1 games=87 ms=1840 list_ms=910 eject_ms=420 manual_ms=380 list=15/880 survey=12/310 stat=3/41 " +
            "save=2/65 slots=4/190 hash=0/0 rom=4/22 dav=9/610 quick_eject=84 quick_manual=83 done=1 left=0",
        SyncTiming.states(true, 87, 1840, 910, 420, 380, 84, 83, true, 0, timer()),
    )

    @Test fun theSavesLine() = assertEquals(
        "SAVES_PASS full=0 games=87 cores=9 ms=4300 list=15/880 read=61/3300 dav=9/610 done=0 left=7",
        SyncTiming.saves(false, 87, 9, 4300, false, 7, timer()),
    )

    @Test fun theRunLine() = assertEquals(
        "SYNC_RUN full=1 ms=9100 library_ms=120 before_ms=90 saves_ms=4300 saves_tries=2 wait_ms=3010 states_ms=1840",
        SyncTiming.run(true, 9100, 120, 90, 4300, 2, 3010, 1840),
    )

    @Test fun countsAndSumsPerKindAlsoWhenTheBlockThrows() {
        var now = 0L
        val t = PassTimer { now }
        val mark = t.mark()
        assertEquals("x", t.time(PassTimer.Kind.STAT) { now += 3_000_000; "x" })
        runCatching { t.time(PassTimer.Kind.STAT) { now += 4_000_000; throw IllegalStateException() } }
        t.time(PassTimer.Kind.SAVE) { now += 1_000_000 }
        assertEquals(2, t.count(PassTimer.Kind.STAT))
        assertEquals(7L, t.ms(PassTimer.Kind.STAT))
        assertEquals(1, t.count(PassTimer.Kind.SAVE))
        assertEquals(0, t.count(PassTimer.Kind.READ))
        assertEquals(8L, t.since(mark))
    }

    @Test fun twoThreadsAdd() {
        val t = PassTimer()
        val both = (1..2).map { thread { repeat(10_000) { t.add(PassTimer.Kind.DAV, 2) } } }
        both.forEach { it.join() }
        assertEquals(20_000, t.count(PassTimer.Kind.DAV))
        assertEquals(40_000L, t.ms(PassTimer.Kind.DAV))
    }
}
