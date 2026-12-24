package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SaveIndexTest {
    @get:Rule val tmp = TemporaryFolder()

    private val k1 = SaveKey("mGBA", "Game", "srm")
    private val k2 = SaveKey("Geolith", "Fight [1a2b3c4d]", "nv")

    private fun file(): File = File(tmp.root, "SaveIndex/index.tsv")

    @Test fun missingFileIsEmpty() {
        val idx = SaveIndex.open(file())
        assertEquals(emptyList<SaveIndexEntry>(), idx.all())
        assertNull(idx.get(k1))
    }

    @Test fun updatePersistsAndReloads() {
        val f = file()
        val idx = SaveIndex.open(f)
        idx.update(k1) { it.copy(mirrorSha = "aa", mirroredAt = 100) }
        idx.update(k2) { it.copy(cloudBaseSha = "bb", cloudEtag = "\"sha256-bb\"", cloudSyncedAt = 200) }
        idx.update(k1) { it.copy(cloudBaseSha = "cc") }
        assertNull(idx.lastWriteError)
        val again = SaveIndex.open(f)
        assertEquals(SaveIndexEntry(k1, "aa", 100, "cc", null, 0), again.get(k1))
        assertEquals(SaveIndexEntry(k2, null, 0, "bb", "\"sha256-bb\"", 200), again.get(k2))
        assertEquals(2, again.all().size)
    }

    @Test fun updateStartsFromBlankEntry() {
        val idx = SaveIndex.open(file())
        val e = idx.update(k1) { it.copy(mirrorSha = "x") }
        assertEquals(k1, e.key)
        assertEquals(0L, e.cloudSyncedAt)
        assertNull(e.cloudEtag)
    }

    @Test fun removeForgetsAndPersists() {
        val f = file()
        val idx = SaveIndex.open(f)
        idx.update(k1) { it.copy(mirrorSha = "a") }
        assertTrue(idx.remove(k1))
        assertFalse(idx.remove(k1))
        assertNull(SaveIndex.open(f).get(k1))
    }

    @Test fun writeIsAtomicNoTempLeftBehind() {
        val f = file()
        val idx = SaveIndex.open(f)
        repeat(5) { n -> idx.update(k1) { it.copy(mirroredAt = n.toLong()) } }
        assertEquals(listOf("index.tsv"), f.parentFile!!.list()!!.toList())
        assertTrue(f.readText().startsWith(SaveIndex.HEADER + "\n"))
    }

    @Test fun corruptLinesAreSkippedAndTheRestSurvives() {
        val f = file()
        f.parentFile!!.mkdirs()
        f.writeText(
            SaveIndex.HEADER + "\n" +
                "mGBA\tGame\tsrm\taa\t100\t\t\t0\n" +        // good
                "garbage line without tabs\n" +                 // bad
                "mGBA\tGame2\tsrm\taa\tnotanumber\t\t\t0\n" +   // bad number
                "mGBA\tGame3\tsrm\taa\t1\t\t\t0\textra\n" +     // too many fields
                "mGBA\t\tsrm\taa\t1\t\t\t0\n" +                 // empty stem
                "\n" +
                "# comment\n" +
                "Geolith\tFight\tnv\t\t0\tbb\t\"e\"\t7\n")       // good
        val idx = SaveIndex.open(f)
        assertEquals(2, idx.all().size)
        assertEquals("aa", idx.get(k1)!!.mirrorSha)
        assertEquals(7L, idx.get(SaveKey("Geolith", "Fight", "nv"))!!.cloudSyncedAt)
        // a later write drops the garbage but keeps the good rows
        idx.update(k1) { it.copy(mirroredAt = 5) }
        val text = f.readText()
        assertFalse(text.contains("garbage"))
        assertEquals(2, SaveIndex.open(f).all().size)
    }

    @Test fun laterDuplicateWins() {
        val rows = SaveIndex.parse("mGBA\tGame\tsrm\ta\t1\t\t\t0\nmGBA\tGame\tsrm\tb\t2\t\t\t0\n")
        assertEquals(1, rows.size)
        assertEquals("b", rows[0].mirrorSha)
    }

    @Test fun unwritableKeysAreNotStored() {
        val idx = SaveIndex.open(file())
        val bad = SaveKey("mGBA", "Ga\tme", "srm")
        idx.update(bad) { it.copy(mirrorSha = "x") }
        assertNull(idx.get(bad))
        assertEquals(0, idx.all().size)
        idx.update(k1) { it.copy(cloudEtag = "has\ttab") }
        assertNull(idx.get(k1))
    }

    @Test fun writeFailureIsReportedNotThrown() {
        // the index file's parent is a regular file, so nothing can be written
        val blocker = tmp.newFile("blocker")
        val idx = SaveIndex.open(File(blocker, "index.tsv"))
        val e = idx.update(k1) { it.copy(mirrorSha = "x") }
        assertEquals("x", e.mirrorSha)           // kept in memory
        assertEquals("x", idx.get(k1)!!.mirrorSha)
        assertTrue(idx.lastWriteError != null)
        assertFalse(idx.flush())
    }

    @Test fun roundTripThroughRenderAndParse() {
        val entries = listOf(
            SaveIndexEntry(k1, "aa", 1, "bb", "\"e\"", 2),
            SaveIndexEntry(k2),
        )
        assertEquals(entries, SaveIndex.parse(SaveIndex.render(entries)))
    }

    @Test fun clearCloudBasesResetsOnlyTheCloudFieldsWithOneWrite() {
        val f = file()
        val idx = SaveIndex.open(f)
        idx.update(k1) { it.copy(mirrorSha = "aa", mirroredAt = 100, cloudBaseSha = "cc", cloudEtag = "\"e1\"", cloudSyncedAt = 5) }
        idx.update(k2) { it.copy(cloudEtag = "\"e2\"") }
        val k3 = SaveKey("mGBA", "Other", "srm")
        idx.update(k3) { it.copy(mirrorSha = "zz", mirroredAt = 9) }
        assertEquals(2, idx.clearCloudBases())
        assertEquals(SaveIndexEntry(k1, "aa", 100, null, null, 0), idx.get(k1))
        assertEquals(SaveIndexEntry(k2), idx.get(k2))
        assertEquals(SaveIndexEntry(k3, "zz", 9, null, null, 0), idx.get(k3))
        // persisted
        val again = SaveIndex.open(f)
        assertTrue(again.all().none { it.cloudBaseSha != null || it.cloudEtag != null || it.cloudSyncedAt != 0L })
        assertEquals("aa", again.get(k1)?.mirrorSha)
        assertEquals(0, idx.clearCloudBases())
    }

    @Test fun theFolderOfTheBaseIsKeptWhereAnOlderVersionDoesNotSeeIt() {
        val f = file()
        SaveIndex.open(f).update(k1) { it.copy(cloudBaseSha = "aa", cloudSyncedAt = 5, cloudRoot = "disk|SD:ROMs/gba") }
        assertEquals("disk|SD:ROMs/gba", SaveIndex.open(f).get(k1)!!.cloudRoot)
        // 3.2.0 reads the lines with 8 fields and skips those with a #.
        val lines = f.readLines().filter { !it.startsWith("#") }
        assertEquals(8, lines.single().split('\t').size)
    }

    @Test fun aBaseWithoutAFolderGetsTheOneThatWasLastSeenOnce() {
        val f = file()
        f.parentFile!!.mkdirs()
        f.writeText(SaveIndex.HEADER + "\nmGBA\tGame\tsrm\taa\t1\tbb\t\t2\nGeolith\tFight [1a2b3c4d]\tnv\taa\t1\tbb\t\t2\nmGBA\tNever\tsrm\taa\t1\t\t\t0\n")
        SaveIndex.open(f) { if (it == k1) "one" else null }
        val again = SaveIndex.open(f) { "two" } // what is seen later says nothing about that base
        assertEquals("one", again.get(k1)!!.cloudRoot)
        assertEquals(SaveIndex.UNKNOWN_ROOT, again.get(k2)!!.cloudRoot)
        assertNull(again.get(SaveKey("mGBA", "Never", "srm"))!!.cloudRoot)
    }

    @Test fun theFolderIsOnlyNotedForTheBaseThatWasCompared() {
        val f = file()
        val idx = SaveIndex.open(f)
        idx.update(k1) { it.copy(cloudBaseSha = "aa", cloudRoot = "one") }
        idx.noteRoot(k1, "bb", "two")
        assertEquals("one", idx.get(k1)!!.cloudRoot)
        idx.noteRoot(k1, "aa", "two")
        idx.flushRoots()
        assertEquals("two", SaveIndex.open(f).get(k1)!!.cloudRoot)
        idx.clearCloudBases()
        assertNull(idx.get(k1)!!.cloudRoot)
    }
}
