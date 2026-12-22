package fyi.slot.konkr.roms

import fyi.slot.konkr.RomLibrary
import fyi.slot.konkr.Systems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RomSystemsTest {
    @Test fun equalsTheSharedVectors() {
        val v = RomVectors.load("systems.json")
        val shelves = v.getJSONObject("shelves")
        assertEquals(shelves.length(), RomSystems.TABLE.size)
        for ((shelf, names) in RomSystems.TABLE) {
            assertEquals(shelf, RomVectors.strings(shelves.getJSONArray(shelf)), names)
            assertEquals("slot's own name comes first", shelf, names.first())
        }
        val resolve = v.getJSONArray("resolve")
        assertTrue(resolve.length() > 0)
        for (i in 0 until resolve.length()) {
            val c = resolve.getJSONObject(i)
            val want = if (c.isNull("shelf")) null else c.getString("shelf")
            assertEquals(c.getString("dir"), want, RomSystems.platformOf(c.getString("dir")))
        }
    }

    @Test fun noNameIsInTwoShelves() {
        val all = RomSystems.TABLE.values.flatten()
        assertEquals(all.size, all.toSet().size)
        assertEquals(ROM_SLOT_SYSTEMS, RomSystems.SHELVES)
    }

    @Test fun noNameIsOneTheScanSkips() {
        for (name in RomSystems.TABLE.values.flatten()) assertTrue(name, name !in RomLibrary.OTHER_SYSTEM_DIRECTORIES)
    }

    @Test fun everyDiscShelfNameIsItsSystemsFolder() {
        val checks: List<Pair<String, (String) -> Boolean>> = listOf(
            "tgcd" to { n -> Systems.isTgcdFolder(n) }, "psp" to { n -> Systems.isPspFolder(n) },
            "ps2" to { n -> Systems.isPs2Folder(n) }, "saturn" to { n -> Systems.isSaturnFolder(n) },
            "dreamcast" to { n -> Systems.isDreamcastFolder(n) })
        for ((shelf, isFolder) in checks) for (name in RomSystems.names(shelf)) assertTrue(name, isFolder(name))
        for (name in RomSystems.names("psx")) assertTrue(name, checks.none { (_, isFolder) -> isFolder(name) })
    }
}
