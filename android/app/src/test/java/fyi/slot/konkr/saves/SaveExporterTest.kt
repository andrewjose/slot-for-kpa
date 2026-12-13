package fyi.slot.konkr.saves

import fyi.slot.konkr.saves.testutil.FakeLocator
import fyi.slot.konkr.saves.testutil.MemorySaveStore
import fyi.slot.konkr.saves.testutil.opener
import fyi.slot.konkr.saves.testutil.testGame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class SaveExporterTest {
    @get:Rule val tmp = TemporaryFolder()

    private val locator = FakeLocator()
    private fun b(seed: Int, n: Int = 40) = ByteArray(n) { (it + seed).toByte() }

    private fun doExport(
        games: List<LibraryGame>,
        loose: List<LooseFolder> = emptyList(),
        states: StateProvider? = null,
        options: ExportOptions = ExportOptions(),
        tsv: String? = "gba\tcontent://x\tA\tA [1a2b3c4d]\n",
    ): Triple<ExportResult, ArchiveContents, ByteArray> {
        val out = ByteArrayOutputStream()
        val result = SaveExporter(
            LibraryIndex(games), locator, { 1_797_156_930_000L }, "3.0.17", "Pixel", { tsv }, loose, states,
        ).export(out, options)
        val zip = out.toByteArray()
        val contents = SaveArchiveReader.inspect(opener(zip), games.map { it.core })
        return Triple(result, contents, zip)
    }

    private fun read(zip: ByteArray, contents: ArchiveContents, path: String): ByteArray? {
        var found: ByteArray? = null
        SaveArchiveReader.readEntries(opener(zip), contents, setOf(path)) { _, d -> found = d }
        return found
    }

    @Test fun bothLayoutsAreExportedUnderTheirCoreFolder() {
        val folderGame = testGame("A.gba", "mGBA")
        val romsGame = testGame("B.gb", "Gambatte", platform = "GB")
        val folderStore = MemorySaveStore(2_000)
        folderStore.put("mGBA/A.srm", b(1), mtime = 1234)
        folderStore.put("mGBA/A.rtc", b(2))
        val romsStore = MemorySaveStore(2_000)
        romsStore.put("GB/Gambatte/B.srm", b(3), mtime = 4321)
        locator.map[folderGame.uri] = SaveLocation(folderStore, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
        locator.map[romsGame.uri] = SaveLocation(romsStore, "GB/Gambatte", tmp.newFolder(), SaveLocationKind.WITH_ROMS)

        val (result, contents, zip) = doExport(listOf(folderGame, romsGame))
        assertEquals(3, result.saves)
        assertEquals(3, result.fromFolder)
        assertEquals(emptyList<RejectedEntry>(), contents.rejected)
        assertEquals(setOf("mGBA/A.srm", "mGBA/A.rtc", "Gambatte/B.srm"), contents.saves.map { it.path }.toSet())
        assertArrayEquals(b(3), read(zip, contents, "Gambatte/B.srm"))
        assertEquals(4321L, contents.saves.first { it.stem == "B" }.mtime)
        assertEquals("GB", contents.saves.first { it.stem == "B" }.platform)
        assertEquals("B.gb", contents.saves.first { it.stem == "B" }.rom)
        assertEquals("2026-12-13T10:15:30Z", contents.manifest.created)
        assertEquals("Pixel", contents.manifest.device)
        assertFalse(contents.manifest.states)
    }

    @Test fun saveNamesTsvIsCopiedAsInformation() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/A.srm", b(1))
        locator.map[g.uri] = SaveLocation(s, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
        val (_, contents, _) = doExport(listOf(g))
        assertEquals("gba\tcontent://x\tA\tA [1a2b3c4d]\n", contents.saveNamesTsv)
        val (_, none, _) = doExport(listOf(g), tsv = null)
        assertEquals("", none.saveNamesTsv)
    }

    @Test fun suffixedStemIsExportedUnderItsSaveStem() {
        val g = testGame("A.gba", "mGBA", stem = "A [1a2b3c4d]")
        val s = MemorySaveStore()
        s.put("mGBA/A [1a2b3c4d].srm", b(1))
        locator.map[g.uri] = SaveLocation(s, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
        val (_, contents, _) = doExport(listOf(g))
        assertEquals(listOf("mGBA/A [1a2b3c4d].srm"), contents.saves.map { it.path })
    }

    @Test fun looseRetroArchSavesAreMatchedToLibraryGames() {
        val g = testGame("Tetris.gba", "mGBA")
        val other = testGame("Metroid.gba", "mGBA")
        val s = MemorySaveStore()
        locator.map[g.uri] = SaveLocation(s, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
        locator.map[other.uri] = SaveLocation(s, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
        val roms = MemorySaveStore()
        roms.put("GBA/Tetris.srm", b(5), mtime = 777)
        roms.put("GBA/Unknown Game.srm", b(6))
        roms.put("GBA/Tetris.state1", b(7))
        roms.put("GBA/Tetris.gba", b(8))

        val (result, contents, zip) = doExport(listOf(g, other), loose = listOf(LooseFolder(roms, "GBA", setOf(g.uri, other.uri))))
        assertEquals(1, result.saves)
        assertEquals(1, result.fromLoose)
        val e = contents.saves.single()
        assertEquals("mGBA/Tetris.srm", e.path)
        assertEquals("loose", e.source)
        assertEquals(777L, e.mtime)
        assertArrayEquals(b(5), read(zip, contents, e.path))
        assertTrue(result.ambiguousLoose.isEmpty())
    }

    @Test fun ambiguousLooseNamesAreReportedNotGuessed() {
        val a = testGame("Tetris.gba", "mGBA")
        val c = testGame("Tetris.nes", "FCEUmm", platform = "NES")
        val s = MemorySaveStore()
        locator.map[a.uri] = SaveLocation(s, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
        locator.map[c.uri] = SaveLocation(s, "FCEUmm", tmp.newFolder(), SaveLocationKind.FOLDER)
        val roms = MemorySaveStore()
        roms.put("Tetris.srm", b(5))
        val (result, contents, _) = doExport(listOf(a, c), loose = listOf(LooseFolder(roms, "", setOf(a.uri, c.uri))))
        assertEquals(0, result.saves)
        assertEquals(listOf("Tetris.srm"), result.ambiguousLoose)
        assertEquals(0, contents.entries.size)
    }

    @Test fun folderBeatsLooseBeatsPrivate() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        val priv = tmp.newFolder()
        locator.map[g.uri] = SaveLocation(s, "mGBA", priv, SaveLocationKind.FOLDER)
        File(priv, "A.srm").writeBytes(b(3))
        File(priv, "A.rtc").writeBytes(b(4))
        val roms = MemorySaveStore()
        roms.put("A.srm", b(2))
        s.put("mGBA/A.srm", b(1))
        val (result, contents, zip) = doExport(listOf(g), loose = listOf(LooseFolder(roms, "", setOf(g.uri))))
        assertArrayEquals(b(1), read(zip, contents, "mGBA/A.srm"))
        assertEquals("folder", contents.saves.first { it.ext == "srm" }.source)
        // the rtc exists only in the private working copy
        assertArrayEquals(b(4), read(zip, contents, "mGBA/A.rtc"))
        assertEquals("private", contents.saves.first { it.ext == "rtc" }.source)
        assertEquals(1, result.fromFolder)
        assertEquals(1, result.fromPrivate)
    }

    @Test fun looseBeatsPrivateWhenTheFolderHasNothing() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        val priv = tmp.newFolder()
        locator.map[g.uri] = SaveLocation(s, "mGBA", priv, SaveLocationKind.FOLDER)
        File(priv, "A.srm").writeBytes(b(3))
        val roms = MemorySaveStore()
        roms.put("A.srm", b(2))
        val (_, contents, zip) = doExport(listOf(g), loose = listOf(LooseFolder(roms, "", setOf(g.uri))))
        assertArrayEquals(b(2), read(zip, contents, "mGBA/A.srm"))
    }

    @Test fun privateOnlyLocationIsTaggedPrivate() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/A.srm", b(1))
        locator.map[g.uri] = SaveLocation(s, "mGBA", tmp.newFolder(), SaveLocationKind.PRIVATE_ONLY)
        val (result, contents, _) = doExport(listOf(g))
        assertEquals("private", contents.saves.single().source)
        assertEquals(1, result.fromPrivate)
    }

    @Test fun extraFilesOfTheCoreAreExported() {
        val g = testGame("Fight.neo", "Geolith", platform = "NEOGEO")
        val s = MemorySaveStore()
        s.put("Geolith/Fight.nv", b(1))
        s.put("Geolith/Fight.mcr", b(2))
        s.put("Geolith/Fight.srm", b(3))
        s.put("Geolith/Fight.state1", b(4))
        locator.map[g.uri] = SaveLocation(s, "Geolith", tmp.newFolder(), SaveLocationKind.FOLDER)
        val (_, contents, _) = doExport(listOf(g))
        assertEquals(setOf("srm", "nv", "mcr"), contents.saves.map { it.ext }.toSet())
    }

    @Test fun statesAreExcludedByDefaultAndIncludedOnRequest() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/A.srm", b(1))
        s.put("mGBA/A.state.auto", b(2))
        locator.map[g.uri] = SaveLocation(s, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
        var asked = 0
        val provider = StateProvider {
            asked++
            listOf(StateData("A.state.auto", b(9, 5000), 1), StateData("A.state1", b(8, 3000), 2))
        }
        val (r1, c1, _) = doExport(listOf(g), states = provider)
        assertEquals(0, asked)
        assertEquals(0, r1.states)
        assertEquals(0, c1.states.size)
        assertFalse(c1.manifest.states)

        val (r2, c2, zip) = doExport(listOf(g), states = provider, options = ExportOptions(includeStates = true))
        assertEquals(2, r2.states)
        assertEquals(1, r2.saves)
        assertTrue(c2.manifest.states)
        assertEquals(setOf("states/mGBA/A.state.auto", "states/mGBA/A.state1"), c2.states.map { it.path }.toSet())
        assertArrayEquals(b(8, 3000), read(zip, c2, "states/mGBA/A.state1"))
    }

    @Test fun includeStatesWithoutAProviderStaysOff() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/A.srm", b(1))
        locator.map[g.uri] = SaveLocation(s, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
        val (_, c, _) = doExport(listOf(g), options = ExportOptions(includeStates = true))
        assertFalse(c.manifest.states)
    }

    @Test fun emptyTooBigAndMissingLocationAreSkippedWithWarnings() {
        val ok = testGame("Ok.gba", "mGBA")
        val big = testGame("Big.gba", "mGBA")
        val empty = testGame("Empty.gba", "mGBA")
        val lost = testGame("Lost.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/Ok.srm", b(1))
        s.put("mGBA/Big.srm", ByteArray(SaveKinds.MAX_SAVE + 1))
        s.put("mGBA/Empty.srm", ByteArray(0))
        for (g in listOf(ok, big, empty)) {
            locator.map[g.uri] = SaveLocation(s, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
        }
        val (result, contents, _) = doExport(listOf(ok, big, empty, lost))
        assertEquals(listOf("mGBA/Ok.srm"), contents.saves.map { it.path })
        assertTrue(result.warnings.any { it.contains("Big.srm") })
        assertTrue(result.warnings.any { it.contains("Lost") })
    }

    @Test fun exportChangesNothingAndNeverDeletes() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/A.srm", b(1))
        val priv = tmp.newFolder()
        File(priv, "A.rtc").writeBytes(b(2))
        locator.map[g.uri] = SaveLocation(s, "mGBA", priv, SaveLocationKind.FOLDER)
        doExport(listOf(g))
        assertTrue(s.writes.isEmpty())
        assertTrue(s.deleted.isEmpty())
        assertEquals(listOf("mGBA/A.srm"), s.paths())
        assertArrayEquals(b(2), File(priv, "A.rtc").readBytes())
    }
}
