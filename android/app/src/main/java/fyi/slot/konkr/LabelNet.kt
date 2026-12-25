package fyi.slot.konkr

import java.io.IOException
import java.net.HttpURLConnection
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * What a label pass's downloads met that a later try may not: no network, a timeout, 408, 425,
 * 429 or a 5xx. Such a failure is retried for as long as it lasts, with a growing wait, and is
 * never remembered as "no label" (a 404 or no match is).
 *
 * Every download notes it on its own thread; a pass reads it per cart with [take]. Pure Kotlin.
 */
internal object LabelNet {
    /** Waits after the first, second, third and every later failure in a row. */
    private val BACKOFF_MS = longArrayOf(60_000L, 300_000L, 900_000L, 1_800_000L)
    private const val MAX_RETRY_AFTER_MS = 6L * 60 * 60 * 1000

    /** The longest Retry-After met on this thread since [take]; null: no such failure. */
    private val trouble = ThreadLocal<Long?>()

    fun delayMs(failures: Int, retryAfterMs: Long = 0L): Long = maxOf(
        BACKOFF_MS[(failures - 1).coerceIn(0, BACKOFF_MS.lastIndex)],
        retryAfterMs.coerceIn(0L, MAX_RETRY_AFTER_MS),
    )

    fun transientStatus(code: Int): Boolean = code == 408 || code == 425 || code == 429 || code in 500..599

    /** A Retry-After header (seconds, or an HTTP date) as a wait from [nowMs]; 0 without one. */
    fun retryAfterMs(header: String?, nowMs: Long): Long {
        val text = header?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        text.toLongOrNull()?.let { return it.coerceIn(0L, MAX_RETRY_AFTER_MS / 1000) * 1000 }
        val date = try {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("GMT") }.parse(text)
        } catch (_: java.text.ParseException) {
            null
        }
        return date?.let { (it.time - nowMs).coerceIn(0L, MAX_RETRY_AFTER_MS) } ?: 0L
    }

    fun failed(retryAfterMs: Long = 0L) {
        trouble.set(maxOf(trouble.get() ?: 0L, retryAfterMs))
    }

    fun peek(): Long? = trouble.get()

    fun take(): Long? = trouble.get().also { trouble.set(null) }

    /** A stored copy answered after all: what was noted since [mark] (a [peek]) no longer counts. */
    fun restore(mark: Long?) = trouble.set(mark)

    /** A connection's status, noted when a later try may differ (GitHub's rate limit too). */
    fun status(connection: HttpURLConnection): Int {
        val code = connection.responseCode
        val now = System.currentTimeMillis()
        if (transientStatus(code)) {
            failed(retryAfterMs(connection.getHeaderField("Retry-After"), now))
        } else if (code == 403 && connection.getHeaderField("x-ratelimit-remaining") == "0") {
            val reset = connection.getHeaderField("x-ratelimit-reset")?.toLongOrNull() ?: 0L
            failed((reset * 1000 - now).coerceIn(0L, MAX_RETRY_AFTER_MS))
        }
        return code
    }

    /** Runs a download: a connection that fails or breaks off is noted. */
    inline fun <T> noting(block: () -> T): T = try {
        block()
    } catch (error: IOException) {
        failed()
        throw error
    }
}
