package fyi.slot.konkr.roms

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** test4: smallest file first, and a big transfer stepping aside for smaller waiting files. */
class RomYieldTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dav = FakeDav()
    private val MiB = 1024 * 1024

    private fun queue() = RomQueue(File(tmp.root, "queue.json")) { 1_766_000_000_000L }

    private fun target(name: String): File = File(File(tmp.root, "roms"), name)

    private fun serve(path: String, bytes: ByteArray) = dav.setFile("slot-roms/$path", bytes)

    private fun get(q: RomQueue, path: String, bytes: ByteArray): String =
        q.add(qItem(path, target(path.substringAfterLast('/')).path, bytes.size.toLong(), romHash(bytes), dav.etagOf("slot-roms/$path")))

    private fun push(q: RomQueue, name: String, bytes: ByteArray, uploadId: String? = null, folder: String = "gba"): String {
        val src = target(name)
        src.parentFile.mkdirs()
        src.writeBytes(bytes)
        return q.add(RomQueueItem("", "push", "$folder/$name", null, bytes.size.toLong(), null, null, src.path, uploadId = uploadId))
    }

    private fun engine(q: RomQueue, listener: RomTransferListener) = RomTransferEngine(
        dav, FileRomFiles(), q, listener, sleep = {}, chunkBytes = MiB, yieldBig = 2L * MiB, yieldSmall = 2L * MiB,
    )

    @Test fun smallestFirstWithinDownloadsAndWithinUploadsDownloadsStillFirst() {
        val q = RomQueue(null) { 1L }
        q.add(qItem("psx/big.chd", "/x/big.chd", 900, null, null))
        q.add(qItem("gba/up-big.gba", "/x/up-big.gba", 5, null, null, op = "push"))
        val small = q.add(qItem("gba/small.gba", "/x/small.gba", 300, null, null))
        q.add(qItem("gba/tie.gba", "/x/tie.gba", 300, null, null))
        assertEquals(small, q.next()!!.id)                     // smallest download; the earlier one wins a tie
        for (i in q.snapshot()) if (!i.isPush) q.setState(i.id, RomQState.DONE)
        val upSmall = q.add(qItem("gba/up-small.gba", "/x/up-small.gba", 1, null, null, op = "push"))
        assertEquals(upSmall, q.next()!!.id)                   // then uploads, smallest first
    }

    @Test fun smallerWaitingOnlyCountsItemsThatWouldRunFirst() {
        val q = RomQueue(null) { 1L }
        val bigDl = q.add(qItem("psx/big.chd", "/x/big.chd", 100, null, null))
        q.add(qItem("gba/s.gba", "/x/s.gba", 10, null, null, op = "push"))
        val d = q.get(bigDl)!!
        assertEquals(false, q.smallerWaiting(d, 50))           // a waiting upload never pre-empts a download
        q.add(qItem("gba/t.gba", "/x/t.gba", 60, null, null))
        assertEquals(false, q.smallerWaiting(d, 50))           // not below the limit
        q.add(qItem("gba/u.gba", "/x/u.gba", 20, null, null))
        assertEquals(true, q.smallerWaiting(d, 50))
        val bigUp = q.add(qItem("psx/bu.bin", "/x/bu.bin", 100, null, null, op = "push"))
        assertEquals(true, q.smallerWaiting(q.get(bigUp)!!, 50))
    }

    @Test fun aBigDownloadStepsAsideKeepsItsPartAndResumesWithIfRange() {
        val big = romBytes(3 * MiB, seed = 3)
        val small = romBytes(200_000, seed = 4)
        serve("psx/Big.chd", big)
        serve("gba/Small.gba", small)
        val q = queue()
        val bigId = get(q, "psx/Big.chd", big)
        var smallId: String? = null
        var errorWhileSmallRan: String? = "unset"
        val listener = object : RomTransferListener {
            override fun onProgress(item: RomQueueItem, done: Long, total: Long) {
                // the small file shows up while the big one runs
                if (item.id == bigId && smallId == null && done >= MiB) smallId = get(q, "gba/Small.gba", small)
            }
            override fun onItemDone(item: RomQueueItem) {
                if (item.id == smallId) errorWhileSmallRan = q.get(bigId)!!.error
            }
        }
        assertEquals(RomRunResult.IDLE, engine(q, listener).run())
        assertEquals(RomTransferEngine.YIELD_TEXT, errorWhileSmallRan)
        assertEquals(RomQState.DONE, q.get(bigId)!!.state)
        assertEquals(RomQState.DONE, q.get(smallId!!)!!.state)
        assertNull(q.get(bigId)!!.error)
        assertArrayEquals(big, target("Big.chd").readBytes())
        assertArrayEquals(small, target("Small.gba").readBytes())
        val bigCalls = dav.rangeCalls.filter { it.path == "slot-roms/psx/Big.chd" }
        assertEquals(2, bigCalls.size)
        assertEquals(0L, bigCalls[0].offset)
        assertTrue(bigCalls[1].offset >= MiB)                  // resumed from the part, not from 0
        assertEquals(dav.etagOf("slot-roms/psx/Big.chd"), bigCalls[1].ifRange)
        // order of calls: big, small, big again
        assertEquals(listOf("slot-roms/psx/Big.chd", "slot-roms/gba/Small.gba", "slot-roms/psx/Big.chd"), dav.rangeCalls.map { it.path })
    }

    @Test fun aBigUploadStepsAsideAndContinuesUnderTheSameUploadId() {
        val big = romBytes(4 * MiB + 5, seed = 5)
        val small = romBytes(1000, seed = 6)
        val q = queue()
        val bigId = push(q, "Big.gba", big, uploadId = "slot-up-big-0123456")
        var smallId: String? = null
        val listener = object : RomTransferListener {
            override fun onProgress(item: RomQueueItem, done: Long, total: Long) {
                if (item.id == bigId && smallId == null && done >= MiB) smallId = push(q, "Small.nes", small, folder = "nes")
            }
        }
        assertEquals(RomRunResult.IDLE, engine(q, listener).run())
        assertEquals(RomQState.DONE, q.get(bigId)!!.state)
        assertEquals(RomQState.DONE, q.get(smallId!!)!!.state)
        assertEquals("slot-up-big-0123456", q.get(bigId)!!.uploadId)
        assertArrayEquals(big, dav.files["slot-roms/gba/Big.gba"]!!.bytes)
        assertArrayEquals(small, dav.files["slot-roms/nes/Small.nes"]!!.bytes)
        // the big upload never started over: its chunk offsets only go up, and the small one ran in between
        val bigChunks = dav.chunks.filter { it.first == "slot-roms/gba/Big.gba" }.map { it.second }
        assertEquals(bigChunks.sorted(), bigChunks)
        assertEquals(bigChunks.distinct(), bigChunks)
        val order = dav.chunks.map { it.first.substringAfterLast('/') }
        val smallAt = order.indexOf("Small.nes")
        assertTrue(smallAt in 1 until order.size - 1)
    }

    @Test fun atMostThreeYieldsInARow() {
        val big = romBytes(5 * MiB, seed = 7)
        serve("psx/Big.chd", big)
        val q = queue()
        val bigId = get(q, "psx/Big.chd", big)
        var n = 0
        val listener = object : RomTransferListener {
            override fun onProgress(item: RomQueueItem, done: Long, total: Long) {
                // a new small file arrives at every progress step: without a cap the big one would yield every MiB
                if (item.id == bigId) {
                    val b = romBytes(1000, seed = 100 + n)
                    serve("gba/s$n.gba", b)
                    get(q, "gba/s$n.gba", b)
                    n++
                }
            }
        }
        assertEquals(RomRunResult.IDLE, engine(q, listener).run())
        assertEquals(RomQState.DONE, q.get(bigId)!!.state)
        assertArrayEquals(big, target("Big.chd").readBytes())
        val bigTurns = dav.rangeCalls.count { it.path == "slot-roms/psx/Big.chd" }
        assertEquals(1 + RomTransferEngine.MAX_YIELDS, bigTurns)
    }

    @Test fun smallTransfersNeverYield() {
        val a = romBytes(MiB + 300_000, seed = 8)                  // below yieldBig (2 MiB)
        serve("psx/A.chd", a)
        val q = queue()
        val id = get(q, "psx/A.chd", a)
        val listener = object : RomTransferListener {
            override fun onProgress(item: RomQueueItem, done: Long, total: Long) {
                if (item.id == id) { val b = romBytes(10); serve("gba/t.gba", b); get(q, "gba/t.gba", b) }
            }
        }
        engine(q, listener).run()
        assertEquals(1, dav.rangeCalls.count { it.path == "slot-roms/psx/A.chd" })
    }

    private fun drain(q: RomQueue): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val n = q.next() ?: break
            out.add(n.path)
            q.setState(n.id, RomQState.DONE)
        }
        return out
    }

    @Test fun downloadsRankByUnitSizeAndACueNeverGoesBeforeItsBins() {
        val q = RomQueue(null) { 1L }
        fun dl(path: String, size: Long, unit: String?) = q.add(RomQueueItem("", "get", path, unit, size, null, null, "/x/" + path.substringAfterLast('/')))
        dl("psx/Game.cue", 1, "u1")                                    // queued first, still goes last in its game
        dl("psx/Game (Track 1).bin", 100, "u1")
        dl("psx/Game (Track 2).bin", 50, "u1")                         // smaller, but its game's queue order wins
        dl("psx/Other.chd", 150, "u2")                                 // 150 < 151: the smaller game goes first
        dl("gba/Tiny.gba", 500, null)
        assertEquals(listOf("psx/Other.chd", "psx/Game (Track 1).bin", "psx/Game (Track 2).bin", "psx/Game.cue", "gba/Tiny.gba"), drain(q))
    }

    @Test fun uploadsKeepPlannerOrderInsideAGameAndTheCueWaitsForEveryBinOfItsFolder() {
        val q = RomQueue(null) { 1L }
        fun up(path: String, size: Long) = q.add(RomQueueItem("", "push", path, null, size, null, null, "/x/" + path.substringAfterLast('/')))
        up("psx/Game.cue", 10)
        up("psx/Game (Track 1).bin", 500)
        up("psx/Game (Track 2).bin", 400)
        up("psx/Other.chd", 950)
        up("gba/A.gba", 2000)
        // Game (910) before Other (950) before A (2000); bins in queue order; the cue after every psx data file
        assertEquals(listOf("psx/Game (Track 1).bin", "psx/Game (Track 2).bin", "psx/Other.chd", "psx/Game.cue", "gba/A.gba"), drain(q))
    }

    @Test fun aRunningBinNeverYieldsToItsOwnGamesCueOrSiblings() {
        val q = RomQueue(null) { 1L }
        val bin = q.add(RomQueueItem("", "get", "psx/G (Track 1).bin", "u1", 1000, null, null, "/x/1"))
        q.add(RomQueueItem("", "get", "psx/G (Track 2).bin", "u1", 5, null, null, "/x/2"))
        q.add(RomQueueItem("", "get", "psx/G.cue", "u1", 1, null, null, "/x/3"))
        q.setState(bin, RomQState.RUNNING)
        assertFalse(q.smallerWaiting(q.get(bin)!!, 50))
        q.add(RomQueueItem("", "get", "nes/Other.cue", "u9", 1, null, null, "/x/4"))  // a lone sheet never counts
        assertFalse(q.smallerWaiting(q.get(bin)!!, 50))
        q.add(RomQueueItem("", "get", "nes/Small.nes", "u8", 10, null, null, "/x/5"))
        assertTrue(q.smallerWaiting(q.get(bin)!!, 50))
        // uploads (no unit): a different game in the same folder does count; the running game's own siblings do not
        val up = q.add(RomQueueItem("", "push", "gba/Big.gba", null, 1000, null, null, "/x/6"))
        q.add(RomQueueItem("", "push", "gba/Small.gba", null, 5, null, null, "/x/7"))
        for (i in q.snapshot()) if (!i.isPush) q.setState(i.id, RomQState.DONE)
        assertTrue(q.smallerWaiting(q.get(up)!!, 50))
        q.add(RomQueueItem("", "push", "gba/Big (Disc 2).gba", null, 3, null, null, "/x/8"))
        val up2 = q.add(RomQueueItem("", "push", "snes/Big (Disc 1).sfc", null, 1000, null, null, "/x/9"))
        q.add(RomQueueItem("", "push", "snes/Big (Disc 2).sfc", null, 3, null, null, "/x/10"))
        for (i in q.snapshot()) if (i.path.startsWith("gba/") || i.path.startsWith("nes/")) q.setState(i.id, RomQState.DONE)
        assertFalse(q.smallerWaiting(q.get(up2)!!, 50))  // its own other disc is not a reason to step aside
    }
}
