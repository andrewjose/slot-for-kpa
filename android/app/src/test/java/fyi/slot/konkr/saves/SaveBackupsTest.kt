package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SaveBackupsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun created(o: BackupOutcome): BackupId = (o as BackupOutcome.Created).id

    @Test fun manualBackupIsListedWithLabelAndReadable() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "save-one")
        env.putFolder("rtc", "clock")
        val b = env.backups()
        val id = created(b.before(env.game, BackupReason.MANUAL, "  before boss  "))
        assertTrue(id.folder.endsWith("-manual"))
        assertTrue(id.path.startsWith("_backups/mGBA/Game/"))
        val list = b.list(env.game)
        assertEquals(1, list.size)
        assertEquals("before boss", list[0].label)
        assertTrue(list[0].manual)
        assertEquals(listOf("srm", "rtc"), list[0].files.map { it.ext })
        val files = b.read(id)!!
        assertEquals("save-one", String(files.getValue("srm")))
        assertEquals("clock", String(files.getValue("rtc")))
    }

    @Test fun noSaveMeansNothingToBackUp() {
        val env = SaveTestEnv(tmp)
        assertEquals(BackupOutcome.NothingToBackUp, env.backups().before(env.game, BackupReason.MANUAL))
        assertTrue(env.backups().before(env.game, BackupReason.IMPORT).safeToContinue)
    }

    @Test fun noLocationFails() {
        val env = SaveTestEnv(tmp)
        env.locator.location = null
        val out = env.backups().before(env.game, BackupReason.IMPORT)
        assertTrue(out is BackupOutcome.Failed)
        assertFalse(out.safeToContinue)
    }

    @Test fun privateCopyIsBackedUpWhenFolderHasNone() {
        val env = SaveTestEnv(tmp)
        env.putPrivate("srm", "private-only")
        val id = created(env.backups().before(env.game, BackupReason.RESTORE))
        assertEquals("private-only", String(env.backups().read(id)!!.getValue("srm")))
    }

    @Test fun automaticBackupIdenticalToNewestIsSkipped() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "same")
        val b = env.backups()
        created(b.before(env.game, BackupReason.IMPORT))
        assertEquals(BackupOutcome.NothingToBackUp, b.before(env.game, BackupReason.EXIT))
        // a manual backup is always taken, even when identical
        created(b.before(env.game, BackupReason.MANUAL))
        assertEquals(2, b.list(env.game).size)
        // changed content is backed up again
        env.putFolder("srm", "different")
        created(b.before(env.game, BackupReason.EXIT))
        assertEquals(3, b.list(env.game).size)
    }

    @Test fun keepsLastTenAutomaticAndNeverPrunesManual() {
        val env = SaveTestEnv(tmp)
        val b = env.backups()
        env.putFolder("srm", "manual-save")
        val manual = created(b.before(env.game, BackupReason.MANUAL, "keep me"))
        for (i in 1..13) {
            env.putFolder("srm", "auto-$i")
            created(b.before(env.game, BackupReason.EXIT))
        }
        val list = b.list(env.game)
        assertEquals(10, list.count { !it.manual })
        assertEquals(1, list.count { it.manual })
        assertTrue(list.any { it.id == manual })
        // the newest automatic ones survive, the oldest are gone
        val contents = list.filter { !it.manual }.map { String(b.read(it.id)!!.getValue("srm")) }
        assertEquals((13 downTo 4).map { "auto-$it" }, contents)
    }

    @Test fun sizeCapPrunesOldestAutomaticFirstButKeepsTheNewest() {
        val env = SaveTestEnv(tmp)
        val b = env.backups(keepAuto = 10, maxBytes = 25)
        for (i in 1..4) {
            env.putFolder("srm", "0123456$i".padEnd(10, 'x')) // 10 bytes each
            created(b.before(env.game, BackupReason.EXIT))
        }
        val auto = b.list(env.game)
        assertEquals(2, auto.size) // 10 + 10 <= 25, a third would be 30
        assertEquals(listOf("01234564xx", "01234563xx"), auto.map { String(b.read(it.id)!!.getValue("srm")) })
    }

    @Test fun anAutomaticBackupLargerThanTheCapIsStillKept() {
        val env = SaveTestEnv(tmp)
        val b = env.backups(maxBytes = 5)
        env.putFolder("srm", "much longer than five bytes")
        val id = created(b.before(env.game, BackupReason.RESET))
        assertEquals(listOf(id), b.list(env.game).map { it.id })
    }

    @Test fun renameChangesOnlyTheLabel() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "x")
        val b = env.backups()
        val id = created(b.before(env.game, BackupReason.MANUAL, "old"))
        assertTrue(b.rename(id, "new name"))
        val info = b.list(env.game).single()
        assertEquals("new name", info.label)
        assertEquals(id, info.id)
        assertTrue(env.backupsStore.exists(id.path))
        assertFalse(b.rename(BackupId("mGBA", "Game", "nope"), "x"))
    }

    @Test fun deleteRemovesExactlyOneBackup() {
        val env = SaveTestEnv(tmp)
        val b = env.backups()
        env.putFolder("srm", "a")
        val first = created(b.before(env.game, BackupReason.MANUAL))
        env.putFolder("srm", "b")
        val second = created(b.before(env.game, BackupReason.MANUAL))
        assertTrue(b.delete(first))
        assertEquals(listOf(second), b.list(env.game).map { it.id })
        assertFalse(b.delete(first))
    }

    @Test fun deleteCannotEscapeTheBackupsFolder() {
        val env = SaveTestEnv(tmp)
        env.backupsStore.write("outside/keep.txt", byteArrayOf(1))
        env.backupsStore.write("_backups/mGBA/Game/20260101-000000-manual/Game.srm", byteArrayOf(2))
        val b = env.backups()
        for (id in listOf(
            BackupId("..", "outside", "keep.txt"),
            BackupId("mGBA", "..", "Game"),
            BackupId("mGBA", "Game", ".."),
            BackupId("mGBA/Game", "..", "x"),
            BackupId("", "", ""),
            BackupId("mGBA", "Game", ""),
            BackupId("..\\x", "y", "z"),
        )) {
            assertFalse(id.toString(), b.delete(id))
            assertNull(id.toString(), b.read(id))
            assertFalse(id.toString(), b.rename(id, "x"))
        }
        assertTrue(env.backupsStore.exists("outside/keep.txt"))
        assertTrue(env.backupsStore.exists("_backups/mGBA/Game/20260101-000000-manual/Game.srm"))
    }

    @Test fun backupsOnlyEverTouchTheBackupsFolderAndLeaveTheSaveAlone() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "orig")
        env.backups().before(env.game, BackupReason.MANUAL)
        assertEquals(listOf("_backups"), env.backupsStore.list("").map { it.name })
        assertEquals("orig", env.folderText("srm"))
        // atomic writes leave no temporary files
        val leftovers = env.backupsRoot.walkTopDown().filter { it.name.endsWith(".slot-tmp") }.toList()
        assertEquals(emptyList<File>(), leftovers)
    }

    @Test fun twoBackupsInTheSameSecondGetDistinctFolders() {
        val env = SaveTestEnv(tmp)
        val fixed = SaveBackups(env.backupsStore, env.locator, { 1_800_000_000_000L })
        env.putFolder("srm", "a")
        val a = created(fixed.before(env.game, BackupReason.MANUAL))
        env.putFolder("srm", "b")
        val b = created(fixed.before(env.game, BackupReason.MANUAL))
        assertNotEquals(a.folder, b.folder)
        assertEquals(2, fixed.list(env.game).size)
    }

    @Test fun corruptBackupFileIsNotReadable() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "good")
        val b = env.backups()
        val id = created(b.before(env.game, BackupReason.MANUAL))
        env.backupsStore.write("${id.path}/Game.srm", "tampered".toByteArray())
        assertNull(b.read(id))
    }

    @Test fun unfinishedBackupWithoutMetaIsIgnored() {
        val env = SaveTestEnv(tmp)
        env.backupsStore.write("_backups/mGBA/Game/20260101-000000-manual/Game.srm", byteArrayOf(1))
        assertEquals(emptyList<BackupInfo>(), env.backups().list(env.game))
    }

    @Test fun oversizeSaveFailsTheBackup() {
        val env = SaveTestEnv(tmp)
        env.putPrivate("srm", "x")
        File(env.privateDir, "Game.srm").writeBytes(ByteArray(SaveKinds.MAX_SAVE + 1))
        val out = env.backups().before(env.game, BackupReason.IMPORT)
        assertTrue(out is BackupOutcome.Failed)
        assertFalse(out.safeToContinue)
    }

    @Test fun backupsRootFallsBackToAnyStoreIncludingAFilesDirLikeOne() {
        // the fallback root is just another FileSaveStore (app files folder)
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "fallback")
        val filesDirStore = FileSaveStore(tmp.newFolder("filesDir-SaveBackups"))
        val b = SaveBackups(filesDirStore, env.locator, env.clock)
        val id = created(b.before(env.game, BackupReason.MANUAL))
        assertTrue(filesDirStore.exists(id.path))
    }
}
