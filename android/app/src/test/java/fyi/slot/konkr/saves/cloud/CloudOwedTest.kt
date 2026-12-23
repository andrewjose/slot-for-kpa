package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.testutil.testGame
import fyi.slot.konkr.saves.cloud.AutoSyncPolicy.Result
import fyi.slot.konkr.sync.SyncBoard
import fyi.slot.konkr.sync.SyncItem
import fyi.slot.konkr.sync.SyncText
import fyi.slot.konkr.sync.SyncWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudOwedTest {
    private val zelda = testGame("Zelda.gba", "mGBA")
    private val tetris = testGame("Tetris.gb", "mGBA")
    private fun id(g: LibraryGame) = StateId(g.core, g.saveStem)
    private val z = id(zelda)
    private val gone = StateId("mGBA", "Removed")
    private val library = mapOf(z to zelda, id(tetris) to tetris)
    private val none = StateOwed(emptySet(), emptySet(), emptySet(), emptyList())
    private val now = 100L * 60 * 1000

    private fun owed(
        automatic: Boolean = true, unsent: Set<StateId> = emptySet(), uncopied: Set<StateId> = emptySet(), saveQ: Set<StateId> = emptySet(),
        stateQ: Set<StateId> = emptySet(), held: Set<StateId> = emptySet(), states: StateOwed = none, needs: List<StateNeed> = emptyList(),
        wanted: Int = 0, retry: Boolean = false, settled: Boolean = false,
    ) = CloudOwed.of(OwedFacts(automatic, library, unsent, uncopied, saveQ, stateQ, held, states, needs, wanted, retry, settled, now))

    private fun need(kind: StateNeedKind, g: LibraryGame = zelda) = StateNeed(g, kind, "sha", "why")
    private fun announced(ageMs: Long, id: StateId = z) =
        StateAnnounced(id, StateMeta("s", 1L, StateMeta.NO_ETAG, 1L, "Odin", "v", "mGBA", "none"), now - ageMs)

    @Test fun manualShowsNoDotsForADownloadWithNothingScheduled() {
        assertEquals(0, owed(automatic = false, wanted = 2).byItself)
        assertEquals(2, owed(automatic = false, wanted = 2, retry = true).byItself)
    }

    @Test fun whatIsHeldStaysAfterARunThatDidNotLookAtEverything() {
        val t = id(tetris)
        val before = setOf(z, t)
        fun after(change: SyncReport.() -> Unit) = HeldGames.after(before, SyncReport().apply(change))
        assertEquals(before, after { gameStarted = true })
        assertEquals(before, after { stopped = CancelToken.Reason.TIMED_OUT })
        assertEquals(before, after { failure = DavFailure.Network("lost") })
        assertEquals(setOf(t), after { gameStarted = true; pulled.add(zelda.primaryKey) })
        assertEquals(emptySet<StateId>(), after {})
        assertEquals(setOf(z), after { held.add(zelda) })
    }

    @Test fun afterCancelWhatIsUnsentIsSaidAndNotShownAsGoingOn() {
        val o = CloudOwed.of(OwedFacts(true, library, unsentSaves = setOf(z), wanted = 1, cancelled = true))
        assertEquals(0, o.byItself)
        assertTrue(o.notSent)
        assertEquals(1, o.unsent) // leaving slot still holds on and sends it
    }

    @Test fun nothingOwed() {
        val o = owed(settled = true)
        assertTrue(o.nothing)
        assertFalse(o.expected)
    }

    @Test fun whatSlotDoesByItself() {
        assertEquals(1, owed(unsent = setOf(z)).byItself)
        assertEquals(1, owed(states = none.copy(unsent = setOf(z))).byItself)
        assertEquals(1, owed(states = none.copy(newer = setOf(z))).byItself)
        assertEquals(1, owed(states = none.copy(newer = setOf(z), downloaded = setOf(z))).byItself)
        assertEquals(2, owed(wanted = 2).byItself)
        assertEquals(1, owed(retry = true).byItself)
        val young = owed(states = none.copy(announced = listOf(announced(60_000))))
        assertEquals(1, young.byItself)
        assertTrue(young.expected)
        // All of that is the icon's dots, none of it a line for the player.
        assertTrue(young.waiting.isEmpty())
    }

    @Test fun anAnnouncementThatNeverCameIsALineNotAnIcon() {
        val o = owed(states = none.copy(announced = listOf(announced(CloudOwed.ANNOUNCED_MS))))
        assertTrue(o.nothing)
        assertEquals("Odin", o.late.single().meta.device)
    }

    @Test fun gamesThatAreGoneOrPausedCountForNothing() {
        val o = owed(unsent = setOf(gone), uncopied = setOf(gone), saveQ = setOf(gone), stateQ = setOf(gone), held = setOf(gone),
            states = StateOwed(setOf(gone), setOf(gone), setOf(gone), listOf(announced(1, gone), announced(CloudOwed.ANNOUNCED_MS, gone))),
            needs = listOf(need(StateNeedKind.TINY, testGame("Removed.gba", "mGBA"))))
        assertTrue(o.nothing)
        assertTrue(o.late.isEmpty())
    }

    @Test fun whatNeedsThePlayer() {
        assertEquals(listOf(WaitItem.SaveQuestion(zelda)), owed(saveQ = setOf(z)).waiting)
        assertEquals(listOf(WaitItem.StateQuestion(zelda)), owed(stateQ = setOf(z)).waiting)
        assertEquals(listOf(WaitItem.Held(zelda)), owed(held = setOf(z)).waiting)
        assertEquals(listOf(WaitItem.Uncopied(zelda)), owed(uncopied = setOf(z)).waiting)
        for (kind in StateNeedKind.values().filter { it != StateNeedKind.HELD }) {
            assertEquals(listOf(WaitItem.Need(need(kind))), owed(needs = listOf(need(kind))).waiting)
        }
        assertEquals(1, owed(needs = listOf(need(StateNeedKind.CLOCK_OFF), need(StateNeedKind.CLOCK_OFF, tetris))).waiting.size)
    }

    @Test fun aSaveThatWaitsForAnAnswerIsNotAlsoOwed() {
        for (o in listOf(
            owed(unsent = setOf(z), saveQ = setOf(z), states = none.copy(unsent = setOf(z), newer = setOf(z)), needs = listOf(need(StateNeedKind.HELD))),
            owed(unsent = setOf(z), held = setOf(z), states = none.copy(unsent = setOf(z), downloaded = setOf(z))),
            owed(unsent = setOf(z), uncopied = setOf(z), states = none.copy(unsent = setOf(z))),
            owed(stateQ = setOf(z), states = none.copy(unsent = setOf(z), newer = setOf(z))),
        )) {
            assertEquals(0, o.byItself)
            assertEquals(1, o.waiting.size)
        }
    }

    /** "Never stuck": what a run that went through did not send is said, not shown as dots for good. */
    @Test fun afterARunThatWentThroughWhatIsLeftBecomesALine() {
        val held = need(StateNeedKind.HELD)
        assertEquals(1, owed(states = none.copy(unsent = setOf(z)), needs = listOf(held)).byItself)
        val o = owed(states = none.copy(unsent = setOf(z)), needs = listOf(held), settled = true)
        assertEquals(0, o.byItself)
        assertEquals(listOf(WaitItem.Need(held)), o.waiting)
        assertEquals(listOf(WaitItem.Stuck(zelda, state = true)), owed(states = none.copy(unsent = setOf(z)), settled = true).waiting)
        assertEquals(listOf(WaitItem.Stuck(zelda, state = false)), owed(unsent = setOf(z), states = none.copy(unsent = setOf(z)), settled = true).waiting)
        assertTrue(owed(states = none.copy(newer = setOf(z), downloaded = setOf(z)), settled = true).nothing)
    }

    @Test fun manualSaysNotSentAndDoesNothingByItself() {
        val o = owed(automatic = false, unsent = setOf(z), states = StateOwed(setOf(z), setOf(id(tetris)), emptySet(), listOf(announced(1))))
        assertTrue(o.notSent)
        assertEquals(0, o.byItself)
        assertTrue(o.waiting.isEmpty())
        assertTrue(owed(automatic = false, states = none.copy(unsent = setOf(z))).notSent)
        assertFalse(owed(automatic = false, unsent = setOf(gone)).notSent)
        assertEquals(1, owed(automatic = false, wanted = 1, retry = true).byItself) // G1 goes on in Manual
        assertFalse(owed(unsent = setOf(z)).notSent)
    }

    // --- what a run tells the policy ---------------------------------------------------------------------

    private fun done(change: SyncReport.() -> Unit = {}) = SyncOutcome.Done(SyncReport().apply(change))

    @Test fun resultsOfASaveRun() {
        fun of(o: SyncOutcome?, net: Boolean = true, stopped: CancelToken.Reason? = null) = AutoResults.of(o, net, stopped)
        assertEquals(Result.OK, of(done()))
        // Questions and games held for the launch are not failures, and are not retried.
        assertEquals(Result.OK, of(done { problems = 3; held.add(zelda); skipped.add("x") }))
        assertEquals(Result.BUSY, of(done { gameStarted = true; errors.add("x") }))
        assertEquals(Result.PARTIAL, of(done { stopped = CancelToken.Reason.TIMED_OUT }))
        assertEquals(Result.FAILED, of(done { errors.add("x") }))
        assertEquals(Result.FAILED, of(done { failure = DavFailure.ServerError(503) }))
        assertEquals(Result.UNREACHABLE, of(done { failure = DavFailure.Network("x") }))
        assertEquals(Result.UNREACHABLE, of(SyncOutcome.Unreachable(DavFailure.Network("x"))))
        assertEquals(Result.UNREACHABLE_NO_NET, of(SyncOutcome.Unreachable(DavFailure.Network("x")), net = false))
        assertEquals(Result.FAILED, of(SyncOutcome.Unreachable(DavFailure.Tls("x"))))
        assertEquals(Result.FAILED, of(SyncOutcome.Unreachable(DavFailure.Unauthorized())))
        for (o in listOf(null, SyncOutcome.GameRunning, SyncOutcome.AlreadyRunning, SyncOutcome.NotStarted)) assertEquals(Result.BUSY, of(o))
        // A request cut off by the time limit is not a server that is away.
        assertEquals(Result.FAILED, of(SyncOutcome.Unreachable(DavFailure.Network("x")), stopped = CancelToken.Reason.TIMED_OUT))
    }

    @Test fun aCancelledRunIsNotStartedAgainAtOnceAndIsNoGoodRun() {
        var time = 0L
        for (r in listOf(
            AutoResults.of(done { stopped = CancelToken.Reason.CANCELLED }, true),
            AutoResults.of(SyncOutcome.Unreachable(DavFailure.Network("x")), true, CancelToken.Reason.CANCELLED),
            AutoResults.of(StateReport().also { it.stopped = CancelToken.Reason.CANCELLED }, true),
        )) {
            val policy = AutoSyncPolicy { time }
            assertEquals(AutoSyncPolicy.Next.Now(true), policy.on(AutoSyncPolicy.Trigger.START, false, true))
            assertEquals(AutoSyncPolicy.Next.None, policy.ended(r, true))
            assertEquals(AutoSyncPolicy.Next.Now(true), policy.on(AutoSyncPolicy.Trigger.RESUME, false, true))
        }
    }

    @Test fun theWorseResultCounts() {
        assertEquals(Result.OK, AutoResults.of(null as StateReport?, true))
        assertEquals(Result.BUSY, AutoResults.worse(Result.OK, Result.BUSY))
        assertEquals(Result.FAILED, AutoResults.worse(Result.FAILED, Result.PARTIAL))
        assertEquals(Result.UNREACHABLE, AutoResults.worse(Result.FAILED, Result.UNREACHABLE))
        for (a in Result.values()) for (b in Result.values()) assertEquals(AutoResults.worse(a, b), AutoResults.worse(b, a))
    }

    // --- NOW ---------------------------------------------------------------------------------------------

    @Test fun nowNeverSaysUpToDateWhenItIsNot() {
        val waiting = Owed(waiting = listOf(WaitItem.Held(zelda)))
        for (icon in CloudIndicator.values()) for (cause in ReachCause.values().toList() + null) for (playing in listOf(true, false))
            for (o in listOf(Owed(), Owed(byItself = 1), Owed(byItself = 1, expected = true), waiting, Owed(notSent = true))) {
                val line = CloudNow.line(null, icon, o, cause, playing)
                assertTrue("$line", line.length <= SyncText.MAX)
                if (line == SyncText.UP_TO_DATE) assertEquals(CloudIndicator.DONE, icon)
            }
        assertEquals("Everything is up to date", CloudNow.line(null, CloudIndicator.DONE, Owed(), null, false))
        assertEquals("Sending Zelda (save)", CloudNow.line("Sending Zelda (save)", CloudIndicator.SYNCING, Owed(), null, false))
        assertEquals("Not sent yet: press Sync Now", CloudNow.line(null, CloudIndicator.NOT_SENT, Owed(notSent = true), null, false))
        assertEquals("The last sync did not finish", CloudNow.line(null, CloudIndicator.NOT_SENT, Owed(), null, false))
        assertEquals("Waiting for a connection", CloudNow.line(null, CloudIndicator.UNREACHABLE, Owed(), ReachCause.NO_NETWORK, false))
        assertEquals("Waiting until you eject", CloudNow.line(null, CloudIndicator.SYNCING, Owed(byItself = 1), null, true))
        assertEquals("1 waiting for you", CloudNow.line(null, CloudIndicator.ATTENTION, waiting, null, false))
    }

    // --- what each request moves ---------------------------------------------------------------------------

    @Test fun onlySavesAndStatesAreNamed() {
        assertEquals("Zelda" to SyncItem.SAVE, TrackedDav.named(CloudLayout.file(zelda.primaryKey)))
        assertEquals("Zelda" to SyncItem.STATE, TrackedDav.named(StateLayout.file("mGBA", "Zelda")))
        assertEquals("Zelda" to SyncItem.STATE, TrackedDav.named(ManualLayout.path("mGBA", "Zelda", "ab".repeat(32))))
        for (path in listOf(
            StateLayout.meta("mGBA", "Zelda"), StateLayout.next("mGBA", "Zelda"), StateLayout.kept("mGBA", "Zelda", "ab".repeat(32)),
            StateLayout.picture("mGBA", "Zelda", "ab".repeat(32)), ManualLayout.metaPath("mGBA", "Zelda", "ab".repeat(32)),
            ManualLayout.thumbPath("mGBA", "Zelda", "ab".repeat(32)), CloudLayout.version(zelda.primaryKey, 1L, "Odin"),
            CloudLayout.deviceFile("Odin"), CloudLayout.coreDir("mGBA"), "other/mGBA/Zelda.srm", "",
        )) assertNull(path, TrackedDav.named(path))
    }

    @Test fun aTransferIsOnTheBoardWhileItRunsAndGoneAfterIt() {
        val board = SyncBoard()
        val seen = ArrayList<SyncWork?>()
        val path = CloudLayout.file(zelda.primaryKey)
        val fake = object : WebDavApi by StateFakeDav() {
            override fun get(path: String, maxBytes: Int): DavResult<DavFile> { seen.add(board.current()); throw IllegalStateException("cut") }
            override fun put(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> {
                seen.add(board.current())
                return DavFailure.Network("down")
            }
            override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
        }
        val dav = TrackedDav(fake, board).withTimeouts(DavTimeouts.LAUNCH_CHECK)
        val run = board.begin(SyncWork.Listing)
        dav.put(path, ByteArray(1), PutCondition.CreateOnly)
        try { dav.get(path) } catch (e: IllegalStateException) { }
        dav.put(StateLayout.next("mGBA", "Zelda"), ByteArray(1), PutCondition.Unconditional)
        assertEquals(listOf(SyncWork.Upload("Zelda", SyncItem.SAVE), SyncWork.Download("Zelda", SyncItem.SAVE), SyncWork.Listing), seen)
        run.end()
        assertNull(board.current())
    }

    @Test fun m9StatesThatGotNoTimeAreTriedAgainAndNotStuck() {
        val policy = AutoSyncPolicy { 0L }
        val r = AutoResults.worse(Result.OK, AutoResults.stopped(CancelToken.Reason.TIMED_OUT))
        assertEquals(Result.PARTIAL, r)
        policy.on(AutoSyncPolicy.Trigger.START, false, true)
        assertTrue(policy.ended(r, full = true, progressed = false) is AutoSyncPolicy.Next.In)
        assertEquals(AutoSyncPolicy.Next.Now(true), policy.ended(r, full = true, progressed = true))
        assertEquals(AutoSyncPolicy.Next.None, policy.ended(AutoResults.stopped(CancelToken.Reason.CANCELLED), full = true))
    }

    @Test fun m7TheNowLineStillNamesAServerThatIsAway() {
        val waiting = Owed(waiting = listOf(WaitItem.Uncopied(zelda)))
        fun line(trouble: CloudIndicator?, cause: ReachCause?) = CloudNow.line(null, CloudIndicator.ATTENTION, waiting, cause, false, trouble)
        assertEquals("1 waiting for you", line(null, null))
        assertEquals("The server isn't answering", line(CloudIndicator.UNREACHABLE, ReachCause.SERVER_SILENT))
        assertEquals("The last sync had errors: see Help", line(CloudIndicator.ERROR, null))
    }

    /** Review H5: an unsent save is never dropped from the count because its game left the library. */
    @Test fun h5WhatIsUnsentOfAGameThatIsGoneWaitsForThePlayer() {
        val lib = library.keys
        assertEquals(setOf(gone), CloudOwed.gone(setOf(gone, z), lib, emptySet()) { false })
        assertTrue(CloudOwed.gone(setOf(gone), null, emptySet()) { false }.isEmpty()) // the library is still being read
        assertTrue(CloudOwed.gone(setOf(gone), lib, setOf(gone)) { false }.isEmpty())
        assertTrue(CloudOwed.gone(setOf(gone), lib, emptySet()) { true }.isEmpty())
        for (automatic in listOf(true, false)) for (settled in listOf(true, false)) {
            val o = CloudOwed.of(OwedFacts(automatic, library, settled = settled, goneSaves = setOf(gone), goneStates = setOf(gone, StateId("mGBA", "Dr. Mario"))))
            assertEquals(listOf(WaitItem.Gone(gone, state = false), WaitItem.Gone(StateId("mGBA", "Dr. Mario"), state = true)), o.waiting)
            assertEquals("Dr. Mario", o.waiting[1].game.title)
            assertFalse(o.nothing)
        }
    }

    @Test fun h5LeaveItLastsUntilTheGameIsPlayedAgain() {
        val file = java.io.File.createTempFile("marks", ".tsv").also { it.delete() }
        try {
            val marks = CloudMarks(file)
            marks.markUnsent("gpSP", "Zelda")
            assertEquals(setOf(StateId("gpSP", "Zelda")), marks.unsentIds())
            marks.leaveGone("gpSP", "Zelda")
            val again = CloudMarks(file)
            assertTrue(again.unsentIds().isEmpty())
            assertEquals(setOf(StateId("gpSP", "Zelda")), again.leftIds())
            again.markUnsent("gpSP", "Zelda")
            assertTrue(CloudMarks(file).leftIds().isEmpty())
            assertEquals(1, CloudMarks(file).unsentIds().size)
        } finally {
            file.delete()
        }
    }
}
