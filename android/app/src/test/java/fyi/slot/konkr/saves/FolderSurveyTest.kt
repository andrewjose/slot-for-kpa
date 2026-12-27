package fyi.slot.konkr.saves

import fyi.slot.konkr.saves.testutil.MemorySaveStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class FolderSurveyTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun store(vararg entries: SaveStore.Entry, fails: Boolean = false): SaveStore = object : SaveStore by MemorySaveStore() {
        override fun list(dir: String): List<SaveStore.Entry> = if (fails) throw IOException("no") else entries.toList()
    }

    private fun entry(name: String, size: Long = 5, isDir: Boolean = false) = SaveStore.Entry(name, isDir, size, 7)

    private fun take(store: SaveStore) = FolderSurvey.take(store, setOf("mGBA")) { true }

    @Test fun overARealFolder() {
        val root = tmp.newFolder()
        File(root, "mGBA").mkdirs()
        File(root, "mGBA/Zelda.state.auto").writeText("abc")
        val look = take(FileSaveStore(root))!!
        assertEquals(3L, (look.file("mGBA", "Zelda.state.auto") as FolderSurvey.Seen.File).size)
        assertEquals(FolderSurvey.Seen.Absent, look.file("mGBA", "Metroid.state.auto"))
        assertEquals(FolderSurvey.Seen.Unknown, look.file("Geolith", "Zelda.state.auto"))
    }

    @Test fun whatAListingCannotTellIsUnknown() {
        val look = take(store(entry("a", isDir = true), entry("b", size = 0), entry("Zelda"), entry("zelda"), entry("Upper"), entry("d"), entry("d")))!!
        for (name in listOf("a", "b", "Zelda", "upper", "d")) assertEquals(name, FolderSurvey.Seen.Unknown, look.file("mGBA", name))
        assertEquals(FolderSurvey.Seen.File(5, 7), look.file("mGBA", "Upper"))
    }

    @Test fun noRootOrNoListingMeansNoSurvey() {
        assertNotNull(take(store()))
        assertNull(FolderSurvey.take(store(), setOf("mGBA")) { false })
        var asked = 0
        assertNull(FolderSurvey.take(store(), setOf("mGBA")) { ++asked == 1 }) // gone while it was listed
        assertNull(take(store(fails = true)))
    }
}
