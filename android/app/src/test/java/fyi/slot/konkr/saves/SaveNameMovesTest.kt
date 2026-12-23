package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveNameMovesTest {
    private fun uri(tree: String, id: String) =
        "content://com.android.externalstorage.documents/tree/$tree/document/${id.replace(":", "%3A").replace("/", "%2F").replace(" ", "%20")}"

    private val old = uri("primary%3AROMs", "primary:ROMs/gba/Game (USA).gba")
    private val new = uri("primary%3AROMs", "primary:ROMs/gba/hacks/Game (USA).gba")
    private val move = SaveNameMove("mGBA", "Game (USA)", old, new)
    private val library = mapOf(new to "Game (USA).gba")

    private class Fake(
        val there: Boolean = false, val missing: Boolean = false,
        val cached: String? = null, val now: String? = null,
    ) : SaveNameMoves.Roms {
        var hashed = 0
        override fun stillThere(oldUri: String) = there
        override fun storageMissing(oldUri: String) = missing
        override fun cachedIdentity(oldUri: String) = cached
        override fun identity(newUri: String): String? = now.also { hashed++ }
    }

    private fun accepted(roms: Fake, moves: List<SaveNameMove> = listOf(move), lib: Map<String, String> = library) =
        SaveNameMoves.accept(moves, lib, roms)

    @Test fun aGoneRomMoves() {
        val roms = Fake()
        assertEquals(listOf(move), accepted(roms))
        assertEquals("nothing is hashed when the old identity was never cached", 0, roms.hashed)
    }

    @Test fun anOldRomThatIsStillThereKeepsItsRow() {
        assertTrue(accepted(Fake(there = true)).isEmpty())
        assertTrue(accepted(Fake(), lib = library + (old to "Game (USA).gba")).isEmpty())
    }

    @Test fun anUnmountedCardIsNotAMove() {
        assertTrue(accepted(Fake(missing = true)).isEmpty())
    }

    @Test fun aDifferentContentIdentityKeepsTodaysBehaviour() {
        assertTrue(accepted(Fake(cached = "a", now = "b")).isEmpty())
        assertTrue("unreadable new ROM: try again next scan", accepted(Fake(cached = "a")).isEmpty())
        assertEquals(listOf(move), accepted(Fake(cached = "a", now = "a")))
    }

    @Test fun aDifferentFileNameIsADifferentSave() {
        val zip = uri("primary%3AROMs", "primary:ROMs/gba/Game (USA).zip")
        assertTrue(accepted(Fake(), listOf(move.copy(newUri = zip)), mapOf(zip to "Game (USA).zip")).isEmpty())
    }

    @Test fun anUnknownOldFileNameNeedsTheSameContent() {
        val m = move.copy(oldUri = "content://com.example.cloud/tree/x/document/msf%3A1234")
        assertTrue(accepted(Fake(), listOf(m)).isEmpty())
        assertTrue(accepted(Fake(cached = "a", now = "b"), listOf(m)).isEmpty())
        assertEquals(listOf(m), accepted(Fake(cached = "a", now = "a"), listOf(m)))
    }

    @Test fun theSameFileThroughAnotherFolderMovesThoughItIsStillThere() {
        val nested = uri("primary%3AROMs%2Fgba", "primary:ROMs/gba/Game (USA).gba")
        val m = move.copy(newUri = nested)
        assertEquals(listOf(m), accepted(Fake(there = true, cached = "a"), listOf(m), mapOf(nested to "Game (USA).gba")))
        // The row may only go to that entry, not to a copy elsewhere.
        assertTrue(accepted(Fake(), lib = library + (nested to "Game (USA).gba")).isEmpty())
    }

    @Test fun aMoveForAUriThatIsNotInTheLibraryIsDropped() {
        assertTrue(accepted(Fake(), lib = emptyMap()).isEmpty())
    }

    @Test fun fileNamesComeFromPathIdsOnly() {
        assertEquals("Game (USA).gba", SaveNameMoves.fileName(old))
        assertEquals("A+B.gb", SaveNameMoves.fileName(uri("primary%3A", "primary:A+B.gb")))
        assertNull(SaveNameMoves.fileName("content://com.android.providers.downloads.documents/tree/x/document/msf%3A1234"))
        assertNull(SaveNameMoves.fileName("content://x/nothing"))
    }

    @Test fun onlyRemovableVolumesCanBeMissing() {
        val provider = "com.android.externalstorage.documents"
        assertTrue(SaveNameMoves.volumeMissing(provider, "1A2B-3C4D:ROMs", emptySet()))
        assertFalse(SaveNameMoves.volumeMissing(provider, "1A2B-3C4D:ROMs", setOf("1a2b-3c4d")))
        assertFalse(SaveNameMoves.volumeMissing(provider, "primary:ROMs", emptySet()))
        assertFalse(SaveNameMoves.volumeMissing("other.provider", "1A2B-3C4D:ROMs", emptySet()))
    }

    @Test fun rustsAnswerIsReadAndTheLibraryCarriesPlainStems() {
        val json = """[{"core":"mGBA","stem":"Game","old_uri":"o","new_uri":"n"}]"""
        assertEquals(listOf(SaveNameMove("mGBA", "Game", "o", "n")), SaveNameMoves.parse(json))
        assertEquals(listOf(move), SaveNameMoves.parse(SaveNameMoves.json(listOf(move))))
        assertTrue(SaveNameMoves.parse("nope").isEmpty())
        val game = LibraryGame("u", "Set (Disc 1).chd", "chd", "PSX", "PCSX-ReARMed", "Set")
        assertTrue(SaveNameMoves.libraryJson(listOf(game)).contains("\"stem\":\"Set\""))
    }
}
