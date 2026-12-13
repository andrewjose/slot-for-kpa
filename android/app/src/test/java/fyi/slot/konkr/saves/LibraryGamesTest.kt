package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryGamesTest {
    private fun game(uri: String, file: String, core: String, stem: String = file.substringBeforeLast('.'),
                     platform: String = "GBA") =
        LibraryGame(uri, file, file.substringAfterLast('.').lowercase(), platform, core, stem)

    private val a = game("content://a/Tetris.gba", "Tetris.gba", "mGBA")
    private val b = game("content://b/Tetris.gb", "Tetris.gb", "mGBA", stem = "Tetris [1a2b3c4d]", platform = "GB")
    private val c = game("content://c/Tetris.nes", "Tetris.nes", "FCEUmm", platform = "NES")
    private val d = game("content://d/Fight.neo", "Fight.neo", "Geolith", platform = "NEOGEO")
    private val index = LibraryIndex(listOf(a, b, c, d))

    @Test fun gameDerivedValues() {
        assertEquals("Tetris", a.romStem)
        assertEquals("Tetris", a.title)
        assertEquals(SaveKey("mGBA", "Tetris", "srm"), a.primaryKey)
        assertEquals(SaveKey("mGBA", "Tetris [1a2b3c4d]", "rtc"), b.key("rtc"))
        assertEquals(listOf("srm", "rtc", "nv", "mcr"), d.allKeys().map { it.ext })
    }

    @Test fun byStemIgnoresCase() {
        assertEquals(listOf(a, c), index.byStem("tetris"))
        assertEquals(listOf(b), index.byStem("TETRIS [1A2B3C4D]"))
        assertEquals(emptyList<LibraryGame>(), index.byStem("Nope"))
    }

    @Test fun byCoreStem() {
        assertSame(a, index.byCoreStem("mGBA", "Tetris"))
        assertSame(a, index.byCoreStem("mgba", "tetris"))
        assertSame(c, index.byCoreStem("FCEUmm", "Tetris"))
        assertSame(b, index.byCoreStem("mGBA", "Tetris [1a2b3c4d]"))
        assertNull(index.byCoreStem("Geolith", "Tetris"))
    }

    @Test fun byUri() {
        assertSame(d, index.byUri("content://d/Fight.neo"))
        assertNull(index.byUri("content://zz"))
    }

    @Test fun looseMatchByNameBesideRoms() {
        val m = index.matchLoose("Fight.srm")!!
        assertEquals("Fight", m.stem)
        assertEquals("srm", m.ext)
        assertEquals(listOf(d), m.games)
        assertEquals("nv", index.matchLoose("fight.NV")!!.ext)
        // ambiguous across systems: both returned, caller decides
        assertEquals(listOf(a, c), index.matchLoose("Tetris.srm")!!.games)
    }

    @Test fun looseMatchFallsBackToRomStem() {
        // "Tetris [1a2b3c4d]" is b's save stem; a loose file named after b's ROM stem matches
        // the games whose save stem is "Tetris" first (a and c), never b.
        assertEquals(listOf(a, c), index.matchLoose("Tetris.rtc")!!.games)
        val only = LibraryIndex(listOf(b))
        assertEquals(listOf(b), only.matchLoose("Tetris.srm")!!.games)
    }

    @Test fun looseMatchRejectsNonSavesAndUnknowns() {
        assertNull(index.matchLoose("Tetris.state.auto"))
        assertNull(index.matchLoose("Tetris (1).srm"))
        assertNull(index.matchLoose("Tetris.gba"))
        assertNull(index.matchLoose("Unknown.srm"))
    }

    @Test fun looseMatchInOneFolderOnlyCountsThatFoldersRoms() {
        // b sits in folder "b": its loose "Tetris.srm" is b's, although a and c carry that save stem.
        assertEquals(listOf(b), index.matchLoose("Tetris.srm") { it === b }!!.games)
        // a and c in the folder: save stem hits win, both returned (ambiguous).
        assertEquals(listOf(a, c), index.matchLoose("Tetris.srm") { it !== d }!!.games)
        // a name of a game elsewhere: empty list (counted by the caller), not null.
        assertEquals(emptyList<LibraryGame>(), index.matchLoose("Fight.srm") { it === a }!!.games)
        assertNull(index.matchLoose("Unknown.srm") { true })
        assertNull(index.matchLoose("Fight.state1") { true })
    }

    // ---- SaveNamesTsv (port of the save_names.rs parse tests) ----

    @Test fun parseFourAndThreeColumnRows() {
        val rows = SaveNamesTsv.parse(
            "handheld\tcontent://a\tGame\tGame\n" +
                "content://b\tOld\tOld\n" +
                "handheld\tcontent://c\tGame\tGame [1a2b3c4d]\n")
        assertEquals(3, rows.size)
        assertEquals(SaveNameRow("handheld", "content://a", "Game", "Game"), rows[0])
        assertEquals(SaveNameRow("", "content://b", "Old", "Old"), rows[1])
        assertEquals("Game [1a2b3c4d]", rows[2].assigned)
    }

    @Test fun tornAndOddLinesAreSkipped() {
        val text = "content://a\tGame\tGame\ncontent://c\tTorn" + // torn last line, no newline
            "\n\n\thandheld\tx\n" + // empty line, 3 fields with empty uri
            "handheld\tcontent://d\t\tX\n" + // empty stem
            "handheld\tcontent://e\tS\t\n" + // empty assigned
            "a\tb\tc\td\te\n" + // five fields
            "fam\tu\tS\tS\r\n"
        val rows = SaveNamesTsv.parse(text)
        assertEquals(listOf(SaveNameRow("", "content://a", "Game", "Game"), SaveNameRow("fam", "u", "S", "S")), rows)
        assertTrue(rows.none { it.uri == "content://c" })
        assertEquals(emptyList<SaveNameRow>(), SaveNamesTsv.parse(""))
    }

    @Test fun plainStemMapsSuffixedNamesBack() {
        val rows = SaveNamesTsv.parse(
            "handheld\tcontent://a\tGame\tGame\nhandheld\tcontent://b\tGame\tGame [1a2b3c4d]\n")
        assertEquals("Game", SaveNamesTsv.plainStem(rows, "Game [1a2b3c4d]"))
        assertEquals("Game", SaveNamesTsv.plainStem(rows, "game [1A2B3C4D]"))
        assertNull(SaveNamesTsv.plainStem(rows, "Game"))
        assertNull(SaveNamesTsv.plainStem(rows, "Unknown"))
    }
}
