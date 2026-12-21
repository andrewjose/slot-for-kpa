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
}
