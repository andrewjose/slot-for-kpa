package fyi.slot.konkr.roms

/*
 * When ROM Sync checks the server by itself (turnkey sync T4, docs/onboarding/SPEC.md).
 *
 * Pure, the same shape as saves.cloud.AutoSyncPolicy. It decides the check (the pass) only:
 * a queue with work is started at every trigger whether a check is due or not, and Wi-Fi Only,
 * Only While Charging and Pause stay with the caller. The 6 h job does not go through here.
 */

/**
 * The caller's contract is the one of AutoSyncPolicy: [Next.Now] runs a pass, [Next.In] sets the
 * one timer ([Trigger.TIMER] when it ends), [Next.None] leaves it alone, every pass is reported
 * with [ended]. A pass that only had an old listing (server down) is UNREACHABLE, not OK.
 * A game found running when a pass is about to start: [on] with TIMER and playing = true.
 *
 * @param clock milliseconds; on Android pass SystemClock::elapsedRealtime.
 */
internal class RomAutoPolicy(private val clock: () -> Long = System::currentTimeMillis) {

    enum class Trigger { START, RESUME, NETWORK, GAME_ENDED, FOLDERS_CHANGED, TIMER }

    enum class Result { OK, UNREACHABLE_NO_NET, UNREACHABLE, BUSY, FAILED }

    sealed class Next {
        object Now : Next()

        data class In(val ms: Long) : Next()

        object None : Next()
    }

    private var front = true
    private var deferred = false
    private var waiting = false // an In was handed out and nothing has answered it
    private var failures = 0
    private var lastFailed = false
    private var lastGoodMs: Long? = null

    /** [queueHasWork] matters for NETWORK only. */
    @Synchronized
    fun on(t: Trigger, playing: Boolean, hasNetwork: Boolean, queueHasWork: Boolean = false): Next {
        if (t == Trigger.START || t == Trigger.RESUME) front = true
        if (t == Trigger.NETWORK) failures = 0
        if (playing) {
            if (t != Trigger.GAME_ENDED) deferred = true
            return Next.None
        }
        if (!hasNetwork) return Next.None
        val due = when (t) {
            Trigger.START, Trigger.FOLDERS_CHANGED -> true
            // Also when no check has ever got through.
            Trigger.NETWORK -> deferred || lastFailed || lastGoodMs == null || queueHasWork
            Trigger.GAME_ENDED -> deferred
            Trigger.RESUME -> deferred || lastFailed || olderThan(lastGoodMs, RESUME_GAP_MS)
            Trigger.TIMER -> waiting
        }
        return if (due) now() else Next.None
    }

    @Synchronized
    fun ended(r: Result): Next {
        waiting = false
        return when (r) {
            Result.OK -> {
                failures = 0
                lastFailed = false
                lastGoodMs = clock()
                Next.None
            }
            Result.UNREACHABLE_NO_NET -> {
                lastFailed = true
                Next.None
            }
            Result.BUSY -> retry(BUSY_MS)
            Result.UNREACHABLE, Result.FAILED -> {
                lastFailed = true
                val wait = BACKOFF_MS[minOf(failures, BACKOFF_MS.size - 1)]
                if (failures < BACKOFF_MS.size) failures++
                retry(wait)
            }
        }
    }

    /**
     * A check that was due could not run (Wi-Fi Only, Only While Charging, Pause): it stays due, and the next return,
     * network change or eject runs it.
     */
    @Synchronized
    fun skipped() {
        waiting = false
        deferred = true
    }

    /** onPause: forget the timer. No timer is asked for until slot is at the front again. */
    @Synchronized
    fun background() {
        front = false
        waiting = false
    }

    private fun now(): Next {
        deferred = false
        waiting = false
        return Next.Now
    }

    private fun retry(ms: Long): Next {
        if (!front) return Next.None
        waiting = true
        return Next.In(ms)
    }

    /** True when there is no [since], or it is more than [ms] ago (or the clock went back). */
    private fun olderThan(since: Long?, ms: Long): Boolean {
        if (since == null) return true
        val age = clock() - since
        return age < 0 || age > ms
    }

    companion object {
        const val RESUME_GAP_MS: Long = 10L * 60 * 1000
        const val BUSY_MS: Long = 5_000L
        private val BACKOFF_MS = longArrayOf(60_000, 300_000, 900_000, 1_800_000)
    }
}
