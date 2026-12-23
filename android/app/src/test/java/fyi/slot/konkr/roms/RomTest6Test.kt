package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** test5 round 2 review fixes (Kotlin side). */
class RomTest6Test {
    @get:Rule val tmp = TemporaryFolder()

    // ------------------------------------------------------------ B1. a sampled (samp1) base is trusted only on size AND mtime

    private val cleanNow = java.time.Instant.parse("2026-12-19T12:00:00Z").toEpochMilli()

    private fun cleanListing(paths: List<String>): RomServerIndexCache {
        val files = paths.joinToString(",") { """{"path":"$it","size":100,"hash":"samp1:aa","etag":"\"e\"","mtime_ns":1,"unit":null,"ignored":null}""" }
        return RomServerIndexCache.fromBody("\"x\"", "2026-12-19T11:00:00Z", """{"complete":true,"files":[$files]}""")
    }

    private fun synced(path: String, size: Long = 100, mtime: Long = 5L, base: String = "sha256:base") =
        RomIndexEntry(path, "/sd/$path", size, mtime, base, base, "downloaded", "2026-12-01T10:00:00Z")

    private val big = 1_288_490_188L   // a 1.2 GB ISO: its content hash is the sampled samp1 one

    @Test fun aSameSizePatchOfABigFileIsNeverOfferedOrRemovedEvenWhenItsSampledHashMatches() {
        val idx = RomSyncIndex("https://pc")
        idx.put(synced("ps2/Game.iso", size = big, mtime = 5L, base = "samp1:base"))
        // xdelta patched in place: same size, new mtime, and the 16 sampled blocks happen to be untouched
        val patched = RomLocalNow(big, 9L) { "samp1:base" }
        val r = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, localNow = { patched }) as RomCleanUpResult.Ready
        assertTrue(r.items.isEmpty())
        assertEquals(listOf("ps2/Game.iso"), r.kept.flatMap { it.files }.map { it.path })
        // an unknown mtime counts as changed too
        val unknown = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, localNow = { RomLocalNow(big, 0L) { "samp1:base" } }) as RomCleanUpResult.Ready
        assertTrue(unknown.items.isEmpty())
        // untouched (size and mtime as recorded): offered
        val same = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, localNow = { RomLocalNow(big, 5L) { "samp1:base" } }) as RomCleanUpResult.Ready
        assertEquals(1, same.items.size)
        // patched between the list and REMOVE: nothing deleted, entry kept
        val deleted = ArrayList<String>()
        val rep = RomCleanUp.remove(same.items, idx, null, localNow = { patched }) { deleted.add(it.path); true }
        assertTrue(deleted.isEmpty())
        assertEquals(0, rep.removedFiles)
        assertNotNull(idx.get("ps2/Game.iso"))
        // a full sha256 base is still re-hashed on a new mtime (a touched but identical file may go)
        idx.put(synced("psx/Small.chd", mtime = 5L))
        val touched = RomCleanUp.remove(listOf(RomCleanUpItem("u", "psx", "Small", listOf(idx.get("psx/Small.chd")!!), 100, null)), idx, null,
            localNow = { RomLocalNow(100, 9L) { "sha256:base" } }) { deleted.add(it.path); true }
        assertEquals(1, touched.removedFiles)
        assertNull(idx.get("psx/Small.chd"))
    }

    // ------------------------------------------------------------ F3. a game is removed whole or not at all

    @Test fun aGameWithOneChangedTrackIsNotHalfDeleted() {
        val idx = RomSyncIndex("https://pc")
        for (p in listOf("psx/G/G.cue", "psx/G/G (Track 1).bin", "psx/G/G (Track 2).bin")) idx.put(synced(p))
        val sheets = mapOf("psx/G/G.cue" to "FILE \"G (Track 1).bin\" BINARY\nFILE \"G (Track 2).bin\" BINARY\n")
        val r = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, sheets = sheets,
            localNow = { RomLocalNow(100, 5L) { "sha256:base" } }) as RomCleanUpResult.Ready
        assertEquals(1, r.items.size)
        assertEquals(3, r.items[0].files.size)
        val deleted = ArrayList<String>()
        // Track 2 patched between the list and REMOVE; whatever order the files come in, none is deleted
        val rep = RomCleanUp.remove(r.items, idx, null, localNow = { e ->
            if (e.path.endsWith("(Track 2).bin")) RomLocalNow(100, 8L) { "sha256:patched" } else RomLocalNow(100, 5L) { "sha256:base" }
        }) { deleted.add(it.path); true }
        assertTrue(deleted.isEmpty())
        assertEquals(0, rep.removedUnits)
        assertEquals(0, rep.removedFiles)
        assertEquals(listOf(r.items[0].title), rep.kept)
        for (p in listOf("psx/G/G.cue", "psx/G/G (Track 1).bin", "psx/G/G (Track 2).bin")) assertNotNull(idx.get(p))
        // a game whose files are all unchanged still goes whole
        val rep2 = RomCleanUp.remove(r.items, idx, null, localNow = { RomLocalNow(100, 5L) { "sha256:base" } }) { deleted.add(it.path); true }
        assertEquals(1, rep2.removedUnits)
        assertEquals(3, deleted.size)
        assertTrue(rep2.kept.isEmpty())
    }

    // ------------------------------------------------------------ F4. never list or remove on an unreadable ROM folder

    @Test fun anUnreadableOrMissingSystemFolderIsNeverListedOrRemoved() {
        val idx = RomSyncIndex("https://pc")
        idx.put(synced("psx/A.chd"))
        idx.put(synced("snes/B.sfc"))
        // the PSX card is unmounted (or its grant was lost): every file there reads as size -1
        val now: (RomIndexEntry) -> RomLocalNow? = { e -> if (e.path.startsWith("psx/")) RomLocalNow(-1, 0L) { null } else RomLocalNow(100, 5L) { "sha256:base" } }
        val readable: (String) -> Boolean = { it != "psx" }
        val r = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("gba/x.gba")) }, localNow = now, rootReadable = readable) as RomCleanUpResult.Ready
        assertEquals(listOf("snes/B.sfc"), r.items.flatMap { it.files }.map { it.path })
        assertTrue(r.kept.isEmpty())
        assertEquals(listOf("psx"), r.unreadable)
        // the list came from a moment the card was there; it is gone at REMOVE: no index entry is dropped either
        val all = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("gba/x.gba")) }, localNow = { RomLocalNow(100, 5L) { "sha256:base" } }) as RomCleanUpResult.Ready
        val deleted = ArrayList<String>()
        val rep = RomCleanUp.remove(all.items, idx, null, localNow = now, rootReadable = readable) { deleted.add(it.path); true }
        assertEquals(listOf("snes/B.sfc"), deleted)
        assertNotNull(idx.get("psx/A.chd"))
        assertEquals(listOf("psx/A.chd"), rep.failedPaths)
        // a readable folder where one file is simply gone: only its index entry goes
        val rep2 = RomCleanUp.remove(all.items.filter { it.system.equals("psx", true) }, idx, null, localNow = now, rootReadable = { true }) { deleted.add(it.path); true }
        assertEquals(1, rep2.removedFiles)
        assertEquals(listOf("snes/B.sfc"), deleted)
        assertNull(idx.get("psx/A.chd"))
    }

    // ------------------------------------------------------------ F2. an .m3u waits for every cue/gdi/ccd/mds of its game

    private fun dl(q: RomQueue, path: String, size: Long = 100, unit: String? = "psx/Game") =
        q.add(RomQueueItem("", "get", path, unit, size, "\"e\"", null, "/x/" + path.substringAfterLast('/')))

    /** A discs unit with the playlist queued FIRST, so queue order alone would not hold it back. */
    private fun discs(q: RomQueue): List<String> = listOf(
        dl(q, "psx/Game/Game.m3u", 1), dl(q, "psx/Game/Disc1.cue", 1), dl(q, "psx/Game/Disc1.bin"),
        dl(q, "psx/Game/Disc2.cue", 1), dl(q, "psx/Game/Disc2.bin"))

    private fun runAll(q: RomQueue, fail: String? = null) {
        while (true) {
            val n = q.next() ?: return
            q.setState(n.id, if (n.path == fail) RomQState.FAILED else RomQState.DONE, if (n.path == fail) "Network problem" else null)
        }
    }

    @Test fun aPlaylistWaitsWhileACueOfItsGameFailed() {
        val q = RomQueue(null) { 1L }
        val (m3u, cue1) = discs(q)
        runAll(q, fail = "psx/Game/Disc1.cue")
        assertEquals(RomQState.FAILED, q.get(cue1)!!.state)
        assertEquals(RomQState.QUEUED, q.get(m3u)!!.state)               // held, never landed pointing at a missing cue
        assertEquals(RomQueue.SHEET_WAIT_TEXT, q.get(m3u)!!.error)
        // Retry on the cue: it lands, then the playlist goes last
        q.retry(cue1)
        assertEquals(cue1, q.next()!!.id)
        q.setState(cue1, RomQState.DONE)
        assertEquals(m3u, q.next()!!.id)
    }

    @Test fun aPlaylistFailsWhenACueOfItsGameIsCancelledOrDropped() {
        val q = RomQueue(null) { 1L }
        val (m3u, cue1) = discs(q)
        q.remove(cue1)                                                     // Cancel (or a 404 drop) of the cue
        assertEquals(RomQState.FAILED, q.get(m3u)!!.state)
        assertTrue(q.get(m3u)!!.error!!.contains("Disc1.cue"))
        runAll(q)
        assertEquals(RomQState.FAILED, q.get(m3u)!!.state)               // never picked afterwards
    }

    @Test fun clearFinishedOnAFailedCueFailsAndDropsItsPlaylist() {
        val q = RomQueue(null) { 1L }
        val (m3u, cue1) = discs(q)
        runAll(q, fail = "psx/Game/Disc1.cue")
        assertEquals(RomQState.QUEUED, q.get(m3u)!!.state)
        q.clearFinished()
        assertNull(q.get(cue1))
        assertNull(q.get(m3u))                                             // not left queued and never released
        assertNull(q.next())
    }

    @Test fun trimmingAFailedCueFailsItsPlaylist() {
        val q = RomQueue(null) { 1L }
        val (m3u, cue1) = discs(q)
        runAll(q, fail = "psx/Game/Disc1.cue")
        assertEquals(RomQState.QUEUED, q.get(m3u)!!.state)
        for (i in 0 until RomQueue.KEEP_FINISHED) {                       // 50 newer failures push the cue out
            val id = q.add(RomQueueItem("", "get", "snes/F$i.sfc", null, 1, null, null, "/x/F$i.sfc"))
            q.setState(id, RomQState.FAILED, "x")
        }
        assertNull(q.get(cue1))
        assertEquals(RomQState.FAILED, q.get(m3u)!!.state)
        assertTrue(q.get(m3u)!!.error!!.contains("Disc1.cue"))
    }

    // ------------------------------------------------------------ NIT. Clear Finished counts the sheets it fails and drops

    @Test fun clearFinishedCountsTheSheetsItFailsAndDrops() {
        val q = RomQueue(null) { 1L }
        val bin = q.add(RomQueueItem("", "get", "psx/G.bin", "psx/G", 100, "\"e\"", null, "/x/G.bin"))
        val cue = q.add(RomQueueItem("", "get", "psx/G.cue", "psx/G", 1, "\"e\"", null, "/x/G.cue"))
        val other = q.add(RomQueueItem("", "get", "snes/A.sfc", null, 1, null, null, "/x/A.sfc"))
        q.setState(bin, RomQState.FAILED, "x")
        q.setState(other, RomQState.DONE)
        assertEquals(RomQState.QUEUED, q.get(cue)!!.state)
        assertEquals(3, q.clearFinished())                                 // the bin, the done file AND the cue it failed
        assertTrue(q.snapshot().isEmpty())
    }

    // ------------------------------------------------------------ NIT. the retry count restarts only past the best offset, without losing bytes

    @Test fun aDownloadThatRestartsFromZeroEveryTimeStillFailsAfterThreeRetries() {
        val dav = FakeDav()
        val data = romBytes(6 * 1024 * 1024, seed = 9)
        dav.setFile("slot-roms/psx/R.chd", data)
        val shelf = java.io.File(tmp.root, "shelf").apply { mkdirs() }
        val q = RomQueue(java.io.File(tmp.root, "q.json")) { 1L }
        val id = q.add(qItem("psx/R.chd", java.io.File(shelf, "R.chd").path, data.size.toLong(), null, dav.etagOf("slot-roms/psx/R.chd")))
        var reach = 1024L * 1024
        dav.dropAfter = reach
        val sleeps = ArrayList<Long>()
        RomTransferEngine(dav, FileRomFiles(), q, RecordingListener(), waitStepMs = Long.MAX_VALUE, sleep = { ms ->
            sleeps.add(ms)
            // the part is lost every time (so each attempt starts at byte 0) and each attempt gets a bit further
            java.io.File(shelf, RomTargets.partName("R.chd")).delete()
            java.io.File(shelf, RomTargets.partTagName("R.chd")).delete()
            if (sleeps.size < 12) { reach += 256L * 1024; dav.dropAfter = reach }
        }, waitReason = { null }).run()
        assertEquals(RomQState.FAILED, q.get(id)!!.state)
        assertEquals(RomTransferEngine.BACKOFF_MS.toList(), sleeps)        // 30 s, 2 min, 10 min, then failed: no endless reset
    }

    // ------------------------------------------------------------ a sync pass must not launder a patched big file's mtime

    @Test fun aHashNoteForAPatchedBigFileKeepsTheOldMtimeSoCleanUpStaysCautious() {
        val cur = synced("ps2/Game.iso", size = big, mtime = 5L, base = "samp1:base")
        val noted = romApplyHashNote(cur, RomHashNote("ps2/Game.iso", big, 9L, "samp1:base"), "/sd/ps2/Game.iso")
        assertEquals(5L, noted.mtime)
        assertEquals(big, noted.size)
        val idx = RomSyncIndex("https://pc")
        idx.put(noted)
        val r = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, localNow = { RomLocalNow(big, 9L) { "samp1:base" } }) as RomCleanUpResult.Ready
        assertTrue(r.items.isEmpty())
        assertEquals(1, r.kept.size)
    }

    @Test fun aHashNoteForOrdinaryFilesStillRecordsTheNewMtimeAndAChangedSampleIsRecorded() {
        val plain = synced("snes/a.sfc", size = 100, mtime = 5L, base = "sha256:base")
        val a = romApplyHashNote(plain, RomHashNote("snes/a.sfc", 100, 9L, "sha256:base"), null)
        assertEquals(9L, a.mtime)
        val big1 = synced("ps2/Game.iso", size = big, mtime = 5L, base = "samp1:base")
        val b = romApplyHashNote(big1, RomHashNote("ps2/Game.iso", big, 9L, "samp1:other"), null)
        assertEquals(9L, b.mtime)
        assertEquals("samp1:other", b.hash)
        // untouched file: nothing moves
        val c = romApplyHashNote(big1, RomHashNote("ps2/Game.iso", big, 5L, "samp1:base"), null)
        assertEquals(big1, c)
    }

    // ------------------------------------------------------------ save sync review: every save type stays out of ROM Sync

    @Test fun everySaveTypeAndSlotsSaveCopiesNeverSyncAsRoms() {
        val dev = IgnoreRules.deviceLayered("", "")
        // mirror of SaveKinds.SAVE_EXTS (srm, rtc, nv, mcr, flash, ngf): saves sit beside the ROMs in <system>/<Core>/
        for (ext in listOf("srm", "rtc", "nv", "mcr", "flash", "ngf", "MCR", "Flash")) {
            assertTrue(ext, dev.check("neogeo/Geolith/mslug.$ext", false).ignored)
            assertTrue(ext, dev.check("ngpc/Game.$ext", false).ignored)
        }
        // the copies slot. keeps beside and under the saves
        for (p in listOf("neogeo/Geolith/mslug.mcr.kept-20261220-101500", "gba/Game.srm.kept-20261220-101500",
            "neogeo/Geolith/mslug.nv.folder-20261223-101500", "gba/mGBA/Game.srm.folder-20261223-101500",
            "ngpc/Beetle NeoPop/Game.flash.before-transfer-20261223-101500", "gba/mGBA/Game.srm.slot-20261223-101500",
            "gba/mGBA/_replaced/Game.srm", "gba/mGBA/_backups/Game.srm", "gba/_versions/Game.srm", "gba/Game.sync-conflict-20261220.srm")) {
            assertTrue(p, dev.check(p, false).ignored)
        }
        // ROMs with similar names still sync
        for (p in listOf("neogeo/mslug.zip", "ngpc/Game.ngc", "gb/Flash Man.gb", "snes/Nvidia Demo.sfc", "psx/Memory Card Tool.chd")) {
            assertFalse(p, dev.check(p, false).ignored)
        }
        // a device '!' rule still brings one back; the server side (layered) has no device defaults
        assertFalse(IgnoreRules.deviceLayered("", "!/neogeo/Keep.mcr").check("neogeo/Keep.mcr", false).ignored)
        assertFalse(IgnoreRules.layered("", "").check("neogeo/Geolith/mslug.mcr", false).ignored)
        assertTrue(IgnoreRules.parse(IgnoreRules.DEVICE_DEFAULTS, "x").errors.isEmpty())
    }
}
