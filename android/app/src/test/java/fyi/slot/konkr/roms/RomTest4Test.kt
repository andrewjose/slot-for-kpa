package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** test4 items without a better home: device default ignore rules, the busy state, the mode-change undo text. */
class RomTest4Test {
    @Test fun deviceDefaultsSkipSavesStatesAndBackupsOnlyOnTheDevice() {
        val dev = IgnoreRules.deviceLayered("", "")
        for (p in listOf("gba/Game.srm", "snes/Game.SRM", "psx/Game.state", "psx/Game.state1", "psx/Game.state.auto", "nes/Game.nes.before-slot", "psx/sub/x.State9")) {
            assertTrue(p, dev.check(p, false).ignored)
        }
        for (p in listOf("gba/Game.gba", "psx/Game.chd", "psx/States Of Mind.cue", "nes/statement.nes")) {
            assertFalse(p, dev.check(p, false).ignored)
        }
        assertEquals("device-default", dev.check("gba/Game.srm", false).rule!!.source)
        // the server, the CLI and the shared vectors use layered(): no device defaults there
        assertFalse(IgnoreRules.layered("", "").check("gba/Game.srm", false).ignored)
        // built-in still first, and a device '!' rule brings a file back
        assertTrue(dev.check("gba/Thumbs.db", false).ignored)
        assertFalse(IgnoreRules.deviceLayered("", "!/gba/Keep.srm").check("gba/Keep.srm", false).ignored)
        assertTrue(IgnoreRules.deviceLayered("", "!/gba/Keep.srm").check("gba/Other.srm", false).ignored)
        assertTrue(dev.explain("gba/Game.srm").contains("device default rule"))
        assertTrue(IgnoreRules.parse(IgnoreRules.DEVICE_DEFAULTS, "x").errors.isEmpty())
    }

    @Test fun aBusyRetryShowsANeutralWaitingStateNotTheFailedCross() {
        val busy = RomLive(state = RomRunState.WAITING_SERVER, reason = RomTransferEngine.BUSY_TEXT, path = "gba/A.gba", op = "push")
        assertEquals(RomIndicator.PAUSED, RomStatusHub.indicatorOf(busy))
        assertEquals("Server busy, trying again · A", RomLiveText.notification(busy))
        assertTrue(RomUiText.statusLine(busy, null, 0L).startsWith("Waiting for the server"))
        assertEquals("waiting-server", RomRunState.WAITING_SERVER.wire)
        assertEquals(RomIndicator.FAILED, RomStatusHub.indicatorOf(RomLive(state = RomRunState.ERROR)))
    }

    @Test fun modeChangeToastAndUndoPutTheOldModeBack() {
        val prefs = RomSyncPrefs(fyi.slot.konkr.saves.cloud.MemoryKeyValueStore())
        val before = prefs.mode("psx")
        val next = prefs.cycle("psx")
        assertEquals(RomMode.ON_DEMAND, before)
        assertEquals(RomMode.OFF, next)
        val t = RomUiText.modeChanged("psx", before, next)
        assertEquals("PSX: On demand -> Off. Automatic passes skip it. Tap UNDO below the systems to change it back.", t)
        assertEquals("UNDO: PSX BACK TO ON DEMAND", RomUiText.undoLabel("psx", before))
        prefs.setMode("psx", before)                                   // what UNDO does
        assertEquals(RomMode.ON_DEMAND, prefs.mode("psx"))
        assertEquals("PSX is On demand again.", RomUiText.modeRestored("psx", before))
        assertFalse(RomUiText.modeChanged("gba", RomMode.OFF, RomMode.AUTO).contains("skip"))
    }

