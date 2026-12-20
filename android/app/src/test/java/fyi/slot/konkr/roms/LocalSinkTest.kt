package fyi.slot.konkr.roms

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class LocalSinkTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun appendAcrossOpensThenFinish() {
        val dir = File(tmp.root, "psx/sub")
        val sink = FileLocalSink(dir)
        val part = RomTargets.partName("Game.chd")
        assertEquals(-1L, sink.size(part))
        sink.openAppend(part).use { it.write(byteArrayOf(1, 2, 3)) }
        sink.openAppend(part).use { it.write(byteArrayOf(4, 5)) }   // a resume appends
        assertEquals(5L, sink.size(part))
        sink.finish(part, "Game.chd", false)
        assertFalse(sink.exists(part))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), File(dir, "Game.chd").readBytes())
        sink.openRead("Game.chd")!!.use {
            assertEquals(5L, it.size)
            assertArrayEquals(byteArrayOf(3, 4), it.readAt(2, 2))
        }
    }

    @Test fun replaceKeepsNothingBehind() {
        val dir = tmp.newFolder("d")
        val sink = FileLocalSink(dir)
        File(dir, "G.chd").writeBytes(byteArrayOf(9, 9))
        sink.openAppend(RomTargets.partName("G.chd")).use { it.write(byteArrayOf(1, 2, 3)) }
        try { sink.finish(RomTargets.partName("G.chd"), "G.chd", false); fail() } catch (e: IOException) { /* an existing target is refused */ }
        sink.finish(RomTargets.partName("G.chd"), "G.chd", true)
        assertArrayEquals(byteArrayOf(1, 2, 3), File(dir, "G.chd").readBytes())
        assertEquals(listOf("G.chd"), dir.list()!!.toList())
    }

    @Test fun repairRestoresOrDropsSlotOld() {
        val dir = tmp.newFolder("r")
        val sink = FileLocalSink(dir)
        val old = RomTargets.oldName("A.chd")
        File(dir, old).writeBytes(byteArrayOf(7))
        assertTrue(sink.repair("A.chd"))                      // old with no target: renamed back
        assertArrayEquals(byteArrayOf(7), File(dir, "A.chd").readBytes())
        assertFalse(File(dir, old).exists())
        File(dir, old).writeBytes(byteArrayOf(8))
        assertTrue(sink.repair("A.chd"))                      // old beside a target: deleted
        assertArrayEquals(byteArrayOf(7), File(dir, "A.chd").readBytes())
        assertFalse(File(dir, old).exists())
        assertFalse(sink.repair("A.chd"))                     // nothing to do
    }

    @Test fun targetsParseBothForms() {
        val f = RomTargets.parse(RomTargets.file("/storage/emulated/0/Roms/PSX/Game (Disc 1).chd"))
        assertFalse(f.saf)
        assertEquals("/storage/emulated/0/Roms/PSX", f.root)
        assertEquals("Game (Disc 1).chd", f.name)
        val s = RomTargets.parse(RomTargets.saf("content://com.android.externalstorage.documents/tree/primary%3ARoms", "PSX/Sub/Game.chd"))
        assertTrue(s.saf)
        assertEquals("content://com.android.externalstorage.documents/tree/primary%3ARoms", s.root)
        assertEquals("PSX/Sub", s.dir)
        assertEquals("Game.chd", s.name)
    }

    @Test fun freeBytesAndDelete() {
        val dir = File(tmp.root, "not/yet/there")
        val sink = FileLocalSink(dir)
        assertTrue(sink.freeBytes() > 0)                      // walks up to an existing parent
        sink.openAppend(".x").use { it.write(1) }
        sink.delete(".x")
        assertFalse(sink.exists(".x"))
    }

    @Test fun namesMatchCaseInsensitivelySoAnUpdateReplacesInsteadOfDuplicating() {
        val dir = tmp.newFolder("cs")
        File(dir, "game.chd").writeBytes(byteArrayOf(9))
        val sink = FileLocalSink(dir)
        assertTrue(sink.exists("Game.chd"))
        assertEquals(1L, sink.size("GAME.CHD"))
        val part = RomTargets.partName("Game.chd")
        sink.openAppend(part).use { it.write(byteArrayOf(1, 2)) }
        sink.finish(part, "Game.chd", true)
        assertEquals(listOf("Game.chd"), dir.list()!!.toList())                         // one file, the server's name
        assertArrayEquals(byteArrayOf(1, 2), File(dir, "Game.chd").readBytes())
    }

    @Test fun partSweepRemovesOnlyOldPartsOfItemsNotInTheQueue() {
        val dir = tmp.newFolder("sw")
        val sub = File(dir, "psx/sub").apply { mkdirs() }
        val now = 2_000_000_000_000L
        val old = now - RomPartSweep.MAX_AGE_MS - 1000
        val a = File(sub, ".A.chd.slot-part").apply { writeText("a"); setLastModified(old) }
        val b = File(sub, ".B.chd.slot-part").apply { writeText("b"); setLastModified(old) }   // still queued
        val c = File(sub, ".C.chd.slot-part").apply { writeText("c"); setLastModified(now - 1000) }  // recent
        val d = File(sub, "D.chd").apply { writeText("d"); setLastModified(old) }               // not a part
        val q = listOf(
            RomQueueItem("1", "get", "psx/sub/B.chd", null, 1, null, null, File(sub, "B.chd").path),
            RomQueueItem("2", "get", "psx/sub/A.chd", null, 1, null, null, File(sub, "A.chd").path, state = RomQState.FAILED))
        assertEquals(1, RomPartSweep.sweepDir(dir, now, RomPartSweep.keepOf(q)))
        assertFalse(a.exists())
        assertTrue(b.exists() && c.exists() && d.exists())
        assertEquals("Game.chd", RomPartSweep.finalNameOf(".Game.chd.slot-part"))
        assertEquals(null, RomPartSweep.finalNameOf("Game.chd"))
    }

    @Test fun targetsThatCouldLeaveTheirFolderAreRefused() {
        for (bad in listOf("content://t\npsx/../x.chd", "content://t\n../x.chd", "content://t\npsx//x.chd", "/sd/psx/../../x.chd", "/sd/./x.chd", "relative/x.chd")) {
            try { RomTargets.parse(bad); fail(bad) } catch (e: IllegalArgumentException) { }
        }
        assertEquals("x.chd", RomTargets.parse("content://t\npsx/x.chd").name)
        assertEquals("x.chd", RomTargets.parse("/sd/psx/x.chd").name)
    }
}
