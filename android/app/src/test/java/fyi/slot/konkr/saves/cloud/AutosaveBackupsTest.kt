package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun restoreSurvivesTheSweepThatFollowsANewBackupOfTheCurrentOne() {
        val b = backups()
        state = "OLD".toByteArray(); keep(b)
        state = "CURRENT".toByteArray(); mtime = 50L; now = 2_000L
        var written: String? = null
        b.restore(b.list("mGBA", "Zelda").single(), { keep(b, why = "before-restore").also { b.enforceLimits() } }) { f ->
            written = f.readText()
        }
        assertEquals("OLD", written)
        assertTrue(File(tmp.root, "bk/mGBA").listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test fun aDamagedBackupIsNotListed() {
        val b = backups()
        state = "GOOD".toByteArray(); keep(b)
        val e = b.list("mGBA", "Zelda").single()
        e.file.writeText("CUT")
        assertTrue(b.list("mGBA", "Zelda").isEmpty())
        assertNotNull(e)
    }

    // --- review fixes C4-C6 ----------------------------------------------------------------------

    private fun keepX(b: AutosaveBackups, why: String = "launch", origin: String = "local", suspect: Boolean = false,
                      restat: (() -> LocalStateStat?)? = null): AutosaveBackups.Result {
        val st = state?.let { LocalStateStat(it.size.toLong(), mtime) }
        return b.backUp("mGBA", "Zelda", origin, why, st, { f -> state?.let { f.writeBytes(it); true } ?: false },
            restat = restat ?: { st }, suspect = suspect, rom = "Zelda.gba")
    }

    @Test fun c4TheLastGoodLocalBackupSurvivesFailedSessions() {
        val b = backups()
        state = "GOOD".toByteArray(); mtime = 1; now = 100; keepX(b)
        for (i in 2..6) { state = "BAD-$i".toByteArray(); mtime = i.toLong(); now = i * 100L; keepX(b, suspect = true) }
        val list = b.list("mGBA", "Zelda")
        assertEquals(3, list.size)
        assertTrue(list.map { it.file.readText() }.toString(), list.any { it.file.readText() == "GOOD" })
        assertTrue(list.single { it.file.readText() == "GOOD" }.good)
        assertTrue(list.filter { it.file.readText() != "GOOD" }.all { it.suspect })
        assertEquals(fyi.slot.konkr.saves.sha256Hex("Zelda.gba".toByteArray()), list.first().rom)
        assertEquals("mGBA", list.first().core)
    }

    @Test fun c4AContentAlreadyKeptInAnySlotIsNotKeptAgain() {
        val b = backups()
        state = "A".toByteArray(); mtime = 1; keepX(b)
        state = "B".toByteArray(); mtime = 2; keepX(b)
        state = "A".toByteArray(); mtime = 3 // back to A (not the newest backup)
        assertEquals(AutosaveBackups.Result.Identical, keepX(b))
        assertEquals(2, b.list("mGBA", "Zelda").size)
    }

    @Test fun c4TheTotalCapEvictsOldestUnpinnedAndStaleGamesGo() {
        val b = backups()
        val t0 = 1_800_000_000_000L // a real date (F5 distrusts "missing since" times before 2024)
        for (i in 1..3) { state = ByteArray(1000) { i.toByte() }; mtime = i.toLong(); now = t0 + i * 100L; keepX(b) }
        b.enforceLimits(maxBytes = 2500)
        val left = b.list("mGBA", "Zelda")
        assertEquals(2, left.size)
        assertTrue(left.any { it.madeMs == t0 + 300L }) // the pinned (newest good local) stays
        // D3: 30 days are counted from when the game was FIRST seen missing, and seeing it again resets that
        now = t0 + 100L + AutosaveBackups.STALE_MS + 1_000
        b.enforceLimits(inLibrary = { _, _ -> false }) // first seen missing now: marker only
        assertEquals(2, b.list("mGBA", "Zelda").size)
        now += AutosaveBackups.STALE_MS / 2
        b.enforceLimits(inLibrary = { _, _ -> true }) // back (the card was remounted): marker gone
        now += AutosaveBackups.STALE_MS / 2 + 1
        b.enforceLimits(inLibrary = { _, _ -> false })
        assertEquals(2, b.list("mGBA", "Zelda").size)
        now += AutosaveBackups.STALE_MS + 1
        b.enforceLimits(inLibrary = { _, _ -> false })
        assertTrue(b.list("mGBA", "Zelda").isEmpty())
    }

    @Test fun c5ACopyTornByAWriteIsDropped() {
        val b = backups()
        state = "BEING-WRITTEN".toByteArray(); mtime = 5
        val r = keepX(b, restat = { LocalStateStat(13, 6) })
        assertTrue(r is AutosaveBackups.Result.Failed)
        assertTrue(b.list("mGBA", "Zelda").isEmpty())
    }

    @Test fun c6ARenameMovesTheSetOrListsBothWithoutMerging() {
        val b = backups()
        fun keepAs(stem: String, text: String, m: Long) {
            b.backUp("mGBA", stem, "local", "launch", LocalStateStat(text.length.toLong(), m), { f -> f.writeText(text); true })
        }
        keepAs("Zelda [1a2b3c4d]", "HASHED", 1)
        b.rename("mGBA", "Zelda [1a2b3c4d]", "Zelda")
        assertEquals(listOf("HASHED"), b.list("mGBA", "Zelda").map { it.file.readText() })
        assertTrue(b.list("mGBA", "Zelda [1a2b3c4d]").isEmpty())
        // the plain name already has its own: both listed, nothing merged or overwritten
        keepAs("Other [99999999]", "OTHER-HASHED", 2)
        keepAs("Other", "OTHER-PLAIN", 3)
        b.rename("mGBA", "Other [99999999]", "Other")
        assertEquals(setOf("OTHER-PLAIN", "OTHER-HASHED"), b.list("mGBA", "Other").map { it.file.readText() }.toSet())
        assertEquals(1, b.list("mGBA", "Other [99999999]").size)
    }

    @Test fun d6ADedupeHitBecomesTheNewestAndIsNotEvictedNext() {
        val b = backups()
        state = "A".toByteArray(); mtime = 1; now = 100; keepX(b)
        state = "B".toByteArray(); mtime = 2; now = 200; keepX(b)
        state = "C".toByteArray(); mtime = 3; now = 300; keepX(b)
        state = "A".toByteArray(); mtime = 4; now = 400 // A is used again
        assertEquals(AutosaveBackups.Result.Identical, keepX(b))
        state = "D".toByteArray(); mtime = 5; now = 500; keepX(b)
        assertEquals(setOf("A", "C", "D"), b.list("mGBA", "Zelda").map { it.file.readText() }.toSet())
    }

    @Test fun d7TheNewestOfEachGameSurvivesTheCap() {
        val b = backups()
        state = ByteArray(1000) { 1 }; mtime = 1; now = 100; keepX(b, suspect = true)
        b.backUp("mGBA", "Other", "cloud", "before-cloud", LocalStateStat(1000, 2), { f -> f.writeBytes(ByteArray(1000) { 2 }); true })
        b.enforceLimits(maxBytes = 10)
        assertEquals(1, b.list("mGBA", "Zelda").size)
        assertEquals(1, b.list("mGBA", "Other").size)
    }

    @Test fun d9F1ASlotWithoutItsDescriptionIsALeftoverAndIsReclaimed() {
        val b = backups()
        val dir = File(tmp.root, "bk/mGBA").apply { mkdirs() }
        File(dir, "Zelda.1.state.auto").writeText("ORPHAN") // a cut write: state without meta
        state = "NEW".toByteArray(); mtime = 1; keepX(b)
        // F1: under the lock a state without its description is always a leftover: removed, never listed or offered
        assertEquals(listOf("NEW"), b.list("mGBA", "Zelda").map { it.file.readText() })
        assertTrue(dir.listFiles()!!.none { it.isFile && it.readText() == "ORPHAN" })
    }

    @Test fun d9ARenameThatCannotMoveListsTheOldNameInstead() {
        val b = backups()
        b.backUp("mGBA", "Zelda [1a2b3c4d]", "local", "launch", LocalStateStat(6, 1), { f -> f.writeText("HASHED"); true })
        File(tmp.root, "bk/mGBA/Zelda.2.png").apply { parentFile.mkdirs(); writeText("junk") } // the plain name is not free
        b.rename("mGBA", "Zelda [1a2b3c4d]", "Zelda")
        assertEquals(listOf("HASHED"), b.list("mGBA", "Zelda").map { it.file.readText() })
    }

    // --- final review F1-F5 ------------------------------------------------------------------------

    @Test fun f1OrphanSlotsAreReclaimedUnderTheLock() {
        val b = backups()
        val dir = File(tmp.root, "bk/mGBA").apply { mkdirs() }
        for (n in 1..3) File(dir, "Zelda.$n.state.auto").writeText("ORPHAN$n") // a kill between meta out and meta in
        File(dir, ".Zelda.123.part").writeText("temp")
        state = "NEW".toByteArray(); mtime = 1
        assertTrue(keepX(b) is AutosaveBackups.Result.Kept)
        assertEquals(listOf("NEW"), b.list("mGBA", "Zelda").map { it.file.readText() })
        assertEquals(1, dir.listFiles()!!.count { it.name.endsWith(".state.auto") })
        assertFalse(File(dir, ".Zelda.123.part").exists())
    }

    @Test fun f1TwoOrphansAndOnePinnedEntry() {
        val b = backups()
        state = "GOOD".toByteArray(); mtime = 1; now = 100; keepX(b) // slot 1, pinned
        val dir = File(tmp.root, "bk/mGBA")
        File(dir, "Zelda.2.state.auto").writeText("ORPHAN2")
        File(dir, "Zelda.3.meta").writeText("slot-autosave 1\nmade=5\n") // a meta without state, unusable
        state = "NEXT".toByteArray(); mtime = 2; now = 200
        assertTrue(keepX(b) is AutosaveBackups.Result.Kept)
        assertEquals(setOf("GOOD", "NEXT"), b.list("mGBA", "Zelda").map { it.file.readText() }.toSet())
        b.enforceLimits() // orphans gone, nothing else touched
        assertEquals(setOf("GOOD", "NEXT"), b.list("mGBA", "Zelda").map { it.file.readText() }.toSet())
        assertFalse(File(dir, "Zelda.3.meta").exists())
    }

    @Test fun f3ADedupeHitKeepsSuspectAndAGoodHitStaysGood() {
        val b = backups()
        state = "A".toByteArray(); mtime = 1; now = 100; keepX(b, suspect = true)
        state = "B".toByteArray(); mtime = 2; now = 200; keepX(b)
        state = "A".toByteArray(); mtime = 3; now = 300
        assertEquals(AutosaveBackups.Result.Identical, keepX(b)) // a clean launch hits A: A stays suspect
        assertTrue(b.list("mGBA", "Zelda").single { it.file.readText() == "A" }.suspect)
        assertEquals(300L, b.list("mGBA", "Zelda").first().madeMs)
        // a good launch backup hit by a before-cloud run keeps being the good one
        state = "B".toByteArray(); mtime = 4; now = 400
        assertEquals(AutosaveBackups.Result.Identical, keepX(b, why = "before-cloud", origin = "cloud"))
        val bb = b.list("mGBA", "Zelda").single { it.file.readText() == "B" }
        assertTrue(bb.good)
        assertEquals(400L, bb.madeMs)
    }

    @Test fun f5AFutureMissingTimeRestartsTheCountAndAliasesAreTransitive() {
        val b = backups()
        val t0 = 1_800_000_000_000L
        now = t0
        state = "S".toByteArray(); mtime = 1; keepX(b)
        File(tmp.root, "bk/mGBA/Zelda.missing").writeText((t0 + 10L * AutosaveBackups.STALE_MS).toString())
        now = t0 + 1
        b.enforceLimits(inLibrary = { _, _ -> false })
        assertEquals(1, b.list("mGBA", "Zelda").size)
        assertEquals((t0 + 1).toString(), File(tmp.root, "bk/mGBA/Zelda.missing").readText())
        // A -> B -> C: C lists A's backups too
        fun keepAs(stem: String, text: String) =
            b.backUp("mGBA", stem, "local", "launch", LocalStateStat(text.length.toLong(), 1), { f -> f.writeText(text); true })
        keepAs("A", "AAA"); keepAs("B", "BBB"); keepAs("C", "CCC")
        b.rename("mGBA", "A", "B")
        b.rename("mGBA", "B", "C")
        assertEquals(setOf("AAA", "BBB", "CCC"), b.list("mGBA", "C").map { it.file.readText() }.toSet())
    }
}
