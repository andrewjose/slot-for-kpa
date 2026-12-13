package fyi.slot.konkr.saves

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileSaveStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun store(): Pair<FileSaveStore, File> {
        val root = tmp.newFolder("root")
        return FileSaveStore(root) to root
    }

    @Test fun writeReadRoundTripCreatesParents() {
        val (s, _) = store()
        assertTrue(s.write("mGBA/Game.srm", byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(1, 2, 3), s.read("mGBA/Game.srm"))
        assertTrue(s.exists("mGBA/Game.srm"))
        assertTrue(s.exists("mGBA"))
        assertFalse(s.exists("mGBA/Other.srm"))
        assertNull(s.read("mGBA/Other.srm"))
    }

    @Test fun overwriteReplacesAndLeavesNoTemp() {
        val (s, root) = store()
        s.write("a/x.srm", byteArrayOf(1))
        s.write("a/x.srm", byteArrayOf(9, 9))
        assertArrayEquals(byteArrayOf(9, 9), s.read("a/x.srm"))
        assertEquals(listOf("x.srm"), File(root, "a").list()!!.toList())
    }

    @Test fun createOnlyKeepsExisting() {
        val (s, _) = store()
        assertTrue(s.write("x.srm", byteArrayOf(1), createOnly = true))
        assertFalse(s.write("x.srm", byteArrayOf(2), createOnly = true))
        assertArrayEquals(byteArrayOf(1), s.read("x.srm"))
    }

    @Test fun readHonoursLimit() {
        val (s, _) = store()
        s.write("big.srm", ByteArray(100))
        assertNull(s.read("big.srm", limit = 99))
        assertEquals(100, s.read("big.srm", limit = 100)!!.size)
    }

    @Test fun listIsSortedAndTellsDirsFromFiles() {
        val (s, _) = store()
        s.write("b.srm", byteArrayOf(1, 2))
        s.write("a.srm", byteArrayOf(1))
        s.mkdirs("dir")
        val names = s.list("").map { it.name }
        assertEquals(listOf("a.srm", "b.srm", "dir"), names)
        val dir = s.list("").first { it.name == "dir" }
        assertTrue(dir.isDir)
        assertEquals(2L, s.list("").first { it.name == "b.srm" }.size)
        assertEquals(emptyList<SaveStore.Entry>(), s.list("missing"))
    }

    @Test fun statAndMtime() {
        val (s, _) = store()
        s.write("c/Game.srm", byteArrayOf(1))
        assertTrue(s.setMtime("c/Game.srm", 1_700_000_000_000L))
        val e = s.stat("c/Game.srm")!!
        assertEquals(1_700_000_000_000L, e.mtime)
        assertFalse(e.isDir)
        assertTrue(s.stat("c")!!.isDir)
        assertNull(s.stat("c/none"))
        assertFalse(s.setMtime("c/none", 5))
    }

    @Test fun unsafePathsAreRefused() {
        val (s, _) = store()
        for (bad in listOf("../x.srm", "a/../../x", "/abs", "a//b", "a/./b", "a\\b", "a/")) {
            assertThrows(bad, IllegalArgumentException::class.java) { s.write(bad, byteArrayOf(1)) }
            assertThrows(bad, IllegalArgumentException::class.java) { s.read(bad) }
        }
    }

    @Test fun deleteTreeRemovesOnlyUnderBackups() {
        val (s, root) = store()
        s.write("_backups/mGBA/Game/20261201-101010-manual/Game.srm", byteArrayOf(1))
        s.write("_backups/mGBA/Game/20261201-111111-import/Game.srm", byteArrayOf(2))
        s.write("mGBA/Game.srm", byteArrayOf(3))
        assertTrue(s.deleteTree("_backups/mGBA/Game/20261201-101010-manual"))
        assertFalse(s.exists("_backups/mGBA/Game/20261201-101010-manual"))
        assertTrue(s.exists("_backups/mGBA/Game/20261201-111111-import/Game.srm"))
        assertFalse(s.deleteTree("_backups/mGBA/Game/none"))
        assertTrue(File(root, "mGBA/Game.srm").exists())
    }

    @Test fun deleteTreeRefusesEverythingElse() {
        val (s, root) = store()
        s.write("mGBA/Game.srm", byteArrayOf(3))
        s.write("_backups/x/y/z.srm", byteArrayOf(4))
        for (bad in listOf("", "mGBA", "mGBA/Game.srm", "_backups", "_backups/", "_backupsX/y",
            "_backups/../mGBA", "_backups/x/../../mGBA", "/_backups/x", "backups/x", "_BACKUPS/x")) {
            assertThrows(bad, IllegalArgumentException::class.java) { s.deleteTree(bad) }
        }
        assertTrue(File(root, "mGBA/Game.srm").exists())
        assertTrue(File(root, "_backups/x/y/z.srm").exists())
    }

    @Test fun symlinkOutOfTheStoreIsRefused() {
        val (s, root) = store()
        val outside = tmp.newFolder("outside")
        File(outside, "secret.srm").writeBytes(byteArrayOf(7))
        try {
            java.nio.file.Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
        } catch (e: Exception) {
            return // symlinks unavailable here
        }
        assertThrows(IllegalArgumentException::class.java) { s.read("link/secret.srm") }
    }

    @Test fun pathHelpers() {
        assertEquals("a/b", SaveStorePaths.join("a", "b"))
        assertEquals("b", SaveStorePaths.join("", "b"))
        assertEquals("", SaveStorePaths.normalize(""))
        assertEquals("_backups/x", SaveStorePaths.requireBackupsPath("_backups/x"))
    }
}
