package fyi.slot.konkr.sync

/**
 * The counted holds of the keep-alive service (spec T8): it ends at zero, and [maxMs] after the first hold at the
 * latest. Times are the caller's monotonic clock. Pure and thread-safe.
 */
internal class HoldCount(private val maxMs: Long = MAX_MS) {
    companion object {
        const val MAX_MS = 10L * 60 * 1000
    }

    private var count = 0
    private var since = 0L

    @Synchronized fun hold(now: Long) {
        if (count == 0 || now - since >= maxMs) {
            count = 0
            since = now
        }
        count++
    }

    /** One hold less; a release with none held does nothing. */
    @Synchronized fun release() {
        if (count > 0) count--
    }

    @Synchronized fun held(now: Long): Boolean = count > 0 && now - since < maxMs

    /** Milliseconds until the limit; 0 when nothing is held. */
    @Synchronized fun remaining(now: Long): Long = if (count == 0) 0L else (since + maxMs - now).coerceAtLeast(0L)

    @Synchronized fun clear() {
        count = 0
    }
}