    @Test fun stateEditsAreSerialisedAndNeverPutBackAStaleCopy() {
        val dir = java.nio.file.Files.createTempDirectory("rs-t4").toFile()
        try {
            val a = RomSyncStore(dir)
            val b = RomSyncStore(dir)                                   // another object on the same folder shares the lock
            val stale = a.loadIndex("https://pc").value                 // a planner's copy from before
            RomIndexRecorder(b, "https://pc") { 0L }.record(
                RomQueueItem("q1", "get", "psx/Done.chd", null, 5, "\"e\"", "sha256:aa", "/x/Done.chd", state = RomQState.DONE), 1L)
            stale.put(RomIndexEntry("gba/Mine.gba", null, 1, 1, "sha256:bb", "sha256:bb", "matched", null))
            a.editIndex("https://pc") { it.put(stale.get("gba/Mine.gba")!!); true }   // only the changed entry goes in
            val now = a.loadIndex("https://pc").value
            assertTrue(now.get("psx/Done.chd") != null)                // the recorder's entry survived
            assertTrue(now.get("gba/Mine.gba") != null)
            // many writers at once: every entry lands
            val threads = (0 until 8).map { t ->
                Thread {
                    val s = RomSyncStore(dir)
                    for (k in 0 until 40) s.editIndex("https://pc") { it.put(RomIndexEntry("nes/t$t-$k.nes", null, 1, 1, null, "sha256:cc", "matched", null)); true }
                    for (k in 0 until 10) s.editRemoved { it.record(RomRemovedEntry("snes/r$t-$k.sfc", 1, null, "x", "app")); true }
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            assertEquals(2 + 8 * 40, a.loadIndex("https://pc").value.entries.size)
            assertEquals(8 * 10, a.loadRemoved().value.paths.size)
            assertFalse(a.editLocalOnly { false })                      // no change: no write
            assertFalse(java.io.File(dir, RomSyncStore.LOCAL_ONLY).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun theJobIsScheduledAgainOnlyWhenMissingOrDifferent() {
        val want = RomJobSpec(6L * 3600_000, 3600_000, unmetered = true, charging = false)
        assertTrue(RomJobSpec.needsSchedule(null, want))
        assertFalse(RomJobSpec.needsSchedule(want.copy(), want))
        assertTrue(RomJobSpec.needsSchedule(want.copy(unmetered = false), want))
        assertTrue(RomJobSpec.needsSchedule(want.copy(charging = true), want))
        assertTrue(RomJobSpec.needsSchedule(want.copy(periodMs = 1), want))
    }

    @Test fun theSharedCancelFlagStopsTheRunningFileAndAStaleOneIsDropped() {
        val dir = java.nio.file.Files.createTempDirectory("rs-t4c").toFile()
        try {
            val dav = FakeDav()
            val data = romBytes(3 * 1024 * 1024, seed = 9)
            dav.setFile("slot-roms/psx/Big.chd", data)
            val q = RomQueue(java.io.File(dir, "queue.json")) { 1L }
            val t = java.io.File(dir, "roms/Big.chd")
            val id = q.add(qItem("psx/Big.chd", t.path, data.size.toLong(), romHash(data), dav.etagOf("slot-roms/psx/Big.chd")))
            RomCancelFlags.request(id)                                   // stale: left from before this item started
            var asked = false
            val listener = object : RomTransferListener {
                override fun onProgress(item: RomQueueItem, done: Long, total: Long) {
                    if (!asked && done >= 1024 * 1024) { asked = true; RomCancelFlags.request(item.id) }
                }
            }
            val e = RomTransferEngine(dav, FileRomFiles(), q, listener, sleep = {}, cancelRequested = { RomCancelFlags.consume(it) })
            assertEquals(RomRunResult.IDLE, e.run())
            assertTrue(asked)                                            // the stale request did not cancel it at once
            assertEquals(RomQState.FAILED, q.get(id)!!.state)
            assertEquals("Cancelled", q.get(id)!!.error)
            val part = java.io.File(t.parentFile, ".Big.chd.slot-part")
            assertTrue(part.isFile && part.length() in 1 until data.size.toLong())
            assertFalse(RomCancelFlags.consume(id))                      // used up
            val g = RomCancelFlags.allGeneration()
            RomCancelFlags.cancelAll()
            assertEquals(g + 1, RomCancelFlags.allGeneration())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun anItemThatLeftTheQueueIsSkippedOrStoppedKeepingItsPart() {
        val dir = java.nio.file.Files.createTempDirectory("rs-t4r").toFile()
        try {
            val dav = FakeDav()
            val data = romBytes(3 * 1024 * 1024, seed = 11)
            dav.setFile("slot-roms/psx/Big.chd", data)
            val q = RomQueue(java.io.File(dir, "queue.json")) { 1L }
            val t = java.io.File(dir, "roms/Big.chd")
            // removed (Cancel All) between next() and the start: skipped, nothing fetched
            val id0 = q.add(qItem("psx/Big.chd", t.path, data.size.toLong(), romHash(data), dav.etagOf("slot-roms/psx/Big.chd")))
            val skip = object : RomTransferListener {
                override fun onState(state: RomRunState, reason: String?) { if (state == RomRunState.RUNNING) q.remove(id0) }
            }
            assertEquals(RomRunResult.IDLE, RomTransferEngine(dav, FileRomFiles(), q, skip, sleep = {}).run())
            assertTrue(dav.rangeCalls.isEmpty())
            // removed while running: stops at the next piece, part kept, counted as cancelled
            val id = q.add(qItem("psx/Big.chd", t.path, data.size.toLong(), romHash(data), dav.etagOf("slot-roms/psx/Big.chd")))
            val failed = ArrayList<String>()
            val mid = object : RomTransferListener {
                override fun onProgress(item: RomQueueItem, done: Long, total: Long) { if (done >= 1024 * 1024) q.remove(id) }
                override fun onItemFailed(item: RomQueueItem, error: String) { failed.add(error) }
            }
            assertEquals(RomRunResult.IDLE, RomTransferEngine(dav, FileRomFiles(), q, mid, sleep = {}).run())
            assertEquals(listOf("Cancelled"), failed)
            val part = java.io.File(t.parentFile, ".Big.chd.slot-part")
            assertTrue(part.isFile && part.length() in 1 until data.size.toLong())
            assertFalse(t.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aCancelThatArrivesAsTheFileStepsAsideIsNotLost() {
        val dir = java.nio.file.Files.createTempDirectory("rs-t4y").toFile()
        try {
            val dav = FakeDav()
            val big = romBytes(3 * 1024 * 1024, seed = 12)
            val small = romBytes(1000, seed = 13)
            dav.setFile("slot-roms/psx/Big.chd", big)
            dav.setFile("slot-roms/gba/S.gba", small)
            val q = RomQueue(java.io.File(dir, "queue.json")) { 1L }
            val bigId = q.add(qItem("psx/Big.chd", java.io.File(dir, "r/Big.chd").path, big.size.toLong(), romHash(big), dav.etagOf("slot-roms/psx/Big.chd")))
            var engine: RomTransferEngine? = null
            var added = false
            val listener = object : RomTransferListener {
                override fun onProgress(item: RomQueueItem, done: Long, total: Long) {
                    if (item.id == bigId && !added && done >= 1024 * 1024) {
                        added = true
                        q.add(qItem("gba/S.gba", java.io.File(dir, "r/S.gba").path, small.size.toLong(), romHash(small), dav.etagOf("slot-roms/gba/S.gba")))
                    }
                }
            }
            var callsAfterAdd = 0
            // The cancel arrives just after interrupt() looked and the engine decided to yield (the race the fix closes):
            // the 1st check after the small file was added is interrupt()'s, the 2nd is the one after the yield.
            val e = RomTransferEngine(dav, FileRomFiles(), q, listener, sleep = {}, yieldBig = 2L * 1024 * 1024, yieldSmall = 2L * 1024 * 1024,
                cancelRequested = { id -> id == bigId && added && ++callsAfterAdd == 2 })
            engine = e
            assertEquals(RomRunResult.IDLE, e.run())
            assertEquals(RomQState.FAILED, q.get(bigId)!!.state)
            assertEquals("Cancelled", q.get(bigId)!!.error)
            assertEquals(1, dav.rangeCalls.count { it.path == "slot-roms/psx/Big.chd" })      // never started again
            assertTrue(engine != null)
        } finally {
            dir.deleteRecursively()
        }
    }
}
