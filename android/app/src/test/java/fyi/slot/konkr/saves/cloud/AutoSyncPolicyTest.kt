package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.cloud.AutoSyncPolicy.Next
import fyi.slot.konkr.saves.cloud.AutoSyncPolicy.Result
import fyi.slot.konkr.saves.cloud.AutoSyncPolicy.Trigger
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoSyncPolicyTest {
    private var now = 1_000_000L
    private val p = AutoSyncPolicy { now }

    private fun on(t: Trigger, playing: Boolean = false, net: Boolean = true) = p.on(t, playing, net)

    private fun goodStart() {
        assertEquals(Next.Now(true), on(Trigger.START))
        assertEquals(Next.None, p.ended(Result.OK, true))
    }

    @Test
    fun startIsFull() = assertEquals(Next.Now(true), on(Trigger.START))

    @Test
    fun fullUntilTheFirstGoodRun() {
        on(Trigger.START)
        p.ended(Result.FAILED, true)
        assertEquals(Next.Now(true), on(Trigger.TIMER))
        p.ended(Result.OK, true)
        assertEquals(Next.Now(false), on(Trigger.NETWORK))
    }

    @Test
    fun returnWithinTheGapIsNone() {
        goodStart()
        now += 30_000
        assertEquals(Next.None, on(Trigger.RESUME))
        now += 1
        assertEquals(Next.Now(false), on(Trigger.RESUME))
    }

    @Test
    fun fullAgainAfterSixHours() {
        goodStart()
        now += 6L * 3600 * 1000 + 1
        assertEquals(Next.Now(true), on(Trigger.RESUME))
    }

    @Test
    fun backOffSequence() {
        on(Trigger.START)
        for (ms in listOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 300_000L)) {
            assertEquals(Next.In(ms), p.ended(Result.UNREACHABLE, true))
            assertEquals(Next.Now(true), on(Trigger.TIMER))
        }
    }

    @Test
    fun networkReturnRestartsTheSequence() {
        on(Trigger.START)
        p.ended(Result.FAILED, true)
        p.ended(Result.FAILED, true)
        assertEquals(Next.Now(true), on(Trigger.NETWORK))
        assertEquals(Next.In(5_000), p.ended(Result.FAILED, true))
    }

    @Test
    fun noTimerWithoutANetwork() {
        assertEquals(Next.None, on(Trigger.START, net = false))
        assertEquals(Next.None, p.ended(Result.UNREACHABLE_NO_NET, true))
        assertEquals(Next.None, on(Trigger.TIMER))
        assertEquals(Next.Now(true), on(Trigger.NETWORK))
    }

    @Test
    fun timerThatFindsNoNetworkStops() {
        on(Trigger.START)
        p.ended(Result.FAILED, true)
        assertEquals(Next.None, on(Trigger.TIMER, net = false))
    }

    @Test
    fun triggerWhilePlayingWaitsForGameEnd() {
        goodStart()
        assertEquals(Next.None, on(Trigger.NETWORK, playing = true))
        assertEquals(Next.None, on(Trigger.GAME_ENDED, playing = true))
        assertEquals(Next.Now(false), on(Trigger.GAME_ENDED))
        assertEquals(Next.None, on(Trigger.GAME_ENDED))
    }

    @Test
    fun gameEndWithNothingRememberedIsNone() {
        goodStart()
        assertEquals(Next.None, on(Trigger.GAME_ENDED))
    }

    @Test
    fun runStoppedByALaunchIsRememberedThroughTheBusyTimer() {
        on(Trigger.START)
        assertEquals(Next.In(5_000), p.ended(Result.BUSY, true))
        assertEquals(Next.None, on(Trigger.TIMER, playing = true))
        assertEquals(Next.Now(true), on(Trigger.GAME_ENDED))
    }

    @Test
    fun busyDoesNotAdvanceTheBackOff() {
        on(Trigger.START)
        assertEquals(Next.In(5_000), p.ended(Result.BUSY, true))
        assertEquals(Next.In(5_000), p.ended(Result.BUSY, true))
        assertEquals(Next.In(5_000), p.ended(Result.FAILED, true))
        assertEquals(Next.In(15_000), p.ended(Result.FAILED, true))
    }

    @Test
    fun backgroundDropsTheTimer() {
        on(Trigger.START)
        p.ended(Result.UNREACHABLE, true)
        p.background()
        assertEquals(Next.None, on(Trigger.TIMER))
        assertEquals(Next.Now(true), on(Trigger.RESUME))
    }

    @Test
    fun noTimerAskedInTheBackground() {
        on(Trigger.START)
        p.background()
        assertEquals(Next.None, p.ended(Result.UNREACHABLE, true))
        assertEquals(Next.None, p.ended(Result.BUSY, true))
    }

    @Test
    fun returnAfterAFailureRunsInsideTheGap() {
        goodStart()
        on(Trigger.NETWORK)
        p.ended(Result.FAILED, false)
        p.background()
        assertEquals(Next.Now(false), on(Trigger.RESUME))
    }

    @Test
    fun partialWithProgressRunsAgainAtOnce() {
        on(Trigger.START)
        assertEquals(Next.Now(true), p.ended(Result.PARTIAL, true))
        assertEquals(Next.Now(true), p.ended(Result.PARTIAL, true, progressed = true))
    }

    @Test
    fun partialWithoutProgressCountsAsFailed() {
        on(Trigger.START)
        assertEquals(Next.In(5_000), p.ended(Result.PARTIAL, true, progressed = false))
        assertEquals(Next.In(15_000), p.ended(Result.PARTIAL, true, progressed = false))
    }

    @Test
    fun libraryChangeIsFull() {
        goodStart()
        assertEquals(Next.In(5_000), on(Trigger.LIBRARY_CHANGED))
        assertEquals(Next.Now(true), on(Trigger.TIMER))
        assertEquals(Next.None, p.ended(Result.OK, true))
        assertEquals(Next.Now(false), on(Trigger.NETWORK))
    }

    @Test
    fun libraryChangeDuringALightRunIsNotLost() {
        goodStart()
        assertEquals(Next.Now(false), on(Trigger.NETWORK))
        on(Trigger.LIBRARY_CHANGED) // the caller may drop this one
        assertEquals(Next.Now(true), p.ended(Result.OK, false))
        assertEquals(Next.None, p.ended(Result.OK, true))
    }

    @Test
    fun libraryChangeWhilePlayingIsFullAtGameEnd() {
        goodStart()
        assertEquals(Next.None, on(Trigger.LIBRARY_CHANGED, playing = true))
        assertEquals(Next.Now(true), on(Trigger.GAME_ENDED))
    }

    @Test
    fun libraryChangeOutlivesAFailedRun() {
        goodStart()
        on(Trigger.LIBRARY_CHANGED)
        p.ended(Result.FAILED, true)
        assertEquals(Next.Now(true), on(Trigger.TIMER))
    }

    @Test
    fun changesInARowAreOneFullRun() {
        goodStart()
        repeat(3) {
            assertEquals(Next.In(5_000), on(Trigger.LIBRARY_CHANGED))
            now += 700
        }
        now += 4_300
        assertEquals(Next.Now(true), on(Trigger.TIMER))
        assertEquals(Next.None, p.ended(Result.OK, true))
        assertEquals(Next.None, on(Trigger.TIMER))
        // The next one starts a wait of its own.
        now += 60_000
        assertEquals(Next.In(5_000), on(Trigger.LIBRARY_CHANGED))
    }

    @Test
    fun changesThatGoOnWaitTwentySecondsAtMost() {
        goodStart()
        val start = now
        var ran: Long? = null
        var timer = Long.MAX_VALUE
        for (second in 0..25) {
            now = start + second * 1_000L
            val next = if (now >= timer) on(Trigger.TIMER) else on(Trigger.LIBRARY_CHANGED)
            if (next is Next.In) timer = now + next.ms
            if (next is Next.Now && ran == null) {
                assertEquals(Next.Now(true), next)
                ran = now - start
                break
            }
        }
        assertEquals(20_000L, ran)
        // A change every three seconds: the wait is cut short, not started anew.
        p.ended(Result.OK, true)
        for (i in 0..5) {
            assertEquals(Next.In(5_000), on(Trigger.LIBRARY_CHANGED))
            now += 3_000
        }
        assertEquals(Next.In(2_000), on(Trigger.LIBRARY_CHANGED))
    }

    @Test
    fun aLibraryChangeInTheBackgroundRunsAtTheReturn() {
        goodStart()
        p.background()
        assertEquals(Next.None, on(Trigger.LIBRARY_CHANGED))
        now += 25_000
        assertEquals(Next.None, on(Trigger.LIBRARY_CHANGED)) // also after the longest wait
        assertEquals(Next.None, on(Trigger.TIMER))
        assertEquals(Next.Now(true), on(Trigger.RESUME)) // inside the gap: the change is owed
    }

    @Test
    fun aGameOrALostNetworkDuringTheWaitLosesNoChange() {
        goodStart()
        on(Trigger.LIBRARY_CHANGED)
        assertEquals(Next.None, on(Trigger.TIMER, playing = true))
        assertEquals(Next.Now(true), on(Trigger.GAME_ENDED))
        p.ended(Result.OK, true)
        on(Trigger.LIBRARY_CHANGED)
        assertEquals(Next.None, on(Trigger.TIMER, net = false))
        assertEquals(Next.Now(true), on(Trigger.NETWORK))
    }

    @Test
    fun aFailedExitPushIsRetriedWithTheBackOff() {
        goodStart()
        assertEquals(Next.In(5_000), p.exitPushEnded(Result.UNREACHABLE))
        assertEquals(Next.Now(false), on(Trigger.TIMER))
        assertEquals(Next.In(15_000), p.ended(Result.FAILED, false))
    }

    @Test
    fun aGoodExitPushIsNotAGoodRun() {
        goodStart()
        now += 30_001
        assertEquals(Next.None, p.exitPushEnded(Result.OK))
        assertEquals(Next.Now(false), on(Trigger.RESUME))
        p.ended(Result.FAILED, false)
        assertEquals(Next.None, p.exitPushEnded(Result.OK))
        assertEquals(Next.Now(false), on(Trigger.TIMER)) // the timer of the failed run stays
        assertEquals(Next.In(15_000), p.ended(Result.FAILED, false)) // and so does its back-off
    }

    @Test
    fun anExitPushBehindARunningSyncTriesAgainSoon() {
        goodStart()
        assertEquals(Next.In(5_000), p.exitPushEnded(Result.BUSY))
        assertEquals(Next.None, on(Trigger.TIMER, playing = true))
        assertEquals(Next.Now(false), on(Trigger.GAME_ENDED))
    }

    @Test
    fun aFailedExitPushLeavesATimerAlone() {
        on(Trigger.START)
        assertEquals(Next.In(5_000), p.ended(Result.UNREACHABLE, true))
        assertEquals(Next.None, p.exitPushEnded(Result.UNREACHABLE))
        assertEquals(Next.Now(true), on(Trigger.TIMER))
    }

    @Test
    fun aPushThatFailedAtSleepIsOwedAtTheReturnInsideTheGap() {
        for (r in listOf(Result.BUSY, Result.UNREACHABLE_NO_NET, Result.FAILED)) {
            goodStartAgain()
            p.background()
            assertEquals(Next.None, p.exitPushEnded(r))
            assertEquals(Next.Now(false), on(Trigger.RESUME))
            assertEquals(Next.None, p.ended(Result.OK, false))
            assertEquals(Next.None, on(Trigger.RESUME))
        }
    }

    private fun goodStartAgain() {
        on(Trigger.START)
        p.ended(Result.OK, true)
    }

    @Test
    fun aPushThatFailsWhileARunIsUnderWayIsNotForgottenByThatRun() {
        goodStart()
        now += 30_001
        assertEquals(Next.Now(false), on(Trigger.RESUME))
        assertEquals(Next.In(5_000), p.exitPushEnded(Result.BUSY)) // the run may have passed that game already
        assertEquals(Next.In(5_000), p.ended(Result.OK, false))
        assertEquals(Next.Now(false), on(Trigger.TIMER))
        assertEquals(Next.None, p.ended(Result.OK, false))
        assertEquals(Next.None, on(Trigger.RESUME))
    }
}
