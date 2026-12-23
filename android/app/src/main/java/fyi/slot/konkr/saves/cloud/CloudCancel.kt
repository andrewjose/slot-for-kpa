package fyi.slot.konkr.saves.cloud

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One cancellation token for a whole cloud run (3.0.19): the SYNC TIMEOUT of the options and the
 * CANCEL SYNC button are the same thing, so the engines and the HTTP client only ever ask one
 * question: "has this run been stopped?" ([reason]).
 *
 *  - [cancel] stops it at once and closes the sockets of requests in flight ([register]), so a
 *    stalled transfer does not have to wait for its own timeout;
 *  - a [timeoutMs] > 0 stops it by itself when that time has passed since the run began (0 = no cap);
 *  - the engines look at [reason] BETWEEN files and games, and an interrupted request is just a
 *    failed request (no base is written for it, the download was a temp file that is deleted, the
 *    next sync starts again from the same state).
 */
internal class CancelToken(timeoutMs: Long, private val nano: () -> Long = System::nanoTime) {
    enum class Reason { CANCELLED, TIMED_OUT }

    val timeoutMs: Long = maxOf(0L, timeoutMs)
    @Volatile private var startNs = nano()

    @Volatile private var cancelled = false
    private val live = CopyOnWriteArrayList<Closeable>()

    fun cancel() {
        cancelled = true
        for (c in live) closeQuietly(c)
    }

    fun reason(): Reason? = when {
        cancelled -> Reason.CANCELLED
        timeoutMs > 0 && nano() - startNs >= timeoutMs * 1_000_000L -> Reason.TIMED_OUT
        else -> null
    }

    /** Starts the time cap now: time spent waiting for an exclusive section does not count against it. */
    fun restartClock() {
        startNs = nano()
    }

    /** What is left of the cap in ms; null when the run has no cap. */
    fun remainingMs(): Long? = if (timeoutMs <= 0) null else remainingNanos() / 1_000_000L

    /** Nanoseconds left before the time cap (Long.MAX_VALUE with no cap, 0 once spent). */
    fun remainingNanos(): Long =
        if (timeoutMs <= 0) Long.MAX_VALUE else maxOf(0L, timeoutMs * 1_000_000L - (nano() - startNs))

    /**
     * Makes [c] (a socket) close when the run is cancelled. False (and [c] closed) when the run
     * is already stopped: the request must not start.
     */
    fun register(c: Closeable): Boolean {
        live.add(c)
        if (reason() != null) {
            live.remove(c)
            closeQuietly(c)
            return false
        }
        return true
    }

    fun unregister(c: Closeable) {
        live.remove(c)
    }

    private fun closeQuietly(c: Closeable) {
        try {
            c.close()
        } catch (ignored: IOException) {
        }
    }
}

/** The token of the run the current thread is part of (null: not inside a run, such as the launch check). */
internal object CancelScope {
    private val local = ThreadLocal<CancelToken?>()

    fun current(): CancelToken? = local.get()

    fun stopped(): CancelToken.Reason? = local.get()?.reason()

    fun <T> with(token: CancelToken, block: () -> T): T {
        val previous = local.get()
        local.set(token)
        try {
            return block()
        } finally {
            local.set(previous)
        }
    }
}

/** The runs in progress: lets the Cloud Saves page ask "is something running?" and stop all of it. */
internal class RunControl(private val nano: () -> Long = System::nanoTime) {
    private val active = CopyOnWriteArrayList<CancelToken>()

