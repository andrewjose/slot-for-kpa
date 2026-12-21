package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** test5 review fixes (Kotlin side). */
class RomTest5Test {
    @get:Rule val tmp = TemporaryFolder()

    private val dav = FakeDav()
    private val listener = RecordingListener()

    // ------------------------------------------------------------ 1. a sheet never goes before ALL its data files

    private fun dl(q: RomQueue, path: String, size: Long = 100, unit: String? = "u1") =
        q.add(RomQueueItem("", "get", path, unit, size, "\"e\"", null, "/x/" + path.substringAfterLast('/')))

    private fun up(q: RomQueue, path: String, size: Long = 100) =
        q.add(RomQueueItem("", "push", path, null, size, null, null, "/x/" + path.substringAfterLast('/')))

    @Test fun aSheetWaitsWhileItsBinIsPaused() {
        val q = RomQueue(null) { 1L }
        val bin = dl(q, "psx/G.bin")
        val cue = dl(q, "psx/G.cue", 1)
        q.pauseItem(bin)
        assertNull(q.next())
        assertEquals(RomQState.QUEUED, q.get(cue)!!.state)
        assertEquals(RomQueue.SHEET_WAIT_TEXT, q.get(cue)!!.error)
        q.resumeItem(bin)
        assertEquals(bin, q.next()!!.id)
        q.setState(bin, RomQState.DONE)
        assertEquals(cue, q.next()!!.id)
    }

    @Test fun aSheetWaitsWhileItsBinHasFailedAndGoesAfterARetry() {
        val q = RomQueue(null) { 1L }
        val bin = up(q, "psx/G.bin")
        val cue = up(q, "psx/G.cue", 1)
        q.setState(bin, RomQState.FAILED, "The server has no room: 507")
        assertNull(q.next())
        assertEquals(RomQState.QUEUED, q.get(cue)!!.state)
        q.retry(bin)
        assertEquals(bin, q.next()!!.id)
        q.setState(bin, RomQState.DONE)
        assertEquals(cue, q.next()!!.id)
    }

    @Test fun aCancelledOrClearedBinFailsItsWaitingSheetInsteadOfReleasingIt() {
        val q = RomQueue(null) { 1L }
        val bin = dl(q, "psx/G.bin")
        val cue = dl(q, "psx/G.cue", 1)
        q.remove(bin)                                              // Cancel of a waiting item takes it out of the queue
        assertNull(q.next())
        assertEquals(RomQState.FAILED, q.get(cue)!!.state)
        assertTrue(q.get(cue)!!.error!!.contains("G.bin"))
        // Clear Finished drops a failed bin: its sheet must not go afterwards either
        val bin2 = up(q, "psx/H (Track 1).bin")
        val cue2 = up(q, "psx/H.cue", 1)
        q.setState(bin2, RomQState.FAILED, "Cancelled")
        assertNull(q.next())
        q.clearFinished()
        assertNull(q.next())
        assertNull(q.get(cue2))                                    // a failed sheet is cleared with the rest
    }

    @Test fun otherDirectionAndOtherUnitsDoNotHoldASheet() {
        val q = RomQueue(null) { 1L }
        val other = dl(q, "psx/Other.bin", 100, "u2")
        q.setState(other, RomQState.FAILED, "x")
        val pushBin = up(q, "psx/G.bin")
        q.setState(pushBin, RomQState.FAILED, "x")                // a failed UPLOAD in the folder does not hold a download
        val cue = dl(q, "psx/G.cue", 1)
        assertEquals(cue, q.next()!!.id)
    }

    @Test fun trimmingAnOldFailedBinDoesNotReleaseItsSheet() {
        val q = RomQueue(null) { 1L }
        val bin = dl(q, "psx/G.bin")
        val cue = dl(q, "psx/G.cue", 1)
        q.setState(bin, RomQState.FAILED, "x")
        for (i in 1..RomQueue.KEEP_FINISHED) q.setState(dl(q, "nes/f$i.nes", 1, "n$i"), RomQState.FAILED, "x")
        assertNull(q.get(bin))                                     // trimmed as the oldest failure
        assertNull(q.next())
        assertEquals(RomQState.FAILED, q.get(cue)!!.state)
    }

    private fun engine(q: RomQueue, cancel: (String) -> Boolean = { false }) = RomTransferEngine(
        dav, FileRomFiles(), q, listener, sleep = {}, waitReason = { null }, chunkBytes = 64 * 1024, cancelRequested = cancel,
    )

    private fun local(name: String, bytes: ByteArray): File {
        val f = File(File(tmp.root, "dev"), name)
        f.parentFile.mkdirs()
        f.writeBytes(bytes)
        return f
    }

