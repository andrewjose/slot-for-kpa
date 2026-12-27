package fyi.slot.konkr

/**
 * Where a label pass's time goes: kinds and counts only, never a URL or a query string
 * (ScreenScraper's holds credentials). The label worker resets it before each engine's pass and
 * writes one LABEL_STEP line after; its helper threads add to the same sums. Pure Kotlin: the
 * callers log the lines.
 */
internal object LabelTiming {
    const val TAG = "SlotLabelTiming"

    /** HASH: ROM hashing and disc identification. SOURCE: slot.'s index and art, ScreenScraper,
     *  LaunchBox and covers. */
    enum class Kind { HASH, OWN, CATALOG, SOURCE, GUESS }

    var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    private val counts = IntArray(Kind.values().size)
    private val sums = LongArray(Kind.values().size)
    private var fails = 0

    @Synchronized
    fun reset() {
        counts.fill(0)
        sums.fill(0L)
        fails = 0
    }

    @Synchronized
    fun add(kind: Kind, ms: Long, failed: Boolean = false) {
        counts[kind.ordinal]++
        sums[kind.ordinal] += ms
        if (failed) fails++
    }

    inline fun <T> time(kind: Kind, block: () -> T): T {
        val start = clock()
        var done = false
        try {
            val result = block()
            done = true
            return result
        } finally {
            add(kind, clock() - start, failed = !done)
        }
    }

    /** A name of ours (engine, reason, catalog key); anything that could be a URL is not written. */
    private fun name(text: String): String =
        text.takeIf { it.length in 1..40 && it.all { c -> c.isLetterOrDigit() || c in "_.-" } } ?: "?"

    @Synchronized
    fun step(engine: String, due: Int, saved: Int, notFound: Int, retry: Int, ms: Long): String {
        fun of(kind: Kind) = "${kind.name.lowercase(java.util.Locale.ROOT)}=${counts[kind.ordinal]}/${sums[kind.ordinal]}"
        return "LABEL_STEP engine=${name(engine)} due=$due saved=$saved not_found=$notFound retry=$retry ms=$ms " +
            Kind.values().joinToString(" ") { of(it) } + " fail=$fails"
    }

    /** `nextMs` -1: nothing waits. */
    fun pass(reason: String, ms: Long, adoptMs: Long, nextMs: Long): String =
        "LABEL_PASS reason=${name(reason)} ms=$ms adopt_ms=$adoptMs next_ms=$nextMs"

    /** `code` 0: no answer. */
    fun catalog(key: String, code: Int, ms: Long, bytes: Int, retryAfterMs: Long): String =
        "CATALOG ${name(key)} code=$code ms=$ms bytes=$bytes retry_after=${retryAfterMs / 1000}"
}
