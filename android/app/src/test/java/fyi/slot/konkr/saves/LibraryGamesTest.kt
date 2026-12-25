package fyi.slot.konkr.saves

import fyi.slot.konkr.Systems
import fyi.slot.konkr.saves.android.LibraryCache
import org.json.JSONArray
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

    @Test fun twoCopiesOfAGameAreOneSaveAndBothAreFound() {
        val a2 = game("content://e/hacks/Tetris.gba", "Tetris.gba", "mGBA")
        val gp = game("content://f/Tetris.gba", "Tetris.gba", "gpSP")
        val index = LibraryIndex(listOf(a, a2, b, c, gp))
        assertEquals(listOf(a, b, c, gp), index.games)
        assertSame(a2, index.byUri(a2.uri))
        assertEquals(listOf(a, a2, gp), index.copiesOf("mGBA", "tetris"))
        assertEquals(listOf(c), index.copiesOf("Nestopia", "Tetris"))
        // A save beside the second copy belongs to the same game, and it is not ambiguous.
        assertEquals(listOf(a), index.matchLoose("Tetris.srm") { it.uri == a2.uri }!!.games)
        assertEquals(listOf(a), LibraryIndex(listOf(a, a2)).byStem("Tetris"))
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

/** B3: the library names a game's save as the launch does. */
class LibraryGamesDiscSetTest {
    private fun parse(json: String) = LibraryCache.parse(
        JSONArray(json),
        coreFolder = { _, ext -> Systems.coreFolder("", ext) },
        saveStem = { _, _, _, stem -> stem },
    )

    /** MainActivity's launch: RetroArchStorage.target's stem of `discFileName(discSet.title)`. */
    private fun launchStem(title: String) = LibraryCache.baseStem(LibraryCache.discFileName(title)!!)

    @Test fun aDiscSetHasTheStemTheLaunchUses() {
        val game = parse(
            """[{"uri":"content://a/1","title":"Big Quest","filename":"Big Quest (Disc 1).chd","rom_ext":"chd",
                "platform":"PSX","discs":["content://a/1","content://a/2"],
                "disc_names":["Big Quest (Disc 1).chd","Big Quest (Disc 2).chd"]}]""",
        ).single()
        assertEquals("Big Quest", game.saveStem)
        assertEquals(launchStem("Big Quest"), game.saveStem)
        // The file name stays the lead disc's: downloaded games are matched by it.
        assertEquals("Big Quest (Disc 1).chd", game.filename)
    }

    @Test fun aDotInADiscSetTitleStays() {
        val game = parse(
            """[{"uri":"content://a/1","title":"Vol. 2","filename":"Vol. 2 (Disc 1).chd","platform":"PSX",
                "discs":["content://a/1"]}]""",
        ).single()
        assertEquals("Vol. 2", game.saveStem)
    }

    @Test fun anM3uGameIsUnchanged() {
        val game = parse(
            """[{"uri":"content://a/3","title":"Long Road","filename":"Long Road.m3u","platform":"PSX",
                "discs":["content://a/4","content://a/5"]}]""",
        ).single()
        assertEquals("Long Road", game.saveStem)
    }

    @Test fun withoutUsableDiscsOrATitleTheFileNameCounts() {
        val games = parse(
            """[{"uri":"content://a/6","title":"Other","filename":"One Disc.chd","platform":"PSX"},
                {"uri":"content://a/7","title":"Other","filename":"No Uris.chd","platform":"PSX","discs":["x"]},
                {"uri":"content://a/8","title":" ","filename":"No Title.chd","platform":"PSX","discs":["content://a/8"]}]""",
        )
        assertEquals(listOf("One Disc", "No Uris", "No Title"), games.map { it.saveStem })
    }

    @Test fun aPs2OrSaturnChdIsNotASaveGame() {
        val games = parse(
            """[{"uri":"content://a/1","filename":"Two.chd","rom_ext":"chd","platform":"PS2"},
                {"uri":"content://a/2","filename":"Ring.chd","rom_ext":"chd","platform":"SATURN"},
                {"uri":"content://a/3","filename":"Pocket.chd","rom_ext":"chd","platform":"PSP"},
                {"uri":"content://a/4","filename":"Swirl.chd","rom_ext":"chd","platform":"DREAMCAST"},
                {"uri":"content://a/5","filename":"Disc.chd","rom_ext":"chd","platform":"PSX"}]""",
        )
        assertEquals(listOf("content://a/5"), games.map { it.uri })
    }

    @Test fun discTitlesAreByUri() {
        val titles = LibraryCache.discTitles(
            JSONArray(
                """[{"uri":"content://a/1","title":"Set","discs":["content://a/1"]},
                    {"uri":"content://a/2","title":"Plain"}]""",
            ),
        )
        assertEquals(mapOf("content://a/1" to "Set"), titles)
        assertNull(titles["content://a/2"])
    }
}

/** A zipped cart is filed by what it holds, never by ".zip" (up to test19 a GB, GBA, Neo Geo or FDS ZIP was dropped). */
class LibraryGamesZipTest {
    private fun parse(json: String) = LibraryCache.parse(
        JSONArray(json),
        coreFolder = { _, ext -> Systems.coreFolder("", ext) },
        saveStem = { _, _, _, stem -> stem },
    )

    @Test fun anIndexThatDidNotNoteTheCartStillKeepsItsSaves() {
        val shelves = listOf("GB" to "gb", "GBC" to "gbc", "GBA" to "gba", "NEOGEO" to "neo", "FDS" to "fds",
            "NES" to "nes", "SNES" to "sfc", "MD" to "md", "NGP" to "ngp", "WS" to "ws")
        for ((platform, ext) in shelves) {
            val game = parse("""[{"uri":"content://a/1","filename":"Kirby.zip","platform":"$platform"}]""").single()
            assertEquals(platform, ext, game.romExt)
            assertEquals(platform, "Kirby", game.saveStem)
            assertEquals(platform, Systems.coreFolder("", ext), game.core)
        }
    }

    @Test fun whatTheScanSawInsideTheZipWins() {
        val game = parse("""[{"uri":"content://a/1","filename":"Kirby.zip","rom_ext":"gb","platform":"GBC"}]""").single()
        assertEquals("gb", game.romExt)
    }
}
