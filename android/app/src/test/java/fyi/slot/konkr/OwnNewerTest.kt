package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** When slot.'s own save counts as one that never reached the save folder (docs/cloud-saves.md, section 12). */
class OwnNewerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun newer(core: String, name: String) = RetroArchStorage.ownNewer(tmp.root, "tree", core, name)

    /** [text] is slot.'s own and the folder's; the print is as after an eject. */
    private fun copied(core: String, name: String, text: String): File {
        val own = File(tmp.root, "Saves/$core/$name").apply { parentFile!!.mkdirs(); writeText(text) }
        RetroArchStorage.syncPrint(tmp.root, core, name).apply {
            parentFile!!.mkdirs()
            writeText(FolderCopies.print("tree", RetroArchStorage.digestOf(own.readBytes()), FolderCopies.mark(own)))
        }
        return own
    }

    @Test fun aSaveThatWasTakenOverIsNotAnUncopiedOne() {
        for ((core, ext) in listOf("mGBA" to "srm", "Geolith" to "mcr")) {
            val own = copied(core, "Game (USA) v1.1.$ext", "old")
            assertFalse(newer(core, own.name))
            own.writeText("from Game (folder)")
            assertTrue(newer(core, own.name))
            val note = RetroArchStorage.takenOver(tmp.root, core, "Game (USA) v1.1").apply { writeText("newer") }
            assertFalse("$core: the first launch looks at both", newer(core, own.name))
            assertTrue(note.delete()) // that launch is over: a crash counts again
            assertTrue(newer(core, own.name))
        }
    }

    @Test fun theExtraSaveFilesAreMarkedExactly() {
        for ((core, ext) in listOf("Geolith" to "nv", "Geolith" to "mcr", "Beetle NeoPop" to "flash", "RACE" to "ngf", "Nestopia" to "sav")) {
            val own = copied(core, "Game.$ext", "old")
            assertEquals(FolderCopies.mark(own), RetroArchStorage.TransferItem(core, own, false).mark())
            // the clock was set back between the eject and the crash
            own.writeText("played on")
            own.setLastModified(1_000_000_000_000L)
            assertTrue("$core $ext", newer(core, own.name))
        }
        assertNull(RetroArchStorage.TransferItem("mGBA", File("Game.state1"), true).mark())
    }
}
