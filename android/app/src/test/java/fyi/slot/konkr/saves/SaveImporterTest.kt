package fyi.slot.konkr.saves

import fyi.slot.konkr.saves.android.SaveUiText
import fyi.slot.konkr.saves.testutil.FakeBackups
import fyi.slot.konkr.saves.testutil.FakeLocator
import fyi.slot.konkr.saves.testutil.MemorySaveStore
import fyi.slot.konkr.saves.testutil.RecordingAdopt
import fyi.slot.konkr.saves.testutil.RecordingEvents
import fyi.slot.konkr.saves.testutil.opener
import fyi.slot.konkr.saves.testutil.rawZip
import fyi.slot.konkr.saves.testutil.testGame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class SaveImporterTest {
    @get:Rule val tmp = TemporaryFolder()

    private val locator = FakeLocator()
    private val events = RecordingEvents()
    private val adopt = RecordingAdopt()
    private fun b(seed: Int, n: Int = 40) = ByteArray(n) { (it + seed).toByte() }

    private fun backups(): FakeBackups = FakeBackups(peek = { g ->
        val loc = locator.map[g.uri]
        loc?.store?.read(loc.path(g.primaryKey))
    })

    private fun importer(backups: BackupsApi) = SaveImporter(locator, backups, adopt, events)

    private fun zipOf(vararg saves: Triple<SaveKey, ByteArray, Long>): ByteArray {
        val out = ByteArrayOutputStream()
        val w = SaveArchiveWriter(out)
        w.addSaveNames("")
        // The manifest platform the exporter would write for the core (checked on import, review L4).
        for ((k, d, m) in saves) w.addSave(k, d, m, "folder", if (k.core == "Geolith") "NEOGEO" else "GBA", "${k.stem}.gba")
        w.finish("t", "v", "d", false)
        return out.toByteArray()
    }

    private fun at(game: LibraryGame, store: MemorySaveStore, coreDir: String = game.core,
                   kind: SaveLocationKind = SaveLocationKind.FOLDER) {
        locator.map[game.uri] = SaveLocation(store, coreDir, tmp.newFolder(), kind)
    }

    @Test fun exportThenImportRoundTripIsByteIdentical() {
        val a = testGame("A.gba", "mGBA")
        val f = testGame("Fight.neo", "Geolith", platform = "NEOGEO")
        val src = MemorySaveStore()
        src.put("mGBA/A.srm", b(1, 2000), mtime = 100_000)
        src.put("mGBA/A.rtc", b(2, 16), mtime = 100_000)
        src.put("Geolith/Fight.srm", b(3, 800), mtime = 100_000)
        src.put("Geolith/Fight.nv", b(4, 2048), mtime = 100_000)
        src.put("Geolith/Fight.mcr", b(5, 2048), mtime = 100_000)
        at(a, src)
        at(f, src)
        val games = listOf(a, f)
        val out = ByteArrayOutputStream()
        SaveExporter(LibraryIndex(games), locator, { 0L }, "3.0.17", "dev").export(out)
        val zip = out.toByteArray()

        // A new install: empty stores, the same two games.
        val dst = MemorySaveStore()
        at(a, dst)
        at(f, dst)
        val imp = importer(backups())
        val plan = imp.plan(opener(zip), LibraryIndex(games))
        assertEquals(5, plan.count(ImportClass.NEW))
        val result = imp.apply(opener(zip), plan, ConflictPolicy.DEFAULT)
        assertEquals(5, result.filesWritten)
        assertEquals(2, result.gamesImported)
        for (p in listOf("mGBA/A.srm", "mGBA/A.rtc", "Geolith/Fight.srm", "Geolith/Fight.nv", "Geolith/Fight.mcr")) {
            assertArrayEquals(p, src.bytes(p), dst.bytes(p))
        }
        // a second import of the same zip finds everything SAME and writes nothing
        val again = imp.plan(opener(zip), LibraryIndex(games))
        assertEquals(5, again.count(ImportClass.SAME))
        assertEquals(0, imp.apply(opener(zip), again, ConflictPolicy.OVERWRITE_ALL).filesWritten)
    }

    @Test fun importGoesToTheCurrentLocation() {
        val g = testGame("A.gba", "mGBA")
        val oldStore = MemorySaveStore()
        oldStore.put("mGBA/A.srm", b(1))
        at(g, oldStore)
        val out = ByteArrayOutputStream()
        SaveExporter(LibraryIndex(listOf(g)), locator, { 0L }, "v", "d").export(out)
        val zip = out.toByteArray()

        // Between export and import the player moved to "saves next to my games" in a new tree.
        val newStore = MemorySaveStore()
        at(g, newStore, coreDir = "GBA/mGBA", kind = SaveLocationKind.WITH_ROMS)
        val imp = importer(backups())
        imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        assertArrayEquals(b(1), newStore.bytes("GBA/mGBA/A.srm"))
        assertEquals(listOf("GBA/mGBA/A.srm"), newStore.paths())
        assertEquals(1, oldStore.paths().size)
        assertTrue(oldStore.writes.isEmpty())
    }

    @Test fun automaticBackupIsTakenBeforeEachOverwrite() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/A.srm", b(1), mtime = 100_000)
        at(g, s)
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(9), 500_000L))
        val bk = backups()
        val imp = importer(bk)
        val result = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.OVERWRITE_OLDER)
        assertEquals(1, bk.calls.size)
        assertEquals(BackupReason.IMPORT, bk.calls[0].second)
        assertArrayEquals("backup saw the OLD save", b(1), bk.seenAtCall[g.uri])
        assertArrayEquals("then the new one went in", b(9), s.bytes("mGBA/A.srm"))
        assertEquals(GameImportStatus.IMPORTED, result.games.single().status)
    }

    @Test fun oneBackupPerTouchedGameNotPerFile() {
        val g = testGame("A.gba", "mGBA")
        val h = testGame("B.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        at(h, s)
        val zip = zipOf(
            Triple(SaveKey("mGBA", "A", "srm"), b(1), 1L),
            Triple(SaveKey("mGBA", "A", "rtc"), b(2), 1L),
            Triple(SaveKey("mGBA", "B", "srm"), b(3), 1L),
        )
        val bk = backups()
        val imp = importer(bk)
        imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g, h))), ConflictPolicy.DEFAULT)
        assertEquals(setOf(g.uri, h.uri), bk.calls.map { it.first.uri }.toSet())
        assertEquals(2, bk.calls.size)
    }

    @Test fun failedBackupSkipsThatGameOnly() {
        val g = testGame("A.gba", "mGBA")
        val h = testGame("B.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/A.srm", b(1), mtime = 100_000)
        s.put("mGBA/B.srm", b(2), mtime = 100_000)
        at(g, s)
        at(h, s)
        val zip = zipOf(
            Triple(SaveKey("mGBA", "A", "srm"), b(7), 500_000L),
            Triple(SaveKey("mGBA", "B", "srm"), b(8), 500_000L),
        )
        val bk = backups()
        bk.outcome = { game -> if (game.uri == g.uri) BackupOutcome.Failed("disk full") else BackupOutcome.Created(BackupId("mGBA", "B", "x")) }
        val imp = importer(bk)
        val result = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g, h))), ConflictPolicy.DEFAULT)

        assertArrayEquals("A untouched", b(1), s.bytes("mGBA/A.srm"))
        assertArrayEquals("B imported", b(8), s.bytes("mGBA/B.srm"))
        val skipped = result.skipped.single()
        assertEquals(g, skipped.game)
        assertEquals(GameImportStatus.SKIPPED_BACKUP_FAILED, skipped.status)
        assertEquals("disk full", skipped.message)
        assertEquals(listOf(h), adopt.marked.map { it.first })
        assertEquals(listOf(h), events.imported.map { it.first })
    }

    @Test fun aThrowingBackupCountsAsFailed() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(1), 1L))
        val bk = backups()
        bk.outcome = { throw IllegalStateException("boom") }
        val imp = importer(bk)
        val result = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        assertEquals(GameImportStatus.SKIPPED_BACKUP_FAILED, result.games.single().status)
        assertNull(s.bytes("mGBA/A.srm"))
    }

    @Test fun neverDeletesAnything() {
        val g = testGame("Fight.neo", "Geolith", platform = "NEOGEO")
        val s = MemorySaveStore()
        s.put("Geolith/Fight.srm", b(1), mtime = 100_000)
        s.put("Geolith/Fight.nv", b(2), mtime = 100_000) // not in the zip: must survive
        s.put("Geolith/Fight.state1", b(3), mtime = 100_000)
        s.put("_backups/Geolith/Fight/20261201-101010-manual/Fight.srm", b(4))
        at(g, s)
        val zip = zipOf(Triple(SaveKey("Geolith", "Fight", "srm"), b(9), 500_000L))
        val imp = importer(backups())
        imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.OVERWRITE_ALL)
        assertTrue(s.deleted.isEmpty())
        assertArrayEquals(b(2), s.bytes("Geolith/Fight.nv"))
        assertArrayEquals(b(3), s.bytes("Geolith/Fight.state1"))
        assertArrayEquals(b(4), s.bytes("_backups/Geolith/Fight/20261201-101010-manual/Fight.srm"))
        assertTrue(s.writes.all { !it.startsWith("_backups") })
    }

    @Test fun srmIsWrittenBeforeRtcAndExtras() {
        val g = testGame("Fight.neo", "Geolith", platform = "NEOGEO")
        val s = MemorySaveStore()
        at(g, s)
        val zip = zipOf(
            Triple(SaveKey("Geolith", "Fight", "mcr"), b(1), 1L),
            Triple(SaveKey("Geolith", "Fight", "nv"), b(2), 1L),
            Triple(SaveKey("Geolith", "Fight", "rtc"), b(3), 1L),
            Triple(SaveKey("Geolith", "Fight", "srm"), b(4), 1L),
        )
        val imp = importer(backups())
        val result = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        assertEquals(
            listOf("Geolith/Fight.srm", "Geolith/Fight.rtc", "Geolith/Fight.nv", "Geolith/Fight.mcr"),
            s.writes,
        )
        assertEquals(listOf("srm", "rtc", "nv", "mcr"), result.games.single().written.map { it.ext })
    }

    @Test fun policiesDecideWhatIsWritten() {
        val gNew = testGame("New.gba", "mGBA")
        val gNewer = testGame("Newer.gba", "mGBA")
        val gOlder = testGame("Older.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/Newer.srm", b(1), mtime = 100_000)
        s.put("mGBA/Older.srm", b(2), mtime = 900_000)
        listOf(gNew, gNewer, gOlder).forEach { at(it, s) }
        val zip = zipOf(
            Triple(SaveKey("mGBA", "New", "srm"), b(11), 500_000L),
            Triple(SaveKey("mGBA", "Newer", "srm"), b(12), 500_000L),
            Triple(SaveKey("mGBA", "Older", "srm"), b(13), 500_000L),
        )
        val games = LibraryIndex(listOf(gNew, gNewer, gOlder))

        fun written(policy: ConflictPolicy): Set<String> {
            val store = MemorySaveStore()
            store.put("mGBA/Newer.srm", b(1), mtime = 100_000)
            store.put("mGBA/Older.srm", b(2), mtime = 900_000)
            listOf(gNew, gNewer, gOlder).forEach { at(it, store) }
            val imp = importer(backups())
            imp.apply(opener(zip), imp.plan(opener(zip), games), policy)
            return store.writes.toSet()
        }
        assertEquals(setOf("mGBA/New.srm"), written(ConflictPolicy.SKIP))
        assertEquals(setOf("mGBA/New.srm", "mGBA/Newer.srm"), written(ConflictPolicy.OVERWRITE_OLDER))
        assertEquals(setOf("mGBA/New.srm", "mGBA/Newer.srm", "mGBA/Older.srm"), written(ConflictPolicy.OVERWRITE_ALL))
    }

    @Test fun aDifferentSaveIsOnlyReplacedByOverwriteAllAndAfterItsBackup() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        s.put("mGBA/A.srm", b(1), mtime = 500_000)
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(9), 500_000L)) // same time: not trusted
        val bk = backups()
        val imp = importer(bk)
        val plan = imp.plan(opener(zip), LibraryIndex(listOf(g)))
        assertEquals(ImportClass.DIFFERENT, plan.items.single().cls)
        for (policy in listOf(ConflictPolicy.SKIP, ConflictPolicy.OVERWRITE_OLDER)) {
            assertEquals(0, imp.apply(opener(zip), plan, policy).filesWritten)
        }
        assertArrayEquals(b(1), s.bytes("mGBA/A.srm"))
        assertEquals(1, imp.apply(opener(zip), plan, ConflictPolicy.OVERWRITE_ALL).filesWritten)
        assertArrayEquals("backup saw the OLD save", b(1), bk.seenAtCall[g.uri])
        assertArrayEquals(b(9), s.bytes("mGBA/A.srm"))
    }

    @Test fun adoptMarkerAndEventFollowTheWrites() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s, kind = SaveLocationKind.PRIVATE_ONLY)
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(1), 1L), Triple(SaveKey("mGBA", "A", "rtc"), b(2), 1L))
        val imp = importer(backups())
        imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        assertEquals(1, adopt.marked.size)
        assertEquals(SaveLocationKind.PRIVATE_ONLY, adopt.marked[0].second.kind)
        assertEquals(g, adopt.marked[0].first)
        val ev = events.imported.single()
        assertEquals(g, ev.first)
        assertEquals(listOf(SaveKey("mGBA", "A", "srm"), SaveKey("mGBA", "A", "rtc")), ev.second)
    }

    @Test fun noMarkerOrEventForAGameThatWroteNothing() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        s.failWrites = { true }
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(1), 1L))
        val imp = importer(backups())
        val result = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        assertEquals(GameImportStatus.FAILED, result.failed.single().status)
        assertTrue(adopt.marked.isEmpty())
        assertTrue(events.imported.isEmpty())
    }

    @Test fun partialFailureKeepsWhatWasWrittenAndStillMarksIt() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        s.failWrites = { it.endsWith(".rtc") }
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(1), 1L), Triple(SaveKey("mGBA", "A", "rtc"), b(2), 1L))
        val imp = importer(backups())
        val result = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        val r = result.games.single()
        assertEquals(GameImportStatus.FAILED, r.status)
        assertEquals(listOf(SaveKey("mGBA", "A", "srm")), r.written)
        assertTrue(r.message.contains("A.rtc"))
        assertEquals(1, adopt.marked.size)
        assertEquals(listOf(SaveKey("mGBA", "A", "srm")), adopt.writtenKeys.single())
        assertEquals(listOf(SaveKey("mGBA", "A", "srm")), events.imported.single().second)
    }

    // Review N2: the marker only names the extras that really went in.

    @Test fun theMarkerIsGivenOnlyTheExtrasThatWereWritten() {
        val g = testGame("Fight.neo", "Geolith", platform = "NEOGEO")
        val s = MemorySaveStore()
        at(g, s)
        s.failWrites = { it.endsWith(".mcr") }
        val zip = zipOf(
            Triple(SaveKey("Geolith", "Fight", "srm"), b(1), 1L),
            Triple(SaveKey("Geolith", "Fight", "nv"), b(2), 1L),
            Triple(SaveKey("Geolith", "Fight", "mcr"), b(3), 1L),
        )
        val imp = importer(backups())
        val result = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        assertEquals(GameImportStatus.FAILED, result.games.single().status)
        assertEquals(listOf("srm", "nv"), adopt.writtenKeys.single().map { it.ext })
    }

    // Review M5: a write that fails half-way never leaves a cut-off save.

    @Test fun aCutOffWritePutsThePreviousFileBack() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        val old = b(7, 64)
        s.put("mGBA/A.srm", old, mtime = 1)
        var cuts = 0
        s.cutWrites = { cuts++ == 0 } // the import's write is cut, the put-back goes through
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(1, 64), 500_000L))
        val imp = importer(backups())
        val result = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        val r = result.games.single()
        assertEquals(GameImportStatus.FAILED, r.status)
        assertTrue(r.written.isEmpty())
        assertTrue(r.message, r.message.contains("put back"))
        assertArrayEquals(old, s.bytes("mGBA/A.srm"))
        assertTrue(adopt.marked.isEmpty())
        assertTrue(events.imported.isEmpty())
        assertEquals(1, result.failed.size)
    }

    @Test fun aCutOffNewFileGetsThePrivateWorkingCopy() {
        // The folder had no A.srm; the game's live save is the private copy, so that goes there.
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        val priv = tmp.newFolder()
        locator.map[g.uri] = SaveLocation(s, "mGBA", priv, SaveLocationKind.FOLDER)
        val live = b(9, 64)
        java.io.File(priv, "A.srm").writeBytes(live)
        var cuts = 0
        s.cutWrites = { cuts++ == 0 }
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(1, 64), 500_000L))
        val imp = importer(backups())
        val plan = imp.plan(opener(zip), LibraryIndex(listOf(g)))
        val result = imp.apply(opener(zip), plan, ConflictPolicy.OVERWRITE_ALL)
        assertEquals(GameImportStatus.FAILED, result.games.single().status)
        assertArrayEquals(live, s.bytes("mGBA/A.srm"))
    }

    @Test fun aCutOffWriteThatCannotBePutBackSaysSo() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        s.put("mGBA/A.srm", b(7, 64), mtime = 1)
        s.cutWrites = { true }
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(1, 64), 500_000L))
        val imp = importer(backups())
        val r = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
            .games.single()
        assertEquals(GameImportStatus.FAILED, r.status)
        assertTrue(r.message, r.message.contains("could not be put back"))
    }

    // Review L6: the saves are read in bounded passes, not all at once.

    @Test fun savesAreReadInPassesOfWholeGames() {
        val games = (1..5).map { testGame("G$it.gba", "mGBA") }
        val s = MemorySaveStore()
        games.forEach { at(it, s) }
        val zip = zipOf(*games.mapIndexed { i, g -> Triple(g.primaryKey, b(i, 100), 1L) }.toTypedArray())
        var opens = 0
        val counting = { opens++; opener(zip)() }
        val imp = importer(backups())
        val plan = imp.plan(opener(zip), LibraryIndex(games))
        val result = imp.apply(counting, plan, ConflictPolicy.DEFAULT, batchBytes = 250)
        assertEquals(5, result.gamesImported)
        assertEquals(3, opens) // 2 + 2 + 1 games of 100 bytes in passes of at most 250
        games.forEachIndexed { i, g -> assertArrayEquals(b(i, 100), s.bytes("mGBA/${g.saveStem}.srm")) }
        // The default reads everything in one pass when it fits.
        opens = 0
        importer(backups()).apply(counting, plan, ConflictPolicy.OVERWRITE_ALL)
        assertEquals(1, opens)
    }

    @Test fun aLaterPassThatCannotBeReadReportsTheRestAsFailed() {
        val games = (1..3).map { testGame("G$it.gba", "mGBA") }
        val s = MemorySaveStore()
        games.forEach { at(it, s) }
        val zip = zipOf(*games.mapIndexed { i, g -> Triple(g.primaryKey, b(i, 100), 1L) }.toTypedArray())
        val imp = importer(backups())
        val plan = imp.plan(opener(zip), LibraryIndex(games))
        var opens = 0
        val flaky = {
            opens++
            if (opens == 1) opener(zip)() else java.io.ByteArrayInputStream(ByteArray(10))
        }
        val result = imp.apply(flaky, plan, ConflictPolicy.DEFAULT, batchBytes = 100)
        assertEquals(1, result.gamesImported)
        assertEquals(2, result.failed.size)
        assertTrue(result.failed.all { it.written.isEmpty() && it.message.contains("archive") })
        // A first pass that cannot be read throws, and nothing was written.
        val fresh = MemorySaveStore()
        games.forEach { at(it, fresh) }
        try {
            imp.apply({ java.io.ByteArrayInputStream(ByteArray(10)) }, plan, ConflictPolicy.DEFAULT, batchBytes = 100)
            fail("expected ArchiveException")
        } catch (e: ArchiveException) {
            assertTrue(fresh.writes.isEmpty())
        }
    }

    @Test fun aFailingMarkerIsReportedButTheImportStands() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        adopt.failWith = IllegalStateException("no files dir")
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(1), 1L))
        val imp = importer(backups())
        val result = imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        assertArrayEquals(b(1), s.bytes("mGBA/A.srm"))
        assertTrue(result.games.single().message.contains("marker"))
        assertEquals(1, events.imported.size)
    }

    @Test fun gameWithoutALocationAtApplyTimeIsSkipped() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(1), 1L))
        val imp = importer(backups())
        val plan = imp.plan(opener(zip), LibraryIndex(listOf(g)))
        locator.map.clear() // the folder went away after the plan was shown
        val result = imp.apply(opener(zip), plan, ConflictPolicy.DEFAULT)
        assertEquals(GameImportStatus.SKIPPED_NO_LOCATION, result.games.single().status)
        assertTrue(s.writes.isEmpty())
    }

    // The destinations are read again at apply time.

    @Test fun aSaveChangedAfterThePlanSkipsTheWholeGameAndOthersStillImport() {
        val g = testGame("A.gba", "mGBA")
        val h = testGame("B.gba", "mGBA")
        val s = MemorySaveStore()
        s.put("mGBA/A.srm", b(1), mtime = 100_000)
        s.put("mGBA/A.rtc", b(2), mtime = 100_000)
        s.put("mGBA/B.srm", b(3), mtime = 100_000)
        at(g, s)
        at(h, s)
        val zip = zipOf(
            Triple(SaveKey("mGBA", "A", "srm"), b(11), 500_000L),
            Triple(SaveKey("mGBA", "A", "rtc"), b(12), 500_000L),
            Triple(SaveKey("mGBA", "B", "srm"), b(13), 500_000L),
        )
        val bk = backups()
        val imp = importer(bk)
        val plan = imp.plan(opener(zip), LibraryIndex(listOf(g, h)))
        assertEquals(sha256Hex(b(2)), plan.items.single { it.key?.fileName == "A.rtc" }.destSha)
        s.put("mGBA/A.rtc", b(42), mtime = 100_000) // same size and time, other content
        val result = imp.apply(opener(zip), plan, ConflictPolicy.OVERWRITE_ALL)

        val skipped = result.changed.single()
        assertEquals(g, skipped.game)
        assertEquals(GameImportStatus.SKIPPED_CHANGED, skipped.status)
        assertTrue(skipped.message, skipped.message.contains("A.rtc"))
        assertArrayEquals(b(1), s.bytes("mGBA/A.srm"))
        assertArrayEquals(b(42), s.bytes("mGBA/A.rtc"))
        assertArrayEquals(b(13), s.bytes("mGBA/B.srm"))
        assertEquals(listOf("mGBA/B.srm"), s.writes)
        assertEquals(listOf(h), bk.calls.map { it.first })
        assertEquals(listOf(h), adopt.marked.map { it.first })
        assertEquals(listOf(h), events.imported.map { it.first })
        assertEquals(1, result.gamesImported)
        assertTrue(result.skipped.isEmpty())
        assertTrue(result.failed.isEmpty())
    }

    /** Plans one A.srm import over [before], lets [change] touch the store, applies it. */
    private fun applyAfter(before: ByteArray?, change: (MemorySaveStore) -> Unit): Triple<ImportResult, FakeBackups, MemorySaveStore> {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        if (before != null) s.put("mGBA/A.srm", before, mtime = 100_000)
        at(g, s)
        val zip = zipOf(Triple(SaveKey("mGBA", "A", "srm"), b(9), 500_000L))
        val bk = backups()
        val imp = importer(bk)
        val plan = imp.plan(opener(zip), LibraryIndex(listOf(g)))
        assertEquals(if (before == null) "" else sha256Hex(before), plan.items.single().destSha)
        change(s)
        return Triple(imp.apply(opener(zip), plan, ConflictPolicy.OVERWRITE_ALL), bk, s)
    }

    private fun assertLeftAlone(run: Triple<ImportResult, FakeBackups, MemorySaveStore>) {
        val (result, bk, s) = run
        assertEquals(GameImportStatus.SKIPPED_CHANGED, result.games.single().status)
        assertTrue(bk.calls.isEmpty())
        assertTrue(s.writes.isEmpty())
        assertTrue(adopt.marked.isEmpty())
        assertTrue(events.imported.isEmpty())
    }

    @Test fun aNewSaveWhoseDestinationAppearedIsNotWritten() {
        val run = applyAfter(null) { it.put("mGBA/A.srm", b(5)) }
        assertLeftAlone(run)
        assertArrayEquals(b(5), run.third.bytes("mGBA/A.srm"))
    }

    @Test fun aDestinationDeletedAfterThePlanIsNotWritten() {
        val run = applyAfter(b(1)) { it.remove("mGBA/A.srm") }
        assertLeftAlone(run)
        assertNull(run.third.bytes("mGBA/A.srm"))
    }

    @Test fun aDestinationThatCannotBeReadAgainIsNotWritten() {
        val run = applyAfter(b(1)) { s -> s.failReads = { true } }
        assertLeftAlone(run)
    }

    @Test fun anUnchangedDestinationImportsAsBefore() {
        for (before in listOf(null, b(1))) {
            // A new modification time alone is not a change.
            val (result, bk, s) = applyAfter(before) { if (before != null) it.put("mGBA/A.srm", before, mtime = 900_000) }
            assertEquals(GameImportStatus.IMPORTED, result.games.single().status)
            assertTrue(result.changed.isEmpty())
            assertEquals(1, bk.calls.size)
            assertArrayEquals(b(9), s.bytes("mGBA/A.srm"))
        }
    }

    @Test fun theMessageCountsGamesThatChanged() {
        val one = " 1 game changed since the list was shown and was left alone. Import again to see it."
        val two = " 2 games changed since the list was shown and were left alone. Import again to see them."
        assertEquals("Imported 0 save files for 0 games.$one", SaveUiText.importDone(0, 0, 0, 0, 1))
        assertEquals("Imported 3 save files for 2 games.$two", SaveUiText.importDone(3, 2, 0, 0, 2))
        assertEquals("Imported 3 save files for 2 games.", SaveUiText.importDone(3, 2, 0, 0, 0))
    }

    @Test fun rejectedEntriesAreNeverWritten() {
        val g = testGame("A.gba", "mGBA")
        val s = MemorySaveStore()
        at(g, s)
        val good = b(1)
        val m = ArchiveManifest(
            "t", "v", "d", false,
            listOf(
                ArchiveEntry("mGBA/A.srm", EntryKind.SAVE, "mGBA", "A", "srm", good.size.toLong(), sha256Hex(good), 1, "folder", "", ""),
                ArchiveEntry("../evil.srm", EntryKind.SAVE, "..", "evil", "srm", 3, sha256Hex(b(5, 3)), 1, "folder", "", ""),
            ),
        )
        val zip = rawZip(
            listOf(
                "mGBA/A.srm" to b(99), // content does not match the manifest hash
                "../evil.srm" to b(5, 3),
                "manifest.json" to m.toJson().toByteArray(),
            ),
        )
        val imp = importer(backups())
        val plan = imp.plan(opener(zip), LibraryIndex(listOf(g)))
        assertEquals(0, plan.items.size)
        assertEquals(2, plan.rejected.size)
        assertEquals(0, imp.apply(opener(zip), plan, ConflictPolicy.OVERWRITE_ALL).filesWritten)
        assertTrue(s.writes.isEmpty())
    }

    @Test fun refusesAZipWithoutAManifest() {
        val g = testGame("A.gba", "mGBA")
        at(g, MemorySaveStore())
        val zip = rawZip(listOf("mGBA/A.srm" to b(1)))
        try {
            importer(backups()).plan(opener(zip), LibraryIndex(listOf(g)))
            fail("expected ArchiveException")
        } catch (e: ArchiveException) {
            assertTrue(e.message!!.contains("manifest"))
        }
    }

    // Review L9: Import > FOUND BESIDE YOUR GAMES (plain RetroArch saves beside the ROMs).

    @Test fun looseSavesBesideTheRomsGoThroughTheImportPlan() {
        val tetris = testGame("Tetris.gba", "mGBA")
        val zelda = testGame("Zelda.gb", "Gambatte", platform = "GB", stem = "Zelda [1a2b3c4d]")
        val dest = MemorySaveStore()
        at(tetris, dest)
        at(zelda, dest)
        dest.put("mGBA/Tetris.srm", b(1), mtime = 100_000)
        val roms = MemorySaveStore()
        roms.put("GBA/Tetris.srm", b(2), mtime = 500_000) // newer than the save folder's
        roms.put("GBA/Tetris.gba", b(9)) // the ROM itself
        roms.put("GB/Zelda.srm", b(3), mtime = 50_000) // ROM stem; the game's save stem has a suffix
        roms.put("GB/Zelda.rtc", b(4), mtime = 50_000)
        roms.put("GB/Nobody.srm", b(5)) // no such game
        val index = LibraryIndex(listOf(tetris, zelda))
        val scan = LooseSaves.scan(index, listOf(LooseFolder(roms, "GBA", setOf(tetris.uri)), LooseFolder(roms, "GB", setOf(zelda.uri))), { 0L })
        assertEquals(3, scan.found)
        assertTrue(scan.ambiguous.isEmpty())

        val imp = importer(backups())
        val plan = imp.plan(scan.opener, index)
        fun item(stem: String, ext: String) = plan.items.single { it.key?.stem == stem && it.key?.ext == ext }
        assertEquals(ImportClass.NEWER, item("Tetris", "srm").cls)
        assertEquals(ImportClass.NEW, item("Zelda [1a2b3c4d]", "srm").cls)
        assertEquals(ImportClass.NEW, item("Zelda [1a2b3c4d]", "rtc").cls)
        assertTrue(plan.items.all { it.entry.source == "loose" })

        val result = imp.apply(scan.opener, plan, ConflictPolicy.DEFAULT)
        assertEquals(3, result.filesWritten)
        assertArrayEquals(b(2), dest.bytes("mGBA/Tetris.srm"))
        assertArrayEquals(b(3), dest.bytes("Gambatte/Zelda [1a2b3c4d].srm"))
        assertArrayEquals(b(4), dest.bytes("Gambatte/Zelda [1a2b3c4d].rtc"))
        // Backed up first, marked for the next launch, and the ROM folders were only read.
        assertEquals(2, adopt.marked.size)
        assertTrue(roms.writes.isEmpty())
    }

    @Test fun looseNamesThatFitSeveralGamesAreLeftOut() {
        val a = testGame("Tetris.gba", "mGBA")
        val c = testGame("Tetris.nes", "FCEUmm", platform = "NES")
        val roms = MemorySaveStore()
        roms.put("Tetris.srm", b(5))
        roms.put("Tetris.nv", b(6))
        val scan = LooseSaves.scan(LibraryIndex(listOf(a, c)), listOf(LooseFolder(roms, "", setOf(a.uri, c.uri))))
        assertEquals(0, scan.found)
        assertEquals(listOf("Tetris.nv", "Tetris.srm"), scan.ambiguous)
    }

    @Test fun aSecondLooseFileForTheSameGameIsReportedNotUsed() {
        val g = testGame("Tetris.gba", "mGBA")
        val roms = MemorySaveStore()
        roms.put("A/Tetris.srm", b(1))
        roms.put("B/Tetris.srm", b(2))
        // Two listed folders that both hold the ROM (e.g. All Systems and the system's own tree).
        val scan = LooseSaves.scan(LibraryIndex(listOf(g)), listOf(LooseFolder(roms, "A", setOf(g.uri)), LooseFolder(roms, "B", setOf(g.uri))))
        assertEquals(1, scan.found)
        assertEquals(1, scan.warnings.size)
        assertTrue(scan.warnings[0].startsWith("B/Tetris.srm"))
        val plan = importer(backups()).plan(scan.opener, LibraryIndex(listOf(g)))
        val bytes = ByteArrayOutputStream()
        SaveArchiveReader.readEntries(scan.opener, plan.contents, setOf("mGBA/Tetris.srm")) { _, data -> bytes.write(data) }
        assertArrayEquals(b(1), bytes.toByteArray())
    }

    @Test fun theLooseScanStopsAtItsMemoryCap() {
        val games = (1..3).map { testGame("G$it.gba", "mGBA") }
        val roms = MemorySaveStore()
        games.forEach { roms.put("${it.saveStem}.srm", b(1, 100)) }
        val scan = LooseSaves.scan(LibraryIndex(games), listOf(LooseFolder(roms, "", games.map { it.uri }.toSet())), maxBytes = 250)
        assertEquals(2, scan.found)
        assertTrue(scan.warnings.single().contains("at most"))
    }

    // Review N1: a loose save only belongs to a ROM in the folder it sits in.

    @Test fun aLooseSaveNeverGoesIntoAGameInAnotherFolder() {
        val zeldaGb = testGame("Zelda.gb", "Gambatte", platform = "GB", uri = "content://roms/GB/Zelda.gb")
        val mario = testGame("Mario.sfc", "Snes9x", platform = "SNES", uri = "content://roms/SNES/Mario.sfc")
        val roms = MemorySaveStore()
        roms.put("SNES/Zelda.srm", b(1)) // beside the SNES ROMs, but no SNES Zelda in the library
        roms.put("GB/Other.srm", b(2)) // no such game anywhere
        val index = LibraryIndex(listOf(zeldaGb, mario))
        val scan = LooseSaves.scan(
            index,
            listOf(LooseFolder(roms, "SNES", setOf(mario.uri)), LooseFolder(roms, "GB", setOf(zeldaGb.uri))),
        )
        assertEquals(0, scan.found)
        assertTrue(scan.ambiguous.isEmpty())
        assertEquals(listOf("SNES/Zelda.srm"), scan.otherFolder)
    }

    @Test fun aLooseSaveBesideTheSecondOfTwoSameNamedRomsBelongsToThatRom() {
        val first = testGame("Game.gba", "mGBA", uri = "content://roms/A/Game.gba")
        val second = testGame("Game.gba", "mGBA", stem = "Game [1a2b3c4d]", uri = "content://roms/B/Game.gba")
        val dest = MemorySaveStore()
        at(first, dest)
        at(second, dest)
        val roms = MemorySaveStore()
        roms.put("B/Game.srm", b(7))
        val index = LibraryIndex(listOf(first, second))
        val scan = LooseSaves.scan(index, listOf(LooseFolder(roms, "B", setOf(second.uri))))
        assertEquals(1, scan.found)
        assertTrue(scan.otherFolder.isEmpty())
        val imp = importer(backups())
        val plan = imp.plan(scan.opener, index)
        assertEquals("Game [1a2b3c4d]", plan.items.single().key?.stem)
        imp.apply(scan.opener, plan, ConflictPolicy.DEFAULT)
        assertArrayEquals(b(7), dest.bytes("mGBA/Game [1a2b3c4d].srm"))
        assertNull(dest.bytes("mGBA/Game.srm"))
    }

    @Test fun looseRetroArchSavesBesideTheRomsExportAndRestoreToTheCore() {
        val g = testGame("Tetris.gba", "mGBA")
        val folder = MemorySaveStore()
        at(g, folder)
        val roms = MemorySaveStore()
        roms.put("GBA/Tetris.srm", b(5), mtime = 777)
        val out = ByteArrayOutputStream()
        val res = SaveExporter(
            LibraryIndex(listOf(g)), locator, { 0L }, "v", "d", loose = listOf(LooseFolder(roms, "GBA", setOf(g.uri))),
        ).export(out)
        assertEquals(1, res.fromLoose)
        val zip = out.toByteArray()

        val dst = MemorySaveStore()
        at(g, dst)
        val imp = importer(backups())
        imp.apply(opener(zip), imp.plan(opener(zip), LibraryIndex(listOf(g))), ConflictPolicy.DEFAULT)
        assertArrayEquals(b(5), dst.bytes("mGBA/Tetris.srm"))
        assertFalse(roms.writes.isNotEmpty())
    }
}
