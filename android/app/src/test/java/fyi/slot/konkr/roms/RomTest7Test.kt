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

    // ------------------------------------------------------------ 3b. a samp1 entry without a date adopts the first one

    private val big = 1_288_490_188L

    @Test fun aSampledEntryWithMtimeZeroAdoptsTheFirstObservedMtimeOnce() {
        val cur = synced("ps2/Game.iso", size = big, mtime = 0L, base = "samp1:base")
        val adopted = romApplyHashNote(cur, RomHashNote("ps2/Game.iso", big, 9L, "samp1:base"), null)
        assertEquals(9L, adopted.mtime)
        // once a date is recorded it is protected again
        assertEquals(9L, romApplyHashNote(adopted, RomHashNote("ps2/Game.iso", big, 12L, "samp1:base"), null).mtime)
        // a different size is not this file's first date
        val other = romApplyHashNote(cur, RomHashNote("ps2/Game.iso", big + 1, 9L, "samp1:base"), null)
        assertEquals(0L, other.mtime)
        assertEquals(big, other.size)
    }

    // ------------------------------------------------------------ 3d. "Not now" snoozes the question

    private val day = RomPushSnooze.MS

    @Test fun notNowHoldsForADayWhileTheFileSetIsUnchanged() {
        val prefs = RomSyncPrefs(fyi.slot.konkr.saves.cloud.MemoryKeyValueStore())
        val ask = RomFirstPush("SNES", listOf("snes/b.sfc", "snes/a.sfc"), 2)
        val gba = RomFirstPush("gba", listOf("gba/c.gba"), 1)
        val t = 1_766_000_000_000L
        assertEquals(listOf(ask, gba), prefs.dueAsks(listOf(ask, gba), t))
        prefs.snoozePush(ask, t)
        // snoozed: only the other system is asked; the order of the files does not matter
        assertEquals(listOf(gba), prefs.dueAsks(listOf(ask, gba), t + day - 1))
        assertTrue(prefs.dueAsks(listOf(ask.copy(system = "snes", files = ask.files.reversed())), t + 1).isEmpty())
        // expired
        assertEquals(listOf(ask), prefs.dueAsks(listOf(ask), t + day))
        // a changed set asks again
        val more = ask.copy(files = ask.files + "snes/new.sfc")
        assertEquals(listOf(more), prefs.dueAsks(listOf(more), t + 1))
        val fewer = ask.copy(files = ask.files.drop(1))
        assertEquals(listOf(fewer), prefs.dueAsks(listOf(fewer), t + 1))
        // the clock went back: not snoozed forever
        assertEquals(listOf(ask), prefs.dueAsks(listOf(ask), t - day))
    }

    @Test fun anExplicitSyncStillGetsTheQuestionFromThePlanner() {
        // The snooze is not a planner input: Sync This System reads the plan's own askFirstPush.
        val answered = HashSet<String>()
        val ask = RomFirstPush("snes", listOf("snes/a.sfc"), 1)
        assertFalse(RomSyncPlan.applyFirstPush(ask, RomSyncPlan.FirstPushAnswer.NOT_NOW, RomLocalOnly(), answered))
        assertTrue(answered.isEmpty())
    }
}
