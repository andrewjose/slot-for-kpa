package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    // -- ROM identity (round 2) --------------------------------------------------------------

    private fun ident(data: ByteArray, ext: String = "gba", mtime: Long = 5, cache: RomIdentityCache? = null, uri: String = "content://r/G.gba", opens: IntArray = IntArray(1)) =
        RomIdentity.identify(uri, ext, data.size.toLong(), mtime, cache,
            open = { opens[0]++; java.io.ByteArrayInputStream(data) },
            readAt = { off, len -> data.copyOfRange(off.toInt(), minOf(data.size, off.toInt() + len)) },
            cancelled = cancelled)

    private var cancelled: () -> Boolean = { false }

    @Test fun aSameSizePatchInTheMiddleChangesTheIdentity() {
        val a = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
        val b = a.copyOf().also { it[1_000_000] = (it[1_000_000] + 1).toByte() } // far from head and tail
        assertTrue(ident(a)!!.length == 64)
        assertFalse(ident(a) == ident(b))
        assertEquals(ident(a), ident(a.copyOf()))
    }

    @Test fun aCueSheetOrPlaylistHasNoIdentityAndNeverPulls() {
        val text = "FILE \"a.bin\" BINARY\n  TRACK 01 MODE2/2352\n".toByteArray()
        assertNull(ident(text, ext = "cue"))
        assertNull(ident(text, ext = "m3u"))
        assertNull(ident(text, ext = "GDI"))
        assertNull(ident(ByteArray(0)))
    }

    @Test fun theCacheIsKeyedByUriSizeAndTimeAndSurvivesARestart() {
        val f = java.io.File.createTempFile("romid", ".tsv")
        val cache = RomIdentityCache(f)
        val data = ByteArray(300_000) { it.toByte() }
        val opens = IntArray(1)
        val first = ident(data, mtime = 10, cache = cache, opens = opens)
        assertEquals(1, opens[0])
        assertEquals(first, ident(data, mtime = 10, cache = cache, opens = opens)) // cached: not read again
        assertEquals(1, opens[0])
        assertEquals(first, ident(data, mtime = 10, cache = RomIdentityCache(f), opens = opens)) // after a restart
        assertEquals(1, opens[0])
        // patched in place: the same size, a new time: read again, new identity
        val patched = data.copyOf().also { it[150_000] = 9 }
        val second = ident(patched, mtime = 11, cache = cache, opens = opens)
        assertEquals(2, opens[0])
        assertFalse(first == second)
        // an unknown time is keyed by size + a fingerprint of the first and last 64 KiB: hashed once, not every sync
        ident(data, mtime = 0, cache = cache, opens = opens); ident(data, mtime = 0, cache = cache, opens = opens)
        assertEquals(3, opens[0])
        val headPatched = data.copyOf().also { it[10] = 7 }
        ident(headPatched, mtime = 0, cache = cache, opens = opens)
        assertEquals(4, opens[0])
        // ... but only for this app session: a new process (new cache object) hashes in full again
        val before = opens[0]
        ident(data, mtime = 0, cache = RomIdentityCache(f), opens = opens)
        assertEquals(before + 1, opens[0])
        // a change at one of the 16 middle samples is seen too (not only the head and tail)
        val middlePatched = data.copyOf().also { it[data.size * 5 / 17 + 100] = 7 }
        ident(middlePatched, mtime = 0, cache = cache, opens = opens)
        assertEquals(before + 2, opens[0])
        f.delete()
    }

    @Test fun aCancelMidHashStopsAndCachesNothing() {
        val data = ByteArray(5 * 1024 * 1024) { it.toByte() }
        val cache = RomIdentityCache(null)
        var reads = 0
        cancelled = { ++reads > 20 } // the 64 KiB read loop sees the stop part-way
        assertNull(ident(data, cache = cache))
        cancelled = { false }
        val opens = IntArray(1)
        assertNotNull(ident(data, cache = cache, opens = opens))
        assertEquals(1, opens[0]) // the stopped run cached nothing: this one had to hash
    }

    @Test fun aBigImageThatIsNotAChdHasNoIdentity() {
        val size = (RomIdentity.FULL_LIMIT + 1_000_000).toInt()
        val data = ByteArray(size)
        assertNull(ident(data, ext = "iso"))
        assertNull(ident(data, ext = "pbp"))
        assertNotNull(ident(data, ext = "CHD"))
    }

    @Test fun aBigDiscImageIsSampledNotFullyRead() {
        val size = (RomIdentity.FULL_LIMIT + 1_000_000).toInt()
        val data = ByteArray(size)
        val opens = IntArray(1)
        val id = ident(data, ext = "chd", opens = opens)
        assertEquals(64, id!!.length)
        assertEquals(0, opens[0])
    }

    @Test fun anExclusiveSectionExcludesRunsBothWays() {
        val control = RunControl()
        // a run in progress: the exclusive section does not start
        control.run(0) { assertNull(control.exclusive { "ran" }) }
        // inside the exclusive section a new run waits until it is over
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val started = java.util.concurrent.CountDownLatch(1)
        val t = Thread { started.await(); control.run(0) { order.add("run") } }
        t.start()
        val r = control.exclusive {
            started.countDown()
            Thread.sleep(150)
            order.add("exclusive")
            "ok"
        }
        t.join(5000)
        assertEquals("ok", r)
        assertEquals(listOf("exclusive", "run"), order.toList())
    }

    @Test fun noRunStartsBeforeTheSaveNamesAreSettled() {
        val control = RunControl()
        assertFalse(control.namesPending)
        control.holdForNames()
        assertTrue(control.namesPending)
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val seen = java.util.concurrent.atomic.AtomicReference<CancelToken.Reason?>()
        val t = Thread { control.run(20) { order.add("run"); seen.set(CancelScope.stopped()) } }
        t.start()
        Thread.sleep(150)
        // The pass itself is an exclusive section: a run that waits is not in its way.
        assertNotNull(control.exclusive { order.add("names") })
        control.namesDone()
        t.join(5000)
        assertEquals(listOf("names", "run"), order.toList())
        assertNull("the time cap did not run while it waited", seen.get())
        // Once in a process: the screen that is made again does not hold it again.
        control.holdForNames()
        assertFalse(control.namesPending)
    }

    @Test fun aRunThatWaitsForTheSaveNamesCanBeCancelled() {
        val control = RunControl()
        control.holdForNames()
        val seen = java.util.concurrent.atomic.AtomicReference<CancelToken.Reason?>()
        val t = Thread { control.run(0) { seen.set(CancelScope.stopped()) } }
        t.start()
        while (!control.running) Thread.sleep(5)
        control.cancelAll()
        t.join(5000)
        assertEquals(CancelToken.Reason.CANCELLED, seen.get())
        assertTrue(control.namesPending)
    }

    @Test fun theSaveNamesNeverHoldTheCloudForGood() {
        var now = 0L
        val control = RunControl { now }
        control.holdForNames()
        now = (RunControl.NAMES_WAIT_MS - 1) * 1_000_000
        control.holdForNames() // made again meanwhile: the wait goes on, it does not start over
        assertTrue(control.namesPending)
        now += 1_000_000
        assertFalse(control.namesPending)
        assertEquals("ran", control.run(0) { "ran" })
    }

    @Test fun aRunWaitingForAnExclusiveSectionCanBeCancelled() {
        val control = RunControl()
        val seenStopped = java.util.concurrent.atomic.AtomicReference<CancelToken.Reason?>()
        val waiting = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        control.exclusive {
            val t = Thread {
                waiting.countDown()
                control.run(0) { seenStopped.set(CancelScope.stopped()) }
                done.countDown()
            }
            t.start()
            waiting.await()
            while (!control.running) Thread.sleep(5) // the run exists (and can be cancelled) while it waits
            control.cancelAll()
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS)) // it did not wait for the section to end
            "x"
        }
        assertEquals(CancelToken.Reason.CANCELLED, seenStopped.get())
    }

    @Test fun theWaitForAnExclusiveSectionDoesNotCountAgainstTheTimeCap() {
        val ns = java.util.concurrent.atomic.AtomicLong(0L)
        val control = RunControl { ns.get() }
        val stoppedInBlock = java.util.concurrent.atomic.AtomicReference<CancelToken.Reason?>(CancelToken.Reason.CANCELLED)
        val leftInBlock = java.util.concurrent.atomic.AtomicReference<Long?>(null)
        val done = java.util.concurrent.CountDownLatch(1)
        val t = Thread { control.run(1_000) { tok -> stoppedInBlock.set(CancelScope.stopped()); leftInBlock.set(tok.remainingMs()); done.countDown() } }
        control.exclusive {
            t.start()
            while (!control.running) Thread.sleep(5)
            ns.addAndGet(60_000L * 1_000_000L) // a minute passes: far over the 1 s cap...
            Thread.sleep(300) // ...and the section is held for several polls (50 ms each)
            "x"
        }
        assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        t.join(5000)
        assertNull(stoppedInBlock.get())          // never timed out while waiting
        assertEquals(1_000L, leftInBlock.get())   // and the full cap is still ahead once the lock is taken
    }

    @Test fun anInterruptedWaitCountsAsCancelledAndKeepsTheInterruptFlag() {
        val control = RunControl()
        val flag = java.util.concurrent.atomic.AtomicBoolean(false)
        val reason = java.util.concurrent.atomic.AtomicReference<CancelToken.Reason?>()
        control.exclusive {
            val t = Thread {
                Thread.currentThread().interrupt()
                control.run(0) { reason.set(CancelScope.stopped()) }
                flag.set(Thread.currentThread().isInterrupted)
            }
            t.start()
            t.join(5000)
            "x"
        }
        assertEquals(CancelToken.Reason.CANCELLED, reason.get())
        assertTrue(flag.get())
        assertFalse(control.running)
    }

    // -- 5b: CANCEL SYNC also stops runs still waiting in an executor --------------------------

    @Test fun cancelStopsBothTheRunningAndTheQueuedRun() {
        val control = RunControl()
        val net = java.util.concurrent.Executors.newSingleThreadExecutor()
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val reasons = java.util.Collections.synchronizedList(ArrayList<CancelToken.Reason?>())
        try {
            net.execute(control.queued {
                control.run(0) {
                    started.countDown()
                    release.await()
                    reasons.add(it.reason())
                }
            })
            net.execute(control.queued { control.run(0) { reasons.add(it.reason()) } })
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, control.cancelAll())
            release.countDown()
            // Queued after the cancel: runs normally.
            net.execute(control.queued { control.run(0) { reasons.add(it.reason()) } })
            net.shutdown()
            assertTrue(net.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            net.shutdownNow()
        }
        assertEquals(listOf(CancelToken.Reason.CANCELLED, CancelToken.Reason.CANCELLED, null), reasons)
    }

    @Test fun aRunOutsideAQueuedTaskIgnoresEarlierCancels() {
        val control = RunControl()
        control.queued { control.cancelAll() }.run()
        assertEquals(null, control.run(0) { it.reason() })
    }
}
