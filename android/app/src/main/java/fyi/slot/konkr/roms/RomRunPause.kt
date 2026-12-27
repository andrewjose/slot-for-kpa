package fyi.slot.konkr.roms

/** How long the service waits between two queue runs: nothing after progress, a moment after none. */
internal object RomRunPause {
    const val IDLE_MS = 1_000L

    /** What a run can change: each item's id, state and stored offset. */
    fun mark(items: List<RomQueueItem>): List<Triple<String, RomQState, Long>> = items.map { Triple(it.id, it.state, it.offset) }

    fun afterRun(before: List<Triple<String, RomQState, Long>>, after: List<Triple<String, RomQState, Long>>): Long =
        if (before == after) IDLE_MS else 0L
}
