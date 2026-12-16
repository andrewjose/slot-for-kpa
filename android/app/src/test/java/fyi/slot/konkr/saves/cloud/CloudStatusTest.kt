package fyi.slot.konkr.saves.cloud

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

    @Test fun conflictsNeverHideAnError() {
        m.begin(); m.finish(fail(), 3); now += 2_000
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
        m.checkFailed()
        assertEquals(CloudIndicator.ERROR, ind())
        m.succeeded()
        assertEquals(CloudIndicator.DONE, ind())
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

    private fun states(errors: Int = 0, notRun: String? = null) = StateReport().also { r ->
        repeat(errors) { r.errors.add("s$it") }
        r.notRun = notRun
    }

    private fun part(r: StateReport): StateReport =
        m.trackedPart({ it.errors.isNotEmpty() }, { it.notRun != null }) { r }

    @Test fun stateErrorsTurnTheIconToErrorAndStayUntilASaveSyncWorks() {
        m.begin(); m.finish(done(), 0); now += 2_000
        part(states(errors = 1)); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
        part(states()); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind()) // a working state part never clears an error
        m.begin(); m.finish(done(), 0); now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun aWorkingStatePartNeverHidesASaveErrorOrConflicts() {
        m.begin(); m.finish(done(errors = 1), 0); now += 2_000
        part(states()); now += 2_000
        assertEquals(CloudIndicator.ERROR, ind())
        m.begin(); m.finish(done(), 2); now += 2_000
        part(states()); now += 2_000
        assertEquals(CloudIndicator.ATTENTION, ind())
    }

    @Test fun statePartShowsSyncingAndCountsAsDoneWhenNothingRanBefore() {
        var seen: CloudIndicator? = null
        m.trackedPart({ false }, { false }) { seen = ind() }
        assertEquals(CloudIndicator.SYNCING, seen)
        now += 2_000
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun aStatePartThatDidNotRunChangesNothing() {
        part(states(notRun = "manual sync mode"))
        assertEquals(CloudIndicator.HIDDEN, ind())
        m.begin(); m.finish(fail(), 0); now += 2_000
        part(states(notRun = "a game is running"))
        assertEquals(CloudIndicator.ERROR, ind())
    }

    @Test fun aThrowingStatePartIsAnError() {
        try {
            m.trackedPart<StateReport>({ false }, { false }) { throw IllegalStateException("boom") }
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

    @Test fun tlsAndTimeoutFailuresAreUnreachable() {
        m.begin(); m.finish(SyncOutcome.Unreachable(DavFailure.Tls("bad cert")), 0); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind())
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

    @Test fun pendingConflictsNeverHideUnreachable() {
        m.begin(); m.finish(down(), 3); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind())
        m.setPending(2)
        assertEquals(CloudIndicator.UNREACHABLE, ind())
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
        assertEquals(CloudIndicator.ERROR, ind())
        m.checkFailed(NotCheckedWhy.UNREACHABLE)
        m.checkFailed(NotCheckedWhy.ERROR)
        assertEquals(CloudIndicator.ERROR, ind())
        m.checkFailed(DavFailure.Network("x"))
        assertEquals(CloudIndicator.UNREACHABLE, ind())
        m.checkFailed(DavFailure.Forbidden())
        assertEquals(CloudIndicator.ERROR, ind())
        m.checkFailed()
        assertEquals(CloudIndicator.ERROR, ind())
        m.succeeded()
        assertEquals(CloudIndicator.DONE, ind())
    }

    @Test fun aStatePartAfterAnUnreachableSaveSyncKeepsUnreachable() {
        m.begin(); m.finish(down(), 0); now += 2_000
        part(states(errors = 1)); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind()) // same cause: not downgraded to ERROR
        part(states()); now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind()) // a working part never clears it
        part(states(notRun = "a game is running"))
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
        m.trackedPart({ true }, { false }) { seen = ind() }
        assertEquals(CloudIndicator.SYNCING, seen)
        now += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, ind())
    }
}
