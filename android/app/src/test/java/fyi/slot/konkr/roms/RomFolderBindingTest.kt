package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RomFolderBindingTest {
    private fun bind(
        server: List<String>,
        trees: Map<String, List<String>> = emptyMap(),
        all: List<String> = listOf("t1"),
        own: Map<String, String> = emptyMap(),
        mains: Map<String, String> = emptyMap(),
        complete: Boolean = true,
        ownNames: Map<String, String> = emptyMap(),
    ) = RomFolderBinding.bind(server, complete, own, all, { trees[it].orEmpty() }, mains, ownNames)

    private fun RomBinding.at(dir: String): Pair<String, String>? = folders[dir]?.let { it.tree to it.prefix }

    private fun RomBinding.shelf(shelf: String) = folders.values.filter { it.shelf == shelf }.map { it.dir }.sorted()

    @Test fun exactNameWinsOverAnAlias() {
        val b = bind(listOf("genesis"), mapOf("t1" to listOf("md"), "t2" to listOf("Genesis")), all = listOf("t1", "t2"))
        assertEquals("t2" to "Genesis", b.at("genesis"))
        assertNull(b.folders["md"])
        assertEquals(listOf("md on this device is not synced; the server uses genesis"), b.notes)
    }

    @Test fun anAliasIsUsedOnceAndOnlyWhenNoServerFolderHasThatName() {
        val one = bind(listOf("wonderswan", "wonderswancolor"), mapOf("t1" to listOf("ws")))
        assertEquals("t1" to "ws", one.at("wonderswan"))
        assertEquals("t1" to "wonderswancolor", one.at("wonderswancolor"))
        assertNull(one.folders["ws"])
        assertTrue(one.notes.isEmpty())
        // md is a server folder of its own, so genesis does not borrow the device's md folder.
        val two = bind(listOf("md", "genesis"), mapOf("t1" to listOf("md")))
        assertEquals("t1" to "md", two.at("md"))
        assertEquals("t1" to "genesis", two.at("genesis"))
        val alias = bind(listOf("Genesis"), mapOf("t1" to listOf("md")))
        assertEquals("t1" to "md", alias.at("genesis"))
        assertEquals("md", alias.folders.getValue("genesis").deviceName)
    }

    @Test fun existingInstallsKeepTheirFolders() {
        // Server folders with slot's names (or none yet): the same places romFolderFor chose.
        val trees = mapOf("t1" to listOf("PSX"), "t2" to listOf("snes"))
        val b = bind(listOf("psx", "snes", "nes"), trees, all = listOf("t1", "t2"))
        for (shelf in RomSystems.SHELVES) {
            val old = romFolderFor(shelf, null, listOf("t1", "t2")) { trees[it].orEmpty() }
            assertEquals(shelf, old, b.at(shelf))
        }
        assertEquals(RomSystems.SHELVES, b.folders.keys)
    }

    @Test fun aNewServerFolderKeepsTheServersSpelling() {
        assertEquals("t1" to "MegaDrive", bind(listOf("MegaDrive")).at("megadrive"))
        assertNull(bind(listOf("MegaDrive")).folders["md"])
    }

    @Test fun deviceFoldersUploadUnderTheirOwnNameWhenTheServerHasNone() {
        val b = bind(emptyList(), mapOf("t1" to listOf("Genesis")))
        assertEquals(listOf("genesis"), b.shelf("md"))
        assertEquals("t1" to "Genesis", b.at("genesis"))
        assertEquals("t1" to "nes", b.at("nes"))
        assertTrue(b.notes.isEmpty())
    }

    @Test fun noSecondServerFolderIsStarted() {
        val b = bind(listOf("genesis"), mapOf("t1" to listOf("genesis", "megadrive")))
        assertEquals(listOf("genesis"), b.shelf("md"))
        assertEquals(listOf("megadrive on this device is not synced; the server uses genesis"), b.notes)
    }

    @Test fun ownFolderHasAMainAndSubFolders() {
        val b = bind(listOf("genesis", "megadrive"), mapOf("own" to listOf("MegaDrive", "hacks")), own = mapOf("md" to "own"))
        assertEquals("own" to "", b.at("genesis"))
        assertEquals("own" to "MegaDrive", b.at("megadrive"))
        assertEquals("genesis", b.mainDirs["md"])
        val main = b.folders.getValue("genesis")
        assertEquals(setOf("megadrive"), main.exclude)
        assertTrue(main.keeps("Sonic.md"))
        assertTrue(main.keeps("hacks/Sonic.md"))
        assertTrue(!main.keeps("MegaDrive/Sonic.md"))
    }

    @Test fun ownFolderPrefersSlotsNameAsMain() {
        val b = bind(listOf("genesis", "md"), own = mapOf("md" to "own"))
        assertEquals("own" to "", b.at("md"))
        assertEquals("own" to "genesis", b.at("genesis"))
    }

    @Test fun theMainIsKeptWhenASiblingAppears() {
        val b = bind(listOf("md", "genesis"), own = mapOf("md" to "own"), mains = mapOf("md" to "genesis"))
        assertEquals("own" to "", b.at("genesis"))
        assertEquals("own" to "md", b.at("md"))
        assertEquals("genesis", b.mainDirs["md"])
    }

    @Test fun aNewMainOnlyOnACompleteListing() {
        val partial = bind(listOf("genesis"), own = mapOf("md" to "own"), mains = mapOf("md" to "md"), complete = false)
        assertEquals("own" to "", partial.at("md"))
        assertEquals("own" to "genesis", partial.at("genesis"))
        assertEquals("md", partial.mainDirs["md"])
        val full = bind(listOf("genesis"), own = mapOf("md" to "own"), mains = mapOf("md" to "md"))
        assertEquals("own" to "", full.at("genesis"))
        assertNull(full.folders["md"])
        assertEquals("genesis", full.mainDirs["md"])
        // A first choice from an incomplete listing is not remembered.
        assertNull(bind(listOf("genesis"), own = mapOf("md" to "own"), complete = false).mainDirs["md"])
    }

    @Test fun ownFolderWithNothingOnTheServer() {
        val plain = bind(emptyList(), own = mapOf("md" to "own"))
        assertEquals("own" to "", plain.at("md"))
        assertNull(plain.mainDirs["md"])
        val named = bind(emptyList(), own = mapOf("md" to "own"), ownNames = mapOf("md" to "Genesis"))
        assertEquals("own" to "", named.at("genesis"))
        val kept = bind(emptyList(), own = mapOf("md" to "own"), mains = mapOf("md" to "megadrive"), ownNames = mapOf("md" to "Genesis"))
        assertEquals("own" to "", kept.at("megadrive"))
    }

    @Test fun noRomFolderNoBinding() {
        assertTrue(bind(listOf("genesis", "pcengine"), all = emptyList()).folders.isEmpty())
    }

    /** An empty genesis folder appears next to the md folder in use: md's games must still be seen as here. */
    @Test fun aFolderLeftOutIsReportedForTheSiblingScan() {
        val b = bind(listOf("genesis"), mapOf("t1" to listOf("MD", "genesis")))
        assertEquals("t1" to "genesis", b.at("genesis"))
        assertEquals(listOf(RomBoundFolder("md", "md", "t1", "MD")), b.unsynced)
        assertTrue(bind(listOf("genesis"), mapOf("t1" to listOf("MD"))).unsynced.isEmpty())
        val server = RomIndexData(true, "", listOf(RomServerFile("genesis/Sonic.md", 10, "sha256:s", null, 0L, null, null)), emptyList())
        val p = RomSyncPlan.plan(RomPlanInput(run = RomRun.AUTO, systems = listOf("genesis"), index = server, local = emptyList(),
            modes = mapOf("genesis" to RomMode.AUTO), siblings = listOf(RomLocalFile("md/Sonic.md", 10, 1L)), localHash = { "sha256:s" }))
        assertEquals(RomClass.ELSEWHERE, p.classOf("genesis/Sonic.md"))
        assertEquals(0, p.count(RomOp.GET))
    }
}
