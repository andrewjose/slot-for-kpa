package fyi.slot.konkr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException

class LabelNetTest {
    private val minute = 60_000L

    @Test fun aServerFailureWaits1Then5Then15ThenEvery30Minutes() {
        assertEquals(listOf(1L, 5L, 15L, 30L, 30L), (1..5).map { LabelNet.delayMs(it) / minute })
        assertEquals(40 * minute, LabelNet.delayMs(1, 40 * minute))
        assertEquals(5 * minute, LabelNet.delayMs(2, 1_000L))
    }

    @Test fun whichAnswersAreWorthAnotherTry() {
        for (code in listOf(408, 425, 429, 500, 502, 503, 504)) assertTrue("$code", LabelNet.transientStatus(code))
        for (code in listOf(200, 301, 400, 401, 403, 404, 410)) assertFalse("$code", LabelNet.transientStatus(code))
    }

    @Test fun retryAfterIsSecondsOrADate() {
        assertEquals(120_000L, LabelNet.retryAfterMs("120", 0L))
        assertEquals(60_000L, LabelNet.retryAfterMs("Thu, 01 Jan 1970 00:01:00 GMT", 0L))
        assertEquals(0L, LabelNet.retryAfterMs("soon", 0L))
        assertEquals(0L, LabelNet.retryAfterMs(null, 0L))
    }

    @Test fun troubleIsReadOnceAndAStoredCopyTakesItBack() {
        LabelNet.take()
        val mark = LabelNet.peek()
        LabelNet.failed(5L)
        LabelNet.restore(mark)
        assertNull(LabelNet.take())
        LabelNet.failed(5L)
        LabelNet.failed()
        assertEquals(5L, LabelNet.take()?.retryAfterMs)
        assertNull(LabelNet.take())
    }

    @Test fun anOutageNeverRunsOutOfTriesAndTheNetworkComingBackEndsTheWait() {
        val retry = AutoLabelRetryPolicy()
        var now = 0L
        repeat(20) {
            retry.outage("cart", now)
            assertTrue(retry.pending("cart"))
            assertFalse(retry.ready("cart", now + minute - 1))
            now += retry.waitMs("cart", now)
            assertTrue(retry.ready("cart", now))
        }
        assertEquals(30 * minute, run { retry.outage("cart", now); retry.waitMs("cart", now) })
        retry.networkBack(now)
        assertTrue(retry.ready("cart", now))
        retry.outage("cart", now)
        assertEquals(minute, retry.waitMs("cart", now))
        // A cart that failed for its own reasons keeps its wait.
        retry.transient("rom", now)
        retry.networkBack(now)
        assertFalse(retry.ready("rom", now))
        // A real miss stays one.
        retry.finished("gone")
        retry.outage("gone", now)
        assertFalse(retry.pending("gone"))
    }

    @Test fun aPersonalBuildsOwnListIsReadAndAnythingElseIsNot() {
        val list = "clrmamepro (\n)\n".toByteArray()
        val assets = mapOf(
            "personal/dats/WS.dat" to list,
            "personal/dats/NGP.dat" to "<html>503</html>".toByteArray(),
        )
        val open = { path: String -> ByteArrayInputStream(assets[path] ?: throw FileNotFoundException(path)) }
        assertArrayEquals(list, ArtCatalogs.bundledDat(open, "WS"))
        assertNull(ArtCatalogs.bundledDat(open, "NGP"))
        assertNull(ArtCatalogs.bundledDat(open, "WSC"))
    }
}
