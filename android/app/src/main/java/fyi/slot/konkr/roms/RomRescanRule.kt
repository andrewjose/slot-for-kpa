package fyi.slot.konkr.roms

/**
 * When the library is rescanned while the queue still runs (docs/round-b-spec/SPEC.md G, P8), so games appear before
 * the last download: after [games] finished games or [afterMs] with at least one, and never while a game is loaded.
 * The scan at the end of the batch is not this rule's. Pure; one per queue run.
 */
internal class RomRescanRule(
    private val clock: () -> Long,
    private val games: Int = 10,
    private val afterMs: Long = 10L * 60 * 1000,
) {
    private var since = clock()
    private var finished = 0

    /** An item finished; [open]: the queue's items now. Counts a game when nothing of [done]'s game is left to do. */
    fun itemDone(done: RomQueueItem, open: List<RomQueueItem>) {
        if (!done.isDownload) return
        val game = gameOf(done)
        val more = open.any { it.id != done.id && it.isDownload && gameOf(it) == game &&
            it.state != RomQState.DONE && it.state != RomQState.FAILED }
        if (!more) finished++
    }

    /** True: rescan now (and the count starts over). [gameLoaded] holds it back without losing the count. */
    fun due(gameLoaded: Boolean): Boolean {
        if (gameLoaded || finished == 0) return false
        val now = clock()
        if (finished < games && now - since < afterMs) return false
        finished = 0
        since = now
        return true
    }

    private fun gameOf(item: RomQueueItem): String = item.unit ?: item.path
}
