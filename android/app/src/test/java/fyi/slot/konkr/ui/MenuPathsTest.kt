package fyi.slot.konkr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A text that sends the player to a menu must name one that exists (review finding 5). The tree is what the menus
 * have: runtime.rs LIBRARY_ROWS, SAVES_ROWS, ROM_SYNC_ROWS and the pages behind them.
 */
class MenuPathsTest {
    private val paths = setOf(
        "Library > ROM Folder", "Library > BIOS Folder",
        "Library > Saves", "Library > Saves > Cloud Saves", "Library > Saves > Save Folder",
        "Library > Saves > Clean Up Save Names",
        "Library > ROM Sync > Sync Settings", "Library > ROM Sync > Sync Settings > Ignore Rules",
        "Library > ROM Sync > Sync Settings > Needs You", "Library > ROM Sync > Server Library",
        "Settings > Interface", "Settings > Interface > Save Log",
        "Save Backups > Backups",
        "Cloud Saves > Sync Now", "Cloud Saves > Options",
        "Android Settings > Apps",
    )
    private val path = Regex("(Android Settings|Library|Settings|Save Backups|Cloud Saves)( > [A-Z][A-Za-z]*( [A-Z][A-Za-z]*)*)+")
    private val literal = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")

    @Test fun everyMenuPathInAShownTextExists() {
        val sources = File("src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue("run from android/app", sources.size > 50)
        val found = LinkedHashMap<String, String>()
        for (file in sources) file.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/") }.forEach { line ->
            for (text in literal.findAll(line)) for (hit in path.findAll(text.groupValues[1])) found[hit.value] = "${file.name}: ${text.value}"
        }
        assertTrue("found only $found", found.size >= 8)
        assertEquals(emptyMap<String, String>(), found.filterKeys { it !in paths })
    }
}
