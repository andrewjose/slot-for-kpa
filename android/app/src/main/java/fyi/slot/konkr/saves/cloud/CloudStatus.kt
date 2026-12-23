package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.sync.SyncActivity
import fyi.slot.konkr.sync.SyncSource

/** What the status bar's cloud icon shows (T6). */
internal enum class CloudIndicator {
    /** Sync OFF, not set up, or MANUAL and nothing has run yet. */
    HIDDEN,

    /** Work runs (also held for a moment after a fast one, so it can be seen), or slot still owes some and does it by itself. */
    SYNCING,

    /** Nothing is owed and the last run went through. */
    DONE,

    /** The server answered and something failed, saves or states. Stays until the retry works. */
    ERROR,

    /** No network, or the last try got no answer at all (DNS, connect, timeout). Stays until a run works. */
    UNREACHABLE,

    /** Something waits for the player ([Owed.waiting]). */
    ATTENTION,

    /** MANUAL: something changed here since the last Sync Now. Also a run that was cancelled and is not going on by itself. */
    NOT_SENT,
}

/**
 * The cloud icon's state, pure and thread-safe (the network threads write, the 100 ms status
 * pulse on the UI thread reads). Nothing here touches Android or the network.
 *
 * Rules:
 *  - [begin] / [finish] bracket a sync; while one runs (and for [MIN_SYNCING_MS] after a finished
 *    one) the icon is SYNCING, so a half-second sync is still visible.
 *  - The saves and the save states each keep their own result, and the icon shows the worse one: states that
 *    failed are not hidden by a save sync that worked, nor the other way round.
 *  - A result persists until the next whole run. The upload of one game (`whole` false) can make it worse, and shows
 *    that the server is there again, but says nothing about the games an earlier run failed at: after a whole run
 *    that failed, only a whole run that works brings DONE back.
 *  - UNREACHABLE is a failure without an answer (DavFailure.Network, or a launch check that ended
 *    NotCheckedWhy.UNREACHABLE) or no network ([setOnline]). A server that answered and refused (401, 403, 5xx,
 *    protocol), or whose certificate is not good (Tls), stays ERROR: waiting or Tailscale would not help.
 *  - What waits for the player comes before what is wrong with the server: slot retries that one by itself. The page
 *    says both ([trouble]).
 *  - What is owed comes from [setOwed] after every run, eject, answer and network change ([CloudOwed]).
 *  - A run that was stopped, or did not start because a game or another run was in its way, never counts as DONE.
 *  - `enabled` false (mode OFF, no server or login) hides everything; the state is kept.
 */
