package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Test

class NeoGeoSetsTest {
    private val sets = NeoGeoSets.parse(sequenceOf(
        "stakwin2\t\tStakes Winner 2",
        "spinmast\t\tSpin Master / Miracle Adventure",
        "mslug\t\tMetal Slug - Super Vehicle-001",
        "kof98a\tkof98\tThe King of Fighters '98 (alternate)",
        "twsoc96\t\tTecmo World Soccer '96",
        "kof94\t\tThe King of Fighters '94 (NGM-055)(NGH-055)",
        "savagere\t\tSavage Reign / Fu'un Mokushiroku - Kakutou Sousei",
        "savagereb\tsavagere\tSavage Reign / Fu'un Mokushiroku - Kakutou Sousei (Boss Hack)",
        "lasthope\t\tLast Hope (bootleg AES to MVS conversion, no coin support)",
    ))

    @Test fun aSetIsReadFromItsFileName() {
        assertEquals("mslug", NeoGeoSets.setIn(sets, "mslug.neo"))
        assertEquals("mslug", NeoGeoSets.setIn(sets, "roms/MSLUG.neo"))
    }

    @Test fun aTitledNeoGivesItsSetInBrackets() {
        assertEquals("stakwin2", NeoGeoSets.setIn(sets, "Stakes Winner 2 (stakwin2).neo"))
        assertEquals("spinmast", NeoGeoSets.setIn(sets, "Spin Master (spinmast).neo"))
        assertEquals("kof98a", NeoGeoSets.setIn(sets, "King of Fighters 98 (kof98a) .neo"))
    }

    @Test fun anUnknownBracketKeepsTheWholeName() {
        assertEquals("metal slug (usa)", NeoGeoSets.setIn(sets, "Metal Slug (USA).neo"))
        assertEquals("game (nope)", NeoGeoSets.setIn(sets, "Game (nope).neo"))
    }

    @Test fun anUnknownSetNameFindsItsGameByTitle() {
        assertEquals("twsoc96", NeoGeoSets.setIn(sets, "Tecmo World Soccer '96 (tws96).neo"))
        assertEquals("kof94", NeoGeoSets.setIn(sets, "King of Fighters '94, The (kof94x).neo"))
        // A title shared with a hack: the parent.
        assertEquals("savagere", NeoGeoSets.setIn(sets, "Savage Reign (savagerx).neo"))
        assertEquals("unknown game (zz9)", NeoGeoSets.setIn(sets, "Unknown Game (zz9).neo"))
        // A Neo Geo CD conversion: the cartridge game.
        assertEquals("lasthope", NeoGeoSets.setIn(sets, "Last Hope CD (lasthpcd).neo"))
    }

    @Test fun aSetsDatTitleNamesItsLibretroBoxArt() {
        // libretro-thumbnails names a Neo Geo box after the dat's whole title, "/" as "_".
        val full = "Samurai Shodown / Samurai Spirits (NGM-045)"
        assertEquals("Samurai Shodown _ Samurai Spirits (NGM-045)", ArtGuess.thumbnailName(full))
        assertEquals("Metal Slug - Super Vehicle-001", ArtGuess.thumbnailName("Metal Slug - Super Vehicle-001"))
        assertEquals("Samurai Shodown", NeoGeoSets.shelfTitle(full).substringBefore(" ("))
        // Failing an exact name, the ranked guess from the set's titles finds it.
        val boxes = listOf(
            ArtGuess.Known("Samurai Shodown II _ Samurai Spirits 2 - Asura Zanmaden (NGM-063)"),
            ArtGuess.Known("Samurai Shodown _ Samurai Spirits (NGM-045)"),
        )
        val pick = ArtGuess.rank(ArtGuess.Clues("samsho.neo", listOf(full, NeoGeoSets.shelfTitle(full))), boxes, 1)
        assertEquals(boxes[1].name, pick.first().known.name)
    }

    @Test fun aZippedNeoNamesItsSetLikeTheNeoItself() {
        assertEquals("mslug", NeoGeoSets.setIn(sets, "mslug.zip"))
        assertEquals("mslug", NeoGeoSets.setIn(sets, "MSLUG.ZIP"))
        assertEquals("mslug", NeoGeoSets.setIn(sets, "mslug.neo.zip"))
        assertEquals("stakwin2", NeoGeoSets.setIn(sets, "roms/Stakes Winner 2 (stakwin2).zip"))
        assertEquals("twsoc96", NeoGeoSets.setIn(sets, "Tecmo World Soccer '96 (tws96).zip"))
        assertEquals("kof98a", NeoGeoSets.setIn(sets, "kof98a.zip"))
    }
}