    private fun pushBinAndCue(q: RomQueue): Pair<String, String> {
        val bin = romBytes(200_000)
        val cue = "FILE \"G.bin\" BINARY\n".toByteArray()
        val b = q.add(qItem("psx/G.bin", local("G.bin", bin).path, bin.size.toLong(), null, null, "push"))
        val c = q.add(qItem("psx/G.cue", local("G.cue", cue).path, cue.size.toLong(), null, null, "push"))
        return b to c
    }

    @Test fun aBinRefusedWith507NeverLetsItsCueReachTheServer() {
        val q = RomQueue(File(tmp.root, "q.json")) { 1L }
        val (b, c) = pushBinAndCue(q)
        dav.chunkScript.add(DavFailure.NoSpace("full"))
        engine(q).run()
        assertEquals(RomQState.FAILED, q.get(b)!!.state)
        assertFalse(dav.files.containsKey("slot-roms/psx/G.cue"))
        assertTrue(dav.calls.none { it.contains("G.cue") })
        assertEquals(RomQState.QUEUED, q.get(c)!!.state)
    }

    @Test fun aBinThatFailsOnTheNetworkThreeTimesNeverLetsItsCueGo() {
        val q = RomQueue(File(tmp.root, "q.json")) { 1L }
        val (b, c) = pushBinAndCue(q)
        repeat(4) { dav.chunkScript.add(DavFailure.Network("reset")) }
        engine(q).run()
        assertEquals(RomQState.FAILED, q.get(b)!!.state)
        assertTrue(q.get(b)!!.error!!.startsWith("Network problem"))
        assertTrue(dav.calls.none { it.contains("G.cue") })
        assertEquals(RomQState.QUEUED, q.get(c)!!.state)
    }

    @Test fun aCancelledRunningBinDownloadNeverLetsItsCueReachTheShelf() {
        val bin = romBytes(3 * 1024 * 1024)
        dav.setFile("slot-roms/psx/G.bin", bin)
        dav.setFile("slot-roms/psx/G.cue", "FILE \"G.bin\" BINARY\n".toByteArray())
        val q = RomQueue(File(tmp.root, "q.json")) { 1L }
        val shelf = File(tmp.root, "shelf")
        val b = q.add(RomQueueItem("", "get", "psx/G.bin", "u1", bin.size.toLong(), dav.etagOf("slot-roms/psx/G.bin"), null, File(shelf, "G.bin").path))
        val c = q.add(RomQueueItem("", "get", "psx/G.cue", "u1", 20, dav.etagOf("slot-roms/psx/G.cue"), null, File(shelf, "G.cue").path))
        var asked = 0
        engine(q) { id -> id == b && ++asked > 1 }.run()          // the first ask is the stale-flag check at the start
        assertEquals("Cancelled", q.get(b)!!.error)
        assertFalse(File(shelf, "G.cue").exists())
        assertTrue(dav.rangeCalls.none { it.path.endsWith("G.cue") })
        assertNotNull(q.get(c))
    }

    // ------------------------------------------------------------ 2. Clean Up never deletes a copy changed on this device

    private val cleanNow = java.time.Instant.parse("2026-12-19T12:00:00Z").toEpochMilli()

    private fun cleanListing(paths: List<String>): RomServerIndexCache {
        val files = paths.joinToString(",") { """{"path":"$it","size":100,"hash":"samp1:aa","etag":"\"e\"","mtime_ns":1,"unit":null,"ignored":null}""" }
        return RomServerIndexCache.fromBody("\"x\"", "2026-12-19T11:00:00Z", """{"complete":true,"files":[$files]}""")
    }

    private fun synced(path: String, size: Long = 100, mtime: Long = 5L, base: String = "sha256:base") =
        RomIndexEntry(path, "/sd/$path", size, mtime, base, base, "downloaded", "2026-12-01T10:00:00Z")

