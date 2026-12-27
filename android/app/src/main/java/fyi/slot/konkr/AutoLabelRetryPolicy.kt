package fyi.slot.konkr

/**
 * Session-local bounded retries for automatic official label acquisition.
 *
 * Successful labels and *verified* missing official artwork are terminal.
 * Transient network/DAT/ROM I/O errors get up to 4 attempts per app process,
 * with growing foreground-only delays; no permanent negative disk cache.
 *
 * This is pure Kotlin to regression-test without Android, network or ROMs.
 */
internal class AutoLabelRetryPolicy {
    companion object {
        const val MAX_ATTEMPTS = 4
        private val BACKOFF_MS = longArrayOf(12_000L, 40_000L, 120_000L)
        /** A label pass only starts on a validated network, so a cart that ran
         *  out of attempts (a long outage, a slow server) gets a fresh budget
         *  when a later pass starts: at most this many times per app process,
         *  never closer together than MIN_REARM_GAP_MS (no storm). */
        const val MAX_REARMS = 3
        const val MIN_REARM_GAP_MS = 300_000L
    }

    private data class Failure(val attempts: Int, val dueAt: Long, val outages: Int = 0, val offlines: Int = 0)
    private val complete = HashSet<String>()
    private val deferred = HashMap<String, Failure>()
    /** Carts that ran out of transient attempts (not confirmed missing). */
    private val exhausted = HashSet<String>()
    private var rearms = 0
    private var lastRearmMs = Long.MIN_VALUE

    fun pending(key: String): Boolean = key !in complete

    fun ready(key: String, nowMs: Long): Boolean =
        pending(key) && (deferred[key]?.dueAt ?: 0L) <= nowMs

    fun finished(key: String) {
        complete.add(key)
        deferred.remove(key)
        exhausted.remove(key)
    }

    /** Redo All Labels: every cart is tried again. */
    fun forgetAll() {
        complete.clear()
        deferred.clear()
        exhausted.clear()
        rearms = 0
        lastRearmMs = Long.MIN_VALUE
    }

    /** A successful index fetch resets its temporary outage counter; a
     *  per-game rescrape starts one cart afresh. */
    fun reset(key: String) {
        complete.remove(key)
        deferred.remove(key)
        exhausted.remove(key)
    }

    /**
     * Gives every cart that ran out of transient attempts a fresh budget.
     * Confirmed-missing and saved carts are untouched. Returns how many were
     * re-armed; 0 when there are none, when MAX_REARMS were used, or when the
     * last re-arm was less than MIN_REARM_GAP_MS ago.
     */
    fun rearmExhausted(nowMs: Long): Int {
        if (exhausted.isEmpty() || rearms >= MAX_REARMS) return 0
        if (lastRearmMs != Long.MIN_VALUE && nowMs - lastRearmMs < MIN_REARM_GAP_MS) return 0
        val keys = exhausted.toList()
        keys.forEach(::reset)
        rearms++
        lastRearmMs = nowMs
        return keys.size
    }

    /** True when retry is scheduled; false after bounded attempts exhausted. */
    fun transient(key: String, nowMs: Long): Boolean {
        if (!pending(key)) return false
        val attempts = (deferred[key]?.attempts ?: 0) + 1
        if (attempts >= MAX_ATTEMPTS) {
            finished(key)
            exhausted.add(key)
            return false
        }
        val delay = BACKOFF_MS[(attempts - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
        deferred[key] = Failure(attempts, nowMs + delay)
        return true
    }

    /**
     * The server or the network failed, not the cart: it never runs out of tries. A server
     * failure waits longer each time ([LabelNet.delayMs]); no network waits briefly and leaves
     * the server's count alone.
     */
    fun outage(key: String, nowMs: Long, trouble: LabelNet.Trouble = LabelNet.Trouble()) {
        if (!pending(key)) return
        val old = deferred[key]
        val attempts = old?.attempts ?: 0
        val outages = old?.outages ?: 0
        deferred[key] = if (trouble.offline) {
            val offlines = (old?.offlines ?: 0) + 1
            Failure(attempts, nowMs + LabelNet.offlineDelayMs(offlines), outages, offlines)
        } else {
            Failure(attempts, nowMs + LabelNet.delayMs(outages + 1, trouble.retryAfterMs, trouble.busy), outages + 1)
        }
    }

    /** The network came back: what waited for the server or the network is due now. */
    fun networkBack(nowMs: Long) {
        for (entry in deferred.entries) {
            if (entry.value.outages > 0 || entry.value.offlines > 0)
                entry.setValue(entry.value.copy(dueAt = nowMs, outages = 0, offlines = 0))
        }
    }

    /** slot. is in front again, or the network was seen: what found no network is due now. */
    fun offlineBack(nowMs: Long) {
        for (entry in deferred.entries) {
            if (entry.value.offlines > 0) entry.setValue(entry.value.copy(dueAt = nowMs, offlines = 0))
        }
    }

    fun failedAttempts(key: String): Int = deferred[key]?.attempts ?: 0

    fun waitMs(key: String, nowMs: Long): Long =
        if (!pending(key)) Long.MAX_VALUE
        else (deferred[key]?.dueAt ?: nowMs).let { (it - nowMs).coerceAtLeast(0L) }

    /** Return next candidate wait; 0 means some ROM is immediately eligible. */
    fun nextDelayMs(keys: Collection<String>, nowMs: Long): Long =
        keys.asSequence().filter(::pending).map { waitMs(it, nowMs) }.minOrNull()
            ?: Long.MAX_VALUE
}