    /**
     * Runs [block] as one cloud run with a time cap of [timeoutMs] (0 = none). Called inside a
     * run it joins that run instead of starting another.
     */
    fun <T> run(timeoutMs: Long, block: (CancelToken) -> T): T {
        CancelScope.current()?.let { return block(it) }
        // The token exists (and CANCEL SYNC can stop it) BEFORE the run waits for an exclusive section (Clean Up
        // Save Names): a cancelled waiting run stops waiting and runs its block already stopped, which does nothing.
        val token = CancelToken(timeoutMs, nano)
        active.add(token)
        // 5b: queued before a CANCEL SYNC: it starts already cancelled. Checked after the token is listed, so a
        // cancelAll running right now either sees the token or has already moved the generation on.
        queuedAt.get()?.let { if (it != generation.get()) token.cancel() }
        var locked = false
        try {
            // The cap is not running while the run waits: the clock restarts on every pass and once more when the lock
            // is taken. Only a cancel (or an interrupt) ends the wait early; the run then executes its block already
            // stopped, which does nothing.
            while (!locked) {
                token.restartClock()
                if (token.reason() == CancelToken.Reason.CANCELLED) break
                try {
                    if (namesPending) Thread.sleep(50)
                    else locked = gate.readLock().tryLock(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt() // keep the flag for the caller
                    token.cancel() // an interrupted wait counts as cancelled
                }
            }
            if (locked) token.restartClock()
            return CancelScope.with(token) { block(token) }
        } finally {
            if (locked) gate.readLock().unlock()
            active.remove(token)
        }
    }

    /** 5b: how many times [cancelAll] has been called. */
    private val generation = java.util.concurrent.atomic.AtomicLong()

    /** 5b: on a thread running a [queued] task, the generation the task was queued in. */
    private val queuedAt = ThreadLocal<Long?>()

    /**
     * 5b: wraps a task at the moment it is handed to an executor. A CANCEL SYNC pressed while it still waits
     * stops the runs it starts too: they begin already cancelled (the task itself still runs, so it can release
     * whatever waits for it).
     */
    fun queued(task: () -> Unit): Runnable {
        val at = generation.get()
        return Runnable {
            val previous = queuedAt.get()
            queuedAt.set(at)
            try {
                task()
            } finally {
                queuedAt.set(previous)
            }
        }
    }

    private val gate = java.util.concurrent.locks.ReentrantReadWriteLock()

    /**
     * Runs [block] with NO cloud run in progress and none able to start until it returns (they wait): the one
     * lock Clean Up Save Names holds for its whole execute, because a sync reads the names it renames. Returns
     * null without running [block] when a run is in progress right now.
     */
    fun <T : Any> exclusive(block: () -> T): T? {
        if (!gate.writeLock().tryLock()) return null
        try {
            return block()
        } finally {
            gate.writeLock().unlock()
        }
    }

    /** nano() of [holdForNames]; null: never held. */
    @Volatile private var namesHeld: Long? = null
    @Volatile private var namesSettled = false

    /**
     * slot. starts: no run before [namesDone]. The first scan gives slot.'s own files of 3.2.0 and older the names of
     * this version, and a run that is there first writes under those names. Once in a process.
     */
    @Synchronized
    fun holdForNames() {
        if (namesHeld == null) namesHeld = nano()
    }

    /** That is done, or can't be done now. */
    fun namesDone() {
        namesSettled = true
    }

    /** Runs wait for [namesDone]: [NAMES_WAIT_MS] at most, whatever happened to the scan. */
    val namesPending: Boolean get() = !namesSettled && namesHeld?.let { nano() - it < NAMES_WAIT_MS * 1_000_000 } == true

    val running: Boolean get() = active.isNotEmpty()

    /** 3.0.20: Clean Up Save Names holds the exclusive side right now. */
    val exclusiveHeld: Boolean get() = gate.isWriteLocked

    /** Stops every run in progress and every [queued] one; returns how many were in progress. Never blocks. */
    fun cancelAll(): Int {
        generation.incrementAndGet()
        val all = active.toList()
        for (t in all) t.cancel()
        return all.size
    }

    companion object {
        const val NAMES_WAIT_MS = 10L * 60 * 1000
    }
}

/** The one [RunControl] of the app (saves and states runs both register here). */
internal object CloudRuns {
    val control = RunControl()
}

/** The sync time caps of the options row (ms; 0 = NONE). */
internal object SyncTimeouts {
    val CHOICES: List<Long> = listOf(30_000L, 60_000L, 120_000L, 300_000L, 600_000L, 0L)
    const val DEFAULT: Long = 120_000L

    fun next(current: Long): Long {
        val i = CHOICES.indexOf(current)
        return CHOICES[(i + 1) % CHOICES.size]
    }

    fun text(ms: Long): String = when {
        ms <= 0 -> "NONE"
        ms < 60_000 -> "${ms / 1000} s"
        else -> "${ms / 60_000} min"
    }

    /** "Timed out after 2 min: 5 saves synced, 12 left, press SYNC NOW to continue." */
    fun stoppedText(reason: CancelToken.Reason, timeoutMs: Long, done: Int, left: Int, what: String = "saves"): String {
        val head = if (reason == CancelToken.Reason.TIMED_OUT) "Timed out after ${text(timeoutMs)}" else "Cancelled"
        return "$head: $done $what synced, $left left, press SYNC NOW to continue."
    }
}
