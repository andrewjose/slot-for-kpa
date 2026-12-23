package fyi.slot.konkr.setup

import fyi.slot.konkr.roms.RomIndexData
import fyi.slot.konkr.roms.RomServerFile
import fyi.slot.konkr.roms.RomUnit
import fyi.slot.konkr.roms.romKey
import org.junit.Assert.assertEquals
import org.junit.Test

class SetupPickTest {
    private val files = ArrayList<RomServerFile>()
    private val units = ArrayList<RomUnit>()

    private fun unit(id: String, vararg paths: String, size: Long = 100, title: String? = null, ignored: String? = null) {
        for (p in paths) files.add(RomServerFile(p, size, null, null, 0L, id, ignored))
        val primary = paths.first()
        units.add(RomUnit(id, primary.substringBefore('/'), title ?: primary.substringAfterLast('/').substringBeforeLast('.'),
            if (paths.size > 1) "discs" else "single", primary, paths.toList(), emptyList()))
    }

    private fun offer(saves: Map<String, List<String>>, present: Set<String> = emptySet()) =
        SetupPick.offer(RomIndexData(true, "", files, units), saves, present)

    private fun picked(saves: Map<String, List<String>>) = offer(saves).withSaves.unitIds

    @Test fun stemsMatchWithoutSuffixAndCase() {
        unit("a", "gba/Metroid Fusion.gba")
        assertEquals(setOf("a"), picked(mapOf("mGBA" to listOf("metroid fusion.srm"))))
        assertEquals(setOf("a"), picked(mapOf("gpSP" to listOf("Metroid Fusion [1a2b3c4d].srm"))))
        assertEquals(setOf("a"), picked(mapOf("mGBA" to listOf("Metroid Fusion [1a2b3c4d5e6f].rtc"))))
    }

    @Test fun aRomNameEndingInHexIsTakenWholeFirst() {
        unit("plain", "gba/Game.gba")
        unit("crc", "gba/Game [1A2B3C4D].gba")
        assertEquals(setOf("crc"), picked(mapOf("mGBA" to listOf("Game [1A2B3C4D].srm"))))
    }

    @Test fun oneSaveTakesEveryRomOfThatName() {
        unit("a", "gba/Game.gba")
        unit("b", "gba/hacks/Game.gba")
        assertEquals(setOf("a", "b"), picked(mapOf("mGBA" to listOf("Game.srm"))))
    }

    @Test fun theCoreDecidesTheSystem() {
        unit("gb", "gb/Tetris.gb")
        unit("gbc", "gbc/Tetris.gbc")
        unit("gba", "gba/Tetris.gba")
        unit("nes", "nes/Tetris.nes")
        unit("psp", "psp/Tetris.iso")
        assertEquals(setOf("gb", "gbc", "gba"), picked(mapOf("mGBA" to listOf("Tetris.srm"))))
        assertEquals(setOf("gb", "gbc"), picked(mapOf("Gambatte" to listOf("Tetris.srm"))))
        assertEquals(setOf("nes"), picked(mapOf("FCEUmm" to listOf("Tetris.srm"))))
    }

    @Test fun extraSaveFilesCountForTheirCoreOnly() {
        unit("n", "neogeo/mslug.neo")
        assertEquals(setOf("n"), picked(mapOf("Geolith" to listOf("mslug.nv"))))
        assertEquals(emptySet<String>(), picked(mapOf("mGBA" to listOf("mslug.nv", "mslug.state", "notes.txt"))))
        assertEquals(0, offer(mapOf("mGBA" to listOf("notes.txt"), "_ids" to listOf("x.srm"))).savesWithoutGame)
    }

    @Test fun discSetsGoByTitle() {
        unit("ff", "psx/Final Quest (Disc 1).chd", "psx/Final Quest (Disc 2).chd", title = "Final Quest")
        assertEquals(setOf("ff"), picked(mapOf("PCSX-ReARMed" to listOf("Final Quest.srm"))))
        assertEquals(200L, offer(mapOf("PCSX-ReARMed" to listOf("Final Quest.srm"))).withSaves.bytes)
    }

    @Test fun savesWithoutAGameAreCountedOnce() {
        unit("a", "gba/Here.gba")
        val saves = mapOf(
            "mGBA" to listOf("Gone.srm", "Gone.rtc", "Gone [1a2b3c4d].srm", "Here.srm", "Also Gone.srm"),
            "gpSP" to listOf("Here.srm", "gone.srm"),
        )
        assertEquals(2, offer(saves).savesWithoutGame)
    }

    @Test fun whatIsHereOrIgnoredIsNotFetched() {
        unit("here", "gba/A.gba", size = 5)
        unit("new", "gba/B.gba", size = 7)
        unit("no", "gba/C.gba", ignored = "server:*")
        unit("shelfless", "bios/D.bin")
        val o = offer(mapOf("mGBA" to listOf("A.srm", "B.srm", "C.srm")), setOf(romKey("gba/A.gba")))
        assertEquals(SetupSet(setOf("new"), 7), o.withSaves)
        assertEquals(SetupSet(setOf("new"), 7), o.everything)
        assertEquals(listOf(SetupSystem("gba", 1, 7)), o.systems)
        assertEquals(1, o.savesWithoutGame) // C: the server ignores it
    }
}
