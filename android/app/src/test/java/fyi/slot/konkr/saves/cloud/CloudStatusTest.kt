package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.sync.SyncActivity
import fyi.slot.konkr.sync.SyncWork

import org.junit.Assert.assertEquals
import org.junit.Test

class CloudStatusTest {
    private var now = 1_000L
    private val m = CloudStatusMachine { now }
    private val on = true

    private fun done(errors: Int = 0) = SyncOutcome.Done(SyncReport().also { r -> repeat(errors) { r.errors.add("e$it") } })
    private fun fail() = SyncOutcome.Unreachable(DavFailure.Unauthorized("refused")) // answered, refused: ERROR
    private fun down() = SyncOutcome.Unreachable(DavFailure.Network("down")) // no answer: UNREACHABLE
    private fun ind(enabled: Boolean = on) = m.indicator(enabled)

    @Test fun nothingShownBeforeTheFirstSync() {
        assertEquals(CloudIndicator.HIDDEN, ind())
    }

    @Test fun syncingThenDone() {
        m.begin()
        assertEquals(CloudIndicator.SYNCING, ind())
        now += 5_000
        assertEquals(CloudIndicator.SYNCING, ind())
        m.finish(done(), 0)
        assertEquals(CloudIndicator.DONE, ind()) // it ran 5 s: no extra hold (measured from the start)
        assertEquals(CloudIndicator.DONE, ind())
        now += 3_600_000
        assertEquals(CloudIndicator.DONE, ind()) // persists until the next sync
    }