    @Test fun cleanUpNeverOffersAGameChangedOnThisDeviceSinceItsSync() {
        val idx = RomSyncIndex("https://pc")
        for (p in listOf("psx/Patched.chd", "psx/Same.chd", "psx/Bigger.chd", "psx/Disc/G.cue", "psx/Disc/G.bin")) idx.put(synced(p))
        var hashed = ArrayList<String>()
        val now = mapOf(
            "psx/Patched.chd" to RomLocalNow(100, 9L) { hashed.add("Patched"); "sha256:patched" },   // same size, new content
            "psx/Same.chd" to RomLocalNow(100, 5L) { hashed.add("Same"); "sha256:base" },            // untouched: cached hash
            "psx/Bigger.chd" to RomLocalNow(150, 9L) { hashed.add("Bigger"); "sha256:x" },           // size differs: no hash needed
            "psx/Disc/G.cue" to RomLocalNow(100, 5L) { "sha256:base" },
            "psx/Disc/G.bin" to RomLocalNow(100, 7L) { "sha256:patchedbin" },                       // one changed file keeps the whole game
        )
        val sheets = mapOf("psx/Disc/G.cue" to "FILE \"G.bin\" BINARY\n")
        val r = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, sheets = sheets, localNow = { now[it.path] }) as RomCleanUpResult.Ready
        assertEquals(listOf("psx/Same.chd"), r.items.flatMap { it.files }.map { it.path })
        assertEquals(setOf("psx/Patched.chd", "psx/Bigger.chd", "psx/Disc/G.cue", "psx/Disc/G.bin"), r.kept.flatMap { it.files }.map { it.path }.toSet())
        assertFalse(hashed.contains("Same"))                     // size and mtime unchanged: the cached hash decides
        assertFalse(hashed.contains("Bigger"))
        // A file unreadable now is kept, never offered
        val r2 = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, localNow = { e -> if (e.path == "psx/Same.chd") RomLocalNow(100, 6L) { null } else now[e.path] }) as RomCleanUpResult.Ready
        assertTrue(r2.items.none { it.files.any { f -> f.path == "psx/Same.chd" } })
    }

    @Test fun cleanUpRemoveChecksTheCopyAgainJustBeforeDeleting() {
        val idx = RomSyncIndex("https://pc")
        idx.put(synced("psx/A.chd"))
        val r = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, localNow = { RomLocalNow(100, 5L) { "sha256:base" } }) as RomCleanUpResult.Ready
        assertEquals(1, r.items.size)
        val deleted = ArrayList<String>()
        // patched between the list and REMOVE
        val rep = RomCleanUp.remove(r.items, idx, null, localNow = { RomLocalNow(100, 8L) { "sha256:new" } }) { deleted.add(it.path); true }
        assertTrue(deleted.isEmpty())
        assertEquals(listOf("psx/A.chd"), rep.failedPaths)
        assertNotNull(idx.get("psx/A.chd"))
        // gone from the device meanwhile: only the index entry goes, no delete is attempted
        val rep2 = RomCleanUp.remove(r.items, idx, null, localNow = { RomLocalNow(-1, 0L) { null } }) { deleted.add(it.path); true }
        assertTrue(deleted.isEmpty())
        assertEquals(1, rep2.removedFiles)
        assertNull(idx.get("psx/A.chd"))
    }

    // ------------------------------------------------------------ 3. a kept part is continued only for the same server copy

    private fun shelf(name: String) = File(File(tmp.root, "shelf"), name)

    @Test fun aPartOfAnOlderServerCopyIsNeverContinuedWithTheNewCopysBytes() {
        val v1 = romBytes(900_000, seed = 1)
        val v2 = romBytes(900_000, seed = 2)
        val q = RomQueue(File(tmp.root, "q.json")) { 1L }
        // what a cut (then cancelled) Get of version 1 leaves on the device
        val part = File(shelf("G.chd").parentFile, ".G.chd.slot-part")
        part.parentFile.mkdirs()
        part.writeBytes(v1.copyOfRange(0, 300_000))
        // the server copy changes; a new Get is planned with the NEW ETag and no hash
        dav.setFile("slot-roms/psx/G.chd", v2)
        dav.rangeCalls.clear()
        q.add(qItem("psx/G.chd", shelf("G.chd").path, v2.size.toLong(), null, dav.etagOf("slot-roms/psx/G.chd")))
        RomTransferEngine(dav, FileRomFiles(), q, listener, sleep = {}, waitReason = { null }).run()
        assertEquals(0L, dav.rangeCalls[0].offset)               // started over: the part was of another copy
        org.junit.Assert.assertArrayEquals(v2, shelf("G.chd").readBytes())
    }

    @Test fun aPartWithItsRecordedEtagResumesAndTheRecordGoesWithThePart() {
        val v1 = romBytes(3 * 1024 * 1024, seed = 3)
        dav.setFile("slot-roms/psx/R.chd", v1)
        val q = RomQueue(File(tmp.root, "q.json")) { 1L }
        val tag = dav.etagOf("slot-roms/psx/R.chd")
        val id = q.add(qItem("psx/R.chd", shelf("R.chd").path, v1.size.toLong(), null, tag))
        var cut = false
        val stopper = object : RomTransferListener {
            override fun onProgress(item: RomQueueItem, done: Long, total: Long) { if (done >= 1024 * 1024) cut = true }
        }
        // stop after the first piece (a kill): the part and its record stay
        RomTransferEngine(dav, FileRomFiles(), q, stopper, sleep = {}, waitReason = { null }, chunkBytes = 64 * 1024,
            stopRequested = { cut }).run()
        val dir = shelf("R.chd").parentFile
        assertTrue(File(dir, ".R.chd.slot-part").length() > 0)
        assertTrue(File(dir, RomTargets.partTagName("R.chd")).isFile)
        // a new queue item for the same copy continues the part with If-Range
        q.remove(id)
        dav.rangeCalls.clear()
        q.add(qItem("psx/R.chd", shelf("R.chd").path, v1.size.toLong(), null, tag))
        RomTransferEngine(dav, FileRomFiles(), q, listener, sleep = {}, waitReason = { null }).run()
        assertTrue(dav.rangeCalls[0].offset > 0)
        assertEquals(tag, dav.rangeCalls[0].ifRange)
        org.junit.Assert.assertArrayEquals(v1, shelf("R.chd").readBytes())
        assertFalse(File(dir, RomTargets.partTagName("R.chd")).exists())
        assertFalse(File(dir, ".R.chd.slot-part").exists())
        assertEquals("R.chd", RomPartSweep.finalNameOf(RomTargets.partTagName("R.chd")))
    }

    // ------------------------------------------------------------ 4. conflict renames only for what the request selects

    @Test fun conflictRenamesHappenOnlyForGamesTheRequestSelects() {
        val conflict = RomAction(RomOp.CONFLICT, "psx/C.chd", null, 10, "keep both", listOf("psx/C.chd" to "psx/C (from odin3).chd"))
        val actions = listOf(
            conflict,
            RomAction(RomOp.GET, "psx/C.chd", null, 10, "conflict: server copy"),
            RomAction(RomOp.GET, "psx/M.chd", null, 10, "missing"),
            RomAction(RomOp.PUSH, "psx/C (from odin3).chd", null, 12, "renamed copy of C.chd"),
        )
        // `missing`: only the missing GET is selected, so nothing is renamed
        val missing: (RomAction) -> Boolean = { it.op == RomOp.GET && it.path == "psx/M.chd" }
        assertTrue(RomSyncPlan.conflictsToApply(actions, missing).isEmpty())
        // `sync` (GET, UPDATE, PUSH) and an explicit get of the game select its server copy: the rename goes first
        val sync: (RomAction) -> Boolean = { it.op == RomOp.GET || it.op == RomOp.UPDATE || it.op == RomOp.PUSH }
        assertEquals(listOf(conflict), RomSyncPlan.conflictsToApply(actions, sync))
        assertEquals(listOf(conflict), RomSyncPlan.conflictsToApply(actions) { it.op == RomOp.GET && it.path == "psx/C.chd" })
        assertEquals(listOf(conflict), RomSyncPlan.conflictsToApply(actions) { true })
        assertTrue(RomSyncPlan.conflictsToApply(actions) { false }.isEmpty())
    }

    // ------------------------------------------------------------ 5. a conflict rename forgets the moved path at once

    @Test fun aConflictRenameWhoseDownloadHasNotLandedIsNeverReadAsRemovedHere() {
        fun pass(idx: RomSyncIndex) = RomSyncPlan.plan(RomPlanInput(
            run = RomRun.SYNC, systems = listOf("psx"),
            index = RomIndexData(true, "", listOf(
                RomServerFile("psx/C.chd", 10, "sha256:server", null, 0L, null, null),
                RomServerFile("psx/K.chd", 10, "sha256:k", null, 0L, null, null)), emptyList()),
            // after the rename: C.chd moved aside, its server copy not downloaded yet (failed or still queued)
            local = listOf(RomLocalFile("psx/K.chd", 10, 1L), RomLocalFile("psx/C (from odin3).chd", 12, 1L)),
            state = idx, pushAnswered = setOf("psx"), device = "odin3", localHash = { "sha256:k" }))
        fun index() = RomSyncIndex("https://pc").also {
            it.put(RomIndexEntry("psx/C.chd", "/sd/psx/C.chd", 12, 1L, "sha256:mine", "sha256:old", "downloaded", "t"))
            it.put(RomIndexEntry("psx/K.chd", "/sd/psx/K.chd", 10, 1L, "sha256:k", "sha256:k", "downloaded", "t"))
        }
        // the stale entry (what the Server Library left) reads the moved file as removed here
        assertEquals(listOf("psx/C.chd"), pass(index()).newlyRemoved.map { it.path })
        // what both rename paths now do right after a successful rename
        val idx = index()
        assertTrue(RomSyncPlan.forgetMoved(idx, listOf("psx/C.chd" to "psx/C (from odin3).chd")))
        val p = pass(idx)
        assertTrue(p.newlyRemoved.isEmpty())
        assertEquals(RomClass.MISSING, p.classOf("psx/C.chd"))
        assertFalse(RomSyncPlan.forgetMoved(idx, listOf("psx/C.chd" to "psx/C (from odin3).chd")))   // nothing left to forget
    }

    // ------------------------------------------------------------ 6. one folder rule for both device scanners

    @Test fun oneFolderPerSystemEvenWithTwoAllSystemsFolders() {
        val subs = mapOf("t1" to listOf("PSX", "gba"), "t2" to listOf("psx", "snes"))
        val sub: (String) -> List<String> = { subs[it] ?: emptyList() }
        assertEquals("t1" to "PSX", romFolderFor("psx", null, listOf("t1", "t2"), sub))      // first All Systems folder wins
        assertEquals("t2" to "snes", romFolderFor("snes", null, listOf("t1", "t2"), sub))    // only the second has it
        assertEquals("t1" to "nes", romFolderFor("nes", null, listOf("t1", "t2"), sub))      // nowhere yet: under the first
        assertEquals("own" to "", romFolderFor("psx", "own", listOf("t1", "t2"), sub))       // own folder replaces All Systems
        assertNull(romFolderFor("psx", null, emptyList(), sub))
    }

    // ------------------------------------------------------------ 7. durable state files

    @Test fun stateFilesAreReplacedWholeAndNoTempFileIsLeft() {
        val f = File(tmp.root, "rom-sync/index.json")
        RomAtomicFile.write(f, "one\n")
        RomAtomicFile.write(f, "two\n")
        assertEquals("two\n", f.readText())
        assertEquals(listOf("index.json"), f.parentFile.list()!!.toList())
        // a write that cannot happen leaves the old file as it was
        val blocker = File(f.parentFile, ".index.json.tmp")
        blocker.mkdirs()                                          // the temp name is taken by a folder: the write fails
        try { RomAtomicFile.write(f, "three\n"); org.junit.Assert.fail("expected an IOException") } catch (e: java.io.IOException) {}
        assertEquals("two\n", f.readText())
        // the queue, the sync store and the request tracker all go through it
        val q = RomQueue(File(tmp.root, "rom-sync/queue.json")) { 1L }
        q.add(RomQueueItem("", "get", "psx/A.chd", null, 1, null, null, "/x/A.chd"))
        assertTrue(File(tmp.root, "rom-sync/queue.json").readText().contains("psx/A.chd"))
        assertFalse(File(tmp.root, "rom-sync/.queue.json.tmp").exists())
    }

    // ------------------------------------------------------------ 8. the retry count starts again once bytes move

    @Test fun aDownloadThatKeepsMovingBetweenNetworkDropsIsNotFailedAfterThreeDrops() {
        val data = romBytes(6 * 1024 * 1024, seed = 4)
        dav.setFile("slot-roms/psx/D.chd", data)
        val q = RomQueue(File(tmp.root, "q.json")) { 1L }
        val id = q.add(qItem("psx/D.chd", shelf("D.chd").path, data.size.toLong(), null, dav.etagOf("slot-roms/psx/D.chd")))
        dav.dropAfter = 1024L * 1024
        var drops = 0
        val sleeps = ArrayList<Long>()
        RomTransferEngine(dav, FileRomFiles(), q, listener, waitStepMs = Long.MAX_VALUE, sleep = { ms ->
            sleeps.add(ms)
            if (++drops < 5) dav.dropAfter = 1024L * 1024          // five cuts in all, each after 1 MiB more
        }, waitReason = { null }).run()
        assertEquals(RomQState.DONE, q.get(id)!!.state)
        org.junit.Assert.assertArrayEquals(data, shelf("D.chd").readBytes())
        assertEquals(5, sleeps.size)
        assertTrue(sleeps.all { it == RomTransferEngine.BACKOFF_MS[0] })   // progress each time: the first back-off again
    }

    @Test fun anUploadThatNeverMovesStillFailsAfterThreeRetries() {
        val q = RomQueue(File(tmp.root, "q.json")) { 1L }
        val (b, _) = pushBinAndCue(q)
        repeat(4) { dav.chunkScript.add(DavFailure.Network("reset")) }
        engine(q).run()
        assertEquals(RomQState.FAILED, q.get(b)!!.state)
    }
}
