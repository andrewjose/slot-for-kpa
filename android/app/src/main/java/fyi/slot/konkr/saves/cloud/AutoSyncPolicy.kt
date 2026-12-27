package fyi.slot.konkr.saves.cloud

/*
 * When Automatic cloud save sync runs by itself (turnkey sync T1, docs/onboarding/SPEC.md).
 *
 * Pure: no thread, no timer, no Android. The caller reports what happened and does what comes
 * back; it owns the one timer. Whether the mode is Automatic is the caller's check.
 */

/**
 * Decides the automatic save runs of one process.
 *
 * The caller's contract:
 *  - [Next.Now]: start a run (at most one queued). [Next.In]: set the timer and call
 *    [on] with [Trigger.TIMER] when it ends. Each Now or In replaces the timer set before;
 *    [Next.None] leaves it alone (a stale timer is answered with None).
 *  - Report the upload after an eject with [exitPushEnded], and every run with [ended]. A run stopped because a game started is [Result.BUSY].
 *  - A game found running when a run is about to start: call [on] with [Trigger.TIMER] and
 *    playing = true instead. It is remembered and answered at [Trigger.GAME_ENDED].
 *
 * @param clock milliseconds; on Android pass SystemClock::elapsedRealtime.
 */
internal class AutoSyncPolicy(private val clock: () -> Long = System::currentTimeMillis) {

    enum class Trigger { START, RESUME, NETWORK, GAME_ENDED, LIBRARY_CHANGED, TIMER }

    /**
     * How a run ended. PARTIAL: Sync Timeout was hit. UNREACHABLE_NO_NET: [ReachCause.NO_NETWORK].
     * UNREACHABLE: the two other causes. BUSY: another sync holds the lock, or a game started. CANCELLED: the player
     * pressed CANCEL: neither good nor to be started again by a timer, the next trigger looks again.
     */
    enum class Result { OK, PARTIAL, UNREACHABLE_NO_NET, UNREACHABLE, BUSY, FAILED, CANCELLED }

    sealed class Next {
        /** Run at once. [full]: every game is read; else only what the listing shows as changed. */
        data class Now(val full: Boolean) : Next()

        data class In(val ms: Long) : Next()

        object None : Next()
    }

    private var front = true
    private var deferred = false
    private var waiting = false // an In was handed out and nothing has answered it
    private var pushOwed = false // an exit push failed and no good run has followed
    private var pushLate = false // it failed after the last run was handed out: that run may have passed its game
    private var failures = 0
    private var lastGoodMs: Long? = null
    private var lastFullMs: Long? = null

    // LIBRARY_CHANGED, counted: a change that comes while a full run is under way is not lost.
    private var libraryAsked = 0
    private var libraryHanded = 0
    private var libraryDone = 0
    private var libraryFirstMs: Long? = null // the first change that no run handed out since covers

    /** [hasNetwork]: [Reach.hasNetwork]. With none there is no run and no timer. */
    @Synchronized
    fun on(t: Trigger, playing: Boolean, hasNetwork: Boolean): Next {
        if (t == Trigger.START || t == Trigger.RESUME) front = true
        if (t == Trigger.LIBRARY_CHANGED) {
            libraryAsked++
            if (libraryFirstMs == null) libraryFirstMs = clock()
        }
        if (t == Trigger.NETWORK) failures = 0
        if (playing) {
            if (t != Trigger.GAME_ENDED) deferred = true
            return Next.None
        }
        if (!hasNetwork) return Next.None
        if (t == Trigger.LIBRARY_CHANGED) return settleLibrary()
        val due = when (t) {
            Trigger.START, Trigger.NETWORK -> true
            Trigger.LIBRARY_CHANGED -> false // above
            Trigger.GAME_ENDED -> deferred
            // failures: going to the back dropped the retry timer.
            Trigger.RESUME -> deferred || pushOwed || failures > 0 || libraryOwed() || olderThan(lastGoodMs, RESUME_GAP_MS)
            Trigger.TIMER -> waiting
        }
        return if (due) now() else Next.None
    }

