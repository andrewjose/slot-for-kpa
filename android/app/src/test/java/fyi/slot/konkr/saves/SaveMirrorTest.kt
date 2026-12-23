package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveMirrorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun text(m: SaveMirror, env: SaveTestEnv, ext: String) =
        m.read(env.game.key(ext))?.let { String(it) }

    @Test fun updateWritesFilesAndIndex() {
        val env = SaveTestEnv(tmp)
        val m = env.mirror()
        assertEquals(2, m.update(env.game, mapOf("srm" to "A".toByteArray(), "rtc" to "T".toByteArray())))
        assertEquals("A", text(m, env, "srm"))
        assertTrue(env.mirrorStore.exists("mGBA/Game.srm"))
        val e = env.index.get(env.game.primaryKey)!!
        assertEquals(sha256Hex("A".toByteArray()), e.mirrorSha)
        assertTrue(e.mirroredAt > 0)
    }

    @Test fun identicalContentIsNotRewritten() {
        val env = SaveTestEnv(tmp)
        val m = env.mirror()
        m.update(env.game, mapOf("srm" to "A".toByteArray()))
        val at = env.index.get(env.game.primaryKey)!!.mirroredAt
        m.update(env.game, mapOf("srm" to "A".toByteArray()))
        assertEquals(at, env.index.get(env.game.primaryKey)!!.mirroredAt)
        m.update(env.game, mapOf("srm" to "B".toByteArray()))
        assertTrue(env.index.get(env.game.primaryKey)!!.mirroredAt > at)
        assertEquals("B", text(m, env, "srm"))
    }

    @Test fun emptyOversizeAndUnknownExtensionsAreNotMirrored() {
        val env = SaveTestEnv(tmp)
        val m = env.mirror()
        m.update(env.game, mapOf("srm" to "good".toByteArray()))
        m.update(env.game, mapOf("srm" to ByteArray(0), "nv" to "x".toByteArray()))
        assertEquals("good", text(m, env, "srm"))
        m.update(env.game, mapOf("srm" to ByteArray(SaveKinds.MAX_SAVE + 1)))
        assertEquals("good", text(m, env, "srm"))
        assertNull(m.read(env.game.key("nv"))) // mGBA has no nv file
    }

    @Test fun gameExitedMirrorsThePrivateWorkingCopy() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "old-folder")
        env.putPrivate("srm", "fresh-private")
        MirrorEvents(env.mirror(), env.locator).gameExited(env.game)
        assertEquals("fresh-private", text(env.mirror(), env, "srm"))
    }

    /** Share Core Saves: the other core's copy of the same save is its latest one too. Another save there is not touched. */
    @Test fun gameExitedMirrorsTheOtherCoresCopyOfTheSameSave() {
        val env = SaveTestEnv(tmp)
        val save = ByteArray(512) { 3 }
        val saves = env.privateDir.parentFile!!
        java.io.File(env.privateDir, "Game.srm").writeBytes(save)
        java.io.File(saves, "gpSP").mkdirs()
        java.io.File(saves, "gpSP/Game.srm").writeBytes(save + ByteArray(512) { -1 }) // the same, in a bigger chip
        java.io.File(saves, "VBA-M").mkdirs()
        java.io.File(saves, "VBA-M/Game.srm").writeBytes(ByteArray(512) { 4 })
        val mirror = env.mirror()
        MirrorEvents(mirror, env.locator).gameExited(env.game)
        assertEquals(1024, mirror.read(env.game.copy(core = "gpSP").primaryKey)?.size)
        assertNull(mirror.read(env.game.copy(core = "VBA-M").primaryKey))
    }

    @Test fun restoreDoneAndImportDoneMirrorTheLocationFilesOfTheirKeys() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "restored")
        env.putFolder("rtc", "rtc-restored")
        env.putPrivate("srm", "stale-private")
        val events = MirrorEvents(env.mirror(), env.locator)
        events.restoreDone(env.game, listOf(env.game.key("srm")))
        assertEquals("restored", text(env.mirror(), env, "srm"))
        assertNull(text(env.mirror(), env, "rtc")) // not in the event's keys
        env.putFolder("srm", "imported")
        events.importDone(env.game, listOf(env.game.key("srm"), env.game.key("rtc")))
        assertEquals("imported", text(env.mirror(), env, "srm"))
        assertEquals("rtc-restored", text(env.mirror(), env, "rtc"))
    }

    @Test fun noLocationOrNoSaveLeavesTheMirrorAlone() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "keep")
        val events = MirrorEvents(env.mirror(), env.locator)
        events.gameExited(env.game)
        env.locator.location = null
        events.gameExited(env.game)
        assertEquals("keep", text(env.mirror(), env, "srm"))
    }

    @Test fun mirrorSourceOffersTheLatestAndFetchesAllFiles() {
        val env = SaveTestEnv(tmp)
        val m = env.mirror()
        val src = MirrorSource(m)
        assertNull(src.latest(env.game.primaryKey))
        m.update(env.game, mapOf("srm" to "S".toByteArray(), "rtc" to "R".toByteArray()))
        val c = src.latest(env.game.primaryKey)!!
        assertEquals("mirror", c.source)
        assertEquals(sha256Hex("S".toByteArray()), c.sha256)
        assertEquals(1L, c.size)
        assertTrue(c.mtime > 0)
        val files = src.fetch(c)
        assertEquals("S", String(files.getValue("srm")))
        assertEquals("R", String(files.getValue("rtc")))
        assertEquals(emptyMap<String, ByteArray>(), src.fetch(c.copy(source = "backup")))
        assertEquals(emptyMap<String, ByteArray>(), src.fetch(c.copy(key = SaveKey("..", "x", "srm"))))
    }

    @Test fun backupSourceOffersTheNewestBackupWithASave() {
        val env = SaveTestEnv(tmp)
        val b = env.backups()
        val src = BackupSource(b)
        assertNull(src.latest(env.game.primaryKey))
        env.putFolder("srm", "one")
        b.before(env.game, BackupReason.MANUAL)
        env.putFolder("srm", "two")
        env.putFolder("rtc", "clock")
        b.before(env.game, BackupReason.EXIT)
        val c = src.latest(env.game.primaryKey)!!
        assertEquals("backup", c.source)
        assertEquals(sha256Hex("two".toByteArray()), c.sha256)
        val files = src.fetch(c)
        assertEquals("two", String(files.getValue("srm")))
        assertEquals("clock", String(files.getValue("rtc")))
        assertNotNull(c.label)
        assertEquals(emptyMap<String, ByteArray>(), src.fetch(c.copy(ref = "_backups/../x/y")))
        assertEquals(emptyMap<String, ByteArray>(), src.fetch(c.copy(ref = "other/mGBA/Game/x")))
    }
}
