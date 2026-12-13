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

    // Review M6: a private working copy that differs from the folder's is backed up too.

    @Test fun aDifferentPrivateCopyGetsASecondBackup() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "folder-copy")
        env.putFolder("rtc", "clock")
        env.putPrivate("srm", "private-copy")
        val b = env.backups()
        val out = b.before(env.game, BackupReason.IMPORT)
        assertTrue(out is BackupOutcome.Created)
        val list = b.list(env.game)
        assertEquals(2, list.size)
        val folderCopy = list.single { !it.privateCopy }
        val privateCopy = list.single { it.privateCopy }
        assertEquals(created(out), folderCopy.id)
        assertEquals("folder-copy", String(b.read(folderCopy.id)!!.getValue("srm")))
        assertEquals("clock", String(b.read(folderCopy.id)!!.getValue("rtc")))
        // The second one holds only what the private copy has, and says what it is.
        assertEquals(mapOf("srm" to "private-copy"), b.read(privateCopy.id)!!.mapValues { String(it.value) })
        assertEquals(SaveBackups.PRIVATE_LABEL, privateCopy.label)
        assertEquals(BackupReason.IMPORT, privateCopy.reason)
        assertNotEquals(folderCopy.id.folder, privateCopy.id.folder)
    }

    @Test fun thePrivateCopyBackupRestoresLikeAnyOther() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "folder-copy")
        env.putPrivate("srm", "private-copy")
        val b = env.backups()
        b.before(env.game, BackupReason.MANUAL, "mine")
        val privateCopy = b.list(env.game).single { it.privateCopy }
        assertTrue(privateCopy.manual) // a manual backup keeps both copies for good
        assertEquals("mine (${SaveBackups.PRIVATE_LABEL})", privateCopy.label)
        val source = BackupSource(b)
        val candidate = Candidate(
            BackupSource.NAME, env.game.primaryKey, privateCopy.files.single().sha256, privateCopy.createdMs,
            privateCopy.files.single().size, privateCopy.id.path, "private",
        )
        val result = SaveRestore(b, env.locator, NoSaveEvents) { _, _, _ -> }.restore(env.game, candidate, source)
        assertTrue(result is RestoreResult.Done)
        assertEquals("private-copy", env.folderText("srm"))
    }

    @Test fun aMatchingPrivateCopyAddsNoSecondBackup() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "same")
        env.putPrivate("srm", "same")
        env.putPrivate("rtc", "private-only-clock") // not in the folder: part of the one backup
        val b = env.backups()
        b.before(env.game, BackupReason.IMPORT)
        val list = b.list(env.game)
        assertEquals(1, list.size)
        assertFalse(list[0].privateCopy)
        assertEquals(listOf("srm", "rtc"), list[0].files.map { it.ext })
    }

    @Test fun eachKindIsDedupedAgainstItsOwnNewest() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "folder-copy")
        env.putPrivate("srm", "private-copy")
        val b = env.backups()
        b.before(env.game, BackupReason.IMPORT)
        // Nothing changed: no new backup of either kind.
        assertEquals(BackupOutcome.NothingToBackUp, b.before(env.game, BackupReason.EXIT))
        assertEquals(2, b.list(env.game).size)
        // Only the private copy changed: only it gets a new backup.
        env.putPrivate("srm", "private-copy-2")
        val out = b.before(env.game, BackupReason.EXIT)
        assertTrue(out is BackupOutcome.Created)
        val list = b.list(env.game)
        assertEquals(3, list.size)
        assertEquals(2, list.count { it.privateCopy })
        assertTrue(list.first { it.id == created(out) }.privateCopy)
    }

    @Test fun pruningKeepsBothBackupsJustTaken() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "folder-copy")
        env.putPrivate("srm", "private-copy")
        val b = env.backups(keepAuto = 1)
        b.before(env.game, BackupReason.IMPORT)
        assertEquals(2, b.list(env.game).size)
    }

    // Review L3: the private copy pairs with its main backup.

    @Test fun thePrivateCopyHasItsMainBackupsTimeAndListsRightAfterIt() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "folder-copy")
        env.putPrivate("srm", "private-copy")
        val b = env.backups()
        val main = created(b.before(env.game, BackupReason.IMPORT))
        val list = b.list(env.game)
        assertEquals(listOf(false, true), list.map { it.privateCopy })
        assertEquals(main, list[0].id)
        assertEquals(main.folder + SaveBackups.PRIVATE_SUFFIX, list[1].id.folder)
        assertEquals(list[0].createdMs, list[1].createdMs)
        // A later pair lists before it, again main first.
        env.putFolder("srm", "folder-copy-2")
        env.putPrivate("srm", "private-copy-2")
        val later = created(b.before(env.game, BackupReason.EXIT))
        assertEquals(listOf(later, main), b.list(env.game).filter { !it.privateCopy }.map { it.id })
        assertEquals(listOf(false, true, false, true), b.list(env.game).map { it.privateCopy })
    }

    @Test fun aMainBackupAndItsPrivateCopyCountAsOneAgainstKeepAuto() {
        val env = SaveTestEnv(tmp)
        val b = env.backups(keepAuto = 2)
        for (i in 1..4) {
            env.putFolder("srm", "folder-$i")
            env.putPrivate("srm", "private-$i")
            created(b.before(env.game, BackupReason.EXIT))
        }
        val list = b.list(env.game)
        assertEquals(4, list.size) // two pairs, not two single backups
        assertEquals(
            listOf("folder-4", "private-4", "folder-3", "private-3"),
            list.map { String(b.read(it.id)!!.getValue("srm")) },
        )
    }

    @Test fun aFailedPrivateCopyStillLetsTheChangeGoOn() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "folder-copy")
        env.putPrivate("srm", "private-copy")
        val store = fyi.slot.konkr.saves.testutil.MemorySaveStore()
        store.failWrites = { it.contains(SaveBackups.PRIVATE_SUFFIX + "/") }
        val warnings = ArrayList<String>()
        val b = SaveBackups(store, env.locator, env.clock, keepAuto = 1, onWarning = { warnings.add(it) })
        // An older pair to prune: keepAuto 1 still prunes after the private copy failed.
        env.putFolder("srm", "older")
        created(b.before(env.game, BackupReason.EXIT))
        env.putFolder("srm", "folder-copy")
        val out = b.before(env.game, BackupReason.IMPORT)
        assertTrue(out.safeToContinue)
        assertTrue(out is BackupOutcome.Created)
        assertTrue((out as BackupOutcome.Created).warning!!.contains("own copy"))
        assertEquals(2, warnings.size)
        val list = b.list(env.game)
        assertEquals(listOf(out.id), list.map { it.id })
        assertEquals("folder-copy", String(b.read(out.id)!!.getValue("srm")))
    }

    // Review N3: a copy that was never in the save location is kept as a backup of its own.

    @Test fun keepStoresTheGivenFilesAsALabelledAutomaticBackup() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "current")
        val b = env.backups()
        val out = b.keep(env.game, mapOf("srm" to "outside".toByteArray(), "bad" to byteArrayOf(1)), BackupReason.IMPORT, "from your games folder")
        val id = created(out)
        val info = b.list(env.game).single()
        assertEquals(id, info.id)
        assertEquals("from your games folder", info.label)
        assertFalse(info.manual)
        assertEquals(mapOf("srm" to "outside"), b.read(id)!!.mapValues { String(it.value) })
        assertEquals("current", env.folderText("srm"))
        assertEquals(BackupOutcome.NothingToBackUp, b.keep(env.game, emptyMap(), BackupReason.IMPORT, "x"))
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
