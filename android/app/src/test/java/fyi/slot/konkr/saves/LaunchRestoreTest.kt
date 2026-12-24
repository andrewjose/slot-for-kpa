package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LaunchRestoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val game = LibraryGame("u", "Game.gba", "gba", "GBA", "mGBA", "Game")

    private class FakeSource(override val name: String, val cand: Candidate?, val boom: Boolean = false) : SaveSource {
        override fun latest(key: SaveKey): Candidate? {
            if (boom) throw IllegalStateException("down")
            return cand
        }
        override fun fetch(candidate: Candidate): Map<String, ByteArray> = emptyMap()
    }

    private fun cand(source: String, size: Long = 8) =
        Candidate(source, game.primaryKey, "aa", 1, size, "r", source)

    @Test fun localSaveAlwaysWins() {
        val sources = listOf(FakeSource("mirror", cand("mirror")))
        assertEquals(LaunchDecision.Proceed, LaunchRestore.decide(game, true, false, sources))
        assertEquals(LaunchDecision.Proceed, LaunchRestore.decide(game, false, true, sources))
        assertEquals(LaunchDecision.Proceed, LaunchRestore.decide(game, true, true, sources))
    }

    @Test fun mirrorBeatsBackupBeatsCloud() {
        val m = FakeSource("mirror", cand("mirror"))
        val b = FakeSource("backup", cand("backup"))
        val c = FakeSource("cloud", cand("cloud"))
        assertEquals("mirror", (LaunchRestore.decide(game, false, false, listOf(m, b, c)) as LaunchDecision.Offer).candidate.source)
        assertEquals("backup", (LaunchRestore.decide(game, false, false, listOf(FakeSource("mirror", null), b, c)) as LaunchDecision.Offer).candidate.source)
        assertEquals("cloud", (LaunchRestore.decide(game, false, false, listOf(FakeSource("mirror", null), FakeSource("backup", null), c)) as LaunchDecision.Offer).candidate.source)
    }

    @Test fun nothingAvailableMeansProceedAndAFailingSourceIsSkipped() {
        assertEquals(LaunchDecision.Proceed, LaunchRestore.decide(game, false, false, emptyList()))
        assertEquals(LaunchDecision.Proceed, LaunchRestore.decide(game, false, false, listOf(FakeSource("mirror", null))))
        val d = LaunchRestore.decide(game, false, false, listOf(FakeSource("mirror", null, boom = true), FakeSource("backup", cand("backup"))))
        assertEquals("backup", (d as LaunchDecision.Offer).candidate.source)
        assertEquals(LaunchDecision.Proceed, LaunchRestore.decide(game, false, false, listOf(FakeSource("mirror", cand("mirror", size = 0)))))
    }

    @Test fun sourceOfFindsTheProducingSource() {
        val m = FakeSource("mirror", null)
        val b = FakeSource("backup", null)
        assertEquals(b, LaunchRestore.sourceOf(cand("backup"), listOf(m, b)))
        assertEquals(null, LaunchRestore.sourceOf(cand("cloud"), listOf(m, b)))
    }

    @Test fun eventsLookAtTheFolderAndThePrivateCopy() {
        val env = SaveTestEnv(tmp)
        env.mirror().update(env.game, mapOf("srm" to "mirrored".toByteArray()))
        val events = LaunchRestoreEvents(env.locator, listOf(MirrorSource(env.mirror()), BackupSource(env.backups())))
        assertTrue(events.beforeLaunch(env.game) is LaunchDecision.Offer)
        env.putPrivate("srm", "local")
        assertEquals(LaunchDecision.Proceed, events.beforeLaunch(env.game))
        java.io.File(env.privateDir, "Game.srm").delete()
        env.putFolder("srm", "in-folder")
        assertEquals(LaunchDecision.Proceed, events.beforeLaunch(env.game))
        env.locator.location = null
        assertEquals(LaunchDecision.Proceed, events.beforeLaunch(env.game))
    }

    @Test fun fullFlowMirrorThenBackupFallback() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "important")
        val backups = env.backups()
        backups.before(env.game, BackupReason.MANUAL)
        val sources = listOf(MirrorSource(env.mirror()), BackupSource(backups))
        java.io.File(env.folderRoot, "mGBA/Game.srm").delete()
        // no mirror yet: the backup is offered
        assertEquals("backup", (LaunchRestoreEvents(env.locator, sources).beforeLaunch(env.game) as LaunchDecision.Offer).candidate.source)
        // after an exit mirrors a save, the mirror takes precedence
        env.putPrivate("srm", "latest")
        MirrorEvents(env.mirror(), env.locator).gameExited(env.game)
        java.io.File(env.privateDir, "Game.srm").delete()
        assertEquals("mirror", (LaunchRestoreEvents(env.locator, sources).beforeLaunch(env.game) as LaunchDecision.Offer).candidate.source)
    }

    @Test fun compositeFansOutSurvivesThrowingListenersAndTakesTheFirstOffer() {
        val calls = ArrayList<String>()
        val thrower = object : SaveEvents {
            override fun gameExited(game: LibraryGame) { throw IllegalStateException("x") }
            override fun restoreDone(game: LibraryGame, keys: List<SaveKey>) { throw IllegalStateException("x") }
            override fun importDone(game: LibraryGame, keys: List<SaveKey>) { throw IllegalStateException("x") }
            override fun beforeLaunch(game: LibraryGame): LaunchDecision { throw IllegalStateException("x") }
        }
        val recorder = object : SaveEvents {
            override fun gameExited(game: LibraryGame) { calls.add("exit") }
            override fun restoreDone(game: LibraryGame, keys: List<SaveKey>) { calls.add("restore") }
            override fun importDone(game: LibraryGame, keys: List<SaveKey>) { calls.add("import") }
            override fun beforeLaunch(game: LibraryGame): LaunchDecision = LaunchDecision.Offer(cand("mirror"))
        }
        val c = CompositeSaveEvents(listOf(thrower, recorder))
        c.gameExited(game); c.restoreDone(game, emptyList()); c.importDone(game, emptyList())
        assertEquals(listOf("exit", "restore", "import"), calls)
        assertTrue(c.beforeLaunch(game) is LaunchDecision.Offer)
        assertEquals(LaunchDecision.Proceed, CompositeSaveEvents(listOf(thrower)).beforeLaunch(game))
    }

    @Test fun exitSnapshotOnlyWhenEnabledAndDeduped() {
        val env = SaveTestEnv(tmp)
        env.putFolder("srm", "state-1")
        val backups = env.backups()
        var on = false
        val events = ExitSnapshotEvents(backups) { on }
        events.gameExited(env.game)
        assertEquals(0, backups.list(env.game).size)
        on = true
        events.gameExited(env.game)
        events.gameExited(env.game) // identical: no duplicate
        val list = backups.list(env.game)
        assertEquals(1, list.size)
        assertEquals(BackupReason.EXIT, list[0].reason)
    }

    @Test fun sharedGbaSavesSkipTheOfferOnlyForGba() {
        assertTrue(LaunchRestore.skipForSharedGba("gba", true))
        assertTrue(LaunchRestore.skipForSharedGba("GBA", true))
        assertFalse(LaunchRestore.skipForSharedGba("gba", false))
        assertFalse(LaunchRestore.skipForSharedGba("gb", true))
        assertFalse(LaunchRestore.skipForSharedGba("nes", true))
    }

    @Test fun launchWindowCoversPlayingAndARecentPreparedLaunch() {
        // A core that is still starting after the window: the frame it starts in has not returned.
        val late = 1_000L + LaunchWindow.WINDOW_MS + 30_000L
        assertTrue(LaunchWindow.busy(false, 1_000L, late, frameSince = 2_000L))
        assertFalse(LaunchWindow.busy(false, 1_000L, late, frameSince = late - 16L)) // an ordinary frame
        assertFalse(LaunchWindow.busy(false, 0L, late, frameSince = 2_000L)) // no launch at all
        // After a launch that never reached PLAYING, a stall on the shelf long after it is not that launch.
        val stall = 1_000L + LaunchWindow.WINDOW_MS + 600_000L
        assertFalse(LaunchWindow.busy(false, 1_000L, stall + 5_000L, frameSince = stall))
        // A frame that was already running when the launch was prepared counts.
        assertTrue(LaunchWindow.busy(false, 1_000L, late, frameSince = 900L))
        assertTrue(LaunchWindow.busy(true, 0L, 1_000L))
        assertFalse(LaunchWindow.busy(false, 0L, 1_000L))
        assertTrue(LaunchWindow.busy(false, 1_000L, 1_000L))
        assertTrue(LaunchWindow.busy(false, 1_000L, 1_000L + LaunchWindow.WINDOW_MS))
        assertFalse(LaunchWindow.busy(false, 1_000L, 1_001L + LaunchWindow.WINDOW_MS))
        // A clock that went backwards (reboot-free elapsedRealtime never does) is not busy.
        assertFalse(LaunchWindow.busy(false, 5_000L, 1_000L))
    }

    /** "Played on another device" is looked for only in a game that runs, never while a launch waits for its own cloud check. */
    @Test fun aLaunchIsOverOnlyWhenItsGameRuns() {
        assertTrue(LaunchWindow.busy(false, 1_000L, 2_000L)) // busy says yes from the start of the launch on
        assertFalse(LaunchWindow.over(playing = false, checking = false))
        assertFalse(LaunchWindow.over(playing = false, checking = true))
        assertFalse(LaunchWindow.over(playing = true, checking = true))
        assertTrue(LaunchWindow.over(playing = true, checking = false))
    }
}