internal class CloudStatusMachine(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private enum class Last { NONE, DONE, ERROR, UNREACHABLE }

    private val lock = Any()
    private var running = 0
    private var startedAt = 0L
    private var holdUntil = 0L
    private var saves = Last.NONE
    private var states = Last.NONE
    private var unfinished = false
    /** A whole run failed and no whole run has worked since: of the saves, of the states. */
    private var savesLeft = false
    private var statesLeft = false
    private var pending = 0
    private var byItself = 0
    private var notSent = false
    private var online = true
    private var starting = false
    private var blocked = false
    private var wantedFailed = false

    /** A sync started. Call [finish] or [abort] exactly once for it. */
    fun begin() = synchronized(lock) {
        running++
        startedAt = clock()
    }

    /** The sync ended with [outcome]; [pendingConflicts] is how many choices now wait (null: as before). [whole]: it was about every game. */
    fun finish(outcome: SyncOutcome, pendingConflicts: Int?, whole: Boolean = true) {
        when (outcome) {
            is SyncOutcome.Done -> {
                val r = outcome.report
                when {
                    r.errors.isNotEmpty() -> end(r.failure?.let { lastFor(it) } ?: Last.ERROR, pendingConflicts, whole)
                    r.stopped != null || r.gameStarted -> abort(unfinished = whole)
                    else -> good(pendingConflicts, whole)
                }
            }
            is SyncOutcome.Unreachable -> end(lastFor(outcome.failure), pendingConflicts, whole)
            is SyncOutcome.NeedsFirstSyncConfirmation, SyncOutcome.GameRunning,
            SyncOutcome.AlreadyRunning, SyncOutcome.NotStarted -> abort()
        }
    }

    private fun good(pendingConflicts: Int?, whole: Boolean) = synchronized(lock) {
        when {
            whole -> {
                saves = Last.DONE
                unfinished = false
                savesLeft = false
            }
            saves != Last.ERROR -> saves = Last.DONE
        }
        // The server is there: the states get their own try right after this.
        if (states == Last.UNREACHABLE) states = Last.NONE
        close(pendingConflicts)
    }

    /** The sync ended without a result. [unfinished]: games were left that nobody looked at. */
    fun abort(unfinished: Boolean = false) = synchronized(lock) {
        if (running > 0) running--
        if (unfinished) this.unfinished = true
    }

    /** M9: a run had no time left for the save states: they are still owed. */
    fun statesSkipped() = synchronized(lock) { unfinished = true }

    /** The sync threw: the same as a failure. */
    fun failed() = end(Last.ERROR, null, whole = true)

    /** A one-off check (launch check) that has no begin/finish got an answer. It clears no error. */
    fun reached() = synchronized(lock) {
        if (saves == Last.UNREACHABLE) saves = Last.DONE
        if (states == Last.UNREACHABLE) states = Last.NONE
    }

    /** A launch check that ended [LaunchCheck.NotChecked]. Only waiting for another run says nothing about the server. */
    fun checkFailed(why: NotCheckedWhy) = synchronized(lock) {
        when (why) {
            NotCheckedWhy.UNREACHABLE -> saves = Last.UNREACHABLE
            NotCheckedWhy.ERROR -> saves = Last.ERROR
            else -> {}
        }
    }

    /** A failed one-off request: one without an answer gives the unreachable icon. */
    fun checkFailed(failure: DavFailure) = synchronized(lock) { saves = lastFor(failure) }

    /** The player resolved (or a sync found) questions: [count] choices now wait. [setOwed] knows the rest. */
    fun setPending(count: Int) = synchronized(lock) { pending = count.coerceAtLeast(0) }

    /** T6: what is owed now. */
    fun setOwed(owed: Owed) = synchronized(lock) {
        pending = owed.waiting.size
        byItself = owed.byItself
        notSent = owed.notSent
    }

    /** False: this device has no network. Shown at once, owed or not: offline, slot cannot know what is newest. */
    fun setOnline(value: Boolean) = synchronized(lock) { online = value }

    /** AUTOMATIC, from the start of the process until its first run has ended. */
    fun setStarting(value: Boolean) = synchronized(lock) { starting = value }

    /**
     * True: nothing can sync until something on this device works again (the old account's records could not be cleared).
     * [reset] leaves it alone.
     */
    fun setBlocked(value: Boolean) = synchronized(lock) { blocked = value }

    /**
     * G1: the saves of downloaded games were looked for and something [failed]. Kept apart from [saves] and [states]:
     * the run that follows says nothing about these.
     */
    fun wantedLooked(failed: Boolean) = synchronized(lock) { wantedFailed = failed }

    /** Sync Save States was turned off: what became of them no longer counts. */
    fun statesOff() = synchronized(lock) {
        states = Last.NONE
        statesLeft = false
    }

    /**
     * Forget everything about the server (another server or account was saved). What still runs ends by itself, with
     * its own [finish] or [abort]: were it forgotten here, that end would be taken from the new account's first run.
     */
    fun reset() = synchronized(lock) {
        holdUntil = 0L
        saves = Last.NONE
        states = Last.NONE
        unfinished = false
        savesLeft = false
        statesLeft = false
        wantedFailed = false
        pending = 0
        byItself = 0
        notSent = false
    }

    /** Runs [block] as one tracked sync: begin, run, finish with the pending count, rethrow errors as ERROR. */
    fun tracked(pendingConflicts: () -> Int?, whole: Boolean = true, block: () -> SyncOutcome): SyncOutcome {
        begin()
        val outcome = try {
            block()
        } catch (e: Throwable) { // an OutOfMemoryError too, or SYNCING would stay on until the process dies
            end(Last.ERROR, null, whole)
            throw e
        }
        if (outcome is SyncOutcome.Unreachable && CancelScope.stopped() == CancelToken.Reason.CANCELLED) {
            abort(unfinished = whole) // H4: the player cut the request off; the server is not away
            return outcome
        }
        val count = try { pendingConflicts() } catch (e: Exception) { null }
        finish(outcome, count, whole)
        return outcome
    }

    /** The same for the save states: after the saves of a run ([whole]), or one game's after an eject. */
    fun trackedStates(whole: Boolean = true, block: () -> StateReport): StateReport {
        begin()
        val r = try {
            block()
        } catch (e: Throwable) {
            endStates(Last.ERROR, whole)
            throw e
        }
        when {
            r.errors.isNotEmpty() -> endStates(r.failure?.let { lastFor(it) } ?: Last.ERROR, whole)
            r.stopped != null || r.gameStarted || r.busy -> abort(unfinished = whole)
            r.problems > 0 -> abort(unfinished = whole) // H4: its last request was cut off by a stop
            r.notRun != null -> abort() // off, manual mode or no state at this eject: nothing was to do
            else -> synchronized(lock) {
                if (whole) statesLeft = false
                if (whole || states != Last.ERROR) states = Last.DONE
                close(null)
            }
        }
        return r
    }

    /** What to draw now; the first that applies. */
    fun indicator(enabled: Boolean): CloudIndicator = synchronized(lock) {
        val either = { l: Last -> saves == l || states == l }
        when {
            !enabled -> CloudIndicator.HIDDEN
            running > 0 || (holdUntil != 0L && clock() < holdUntil) -> CloudIndicator.SYNCING
            blocked -> CloudIndicator.ERROR
            // M7: slot can't settle these by itself, and a server that is away or failing must not hide them.
            pending > 0 -> CloudIndicator.ATTENTION
            !online || either(Last.UNREACHABLE) -> CloudIndicator.UNREACHABLE
            starting -> CloudIndicator.SYNCING
            either(Last.ERROR) || wantedFailed -> CloudIndicator.ERROR
            byItself > 0 -> CloudIndicator.SYNCING
            notSent || unfinished || savesLeft || statesLeft -> CloudIndicator.NOT_SENT
            either(Last.DONE) -> CloudIndicator.DONE
            else -> CloudIndicator.HIDDEN
        }
    }

    /** M7: UNREACHABLE or ERROR while [indicator] shows something more urgent; null when the server is fine. */
    fun trouble(): CloudIndicator? = synchronized(lock) {
        when {
            blocked -> CloudIndicator.ERROR
            !online || saves == Last.UNREACHABLE || states == Last.UNREACHABLE -> CloudIndicator.UNREACHABLE
            saves == Last.ERROR || states == Last.ERROR || wantedFailed -> CloudIndicator.ERROR
            else -> null
        }
    }

    private fun lastFor(failure: DavFailure) =
        if (failure is DavFailure.Network) Last.UNREACHABLE else Last.ERROR

    /** A failure. A [whole] one leaves games nobody got to: one game's success later says nothing about them. */
    private fun end(result: Last, pendingConflicts: Int?, whole: Boolean) = synchronized(lock) {
        saves = result
        if (whole) savesLeft = true
        close(pendingConflicts)
    }

    private fun endStates(result: Last, whole: Boolean) = synchronized(lock) {
        states = result
        if (whole) statesLeft = true
        close(null)
    }

    /** With [lock] held. */
    private fun close(pendingConflicts: Int?) {
        if (running > 0) running--
        if (pendingConflicts != null) pending = pendingConflicts.coerceAtLeast(0)
        holdUntil = startedAt + MIN_SYNCING_MS
    }

    companion object {
        /** A finished sync still shows SYNCING until it has been up this long. */
        const val MIN_SYNCING_MS = 1200L
    }
}

/** The one machine the app uses, and how the status bar learns whether cloud sync is on. */
internal object CloudStatusHub {
    val machine = CloudStatusMachine()

    /** Set by CloudUi: sync mode is MANUAL or AUTOMATIC and a server and login are set. */
    @Volatile var enabled: () -> Boolean = { false }

    /** Whatever moves for the cloud right now counts, also what is no run: a launch check, a copy that is fetched by hand. */
    fun indicator(): CloudIndicator {
        val on = try { enabled() } catch (e: Exception) { false }
        return if (on && SyncActivity.current(SyncSource.CLOUD) != null) CloudIndicator.SYNCING else machine.indicator(on)
    }
}