    /**
     * A run is over. [full] is the [Next.Now.full] it ran with. [progressed] matters for PARTIAL
     * only: with progress it goes on at once, without it counts as FAILED.
     */
    @Synchronized
    fun ended(r: Result, full: Boolean, progressed: Boolean = true): Next {
        waiting = false
        return when {
            r == Result.OK -> {
                failures = 0
                pushOwed = pushLate
                lastGoodMs = clock()
                if (full) {
                    lastFullMs = lastGoodMs
                    libraryDone = libraryHanded
                }
                // A change that no full run has covered (the run under way was a light one).
                if (libraryOwed()) now() else if (pushLate) retry(BUSY_MS) else Next.None
            }
            r == Result.PARTIAL && progressed -> {
                pushLate = false
                Next.Now(full)
            }
            r == Result.UNREACHABLE_NO_NET || r == Result.CANCELLED -> Next.None
            r == Result.BUSY -> retry(BUSY_MS)
            else -> backOff()
        }
    }

    /**
     * The upload after an eject (or a sleep) is over; [r] is the worse of its save and its state. A failed one is
     * retried by a run, which looks at every game marked unsent. A good one says nothing about the other games, so
     * it does not count as a good run and leaves timer and back-off alone. A timer that is already set stays.
     */
    @Synchronized
    fun exitPushEnded(r: Result): Next {
        if (r == Result.OK) return Next.None
        pushOwed = true
        pushLate = true
        if (waiting || r == Result.UNREACHABLE_NO_NET || r == Result.CANCELLED) return Next.None
        return if (r == Result.BUSY) retry(BUSY_MS) else backOff()
    }

    /** onPause: forget the timer. No timer is asked for until slot is at the front again. */
    @Synchronized
    fun background() {
        front = false
        waiting = false
    }

    /**
     * Several changes in a row (ROMs deleted one by one, a scan) are one run: it starts [LIBRARY_SETTLE_MS] after the
     * last of them, and [LIBRARY_MAX_MS] after the first at the latest. In the background the change stays owed and
     * [Trigger.RESUME] runs it.
     */
    private fun settleLibrary(): Next {
        if (!front) return Next.None
        val age = clock() - (libraryFirstMs ?: clock())
        if (age < 0 || age >= LIBRARY_MAX_MS) return now()
        return retry(minOf(LIBRARY_SETTLE_MS, LIBRARY_MAX_MS - age))
    }

    private fun now(): Next {
        deferred = false
        waiting = false
        pushLate = false
        libraryFirstMs = null
        // No full run yet means the first good run of the process is still to come.
        val full = lastFullMs == null || libraryOwed() || olderThan(lastFullMs, FULL_AGE_MS)
        if (full) libraryHanded = libraryAsked
        return Next.Now(full)
    }

    private fun backOff(): Next {
        val wait = BACKOFF_MS[minOf(failures, BACKOFF_MS.size - 1)]
        if (failures < BACKOFF_MS.size) failures++
        return retry(wait)
    }

    private fun retry(ms: Long): Next {
        if (!front) return Next.None
        waiting = true
        return Next.In(ms)
    }

    private fun libraryOwed(): Boolean = libraryAsked > libraryDone

    /** True when there is no [since], or it is more than [ms] ago (or the clock went back). */
    private fun olderThan(since: Long?, ms: Long): Boolean {
        if (since == null) return true
        val age = clock() - since
        return age < 0 || age > ms
    }

    companion object {
        const val RESUME_GAP_MS: Long = 30_000L
        const val FULL_AGE_MS: Long = 6L * 60 * 60 * 1000
        const val BUSY_MS: Long = 5_000L
        const val LIBRARY_SETTLE_MS: Long = 5_000L
        const val LIBRARY_MAX_MS: Long = 20_000L
        private val BACKOFF_MS = longArrayOf(5_000, 15_000, 30_000, 60_000, 120_000, 300_000)
    }
}
