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

    private fun fixJson(plain: String = "Game", rowUri: String = game.uri, taken: Boolean = false) =
        """[{"family":"handheld","uri":"${game.uri}","stem":"Game","hashed":"$hashed","plain":"$plain","row_uri":"$rowUri","taken":$taken}]"""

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
        val full = "FULL SAVE CONTENT".toByteArray()
        journal.put(SaveNameCleanup.Place(saves, "mGBA", false).key("Game.srm"), JournalEntry(full.size.toLong(), sha256Hex(full))) // intent written, then the write stopped short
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
        a.put("k1", JournalEntry(4, "aa")); a.put("k2", JournalEntry(5, "bb"))
        assertEquals(mapOf("k1" to JournalEntry(4, "aa"), "k2" to JournalEntry(5, "bb")), FileCleanupJournal(f).load())
        a.remove(listOf("k1"))
        assertEquals(mapOf("k2" to JournalEntry(5, "bb")), FileCleanupJournal(f).load())
    }

    @Test
    fun cleanUpIsRefusedWhileACloudRunIsInProgress() {
        assertNotNull(SaveNameCleanupText.refusal(true))
        assertNull(SaveNameCleanupText.refusal(false))
        assertEquals("before the update's own renaming", SaveNameCleanupText.NAMES_PENDING, SaveNameCleanupText.refusal(true, namesPending = true))
    }

    // --- round 3 ---

    private fun applyAll(json: String) = SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" }

    @Test fun aFileTheGameWroteAfterTheRenameIsNeverOverwrittenByALaterHack() {
        put(saves, "mGBA/$hashed.srm", "SRAM v1")
        val journal = MemoryCleanupJournal()
        fun make(g: String, plain: String, applyOk: Boolean) = SaveNameCleanup(::places,
            { """[{"family":"handheld","uri":"${game.uri}","stem":"Game","hashed":"$g","plain":"$plain","stale":[]}]""" },
            { json -> if (applyOk) applyAll(json) else "[]" }, journal = journal)
        val g1 = LibraryGame(game.uri, "Game.gba", "gba", "GBA", "mGBA", hashed)
        val run1 = make(hashed, "Game", false)
        run1.execute(run1.preview(listOf(g1)))                 // copied, apply declined: a journalled leftover
        val run2 = make(hashed, "Game", true)
        assertEquals(listOf(g1), run2.execute(run2.preview(listOf(g1))).renamed) // rename commits
        assertTrue(journal.load().isEmpty())                   // no key survives the rename
        put(saves, "mGBA/Game.srm", "PROGRESS the game wrote")
        // the original ROM goes away, a hack of the same name arrives under another hashed name
        val hack = LibraryGame("content://rom/Game-hack.gba", "Game.gba", "gba", "GBA", "mGBA", "Game [abcd]")
        put(saves, "mGBA/Game [abcd].srm", "HACK SAVE")
        val run3 = SaveNameCleanup(::places,
            { """[{"family":"handheld","uri":"${hack.uri}","stem":"Game","hashed":"Game [abcd]","plain":"Game","stale":[]}]""" },
            ::applyAll, journal = journal)
        val preview = run3.preview(listOf(hack))
        assertEquals(1, preview.needsChoice.size)
        run3.execute(preview)
        assertEquals("PROGRESS the game wrote", text(saves, "mGBA/Game.srm"))
    }

    @Test fun aLeftoverIsRefreshedOnlyWhileItStillHoldsWhatWeWrote() {
        put(saves, "mGBA/$hashed.srm", "SRAM v1")
        val journal = MemoryCleanupJournal()
        val c1 = SaveNameCleanup(::places, { fixJson() }, { "[]" }, journal = journal)
        c1.execute(c1.preview(listOf(game)))
        assertEquals(1, journal.load().size)
        put(saves, "mGBA/Game.srm", "SRAM v1 + the game's own progress") // written by something else
        val c2 = SaveNameCleanup(::places, { fixJson() }, ::applyAll, journal = journal)
        assertEquals(1, c2.preview(listOf(game)).needsChoice.size)
        // and a check at write time: the file changes between preview and execute
        put(saves, "mGBA/Game.srm", "SRAM v1")
        put(saves, "mGBA/$hashed.srm", "SRAM v2") // the game was played under the hashed name meanwhile
        val preview = c2.preview(listOf(game))
        assertEquals(1, preview.ready.size)
        assertTrue(preview.ready[0].copies.all { it.overwrite })
        put(saves, "mGBA/Game.srm", "changed after the preview")
        assertEquals(listOf(game), c2.execute(preview).failed)
        assertEquals("changed after the preview", text(saves, "mGBA/Game.srm"))
    }

    @Test fun aJournalKeyOfAnotherFolderDoesNotMakeTheNewChosenFolderOurs() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        val journal = MemoryCleanupJournal()
        val c1 = SaveNameCleanup(::places, { fixJson() }, { "[]" }, journal = journal)
        c1.execute(c1.preview(listOf(game)))
        assertEquals(1, journal.load().size)
        // the chosen save folder is now another one that holds a file of the same name and content as before
        val saves2 = FileSaveStore(tmp.newFolder("saves2"))
        put(saves2, "mGBA/$hashed.srm", "SRAM")
        put(saves2, "mGBA/Game.srm", "A FILE OF THE PLAYER")
        val c2 = SaveNameCleanup({ g -> listOf(SaveNameCleanup.Place(saves2, g.core, false, null, "saves-chosen"), SaveNameCleanup.Place(states, g.core, true)) },
            { fixJson() }, ::applyAll, journal = journal)
        assertEquals(1, c2.preview(listOf(game)).needsChoice.size)
    }

    @Test fun aWriteThatThrowsLeavesNoJournalKeyAndFailsTheGameWithoutThrowing() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        val boom = object : SaveStore by saves {
            override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean = throw java.io.IOException("provider died")
        }
        val journal = MemoryCleanupJournal()
        val c = SaveNameCleanup({ g -> listOf(SaveNameCleanup.Place(boom, g.core, false), SaveNameCleanup.Place(states, g.core, true)) },
            { fixJson() }, ::applyAll, journal = journal)
        val result = c.execute(c.preview(listOf(game)))
        assertEquals(listOf(game), result.failed)
        assertTrue(journal.load().isEmpty())
    }

    @Test fun anApplyThatThrowsFailsTheGamesWithoutThrowing() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        val c = SaveNameCleanup(::places, { fixJson() }, { throw IllegalStateException("jni") })
        assertEquals(listOf(game), c.execute(c.preview(listOf(game))).failed)
    }

    // --- round 4 ---

    @Test fun aHashedFileThatAppearsAfterThePreviewFailsTheGameInsteadOfRenamingWithoutIt() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        val c = cleanup()
        val preview = c.preview(listOf(game))
        assertEquals(1, preview.ready.size)
        put(states, "mGBA/$hashed.state1", "PULLED STATE") // a state pulled by a sync meanwhile
        val result = c.execute(preview)
        assertEquals(listOf(game), result.failed)
        assertTrue(result.renamed.isEmpty())
        assertTrue(applied.isEmpty())
        // a second preview now includes it and the run goes through
        val again = c.execute(c.preview(listOf(game)))
        assertEquals(listOf(game), again.renamed)
        assertEquals("PULLED STATE", text(states, "mGBA/Game.state1"))
    }

    @Test fun aHashedFileThatChangesAfterThePreviewDoesNotLetTheStalePlainCopyBeRenamed() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        put(saves, "mGBA/Game.srm", "SRAM") // an identical twin: "ours", nothing to copy
        val c = cleanup()
        val preview = c.preview(listOf(game))
        assertTrue(preview.ready[0].copies.isEmpty())
        put(saves, "mGBA/$hashed.srm", "SRAM played since") // newer than the plain one
        val result = c.execute(preview)
        assertEquals(listOf(game), result.failed)
        assertTrue(applied.isEmpty())
        assertEquals("SRAM", text(saves, "mGBA/Game.srm"))
    }

    private class FailingOverwrite(val inner: SaveStore, val partial: Boolean) : SaveStore by inner {
        override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean {
            if (createOnly) return inner.write(path, bytes, createOnly)
            if (partial) inner.write(path, bytes.copyOf(bytes.size / 2), false)
            return false
        }
    }

    private fun journalOver(run1Applies: Boolean, journal: MemoryCleanupJournal, store: SaveStore) = SaveNameCleanup(
        { g -> listOf(SaveNameCleanup.Place(store, g.core, false), SaveNameCleanup.Place(states, g.core, true)) },
        { fixJson() }, { json -> if (run1Applies) applyAll(json) else "[]" }, journal = journal)

    @Test fun anOverwriteThatFailsBeforeTouchingTheFileKeepsTheOldJournalEntry() {
        put(saves, "mGBA/$hashed.srm", "SRAM v1")
        val journal = MemoryCleanupJournal()
        val c1 = journalOver(false, journal, saves)
        c1.execute(c1.preview(listOf(game)))
        put(saves, "mGBA/$hashed.srm", "SRAM v2 after play")
        val c2 = journalOver(true, journal, FailingOverwrite(saves, partial = false))
        assertEquals(listOf(game), c2.execute(c2.preview(listOf(game))).failed)
        assertEquals("SRAM v1", text(saves, "mGBA/Game.srm"))
        assertEquals(1, journal.load().size) // still ours: the next run refreshes it
        val c3 = journalOver(true, journal, saves)
        assertEquals(listOf(game), c3.execute(c3.preview(listOf(game))).renamed)
        assertEquals("SRAM v2 after play", text(saves, "mGBA/Game.srm"))
    }

    @Test fun anOverwriteThatStopsShortKeepsTheNewEntryWhileTheTwinCanProveIt() {
        put(saves, "mGBA/$hashed.srm", "SRAM v1")
        val journal = MemoryCleanupJournal()
        val c1 = journalOver(false, journal, saves)
        c1.execute(c1.preview(listOf(game)))
        put(saves, "mGBA/$hashed.srm", "SRAM v2 after play")
        val c2 = journalOver(true, journal, FailingOverwrite(saves, partial = true))
        assertEquals(listOf(game), c2.execute(c2.preview(listOf(game))).failed)
        assertEquals(1, journal.load().size)
        val c3 = journalOver(true, journal, saves)
        assertEquals(1, c3.preview(listOf(game)).ready.size) // the short file is recognised, not blocking
        assertEquals(listOf(game), c3.execute(c3.preview(listOf(game))).renamed)
        assertEquals("SRAM v2 after play", text(saves, "mGBA/Game.srm"))
    }

    @Test fun anApplyThatThrowsStillTellsTheCloudBookkeepingAboutEveryFixedGame() {
        put(saves, "mGBA/$hashed.srm", "SRAM")
        val seen = ArrayList<String>()
        val c = SaveNameCleanup(::places, { fixJson() }, { throw IllegalStateException("after the tsv was written") },
            onRenamed = { g, _ -> seen.add(g.uri) })
        assertEquals(listOf(game), c.execute(c.preview(listOf(game))).failed)
        assertEquals(listOf(game.uri), seen)
    }

    @Test fun aCrashBetweenTheJournalAndTheOverwriteLeavesTheOldFileStillOurs() {
        put(saves, "mGBA/$hashed.srm", "SRAM v1")
        val journal = MemoryCleanupJournal()
        val c1 = journalOver(false, journal, saves)
        c1.execute(c1.preview(listOf(game)))
        put(saves, "mGBA/$hashed.srm", "SRAM v2 after play")
        // the process dies right after the journal got the new entry and before the file was replaced
        val crashing = object : SaveStore by saves {
            override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean = throw Error("process killed")
        }
        val c2 = journalOver(true, journal, crashing)
        try { c2.execute(c2.preview(listOf(game))) } catch (e: Error) { /* the "crash" */ }
        assertEquals("SRAM v1", text(saves, "mGBA/Game.srm"))
        val c3 = journalOver(true, journal, saves)
        assertEquals(1, c3.preview(listOf(game)).ready.size) // not stuck: the old file is still recognised
        assertEquals(listOf(game), c3.execute(c3.preview(listOf(game))).renamed)
        assertEquals("SRAM v2 after play", text(saves, "mGBA/Game.srm"))
    }

    @Test fun aFailedCreateOnlyWriteThatLeavesAShortFileKeepsNoKey() {
        put(saves, "mGBA/$hashed.srm", "FULL SAVE CONTENT")
        val journal = MemoryCleanupJournal()
        val shortThenThrow = object : SaveStore by saves {
            override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean {
                saves.write(path, bytes.copyOf(4), createOnly)
                throw java.io.IOException("cut")
            }
        }
        val c = journalOver(true, journal, shortThenThrow)
        assertEquals(listOf(game), c.execute(c.preview(listOf(game))).failed)
        assertTrue(journal.load().isEmpty()) // only exact equality counts for a create-only copy
        assertEquals(1, journalOver(true, journal, saves).preview(listOf(game)).needsChoice.size)
    }

    @Test fun theFileJournalKeepsTheFallbackEntryAcrossARestart() {
        val f = tmp.newFile("journal2.txt")
        FileCleanupJournal(f).put("k", JournalEntry(5, "new", JournalEntry(3, "old")))
        assertEquals(JournalEntry(5, "new", JournalEntry(3, "old")), FileCleanupJournal(f).load()["k"])
    }

    // --- 3.0.20 (K): the Thor layout and the per-game choices ---------------------------------

    /** Thor: hashed saves and states, the plain names already synced from the Odin, a second ROM with the same stem. */
    private fun thorLayout() {
        put(saves, "mGBA/$hashed.srm", "THOR-PROGRESS")
        put(states, "mGBA/$hashed.state.auto", "THOR-AUTO")
        put(states, "mGBA/$hashed.state1", "THOR-SLOT1")
        put(saves, "mGBA/Game.srm", "ODIN-PROGRESS") // came from the cloud under the plain name
        put(states, "mGBA/Game.state.auto", "ODIN-AUTO")
    }

    private val logs = ArrayList<String>()

    private fun cleanupLogged() = SaveNameCleanup(::places, { fixJson() }, { json ->
        applied.add(json)
        SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" }
    }, log = { logs.add(it) })

    @Test fun k1ThorLayoutOffersAChoiceAndSaysWhyThereIsNoCleanUpButton() {
        thorLayout()
        val dup = LibraryGame("content://rom2/Game.gba", "Game.gba", "gba", "GBA", "mGBA", "Game [99999999]")
        val c = cleanupLogged()
        val preview = c.preview(listOf(game, dup))
        assertTrue(preview.ready.isEmpty())
        val item = preview.needsChoice.single()
        assertFalse(item.unreadable)
        assertEquals(setOf("Game.srm", "Game.state.auto"), item.clashes.map { it.plain }.toSet())
        assertTrue(item.clashes.all { it.twin != null })
        // the slot-1 state has no plain twin: it is still copied whatever the choice
        assertEquals(listOf("Game.state1"), item.copies.map { it.to })
        val why = SaveNameCleanupText.noActionReason(preview)!!
        assertTrue(why, why.contains("Choose a game"))
        assertTrue(SaveNameCleanupText.choiceText(item) { "t" }.contains("Game.srm: plain"))
        assertTrue(logs.toString(), logs.any { it.contains("needs your choice") })
        assertTrue(logs.any { it.contains("read ") })
        // execute (CLEAN UP) never touches it
        c.execute(preview)
        assertEquals("ODIN-PROGRESS", text(saves, "mGBA/Game.srm"))
        assertTrue(applied.isEmpty())
    }

    @Test fun k2KeepPlainNeverOverwritesAndSwitchesTheName() {
        thorLayout()
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        val r = c.choose(item, SaveNameCleanup.Choice.KEEP_PLAIN)
        assertTrue(r is SaveNameCleanup.ChoiceResult.Renamed)
        assertEquals("ODIN-PROGRESS", text(saves, "mGBA/Game.srm"))
        assertEquals("ODIN-AUTO", text(states, "mGBA/Game.state.auto"))
        assertEquals("THOR-SLOT1", text(states, "mGBA/Game.state1"))
        assertEquals("THOR-PROGRESS", text(saves, "mGBA/$hashed.srm")) // nothing deleted
        assertEquals(1, applied.size)
    }

    @Test fun k3UseHashedKeepsThePlainFileAsideFirst() {
        thorLayout()
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        val r = c.choose(item, SaveNameCleanup.Choice.USE_HASHED, nowMs = 1_800_000_000_000L) as SaveNameCleanup.ChoiceResult.Renamed
        assertEquals("THOR-PROGRESS", text(saves, "mGBA/Game.srm"))
        assertEquals("THOR-AUTO", text(states, "mGBA/Game.state.auto"))
        assertEquals(2, r.keptAside.size)
        val aside = saves.list("mGBA").map { it.name }.single { it.startsWith("Game.srm.kept-") }
        assertEquals("ODIN-PROGRESS", text(saves, "mGBA/$aside"))
        assertTrue(states.list("mGBA").any { it.name.startsWith("Game.state.auto.kept-") })
        assertEquals("THOR-PROGRESS", text(saves, "mGBA/$hashed.srm"))
    }

    @Test fun k4KeepBothCopiesTheCodeNameFilesUnderAVisibleName() {
        thorLayout()
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        val r = c.choose(item, SaveNameCleanup.Choice.KEEP_BOTH) as SaveNameCleanup.ChoiceResult.Renamed
        assertEquals("ODIN-PROGRESS", text(saves, "mGBA/Game.srm"))
        assertEquals("THOR-PROGRESS", text(saves, "mGBA/Game (code 1a2b3c4d).srm"))
        assertEquals("THOR-AUTO", text(states, "mGBA/Game (code 1a2b3c4d).state.auto"))
        assertEquals(2, r.alternates.size)
    }

    @Test fun k5AChoiceIsRefusedWhenTheFilesChangedSinceThePreviewOrAGameRuns() {
        thorLayout()
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        put(saves, "mGBA/Game.srm", "ODIN-NEWER-AND-LONGER") // synced again meanwhile
        val r = c.choose(item, SaveNameCleanup.Choice.USE_HASHED)
        assertTrue(r is SaveNameCleanup.ChoiceResult.Failed)
        assertEquals("ODIN-NEWER-AND-LONGER", text(saves, "mGBA/Game.srm"))
        assertTrue(applied.isEmpty())
        var playing = true
        val c2 = SaveNameCleanup(::places, { fixJson() }, { applied.add(it); "[]" }, isPlaying = { playing })
        val item2 = c2.preview(listOf(game)).needsChoice.single()
        assertTrue(c2.choose(item2, SaveNameCleanup.Choice.KEEP_PLAIN) is SaveNameCleanup.ChoiceResult.Failed)
        assertTrue(applied.isEmpty())
    }

    @Test fun k6AnUnreadableFolderIsNamedAndNoChoiceRuns() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        val broken = object : SaveStore by states {
            override fun list(dir: String): List<SaveStore.Entry> = throw java.io.IOException("no permission")
        }
        val c = SaveNameCleanup({ listOf(SaveNameCleanup.Place(saves, it.core, false), SaveNameCleanup.Place(broken, it.core, true, label = "states")) },
            { fixJson() }, { applied.add(it); "[]" })
        val preview = c.preview(listOf(game))
        val item = preview.needsChoice.single()
        assertTrue(item.unreadable)
        assertTrue(item.reasons.single().contains("cannot be read"))
        assertTrue(SaveNameCleanupText.noActionReason(preview)!!.contains("cannot be read"))
        assertTrue(c.choose(item, SaveNameCleanup.Choice.KEEP_PLAIN) is SaveNameCleanup.ChoiceResult.Failed)
        assertTrue(applied.isEmpty())
    }

    // --- 3.0.20 review fixes C1-C3 -----------------------------------------------------------

    /** Thor layout, but the resume state exists only under the code name. */
    private fun thorHashedOnlyAuto() {
        put(saves, "mGBA/$hashed.srm", "THOR-PROGRESS")
        put(saves, "mGBA/$hashed.rtc", "THOR-RTC")
        put(states, "mGBA/$hashed.state.auto", "THOR-AUTO")
        put(states, "mGBA/$hashed.state.auto.png", "THOR-PNG")
        put(saves, "mGBA/Game.srm", "ODIN-PROGRESS")
    }

    @Test fun c1KeepPlainNeverCopiesTheCodeNameResumeStateOrClock() {
        thorHashedOnlyAuto()
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        assertTrue(c.choose(item, SaveNameCleanup.Choice.KEEP_PLAIN) is SaveNameCleanup.ChoiceResult.Renamed)
        assertNull(text(states, "mGBA/Game.state.auto"))
        assertNull(text(states, "mGBA/Game.state.auto.png"))
        assertNull(text(saves, "mGBA/Game.rtc"))
        assertEquals("ODIN-PROGRESS", text(saves, "mGBA/Game.srm"))
    }

    @Test fun c1KeepBothPutsTheResumeStateAndClockUnderTheCodeName() {
        thorHashedOnlyAuto()
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        val r = c.choose(item, SaveNameCleanup.Choice.KEEP_BOTH) as SaveNameCleanup.ChoiceResult.Renamed
        assertNull(text(states, "mGBA/Game.state.auto"))
        assertEquals("THOR-AUTO", text(states, "mGBA/Game (code 1a2b3c4d).state.auto"))
        assertEquals("THOR-PNG", text(states, "mGBA/Game (code 1a2b3c4d).state.auto.png"))
        assertEquals("THOR-RTC", text(saves, "mGBA/Game (code 1a2b3c4d).rtc"))
        assertEquals("THOR-PROGRESS", text(saves, "mGBA/Game (code 1a2b3c4d).srm"))
        assertEquals(4, r.alternates.size)
    }

    @Test fun c1UseHashedIsRefusedWhileAPlainOnlyResumeStateOrClockExists() {
        put(saves, "mGBA/$hashed.srm", "THOR-PROGRESS")
        put(saves, "mGBA/Game.srm", "ODIN-PROGRESS")
        put(saves, "mGBA/Game.rtc", "ODIN-RTC") // only under the plain name
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        assertTrue(SaveNameCleanupText.choiceText(item) { "" }.contains("not possible"))
        val r = c.choose(item, SaveNameCleanup.Choice.USE_HASHED) as SaveNameCleanup.ChoiceResult.Failed
        assertTrue(r.why, r.why.contains("Game.rtc"))
        assertEquals("ODIN-PROGRESS", text(saves, "mGBA/Game.srm"))
        assertTrue(applied.isEmpty())
    }

    @Test fun c2KeepBothNeverReusesAPartialCopyAndTakesTheNextName() {
        thorLayout()
        put(saves, "mGBA/Game (code 1a2b3c4d).srm", "THOR-PR") // a short copy from an earlier try
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        val r = c.choose(item, SaveNameCleanup.Choice.KEEP_BOTH) as SaveNameCleanup.ChoiceResult.Renamed
        assertEquals("THOR-PR", text(saves, "mGBA/Game (code 1a2b3c4d).srm"))
        assertEquals("THOR-PROGRESS", text(saves, "mGBA/Game (code 1a2b3c4d) 2.srm"))
        assertTrue(r.alternates.any { it.endsWith("Game (code 1a2b3c4d) 2.srm") })
    }

    @Test fun c3KeepPlainDoesNotNeedToReadTheCodeNameCopy() {
        thorLayout()
        val unreadable = object : SaveStore by saves {
            override fun read(path: String, limit: Int): ByteArray? =
                if (path.endsWith("$hashed.srm")) throw java.io.IOException("bad sector") else saves.read(path, limit)
        }
        val c = SaveNameCleanup({ listOf(SaveNameCleanup.Place(unreadable, it.core, false), SaveNameCleanup.Place(states, it.core, true)) },
            { fixJson() }, { json -> applied.add(json); SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" } })
        val item = c.preview(listOf(game)).needsChoice.single()
        assertTrue(c.choose(item, SaveNameCleanup.Choice.KEEP_PLAIN) is SaveNameCleanup.ChoiceResult.Renamed)
        assertEquals("ODIN-PROGRESS", text(saves, "mGBA/Game.srm"))
    }

    @Test fun c3UseHashedWritesNewPlainFilesBeforeItOverwritesAny() {
        thorLayout()
        val order = ArrayList<String>()
        val watching = object : SaveStore by saves {
            override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean {
                order.add("$path:$createOnly")
                return saves.write(path, bytes, createOnly)
            }
        }
        val statesWatch = object : SaveStore by states {
            override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean {
                order.add("$path:$createOnly")
                return states.write(path, bytes, createOnly)
            }
        }
        val c = SaveNameCleanup({ listOf(SaveNameCleanup.Place(watching, it.core, false), SaveNameCleanup.Place(statesWatch, it.core, true)) },
            { fixJson() }, { json -> applied.add(json); SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" } })
        val item = c.preview(listOf(game)).needsChoice.single()
        assertTrue(c.choose(item, SaveNameCleanup.Choice.USE_HASHED, nowMs = 1_800_000_000_000L) is SaveNameCleanup.ChoiceResult.Renamed)
        val firstOverwrite = order.indexOfFirst { it.endsWith(":false") }
        val lastCreate = order.indexOfLast { it.contains("Game.state1") }
        assertTrue(order.toString(), lastCreate in 0 until firstOverwrite)
    }

    // --- delta review D2: reverse Thor layouts ------------------------------------------------

    @Test fun d2UseHashedIsRefusedWhenThePlainSaveWouldGetTheCodeNameState() {
        put(saves, "mGBA/Game.srm", "PLAIN-SAVE")          // plain side: save, no state
        put(states, "mGBA/$hashed.state.auto", "CODE-AUTO") // code-name side: state, no save
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        val r = c.choose(item, SaveNameCleanup.Choice.USE_HASHED) as SaveNameCleanup.ChoiceResult.Failed
        assertTrue(r.why, r.why.contains("Game.srm"))
        assertNull(text(states, "mGBA/Game.state.auto"))
        assertEquals("PLAIN-SAVE", text(saves, "mGBA/Game.srm"))
        assertTrue(applied.isEmpty())
        // KEEP PLAIN: the plain save stays, the code-name state is not brought in
        assertTrue(c.choose(item, SaveNameCleanup.Choice.KEEP_PLAIN) is SaveNameCleanup.ChoiceResult.Renamed)
        assertNull(text(states, "mGBA/Game.state.auto"))
    }

    @Test fun d2KeepPlainBringsTheCodeNameSavesOwnStateWhenItCopiesThatSave() {
        put(saves, "mGBA/$hashed.srm", "CODE-SAVE")
        put(saves, "mGBA/$hashed.rtc", "CODE-RTC")
        put(states, "mGBA/$hashed.state.auto", "CODE-AUTO")
        put(states, "mGBA/$hashed.state1", "CODE-SLOT1")
        put(states, "mGBA/Game.state1", "PLAIN-SLOT1") // the only clash: the plain side has no save
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        assertTrue(c.choose(item, SaveNameCleanup.Choice.KEEP_PLAIN) is SaveNameCleanup.ChoiceResult.Renamed)
        assertEquals("CODE-SAVE", text(saves, "mGBA/Game.srm"))
        assertEquals("CODE-AUTO", text(states, "mGBA/Game.state.auto")) // the pair stays together
        assertEquals("CODE-RTC", text(saves, "mGBA/Game.rtc"))
        assertEquals("PLAIN-SLOT1", text(states, "mGBA/Game.state1"))
    }

    @Test fun d2KeepPlainIsRefusedWhenThePlainSideHasAStateButNoSave() {
        put(saves, "mGBA/$hashed.srm", "CODE-SAVE")
        put(states, "mGBA/Game.state.auto", "PLAIN-AUTO")
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        val r = c.choose(item, SaveNameCleanup.Choice.KEEP_PLAIN) as SaveNameCleanup.ChoiceResult.Failed
        assertTrue(r.why, r.why.contains("no save"))
        assertNull(text(saves, "mGBA/Game.srm"))
    }

    @Test fun f2APlainOnlyStateWithACodeNameSaveGetsOneMessageForEveryChoice() {
        put(saves, "mGBA/$hashed.srm", "CODE-SAVE")
        put(states, "mGBA/Game.state.auto", "PLAIN-AUTO") // plain side: a state but no save
        val c = cleanupLogged()
        val item = c.preview(listOf(game)).needsChoice.single()
        assertTrue(SaveNameCleanupText.choiceText(item) { "" }.contains("First move Game.state.auto out of its folder by hand"))
        for (choice in SaveNameCleanup.Choice.values()) {
            val r = c.choose(item, choice) as SaveNameCleanup.ChoiceResult.Failed
            assertTrue(r.why, r.why.contains("move it out of that folder by hand"))
        }
        assertNull(text(saves, "mGBA/Game.srm"))
        assertEquals("PLAIN-AUTO", text(states, "mGBA/Game.state.auto"))
        assertTrue(applied.isEmpty())
    }

    // -- 5a: the family's other system folders (saves with the ROMs) -------------------------

    private val gbc by lazy { FileSaveStore(tmp.newFolder("gbc")) }

    private fun withSibling(applyTo: MutableList<String> = applied) = SaveNameCleanup(
        ::places,
        { fixJson() },
        { json ->
            applyTo.add(json)
            SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" }
        },
        siblings = { listOf(SaveNameCleanup.Place(gbc, "Gambatte", false, "Gambatte", "gbc", checkOnly = true)) },
    )

    @Test fun aPlainSaveInASiblingSystemFolderNeedsAChoice() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(gbc, "Gambatte/Game.srm", "THEIRS")
        val preview = withSibling().preview(listOf(game))
        assertEquals(1, preview.needsChoice.size)
        assertTrue(preview.ready.isEmpty())
        assertEquals("THEIRS", text(gbc, "Gambatte/Game.srm"))
    }

    @Test fun choosingTheCodeNameCopyNeverWritesInASiblingFolder() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(states, "mGBA/$hashed.state.auto", "AUTO")
        put(gbc, "Gambatte/Game.srm", "THEIRS")
        val c = withSibling()
        val item = c.preview(listOf(game)).needsChoice.single()
        assertTrue(c.choose(item, SaveNameCleanup.Choice.USE_HASHED) is SaveNameCleanup.ChoiceResult.Renamed)
        assertEquals("MINE", text(saves, "mGBA/Game.srm"))
        assertEquals("AUTO", text(states, "mGBA/Game.state.auto"))
        assertEquals("THEIRS", text(gbc, "Gambatte/Game.srm"))
    }

    @Test fun anEmptySiblingFolderDoesNotBlockAndGetsNoCopies() {
        put(saves, "mGBA/$hashed.srm", "MINE")
        put(gbc, "Gambatte/$hashed.srm", "OLD")
        val c = withSibling()
        val preview = c.preview(listOf(game))
        assertEquals(1, preview.ready.size)
        assertEquals(listOf(game), c.execute(preview).renamed)
        assertNull(text(gbc, "Gambatte/Game.srm"))
    }

    @Test fun familyProbesCoverSiblingsAndSystemFolders() {
        val gb = LibraryGame("content://rom/gb/A.gb", "A.gb", "gb", "GB", "Gambatte", "A")
        val nes = LibraryGame("content://rom/nes/B.nes", "B.nes", "nes", "NES", "FCEUmm", "B")
        val probes = SaveNameCleanup.familyProbes(
            game, listOf(game, gb, nes), listOf("content://tree/gbc/x" to "gbc"),
        )
        assertEquals(listOf(game.uri, gb.uri, "content://tree/gbc/x"), probes.map { it.uri })
        assertEquals("gbc", probes[2].romExt)
    }

    @Test fun otherRootsDropTheOwnFolderAndDoubles() {
        val folder = { uri: String -> uri.substringAfter('#') }
        assertEquals(
            listOf("a#gbc", "a#gb"),
            SaveNameCleanup.otherRoots("a#gba", listOf("b#gba", "a#gbc", "b#gbc", "a#gb"), folder),
        )
    }

    // --- round B: a second copy of the game is alive ---

    /** The coded game's folder is [saves], the plain copy's is [other]. */
    private val other by lazy { FileSaveStore(tmp.newFolder("other")) }
    private val settled = ArrayList<Boolean>()

    private fun twoCopies(apart: Boolean, fix: String = fixJson()) = SaveNameCleanup(
        ::places, { fix },
        { json ->
            applied.add(json)
            SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" }
        },
        siblings = { if (apart) listOf(SaveNameCleanup.Place(other, "mGBA", false, "mGBA", "other", checkOnly = true)) else emptyList() },
        homes = object : SaveNameCleanup.Homes {
            override fun apart(game: LibraryGame, fix: SaveNameCleanup.Fix) = apart
            override fun settle(game: LibraryGame, fix: SaveNameCleanup.Fix, codedWins: Boolean) { settled.add(codedWins) }
        },
    )

    private fun codedWon() = SaveNameCleanup.parseFixes(applied.single()).single().codedWins

    @Test fun inTwoFoldersTheChosenSideGetsTheHomeAndARejectedSaveNeverGetsThePlainName() {
        for (choice in SaveNameCleanup.Choice.entries) {
            applied.clear(); settled.clear()
            for (store in listOf(saves, states, other)) for (e in store.list("mGBA")) File(tmp.root.resolve(when (store) {
                saves -> "saves"; states -> "states"; else -> "other" }), "mGBA/${e.name}").delete()
            put(saves, "mGBA/$hashed.srm", "CODED")
            put(states, "mGBA/$hashed.state.auto", "CODED STATE")
            put(other, "mGBA/Game.srm", "PLAIN")
            val c = twoCopies(apart = true)
            val r = c.choose(c.preview(listOf(game)).needsChoice.single(), choice)
            assertTrue("$choice $r", r is SaveNameCleanup.ChoiceResult.Renamed)
            val coded = choice == SaveNameCleanup.Choice.USE_HASHED
            assertEquals(listOf(coded), settled)
            assertEquals(coded, codedWon())
            assertEquals("$choice", if (coded) "CODED" else null, text(saves, "mGBA/Game.srm"))
            assertEquals(if (coded) "CODED STATE" else null, text(states, "mGBA/Game.state.auto"))
            assertEquals("PLAIN", text(other, "mGBA/Game.srm"))
            assertEquals("CODED", text(saves, "mGBA/$hashed.srm"))
            assertEquals(if (choice == SaveNameCleanup.Choice.KEEP_BOTH) "CODED" else null, text(saves, "mGBA/Game (code 1a2b3c4d).srm"))
        }
    }

    @Test fun inOneFolderEachChoiceTellsWhichSaveWentOn() {
        for ((choice, coded) in listOf(SaveNameCleanup.Choice.KEEP_PLAIN to false, SaveNameCleanup.Choice.KEEP_BOTH to false,
            SaveNameCleanup.Choice.USE_HASHED to true)) {
            applied.clear()
            put(saves, "mGBA/$hashed.srm", "CODED")
            put(saves, "mGBA/Game.srm", "PLAIN")
            val c = twoCopies(apart = false)
            assertTrue(c.choose(c.preview(listOf(game)).needsChoice.single(), choice) is SaveNameCleanup.ChoiceResult.Renamed)
            assertEquals(coded, codedWon())
            assertEquals(if (coded) "CODED" else "PLAIN", text(saves, "mGBA/Game.srm"))
        }
    }

    /** A save folder and slot.'s own storage: the coded save is in both, the plain one only in the folder. */
    @Test fun thePlainSideKeepsItsSaveAlsoWhereOnlyTheCodedOneHasAFile() {
        for ((choice, coded) in listOf(SaveNameCleanup.Choice.KEEP_PLAIN to false, SaveNameCleanup.Choice.KEEP_BOTH to false,
            SaveNameCleanup.Choice.USE_HASHED to true)) {
            applied.clear(); settled.clear()
            val (folder, own, state) = listOf("folder", "own", "state").map { FileSaveStore(tmp.newFolder("$it-$choice")) }
            put(folder, "mGBA/Game.srm", "PLAIN")
            put(folder, "mGBA/$hashed.srm", "CODED")
            put(own, "mGBA/$hashed.srm", "CODED")
            put(own, "mGBA/$hashed.rtc", "CODED CLOCK")
            put(state, "mGBA/$hashed.state.auto", "CODED STATE")
            put(state, "mGBA/$hashed.state1", "CODED ONE")
            val c = SaveNameCleanup({ listOf(SaveNameCleanup.Place(folder, "mGBA", false), SaveNameCleanup.Place(own, "mGBA", false, label = "own"),
                SaveNameCleanup.Place(state, "mGBA", true)) }, { fixJson() },
                { json -> applied.add(json); SaveNameCleanup.parseFixes(json).joinToString(",", "[", "]") { "\"${it.uri}\"" } })
            val r = c.choose(c.preview(listOf(game)).needsChoice.single(), choice)
            assertTrue("$choice $r", r is SaveNameCleanup.ChoiceResult.Renamed)
            assertEquals("$choice", coded, codedWon())
            assertEquals(if (coded) "CODED" else "PLAIN", text(folder, "mGBA/Game.srm"))
            assertEquals("$choice", if (coded) "CODED" else null, text(own, "mGBA/Game.srm"))
            assertEquals("its clock and state go with it", if (coded) "CODED CLOCK" else null, text(own, "mGBA/Game.rtc"))
            assertEquals(if (coded) "CODED STATE" else null, text(state, "mGBA/Game.state.auto"))
            assertEquals("what the plain name lacks comes along", "CODED ONE", text(state, "mGBA/Game.state1"))
        }
    }

    @Test fun aReadyGameTakesItsPrivateFilesAlong() {
        put(saves, "mGBA/$hashed.srm", "CODED")
        val c = twoCopies(apart = false)
        assertEquals(1, c.execute(c.preview(listOf(game))).renamed.size)
        assertTrue(codedWon())
        assertEquals(listOf(true), settled)
    }

    @Test fun statesOfSlotsOwnUnderThePlainNameNeedAChoice() {
        for (choice in SaveNameCleanup.Choice.entries) {
            applied.clear()
            File(tmp.root, "saves/mGBA/Game.srm").delete()
            put(saves, "mGBA/$hashed.srm", "CODED")
            val c = twoCopies(apart = false, fix = fixJson(taken = true))
            val item = c.preview(listOf(game)).needsChoice.single()
            assertTrue(SaveNameCleanupText.choiceText(item) { "" }.contains("states of its own"))
            assertTrue(c.choose(item, choice) is SaveNameCleanup.ChoiceResult.Renamed)
            // The plain game has a state but no battery save: the coded save must not come in under it.
            val coded = choice == SaveNameCleanup.Choice.USE_HASHED
            assertEquals(if (coded) "CODED" else null, text(saves, "mGBA/Game.srm"))
            assertEquals(coded, codedWon())
        }
    }

    @Test fun theCodedSaveOfARomThatIsGoneGoesToTheLibrarysGame() {
        put(saves, "mGBA/$hashed.srm", "CODED")
        val here = game.copy(saveStem = "Game")
        val old = ArrayList<String>()
        val c = SaveNameCleanup(::places, { fixJson(rowUri = "content://gone/Game.gba") },
            { """["${game.uri}"]""" }, onRenamed = { g, _ -> old.add(g.saveStem) })
        assertEquals(1, c.execute(c.preview(listOf(here))).renamed.size)
        assertEquals("CODED", text(saves, "mGBA/Game.srm"))
        assertEquals("the cloud is told the old name", listOf(hashed), old)
    }

    @Test fun twoCodedSavesForOneNameAreTwoRuns() {
        val second = "Game [55667788]"
        put(saves, "mGBA/$hashed.srm", "ONE")
        put(saves, "mGBA/$second.srm", "TWO")
        assertEquals(1, twoCopies(apart = false).let { it.execute(it.preview(listOf(game))) }.renamed.size)
        val b = game.copy(uri = "content://b/Game.gba", saveStem = second)
        val c = twoCopies(apart = false, fix = fixJson(rowUri = b.uri).replace(hashed, second).replace(game.uri, b.uri))
        assertEquals(b, c.preview(listOf(game.copy(saveStem = "Game"), b)).needsChoice.single().game)
        assertEquals("ONE", text(saves, "mGBA/Game.srm"))
    }

    @Test fun libraryJsonSaysWhichCopiesWereNotCompared() {
        val json = org.json.JSONArray(SaveNameCleanup.libraryJson(listOf(game, game.copy(uri = "u")), uncompared = setOf("u")))
        assertFalse(json.getJSONObject(0).getBoolean("uncompared"))
        assertTrue(json.getJSONObject(1).getBoolean("uncompared"))
    }

    @Test fun libraryJsonHasTheSystem() {
        val json = SaveNameCleanup.libraryJson(listOf(game, LibraryGame("u", "Zelda.zip", "zip", "GBC", "mGBA", "Zelda [GB]", "Zelda")))
        assertTrue(json, json.contains("\"system\":\"GBA\"") && json.contains("\"system\":\"GBC\"") && !json.contains("[GB]"))
    }

    @Test fun aSaveNamedWithItsFolderIsOfferedThoughTheGameHasThePlainName() {
        put(saves, "mGBA/Game (SD card).srm", "MORE")
        put(saves, "mGBA/Game.srm", "PLAIN")
        val c = twoCopies(apart = false, fix = fixJson().replace(hashed, "Game (SD card)"))
        val item = c.preview(listOf(game.copy(saveStem = "Game"))).needsChoice.single()
        assertTrue(c.choose(item, SaveNameCleanup.Choice.USE_HASHED) is SaveNameCleanup.ChoiceResult.Renamed)
        assertEquals("MORE", text(saves, "mGBA/Game.srm"))
        assertTrue(saves.list("mGBA").any { it.name.startsWith("Game.srm.kept-") })
    }
}
