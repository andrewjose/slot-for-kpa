package fyi.slot.konkr.saves

import fyi.slot.konkr.saves.testutil.manifestBytes
import fyi.slot.konkr.saves.testutil.opener
import fyi.slot.konkr.saves.testutil.rawZip
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

class SaveArchiveTest {
    private val cores = listOf("mGBA", "Geolith", "Gambatte")

    private fun bytes(seed: Int, n: Int = 64) = ByteArray(n) { (it * 7 + seed).toByte() }

    private fun entry(path: String, data: ByteArray, mtime: Long = 5, core: String? = null): ArchiveEntry {
        val parts = path.split('/')
        val name = parts.last()
        val stem = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.')
        return ArchiveEntry(path, EntryKind.SAVE, core ?: parts[0], stem, ext, data.size.toLong(), sha256Hex(data), mtime, "folder", "GBA", "x.gba")
    }

    private fun manifest(vararg entries: ArchiveEntry) =
        ArchiveManifest("2026-12-13T00:00:00Z", "3.0.17", "dev", false, entries.toList())

    @Test fun roundTripIsByteIdentical() {
        val out = ByteArrayOutputStream()
        val w = SaveArchiveWriter(out)
        w.addSaveNames("gba\tcontent://a\tGame\tGame [1a2b3c4d]\n")
        val a = bytes(1)
        val b = bytes(2, 300)
        val s = bytes(3, 1000)
        assertTrue(w.addSave(SaveKey("mGBA", "Game", "srm"), a, 111, "folder", "GBA", "Game.gba"))
        assertTrue(w.addSave(SaveKey("Geolith", "Fight [1a2b3c4d]", "nv"), b, 222, "private", "NEOGEO", "Fight.neo"))
        assertTrue(w.addState("mGBA", "Game.state.auto", s, 333, "GBA", "Game.gba"))
        val m = w.finish("2026-12-13T10:00:00Z", "3.0.17", "Pixel", true)
        assertEquals(3, m.entries.size)

        val zip = out.toByteArray()
        val c = SaveArchiveReader.inspect(opener(zip), cores)
        assertEquals(emptyList<RejectedEntry>(), c.rejected)
        assertEquals("Pixel", c.manifest.device)
        assertEquals("3.0.17", c.manifest.app)
        assertTrue(c.manifest.states)
        assertEquals("gba\tcontent://a\tGame\tGame [1a2b3c4d]\n", c.saveNamesTsv)
        assertEquals(2, c.saves.size)
        assertEquals(1, c.states.size)
        assertEquals("states/mGBA/Game.state.auto", c.states[0].path)
        assertEquals("Game", c.states[0].stem)
        assertEquals("state.auto", c.states[0].ext)

        val got = HashMap<String, ByteArray>()
        SaveArchiveReader.readEntries(opener(zip), c, c.entries.map { it.path }.toSet()) { e, d -> got[e.path] = d }
        assertArrayEquals(a, got["mGBA/Game.srm"])
        assertArrayEquals(b, got["Geolith/Fight [1a2b3c4d].nv"])
        assertArrayEquals(s, got["states/mGBA/Game.state.auto"])
        assertEquals(222L, c.saves.first { it.ext == "nv" }.mtime)
        assertEquals("private", c.saves.first { it.ext == "nv" }.source)
    }

    @Test fun readEntriesOnlyHandsOutWantedOnes() {
        val out = ByteArrayOutputStream()
        val w = SaveArchiveWriter(out)
        w.addSave(SaveKey("mGBA", "A", "srm"), bytes(1), 1, "folder", "GBA", "A.gba")
        w.addSave(SaveKey("mGBA", "B", "srm"), bytes(2), 1, "folder", "GBA", "B.gba")
        w.finish("t", "v", "d", false)
        val zip = out.toByteArray()
        val c = SaveArchiveReader.inspect(opener(zip), cores)
        val got = ArrayList<String>()
        SaveArchiveReader.readEntries(opener(zip), c, setOf("mGBA/B.srm", "nope")) { e, _ -> got.add(e.path) }
        assertEquals(listOf("mGBA/B.srm"), got)
    }

    @Test fun refusesZipWithoutManifest() {
        val zip = rawZip(listOf("mGBA/Game.srm" to bytes(1)))
        try {
            SaveArchiveReader.inspect(opener(zip), cores)
            fail("expected ArchiveException")
        } catch (e: ArchiveException) {
            assertTrue(e.message!!.contains("manifest.json"))
        }
    }

