package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SaveNameCleanupTest {
    @get:Rule val tmp = TemporaryFolder()

    private val hashed = "Game [1a2b3c4d]"
    private val game = LibraryGame("content://rom/Game.gba", "Game.gba", "gba", "GBA", "mGBA", hashed)

    private val saves by lazy { FileSaveStore(tmp.newFolder("saves")) }
    private val states by lazy { FileSaveStore(tmp.newFolder("states")) }

    private fun places(g: LibraryGame) = listOf(
        SaveNameCleanup.Place(saves, g.core, false),
        SaveNameCleanup.Place(states, g.core, true),
    )

    private fun fixJson(plain: String = "Game", stale: String = "content://old/Game.gba") =
        """[{"family":"handheld","uri":"${game.uri}","stem":"Game","hashed":"$hashed","plain":"$plain","stale":["$stale"]}]"""

    private val applied = ArrayList<String>()

    private fun cleanup(plan: String = fixJson(), applyReturns: ((String) -> String)? = null) = SaveNameCleanup(
        ::places,
        { plan },
        { json ->
            applied.add(json)
            applyReturns?.invoke(json) ?: SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" }
        },
    )

    private fun put(store: SaveStore, path: String, text: String) { store.write(path, text.toByteArray()) }
    private fun text(store: SaveStore, path: String) = store.read(path)?.let { String(it) }

    @Test fun copiesSavesAndStatesToThePlainNameAndKeepsTheOriginals() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        put(saves, "mGBA/$hashed.rtc", "RTC")
        put(states, "mGBA/$hashed.state.auto", "AUTO")
        put(states, "mGBA/$hashed.state1", "ONE")
        val c = cleanup()
        val preview = c.preview(listOf(game))
        assertEquals(1, preview.ready.size)
        assertEquals(1, preview.forgotten)
        val result = c.execute(preview)
        assertEquals(listOf(game), result.renamed)
        assertEquals("SRAM", text(saves, "mGBA/Game.srm"))
        assertEquals("RTC", text(saves, "mGBA/Game.rtc"))
        assertEquals("AUTO", text(states, "mGBA/Game.state.auto"))
        assertEquals("ONE", text(states, "mGBA/Game.state1"))
        assertEquals("SRAM", text(saves, "mGBA/$hashed.srm"))
        assertEquals("AUTO", text(states, "mGBA/$hashed.state.auto"))
        assertEquals(1, applied.size)
    }

    @Test fun existingPlainFileMeansNeedsYourChoiceAndNothingIsTouched() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(saves, "mGBA/Game.srm", "OTHER")
        val c = cleanup()
        val preview = c.preview(listOf(game))
        assertEquals(1, preview.needsChoice.size)
        assertTrue(preview.ready.isEmpty())
        val result = c.execute(preview)
        assertEquals(listOf(game), result.needsChoice)
        assertTrue(result.renamed.isEmpty())
        assertEquals("OTHER", text(saves, "mGBA/Game.srm"))
        assertTrue(applied.isEmpty())
    }

    @Test fun plainNameCheckIgnoresCaseAndCoversStates() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(states, "mGBA/GAME.state.auto", "THEIRS")
        val preview = cleanup().preview(listOf(game))
        assertEquals(1, preview.needsChoice.size)
    }

    @Test fun anUnrelatedFileDoesNotBlock() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(saves, "mGBA/Game 2.srm", "OTHER")
        put(states, "mGBA/Game.statex", "NOT A STATE")
        assertEquals(1, cleanup().preview(listOf(game)).ready.size)
    }

    @Test fun aGameWithNoFilesStillGetsItsRowFixed() {
        val c = cleanup()
        val result = c.execute(c.preview(listOf(game)))
        assertEquals(listOf(game), result.renamed)
    }

    @Test fun aFailedCopyKeepsTheGameOutOfApply() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        // The store refuses the write: pretend someone created the target meanwhile.
        val racing = object : SaveStore by saves {
            override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean = false
        }
        val c = SaveNameCleanup({ listOf(SaveNameCleanup.Place(racing, it.core, false)) }, { fixJson() }, { applied.add(it); "[]" })
        val result = c.execute(c.preview(listOf(game)))
        assertEquals(listOf(game), result.failed)
        assertTrue(applied.isEmpty())
    }

    @Test fun ifTheNativeApplyDeclinesTheGameIsReportedFailed() {
        val c = cleanup(applyReturns = { "[]" })
        val result = c.execute(c.preview(listOf(game)))
        assertEquals(listOf(game), result.failed)
        assertTrue(result.renamed.isEmpty())
    }

    @Test fun secondRunFindsNothingWhenThePlannerIsEmpty() {
        val c = cleanup(plan = "[]")
        assertTrue(c.preview(listOf(game)).items.isEmpty())
    }

    @Test fun planForAGameNotInTheLibraryOrWithAnotherStemIsIgnored() {
        val other = game.copy(saveStem = "Game")
        assertTrue(cleanup().preview(listOf(other)).items.isEmpty())
        assertTrue(cleanup().preview(emptyList()).items.isEmpty())
    }

    @Test fun badJsonAndUnsafeNamesAreDropped() {
        assertTrue(SaveNameCleanup.parseFixes("nope").isEmpty())
        assertTrue(SaveNameCleanup.parseFixes(fixJson(plain = "../x")).isEmpty())
        assertTrue(SaveNameCleanup.parseFixes(fixJson(plain = hashed)).isEmpty())
    }

    @Test fun libraryJsonUsesThePlainRomStem() {
        val json = SaveNameCleanup.libraryJson(listOf(game))
        assertTrue(json.contains("\"stem\":\"Game\""))
        assertTrue(json.contains("\"core\":\"mGBA\""))
    }

    @Test fun textsMentionTheTitlesAndNeverTheHash() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        val preview = cleanup().preview(listOf(game))
        val text = SaveNameCleanupText.preview(preview)
        assertTrue(text.contains("Game"))
        assertFalse(SaveNameCleanupText.result(SaveNameCleanup.Result(listOf(game), emptyList(), emptyList())).isEmpty())
    }

    // --- review fixes (3.0.19) ---

    private fun familyPlaces(g: LibraryGame) = SaveNameCleanup.familyFolders(g.core).flatMap {
        listOf(SaveNameCleanup.Place(saves, it, false, it), SaveNameCleanup.Place(states, it, true, it))
    }

    private fun familyCleanup(isPlaying: () -> Boolean = { false }, places: (LibraryGame) -> List<SaveNameCleanup.Place>) =
        SaveNameCleanup(places, { fixJson() }, { json ->
            applied.add(json)
            SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" }
        }, isPlaying)

    @Test fun aPlainNameInASiblingCoreFolderBlocksTheGame() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(saves, "Gambatte/Game.srm", "SIBLING")
        val c = familyCleanup(places = ::familyPlaces)
        assertEquals(1, c.preview(listOf(game)).needsChoice.size)
    }

    @Test fun aSiblingCoreStateOrPictureBlocks() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(states, "gpSP/Game.state2.png", "PIC")
        assertEquals(1, familyCleanup(places = ::familyPlaces).preview(listOf(game)).needsChoice.size)
    }

    @Test fun aCoreOutsideTheFamilyDoesNotBlock() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(saves, "Snes9x/Game.srm", "OTHER SYSTEM")
        assertEquals(1, familyCleanup(places = ::familyPlaces).preview(listOf(game)).ready.size)
    }

    @Test fun statePicturesAreCopiedAndBlock() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        put(states, "mGBA/$hashed.state1", "ONE")
        put(states, "mGBA/$hashed.state1.png", "PIC")
        val c = familyCleanup(places = ::familyPlaces)
        val result = c.execute(c.preview(listOf(game)))
        assertEquals(listOf(game), result.renamed)
        assertEquals("PIC", text(states, "mGBA/Game.state1.png"))
        put(states, "mGBA/Game.state.auto.png", "X")
        // a different plain picture now blocks the next run
        assertEquals(1, familyCleanup(places = ::familyPlaces).preview(listOf(game)).needsChoice.size)
    }

    @Test fun anUnlistableFolderBlocksTheGame() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        val broken = object : SaveStore by states {
            override fun list(dir: String): List<SaveStore.Entry> = throw IllegalStateException("SAF revoked")
        }
        val c = familyCleanup { listOf(SaveNameCleanup.Place(saves, "mGBA", false), SaveNameCleanup.Place(broken, "mGBA", true)) }
        val preview = c.preview(listOf(game))
        assertEquals(1, preview.needsChoice.size)
        assertTrue(c.execute(preview).renamed.isEmpty())
        assertTrue(applied.isEmpty())
    }

    @Test fun aPartialCopyIsRecognisedAndTheRetryFinishes() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        put(saves, "mGBA/$hashed.rtc", "RTC")
        put(states, "mGBA/$hashed.state1", "ONE")
        // first run: the states folder refuses writes, saves copy fine
        val flaky = object : SaveStore by states {
            override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean = throw java.io.IOException("full")
        }
        var useFlaky = true
        val c = familyCleanup { listOf(SaveNameCleanup.Place(saves, "mGBA", false), SaveNameCleanup.Place(if (useFlaky) flaky else states, "mGBA", true)) }
        val first = c.execute(c.preview(listOf(game)))
        assertEquals(listOf(game), first.failed)
        assertEquals("SRAM", text(saves, "mGBA/Game.srm"))
        assertTrue(applied.isEmpty())
        // retry: our own copies do not block, the rest is copied
        useFlaky = false
        val again = c.preview(listOf(game))
        assertEquals(1, again.ready.size)
        assertEquals(1, again.ready[0].copies.size)
        assertEquals(listOf(game), c.execute(again).renamed)
        assertEquals("ONE", text(states, "mGBA/Game.state1"))
    }

    @Test fun aPlainFileWithOtherContentStillBlocksAfterAPartialCopy() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        put(saves, "mGBA/Game.srm", "NOT OURS")
        assertEquals(1, familyCleanup(places = ::familyPlaces).preview(listOf(game)).needsChoice.size)
    }

    @Test fun aDeclinedApplyLeavesOnlyRecognisedCopies() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        val c = cleanup(applyReturns = { "[]" })
        assertEquals(listOf(game), c.execute(c.preview(listOf(game))).failed)
        val again = cleanup().preview(listOf(game))
        assertEquals(1, again.ready.size)
        assertTrue(again.ready[0].copies.isEmpty())
    }

    @Test fun aRunningGameCopiesNothing() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        var playing = false
        val c = familyCleanup({ playing }, ::familyPlaces)
        val preview = c.preview(listOf(game))
        playing = true
        val result = c.execute(preview)
        assertTrue(result.gameRunning)
        assertTrue(result.renamed.isEmpty())
        assertEquals(null, text(saves, "mGBA/Game.srm"))
        assertTrue(applied.isEmpty())
        assertTrue(SaveNameCleanupText.result(result).contains("running"))
    }

    @Test fun renamedGamesAreReportedToTheCloudHook() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        val seen = ArrayList<String>()
        val c = SaveNameCleanup(::places, { fixJson() }, { json -> SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" } },
            onRenamed = { g, fix -> seen.add(g.uri + ">" + fix.plain) })
        c.execute(c.preview(listOf(game)))
        assertEquals(listOf("${game.uri}>Game"), seen)
    }

    // --- round 2 ---

    @Test fun aDeclinedApplyThenPlayingDoesNotLeaveTheGameStuck() {
        put(saves, "mGBA/$hashed.srm", "SRAM v1")
        put(states, "mGBA/$hashed.state1", "ONE")
        val journal = MemoryCleanupJournal()
        fun make(applyReturns: String?) = SaveNameCleanup(::places, { fixJson() }, { json ->
            applied.add(json)
            applyReturns ?: SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" }
        }, journal = journal)
        val first = make("[]")
        assertEquals(listOf(game), first.execute(first.preview(listOf(game))).failed) // apply declined
        assertEquals("SRAM v1", text(saves, "mGBA/Game.srm"))
        // the game is played under its hashed name: the leftovers no longer match their twins
        put(saves, "mGBA/$hashed.srm", "SRAM v2 after play")
        put(states, "mGBA/$hashed.state1", "ONE changed")
        val second = make(null)
        val preview = second.preview(listOf(game))
        assertEquals(1, preview.ready.size)
        assertTrue(preview.ready[0].copies.all { it.overwrite })
        assertEquals(listOf(game), second.execute(preview).renamed)
        assertEquals("SRAM v2 after play", text(saves, "mGBA/Game.srm")) // refreshed, never the stale copy
        assertEquals("ONE changed", text(states, "mGBA/Game.state1"))
        assertTrue(journal.load().isEmpty()) // committed: nothing left to track
    }

    @Test fun aShortHalfWrittenLeftoverIsOursAndGetsRefreshed() {
        put(saves, "mGBA/$hashed.srm", "FULL SAVE CONTENT")
        val journal = MemoryCleanupJournal()
        journal.add("|mGBA/Game.srm") // intent written, then the write stopped short
        put(saves, "mGBA/Game.srm", "FULL")
        val c = SaveNameCleanup(::places, { fixJson() }, { json -> SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" } }, journal = journal)
        val preview = c.preview(listOf(game))
        assertEquals(1, preview.ready.size)
        c.execute(preview)
        assertEquals("FULL SAVE CONTENT", text(saves, "mGBA/Game.srm"))
    }

    @Test fun aFileNotInTheJournalStillBlocks() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(saves, "mGBA/Game.srm", "SOMEONE ELSE")
        assertEquals(1, cleanup().preview(listOf(game)).needsChoice.size)
    }

    @Test fun theFileJournalSurvivesARestart() {
        val f = tmp.newFile("journal.txt")
        val a = FileCleanupJournal(f)
        a.add("k1"); a.add("k2")
        assertEquals(setOf("k1", "k2"), FileCleanupJournal(f).load())
        a.remove(listOf("k1"))
        assertEquals(setOf("k2"), FileCleanupJournal(f).load())
    }

    @Test
    fun cleanUpIsRefusedWhileACloudRunIsInProgress() {
        assertNotNull(SaveNameCleanupText.refusal(true))
        assertNull(SaveNameCleanupText.refusal(false))
    }
}
