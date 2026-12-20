package fyi.slot.konkr.roms

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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

    private fun push(q: RomQueue, name: String, bytes: ByteArray, uploadId: String? = null): String {
        val src = target(name)
        src.parentFile.mkdirs()
        src.writeBytes(bytes)
        return q.add(RomQueueItem("", "push", "gba/$name", null, bytes.size.toLong(), null, null, src.path, uploadId = uploadId))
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
        val bigUp = q.add(qItem("gba/bu.gba", "/x/bu.gba", 100, null, null, op = "push"))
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
                if (item.id == bigId && smallId == null && done >= MiB) smallId = push(q, "Small.gba", small)
            }
        }
        assertEquals(RomRunResult.IDLE, engine(q, listener).run())
        assertEquals(RomQState.DONE, q.get(bigId)!!.state)
        assertEquals(RomQState.DONE, q.get(smallId!!)!!.state)
        assertEquals("slot-up-big-0123456", q.get(bigId)!!.uploadId)
        assertArrayEquals(big, dav.files["slot-roms/gba/Big.gba"]!!.bytes)
        assertArrayEquals(small, dav.files["slot-roms/gba/Small.gba"]!!.bytes)
        // the big upload never started over: its chunk offsets only go up, and the small one ran in between
        val bigChunks = dav.chunks.filter { it.first == "slot-roms/gba/Big.gba" }.map { it.second }
        assertEquals(bigChunks.sorted(), bigChunks)
        assertEquals(bigChunks.distinct(), bigChunks)
        val order = dav.chunks.map { it.first.substringAfterLast('/') }
        val smallAt = order.indexOf("Small.gba")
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
}
