package fyi.slot.konkr.saves.cloud

import java.io.File

/**
 * Where the time of one sync pass goes, for the Debug Log. Counts and milliseconds per [Kind]. Thread-safe: the game
 * loader and the network thread both add to it.
 */
internal class PassTimer(private val nano: () -> Long = System::nanoTime) {
    enum class Kind { LIST, SURVEY, STAT, SAVE, SLOTS, HASH, ROM, DAV, READ }

    private val counts = IntArray(Kind.values().size)
    private val nanos = LongArray(Kind.values().size)

    /** Runs [block] as one more of [kind], also when it throws. */
    fun <T> time(kind: Kind, block: () -> T): T {
        val from = nano()
        try {
            return block()
        } finally {
            addNanos(kind, nano() - from, 1)
        }
    }

    fun add(kind: Kind, ms: Long, n: Int = 1) = addNanos(kind, ms * NANOS, n)

    @Synchronized
    private fun addNanos(kind: Kind, spent: Long, n: Int) {
        counts[kind.ordinal] += n
        nanos[kind.ordinal] += spent
    }

    @Synchronized
    fun count(kind: Kind): Int = counts[kind.ordinal]

    @Synchronized
    fun ms(kind: Kind): Long = nanos[kind.ordinal] / NANOS

    /** The start of a phase, for [since]. */
    fun mark(): Long = nano()

    /** Whole milliseconds since [mark]. */
    fun since(mark: Long): Long = (nano() - mark) / NANOS

    private companion object {
        const val NANOS = 1_000_000L
    }
}

/**
 * The timing lines. Numbers, 0/1 flags and fixed words only: there is no text parameter, so no name, path or address can
 * reach a line. Not in [fyi.slot.konkr.sync.LogRing.TAGS]: they are not shown on Sync Now > DETAILS.
 */
internal object SyncTiming {
    const val TAG = "SlotSyncTiming"

    fun states(
        full: Boolean, games: Int, ms: Long, listMs: Long, ejectMs: Long, manualMs: Long,
        quickEject: Int, quickManual: Int, done: Boolean, left: Int, t: PassTimer,
    ): String = "STATES_PASS full=${flag(full)} games=$games ms=$ms list_ms=$listMs eject_ms=$ejectMs manual_ms=$manualMs " +
        listOf(PassTimer.Kind.LIST, PassTimer.Kind.SURVEY, PassTimer.Kind.STAT, PassTimer.Kind.SAVE, PassTimer.Kind.SLOTS,
            PassTimer.Kind.HASH, PassTimer.Kind.ROM, PassTimer.Kind.DAV).joinToString(" ") { of(it, t) } +
        " quick_eject=$quickEject quick_manual=$quickManual done=${flag(done)} left=$left"

    fun saves(full: Boolean, games: Int, cores: Int, ms: Long, done: Boolean, left: Int, t: PassTimer): String =
        "SAVES_PASS full=${flag(full)} games=$games cores=$cores ms=$ms " +
            listOf(PassTimer.Kind.LIST, PassTimer.Kind.READ, PassTimer.Kind.DAV).joinToString(" ") { of(it, t) } +
            " done=${flag(done)} left=$left"

    fun run(
        full: Boolean, ms: Long, libraryMs: Long, beforeMs: Long, savesMs: Long, savesTries: Int,
        waitMs: Long, statesMs: Long,
    ): String = "SYNC_RUN full=${flag(full)} ms=$ms library_ms=$libraryMs before_ms=$beforeMs saves_ms=$savesMs " +
        "saves_tries=$savesTries wait_ms=$waitMs states_ms=$statesMs"

    private fun flag(b: Boolean) = if (b) 1 else 0

    private fun of(kind: PassTimer.Kind, t: PassTimer) = "${kind.name.lowercase()}=${t.count(kind)}/${t.ms(kind)}"
}

/** [base] with its requests counted into [t]: folder listings as LIST, the others as DAV. */
internal class TimedDav(private val base: WebDavApi, private val t: PassTimer) : WebDavApi by base {
    override fun propfind(path: String, depth: Int) = t.time(PassTimer.Kind.LIST) { base.propfind(path, depth) }
    override fun stat(path: String) = dav { base.stat(path) }
    override fun get(path: String, maxBytes: Int) = dav { base.get(path, maxBytes) }
    override fun getToFile(path: String, dest: File, maxBytes: Long) = dav { base.getToFile(path, dest, maxBytes) }
    override fun put(path: String, bytes: ByteArray, condition: PutCondition) = dav { base.put(path, bytes, condition) }
    override fun putFile(path: String, src: File, condition: PutCondition) = dav { base.putFile(path, src, condition) }
    override fun copy(from: String, to: String, overwrite: Boolean) = dav { base.copy(from, to, overwrite) }
    override fun mkdirs(path: String) = dav { base.mkdirs(path) }
    override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = TimedDav(base.withTimeouts(timeouts), t)

    private fun <T> dav(block: () -> T): T = t.time(PassTimer.Kind.DAV, block)
}
