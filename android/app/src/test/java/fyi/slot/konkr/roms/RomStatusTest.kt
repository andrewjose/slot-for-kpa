package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.PutCondition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RomStatusTest {
    private fun snap(state: RomRunState, queue: List<RomQueueItem> = emptyList(), reason: String? = null, t: Long = 1_766_000_000_000L,
                     current: RomCurrent? = null) =
        RomStatus.snapshot("odin3", "3.0.22", t, state, reason, queue, current, current?.let { "q-cur1" }, listOf(RomRequestStatus("r-1", "running", "get Fear Effect: 2 files")),
            24_055_279_616L, mapOf("PSX" to RomSystemStatus("on-demand", 212, 180, 3, 1)))

    private fun items(n: Int, st: RomQState, prefix: String) = (1..n).map {
        RomQueueItem("q-$prefix$it", "get", "psx/$prefix$it.chd", null, 10L, null, null, "/x", state = st, error = if (st == RomQState.FAILED) "e$it" else null, at = "2026-12-18T17:12:04Z")
    }

    @Suppress("UNCHECKED_CAST")
    private fun parse(s: RomStatusSnapshot) = RomJson.parse(RomStatus.toText(s)) as Map<String, Any?>

    @Test fun jsonFollowsTheSchemaOfSpecSection9() {
        val q = items(1, RomQState.RUNNING, "cur") + items(2, RomQState.QUEUED, "w") + items(1, RomQState.DONE, "d") + items(1, RomQState.FAILED, "f")
        val cur = RomCurrent("psx/cur1.chd", "get", 327155712L, 612345678L, "r-7f2c")
        val j = parse(snap(RomRunState.RUNNING, q, current = cur))
        assertEquals(listOf("version", "device", "updated", "app_version", "state", "reason", "current", "queued", "done", "failed",
            "requests", "free_bytes", "systems"), j.keys.toList())
        assertEquals(1L, j["version"])
        assertEquals("odin3", j["device"])
        assertEquals("2025-12-17T19:33:20Z", j["updated"])
        assertEquals("3.0.22", j["app_version"])
        assertEquals("running", j["state"])
        assertNull(j["reason"])
        @Suppress("UNCHECKED_CAST") val c = j["current"] as Map<String, Any?>
        assertEquals(listOf("path", "op", "bytes_done", "bytes_total", "request_id"), c.keys.toList())
        assertEquals(327155712L, c["bytes_done"])
        assertEquals("r-7f2c", c["request_id"])
        @Suppress("UNCHECKED_CAST") val queued = j["queued"] as List<Map<String, Any?>>
        assertEquals(listOf("psx/w1.chd", "psx/w2.chd"), queued.map { it["path"] })          // the current file is not repeated in queued
        assertEquals(listOf("path", "op", "size"), queued[0].keys.toList())
        @Suppress("UNCHECKED_CAST") val done = j["done"] as List<Map<String, Any?>>
        assertEquals(listOf("path", "op", "size", "at"), done[0].keys.toList())
        @Suppress("UNCHECKED_CAST") val failed = j["failed"] as List<Map<String, Any?>>
        assertEquals(listOf("path", "op", "error", "at"), failed[0].keys.toList())
        assertEquals("e1", failed[0]["error"])
        @Suppress("UNCHECKED_CAST") val req = j["requests"] as List<Map<String, Any?>>
        assertEquals(listOf("id", "state", "summary"), req[0].keys.toList())
        assertEquals(24_055_279_616L, j["free_bytes"])
        @Suppress("UNCHECKED_CAST") val sys = (j["systems"] as Map<String, Any?>)["PSX"] as Map<String, Any?>
        assertEquals(listOf("mode", "on_server", "here", "new_here", "removed_here"), sys.keys.toList())
        assertEquals(212L, sys["on_server"])
    }

    @Test fun idleWithNoCurrentWritesNullAndEveryStateNameMatchesTheSpec() {
        val j = parse(snap(RomRunState.IDLE))
        assertNull(j["current"])
        assertEquals(listOf("running", "idle", "paused", "playing", "waiting-wifi", "waiting-charge", "offline", "error", "waiting-server"),
            RomRunState.values().map { it.wire })
    }

    @Test fun listsAreCapped() {
        val q = items(130, RomQState.QUEUED, "q") + items(70, RomQState.DONE, "d") + items(60, RomQState.FAILED, "f")
        val j = parse(snap(RomRunState.RUNNING, q))
        assertEquals(100, (j["queued"] as List<*>).size)
        assertEquals(50, (j["done"] as List<*>).size)
        assertEquals(50, (j["failed"] as List<*>).size)
        @Suppress("UNCHECKED_CAST") val last = (j["done"] as List<Map<String, Any?>>).last()
        assertEquals("psx/d70.chd", last["path"])                                              // the last 50, newest at the end
    }

    @Test fun throttleWritesAtStateChangesAndEveryTenSecondsWhileRunning() {
        val dav = FakeDav()
        var t = 0L
        val w = RomStatusWriter(dav, "odin 3!", { t })
        assertEquals("slot-roms/_devices/odin 3/roms-status.json", w.path)                    // sanitised like the request queue
        assertTrue(w.publish(snap(RomRunState.RUNNING)))                                       // first write: state change
        assertEquals(listOf("slot-roms/_devices/odin 3"), dav.mkdirsCalls)
        t = 3_000; assertFalse(w.publish(snap(RomRunState.RUNNING)))                           // progress only: throttled
        t = 9_999; assertFalse(w.publish(snap(RomRunState.RUNNING)))
        t = 10_000; assertTrue(w.publish(snap(RomRunState.RUNNING)))                           // 10 s since the last write
        t = 10_500; assertTrue(w.publish(snap(RomRunState.PLAYING)))                           // a state change is written at once
        t = 12_000; assertFalse(w.publish(snap(RomRunState.PLAYING)))                          // not while merely paused/playing
        t = 99_000; assertFalse(w.publish(snap(RomRunState.PLAYING)))
        t = 99_100; assertTrue(w.publish(snap(RomRunState.IDLE)))
        assertEquals(4, dav.puts.size)
        assertEquals(1, dav.mkdirsCalls.size)                                                  // the folder is made once
        assertTrue(dav.puts.all { it.condition is PutCondition.Unconditional })
        assertTrue(dav.puts.all { it.path == w.path })
        assertEquals("idle", (RomJson.parse(String(dav.puts.last().bytes, Charsets.UTF_8)) as Map<*, *>)["state"])
    }

    @Test fun aFailedWriteIsSwallowedAndRetriedAfterTheInterval() {
        val dav = FakeDav()
        dav.failPut = DavFailure.Network("down")
        var t = 0L
        val w = RomStatusWriter(dav, "odin3", { t })
        assertFalse(w.publish(snap(RomRunState.RUNNING)))                                      // no exception
        t = 2_000; assertFalse(w.publish(snap(RomRunState.RUNNING)))                           // too soon after the failed attempt
        assertEquals(1, dav.puts.size)
        dav.failPut = null
        t = 10_000; assertTrue(w.publish(snap(RomRunState.RUNNING)))                           // retried
        assertEquals(2, dav.puts.size)
    }
}
