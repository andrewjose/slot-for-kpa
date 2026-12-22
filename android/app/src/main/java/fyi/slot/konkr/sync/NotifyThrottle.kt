package fyi.slot.konkr.sync

/** At most one notification update each [gapMs] (spec T8). Pure; the caller holds its own lock. */
internal class NotifyThrottle(private val gapMs: Long = 1_000L) {
    private var last: Long? = null

    /** 0: an update may be posted now; else how long to wait. */
    fun delay(now: Long): Long = last?.let { (it + gapMs - now).coerceAtLeast(0L) } ?: 0L

    fun sent(now: Long) {
        last = now
    }
}
