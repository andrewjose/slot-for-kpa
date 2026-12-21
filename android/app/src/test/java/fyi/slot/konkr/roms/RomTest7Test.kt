package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Next round, package RS: 3a (app part), 3b, 3d, 3e. */
class RomTest7Test {

    // ------------------------------------------------------------ 3a. an unplugged ROM drive is not a purge

    private val cleanNow = java.time.Instant.parse("2026-12-19T12:00:00Z").toEpochMilli()

    private fun listing(paths: List<String>): RomServerIndexCache {
        val files = paths.joinToString(",") { """{"path":"$it","size":100,"hash":"sha256:aa","etag":"\"e\"","mtime_ns":1,"unit":null,"ignored":null}""" }
        return RomServerIndexCache.fromBody("\"x\"", "2026-12-19T11:00:00Z", """{"complete":true,"files":[$files]}""")
    }

    private fun synced(path: String, size: Long = 100, mtime: Long = 5L, base: String = "sha256:base") =
        RomIndexEntry(path, "/sd/$path", size, mtime, base, base, "downloaded", "2026-12-01T10:00:00Z")

    private fun load(idx: RomSyncIndex, onServer: List<String>) =
        RomCleanUp.load(idx, null, cleanNow, { listing(onServer) }) as RomCleanUpResult.Ready

    @Test fun theWarningNeedsTwentyGamesAndMoreThanHalfGone() {
        assertFalse(RomCleanUp.looksUnplugged(19, 19))
        assertFalse(RomCleanUp.looksUnplugged(20, 10))
        assertTrue(RomCleanUp.looksUnplugged(20, 11))
        assertFalse(RomCleanUp.looksUnplugged(21, 10))
        assertTrue(RomCleanUp.looksUnplugged(21, 11))
    }

    @Test fun onlyTheSystemThatLostMostOfItsGamesIsNamed() {
        val idx = RomSyncIndex("https://pc")
        val snes = (1..30).map { "snes/g$it.sfc" }
        val gba = (1..30).map { "gba/g$it.gba" }
        val nes = (1..5).map { "nes/g$it.nes" }
        for (p in snes + gba + nes) idx.put(synced(p))
        val r = load(idx, snes.take(2) + gba.drop(3))
        assertEquals(listOf("snes"), r.suspect)
        assertEquals(28 + 3 + 5, r.items.size)
        assertTrue(load(idx, snes + gba).suspect.isEmpty())
        assertTrue(RomCleanUp.suspectText(r.suspect).contains("SNES games"))
    }
}
