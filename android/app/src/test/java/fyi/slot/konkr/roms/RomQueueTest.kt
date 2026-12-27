package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RomQueueTest {
    @get:Rule val tmp = TemporaryFolder()
    private var clock = 1_766_000_000_000L

    private fun item(path: String, op: String = "get", size: Long = 100) =
        RomQueueItem("", op, path, "u1", size, "\"e\"", "sha256:aa", "/x/" + path.substringAfterLast('/'))

    @Test fun persistsAndResumesRunningItems() {
        val f = File(tmp.root, "rom-sync/queue.json")
        val q = RomQueue(f) { clock }
        val a = q.add(item("psx/A.chd"))
        val b = q.add(item("psx/B.chd"))
        q.setState(a, RomQState.RUNNING)
        q.update(a) { it.copy(uploadId = null, offset = 5) }
        assertTrue(f.isFile)
        // a new process reads the same file: the running item is queued again, order kept, fields intact
        val again = RomQueue(f) { clock }
        assertEquals(RomQState.RUNNING, again.get(a)!!.state)
        assertEquals(1, again.recover())
        assertEquals(listOf(a, b), again.snapshot().map { it.id })
        assertEquals(RomQState.QUEUED, again.get(a)!!.state)
        assertEquals("\"e\"", again.get(a)!!.etag)
        assertEquals(a, again.next()!!.id)
        assertEquals("/x/A.chd", again.get(a)!!.target)
    }

    @Test fun duplicateAddsMergeAndFailedOnesAreReplaced() {
        val q = RomQueue(null) { clock }
        val a = q.add(item("psx/A.chd"))
        assertEquals(a, q.add(item("PSX/a.chd")))              // same path (case-insensitive) and op: merged
        assertEquals(1, q.snapshot().size)
        val p = q.add(item("psx/A.chd", op = "push"))          // another op: separate
        assertTrue(p != a)
        q.setState(a, RomQState.FAILED, "boom")
        val a2 = q.add(item("psx/A.chd"))                      // a failed one is replaced by a fresh queued one
        assertTrue(a2 != a)
        assertEquals(RomQState.QUEUED, q.get(a2)!!.state)
        assertNull(q.get(a))
    }

    @Test fun downloadsRunBeforePushesAndFinishedAreTrimmed() {
        val q = RomQueue(null) { clock }
        q.add(item("gba/up.gba", op = "push"))
        val d = q.add(item("psx/dl.chd"))
        assertEquals(d, q.next()!!.id)
        for (i in 1..60) {
            val id = q.add(item("snes/g$i.sfc"))
            q.setState(id, RomQState.DONE)
        }
        for (i in 1..55) {
            val id = q.add(item("nes/f$i.nes"))
            q.setState(id, RomQState.FAILED, "x")
        }
        assertEquals(50, q.snapshot().count { it.state == RomQState.DONE })
        assertEquals(50, q.snapshot().count { it.state == RomQState.FAILED })
        assertNull(q.snapshot().firstOrNull { it.path == "snes/g1.sfc" })       // the oldest went
        assertNotNull(q.snapshot().firstOrNull { it.path == "snes/g60.sfc" })
    }

    @Test fun progressIsSavedOnlyEverySixteenMiB() {
        val f = File(tmp.root, "q.json")
        val q = RomQueue(f) { clock }
        val a = q.add(item("psx/A.chd", size = 100L * 1024 * 1024))
        val stamp = f.lastModified()
        f.setLastModified(stamp - 100_000)
        val before = f.lastModified()
        q.noteProgress(a, 1024)                                // small step: memory only
        assertEquals(before, f.lastModified())
        assertEquals(0L, RomQueue(f) { clock }.get(a)!!.offset)
        q.noteProgress(a, 17L * 1024 * 1024)                   // past the step: written
        assertEquals(17L * 1024 * 1024, RomQueue(f) { clock }.get(a)!!.offset)
    }

    @Test fun corruptQueueFileIsMovedAside() {
        val f = File(tmp.root, "queue.json")
        f.writeText("{ not json")
        val q = RomQueue(f) { clock }
        assertEquals(0, q.snapshot().size)
        assertNotNull(q.movedAside)
        assertFalse(f.exists())
        assertTrue(q.movedAside!!.name.startsWith("queue.json.corrupt-"))
    }

    @Test fun cancelAllKeepsFinishedAndClearFinishedKeepsPending() {
        val q = RomQueue(null) { clock }
        val a = q.add(item("a/1.x"))
        val b = q.add(item("a/2.x"))
        val c = q.add(item("a/3.x"))
        q.setState(a, RomQState.DONE)
        q.setState(b, RomQState.FAILED, "e")
        assertEquals(1, q.clearUnfinished().size)
        assertNull(q.get(c))
        assertEquals(2, q.clearFinished())
        assertEquals(0, q.snapshot().size)
    }

    @Test fun waitPolicyOrderAndManualRuns() {
        fun r(p: Boolean, g: Boolean, w: Boolean, unm: Boolean, c: Boolean, chg: Boolean, m: Boolean) = RomWaitPolicy.reason(p, g, w, unm, c, chg, m)
        assertEquals(RomWait.PAUSED, r(true, true, true, false, true, false, false))
        assertEquals(RomWait.PLAYING, r(false, true, true, false, true, false, true))   // a game pauses even a manual run
        assertEquals(RomWait.WIFI, r(false, false, true, false, false, false, false))
        assertNull(r(false, false, true, false, false, false, true))                    // Andrew started it: Wi-Fi-only does not apply
        assertEquals(RomWait.CHARGING, r(false, false, false, true, true, false, false))
        assertNull(r(false, false, true, true, true, true, false))
    }
}
