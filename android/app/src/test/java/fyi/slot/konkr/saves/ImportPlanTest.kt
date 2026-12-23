package fyi.slot.konkr.saves

import fyi.slot.konkr.saves.testutil.FakeLocator
import fyi.slot.konkr.saves.testutil.MemorySaveStore
import fyi.slot.konkr.saves.testutil.opener
import fyi.slot.konkr.saves.testutil.testGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class ImportPlanTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Spec(
        val core: String, val stem: String, val ext: String, val bytes: ByteArray, val mtime: Long,
        val platform: String = "GBA",
    )

    private fun spec(core: String, stem: String, ext: String, seed: Int, mtime: Long, platform: String = "GBA") =
        Spec(core, stem, ext, ByteArray(32) { (it + seed).toByte() }, mtime, platform)

    private fun archive(specs: List<Spec>, saveNames: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        val w = SaveArchiveWriter(out)
        w.addSaveNames(saveNames)
        for (s in specs) w.addSave(SaveKey(s.core, s.stem, s.ext), s.bytes, s.mtime, "folder", s.platform, "${s.stem}.gba")
        w.finish("t", "v", "d", false)
        return out.toByteArray()
    }

    private val store = MemorySaveStore(now = 5_000)
    private val locator = FakeLocator()

    private fun place(game: LibraryGame, coreDir: String = game.core, kind: SaveLocationKind = SaveLocationKind.FOLDER) {
        locator.map[game.uri] = SaveLocation(store, coreDir, tmp.newFolder(), kind)
    }

    private fun plan(zip: ByteArray, games: List<LibraryGame>): ImportPlan {
        val index = LibraryIndex(games)
        val contents = SaveArchiveReader.inspect(opener(zip), games.map { it.core })
        return ImportPlanner(index, locator).plan(contents)
    }

    @Test fun policyMatrixOverFiveClasses() {
        val gNew = testGame("New.gba", "mGBA")
        val gSame = testGame("Same.gba", "mGBA")
        val gNewer = testGame("Newer.gba", "mGBA")
        val gOlder = testGame("Older.gba", "mGBA")
        val games = listOf(gNew, gSame, gNewer, gOlder)
        games.forEach { place(it) }
        val sameBytes = ByteArray(32) { (it + 2).toByte() }
        store.put("mGBA/Same.srm", sameBytes, mtime = 9_999_000)
        store.put("mGBA/Newer.srm", ByteArray(32) { 77 }, mtime = 100_000)
        store.put("mGBA/Older.srm", ByteArray(32) { 88 }, mtime = 900_000)

        val zip = archive(
            listOf(
                spec("mGBA", "New", "srm", 1, 500_000),
                spec("mGBA", "Same", "srm", 2, 500_000),
                spec("mGBA", "Newer", "srm", 3, 500_000),
                spec("mGBA", "Older", "srm", 4, 500_000),
                spec("mGBA", "Nobody", "srm", 5, 500_000),
            ),
        )
        val p = plan(zip, games)
        fun cls(stem: String) = p.items.first { it.entry.stem == stem }.cls
        assertEquals(ImportClass.NEW, cls("New"))
        assertEquals(ImportClass.SAME, cls("Same"))
        assertEquals(ImportClass.NEWER, cls("Newer"))
        assertEquals(ImportClass.OLDER, cls("Older"))
        assertEquals(ImportClass.NO_GAME, cls("Nobody"))
        assertEquals("1 new, 1 newer (will overwrite), 1 older (skip), 1 same, 1 no matching game", p.summary())

        fun writes(policy: ConflictPolicy) = p.itemsToWrite(policy).map { it.entry.stem }.toSet()
        assertEquals(setOf("New"), writes(ConflictPolicy.SKIP))
        assertEquals(setOf("New", "Newer"), writes(ConflictPolicy.OVERWRITE_OLDER))
        assertEquals(setOf("New", "Newer", "Older"), writes(ConflictPolicy.OVERWRITE_ALL))
        assertEquals(ConflictPolicy.OVERWRITE_OLDER, ConflictPolicy.DEFAULT)
        // SAME and NO_GAME are never written under any policy
        for (policy in ConflictPolicy.values()) {
            assertFalse(writes(policy).contains("Same"))
            assertFalse(writes(policy).contains("Nobody"))
        }
    }

    // 2b: a date alone never replaces a save.

    private val hour = 3_600_000L
    private val base = 1_800_000_000_000L

    private fun save(seed: Int, size: Int = 2_048) = ByteArray(size) { (it * 7 + seed).toByte() }

    /** One game whose save is [old] at [oldTime]; the archive brings [new] at [newTime]. */
    private fun compare(old: ByteArray, oldTime: Long, new: ByteArray, newTime: Long, ext: String = "srm"): ImportPlan {
        val g = testGame("G.gba", "mGBA")
        place(g)
        store.put("mGBA/G.$ext", old, mtime = oldTime)
        return plan(archive(listOf(Spec("mGBA", "G", ext, new, newTime))), listOf(g))
    }

    private fun assertKept(p: ImportPlan, note: String) {
        val item = p.items.single()
        assertEquals(ImportClass.DIFFERENT, item.cls)
        assertEquals(note, item.note)
        assertTrue(p.itemsToWrite(ConflictPolicy.SKIP).isEmpty())
        assertTrue(p.itemsToWrite(ConflictPolicy.OVERWRITE_OLDER).isEmpty())
        assertEquals(1, p.itemsToWrite(ConflictPolicy.OVERWRITE_ALL).size)
    }

    @Test fun aCleanCopyAnHourNewerIsNewer() {
        assertEquals(ImportClass.NEWER, compare(save(1), base, save(2), base + hour).items.single().cls)
    }

    @Test fun exactlyTheMarginIsEnough() {
        assertEquals(ImportClass.NEWER, compare(save(1), base, save(2), base + 120_000).items.single().cls)
    }

    @Test fun justUnderTheMarginIsDifferent() {
        assertKept(compare(save(1), base, save(2), base + 119_999), "dates too close")
    }

    @Test fun equalTimesAreDifferent() {
        assertKept(compare(save(1), base, save(2), base), "dates too close")
    }

    @Test fun aLittleOlderIsDifferentAndMuchOlderIsOlder() {
        assertKept(compare(save(1), base, save(2), base - 60_000), "dates too close")
        assertEquals(ImportClass.OLDER, compare(save(1), base, save(2), base - hour).items.single().cls)
    }

    @Test fun anArchiveWithoutADateIsDifferent() {
        assertKept(compare(save(1), base, save(2), 0), "date unknown")
    }

    @Test fun aSaveWithoutADateIsDifferent() {
        assertKept(compare(save(1), 0, save(2), base), "date unknown")
    }

    @Test fun aBlankCopyIsDifferent() {
        assertKept(compare(save(1), base, ByteArray(2_048) { -1 }, base + hour), "file looks blank")
    }

    @Test fun aShrunkenCopyIsDifferent() {
        assertKept(compare(save(1), base, save(2, 512), base + hour, "rtc"), "file is much smaller")
    }

    @Test fun aSizeChangeOfTheMainSaveIsDifferent() {
        assertKept(compare(save(1), base, save(2, 4_096), base + hour), "size differs")
    }

    @Test fun aClockIsNotPutBesideASaveThatIsKept() {
        val g = testGame("G.gb", "Gambatte", platform = "GB")
        place(g)
        store.put("Gambatte/G.srm", save(1), mtime = base)
        for (withClock in listOf(false, true)) {
            if (withClock) store.put("Gambatte/G.rtc", save(3, 64), mtime = base)
            fun of(saveTime: Long) = plan(archive(listOf(
                Spec("Gambatte", "G", "srm", save(2), saveTime, platform = "GB"),
                Spec("Gambatte", "G", "rtc", save(4, 64), base + hour, platform = "GB"),
            )), listOf(g))
            for (kept in listOf(base, base - hour)) {
                val p = of(kept)
                assertEquals(ImportClass.DIFFERENT, p.items.single { it.key?.ext == "rtc" }.cls)
                assertTrue(p.itemsToWrite(ConflictPolicy.OVERWRITE_OLDER).isEmpty())
                assertEquals(2, p.itemsToWrite(ConflictPolicy.OVERWRITE_ALL).size)
            }
            assertEquals(2, of(base + hour).itemsToWrite(ConflictPolicy.OVERWRITE_OLDER).size)
        }
    }

    @Test fun aSaveTooLargeToBackUpIsNeverReplaced() {
        val g = testGame("G.gba", "mGBA")
        val priv = tmp.newFolder()
        locator.map[g.uri] = SaveLocation(store, "mGBA", priv, SaveLocationKind.FOLDER)
        File(priv, "G.srm").apply {
            writeBytes(ByteArray(SaveKinds.MAX_SAVE + 1))
            setLastModified(base)
        }
        for (time in listOf(base + hour, base - hour, 0L)) {
            val p = plan(archive(listOf(Spec("mGBA", "G", "srm", save(2), time))), listOf(g))
            assertEquals(ImportClass.DIFFERENT, p.items.single().cls)
            assertEquals("the save here is too large to back up, so it is never replaced", p.items.single().note)
            for (policy in ConflictPolicy.entries) assertTrue(p.itemsToWrite(policy).isEmpty())
        }
    }

    @Test fun differentFilesAreNamedWithBothSizesAndDates() {
        val p = compare(save(1), base, save(2, 4_096), base + hour)
        assertTrue(p.summary().endsWith("1 different (kept; choose Overwrite all to replace)"))
        assertEquals(
            listOf("G (.srm, size differs): file 4096 B 2027-01-15 09:00, here 2048 B 2027-01-15 08:00"),
            p.differentLines(java.util.TimeZone.getTimeZone("UTC")),
        )
    }

    @Test fun suffixedStemMapsBackThroughSaveNamesTsv() {
        // The other device kept two "Tetris" ROMs apart: this one's save was "Tetris [1a2b3c4d]".
        val local = testGame("Tetris.gba", "mGBA")
        place(local)
        val tsv = "gba\tcontent://other/Tetris.gba\tTetris\tTetris [1a2b3c4d]\n"
        val p = plan(archive(listOf(spec("mGBA", "Tetris [1a2b3c4d]", "srm", 1, 10)), tsv), listOf(local))
        val item = p.items.single()
        assertEquals(ImportClass.NEW, item.cls)
        assertEquals(local, item.game)
        assertEquals(SaveKey("mGBA", "Tetris", "srm"), item.key)
    }

    @Test fun plainEntryGoesToTheLocalSuffixedGameThroughTheRomName() {
        val local = testGame("Tetris.gba", "mGBA", stem = "Tetris [1a2b3c4d]")
        place(local)
        val p = plan(archive(listOf(spec("mGBA", "Tetris", "srm", 1, 10))), listOf(local))
        assertEquals(local, p.items.single().game)
        assertEquals(SaveKey("mGBA", "Tetris [1a2b3c4d]", "srm"), p.items.single().key)
    }

    @Test fun stemMatchIsCaseInsensitiveAndAcrossCoresWhenUnique() {
        val g = testGame("Pokemon Red.gb", "mGBA", platform = "GB")
        place(g)
        val p = plan(archive(listOf(spec("Gambatte", "pokemon red", "srm", 1, 10, platform = "GB"))), listOf(g))
        // "Gambatte" is not a library core, but the reader's known set here is built from the games only,
        // so the entry is rejected; widen the known set the way the importer does.
        assertEquals(0, p.items.size)
        val index = LibraryIndex(listOf(g))
        val contents = SaveArchiveReader.inspect(
            opener(archive(listOf(spec("Gambatte", "pokemon red", "srm", 1, 10, platform = "GB")))), listOf("mGBA", "Gambatte"),
        )
        val p2 = ImportPlanner(index, locator).plan(contents)
        assertEquals(g, p2.items.single().game)
        assertEquals(ImportClass.NEW, p2.items.single().cls)
    }

    @Test fun ambiguousNamesAreFlaggedNotGuessed() {
        // Two Game Boy games that still have coded names: the plain one could be either's save.
        val a = testGame("Tetris.gb", "mGBA", stem = "Tetris [11111111]", platform = "GB")
        val b = testGame("Tetris.gbc", "mGBA", stem = "Tetris [22222222]", platform = "GBC", uri = "content://roms/other/Tetris.gbc")
        place(a)
        place(b)
        val contents = SaveArchiveReader.inspect(
            opener(archive(listOf(spec("Gambatte", "Tetris", "srm", 1, 10, platform = "GB")))),
            listOf("mGBA", "FCEUmm", "Gambatte"),
        )
        val p = ImportPlanner(LibraryIndex(listOf(a, b)), locator).plan(contents)
        val item = p.items.single()
        assertEquals(ImportClass.NO_GAME, item.cls)
        assertTrue(item.ambiguous)
        assertEquals(setOf(a, b), item.candidates.toSet())
        assertNull(item.game)
        assertEquals(1, p.ambiguousItems.size)
        assertTrue(p.itemsToWrite(ConflictPolicy.OVERWRITE_ALL).isEmpty())
        // With one save name they are one game.
        val copies = listOf(a, b).map { it.copy(saveStem = "Tetris") }
        assertEquals(copies[0], ImportPlanner(LibraryIndex(copies), locator).plan(contents).items.single().game)
    }

    // Review M4: a name-only match never crosses systems.

    @Test fun aSaveOfAnotherSystemDoesNotGoIntoASameNamedGame() {
        val nes = testGame("Tetris.nes", "FCEUmm", platform = "NES")
        place(nes)
        val contents = SaveArchiveReader.inspect(
            opener(archive(listOf(spec("Gambatte", "Tetris", "srm", 1, 10, platform = "GB")))),
            listOf("FCEUmm", "Gambatte"),
        )
        val p = ImportPlanner(LibraryIndex(listOf(nes)), locator).plan(contents)
        val item = p.items.single()
        assertEquals(ImportClass.NO_GAME, item.cls)
        assertNull(item.game)
        assertFalse(item.ambiguous)
        assertTrue(p.itemsToWrite(ConflictPolicy.OVERWRITE_ALL).isEmpty())
    }

    @Test fun theOtherSystemsGameIsNotCountedAsACandidate() {
        // NES Tetris and GB Tetris share the name: Gambatte's save is the Game Boy game's.
        val nes = testGame("Tetris.nes", "FCEUmm", platform = "NES")
        val gb = testGame("Tetris.gb", "mGBA", platform = "GB")
        place(nes)
        place(gb)
        val contents = SaveArchiveReader.inspect(
            opener(archive(listOf(spec("Gambatte", "Tetris", "srm", 1, 10, platform = "GB")))),
            listOf("FCEUmm", "mGBA", "Gambatte"),
        )
        val item = ImportPlanner(LibraryIndex(listOf(nes, gb)), locator).plan(contents).items.single()
        assertEquals(gb, item.game)
        assertEquals(ImportClass.NEW, item.cls)
    }

    @Test fun theManifestPlatformAlsoLetsAMatchThrough() {
        // A core folder this build does not list for the platform, but the manifest says GBA.
        val g = testGame("Game.gba", "mGBA")
        place(g)
        val contents = SaveArchiveReader.inspect(
            opener(archive(listOf(spec("VBA-M", "Game", "srm", 1, 10, platform = "GBA")))),
            listOf("mGBA", "VBA-M"),
        )
        assertEquals(g, ImportPlanner(LibraryIndex(listOf(g)), locator).plan(contents).items.single().game)
        val other = SaveArchiveReader.inspect(
            opener(archive(listOf(spec("VBA-M", "Game", "srm", 1, 10, platform = "SNES")))),
            listOf("mGBA", "VBA-M"),
        )
        assertNull(ImportPlanner(LibraryIndex(listOf(g)), locator).plan(other).items.single().game)
    }

    @Test fun sameCoreBreaksATie() {
        val a = testGame("Tetris.gba", "mGBA")
        val b = testGame("Tetris.nes", "FCEUmm", platform = "NES")
        place(a)
        place(b)
        // exact (core, stem) match wins directly
        val p = plan(archive(listOf(spec("FCEUmm", "Tetris", "srm", 1, 10, platform = "NES"))), listOf(a, b))
        assertEquals(b, p.items.single().game)
    }

    // Review L4: the manifest's platform is checked before the core (mGBA runs GB and GBA).

    @Test fun aGameBoySaveOnMgbaNeverGoesIntoTheGbaGameOfThatName() {
        val gba = testGame("Tetris.gba", "mGBA")
        place(gba)
        val p = plan(archive(listOf(spec("mGBA", "Tetris", "srm", 1, 10, platform = "GB"))), listOf(gba))
        assertNull(p.items.single().game)
        assertEquals(ImportClass.NO_GAME, p.items.single().cls)
    }

    @Test fun gameBoyAndGameBoyColorCountAsOneSystem() {
        val gb = testGame("Tetris.gb", "mGBA", platform = "GB")
        place(gb)
        val p = plan(archive(listOf(spec("mGBA", "Tetris", "srm", 1, 10, platform = "GBC"))), listOf(gb))
        assertEquals(gb, p.items.single().game)
    }

    @Test fun extensionTheCoreDoesNotUseHasNoGame() {
        val g = testGame("Game.gba", "mGBA")
        place(g)
        val p = plan(archive(listOf(spec("mGBA", "Game", "nv", 1, 10))), listOf(g))
        assertEquals(ImportClass.NO_GAME, p.items.single().cls)
        assertTrue(p.items.single().note.contains("nv"))
    }

    @Test fun twoEntriesForOneDestinationOnlyFirstIsKept() {
        val g = testGame("Game.gba", "mGBA")
        place(g)
        val zip = archive(
            listOf(
                spec("Gambatte", "Game", "srm", 1, 10),
                spec("mGBA", "Game", "srm", 2, 10),
            ),
        )
        val contents = SaveArchiveReader.inspect(opener(zip), listOf("mGBA", "Gambatte"))
        val p = ImportPlanner(LibraryIndex(listOf(g)), locator).plan(contents)
        val kept = p.items.filter { it.cls != ImportClass.NO_GAME }
        assertEquals(1, kept.size)
        assertEquals("mGBA/Game.srm", kept[0].entry.path) // the game's own core folder wins
    }

    @Test fun gameWithoutALocationIsNoGame() {
        val g = testGame("Game.gba", "mGBA")
        val p = plan(archive(listOf(spec("mGBA", "Game", "srm", 1, 10))), listOf(g))
        assertEquals(ImportClass.NO_GAME, p.items.single().cls)
        assertTrue(p.items.single().note.contains("no save location"))
    }

    @Test fun destinationIsTheCurrentLocationNotTheExportersFolder() {
        val g = testGame("Game.gba", "mGBA")
        place(g, coreDir = "GBA/mGBA", kind = SaveLocationKind.WITH_ROMS)
        store.put("GBA/mGBA/Game.srm", ByteArray(32) { 1 }, mtime = 50_000)
        val p = plan(archive(listOf(spec("mGBA", "Game", "srm", 9, 500_000))), listOf(g))
        assertEquals(ImportClass.NEWER, p.items.single().cls)
    }

    @Test fun privateWorkingCopyCountsWhenTheFolderHasNone() {
        val g = testGame("Game.gba", "mGBA")
        val priv = tmp.newFolder()
        locator.map[g.uri] = SaveLocation(store, "mGBA", priv, SaveLocationKind.FOLDER)
        val bytes = ByteArray(32) { (it + 9).toByte() }
        File(priv, "Game.srm").writeBytes(bytes)
        val p = plan(archive(listOf(spec("mGBA", "Game", "srm", 9, 500_000))), listOf(g))
        assertEquals(ImportClass.SAME, p.items.single().cls)
    }

    @Test fun statesAreCountedAndNeverPlanned() {
        val g = testGame("Game.gba", "mGBA")
        place(g)
        val out = ByteArrayOutputStream()
        val w = SaveArchiveWriter(out)
        w.addSave(SaveKey("mGBA", "Game", "srm"), ByteArray(8) { 1 }, 1, "folder", "GBA", "Game.gba")
        w.addState("mGBA", "Game.state.auto", ByteArray(8) { 2 }, 1, "GBA", "Game.gba")
        w.finish("t", "v", "d", true)
        val p = plan(out.toByteArray(), listOf(g))
        assertEquals(1, p.items.size)
        assertEquals(1, p.statesIgnored)
        assertNotNull(p.items.single().game)
    }
}
