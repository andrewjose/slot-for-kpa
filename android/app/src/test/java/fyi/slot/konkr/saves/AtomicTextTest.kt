package fyi.slot.konkr.saves

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AtomicTextTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun names(dir: File) = dir.list()!!.sorted()

    @Test fun writesContentAndLeavesNoTemp() {
        val f = File(tmp.root, "marks.tsv")
        AtomicText.write(f, "héllo\n")
        assertEquals("héllo\n", f.readText(Charsets.UTF_8))
        assertEquals(listOf("marks.tsv"), names(tmp.root))
    }

    @Test fun replacesAnExistingFile() {
        val f = File(tmp.root, "index.tsv")
        f.writeText("old old old")
        AtomicText.write(f, byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), f.readBytes())
        assertEquals(listOf("index.tsv"), names(tmp.root))
    }

    @Test fun createsTheParentFolder() {
        val f = File(tmp.root, "a/b/c.tsv")
        AtomicText.write(f, "x")
        assertEquals("x", f.readText())
    }

    @Test fun aFailedWriteKeepsTheOldFileAndNoTemp() {
        val f = File(tmp.root, "keep")
        f.mkdirs()
        File(f, "inside").writeText("old") // a non-empty folder in the way: the rename must fail
        assertThrows(IOException::class.java) { AtomicText.write(f, "new") }
        assertEquals("old", File(f, "inside").readText())
        assertEquals(listOf("keep"), names(tmp.root))
    }

    @Test fun onlyAnEmptyFileIsReported() {
        val seen = ArrayList<String>()
        val before = AtomicText.warn
        AtomicText.warn = { seen.add(it) }
        try {
            AtomicText.noteEmpty(File("index.tsv"), "x")
            assertTrue(seen.isEmpty())
            AtomicText.noteEmpty(File("index.tsv"), "")
            assertEquals(1, seen.size)
            assertFalse(seen[0].isEmpty())
        } finally {
            AtomicText.warn = before
        }
    }
}
