package fyi.slot.konkr.saves

import fyi.slot.konkr.saves.testutil.MemorySaveStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveRestoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Spy : SaveEvents {
        val restored = ArrayList<List<SaveKey>>()
        override fun restoreDone(game: LibraryGame, keys: List<SaveKey>) { restored.add(keys) }
    }

    private class Fixture(tmp: TemporaryFolder, kind: SaveLocationKind = SaveLocationKind.FOLDER,
                          keepAuto: Int = 10) {
        val env = SaveTestEnv(tmp, kind)
        val backups = env.backups(keepAuto)
        val mirror = env.mirror()
        val spy = Spy()
        val markers = ArrayList<Pair<LibraryGame, SaveLocationKind>>()
        val markedKeys = ArrayList<List<SaveKey>>()
        val events = CompositeSaveEvents(listOf(MirrorEvents(mirror, env.locator), spy))
        val restore = SaveRestore(backups, env.locator, events) { g, l, keys ->
            markers.add(g to l.kind)
            markedKeys.add(keys)
        }
        val backupSource = BackupSource(backups)
    }

    @Test fun restoreBacksUpCurrentWritesMarksAndMirrors() {
        val f = Fixture(tmp)
        val env = f.env
        env.putFolder("srm", "old-good")
        f.backups.before(env.game, BackupReason.MANUAL, "good one")
        env.putFolder("srm", "overwritten-by-mistake")
        val cand = f.backupSource.latest(env.game.primaryKey)!!
        val result = f.restore.restore(env.game, cand, f.backupSource)
        assertEquals(RestoreResult.Done(listOf(env.game.key("srm"))), result)
        assertEquals("old-good", env.folderText("srm"))
        assertEquals(listOf(env.game to SaveLocationKind.FOLDER), f.markers)
        // Review N2: the marker is told only the .srm went in (no extras to adopt).
        assertEquals(listOf(listOf(env.game.key("srm"))), f.markedKeys)
        assertEquals(listOf(listOf(env.game.key("srm"))), f.spy.restored)
        assertEquals("old-good", String(f.mirror.read(env.game.key("srm"))!!))
        // the overwritten save is now a "restore" backup
        val restoreBackup = f.backups.list(env.game).first { it.reason == BackupReason.RESTORE }
        assertEquals("overwritten-by-mistake", String(f.backups.read(restoreBackup.id)!!.getValue("srm")))
    }

    // Review M5: a write that fails half-way puts the previous save back.

    @Test fun aCutOffRestoreWritePutsTheCurrentSaveBack() {
        val game = LibraryGame("content://rom/Game.gba", "Game.gba", "gba", "GBA", "mGBA", "Game")
        val folder = MemorySaveStore()
        val current = ByteArray(64) { 3 }
        folder.put("mGBA/Game.srm", current)
        val locator = FixedLocator(SaveLocation(folder, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER))
        val backups = SaveBackups(MemorySaveStore(), locator)
        val copy = ByteArray(64) { 4 }
        val source = object : SaveSource {
            override val name = "test"
            override fun latest(key: SaveKey): Candidate? = null
            override fun fetch(candidate: Candidate): Map<String, ByteArray> = mapOf("srm" to copy)
        }
        val candidate = Candidate("test", game.primaryKey, sha256Hex(copy), 1, 64, "x", "copy")
        val markers = ArrayList<LibraryGame>()
        val restore = SaveRestore(backups, locator, NoSaveEvents) { g, _, _ -> markers.add(g) }
        var cuts = 0
        folder.cutWrites = { cuts++ == 0 }
        val result = restore.restore(game, candidate, source)
        assertTrue(result is RestoreResult.Failed)
        val failed = result as RestoreResult.Failed
        assertTrue(failed.message, failed.message.contains("put back"))
        assertFalse(failed.partial)
        assertArrayEquals(current, folder.bytes("mGBA/Game.srm"))
        assertTrue(markers.isEmpty())
        // The current save was backed up before the attempt, as always.
        assertEquals(1, backups.list(game).size)
    }

    @Test fun restoreIsRevertable() {
        val f = Fixture(tmp)
        val env = f.env
        env.putFolder("srm", "A")
        f.backups.before(env.game, BackupReason.MANUAL)
        env.putFolder("srm", "B")
        val first = f.backupSource.latest(env.game.primaryKey)!!
        f.restore.restore(env.game, first, f.backupSource)
        assertEquals("A", env.folderText("srm"))
        // revert: restore the "restore" backup that holds B
        val revert = f.backups.list(env.game).first { it.reason == BackupReason.RESTORE }
        val cand = f.backupSource.latest(env.game.primaryKey)!!
        assertEquals(revert.id.path, cand.ref)
        assertTrue(f.restore.restore(env.game, cand, f.backupSource) is RestoreResult.Done)
        assertEquals("B", env.folderText("srm"))
    }

    @Test fun restoringTheOnlyAutomaticBackupSurvivesItsOwnPruning() {
        val f = Fixture(tmp, keepAuto = 1)
        val env = f.env
        env.putFolder("srm", "target")
        f.backups.before(env.game, BackupReason.EXIT)
        env.putFolder("srm", "current")
        val cand = f.backupSource.latest(env.game.primaryKey)!!
        assertTrue(f.restore.restore(env.game, cand, f.backupSource) is RestoreResult.Done)
        assertEquals("target", env.folderText("srm"))
    }

    @Test fun failedBackupStopsTheRestoreBeforeAnyWrite() {
        val f = Fixture(tmp)
        val env = f.env
        env.putFolder("srm", "current")
        val failing = object : BackupsApi by f.backups {
            override fun before(game: LibraryGame, reason: BackupReason, label: String?): BackupOutcome =
                BackupOutcome.Failed("disk full")
        }
        val restore = SaveRestore(failing, env.locator, f.events) { _, _, _ -> error("no marker") }
        val cand = Candidate("mirror", env.game.primaryKey, "", 0, 4, "r", "l")
        val src = object : SaveSource {
            override val name = "mirror"
            override fun latest(key: SaveKey) = cand
            override fun fetch(candidate: Candidate) = mapOf("srm" to "new!".toByteArray())
        }
        val r = restore.restore(env.game, cand, src)
        assertTrue(r is RestoreResult.Failed)
        assertEquals("current", env.folderText("srm"))
        assertEquals(emptyList<List<SaveKey>>(), f.spy.restored)
    }

    @Test fun restoreWritesSrmFirstThenOtherFilesAndNeverDeletes() {
        val f = Fixture(tmp)
        val env = f.env
        env.putFolder("rtc", "local-clock")
        val src = object : SaveSource {
            override val name = "x"
            override fun latest(key: SaveKey): Candidate? = null
            override fun fetch(candidate: Candidate) =
                mapOf("rtc" to "r".toByteArray(), "srm" to "s".toByteArray(), "evil" to "e".toByteArray())
        }
        val cand = Candidate("x", env.game.primaryKey, sha256Hex("s".toByteArray()), 0, 1, "", "")
        val r = f.restore.restore(env.game, cand, src) as RestoreResult.Done
        assertEquals(listOf("srm", "rtc"), r.keys.map { it.ext })
        assertEquals("s", env.folderText("srm"))
        assertEquals("r", env.folderText("rtc"))
        assertFalse(env.folderStore.exists("mGBA/Game.evil"))
        // a restore without an rtc leaves the local rtc alone
        val src2 = object : SaveSource {
            override val name = "x"
            override fun latest(key: SaveKey): Candidate? = null
            override fun fetch(candidate: Candidate) = mapOf("srm" to "s2".toByteArray())
        }
        f.restore.restore(env.game, cand.copy(sha256 = ""), src2)
        assertEquals("r", env.folderText("rtc"))
    }

    @Test fun refusesAnotherGamesCopyAShaMismatchAndAnEmptyFetch() {
        val f = Fixture(tmp)
        val env = f.env
        env.putFolder("srm", "keep")
        val src = object : SaveSource {
            override val name = "x"
            override fun latest(key: SaveKey): Candidate? = null
            override fun fetch(candidate: Candidate) = mapOf("srm" to "zzz".toByteArray())
        }
        val other = Candidate("x", SaveKey("mGBA", "Other", "srm"), "", 0, 3, "", "")
        assertTrue(f.restore.restore(env.game, other, src) is RestoreResult.Failed)
        val bad = Candidate("x", env.game.primaryKey, "00", 0, 3, "", "")
        assertTrue(f.restore.restore(env.game, bad, src) is RestoreResult.Failed)
        val empty = object : SaveSource {
            override val name = "x"
            override fun latest(key: SaveKey): Candidate? = null
            override fun fetch(candidate: Candidate) = emptyMap<String, ByteArray>()
        }
        assertTrue(f.restore.restore(env.game, other.copy(key = env.game.primaryKey), empty) is RestoreResult.Failed)
        assertEquals("keep", env.folderText("srm"))
        assertEquals(emptyList<List<SaveKey>>(), f.spy.restored)
    }

    @Test fun markerFailureIsAWarningNotAFailure() {
        val f = Fixture(tmp)
        val env = f.env
        env.putFolder("srm", "A")
        f.backups.before(env.game, BackupReason.MANUAL)
        val restore = SaveRestore(f.backups, env.locator, f.events) { _, _, _ -> throw IllegalStateException("no space") }
        val r = restore.restore(env.game, f.backupSource.latest(env.game.primaryKey)!!, f.backupSource)
        assertTrue(r is RestoreResult.Done)
        assertTrue((r as RestoreResult.Done).warning!!.contains("no space"))
    }

    @Test fun privateOnlyLocationPassesItsKindToTheMarker() {
        val f = Fixture(tmp, SaveLocationKind.PRIVATE_ONLY)
        val env = f.env
        env.putFolder("srm", "A")
        f.backups.before(env.game, BackupReason.MANUAL)
        env.putFolder("srm", "B")
        f.restore.restore(env.game, f.backupSource.latest(env.game.primaryKey)!!, f.backupSource)
        assertEquals(listOf(env.game to SaveLocationKind.PRIVATE_ONLY), f.markers)
    }

    @Test fun noLocationFailsWithoutSideEffects() {
        val f = Fixture(tmp)
        val env = f.env
        env.locator.location = null
        val cand = Candidate("backup", env.game.primaryKey, "", 0, 1, "", "")
        assertTrue(f.restore.restore(env.game, cand, f.backupSource) is RestoreResult.Failed)
        assertNull(f.mirror.read(env.game.primaryKey))
    }
}
