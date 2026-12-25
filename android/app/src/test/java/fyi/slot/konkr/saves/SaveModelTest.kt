package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveModelTest {
    /** name -> expected "stem|ext", or null when the file is not a save. */
    private val table: List<Pair<String, String?>> = listOf(
        "Game.srm" to "Game|srm",
        "Game.rtc" to "Game|rtc",
        "Game.nv" to "Game|nv",
        "Game.mcr" to "Game|mcr",
        "Game.flash" to "Game|flash",
        "Game.ngf" to "Game|ngf",
        "Game.SRM" to "Game|srm",
        "Game [1a2b3c4d].srm" to "Game [1a2b3c4d]|srm",
        "Super Game v1.2.srm" to "Super Game v1.2|srm",
        "Game.state.auto" to null,
        "Game.state" to null,
        "Game.state1" to null,
        "Game.state1.png" to null,
        "Game.srm.folder-20261201-101010" to null,
        "Game.srm.before-transfer-20261201" to null,
        "Game.srm.slot-20261201" to null,
        "Game (1).srm" to null,
        "Game (12).rtc" to null,
        "Game.sync-conflict-20261201-101010-ABCDEFG.srm" to null,
        "Game.srm.tmp" to null,
        "Game.srm.slot-tmp" to null,
        "Game.gba" to null,
        "Game" to null,
        ".srm" to null,
        "Game." to null,
        "manifest.json" to null,
    )

    @Test fun classificationTable() {
        for ((name, expected) in table) {
            val parsed = SaveKinds.parseName(name)
            val actual = parsed?.let { "${it.stem}|${it.ext}" }
            assertEquals(name, expected, actual)
            assertEquals(name, expected != null, SaveKinds.isSaveFileName(name))
        }
    }

    @Test fun keyOfUsesTheCoreFolder() {
        val key = SaveKinds.keyOf("mGBA", "Game.srm")!!
        assertEquals(SaveKey("mGBA", "Game", "srm"), key)
        assertEquals("mGBA/Game.srm", key.path)
        assertEquals("Game.srm", key.fileName)
        assertNull(SaveKinds.keyOf("mGBA", "Game.state.auto"))
        assertEquals("Game.srm", SaveKey("", "Game", "srm").path)
    }

    @Test fun extrasPerCore() {
        assertEquals(listOf("srm", "rtc"), SaveKinds.extsFor("mGBA"))
        assertEquals(listOf("srm", "rtc", "nv", "mcr"), SaveKinds.extsFor("Geolith"))
        assertEquals(listOf("srm", "rtc", "flash"), SaveKinds.extsFor("Beetle NeoPop"))
        assertEquals(listOf("srm", "rtc", "ngf"), SaveKinds.extsFor("RACE"))
        // every extra is a recognised save extension
        for (core in listOf("Geolith", "Beetle NeoPop", "RACE")) {
            assertTrue(SaveKinds.extsFor(core).all { it in SaveKinds.SAVE_EXTS })
        }
    }

    @Test fun excludedDirectories() {
        for (d in listOf("_backups", "_replaced", "_versions", "backups", "Backups", "logs", "states")) {
            assertTrue(d, SaveKinds.isExcludedDir(d))
        }
        for (d in listOf("mGBA", "Geolith", "GBA")) assertFalse(d, SaveKinds.isExcludedDir(d))
    }

    @Test fun maxSaveIsTwoMiB() {
        assertEquals(2 * 1024 * 1024, SaveKinds.MAX_SAVE)
    }

    @Test fun sha256Known() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", sha256Hex(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc".toByteArray()))
        // high bytes hex correctly (no sign extension)
        assertEquals(64, sha256Hex(ByteArray(3) { 0xff.toByte() }).length)
    }

    @Test fun saveFileOfBytes() {
        val key = SaveKey.primary("mGBA", "Game")
        val f = SaveFile.of(key, "abc".toByteArray(), 42)
        assertEquals(3L, f.size)
        assertEquals(42L, f.mtime)
        assertEquals(sha256Hex("abc".toByteArray()), f.sha256)
        assertEquals(key, f.key)
    }

    @Test fun keySafety() {
        assertTrue(SaveKey("mGBA", "Game [1a2b3c4d]", "srm").isSafe)
        assertTrue(SaveKey("", "Game", "srm").isSafe)
        assertFalse(SaveKey("mGBA", "../Game", "srm").isSafe)
        assertFalse(SaveKey("mGBA", "a/b", "srm").isSafe)
        assertFalse(SaveKey("mGBA", "a\\b", "srm").isSafe)
        assertFalse(SaveKey("..", "Game", "srm").isSafe)
        assertFalse(SaveKey(".", "Game", "srm").isSafe)
        assertFalse(SaveKey("mGBA", "..", "srm").isSafe)
        assertFalse(SaveKey("mGBA", "../..", "srm").isSafe)
        val twist = "Time Twist - Rekishi no Katasumi de... (English v1.1)"
        assertTrue(SaveKey("FCEUmm", twist, "srm").isSafe)
        assertTrue(SaveKey("FCEUmm", twist, "state.auto").isSafe)
        assertNull(ArchiveNames.unsafeReason("FCEUmm/$twist.srm"))
        assertEquals("path traversal", ArchiveNames.unsafeReason("FCEUmm/../x.srm"))
        assertFalse(SaveKey("a/b", "Game", "srm").isSafe)
        assertFalse(SaveKey("mGBA", "", "srm").isSafe)
        assertFalse(SaveKey("mGBA", "Game", "").isSafe)
        assertFalse(SaveKey("mGBA", "Ga\u0000me", "srm").isSafe)
        assertEquals(SaveKey("mGBA", "Game", "rtc"), SaveKey.primary("mGBA", "Game").withExt("rtc"))
    }
}
