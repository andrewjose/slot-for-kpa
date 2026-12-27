package fyi.slot.konkr.saves.cloud.android

import fyi.slot.konkr.net.TailscaleLimit
import fyi.slot.konkr.saves.cloud.AutoSyncPolicy.Result
import fyi.slot.konkr.saves.cloud.Owed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.RunnableScheduledFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** [CloudAuto] on a clock of its own: every task runs on the test's thread when its time comes. */
class CloudAutoTest {
    private var now = 0L

    private inner class Task(val at: Long, r: Runnable) : FutureTask<Any?>(r, null), RunnableScheduledFuture<Any?> {
        override fun getDelay(unit: TimeUnit) = unit.convert(at - now, TimeUnit.MILLISECONDS)
        override fun compareTo(other: Delayed) = getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))
        override fun isPeriodic() = false
    }

    private inner class Pacer : AbstractExecutorService(), ScheduledExecutorService {
        val tasks = ArrayList<Task>()
        /** As the real one: after [shutdown] nothing new is taken, and what was already set for later still runs. */
        var down = false
        override fun execute(r: Runnable) = if (down) throw RejectedExecutionException() else r.run()
        override fun schedule(r: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            if (down) throw RejectedExecutionException() else Task(now + unit.toMillis(delay), r).also { tasks.add(it) }
        override fun <V> schedule(c: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> = throw UnsupportedOperationException()
        override fun scheduleAtFixedRate(r: Runnable, a: Long, b: Long, unit: TimeUnit): ScheduledFuture<*> = throw UnsupportedOperationException()
        override fun scheduleWithFixedDelay(r: Runnable, a: Long, b: Long, unit: TimeUnit): ScheduledFuture<*> = throw UnsupportedOperationException()
        override fun shutdown() { down = true }
        override fun shutdownNow(): List<Runnable> = emptyList()
        override fun isShutdown() = down
        override fun isTerminated() = false
        override fun awaitTermination(t: Long, unit: TimeUnit) = true
    }

    private val pacer = Pacer()

    private fun pass(ms: Long) {
        val end = now + ms
        while (true) {
            val next = pacer.tasks.filter { !it.isCancelled && it.at <= end }.minByOrNull { it.at } ?: break
            pacer.tasks.remove(next)
            now = maxOf(now, next.at)
            next.run()
        }
        now = end
    }

    private inner class Fake : CloudAuto.Env {
        override var configured = true
        override var automatic = true
        var game = false
        var net = CloudAuto.NetworkSeen(true, "wifi")
        var owes = Owed()
        var toSend = false
        var sleeping = false
        var downloads = false
        val log = ArrayList<String>()
        var retry = false
        var settled = false
        /** Runs that wait for [finish]; each has begun when the test says so. */
        val runs = ArrayList<Pair<() -> Boolean, (Result, Boolean, Boolean) -> Unit>>()
        var snapshots = ArrayList<(Result) -> Unit>()

        override fun playing() = game
        override fun network() = net
        override fun run(begin: () -> Boolean, ended: (Result, full: Boolean, progressed: Boolean) -> Unit) { runs.add(begin to ended) }
        override fun wanted() = downloads
        override fun asleep() = sleeping
        override fun snapshot(ended: (Result) -> Unit) { snapshots.add(ended) }
        override fun unsent() = toSend
        override fun owed() = owes
        override fun refresh(retry: Boolean, settled: Boolean) { this.retry = retry; this.settled = settled }
        override fun starting(on: Boolean) { log.add("starting $on") }
        override fun hold() { log.add("hold") }
        override fun release() { log.add("release") }
        override fun leftOver(set: Boolean) { log.add("job $set") }

        /** The oldest queued run has its turn and ends with [r]; whether it was a full one. */
        fun finish(r: Result, progressed: Boolean = false): Boolean {
            val (begin, ended) = runs.removeAt(0)
            val full = begin()
            ended(r, full, progressed)
            return full
        }

        fun held() = log.filter { it == "hold" || it == "release" }
    }

    @Test fun cancelSyncStaysCancelledUntilSomethingNewHappens() {
        auto.onForeground()
        env.owes = Owed(1)
        env.finish(Result.CANCELLED)
        assertTrue(auto.cancelled)
        assertFalse(env.retry)
        // No later look, and Android's mere word about the same network is nothing new.
        pass(600_000); auto.onNetwork(); pass(600_000)
        assertEquals(0, env.runs.size)
        // A new eject still syncs.
        auto.ejectBegan()
        assertFalse(auto.cancelled)
        auto.ejectEnded(Result.OK)
        // A return to slot does too.
        auto.onBackground(); auto.onForeground()
        assertEquals(1, env.runs.size)
    }

    @Test fun cancelDropsALookThatWasAlreadySetAndARetry() {
        auto.onForeground()
        env.owes = Owed(1)
        env.finish(Result.OK) // a later look is set
        auto.cancel()
        pass(600_000)
        assertEquals(0, env.runs.size)
        auto.ejectBegan(); auto.ejectEnded(Result.CANCELLED) // the upload itself was cancelled
        pass(600_000)
        assertEquals(0, env.runs.size)
    }

    @Test fun aCancelInTheBackgroundIsNotTriedAgainAndSetsNoJob() {
        auto.onForeground()
        env.finish(Result.OK)
        env.toSend = true
        auto.onBackground()
        pass(CloudAuto.BACK_MS)
        env.finish(Result.CANCELLED)
        pass(600_000)
        assertEquals(0, env.runs.size)
        assertFalse(env.log.any { it.startsWith("job") })
        assertEquals(listOf("hold", "release"), env.held())
        assertTrue(auto.sendOwed(1))
    }

    @Test fun aRetiredOneDoesNothingAnyMore() {
        auto.onForeground()
        env.finish(Result.UNREACHABLE) // a retry is set
        auto.retire()
        pass(600_000)
        auto.onForeground(); auto.onNetwork(); auto.lookNow(); auto.onGameEnded()
        pass(600_000)
        assertEquals(0, env.runs.size)
        env.toSend = true
        auto.onBackground { true }
        pass(600_000)
        assertEquals(0, env.runs.size)
        assertTrue(env.held().isEmpty())
        assertTrue(auto.sendOwed(1))
    }

    @Test fun closedStartsNothingAnyMore() {
        auto.onForeground()
        env.finish(Result.OK)
        env.toSend = true
        auto.onBackground()
        auto.close() // onDestroy: the game loader is gone
        auto.onGameEnded(); auto.onNetwork(); auto.lookNow()
        pass(600_000)
        assertEquals(0, env.runs.size)
        assertEquals(listOf("hold", "release"), env.held())
        assertTrue(pacer.tasks.none { !it.isCancelled }) // nothing is left that would look at the game loader
    }

    @Test fun aRunThatIsUnderWayWhenSlotIsClosedStillEndsQuietly() {
        auto.onForeground()
        auto.onBackground()
        auto.close()
        env.finish(Result.OK) // its end finds the pacer shut down
        pass(600_000)
        assertEquals(0, env.runs.size)
    }

    @Test fun cancelThenLeavingSendsWhatIsUnsentWhicheverComesFirst() {
        for (endsFirst in listOf(true, false)) {
            val env = Fake()
            val auto = CloudAuto(env, pacer) { now }
            auto.onForeground()
            env.toSend = true
            if (endsFirst) env.finish(Result.CANCELLED) // CANCEL SYNC, and the run has ended
            auto.onBackground()
            if (!endsFirst) env.finish(Result.CANCELLED) // its end arrives after slot was left
            pass(CloudAuto.BACK_MS + 2_000)
            assertEquals("ends first: $endsFirst", 1, env.runs.size)
            assertFalse(auto.cancelled)
            env.finish(Result.OK)
            env.toSend = false
            pass(600_000)
            assertEquals(listOf("hold", "release"), env.held())
        }
    }

    @Test fun aCancelledEjectOrSyncNowThatEndsAfterSlotWasLeftDoesNotStopTheSend() {
        auto.onForeground()
        env.finish(Result.OK)
        env.toSend = true
        auto.ejectBegan()
        auto.onBackground()
        auto.ejectEnded(Result.CANCELLED)
        auto.cancel()
        pass(CloudAuto.BACK_MS + 2_000)
        assertEquals(1, env.runs.size)
    }

    private val env = Fake()
    private val auto = CloudAuto(env, pacer) { now }

    @Test fun theStartIsAFullRunAndAReturnALightOne() {
        auto.onForeground()
        assertEquals(1, env.runs.size)
        assertTrue(env.finish(Result.OK))
        assertTrue(env.settled)
        assertEquals(listOf("starting true", "starting false"), env.log)
        pass(10_000); auto.onBackground(); auto.onForeground()
        assertEquals(0, env.runs.size) // back within 30 s
        pass(31_000); auto.onForeground()
        assertFalse(env.finish(Result.OK))
    }

    @Test fun wishesMadeWhileARunWaitsForItsTurnAreOneRun() {
        auto.onForeground()
        auto.onLibraryReady(changed = true)
        auto.onLibraryReady(changed = true)
        assertEquals(1, env.runs.size)
        assertTrue(env.finish(Result.OK))
        // After it began, a wish gets a run of its own.
        pass(31_000); auto.onForeground()
        env.runs[0].first()
        auto.onLibraryReady(changed = true)
        pass(4_999); assertEquals(1, env.runs.size)
        pass(1); assertEquals(2, env.runs.size)
    }

    @Test fun gamesDeletedOneByOneAreOneRun() {
        auto.onForeground(); env.finish(Result.OK)
        repeat(3) { auto.onLibraryReady(changed = true); pass(1_000) }
        assertEquals(0, env.runs.size)
        pass(4_000); assertEquals(1, env.runs.size)
        assertTrue(env.finish(Result.OK)) // a full one
        pass(60_000); assertEquals(0, env.runs.size)
    }

    @Test fun aFailureIsRetriedAndTheIconKnowsIt() {
        auto.onForeground()
        env.finish(Result.UNREACHABLE)
        assertTrue(env.retry); assertFalse(env.settled)
        pass(4_999); assertEquals(0, env.runs.size)
        pass(1); assertEquals(1, env.runs.size)
        env.finish(Result.UNREACHABLE)
        pass(14_999); assertEquals(0, env.runs.size)
        // The network came back: at once.
        env.net = CloudAuto.NetworkSeen(true, "wifi vpn"); auto.onNetwork()
        assertEquals(1, env.runs.size)
        env.finish(Result.OK)
        assertFalse(env.retry); assertTrue(env.settled)
        pass(600_000); assertEquals(0, env.runs.size)
    }

    @Test fun androidSaysTheSameNetworkManyTimes() {
        auto.onForeground(); env.finish(Result.OK)
        for (i in 1..5) auto.onNetwork()
        assertEquals(0, env.runs.size)
        env.net = CloudAuto.NetworkSeen(false, ""); auto.onNetworkLost()
        assertEquals(0, env.runs.size)
        env.net = CloudAuto.NetworkSeen(true, "wifi"); auto.onNetwork()
        assertEquals(1, env.runs.size)
    }

    @Test fun theSignalStrengthDoesNotDefeatTheBackOff() {
        auto.onForeground(); env.finish(Result.UNREACHABLE)
        var runs = 0
        for (second in 1..600) {
            pass(1_000); auto.onNetwork()
            if (env.runs.isNotEmpty()) { runs++; env.finish(Result.UNREACHABLE) }
        }
        assertTrue("$runs runs in ten minutes", runs in 5..13)
    }

    @Test fun aStoppedRunIsNotStartedAgainByTheNextWordAboutTheNetwork() {
        auto.onForeground(); env.finish(Result.UNREACHABLE_NO_NET) // what a cancelled run says
        pass(5_000); auto.onNetwork()
        assertEquals(0, env.runs.size)
        env.net = CloudAuto.NetworkSeen(true, "wifi vpn"); auto.onNetwork()
        assertEquals(1, env.runs.size)
    }

    @Test fun aStartWithoutANetworkWaitsForOne() {
        env.net = CloudAuto.NetworkSeen(false, "")
        auto.onForeground()
        pass(600_000)
        assertEquals(0, env.runs.size)
        env.net = CloudAuto.NetworkSeen(true, "wifi"); auto.onNetwork()
        assertTrue(env.finish(Result.OK))
    }

    @Test fun duringAGameNothingRunsAndTheEjectComesFirst() {
        auto.onForeground(); env.finish(Result.OK)
        env.game = true
        auto.onLibraryReady(changed = true)
        assertEquals(0, env.runs.size)
        env.game = false
        auto.ejectBegan(); auto.onGameEnded()
        pass(5_000)
        assertEquals(0, env.runs.size) // its uploads are still under way
        assertFalse(env.settled)
        auto.ejectEnded(Result.OK)
        assertTrue(env.finish(Result.OK))
    }

    @Test fun aFailedUploadAfterAnEjectIsRetriedAndAGoodOneNeedsNoRun() {
        auto.onForeground(); env.finish(Result.OK)
        auto.ejectBegan(); auto.ejectEnded(Result.OK)
        pass(60_000); assertEquals(0, env.runs.size)
        auto.ejectBegan(); auto.ejectEnded(Result.UNREACHABLE)
        pass(5_000); assertEquals(1, env.runs.size)
    }

    @Test fun aGameThatWasNeverEjectedAlsoLetsTheRunsGoOn() {
        auto.onForeground(); env.finish(Result.OK)
        env.game = true; auto.onLibraryReady(changed = true)
        env.game = false; auto.onGameEnded()
        pass(2_000); assertEquals(1, env.runs.size)
    }

    @Test fun aStateSomebodyAnnouncedIsLookedForAgain() {
        auto.onForeground()
        env.owes = Owed(byItself = 1, expected = true)
        env.finish(Result.OK)
        pass(59_000); assertEquals(0, env.runs.size)
        pass(1_000); assertFalse(env.finish(Result.OK))
        pass(119_000); assertEquals(0, env.runs.size)
        pass(1_000); assertEquals(1, env.runs.size)
        env.owes = Owed()
        env.finish(Result.OK)
        pass(3_600_000); assertEquals(0, env.runs.size)
    }

    @Test fun manualOnlyLooksForTheSavesOfDownloadedGames() {
        env.automatic = false
        auto.onForeground(); auto.onLibraryReady(changed = true); auto.onNetwork()
        assertEquals(0, env.runs.size)
        env.downloads = true
        auto.onLibraryReady(changed = true)
        assertFalse(env.finish(Result.FAILED))
        pass(600_000); assertEquals(0, env.runs.size) // the next trigger
        auto.onForeground(); assertEquals(1, env.runs.size)
        assertFalse(env.log.any { it.startsWith("starting t") })
        auto.onBackground(); pass(60_000)
        assertTrue(env.held().isEmpty())
    }

    @Test fun offDoesNothing() {
        env.automatic = false; env.configured = false; env.downloads = true
        auto.onForeground(); auto.onLibraryReady(changed = true); auto.onNetwork(); auto.onBackground(); pass(60_000)
        assertEquals(0, env.runs.size)
        assertTrue(env.held().isEmpty())
    }

    // --- T8 and ST9 ----------------------------------------------------------------------------------------

    private fun started() { auto.onForeground(); env.finish(Result.OK); env.log.clear() }

    @Test fun aSleepingGameIsSentAfterFiveSeconds() {
        started()
        env.game = true
        auto.onBackground() // what the suspend writes is not known yet
        assertEquals(listOf("hold"), env.held())
        env.sleeping = true
        pass(4_999); assertEquals(0, env.snapshots.size)
        pass(1); assertEquals(1, env.snapshots.size)
        env.sleeping = false
        env.snapshots.removeAt(0)(Result.OK)
        assertEquals(listOf("hold", "job false", "release"), env.log)
        assertEquals(0, env.runs.size)
    }

    @Test fun anEjectThatIsStillBeingCopiedHoldsTheServiceToo() {
        started()
        var copying = true
        auto.onBackground(leaving = { copying }) // the power button right after the eject: nothing else knows of it yet
        assertEquals(listOf("hold"), env.held())
        auto.ejectBegan(); copying = false; pass(5_000)
        assertEquals(listOf("hold"), env.held()) // its uploads run
        auto.ejectEnded(Result.OK); pass(1_000)
        assertEquals(listOf("hold", "release"), env.held())
    }

    @Test fun aSlowCopyOfAnEjectKeepsTheServiceUntilItsUploadsAreOver() {
        started()
        var copying = true
        auto.onBackground(leaving = { copying })
        pass(7_000) // a slow card and a big state
        assertEquals(listOf("hold"), env.log)
        auto.ejectBegan(); copying = false; env.toSend = true
        pass(5_000)
        assertEquals(listOf("hold"), env.log)
        auto.ejectEnded(Result.UNREACHABLE)
        pass(1_000)
        for (wait in listOf(0L, 5_000L, 15_000L)) { pass(wait); env.finish(Result.UNREACHABLE) }
        assertEquals(listOf("hold", "job true", "release"), env.log.filter { !it.startsWith("starting") })
    }

    @Test fun aSlowCopyOfASleepingGameKeepsTheServiceToo() {
        started()
        env.game = true
        var copying = true
        auto.onBackground(leaving = { copying }); pass(8_000)
        env.sleeping = true; auto.slept(); copying = false
        pass(1_000)
        assertEquals(1, env.snapshots.size)
        assertEquals(listOf("hold"), env.log)
        env.sleeping = false
        env.snapshots.removeAt(0)(Result.OK)
        assertEquals(listOf("hold", "job false", "release"), env.log)
    }

    @Test fun aCopyWithNothingToSendLetsTheServiceGo() {
        started()
        var copying = true
        auto.onBackground(leaving = { copying }); pass(8_000)
        copying = false; pass(1_000)
        assertEquals(listOf("hold", "job false", "release"), env.log)
        pass(60_000); assertEquals(0, env.runs.size)
    }

    @Test fun comingBackDuringASlowCopyEndsTheWait() {
        started()
        auto.onBackground(leaving = { true }); pass(8_000)
        auto.onForeground(); pass(60_000)
        assertEquals(listOf("hold", "release"), env.held())
    }

    @Test fun comingBackWithinFiveSecondsCancelsIt() {
        started()
        env.game = true; env.sleeping = true
        auto.onBackground(); pass(4_000); auto.onForeground(); pass(60_000)
        assertEquals(0, env.snapshots.size)
        assertEquals(listOf("hold", "release"), env.held())
    }

    @Test fun aSlowCopyThatEndsAfterTheFiveSecondsIsStillSent() {
        started()
        env.game = true
        auto.onBackground(); pass(5_000)
        assertEquals(0, env.snapshots.size) // the save folder is slow: nothing to send yet
        pass(3_000)
        env.sleeping = true; auto.slept()
        assertEquals(1, env.snapshots.size)
        auto.slept(); assertEquals(1, env.snapshots.size) // one at a time
        env.sleeping = false
        env.snapshots.removeAt(0)(Result.OK)
        // In front it is not sent: the game goes on.
        auto.onForeground(); env.sleeping = true; auto.slept(); pass(60_000)
        assertEquals(0, env.snapshots.size)
    }

    @Test fun whatWasWrittenDuringTheUploadIsSentToo() {
        started()
        env.game = true; env.sleeping = true
        auto.onBackground(); pass(5_000)
        env.snapshots.removeAt(0)(Result.OK) // still asleep: a newer one
        pass(5_000); assertEquals(1, env.snapshots.size)
        env.sleeping = false
        env.snapshots.removeAt(0)(Result.OK)
        assertEquals(listOf("hold", "job false", "release"), env.log)
    }

    @Test fun anUploadOfAnEarlierSleepDoesNotEndTheHoldOfThisOne() {
        started()
        env.game = true; env.sleeping = true
        auto.onBackground(); pass(5_000)
        auto.onForeground(); pass(1_000); auto.onBackground()
        env.snapshots.removeAt(0)(Result.UNREACHABLE)
        assertEquals(listOf("hold", "release", "hold"), env.held())
        pass(5_000); assertEquals(1, env.snapshots.size)
        env.sleeping = false
        env.snapshots.removeAt(0)(Result.OK)
        assertEquals(listOf("hold", "release", "hold", "release"), env.held())
        pass(60_000); assertEquals(0, env.snapshots.size)
    }

    @Test fun twoQuickRetriesThenTheJob() {
        started()
        env.game = true; env.sleeping = true
        auto.onBackground()
        for (wait in listOf(5_000L, 5_000L, 15_000L)) {
            pass(wait - 1); assertEquals(0, env.snapshots.size)
            pass(1); env.snapshots.removeAt(0)(Result.UNREACHABLE)
        }
        assertEquals(listOf("hold", "job true", "release"), env.log)
        pass(600_000); assertEquals(0, env.snapshots.size)
    }

    @Test fun afterAnEjectTheHoldLastsUntilTheUploadsAreOver() {
        started()
        auto.ejectBegan()
        auto.onBackground()
        pass(30_000)
        assertEquals(listOf("hold"), env.held()) // both uploads still run
        auto.ejectEnded(Result.OK)
        pass(2_000)
        assertEquals(listOf("hold", "job false", "release"), env.log)
        assertEquals(0, env.runs.size)
    }

    @Test fun whatIsUnsentGoesUpWithALightRunInTheBackground() {
        started()
        env.toSend = true
        auto.onBackground(); pass(5_000)
        env.toSend = false
        assertFalse(env.finish(Result.OK))
        assertEquals(listOf("hold", "job false", "release"), env.log.filter { !it.startsWith("starting") })
    }

    @Test fun withNothingToSendThereIsNoHoldAndNoNotification() {
        started()
        auto.onBackground(); pass(60_000)
        assertTrue(env.held().isEmpty())
        assertEquals(0, env.runs.size)
    }

    @Test fun offlineNothingIsHeldAndTheJobWaitsForANetwork() {
        started()
        env.toSend = true; env.net = CloudAuto.NetworkSeen(false, "")
        auto.onBackground(); pass(5_000)
        assertEquals(listOf("job true"), env.log)
    }

    @Test fun theJobSendsAndSaysWhetherAnythingIsLeft() {
        started()
        assertTrue(auto.sendOwed()) // in front the timers do it
        env.toSend = true
        auto.onBackground(); pass(5_000); env.finish(Result.UNREACHABLE)
        pass(5_000); env.finish(Result.UNREACHABLE)
        pass(15_000); env.finish(Result.UNREACHABLE)
        assertFalse(auto.sendOwed(waitMs = 1))
        env.toSend = false
        env.finish(Result.OK)
        assertTrue(auto.sendOwed(waitMs = 1))
        // Another game is loaded: its unsent predecessor waits for the eject, the job has nothing it could do.
        env.toSend = true; env.game = true
        assertTrue(auto.sendOwed(waitMs = 1))
    }

    @Test fun tailscaleIsAskedOncePerReturnAndOnceInFiveMinutes() {
        val limit = TailscaleLimit { now }
        assertTrue(limit.take()); assertFalse(limit.take())
        limit.foreground()
        now += TailscaleLimit.GAP_MS - 1
        assertFalse(limit.take())
        now += 1
        assertTrue(limit.take())
        now += TailscaleLimit.GAP_MS
        assertFalse(limit.take()) // the same session
    }

    @Test fun inManualTheLookForDownloadedSavesComesAgainAfterBusy() {
        env.automatic = false
        env.downloads = true
        auto.onForeground()
        env.finish(Result.BUSY) // the save names were not settled yet
        assertTrue(env.retry)
        pass(5_000)
        assertEquals(1, env.runs.size)
        env.finish(Result.UNREACHABLE) // as before: the next occasion
        pass(600_000)
        assertEquals(0, env.runs.size)
        env.downloads = false
        auto.onForeground()
        assertEquals(0, env.runs.size)
    }
}
