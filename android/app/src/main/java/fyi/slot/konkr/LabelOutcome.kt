package fyi.slot.konkr

/**
 * What a label engine may conclude about one item. An interrupted download looks like
 * "nothing there" to the code after it, and must never be remembered as that. Pure Kotlin.
 */
internal object LabelOutcome {
    /** [stopped]: something was cut short while this item was looked at. */
    fun settle(outcome: String, trouble: LabelNet.Trouble?, stopped: Boolean): String = when (outcome) {
        // A failed server is not an item without a label.
        "NOT_FOUND", "INVALID_ARTWORK" ->
            if (trouble != null) "NETWORK_ERROR" else if (stopped) "INTERRUPTED" else outcome
        // No failure of the server's or the network's: it was only cut short.
        "NETWORK_ERROR", "DAT_UNAVAILABLE", "ERROR" ->
            if (stopped && trouble == null) "INTERRUPTED" else outcome
        else -> outcome
    }

    /** `value` null with `primaryFailed`: not a miss, ask again later. */
    class Sourced<T>(val value: T?, val primaryFailed: Boolean)

    /**
     * The first source, else the second: also when the first failed rather than had nothing.
     * What the second throws is the caller's to handle.
     */
    fun <T : Any> withFallback(shouldContinue: () -> Boolean, primary: () -> T?, fallback: () -> T?,
                               onFailure: (Exception) -> Unit = {}): Sourced<T> {
        var failed = false
        val first = try { primary() } catch (error: Exception) {
            onFailure(error)
            failed = true
            null
        }
        if (first != null) return Sourced(first, false)
        return Sourced(if (shouldContinue()) fallback() else null, failed)
    }
}

/**
 * `shouldContinue` for one item: once it has said stop it keeps saying so, so a screen left
 * and returned to mid-item can't make a cut-short download look like a finished one.
 */
internal class StopLatch(private val source: () -> Boolean) : () -> Boolean {
    @Volatile var stopped = false
        private set

    override fun invoke(): Boolean {
        if (!stopped && !source()) stopped = true
        return !stopped
    }
}