    @Test fun refusesBadManifests() {
        val bad = listOf(
            "not json".toByteArray(),
            """{"format":"other","version":1,"entries":[]}""".toByteArray(),
            """{"format":"slot-saves","version":2,"entries":[]}""".toByteArray(),
            """{"format":"slot-saves","version":1}""".toByteArray(),
            """{"format":"slot-saves","version":1,"entries":[{"path":"mGBA/A.srm"}]}""".toByteArray(),
        )
        for (m in bad) {
            try {
                SaveArchiveReader.inspect(opener(rawZip(listOf("manifest.json" to m))), cores)
                fail("expected ArchiveException for ${String(m)}")
            } catch (e: ArchiveException) {
                // expected
            }
        }
    }

    @Test fun refusesFilesThatAreNotZips() {
        try {
            SaveArchiveReader.inspect(opener("this is plain text, not a zip".toByteArray()), cores)
            fail("expected ArchiveException")
        } catch (e: ArchiveException) {
            // a non-zip has no entries and so no manifest
        }
    }

    @Test fun zipSlipVectorsAreRejectedEvenWhenTheManifestListsThem() {
        val vectors = listOf(
            "../evil.srm",
            "mGBA/../../evil.srm",
            "mGBA/../evil.srm",
            "/abs/evil.srm",
            "/mGBA/evil.srm",
            "mGBA\\evil.srm",
            "..\\evil.srm",
            "C:/evil.srm",
            "mGBA/c:evil.srm",
            "mGBA//evil.srm",
            "mGBA/./evil.srm",
            "Evil/evil.srm",
            "evil.srm",
            "mGBA/sub/evil.srm",
            "mGBA/notasave.txt",
            "mGBA/Game.srm.folder-20261201-101010",
        )
        val good = bytes(9)
        for (v in vectors) {
            val evil = bytes(4)
            val m = manifest(entry("mGBA/Good.srm", good), entry(v, evil, core = "mGBA"))
            val zip = rawZip(
                listOf(
                    "mGBA/Good.srm" to good,
                    v to evil,
                    "manifest.json" to manifestBytes(m),
                ),
            )
            val c = SaveArchiveReader.inspect(opener(zip), cores)
            assertEquals("vector $v: only the good entry survives", listOf("mGBA/Good.srm"), c.entries.map { it.path })
            assertTrue("vector $v is listed as rejected", c.rejected.any { it.path == v })
        }
    }

    @Test fun manifestEntryWithAnEmptyCoreRefusesTheWholeArchive() {
        // "/abs/evil.srm" splits to an empty first segment; written as the entry's core the manifest
        // is malformed ("incomplete"), which is an archive-level refusal, not a per-entry rejection.
        val good = bytes(9)
        val m = manifest(entry("mGBA/Good.srm", good), entry("/abs/evil.srm", bytes(4)))
        val zip = rawZip(listOf("mGBA/Good.srm" to good, "manifest.json" to manifestBytes(m)))
        try {
            SaveArchiveReader.inspect(opener(zip), cores)
            fail("expected ArchiveException")
        } catch (e: ArchiveException) {
            assertTrue(e.message!!.contains("incomplete"))
        }
    }

    @Test fun nameRulesRefuseNulAndControlCharacters() {
        assertNotNull(ArchiveNames.unsafeReason("mGBA/a\u0000b.srm"))
        assertNotNull(ArchiveNames.unsafeReason("mGBA/a\nb.srm"))
        assertNotNull(ArchiveNames.unsafeReason(""))
        assertNull(ArchiveNames.unsafeReason("mGBA/Game [1a2b3c4d].srm"))
    }

    @Test fun shaMismatchIsRejectedAndListed() {
        val real = bytes(1)
        val tampered = bytes(2)
        val m = manifest(entry("mGBA/A.srm", real))
        val zip = rawZip(listOf("mGBA/A.srm" to tampered, "manifest.json" to manifestBytes(m)))
        val c = SaveArchiveReader.inspect(opener(zip), cores)
        assertEquals(0, c.entries.size)
        assertEquals(1, c.rejected.size)
        assertTrue(c.rejected[0].reason.contains("sha256"))
    }

    @Test fun entriesMissingFromEitherSideAreRejected() {
        val a = bytes(1)
        val b = bytes(2)
        val m = manifest(entry("mGBA/A.srm", a), entry("mGBA/Gone.srm", bytes(3)))
        val zip = rawZip(listOf("mGBA/A.srm" to a, "mGBA/Extra.srm" to b, "manifest.json" to manifestBytes(m)))
        val c = SaveArchiveReader.inspect(opener(zip), cores)
        assertEquals(listOf("mGBA/A.srm"), c.entries.map { it.path })
        assertEquals(setOf("mGBA/Gone.srm", "mGBA/Extra.srm"), c.rejected.map { it.path }.toSet())
    }

