package fyi.slot.konkr.roms

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RomUnitsTest {
    private fun filesOf(c: JSONObject) = RomVectors.strings(c.getJSONArray("files"))

    private fun sheetsOf(c: JSONObject): Map<String, String> {
        val s = c.getJSONObject("sheets")
        return s.keys().asSequence().associateWith { s.getString(it) }
    }

    @Test fun unitVectors() {
        val cases = RomVectors.load("units.json").getJSONArray("cases")
        assertEquals(7, cases.length())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val got = RomUnits.group(filesOf(c), sheetsOf(c)).sortedBy { it.primary }
            val want = c.getJSONArray("units")
            val wantList = (0 until want.length()).map { want.getJSONObject(it) }.sortedBy { it.getString("primary") }
            assertEquals("$name: unit count", wantList.size, got.size)
            for ((u, w) in got.zip(wantList)) {
                assertEquals("$name: primary", w.getString("primary"), u.primary)
                assertEquals("$name: kind", w.getString("kind"), u.kind)
                assertEquals("$name: title", w.getString("title"), u.title)
                assertEquals("$name: files", RomVectors.strings(w.getJSONArray("files")), u.files)
                assertEquals("$name: missing", RomVectors.strings(w.getJSONArray("missing")), u.missing)
            }
        }
    }

    @Test fun unitIdMatchesPythonReference() {
        // values produced by docs/rom-sync-spec/reference/romsync_ref.py (sha256(lower(system)\nlower(primary))[:12])
        assertEquals("b951b8193efb", RomUnits.unitId("psx", "psx/Crash (USA).cue"))
        assertEquals("63e4090b08b8", RomUnits.unitId("psx", "psx/Fear Effect (USA).m3u"))
        assertEquals("015da02235c8", RomUnits.unitId("psx", "psx/Parasite Eve (USA) (Disc 1).chd"))
        assertEquals("c97b5360ea43", RomUnits.unitId("dreamcast", "dreamcast/Shenmue/disc.gdi"))
        assertEquals("25e7347c5b21", RomUnits.unitId("neogeo", "neogeo/Metal Slug 3.neo"))
        // case-insensitive and non-ASCII safe: the same id for a differently cased path
        assertEquals("03787d2ace3c", RomUnits.unitId("PSX", "PSX/Pok\u00e9mon.chd"))
        assertEquals(RomUnits.unitId("psx", "psx/pok\u00e9mon.chd"), RomUnits.unitId("PSX", "PSX/POK\u00c9MON.chd"))
        val u = RomUnits.group(listOf("psx/Crash (USA).cue"), mapOf("psx/Crash (USA).cue" to "")).single()
        assertEquals("b951b8193efb", u.id)
    }

    @Test fun claimOrderAndPaths() {
        // an m3u takes its discs' sheets and members; the cue is not a unit of its own
        val files = listOf("psx/G.m3u", "psx/G1.cue", "psx/G1.bin", "psx/Other.chd")
        val units = RomUnits.group(files, mapOf(
            "psx/G.m3u" to "\uFEFF#EXTM3U\r\nG1.cue\r\n../etc/passwd\r\n/abs.cue\r\n",
            "psx/G1.cue" to "FILE \"G1.bin\" BINARY\n"))
        assertEquals(listOf("psx/G.m3u", "psx/Other.chd"), units.map { it.primary })
        assertEquals(listOf("psx/G.m3u", "psx/G1.bin", "psx/G1.cue"), units[0].files)
        assertEquals(emptyList<String>(), units[0].missing)
    }

    @Test fun matchesAreCaseInsensitiveAndDeduplicated() {
        val units = RomUnits.group(listOf("psx/G.cue", "psx/g (track 1).BIN"),
            mapOf("psx/G.cue" to "FILE \"G (Track 1).bin\" BINARY\nFILE \"G (Track 1).bin\" BINARY\n"))
        assertEquals(1, units.size)
        assertEquals(listOf("psx/G.cue", "psx/g (track 1).BIN"), units[0].files)
    }

    @Test fun m3uListsAtMostSixteenEntries() {
        val names = (1..18).map { "psx/d$it.chd" }
        val u = RomUnits.group(names + "psx/L.m3u", mapOf("psx/L.m3u" to names.joinToString("\n") { it.substringAfter('/') }))
        val m3u = u.first { it.kind == "m3u" }
        assertEquals(17, m3u.files.size) // the playlist and 16 discs
        assertEquals(2, u.count { it.kind == "single" })
    }

    @Test fun discTags() {
        assertEquals(2, RomUnits.discNumber("Fear Effect (USA) (Disc 2).chd"))
        assertEquals(1, RomUnits.discNumber("Xenogears [Disc 1][Retranslated].chd"))
        assertEquals(3, RomUnits.discNumber("Game (CD 3 of 4).pbp"))
        assertNull(RomUnits.discNumber("Crash Bandicoot (USA).chd"))
        assertEquals("Xenogears [Retranslated]", RomUnits.discGameName("Xenogears [Disc 1][Retranslated].chd"))
    }
}