    @Test fun aFastSyncStillShowsSyncingForAMoment() {
        m.begin()
        now += 20
        m.finish(done(), 0)
        now += 1_000
        assertEquals(CloudIndicator.SYNCING, ind())
        now += 300
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun unreachableShowsErrorUntilALaterSuccess() {
        m.begin(); now += 50
        m.finish(fail(), 0)
        now += CloudStatusMachine.MIN_SYNCING_MS
        assertEquals(CloudIndicator.ERROR, ind())
        now += 100_000
        assertEquals(CloudIndicator.ERROR, ind())
        m.begin()
        assertEquals(CloudIndicator.SYNCING, ind())
        m.finish(fail(), 0)
        now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
        m.begin(); m.finish(done(), 0); now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun reportWithErrorsIsAnError() {
        m.begin(); m.finish(done(errors = 2), 0); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun conflictsWaitingAreAttentionUntilResolved() {
        m.begin(); m.finish(done(), 2); now += 2_000
        assertEquals(CloudIndicator.ATTENTION, ind())
        m.setPending(1)
        assertEquals(CloudIndicator.ATTENTION, ind())
        m.setPending(0)
        assertEquals(CloudIndicator.DONE, ind())
    }

    /** Review M7: what needs the player is never hidden by what slot retries by itself. */
    @Test fun anErrorNeverHidesWhatWaitsForThePlayer() {
        m.begin(); m.finish(fail(), 3); now += 2_000
        assertEquals(CloudIndicator.ATTENTION, ind())
        assertEquals(CloudIndicator.ERROR, m.trouble())
        m.setPending(0)
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun outcomesWithoutAResultChangeNothing() {
        m.begin(); m.finish(done(), 0); now += 2_000
        for (o in listOf(SyncOutcome.GameRunning, SyncOutcome.AlreadyRunning, SyncOutcome.NotStarted)) {
            m.begin()
            m.finish(o, 0)
            assertEquals(CloudIndicator.DONE, ind())
        }
        m.begin(); m.finish(fail(), 0); now += 2_000
        m.begin(); m.finish(SyncOutcome.NotStarted, 0)
        assertEquals(CloudIndicator.ERROR, ind()) // an aborted sync does not clear the error
    }

    @Test fun offOrNotConfiguredHidesEverythingButKeepsTheResult() {
        m.begin(); m.finish(fail(), 0); now += 2_000
        assertEquals(CloudIndicator.HIDDEN, ind(enabled = false))
        m.begin()
        assertEquals(CloudIndicator.HIDDEN, ind(enabled = false))
        m.finish(fail(), 0); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind(enabled = true))
    }

    @Test fun trackedBracketsASyncAndTurnsAThrowIntoAnError() {
        var seen: CloudIndicator? = null
        val o = m.tracked({ 0 }) { seen = ind(); done() }
        assertEquals(CloudIndicator.SYNCING, seen)
        assertEquals(done().javaClass, o.javaClass)
        now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
        try {
            m.tracked({ 0 }) { throw IllegalStateException("boom") }
        } catch (e: IllegalStateException) {
        }
        now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun launchChecksSetTheResultWithoutBeingASync() {
        m.checkFailed(NotCheckedWhy.UNREACHABLE)
        assertEquals(CloudIndicator.UNREACHABLE, ind())
        m.reached()
        assertEquals(CloudIndicator.DONE, ind())
        // One game's check says nothing about what a run failed at.
        m.begin(); m.finish(fail(), 0); now += 2_000
        m.reached()
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun overlappingSyncsStaySyncingUntilTheLastEnds() {
        m.begin(); m.begin()
        m.finish(done(), 0)
        now += 5_000
        assertEquals(CloudIndicator.SYNCING, ind())
        m.finish(done(), 0)
        now += 5_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun resetForgetsTheOldServer() {
        m.begin(); m.finish(fail(), 2); now += 2_000
        m.reset()
        assertEquals(CloudIndicator.HIDDEN, ind())
    }

    @Test fun aRunOfTheOldServerTakesNothingFromTheNewOnesRun() {
        m.begin() // the old account's
        m.reset()
        m.begin()
        m.abort() // the old one stops
        now += 5_000
        assertEquals(CloudIndicator.SYNCING, ind())
        m.finish(done(), 0); now += 5_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun aLaunchCheckShowsWorkToo() {
        val before = CloudStatusHub.enabled
        val token = SyncActivity.begin(SyncWork.Listing)
        try {
            CloudStatusHub.enabled = { true }
            assertEquals(CloudIndicator.SYNCING, CloudStatusHub.indicator())
            CloudStatusHub.enabled = { false }
            assertEquals(CloudIndicator.HIDDEN, CloudStatusHub.indicator())
        } finally {
            token.end()
            CloudStatusHub.enabled = before
        }
    }

    private fun states(errors: Int = 0, notRun: String? = null) = StateReport().also { r ->
        repeat(errors) { r.errors.add("s$it") }
        r.notRun = notRun
    }

    @Test fun aStuckAccountResetIsAnErrorAndNotAHiddenIcon() {
        m.setBlocked(true)
        m.reset()
        m.setOwed(Owed())
        assertEquals(CloudIndicator.ERROR, ind())
        assertEquals(CloudIndicator.ERROR, m.trouble())
        assertEquals(CloudIndicator.HIDDEN, ind(enabled = false))
        m.setBlocked(false)
        assertEquals(CloudIndicator.HIDDEN, ind())
    }

    @Test fun aFailedDownloadOfADownloadedGamesSaveReachesTheIconUntilItWorks() {
        m.wantedLooked(failed = true)
        m.finish(done(), 0) // the whole run that follows says nothing about it
        now += 10_000
        assertEquals(CloudIndicator.ERROR, ind())
        m.wantedLooked(failed = false)
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun oneUploadOrLaunchCheckAfterAFailedRunIsNotDone() {
        for (oneOff in listOf<() -> Unit>({ m.reached() }, { m.begin(); m.finish(done(), 0, whole = false) })) {
            m.begin(); m.finish(down(), 0)
            oneOff()
            now += 10_000
            assertEquals(CloudIndicator.NOT_SENT, ind())
            m.begin(); m.finish(done(), 0) // only a whole run says that all is well
            now += 10_000
            assertEquals(CloudIndicator.DONE, ind())
        }
        // Nothing failed but the one request: its success is enough.
        m.checkFailed(DavFailure.Network("down"))
        m.reached()
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun anErrorThrownInATrackedRunDoesNotLeaveSyncingOn() {
        for (run in listOf<() -> Unit>(
            { m.tracked({ null }) { throw OutOfMemoryError("x") } },
            { m.trackedStates { throw OutOfMemoryError("x") } },
        )) {
            try { run(); throw AssertionError("not thrown") } catch (e: OutOfMemoryError) {}
            now += 10_000
            assertEquals(CloudIndicator.ERROR, ind())
        }
    }

    private fun part(r: StateReport, whole: Boolean = true): StateReport = m.trackedStates(whole) { r }

    @Test fun stateErrorsStayUntilTheStatesWork() {
        m.begin(); m.finish(done(), 0); now += 2_000
        part(states(errors = 1)); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
        m.begin(); m.finish(done(), 0); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind()) // the saves worked again, the states have not had their turn
        part(states(), whole = false); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind()) // one game's eject says nothing about the others
        part(states()); now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
        part(states(errors = 1)); now += 2_000
        m.statesOff()
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun aStatePartThatWasStoppedOrInTheWayNeverEndsInDone() {
        val unfinished = listOf(
            StateReport().also { it.stopped = CancelToken.Reason.TIMED_OUT },
            StateReport().also { it.notRun = "a game started"; it.gameStarted = true },
            StateReport().also { it.notRun = "a state sync is already running"; it.busy = true },
        )
        for (r in unfinished) {
            m.begin(); m.finish(done(), 0)
            part(r); now += 2_000
            assertEquals(CloudIndicator.NOT_SENT, ind())
        }
        m.begin(); m.finish(done(), 0)
        part(states()); now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun aSaveRunThatWasStoppedNeverEndsInDone() {
        for (report in listOf(SyncReport().also { it.stopped = CancelToken.Reason.CANCELLED }, SyncReport().also { it.gameStarted = true })) {
            m.begin(); m.finish(done(), 0); now += 2_000
            assertEquals(CloudIndicator.DONE, ind())
            m.begin(); m.finish(SyncOutcome.Done(report), 0); now += 2_000
            assertEquals(CloudIndicator.NOT_SENT, ind())
        }
    }

    @Test fun anUploadAfterAnEjectClearsUnreachableButNotAnError() {
        m.begin(); m.finish(down(), 0); now += 2_000
        m.begin(); m.finish(done(), null, whole = false); now += 2_000
        assertEquals(CloudIndicator.NOT_SENT, ind()) // the server is there; the run that failed is still to come
        m.begin(); m.finish(fail(), 0); now += 2_000
        m.begin(); m.finish(done(), null, whole = false); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun aFailureInsideARunIsNamedByItsType() {
        fun report(f: DavFailure) = SyncOutcome.Done(SyncReport().also { it.errors.add("x"); it.failure = f })
        m.begin(); m.finish(report(DavFailure.Network("gone")), 0); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind())
        m.begin(); m.finish(report(DavFailure.ServerError(503)), 0); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
    }

    private fun owed(own: Int = 0, waiting: Int = 0, notSent: Boolean = false) = m.setOwed(Owed(own,
        List(waiting) { WaitItem.Held(fyi.slot.konkr.saves.testutil.testGame("G$it.gba", "mGBA")) }, notSent))

    /** T6's table, top to bottom: each row wins over all the ones after it. */
    @Test fun theIconTable() {
        assertEquals(CloudIndicator.HIDDEN, ind())
        m.setStarting(true)
        assertEquals(CloudIndicator.SYNCING, ind()) // Automatic, before the first run has ended
        m.setOnline(false)
        assertEquals(CloudIndicator.UNREACHABLE, ind()) // at once, and no run comes
        m.setOnline(true)
        m.begin(); m.finish(done(), 0); now += 2_000
        m.setStarting(false)
        assertEquals(CloudIndicator.DONE, ind())
        owed(notSent = true)
        assertEquals(CloudIndicator.NOT_SENT, ind())
        owed(own = 1, notSent = true)
        assertEquals(CloudIndicator.SYNCING, ind())
        m.checkFailed(DavFailure.Unauthorized())
        assertEquals(CloudIndicator.ERROR, ind())
        m.setOnline(false)
        assertEquals(CloudIndicator.UNREACHABLE, ind())
        owed(own = 1, waiting = 1)
        assertEquals(CloudIndicator.ATTENTION, ind())
        m.begin()
        assertEquals(CloudIndicator.SYNCING, ind())
        assertEquals(CloudIndicator.HIDDEN, ind(enabled = false))
        m.abort()
        m.setOnline(true)
        m.reset(); owed()
        assertEquals(CloudIndicator.HIDDEN, ind())
    }

    @Test fun aWorkingStatePartNeverHidesASaveErrorOrConflicts() {
        m.begin(); m.finish(done(errors = 1), 0); now += 2_000
        part(states()); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
        m.begin(); m.finish(done(), 2); now += 2_000
        part(states()); now += 2_000
        assertEquals(CloudIndicator.ATTENTION, ind())
        assertEquals(null, m.trouble())
    }

    @Test fun statePartShowsSyncingAndCountsAsDoneWhenNothingRanBefore() {
        var seen: CloudIndicator? = null
        m.trackedStates { seen = ind(); states() }
        assertEquals(CloudIndicator.SYNCING, seen)
        now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun aStatePartThatDidNotRunChangesNothing() {
        part(states(notRun = "manual sync mode"))
        assertEquals(CloudIndicator.HIDDEN, ind())
        m.begin(); m.finish(fail(), 0); now += 2_000
        part(states(notRun = "save state sync is off"))
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun aThrowingStatePartIsAnError() {
        try {
            m.trackedStates { throw IllegalStateException("boom") }
        } catch (e: IllegalStateException) {
        }
        now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun aNetworkFailureIsUnreachableNotError() {
        m.begin(); m.finish(down(), 0); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind())
        now += 3_600_000
        assertEquals(CloudIndicator.UNREACHABLE, ind()) // persists
    }

    /** Review M8: an expired certificate is not a server that is away. */
    @Test fun aBadCertificateIsAnError() {
        m.begin(); m.finish(SyncOutcome.Unreachable(DavFailure.Tls("bad cert")), 0); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
        m.checkFailed(DavFailure.Network("x"))
        m.checkFailed(DavFailure.Tls("bad cert"))
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun aServerThatAnsweredStaysError() {
        for (f in listOf(DavFailure.Unauthorized(), DavFailure.Forbidden(), DavFailure.ServerError(503), DavFailure.Protocol(0, "x"), DavFailure.Refused("http"))) {
            m.begin(); m.finish(SyncOutcome.Unreachable(f), 0); now += 2_000
            assertEquals(f.toString(), CloudIndicator.ERROR, ind())
        }
    }

    @Test fun unreachableIsShownAsSyncingWhileASyncRunsThenClearsOnSuccess() {
        m.begin(); m.finish(down(), 0); now += 2_000
        m.begin()
        assertEquals(CloudIndicator.SYNCING, ind())
        m.finish(down(), 0); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind()) // a failing retry keeps it
        m.begin(); m.finish(done(), 0); now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun anAbortedSyncDoesNotClearUnreachable() {
        m.begin(); m.finish(down(), 0); now += 2_000
        m.begin(); m.abort()
        assertEquals(CloudIndicator.UNREACHABLE, ind())
    }

    @Test fun anAwayServerNeverHidesWhatWaitsForThePlayer() {
        m.begin(); m.finish(down(), 3); now += 2_000
        assertEquals(CloudIndicator.ATTENTION, ind())
        assertEquals(CloudIndicator.UNREACHABLE, m.trouble())
        m.setOnline(false)
        assertEquals(CloudIndicator.ATTENTION, ind())
        m.setOnline(true)
        m.begin(); m.finish(done(), 2); now += 2_000
        assertEquals(CloudIndicator.ATTENTION, ind())
    }

    @Test fun unreachableAndErrorReplaceEachOther() {
        m.begin(); m.finish(down(), 0); now += 2_000
        m.begin(); m.finish(fail(), 0); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
        m.begin(); m.finish(down(), 0); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind())
    }

    @Test fun unreachableIsHiddenWhenSyncIsOffAndKept() {
        m.begin(); m.finish(down(), 0); now += 2_000
        assertEquals(CloudIndicator.HIDDEN, ind(enabled = false))
        assertEquals(CloudIndicator.UNREACHABLE, ind(enabled = true))
    }

    @Test fun launchCheckWhyDecidesTheIcon() {
        m.checkFailed(NotCheckedWhy.UNREACHABLE)
        assertEquals(CloudIndicator.UNREACHABLE, ind())
        m.checkFailed(NotCheckedWhy.BUSY)
        assertEquals(CloudIndicator.UNREACHABLE, ind()) // another run held the lock: nothing new about the server
        m.checkFailed(NotCheckedWhy.UNREACHABLE)
        m.checkFailed(NotCheckedWhy.ERROR)
        assertEquals(CloudIndicator.ERROR, ind())
        m.checkFailed(DavFailure.Network("x"))
        assertEquals(CloudIndicator.UNREACHABLE, ind())
        m.checkFailed(DavFailure.Forbidden())
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun aStatePartAfterAnUnreachableSaveSyncKeepsUnreachable() {
        m.begin(); m.finish(down(), 0); now += 2_000
        part(states(errors = 1)); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind()) // the server is away: that comes first
        part(states()); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind()) // a working part never clears it
        part(states(notRun = "manual sync mode"))
        assertEquals(CloudIndicator.UNREACHABLE, ind())
        m.begin(); m.finish(done(), 0); now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun aStatePartErrorAfterAGoodOrErrorSaveSyncIsStillError() {
        m.begin(); m.finish(done(), 0); now += 2_000
        part(states(errors = 1)); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
        m.begin(); m.finish(down(), 0); now += 2_000
        m.begin(); m.finish(fail(), 0); now += 2_000
        part(states(errors = 1)); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun unreachableShowsSyncingFirstWhileAFollowUpPartRuns() {
        m.begin(); m.finish(down(), 0); now += 2_000
        var seen: CloudIndicator? = null
        m.trackedStates { seen = ind(); StateReport().also { it.fail("x", DavFailure.Network("down")) } }
        assertEquals(CloudIndicator.SYNCING, seen)
        now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind())
    }

    // --- turnkey review ------------------------------------------------------------------------------------

    @Test fun h4StatesCutOffInTheirLastRequestAreNotDone() {
        m.begin(); m.finish(done(), 0)
        part(StateReport().also { it.problems = 1 }); now += 2_000
        assertEquals(CloudIndicator.NOT_SENT, ind())
    }

    @Test fun h4ACancelledFirstRequestDoesNotSayTheServerIsAway() {
        m.begin(); m.finish(done(), 0); now += 2_000
        val control = RunControl()
        control.run(0) { m.tracked({ 0 }) { control.cancelAll(); down() } }
        now += 2_000
        assertEquals(CloudIndicator.NOT_SENT, ind())
    }

    @Test fun m9StatesWithNoTimeLeftAreNotDone() {
        m.begin(); m.finish(done(), 0); m.statesSkipped(); now += 2_000
        assertEquals(CloudIndicator.NOT_SENT, ind())
        m.begin(); m.finish(done(), 0); part(states()); now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    // --- why (the debug report) ----------------------------------------------------------------------------

    @Test fun whyNamesTheRuleBehindEveryIcon() {
        fun check(icon: CloudIndicator, words: String, enabled: Boolean = on) {
            assertEquals(icon, ind(enabled))
            assertEquals(words, m.why(enabled))
            assertEquals(icon to words, m.explain(enabled))
        }
        check(CloudIndicator.HIDDEN, "Cloud Saves is Off, or no server and login are set", enabled = false)
        check(CloudIndicator.HIDDEN, "nothing has run yet")
        m.setStarting(true)
        check(CloudIndicator.SYNCING, "the first run since the start has not ended")
        m.setStarting(false)
        m.begin()
        check(CloudIndicator.SYNCING, "a sync is running")
        m.finish(done(), 0)
        check(CloudIndicator.SYNCING, "a sync ended a moment ago")
        now += 2_000
        check(CloudIndicator.DONE, "nothing is owed and the last run went through")
        m.setOwed(Owed(byItself = 2, unsent = 2))
        check(CloudIndicator.SYNCING, "slot. still has something to sync by itself")
        m.setOwed(Owed(notSent = true))
        check(CloudIndicator.NOT_SENT, "something changed here and waits for Sync Now")
        m.setOwed(Owed())
        m.statesSkipped()
        check(CloudIndicator.NOT_SENT, "the last run stopped before it was through")
        m.wantedLooked(failed = true)
        check(CloudIndicator.ERROR, "saves of downloaded games could not be fetched")
        m.wantedLooked(failed = false)
        part(states(errors = 1)); now += 2_000
        check(CloudIndicator.ERROR, "the last sync of the save states failed")
        m.checkFailed(DavFailure.Forbidden())
        check(CloudIndicator.ERROR, "the last sync of the saves failed")
        m.checkFailed(DavFailure.Network("down"))
        check(CloudIndicator.UNREACHABLE, "the last try got no answer from the server")
        m.setOnline(false)
        check(CloudIndicator.UNREACHABLE, "this device has no network")
        m.setPending(1)
        check(CloudIndicator.ATTENTION, "something waits for the player")
        m.setBlocked(true)
        check(CloudIndicator.ERROR, "the old account's records could not be cleared")
    }

    @Test fun whyAfterAFailedWholeRunThatOnlyOneGameMadeGood() {
        m.begin(); m.finish(down(), 0); now += 2_000
        m.reached()
        assertEquals(CloudIndicator.NOT_SENT, ind())
        assertEquals("a whole run failed and none has worked since", m.why(on))
    }
}
