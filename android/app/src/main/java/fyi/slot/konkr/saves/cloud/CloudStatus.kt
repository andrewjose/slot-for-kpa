package fyi.slot.konkr.saves.cloud

/** What the status bar's cloud icon shows. HIDDEN: nothing (sync OFF, not set up, or nothing has run yet). */
internal enum class CloudIndicator {
    HIDDEN,

    /** A sync or exit push is running (also held for a moment after a fast one, so it can be seen). */
    SYNCING,

    /** The last sync finished without errors and nothing waits in CHOOSE SAVES. */
    DONE,

    /** The server answered but refused the login, or the last sync had errors. Stays until a later success. */
    ERROR,

    /** 3.0.21: the server could not be reached at all (no answer: DNS, connect, timeout, TLS). Stays until a later success. */
    UNREACHABLE,

    /** The last sync worked, but cloud saves are waiting for the player's choice (CHOOSE SAVES). */
    ATTENTION,
}

/**
 * The cloud icon's state, pure and thread-safe (the network thread writes, the 100 ms status
 * pulse on the UI thread reads). Nothing here touches Android or the network.
 *
 * Rules:
 *  - [begin] / [finish] bracket a sync; while one runs (and for [MIN_SYNCING_MS] after a finished
 *    one) the icon is SYNCING, so a half-second sync is still visible.
 *  - The result persists until the next sync: DONE, ERROR or UNREACHABLE (these only go away
 *    after a later success; a SYNCING phase in between does not clear them if that sync fails
 *    again; a later failure of the other kind replaces the earlier one).
 *  - UNREACHABLE (3.0.21) is a network-class failure (DavFailure.Network / Tls, or a launch
 *    check that ended NotCheckedWhy.UNREACHABLE). A server that answered and refused (401, 403,
 *    5xx, protocol) stays ERROR.
 *  - Conflicts waiting ([pending] > 0) turn a good result into ATTENTION; they never hide an
 *    ERROR or UNREACHABLE.
 *  - Outcomes that are not a result (first-sync question, a game running, another sync running,
 *    exit push before the first sync) change nothing.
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
    private var last = Last.NONE
    private var pending = 0

    /** A sync started. Call [finish] or [abort] exactly once for it. */
    fun begin() = synchronized(lock) {
        running++
        startedAt = clock()
    }

    /** The sync ended with [outcome]; [pendingConflicts] is how many choices now wait. */
    fun finish(outcome: SyncOutcome, pendingConflicts: Int) {
        when (outcome) {
            is SyncOutcome.Done ->
                if (outcome.report.errors.isEmpty()) end(Last.DONE, pendingConflicts) else end(Last.ERROR, pendingConflicts)
            is SyncOutcome.Unreachable -> end(lastFor(outcome.failure), pendingConflicts)
            is SyncOutcome.NeedsFirstSyncConfirmation, SyncOutcome.GameRunning,
            SyncOutcome.AlreadyRunning, SyncOutcome.NotStarted -> abort()
        }
    }

    /** The sync ended without a result (see the class comment). */
    fun abort() = synchronized(lock) { if (running > 0) running-- }

    /** The sync threw: the same as a failure. */
    fun failed() = end(Last.ERROR, null)

    /** A one-off check (launch check) that has no begin/finish: it worked. */
    fun succeeded(pendingConflicts: Int? = null) = synchronized(lock) {
        last = Last.DONE
        if (pendingConflicts != null) pending = pendingConflicts.coerceAtLeast(0)
    }

    /** A one-off check (launch check, exit push) could not reach the server. */
    fun checkFailed() = synchronized(lock) { last = Last.ERROR }

    /** [checkFailed] for a launch check that ended [LaunchCheck.NotChecked]: only UNREACHABLE gives the unreachable icon. */
    fun checkFailed(why: NotCheckedWhy) = synchronized(lock) {
        last = if (why == NotCheckedWhy.UNREACHABLE) Last.UNREACHABLE else Last.ERROR
    }

    /** [checkFailed] for a failed request: a network-class failure gives the unreachable icon. */
    fun checkFailed(failure: DavFailure) = synchronized(lock) { last = lastFor(failure) }

    /** The player resolved (or a sync found) conflicts: [count] choices now wait. */
    fun setPending(count: Int) = synchronized(lock) { pending = count.coerceAtLeast(0) }

    /** Forget everything (another server or account was saved). */
    fun reset() = synchronized(lock) {
        running = 0
        holdUntil = 0L
        last = Last.NONE
        pending = 0
    }

    /** Runs [block] as one tracked sync: begin, run, finish with the pending count, rethrow errors as ERROR. */
    fun tracked(pendingConflicts: () -> Int, block: () -> SyncOutcome): SyncOutcome {
        begin()
        val outcome = try {
            block()
        } catch (e: Exception) {
            end(Last.ERROR, null)
            throw e
        }
        val count = try { pendingConflicts() } catch (e: Exception) { 0 }
        finish(outcome, count)
        return outcome
    }

    /**
     * Runs [block] as a follow-up part of a sync (the save states after the saves, or a state
     * upload after an eject). It shows SYNCING while it runs; its errors ([failed] true) turn the
     * icon to ERROR, but never turn UNREACHABLE into ERROR (the save sync before it could not
     * reach the server, so the part most likely failed for the same reason); a part that did not
     * run ([skipped] true) changes nothing. A part that worked never clears an ERROR or
     * UNREACHABLE left by the saves (only a later save sync that works does), and it leaves the
     * pending count alone; with no result yet it counts as DONE.
     */
    fun <T> trackedPart(failed: (T) -> Boolean, skipped: (T) -> Boolean, block: () -> T): T {
        begin()
        val result = try {
            block()
        } catch (e: Exception) {
            end(Last.ERROR, null)
            throw e
        }
        val bad = try { failed(result) } catch (e: Exception) { true }
        val none = !bad && try { skipped(result) } catch (e: Exception) { false }
        when {
            bad -> synchronized(lock) { end(if (last == Last.UNREACHABLE) Last.UNREACHABLE else Last.ERROR, null) }
            none -> abort()
            else -> synchronized(lock) {
                if (running > 0) running--
                if (last == Last.NONE) last = Last.DONE
                holdUntil = startedAt + MIN_SYNCING_MS
            }
        }
        return result
    }

    /** What to draw now. */
    fun indicator(enabled: Boolean): CloudIndicator = synchronized(lock) {
        when {
            !enabled -> CloudIndicator.HIDDEN
            running > 0 || (holdUntil != 0L && clock() < holdUntil) -> CloudIndicator.SYNCING
            last == Last.ERROR -> CloudIndicator.ERROR
            last == Last.UNREACHABLE -> CloudIndicator.UNREACHABLE
            last == Last.NONE -> if (pending > 0) CloudIndicator.ATTENTION else CloudIndicator.HIDDEN
            pending > 0 -> CloudIndicator.ATTENTION
            else -> CloudIndicator.DONE
        }
    }

    private fun lastFor(failure: DavFailure) =
        if (failure is DavFailure.Network || failure is DavFailure.Tls) Last.UNREACHABLE else Last.ERROR

    private fun end(result: Last, pendingConflicts: Int?) = synchronized(lock) {
        if (running > 0) running--
        last = result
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

    fun indicator(): CloudIndicator =
        machine.indicator(try { enabled() } catch (e: Exception) { false })
}
