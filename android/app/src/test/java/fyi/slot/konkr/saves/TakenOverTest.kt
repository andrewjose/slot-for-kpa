package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TakenOverTest {
    @get:Rule val tmp = TemporaryFolder()
    private val kept = ArrayList<String>()
    private val forgotten = ArrayList<String>()
    private var works = true
    private var inLibrary = true

    private fun put(path: String, text: String) = File(tmp.root, path).apply { parentFile!!.mkdirs(); writeText(text) }
    private fun note(vararg lines: String) = put("Saves/TakenOver/n.tsv", lines.joinToString("") { it.replace('|', '\t') + "\n" })
    private fun taken() = TakenOver(tmp.root,
        keep = { core, name, files, label ->
            if (works) kept.add("$core/$name $label " + files.toSortedMap().map { "${it.key}=${String(it.value)}" })
            works
        },
        forgetSynced = { core, name, all -> forgotten.add("$core/$name $all") },
        stateStores = { _, _ -> if (inLibrary) listOf(FileSaveStore(File(tmp.root, "States")), FileSaveStore(File(tmp.root, "sd"))) else null })

    @Test fun theOtherSavesGoToSaveBackupsOnce() {
        put("Saves/FolderBackups/mGBA/Game.1.srm", "old")
        put("Saves/FolderBackups/mGBA/Game.1.rtc", "clock")
        put("Saves/mGBA/Game (ROMs).srm", "copy")
        val note = note("save|mGBA|Game|Game|srm|Saves/FolderBackups/mGBA/Game.1.srm", "save|mGBA|Game|Game|rtc|Saves/FolderBackups/mGBA/Game.1.rtc",
            "save|mGBA|Game|Game (ROMs)|srm|Saves/mGBA/Game (ROMs).srm")
        assertEquals(2, taken().settle())
        assertEquals(listOf("mGBA/Game from before the update [rtc=clock, srm=old]", "mGBA/Game was \"Game (ROMs)\" [srm=copy]"), kept)
        assertFalse(note.exists())
        assertEquals(0, taken().settle())
        assertTrue("the files stay", File(tmp.root, "Saves/mGBA/Game (ROMs).srm").isFile)
    }

    @Test fun whatFailsIsDoneTheNextTime() {
        put("Saves/mGBA/x.srm", "x")
        val note = note("name|mGBA|Game|save", "name|gpSP|Game|all", "save|mGBA|Game|Game|srm|Saves/mGBA/x.srm")
        works = false
        assertEquals(0, taken().settle())
        assertTrue(note.isFile)
        assertEquals(listOf("mGBA/Game false", "gpSP/Game true"), forgotten)
        works = true
        assertEquals(1, taken().settle())
    }

    @Test fun aPathOutsideTheSavesIsNotRead() {
        put("secret", "x")
        note("save|mGBA|Game|Game|srm|Saves/../secret")
        assertEquals(0, taken().settle())
        assertTrue(kept.isEmpty())
    }

    @Test fun statesOfADiscSetGetTheNewNameNeverOverOneThatIsThere() {
        for (root in listOf("States", "sd")) {
            put("$root/PCSX-ReARMed/Set (SD).state.auto", "auto")
            put("$root/PCSX-ReARMed/Set (SD).state1", "one")
            put("$root/PCSX-ReARMed/Set (SD).state1.png", "picture")
            put("$root/PCSX-ReARMed/Set (SD) 2.state1", "another game")
        }
        put("sd/PCSX-ReARMed/Set.state1", "there")
        val note = note("states|PCSX-ReARMed|Set (SD)|Set")
        inLibrary = false
        taken().settle()
        assertTrue("not in the library yet", note.isFile)
        inLibrary = true
        taken().settle()
        assertFalse(note.exists())
        val text = { path: String -> File(tmp.root, path).takeIf { it.isFile }?.readText() }
        assertEquals("one", text("States/PCSX-ReARMed/Set.state1"))
        assertEquals("picture", text("States/PCSX-ReARMed/Set.state1.png"))
        assertEquals("auto", text("sd/PCSX-ReARMed/Set.state.auto"))
        assertEquals("there", text("sd/PCSX-ReARMed/Set.state1"))
        assertEquals("one", text("sd/PCSX-ReARMed/Set (SD).state1"))
        assertEquals(8 + 3 + 3, listOf("States", "sd").sumOf { File(tmp.root, "$it/PCSX-ReARMed").list()!!.size })
    }
}
