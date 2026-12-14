package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutosaveBackupsTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = 1_000L
    private var state: ByteArray? = null
    private var mtime = 10L
    private var picture: ByteArray? = null

    private fun backups() = AutosaveBackups(File(tmp.root, "bk"), { now })

    private fun keep(b: AutosaveBackups, why: String = "launch", origin: String = "local"): AutosaveBackups.Result =
        b.backUp("mGBA", "Zelda", origin, why, state?.let { LocalStateStat(it.size.toLong(), mtime) },
            { f -> state?.let { f.writeBytes(it); true } ?: false },
            { f -> picture?.let { f.writeBytes(it); true } ?: false })

    @Test fun rotatesThreeAndDropsTheOldestOnly() {
        val b = backups()
        val other = File(tmp.root, "bk/mGBA/Other.1.state.auto").apply { parentFile.mkdirs(); writeText("not ours") }
        for (i in 1..5) {
            state = "STATE-$i".toByteArray(); mtime = i.toLong(); now = i * 100L
            assertTrue(keep(b) is AutosaveBackups.Result.Kept)
        }
        val list = b.list("mGBA", "Zelda")
        assertEquals(listOf("STATE-5", "STATE-4", "STATE-3"), list.map { it.file.readText() })
        assertEquals("not ours", other.readText())
        assertEquals(3, File(tmp.root, "bk/mGBA").listFiles()!!.count { it.name.startsWith("Zelda.") && it.name.endsWith(".state.auto") })
    }

    @Test fun anIdenticalAutosaveIsSkipped() {
        val b = backups()
        state = "SAME".toByteArray()
        assertTrue(keep(b) is AutosaveBackups.Result.Kept)
        assertEquals(AutosaveBackups.Result.Identical, keep(b)) // same size + mtime: not even read
        mtime = 99L // touched, same content
        assertEquals(AutosaveBackups.Result.Identical, keep(b))
        assertEquals(1, b.list("mGBA", "Zelda").size)
        state = null
        assertEquals(AutosaveBackups.Result.NoState, keep(b))
    }

    @Test fun pictureOriginAndWhyAreKept() {
        val b = backups()
        state = "S1".toByteArray(); picture = "PNG".toByteArray()
        val e = (keep(b, why = "before-cloud", origin = "cloud") as AutosaveBackups.Result.Kept).entry
        assertEquals("PNG", e.picture!!.readText())
        assertEquals("cloud", e.origin)
        assertEquals("before-cloud", e.why)
        state = "S2".toByteArray(); picture = null; mtime = 11L
        val e2 = (keep(b) as AutosaveBackups.Result.Kept).entry
        assertNull(e2.picture)
    }

    @Test fun restoreBacksUpTheCurrentOneFirstAndAbortsWithoutIt() {
        val b = backups()
        for (i in 1..3) { state = "S$i".toByteArray(); mtime = i.toLong(); now = i * 100L; keep(b) }
        state = "CURRENT".toByteArray(); mtime = 50L; now = 1_000L
        val oldest = b.list("mGBA", "Zelda").last()
        assertEquals("S1", oldest.file.readText())
        var written: String? = null
        // the current autosave lands in the oldest slot (the one restored): the copy was taken first
        b.restore(oldest, { keep(b, why = "before-restore") }) { f -> written = f.readText() }
        assertEquals("S1", written)
        assertTrue(b.list("mGBA", "Zelda").any { it.file.readText() == "CURRENT" && it.why == "before-restore" })
        // no backup of the current one: nothing is written
        written = null
        val e = b.list("mGBA", "Zelda").first()
        try {
            b.restore(e, { AutosaveBackups.Result.Failed("disk full") }) { f -> written = f.readText() }
            throw AssertionError("expected a failure")
        } catch (x: java.io.IOException) {
            assertTrue(x.message!!.contains("nothing replaced"))
        }
        assertNull(written)
    }

    @Test fun aDamagedBackupIsNotListed() {
        val b = backups()
        state = "GOOD".toByteArray(); keep(b)
        val e = b.list("mGBA", "Zelda").single()
        e.file.writeText("CUT")
        assertTrue(b.list("mGBA", "Zelda").isEmpty())
        assertNotNull(e)
    }
}
