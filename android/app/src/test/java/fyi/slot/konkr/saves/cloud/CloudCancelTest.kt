package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable

class CloudCancelTest {
    @Test fun timeoutFiresAfterTheCapOnlyAndNoneNeverFires() {
        var ns = 0L
        val capped = CancelToken(2_000) { ns }
        assertNull(capped.reason())
        ns = 1_999_000_000L
        assertNull(capped.reason())
        assertEquals(1_000_000L, capped.remainingNanos())
        ns = 2_000_000_000L
        assertEquals(CancelToken.Reason.TIMED_OUT, capped.reason())
        val none = CancelToken(0) { ns }
        ns = Long.MAX_VALUE / 2
        assertNull(none.reason())
        assertEquals(Long.MAX_VALUE, none.remainingNanos())
    }

    @Test fun cancelWinsAndClosesRegisteredSockets() {
        val token = CancelToken(0)
        var closed = 0
        val socket = Closeable { closed++ }
        assertTrue(token.register(socket))
        token.cancel()
        assertEquals(1, closed)
        assertEquals(CancelToken.Reason.CANCELLED, token.reason())
        // a request that starts after the stop is refused and its socket closed at once
        val late = Closeable { closed++ }
        assertFalse(token.register(late))
        assertEquals(2, closed)
        // an unregistered socket is left alone by a later cancel
        val t2 = CancelToken(0)
        val s2 = Closeable { closed++ }
        t2.register(s2); t2.unregister(s2); t2.cancel()
        assertEquals(2, closed)
    }

    @Test fun nestedRunsShareTheOuterToken() {
        val control = RunControl()
        control.run(5_000) { outer ->
            control.run(0) { inner -> assertTrue(outer === inner) }
        }
        assertFalse(control.running)
    }

    @Test fun scopeIsPerThread() {
        val control = RunControl()
        control.run(0) {
            var other: CancelToken.Reason? = CancelToken.Reason.CANCELLED
            val t = Thread { other = CancelScope.stopped() }
            control.cancelAll()
            t.start(); t.join()
            assertNull(other) // another thread is not part of this run
            assertEquals(CancelToken.Reason.CANCELLED, CancelScope.stopped())
        }
    }

    @Test fun timeoutChoicesCycleAndTextsRead() {
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 300_000L, 600_000L, 0L), SyncTimeouts.CHOICES)
        var v = 30_000L
        val seen = ArrayList<String>()
        repeat(6) { seen.add(SyncTimeouts.text(v)); v = SyncTimeouts.next(v) }
        assertEquals(listOf("30 s", "1 min", "2 min", "5 min", "10 min", "NONE"), seen)
        assertEquals(30_000L, v) // wrapped around
        assertEquals(120_000L, SyncTimeouts.DEFAULT)
        assertEquals("Timed out after 2 min: 5 saves synced, 12 left, press SYNC NOW to continue.",
            SyncTimeouts.stoppedText(CancelToken.Reason.TIMED_OUT, 120_000, 5, 12))
        assertTrue(SyncTimeouts.stoppedText(CancelToken.Reason.CANCELLED, 0, 1, 2).startsWith("Cancelled:"))
    }

    @Test fun prefsRoundTripDefaultAndAreNotExported() {
        val store = MemoryKeyValueStore()
        val a = CloudPrefs(store, "Pixel")
        assertEquals(120_000L, a.syncTimeoutMs)
        a.syncTimeoutMs = 0L
        assertEquals(0L, CloudPrefs(store, "Pixel").syncTimeoutMs)
        a.syncTimeoutMs = 300_000L
        assertEquals(300_000L, CloudPrefs(store, "Pixel").syncTimeoutMs)
        a.syncTimeoutMs = 12_345L // not one of the choices: back to the default
        assertEquals(120_000L, a.syncTimeoutMs)
        store.putString(CloudPrefs.K_SYNC_TIMEOUT, "junk")
        assertEquals(120_000L, CloudPrefs(store, "Pixel").syncTimeoutMs)
        // the credentials rules are unchanged: the exportable view holds neither the password nor this setting
        a.password = "secret"
        assertFalse(a.exportableSettings().containsKey(CloudPrefs.K_PASSWORD))
        assertFalse(a.exportableSettings().containsKey(CloudPrefs.K_SYNC_TIMEOUT))
    }
}
