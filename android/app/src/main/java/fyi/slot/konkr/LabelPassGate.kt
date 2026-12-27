package fyi.slot.konkr

/**
 * No label pass without a reason: a network callback starts one only when the last pass was put
 * off for lack of a validated network, or the next try is due. Pure Kotlin; times are
 * elapsedRealtime.
 */
internal class LabelPassGate {
    enum class Reason { LIBRARY, GAME_ENDED, TIMER, RESCRAPE, REDO, FOREGROUND, NETWORK_BACK, NETWORK_SEEN }

    private var running = false
    private var lost = false
    private var noNetwork = false
    /** The last pass met no network; one callback may start a pass for that, once per streak. */
    private var offline = false
    private var offlineSeen = false
    private var dueAtMs: Long? = null
    /** The last NETWORK_SEEN or FOREGROUND start. */
    private var spacedAtMs: Long? = null
    private var refused: Reason? = null

    @Synchronized
    fun networkLost() { lost = true }

    /** The reason a network callback has: NETWORK_BACK once after a loss. */
    @Synchronized
    fun networkReason(): Reason =
        (if (lost) Reason.NETWORK_BACK else Reason.NETWORK_SEEN).also { lost = false }

    @Synchronized
    fun shouldStart(reason: Reason, nowMs: Long): Boolean {
        if (reason != Reason.NETWORK_SEEN && reason != Reason.FOREGROUND) return true
        if (reason == Reason.NETWORK_SEEN) {
            // A running pass may yet end without a network: asked again after it.
            if (running) { remember(reason); return false }
            if (!noNetwork && !(offline && !offlineSeen) && dueAtMs?.let { nowMs >= it } != true) return false
        }
        if (gapLeftMs(nowMs) > 0L) { remember(reason); return false }
        if (reason == Reason.NETWORK_SEEN && offline) offlineSeen = true
        spacedAtMs = nowMs
        return true
    }

    private fun remember(reason: Reason) {
        // FOREGROUND always runs, so it is not replaced by a callback that may not.
        if (refused != Reason.FOREGROUND) refused = reason
    }

    private fun gapLeftMs(nowMs: Long): Long = spacedAtMs?.let { it + GAP_MS - nowMs } ?: 0L

    /** How long until the refused start may be asked again; null: none waits (or a pass runs). */
    @Synchronized
    fun refusedWaitMs(nowMs: Long): Long? =
        if (refused == null || running) null else gapLeftMs(nowMs).coerceAtLeast(0L)

    /** The refused start, handed out once. */
    @Synchronized
    fun takeRefused(): Reason? = refused.also { refused = null }

    /** A pass began: it covers whatever was waiting. */
    @Synchronized
    fun began() {
        running = true
        noNetwork = false
        dueAtMs = null
        refused = null
    }

    @Synchronized
    fun ended(nowMs: Long, nextDueMs: Long?, noNetwork: Boolean = false, offline: Boolean = false) {
        running = false
        this.offline = offline
        if (!offline) offlineSeen = false
        this.noNetwork = noNetwork
        dueAtMs = nextDueMs?.coerceAtLeast(nowMs)
    }

    companion object {
        const val GAP_MS = 3_000L
    }
}
