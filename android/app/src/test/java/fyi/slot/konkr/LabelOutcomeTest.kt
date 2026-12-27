package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class LabelOutcomeTest {
    @Test fun anInterruptedDownloadIsNeverAMiss() {
        for (outcome in listOf("NOT_FOUND", "INVALID_ARTWORK", "NETWORK_ERROR", "DAT_UNAVAILABLE", "ERROR")) {
            assertEquals("INTERRUPTED", LabelOutcome.settle(outcome, null, stopped = true))
        }
        assertEquals("SAVED", LabelOutcome.settle("SAVED", null, stopped = true))
        assertEquals("EXISTS", LabelOutcome.settle("EXISTS", null, stopped = true))
        assertEquals("NOT_FOUND", LabelOutcome.settle("NOT_FOUND", null, stopped = false))
    }

    @Test fun aServerFailureIsKeptAsOneEvenWhenCutShort() {
        val busy = LabelNet.Trouble(busy = true)
        assertEquals("NETWORK_ERROR", LabelOutcome.settle("NOT_FOUND", busy, stopped = false))
        assertEquals("NETWORK_ERROR", LabelOutcome.settle("NOT_FOUND", busy, stopped = true))
        assertEquals("NETWORK_ERROR", LabelOutcome.settle("NETWORK_ERROR", busy, stopped = true))
    }

    @Test fun theLatchStaysStoppedWhenTheScreenComesBack() {
        var onScreen = true
        val latch = StopLatch { onScreen }
        assertTrue(latch())
        assertFalse(latch.stopped)
        onScreen = false
        assertFalse(latch())
        onScreen = true
        assertFalse(latch())
        assertTrue(latch.stopped)
    }

    @Test fun aFailedFirstSourceStillAsksTheSecond() {
        val saved = LabelOutcome.withFallback({ true }, { error("HTTP 503") }, { "box" })
        assertEquals("box", saved.value)
        val nothing = LabelOutcome.withFallback<String>({ true }, { error("HTTP 503") }, { null })
        assertNull(nothing.value)
        assertTrue("asked again, not a miss", nothing.primaryFailed)
        val miss = LabelOutcome.withFallback<String>({ true }, { null }, { null })
        assertFalse(miss.primaryFailed)
        assertEquals("first", LabelOutcome.withFallback({ true }, { "first" }, { error("not asked") }).value)
        assertNull(LabelOutcome.withFallback({ false }, { null }, { "not asked" }).value)
    }

    @Test fun noNetworkIsToldFromAServerThatFailed() {
        assertTrue(LabelNet.isOffline(UnknownHostException("art.example")))
        assertTrue(LabelNet.isOffline(IOException("x", SocketException("connect failed: ENETUNREACH"))))
        assertFalse(LabelNet.isOffline(SocketTimeoutException("timeout")))
        assertFalse(LabelNet.isOffline(IOException("HTTP 503")))
    }

    @Test fun offlineFailuresAreCounted() {
        LabelNet.take()
        val before = LabelNet.offlineCount()
        try { LabelNet.noting { throw UnknownHostException("art.example") } } catch (_: IOException) {}
        assertTrue(LabelNet.offlineCount() > before)
        assertEquals(true, LabelNet.take()?.offline)
        // A server that answered outweighs a request that never left.
        LabelNet.failed(offline = true)
        LabelNet.failed(busy = true)
        val both = LabelNet.take()!!
        assertFalse(both.offline)
        assertTrue(both.busy)
    }

    @Test fun aBusyServerIsAskedAfter10And30SecondsFirst() {
        assertEquals(listOf(10L, 30L, 60L, 300L, 900L, 1800L, 1800L),
            (1..7).map { LabelNet.delayMs(it, busy = true) / 1000 })
        assertEquals(120_000L, LabelNet.delayMs(1, 120_000L, busy = true))
        val retry = AutoLabelRetryPolicy()
        retry.outage("cart", 0L, LabelNet.Trouble(busy = true))
        assertEquals(10_000L, retry.waitMs("cart", 0L))
        retry.outage("cart", 10_000L, LabelNet.Trouble(busy = true))
        assertEquals(30_000L, retry.waitMs("cart", 10_000L))
    }

    @Test fun noNetworkNeverGrowsTheServersWait() {
        val retry = AutoLabelRetryPolicy()
        val offline = LabelNet.Trouble(offline = true)
        repeat(20) { retry.outage("cart", 0L, offline) }
        assertEquals(60_000L, retry.waitMs("cart", 0L))
        retry.offlineBack(1L)
        assertTrue(retry.ready("cart", 1L))
        // The server's first failure still gets its first wait.
        retry.outage("cart", 1L, LabelNet.Trouble(busy = true))
        assertEquals(10_000L, retry.waitMs("cart", 1L))
        // Coming back to the front does not cut a server's wait short.
        retry.offlineBack(2L)
        assertFalse(retry.ready("cart", 2L))
    }
}