    @Test fun manifestEntryThatDisagreesWithItsPathIsRejected() {
        val a = bytes(1)
        val wrong = entry("mGBA/A.srm", a).copy(stem = "Other")
        val zip = rawZip(listOf("mGBA/A.srm" to a, "manifest.json" to manifestBytes(manifest(wrong))))
        val c = SaveArchiveReader.inspect(opener(zip), cores)
        assertEquals(0, c.entries.size)
        assertEquals(1, c.rejected.size)
    }

    @Test fun duplicateNamesAreRejected() {
        val a = bytes(1)
        val m = manifest(entry("mGBA/A.srm", a))
        val zip = rawZip(listOf("mGBA/A.srm" to a, "mGBA/a.SRM" to a, "manifest.json" to manifestBytes(m)))
        val c = SaveArchiveReader.inspect(opener(zip), cores)
        assertEquals(listOf("mGBA/A.srm"), c.entries.map { it.path })
        assertTrue(c.rejected.any { it.reason.contains("duplicate") })
    }

    @Test fun oversizedSaveRefusesTheArchive() {
        val big = ByteArray(SaveKinds.MAX_SAVE + 1)
        val m = manifest(entry("mGBA/Big.srm", big))
        val zip = rawZip(listOf("mGBA/Big.srm" to big, "manifest.json" to manifestBytes(m)))
        try {
            SaveArchiveReader.inspect(opener(zip), cores)
            fail("expected ArchiveException")
        } catch (e: ArchiveException) {
            assertTrue(e.message!!.contains("larger"))
        }
        // exactly at the cap is fine
        val ok = ByteArray(SaveKinds.MAX_SAVE)
        val zip2 = rawZip(listOf("mGBA/Ok.srm" to ok, "manifest.json" to manifestBytes(manifest(entry("mGBA/Ok.srm", ok)))))
        assertEquals(1, SaveArchiveReader.inspect(opener(zip2), cores).entries.size)
    }

    @Test fun tooManyEntriesRefusesTheArchive() {
        val files = ArrayList<Pair<String, ByteArray>>()
        for (i in 0..SaveArchiveReader.MAX_ENTRIES) files.add("mGBA/G$i.srm" to ByteArray(1))
        try {
            SaveArchiveReader.inspect(opener(rawZip(files)), cores)
            fail("expected ArchiveException")
        } catch (e: ArchiveException) {
            assertTrue(e.message!!.contains("entries"))
        }
    }

    @Test fun unknownCoreFolderIsRejectedKnownIsCaseInsensitive() {
        val a = bytes(1)
        val m = manifest(entry("MGBA/A.srm", a))
        val zip = rawZip(listOf("MGBA/A.srm" to a, "manifest.json" to manifestBytes(m)))
        assertEquals(1, SaveArchiveReader.inspect(opener(zip), cores).entries.size)
        assertEquals(0, SaveArchiveReader.inspect(opener(zip), listOf("Geolith")).entries.size)
    }

    @Test fun writerRefusesUnsafeAndDuplicateNames() {
        val w = SaveArchiveWriter(ByteArrayOutputStream())
        assertFalse(w.addSave(SaveKey("mGBA", "a:b", "srm"), bytes(1), 0, "folder", "", ""))
        assertFalse(w.addSave(SaveKey("", "Loose", "srm"), bytes(1), 0, "loose", "", ""))
        assertFalse(w.addSave(SaveKey("mGBA", "Game", "state"), bytes(1), 0, "folder", "", ""))
        assertTrue(w.addSave(SaveKey("mGBA", "Game", "srm"), bytes(1), 0, "folder", "", ""))
        assertFalse(w.addSave(SaveKey("mGBA", "game", "srm"), bytes(1), 0, "folder", "", ""))
        assertFalse(w.addState("mGBA", "Game.srm", bytes(1), 0, "", ""))
        assertEquals(1, w.entryCount)
    }

    @Test fun isoTimeIsUtc() {
        assertEquals("1970-01-01T00:00:00Z", SaveArchiveWriter.isoTime(0))
        assertEquals("2026-12-13T10:15:30Z", SaveArchiveWriter.isoTime(1_797_156_930_000L))
    }
}
