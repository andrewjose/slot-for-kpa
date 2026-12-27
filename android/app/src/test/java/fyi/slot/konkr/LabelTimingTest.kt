package fyi.slot.konkr

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

class LabelTimingTest {
    private var now = 0L
    private val real = LabelTiming.clock

    @Before fun fakeClock() {
        LabelTiming.clock = { now }
        LabelTiming.reset()
    }

    @After fun realClock() { LabelTiming.clock = real }

    @Test fun countsAndSumsPerKindInTheLine() {
        LabelTiming.time(LabelTiming.Kind.HASH) { now += 5 }
        LabelTiming.time(LabelTiming.Kind.HASH) { now += 7 }
        LabelTiming.time(LabelTiming.Kind.SOURCE) { now += 100 }
        runCatching { LabelTiming.time(LabelTiming.Kind.OWN) { now += 3; error("down") } }
        assertEquals("LABEL_STEP engine=cart due=4 saved=2 not_found=1 retry=1 ms=115 " +
            "hash=2/12 own=1/3 catalog=0/0 source=1/100 guess=0/0 fail=1",
            LabelTiming.step("cart", 4, 2, 1, 1, 115))
        LabelTiming.reset()
        assertEquals("LABEL_STEP engine=disc due=0 saved=0 not_found=0 retry=0 ms=0 " +
            "hash=0/0 own=0/0 catalog=0/0 source=0/0 guess=0/0 fail=0",
            LabelTiming.step("disc", 0, 0, 0, 0, 0))
    }

    @Test fun thePassAndCatalogLines() {
        assertEquals("LABEL_PASS reason=TIMER ms=10 adopt_ms=2 next_ms=-1", LabelTiming.pass("TIMER", 10, 2, -1))
        assertEquals("CATALOG GBA.dat code=503 ms=40 bytes=0 retry_after=60",
            LabelTiming.catalog("GBA.dat", 503, 40, 0, 60_000))
    }

    @Test fun aUrlPassedByMistakeIsNotWritten() {
        val url = "https://api.example.ts.net/x?devpassword=secret"
        for (line in listOf(LabelTiming.catalog(url, 200, 1, 1, 0), LabelTiming.pass(url, 1, 1, 1),
            LabelTiming.step(url, 1, 1, 0, 0, 1))) {
            assertFalse(line, line.contains("secret") || line.contains("http"))
        }
    }
}
