package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
