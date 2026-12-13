package fyi.slot.konkr.saves

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SiblingSavesFolderTest {
    @get:Rule val tmp = TemporaryFolder()

    // ---- proposals (table driven on document ids) ----

    private data class Case(val roots: List<String>, val docId: String?, val parent: String? = null, val name: String? = null)

    @Test fun proposalTable() {
        val cases = listOf(
            Case(listOf("primary:ROMs/games"), "primary:ROMs/saves", "primary:ROMs", "saves"),
            Case(listOf("primary:ROMs"), "primary:saves", "primary:", "saves"),
            Case(listOf("1234-ABCD:Games"), "1234-ABCD:saves", "1234-ABCD:", "saves"),
            Case(listOf("primary:ROMs/games/"), "primary:ROMs/saves", "primary:ROMs", "saves"),
            Case(listOf("primary:Stuff/saves"), "primary:Stuff/_saves", "primary:Stuff", "_saves"),
            Case(listOf("primary:Stuff/SAVES"), "primary:Stuff/_saves", "primary:Stuff", "_saves"),
            Case(listOf("primary:ROMs/GBA", "primary:ROMs/SNES"), "primary:ROMs/saves", "primary:ROMs", "saves"),
            Case(listOf("1234-ABCD:"), null),
            Case(listOf("primary:"), null),
            Case(listOf("garbage"), null),
            Case(listOf("primary:a/../b"), null),
            Case(emptyList(), null),
        )
        for (case in cases) {
            val result = SiblingSavesFolder.propose(case.roots)
            val best = result.best
            if (case.docId == null) {
                assertNull("${case.roots}", best)
                assertEquals("${case.roots}", case.roots.distinct().size, result.refused.size)
            } else {
                assertNotNull("${case.roots}", best)
                assertEquals("${case.roots}", case.docId, best!!.docId)
                assertEquals("${case.roots}", case.parent, best.parentDocId)
                assertEquals("${case.roots}", case.name, best.name)
                assertTrue(result.refused.isEmpty())
                assertNull(best.warning)
            }
        }
    }

    @Test fun volumeRootRefusalHasAMessage() {
        val result = SiblingSavesFolder.propose(listOf("1234-ABCD:"))
        assertEquals("1234-ABCD:", result.refused.single().rootDocId)
        assertTrue(result.refused.single().message.isNotBlank())
    }

    @Test fun oneProposalPerVolumeBestFirst() {
        val roots = listOf("primary:ROMs", "1234-ABCD:Games", "1234-ABCD:More")
        val result = SiblingSavesFolder.propose(roots, mapOf("primary:ROMs" to 5, "1234-ABCD:Games" to 40, "1234-ABCD:More" to 3))
        assertEquals(listOf("1234-ABCD", "primary"), result.proposals.map { it.volume })
        assertEquals(43, result.proposals[0].games)
        assertEquals(listOf("1234-ABCD:Games", "1234-ABCD:More"), result.proposals[0].romRoots)
        assertEquals("1234-ABCD:saves", result.best!!.docId)
    }

    @Test fun sameVolumeDifferentParentsPicksTheOneWithMostGames() {
        val roots = listOf("primary:A/roms", "primary:B/roms")
        val result = SiblingSavesFolder.propose(roots, mapOf("primary:A/roms" to 1, "primary:B/roms" to 9))
        assertEquals(1, result.proposals.size)
        assertEquals("primary:B/saves", result.best!!.docId)
        assertEquals(listOf("primary:A/roms"), result.leftOut)
    }

    @Test fun warnsWhenTheFolderWouldBeInsideAnotherRoot() {
        val result = SiblingSavesFolder.propose(listOf("primary:ROMs", "primary:ROMs/games"), mapOf("primary:ROMs/games" to 9))
        assertEquals("primary:ROMs/saves", result.best!!.docId)
        assertNotNull(result.best!!.warning)
    }

    @Test fun docIdParsingAndIsInside() {
        assertEquals(DocPath("primary", listOf("ROMs", "games")), SiblingSavesFolder.parseDocId("primary:ROMs/games"))
        assertEquals("1234-ABCD:", SiblingSavesFolder.parseDocId("1234-ABCD:")!!.id)
        assertNull(SiblingSavesFolder.parseDocId(":x"))
        assertNull(SiblingSavesFolder.parseDocId("nocolon"))
        assertTrue(SiblingSavesFolder.isInside("primary:ROMs/saves", "primary:ROMs"))
        assertTrue(SiblingSavesFolder.isInside("primary:ROMs", "primary:ROMs"))
        assertFalse(SiblingSavesFolder.isInside("primary:ROMs2/saves", "primary:ROMs"))
        assertFalse(SiblingSavesFolder.isInside("1234-ABCD:ROMs", "primary:ROMs"))
    }

    // ---- copy plan and apply ----

    private fun game(file: String, core: String, stem: String = file.substringBeforeLast('.')) =
        LibraryGame("content://x/$file", file, file.substringAfterLast('.'), "GBA", core, stem)

    private val tetris = game("Tetris.gba", "mGBA")
    private val zelda = game("Zelda.gba", "mGBA")
    private val index = LibraryIndex(listOf(tetris, zelda, game("Sonic.md", "PicoDrive")))

    private class FakeBackups(var outcome: BackupOutcome = BackupOutcome.NothingToBackUp) : BackupsApi {
        val calls = ArrayList<Pair<LibraryGame, BackupReason>>()
        var onBefore: (LibraryGame) -> Unit = {}
        override fun before(game: LibraryGame, reason: BackupReason, label: String?): BackupOutcome {
            calls.add(game to reason)
            onBefore(game)
            return outcome
        }
        override fun list(game: LibraryGame): List<BackupInfo> = emptyList()
        override fun read(id: BackupId): Map<String, ByteArray>? = null
        override fun rename(id: BackupId, label: String): Boolean = false
        override fun delete(id: BackupId): Boolean = false
    }

    private class Rig(val roms: FileSaveStore, val dest: FileSaveStore)

    private fun rig(): Rig = Rig(FileSaveStore(tmp.newFolder("roms")), FileSaveStore(tmp.newFolder("saves")))

    private fun sources(r: Rig) = SiblingSavesFolder.discoverSources(r.roms, index.games.map { it.core })

    @Test fun discoverFindsCoreFoldersUnderSystemFoldersOnly() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1))
        r.roms.write("MD/PicoDrive/Sonic.srm", byteArrayOf(2))
        r.roms.write("GBA/Hacks/Other.srm", byteArrayOf(3)) // not a core folder
        r.roms.write("GBA/_backups/mGBA/x.srm", byteArrayOf(4)) // excluded
        r.roms.write("mGBA/Loose.srm", byteArrayOf(5)) // core folder at the root
        val found = sources(r).map { it.dir to it.core }.sortedBy { it.first }
        assertEquals(listOf("GBA/mGBA" to "mGBA", "MD/PicoDrive" to "PicoDrive", "mGBA" to "mGBA"), found)
    }

    @Test fun discoverUsesCanonicalCoreSpellingAndIgnoresCase() {
        val r = rig()
        r.roms.write("GBA/mgba/Tetris.srm", byteArrayOf(1))
        assertEquals("mGBA", sources(r).single().core)
    }

    @Test fun newFilesAreCopiedIntoCoreFolderAndOriginalsStay() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1, 2))
        r.roms.write("GBA/mGBA/Tetris.rtc", byteArrayOf(3))
        r.roms.write("GBA/mGBA/Tetris.state", byteArrayOf(9)) // not a save
        r.roms.write("GBA/mGBA/Tetris.srm.slot-123", byteArrayOf(9)) // derived file
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        assertEquals(2, plan.count(SiblingAction.COPY_NEW))
        assertEquals(2, plan.items.size)
        // planning writes nothing
        assertFalse(r.dest.exists("mGBA"))
        val backups = FakeBackups()
        val report = SiblingSavesFolder.apply(plan, r.dest, backups)
        assertEquals(2, report.copied)
        assertEquals(0, report.failed)
        assertArrayEquals(byteArrayOf(1, 2), r.dest.read("mGBA/Tetris.srm"))
        assertArrayEquals(byteArrayOf(3), r.dest.read("mGBA/Tetris.rtc"))
        assertFalse(r.dest.exists("mGBA/Tetris.state"))
        assertArrayEquals(byteArrayOf(1, 2), r.roms.read("GBA/mGBA/Tetris.srm"))
        assertTrue(backups.calls.isEmpty())
    }

    @Test fun identicalFilesAreSkippedAndNotRewritten() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1, 2))
        r.dest.write("mGBA/Tetris.srm", byteArrayOf(1, 2))
        r.dest.setMtime("mGBA/Tetris.srm", 1000L)
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        assertEquals(1, plan.count(SiblingAction.SAME))
        val backups = FakeBackups()
        val report = SiblingSavesFolder.apply(plan, r.dest, backups)
        assertEquals(1, report.alreadyThere)
        assertEquals(0, report.copied)
        assertTrue(backups.calls.isEmpty())
        assertEquals(1000L, r.dest.stat("mGBA/Tetris.srm")!!.mtime)
    }

    @Test fun conflictIsBackedUpOncePerGameThenReplaced() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1))
        r.roms.write("GBA/mGBA/Tetris.rtc", byteArrayOf(2))
        r.roms.setMtime("GBA/mGBA/Tetris.srm", 5000L)
        r.roms.setMtime("GBA/mGBA/Tetris.rtc", 5000L)
        r.dest.write("mGBA/Tetris.srm", byteArrayOf(7))
        r.dest.write("mGBA/Tetris.rtc", byteArrayOf(8))
        r.dest.setMtime("mGBA/Tetris.srm", 1000L)
        r.dest.setMtime("mGBA/Tetris.rtc", 1000L)
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        assertEquals(2, plan.count(SiblingAction.REPLACE_AFTER_BACKUP))
        val backups = FakeBackups(BackupOutcome.Created(BackupId("mGBA", "Tetris", "20261213-101010-import")))
        // The old file must still be in place when the backup is taken.
        var seen: ByteArray? = null
        backups.onBefore = { seen = r.dest.read("mGBA/Tetris.srm") }
        val report = SiblingSavesFolder.apply(plan, r.dest, backups)
        assertEquals(1, backups.calls.size)
        assertEquals(tetris, backups.calls[0].first)
        assertEquals(BackupReason.IMPORT, backups.calls[0].second)
        assertArrayEquals(byteArrayOf(7), seen)
        assertEquals(2, report.replacedAfterBackup)
        assertArrayEquals(byteArrayOf(1), r.dest.read("mGBA/Tetris.srm"))
        assertArrayEquals(byteArrayOf(2), r.dest.read("mGBA/Tetris.rtc"))
    }

    @Test fun failedBackupLeavesTheExistingFileAlone() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1))
        r.dest.write("mGBA/Tetris.srm", byteArrayOf(7))
        r.roms.setMtime("GBA/mGBA/Tetris.srm", 100_000L)
        r.dest.setMtime("mGBA/Tetris.srm", 1000L)
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        val report = SiblingSavesFolder.apply(plan, r.dest, FakeBackups(BackupOutcome.Failed("disk full")))
        assertEquals(1, report.failed)
        assertEquals(0, report.replacedAfterBackup)
        assertArrayEquals(byteArrayOf(7), r.dest.read("mGBA/Tetris.srm"))
    }

    @Test fun throwingBackupCountsAsFailedAndKeepsFile() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1))
        r.dest.write("mGBA/Tetris.srm", byteArrayOf(7))
        r.roms.setMtime("GBA/mGBA/Tetris.srm", 100_000L)
        r.dest.setMtime("mGBA/Tetris.srm", 1000L)
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        val backups = FakeBackups().also { it.onBefore = { throw IllegalStateException("boom") } }
        val report = SiblingSavesFolder.apply(plan, r.dest, backups)
        assertEquals(1, report.failed)
        assertArrayEquals(byteArrayOf(7), r.dest.read("mGBA/Tetris.srm"))
    }

    @Test fun newerExistingFileIsKept() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1))
        r.roms.setMtime("GBA/mGBA/Tetris.srm", 1000L)
        r.dest.write("mGBA/Tetris.srm", byteArrayOf(7))
        r.dest.setMtime("mGBA/Tetris.srm", 9000L)
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        assertEquals(1, plan.count(SiblingAction.KEEP_EXISTING_NEWER))
        val backups = FakeBackups()
        val report = SiblingSavesFolder.apply(plan, r.dest, backups)
        assertEquals(1, report.keptExistingNewer)
        assertTrue(backups.calls.isEmpty())
        assertArrayEquals(byteArrayOf(7), r.dest.read("mGBA/Tetris.srm"))
    }

    @Test fun conflictForGameNotInLibraryIsLeftAlone() {
        val r = rig()
        r.roms.write("GBA/mGBA/Gone.srm", byteArrayOf(1))
        r.dest.write("mGBA/Gone.srm", byteArrayOf(7))
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        assertEquals(1, plan.count(SiblingAction.CONFLICT_NO_GAME))
        val report = SiblingSavesFolder.apply(plan, r.dest, FakeBackups())
        assertEquals(1, report.leftConflicting)
        assertArrayEquals(byteArrayOf(7), r.dest.read("mGBA/Gone.srm"))
    }

    @Test fun sameNameInTwoSystemFoldersCopiesTheFirstAndFlagsTheOther() {
        val r = rig()
        r.roms.write("GB/mGBA/Tetris.srm", byteArrayOf(1))
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(2))
        r.roms.write("GBC/mGBA/Tetris.srm", byteArrayOf(1)) // identical to the first
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        assertEquals(1, plan.count(SiblingAction.COPY_NEW))
        assertEquals(1, plan.count(SiblingAction.DUPLICATE_SOURCE))
        assertEquals(1, plan.count(SiblingAction.SAME))
        val report = SiblingSavesFolder.apply(plan, r.dest, FakeBackups())
        assertEquals(1, report.copied)
        assertEquals(1, report.duplicateSources)
        assertEquals(1, report.alreadyThere)
        assertArrayEquals(byteArrayOf(1), r.dest.read("mGBA/Tetris.srm"))
    }

    @Test fun nothingIsEverDeletedFromEitherSide() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1))
        r.roms.write("GBA/mGBA/Zelda.srm", byteArrayOf(2))
        r.dest.write("mGBA/Zelda.srm", byteArrayOf(7))
        r.dest.write("mGBA/Unrelated.srm", byteArrayOf(8))
        r.roms.setMtime("GBA/mGBA/Zelda.srm", 100_000L)
        r.dest.setMtime("mGBA/Zelda.srm", 1000L)
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        SiblingSavesFolder.apply(plan, r.dest, FakeBackups(BackupOutcome.NothingToBackUp))
        assertEquals(listOf("Tetris.srm", "Zelda.srm"), r.roms.list("GBA/mGBA").map { it.name })
        assertEquals(listOf("Tetris.srm", "Unrelated.srm", "Zelda.srm"), r.dest.list("mGBA").map { it.name })
        assertArrayEquals(byteArrayOf(8), r.dest.read("mGBA/Unrelated.srm"))
    }

    @Test fun oversizeSourceIsUnreadableNotCopied() {
        val r = rig()
        r.roms.write("GBA/mGBA/Big.srm", ByteArray(SaveKinds.MAX_SAVE + 1))
        val plan = SiblingSavesFolder.buildPlan(sources(r), r.dest, index)
        assertEquals(1, plan.count(SiblingAction.UNREADABLE))
        val report = SiblingSavesFolder.apply(plan, r.dest, FakeBackups())
        assertEquals(1, report.unreadable)
        assertFalse(r.dest.exists("mGBA/Big.srm"))
    }

    @Test fun mtimeIsCarriedOverWhenTheStoreCan() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1))
        r.roms.setMtime("GBA/mGBA/Tetris.srm", 4_000_000L)
        SiblingSavesFolder.apply(SiblingSavesFolder.buildPlan(sources(r), r.dest, index), r.dest, FakeBackups())
        assertEquals(4_000_000L, r.dest.stat("mGBA/Tetris.srm")!!.mtime)
    }

    @Test fun secondRunIsAllAlreadyThere() {
        val r = rig()
        r.roms.write("GBA/mGBA/Tetris.srm", byteArrayOf(1))
        SiblingSavesFolder.apply(SiblingSavesFolder.buildPlan(sources(r), r.dest, index), r.dest, FakeBackups())
        val again = SiblingSavesFolder.apply(SiblingSavesFolder.buildPlan(sources(r), r.dest, index), r.dest, FakeBackups())
        assertEquals(1, again.alreadyThere)
        assertEquals(0, again.copied)
    }

    @Test fun summaryText() {
        assertEquals("No saves found next to the ROMs to copy.", SiblingReport(0, 0, 0, 0, 0, 0, 0, 0).summary())
        val text = SiblingReport(3, 2, 1, 0, 0, 0, 0, 1).summary()
        assertTrue(text, text.startsWith("3 copied, 1 replaced after a backup, 2 already there, 1 failed."))
        assertTrue(text.endsWith("Originals were not touched."))
    }
}
