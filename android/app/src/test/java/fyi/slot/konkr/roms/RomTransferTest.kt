package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavChunkResult
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavUploadOffset
import fyi.slot.konkr.saves.cloud.DavOk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RomTransferTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dav = FakeDav()
    private val listener = RecordingListener()
    private val sleeps = ArrayList<Long>()
    private var waitNow: RomWait? = null
    private var onSleep: () -> Unit = {}
    private var chunk = 1024 * 1024

    private fun queue() = RomQueue(File(tmp.root, "queue.json")) { 1_766_000_000_000L }

    private var baseOf: ((String) -> String?)? = null
    private var syncedMtimeOf: ((String) -> Long?)? = null

    private fun engine(q: RomQueue, files: RomFiles = FileRomFiles()) = RomTransferEngine(
        dav, files, q, listener,
        sleep = { sleeps.add(it); onSleep() }, waitStepMs = Long.MAX_VALUE,
        waitReason = { waitNow },
        chunkBytes = chunk,
        baseOf = baseOf,
        syncedMtimeOf = syncedMtimeOf,
        own = own,
    )

    private var own: (RomQueueItem) -> Boolean = { false }

    private fun serve(path: String, bytes: ByteArray) = dav.setFile("slot-roms/$path", bytes)

    private fun target(name: String): File = File(File(tmp.root, "roms"), name)

    private fun add(q: RomQueue, path: String, bytes: ByteArray, op: String = "get", hash: String? = romHash(bytes)): String {
        val t = target(path.substringAfterLast('/'))
        return q.add(qItem(path, t.path, bytes.size.toLong(), hash, dav.etagOf("slot-roms/$path"), op))
    }

    @Test fun downloadsAndVerifies() {
        val data = romBytes(700_000)
        serve("psx/G.chd", data)
        val q = queue()
        val id = add(q, "psx/G.chd", data)
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertArrayEquals(data, target("G.chd").readBytes())
        assertEquals(RomQState.DONE, q.get(id)!!.state)
        assertFalse(File(target("G.chd").parentFile, ".G.chd.slot-part").exists())
        assertEquals(listOf("psx/G.chd"), listener.done)
    }

    @Test fun resumesFromThePartsRealSizeNotTheQueueOffset() {
        val data = romBytes(900_000)
        serve("psx/G.chd", data)
        val q = queue()
        val id = add(q, "psx/G.chd", data)
        q.update(id) { it.copy(offset = 123, state = RomQState.RUNNING) }              // stale hint, and "running" from before the kill
        val part = File(target("G.chd").parentFile, ".G.chd.slot-part")
        part.parentFile.mkdirs()
        part.writeBytes(data.copyOfRange(0, 400_000))                                  // what really reached the disk
        File(part.parentFile, RomTargets.partTagName("G.chd")).writeText(dav.etagOf("slot-roms/psx/G.chd")!!)  // of this copy (test5)
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertEquals(1, dav.rangeCalls.size)
        assertEquals(400_000L, dav.rangeCalls[0].offset)                               // Range from the part's real size
        assertEquals(dav.etagOf("slot-roms/psx/G.chd"), dav.rangeCalls[0].ifRange)     // with If-Range
        assertArrayEquals(data, target("G.chd").readBytes())
    }

    @Test fun repairsASlotOldLeftByACrashAndFinishesTheReplace() {
        val fresh = romBytes(300_000, seed = 2)
        serve("snes/H.sfc", fresh)
        val q = queue()
        val dir = target("H.sfc").parentFile
        dir.mkdirs()
        // crash between "target -> .slot-old" and "part -> target": old copy is aside, no target, complete part
        File(dir, ".H.sfc.slot-old").writeBytes(romBytes(1000, seed = 1))
        File(dir, ".H.sfc.slot-part").writeBytes(fresh)
        File(dir, RomTargets.partTagName("H.sfc")).writeText(dav.etagOf("slot-roms/snes/H.sfc")!!)   // its record (test5)
        add(q, "snes/H.sfc", fresh, op = "update")
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertArrayEquals(fresh, target("H.sfc").readBytes())
        assertEquals(listOf("H.sfc"), dir.list()!!.toList())                           // no part, no old left
        assertTrue(dav.rangeCalls.isEmpty())                                           // nothing was downloaded again
    }

    @Test fun pausesWhilePlayingAndResumesFromThePart() {
        val data = romBytes(3 * 1024 * 1024)
        serve("psx/Big.chd", data)
        val q = queue()
        add(q, "psx/Big.chd", data)
        var writes = 0
        // The gate turns on after the first ~1 MiB, and a game "exits" on the second poll.
        val rom = object : RomFiles {
            override fun sinkFor(target: String): LocalSink {
                val s = FileLocalSink(File(target).parentFile)
                return object : LocalSink by s {
                    override fun openAppend(name: String): java.io.OutputStream {
                        val o = s.openAppend(name)
                        return object : java.io.OutputStream() {
                            override fun write(b: Int) = o.write(b)
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                o.write(b, off, len)
                                writes += len
                                if (writes >= 1024 * 1024 && waitNow == null && dav.rangeCalls.size == 1) waitNow = RomWait.PLAYING
                            }
                            override fun close() = o.close()
                        }
                    }
                }
            }
        }
        var polls = 0
        onSleep = { polls++; if (polls == 2) waitNow = null }
        assertEquals(RomRunResult.IDLE, engine(q, rom).run())
        assertEquals(2, dav.rangeCalls.size)
        assertTrue(dav.rangeCalls[1].offset >= 1024 * 1024)                            // the second request continues, it does not restart
        assertTrue(listener.states.contains(RomRunState.PLAYING))
        assertEquals(listOf(1_000L, 1_000L), sleeps)
        assertArrayEquals(data, target("Big.chd").readBytes())
    }

    @Test fun wifiOrChargingGateReturnsWaitingAndLeavesTheQueue() {
        val data = romBytes(1000)
        serve("psx/A.chd", data)
        val q = queue()
        val id = add(q, "psx/A.chd", data)
        waitNow = RomWait.WIFI
        assertEquals(RomRunResult.WAITING, engine(q).run())
        assertEquals(RomQState.QUEUED, q.get(id)!!.state)
        assertTrue(dav.rangeCalls.isEmpty())
        assertTrue(listener.states.contains(RomRunState.WAITING_WIFI))
    }

    @Test fun networkFailuresBackOff30sThen2minThen10minThenFailTheFile() {
        val a = romBytes(2000)
        val b = romBytes(3000, seed = 3)
        serve("psx/A.chd", a)
        serve("psx/B.chd", b)
        val q = queue()
        val ia = add(q, "psx/A.chd", a)
        val ib = add(q, "psx/B.chd", b)
        repeat(4) { dav.rangeScript.add(DavFailure.Network("reset")) }                 // A fails four times in a row
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertEquals(listOf(30_000L, 120_000L, 600_000L), sleeps)
        assertEquals(RomQState.FAILED, q.get(ia)!!.state)
        assertTrue(q.get(ia)!!.error!!.startsWith("Network problem"))
        assertEquals(RomQState.DONE, q.get(ib)!!.state)                                // the queue went on to the next file
        assertArrayEquals(b, target("B.chd").readBytes())
    }

    @Test fun aTransientFailureThatRecoversFinishesTheFile() {
        val a = romBytes(2000)
        serve("psx/A.chd", a)
        val q = queue()
        val ia = add(q, "psx/A.chd", a)
        dav.rangeScript.add(DavFailure.Network("reset"))
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertEquals(listOf(30_000L), sleeps)
        assertEquals(RomQState.DONE, q.get(ia)!!.state)
    }

    @Test fun signInFailureStopsTheWholeQueue() {
        val a = romBytes(2000)
        serve("psx/A.chd", a)
        serve("psx/B.chd", a)
        val q = queue()
        val ia = add(q, "psx/A.chd", a)
        val ib = add(q, "psx/B.chd", a)
        dav.rangeScript.add(DavFailure.Unauthorized("no"))
        assertEquals(RomRunResult.AUTH, engine(q).run())
        assertEquals(1, dav.rangeCalls.size)                                           // B was never tried
        assertEquals(RomQState.QUEUED, q.get(ia)!!.state)
        assertEquals(RomQState.QUEUED, q.get(ib)!!.state)
        assertTrue(q.get(ia)!!.error!!.contains("Sign-in failed"))
        assertTrue(listener.states.contains(RomRunState.ERROR))
    }

    @Test fun fileGoneFromTheServerIsDroppedFromTheQueue() {
        val a = romBytes(2000)
        serve("psx/B.chd", a)
        val q = queue()
        val ia = add(q, "psx/Gone.chd", a)                                             // the server has no such file: 404
        val ib = add(q, "psx/B.chd", a)
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertNull(q.get(ia))
        assertEquals(listOf("psx/Gone.chd" to "no longer on the server"), listener.dropped)
        assertEquals(RomQState.DONE, q.get(ib)!!.state)
    }

    @Test fun serverCopyChangedWhileAwayRestartsFromZeroOnce() {
        val old = romBytes(800_000, seed = 1)
        val new = romBytes(800_000, seed = 9)
        serve("psx/G.chd", old)
        val q = queue()
        val id = add(q, "psx/G.chd", old, hash = null)
        val etagThen = dav.etagOf("slot-roms/psx/G.chd")
        serve("psx/G.chd", new)                                                        // changed after the plan: new ETag
        q.update(id) { it.copy(etag = etagThen) }
        val part = File(target("G.chd").parentFile, ".G.chd.slot-part")
        part.parentFile.mkdirs()
        part.writeBytes(old.copyOfRange(0, 300_000))
        File(part.parentFile, RomTargets.partTagName("G.chd")).writeText(etagThen!!)   // recorded when the old copy came in
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertEquals(1, dav.rangeCalls.size)
        assertEquals(300_000L, dav.rangeCalls[0].offset)
        assertArrayEquals(new, target("G.chd").readBytes())                            // 200 answer: truncated and started over
    }

    @Test fun hashMismatchRetriesOnceFromZeroThenFails() {
        val data = romBytes(5000)
        serve("psx/G.chd", data)
        val q = queue()
        val id = add(q, "psx/G.chd", data, hash = "sha256:" + "0".repeat(64))
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertEquals(2, dav.rangeCalls.size)
        assertEquals(RomQState.FAILED, q.get(id)!!.state)
        assertEquals("The downloaded copy did not match the server", q.get(id)!!.error)
        assertFalse(target("G.chd").exists())
    }

    @Test fun notEnoughSpacePausesTheQueueWithTheNumbers() {
        val data = romBytes(5000)
        serve("psx/G.chd", data)
        val q = queue()
        val id = add(q, "psx/G.chd", data)
        assertEquals(RomRunResult.NO_SPACE, engine(q, SpaceFiles(FileRomFiles(), 1000L)).run())
        assertEquals(RomQState.PAUSED, q.get(id)!!.state)
        assertTrue(q.get(id)!!.error!!.startsWith("Not enough space for G.chd (needs "))
        assertTrue(dav.rangeCalls.isEmpty())
    }

    @Test fun uploadResumesFromTheServersOffsetAndSendsTheHashOnTheLastChunk() {
        val data = romBytes(3 * 1024 * 1024 + 10)
        val src = target("Mine.gba")
        src.parentFile.mkdirs()
        src.writeBytes(data)
        dav.held["slot-q-1234567890"] = java.io.ByteArrayOutputStream().also { it.write(data, 0, 2 * 1024 * 1024) }  // the server kept 2 MiB
        val q = queue()
        val id = q.add(RomQueueItem("q-1", "push", "gba/Mine.gba", null, data.size.toLong(), null, romHash(data), src.path, uploadId = "slot-q-1234567890"))
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertEquals(RomQState.DONE, q.get(id)!!.state)
        assertEquals(2L * 1024 * 1024, dav.chunks[0].second)                           // first chunk starts where the server stopped
        assertEquals(2, dav.chunks.size)
        assertNull(dav.chunkHashes[0])
        assertEquals(romHash(data), dav.chunkHashes[1])
        assertArrayEquals(data, dav.files["slot-roms/gba/Mine.gba"]!!.bytes)
    }

    @Test fun aDownloadWhoseFileIsThereAlreadyIsDoneWhenItIsTheSameAndReplannedWhenNot() {
        val data = romBytes(2000)
        serve("gba/Same.gba", data)
        serve("gba/Other.gba", data)
        target("Same.gba").apply { parentFile.mkdirs(); writeBytes(data) }
        target("Other.gba").writeBytes(romBytes(30))
        val q = queue()
        val same = add(q, "gba/Same.gba", data)
        val other = add(q, "gba/Other.gba", data)
        engine(q).run()
        assertEquals(RomQState.DONE, q.get(same)!!.state)
        assertEquals(RomQState.FAILED, q.get(other)!!.state)
        assertEquals(30L, target("Other.gba").length())
        assertEquals(listOf("gba/Other.gba"), listener.replan)
        assertEquals(1, q.dropSettled(listOf("gba/other.gba", "gba/Same.gba")))
        assertNull(q.get(other))
        // Finished after the plan's scan began: that plan does not queue it again.
        val at = q.get(same)!!.at!!
        assertEquals(same, q.add(RomQueueItem("", "get", "gba/Same.gba", null, 2000, null, null, target("Same.gba").path), at))
        assertEquals(RomQState.DONE, q.get(same)!!.state)
    }

    @Test fun uploadThatMeetsA412AsksForAReplanAndOffsetMismatchIsRecovered() {
        val data = romBytes(4000)
        val src = target("X.gba")
        src.parentFile.mkdirs()
        src.writeBytes(data)
        serve("gba/X.gba", romBytes(10))                                               // the path appeared on the server since the plan
        val q = queue()
        val id = q.add(RomQueueItem("", "push", "gba/X.gba", null, 4000, null, romHash(data), src.path))
        engine(q).run()
        assertEquals(listOf("gba/X.gba"), listener.replan)
        assertEquals(RomQState.FAILED, q.get(id)!!.state)

        // 409 with another offset: ask again (HEAD) and continue from there
        val y = target("Y.gba")
        y.writeBytes(data)
        dav.chunkScript.add(DavFailure.OffsetMismatch(0, "x"))
        val id2 = q.add(RomQueueItem("", "push", "gba/Y.gba", null, 4000, null, romHash(data), y.path))
        engine(q).run()
        assertEquals(RomQState.DONE, q.get(id2)!!.state)
        assertArrayEquals(data, dav.files["slot-roms/gba/Y.gba"]!!.bytes)
    }

    @Test fun uploadCreatesAMissingFolderOnce() {
        val data = romBytes(500)
        val src = target("Z.gba")
        src.parentFile.mkdirs()
        src.writeBytes(data)
        dav.offsetScript.add(DavFailure.Conflict("no parent"))
        val q = queue()
        val id = q.add(RomQueueItem("", "push", "newsys/sub/Z.gba", null, 500, null, null, src.path))
        engine(q).run()
        assertEquals(listOf("slot-roms/newsys/sub"), dav.mkdirsCalls)
        assertEquals(RomQState.DONE, q.get(id)!!.state)
    }

    @Test fun theSameFileQueuedAgainContinuesTheServersPartUnderTheSameUploadId() {
        val data = romBytes(3 * 1024 * 1024 + 10)
        val src = target("Again.gba")
        src.parentFile.mkdirs()
        src.writeBytes(data)
        val sid = RomTransferEngine.stableUploadId("gba/Again.gba", data.size.toLong(), src.lastModified())
        assertTrue(Regex("^[A-Za-z0-9_-]{16,64}$").matches(sid))
        assertEquals(sid, RomTransferEngine.stableUploadId("gba/Again.gba", data.size.toLong(), src.lastModified()))
        assertNotEquals(sid, RomTransferEngine.stableUploadId("gba/Again.gba", data.size.toLong(), src.lastModified() + 1))
        dav.held[sid] = java.io.ByteArrayOutputStream().also { it.write(data, 0, 2 * 1024 * 1024) }  // an earlier, cancelled queue entry left this
        val q = queue()
        val id = q.add(RomQueueItem("", "push", "gba/Again.gba", null, data.size.toLong(), null, romHash(data), src.path))  // a new entry: no stored id
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertEquals(RomQState.DONE, q.get(id)!!.state)
        assertEquals(2L * 1024 * 1024, dav.chunks[0].second)
        assertArrayEquals(data, dav.files["slot-roms/gba/Again.gba"]!!.bytes)
    }

    @Test fun a409WithoutAnOffsetIsRetriedAsBusyNotAsANetworkProblem() {
        val data = romBytes(500)
        val src = target("Busy.gba")
        src.parentFile.mkdirs()
        src.writeBytes(data)
        dav.chunkScript.add(DavFailure.Conflict("another upload of this path is in progress"))
        dav.chunkScript.add(DavFailure.Conflict("another upload of this path is in progress"))
        val q = queue()
        val id = q.add(RomQueueItem("", "push", "gba/Busy.gba", null, 500, null, null, src.path))
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertEquals(listOf(30_000L), sleeps)                        // one backoff, then the retry went through
        assertEquals(RomQState.DONE, q.get(id)!!.state)
        assertTrue(RomRunState.WAITING_SERVER in listener.states)    // shown as waiting for the server (test4)
        assertFalse(RomRunState.ERROR in listener.states)            // never as a failure
        assertFalse(RomRunState.OFFLINE in listener.states)          // nor as unreachable
    }

    @Test fun cancelCurrentFileKeepsItsPartAndMarksItCancelled() {
        val data = romBytes(4 * 1024 * 1024)
        serve("psx/Big.chd", data)
        val q = queue()
        val id = add(q, "psx/Big.chd", data)
        var holder: RomTransferEngine? = null
        var polls = 0
        val e = RomTransferEngine(dav, FileRomFiles(), q, listener, sleep = { sleeps.add(it) }, waitStepMs = Long.MAX_VALUE,
            waitReason = { polls++; if (polls == 2) holder!!.cancelCurrent(); null })
        holder = e
        assertEquals(RomRunResult.IDLE, e.run())
        assertEquals(RomQState.FAILED, q.get(id)!!.state)
        assertEquals("Cancelled", q.get(id)!!.error)
        val part = File(target("Big.chd").parentFile, ".Big.chd.slot-part")
        assertTrue(part.isFile && part.length() in 1 until data.size.toLong())          // kept, so a later Get resumes it
        assertFalse(target("Big.chd").exists())
    }

    // ---------------------------------------------------------------- FIX-KOTLIN A: an upload is done only when confirmed

    private fun pushItem(q: RomQueue, name: String, data: ByteArray, uploadId: String = "slot-up-0123456789"): String {
        val src = target(name)
        src.parentFile.mkdirs()
        src.writeBytes(data)
        return q.add(RomQueueItem("", "push", "gba/$name", null, data.size.toLong(), null, null, src.path, uploadId = uploadId))
    }

    @Test fun serverHoldingEveryByteWithoutA201IsNotDoneAndRecordsNothing() {
        val data = romBytes(4000)
        val q = queue()
        val id = pushItem(q, "Held.gba", data)
        dav.held["slot-up-0123456789"] = java.io.ByteArrayOutputStream().also { it.write(data) }   // complete, not published
        repeat(4) { dav.chunkScript.add(DavFailure.ServerError(500, "could not publish")) }          // every finish retry fails
        engine(q).run()
        val it = q.get(id)!!
        assertEquals(RomQState.FAILED, it.state)                                        // never DONE
        assertTrue(listener.done.isEmpty())                                             // so nothing records a base
        assertTrue(dav.chunks.all { c -> c.second == 3999L && c.third == 1 })            // only "finish" requests, no re-upload
        assertTrue(dav.heads.isNotEmpty())                                              // looked before giving up
        assertFalse(dav.files.containsKey("slot-roms/gba/Held.gba"))
    }

    @Test fun aFinishRetryThatAnswers201IsDoneWithTheHashAsBase() {
        val data = romBytes(4000)
        val q = queue()
        val id = pushItem(q, "Fin.gba", data)
        dav.offsetScript.add(DavOk(DavUploadOffset(4000L, 0L)))
        dav.chunkScript.add(DavOk(DavChunkResult(4000L, true, "\"sha256-x\"")))
        engine(q).run()
        val it = q.get(id)!!
        assertEquals(RomQState.DONE, it.state)
        assertEquals(romHash(data), it.hash)                                            // what the recorder stores as the base
        assertEquals(listOf(Triple("slot-roms/gba/Fin.gba", 3999L, 1)), dav.chunks)
        assertEquals(romHash(data), dav.chunkHashes[0])
    }

    @Test fun headAnswering201IsConfirmedByTheFilesEtagBeforeDone() {
        dav.hashEtags = true
        val data = romBytes(5000)
        val q = queue()
        val id = pushItem(q, "Pub.gba", data)
        serve("gba/Pub.gba", data)                                                      // the HEAD's finish retry published it
        dav.offsetScript.add(DavFailure.Unexpected(201, "HTTP 201 Created"))
        engine(q).run()
        assertEquals(RomQState.DONE, q.get(id)!!.state)
        assertEquals(dav.etagOf("slot-roms/gba/Pub.gba"), q.get(id)!!.etag)
        assertTrue(dav.chunks.isEmpty())

        // the same answer, but the server's copy is not this file: not done
        val other = romBytes(5000, seed = 4)
        val id2 = pushItem(q, "Pub2.gba", data, uploadId = "slot-up-abcdefghij")
        serve("gba/Pub2.gba", other)
        dav.offsetScript.add(DavFailure.Unexpected(201, "HTTP 201 Created"))
        engine(q).run()
        assertEquals(RomQState.FAILED, q.get(id2)!!.state)
        assertEquals(listOf("gba/Pub.gba"), listener.done)
    }

    @Test fun a412ForOurOwnFinishedUploadIsDoneNotAReplan() {
        dav.hashEtags = true
        val data = romBytes(3000)
        val q = queue()
        val id = pushItem(q, "Mine.gba", data)
        serve("gba/Mine.gba", data)                                                     // finished earlier; the 201 was lost
        engine(q).run()
        assertEquals(RomQState.DONE, q.get(id)!!.state)
        assertTrue(listener.replan.isEmpty())
    }

    // ---------------------------------------------------------------- FIX-KOTLIN B: re-check the local file before finishing

    @Test fun aGetNeverReplacesAFileThatAppearedSinceThePlan() {
        val data = romBytes(6000)
        serve("psx/G.chd", data)
        val q = queue()
        val id = add(q, "psx/G.chd", data)
        val mine = romBytes(100, seed = 5)
        target("G.chd").parentFile.mkdirs()
        target("G.chd").writeBytes(mine)                                                // copied in by hand after the plan
        engine(q).run()
        assertArrayEquals(mine, target("G.chd").readBytes())                            // untouched
        assertEquals(RomQState.FAILED, q.get(id)!!.state)
        assertTrue(q.get(id)!!.error!!.contains("not replaced"))
        assertEquals(listOf("psx/G.chd"), listener.replan)
    }

    @Test fun anUpdateReplacesOnlyACopyThatStillMatchesTheBase() {
        val old = romBytes(2000, seed = 1)
        val fresh = romBytes(2500, seed = 2)
        serve("snes/U.sfc", fresh)
        val q = queue()
        target("U.sfc").parentFile.mkdirs()
        target("U.sfc").writeBytes(old)
        baseOf = { p -> if (p == "snes/U.sfc") romHash(old) else null }
        val id = add(q, "snes/U.sfc", fresh, op = "update")
        engine(q).run()
        assertEquals(RomQState.DONE, q.get(id)!!.state)
        assertArrayEquals(fresh, target("U.sfc").readBytes())

        // edited on the device after the plan: the local hash is no longer the base
        val edited = romBytes(2000, seed = 3)
        serve("snes/V.sfc", fresh)
        target("V.sfc").writeBytes(edited)
        baseOf = { romHash(old) }
        val id2 = add(q, "snes/V.sfc", fresh, op = "update")
        engine(q).run()
        assertEquals(RomQState.FAILED, q.get(id2)!!.state)
        assertArrayEquals(edited, target("V.sfc").readBytes())
        assertTrue(listener.replan.contains("snes/V.sfc"))
    }

    @Test fun anUpdateLeavesABigFileThatWasTouchedSinceTheSync() {
        // a sampled hash can't show a patch in place, so the recorded mtime must still hold (review of 3.3.0)
        val fresh = romBytes(2500, seed = 2)
        val old = target("Big.iso")
        old.parentFile.mkdirs()
        java.io.RandomAccessFile(old, "rw").use { it.setLength(65L * 1024 * 1024) }
        old.setLastModified(1_766_000_000_000L)
        val base = FileRomFiles().sinkFor(old.path).openRead("Big.iso")!!.use { RomHash.contentHash(it) }
        assertTrue(base.startsWith("samp1:"))
        serve("psp/Big.iso", fresh)
        baseOf = { base }
        val q = queue()
        syncedMtimeOf = { 1_765_000_000_000L }
        val touched = add(q, "psp/Big.iso", fresh, op = "update")
        engine(q).run()
        assertEquals(RomQState.FAILED, q.get(touched)!!.state)
        assertEquals(65L * 1024 * 1024, old.length())
        assertEquals(listOf("psp/Big.iso"), listener.replan)
        syncedMtimeOf = { old.lastModified() }
        q.retry(touched)
        engine(q).run()
        assertArrayEquals(fresh, old.readBytes())
    }

    // ---------------------------------------------------------------- FIX-KOTLIN F: resume without a hash

    @Test fun aPartWithNoKnownEtagIsNeverContinuedAndTheFirstEtagIsStored() {
        val data = romBytes(900_000)
        serve("psx/N.chd", data)
        val q = queue()
        val id = q.add(qItem("psx/N.chd", target("N.chd").path, data.size.toLong(), null, null))   // listing had no hash yet
        val part = File(target("N.chd").parentFile, ".N.chd.slot-part")
        part.parentFile.mkdirs()
        part.writeBytes(romBytes(300_000, seed = 8))                                    // some other version's bytes
        engine(q).run()
        assertEquals(0L, dav.rangeCalls[0].offset)                                      // not spliced: from byte 0
        assertArrayEquals(data, target("N.chd").readBytes())
        assertEquals(dav.etagOf("slot-roms/psx/N.chd"), q.get(id)!!.etag)
    }

    @Test fun aResumeAfterACutSendsTheEtagFromTheFirstAnswerAsIfRange() {
        val data = romBytes(900_000)
        serve("psx/R.chd", data)
        val q = queue()
        q.add(qItem("psx/R.chd", target("R.chd").path, data.size.toLong(), null, null))
        dav.dropAfter = 300_000L
        engine(q).run()
        assertEquals(2, dav.rangeCalls.size)
        assertTrue(dav.rangeCalls[1].offset > 0)
        assertEquals(dav.etagOf("slot-roms/psx/R.chd"), dav.rangeCalls[1].ifRange)
        assertArrayEquals(data, target("R.chd").readBytes())
    }

    @Test fun aServerCopyChangedSinceThePlanTakesItsHashFromTheNewEtag() {
        dav.hashEtags = true
        val old = romBytes(5000, seed = 1)
        val new = romBytes(5200, seed = 2)
        serve("psx/C.chd", old)
        val q = queue()
        val id = add(q, "psx/C.chd", old)                                               // planned with the old hash and ETag
        serve("psx/C.chd", new)
        engine(q).run()
        assertEquals(RomQState.DONE, q.get(id)!!.state)                                 // no "did not match" failure
        assertEquals(1, dav.rangeCalls.size)
        assertEquals(romHash(new), q.get(id)!!.hash)
        assertArrayEquals(new, target("C.chd").readBytes())
    }

    // --- the player's own files (RomOwnRun) ---------------------------------------------------------

    private fun content(n: Int) = ByteArray(3000) { (it + n).toByte() }

    private fun queued(q: RomQueue, name: String, n: Int): String {
        serve("psx/$name", content(n))
        return add(q, "psx/$name", content(n))
    }

    @Test fun onlyThePlayersOwnFilesPassWifiOnly() {
        val q = queue()
        val mine = queued(q, "Mine.chd", 1)
        val other = queued(q, "Other.chd", 2) // queued by Sync Now while that run goes on
        val run = RomOwnRun()
        run.add("get", "psx/Mine.chd")
        own = run::covers
        for (wait in listOf(RomWait.WIFI, RomWait.CHARGING)) {
            waitNow = wait
            assertEquals(RomRunResult.WAITING, engine(q).run())
            assertEquals(RomQState.DONE, q.get(mine)!!.state)
            assertEquals(RomQState.QUEUED, q.get(other)!!.state)
            assertFalse(target("Other.chd").exists())
        }
    }

    @Test fun anOwnRunThatLeavesNothingBehindIsDone() {
        val q = queue()
        queued(q, "Mine.chd", 1)
        own = { true }
        waitNow = RomWait.WIFI
        assertEquals(RomRunResult.IDLE, engine(q).run())
        assertEquals(RomRunResult.WAITING, engine(q).run()) // nothing of the player's: as before
    }

    @Test fun pauseAndAGameHoldTheOwnFilesToo() {
        val q = queue()
        val mine = queued(q, "Mine.chd", 1)
        own = { true }
        for (wait in listOf(RomWait.PAUSED, RomWait.PLAYING)) {
            waitNow = wait
            var polls = 0
            val e = RomTransferEngine(dav, FileRomFiles(), q, listener, sleep = { polls++ }, waitReason = { waitNow },
                stopRequested = { polls > 2 }, own = own)
            assertEquals(RomRunResult.STOPPED, e.run())
            assertEquals(RomQState.QUEUED, q.get(mine)!!.state)
        }
    }

    @Test fun theMarksFollowTheFileAndEndWithTheRun() {
        val q = queue()
        val bin = queued(q, "Game (Track 1).bin", 1)
        val cue = queued(q, "Game.cue", 2)
        val other = queued(q, "Other.chd", 3)
        val run = RomOwnRun()
        run.addGame(q.snapshot(), q.get(bin)!!)
        assertTrue(run.covers(q.get(cue)!!))
        assertFalse(run.covers(q.get(other)!!))
        run.add("get", "PSX/other.CHD") // queued as the run ended
        q.setState(bin, RomQState.DONE)
        q.setState(cue, RomQState.FAILED, "x")
        run.runEnded(q.snapshot(), drained = true)
        assertFalse(run.covers(q.get(bin)!!))
        assertFalse(run.covers(q.get(cue)!!))
        assertTrue(run.covers(q.get(other)!!))
        run.runEnded(q.snapshot(), drained = false)
        assertFalse(run.covers(q.get(other)!!))
    }
}
