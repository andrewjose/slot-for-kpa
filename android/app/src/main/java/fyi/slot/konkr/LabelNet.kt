package fyi.slot.konkr

import java.io.IOException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a label pass's downloads met that a later try may not: no network, a timeout, 408, 425,
 * 429 or a 5xx. Such a failure is retried for as long as it lasts, with a growing wait, and is
 * never remembered as "no label" (a 404 or no match is).
 *
 * "No network yet" (DNS or routing) is not the server's failure: it waits briefly and never
 * grows the server's backoff. A busy server (429, 5xx) is asked again after 10 and 30 seconds
 * before the longer waits.
 *
 * Every download notes it on its own thread; a pass reads it per cart with [take]. Pure Kotlin.
 */
internal object LabelNet {
    /** Waits after the first, second, third and every later failure in a row. */
    private val BACKOFF_MS = longArrayOf(60_000L, 300_000L, 900_000L, 1_800_000L)
    private val BUSY_MS = longArrayOf(10_000L, 30_000L) + BACKOFF_MS
    private val OFFLINE_MS = longArrayOf(10_000L, 30_000L, 60_000L)
    private const val MAX_RETRY_AFTER_MS = 6L * 60 * 60 * 1000

    /**
     * What was met: the longest Retry-After; [offline] when nothing but DNS or routing failed;
     * [busy] when the servers that answered all said 429 or 5xx.
     */
    data class Trouble(val retryAfterMs: Long = 0L, val offline: Boolean = false, val busy: Boolean = false) {
        operator fun plus(other: Trouble) = Trouble(
            maxOf(retryAfterMs, other.retryAfterMs),
            offline && other.offline,
            // A request that never left says nothing about the server.
            when {
                offline -> other.busy
                other.offline -> busy
                else -> busy && other.busy
            },
        )
    }

    /** What was met on this thread since [take]; null: no such failure. */
    private val trouble = ThreadLocal<Trouble?>()
    private val offlineMet = AtomicInteger()

    fun delayMs(failures: Int, retryAfterMs: Long = 0L, busy: Boolean = false): Long {
        val ladder = if (busy) BUSY_MS else BACKOFF_MS
        return maxOf(ladder[(failures - 1).coerceIn(0, ladder.lastIndex)],
            retryAfterMs.coerceIn(0L, MAX_RETRY_AFTER_MS))
    }

    /** The wait while there is no network: short, and never more than a minute. */
    fun offlineDelayMs(failures: Int): Long = OFFLINE_MS[(failures - 1).coerceIn(0, OFFLINE_MS.lastIndex)]

    /** Grows with every no-network failure: a pass compares it to know it met one. */
    fun offlineCount(): Int = offlineMet.get()

    /** The request never reached a server: no DNS, no route, the network gone. */
    fun isOffline(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(5).any {
        it is UnknownHostException || it is NoRouteToHostException || it.message?.let { text ->
            "ENETUNREACH" in text || "ENETDOWN" in text || "Network is unreachable" in text ||
                "Software caused connection abort" in text
        } == true
    }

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

    fun failed(retryAfterMs: Long = 0L, offline: Boolean = false, busy: Boolean = false) =
        failed(Trouble(retryAfterMs, offline, busy))

    fun failed(met: Trouble) {
        if (met.offline) offlineMet.incrementAndGet()
        trouble.set(trouble.get()?.plus(met) ?: met)
    }

    fun peek(): Trouble? = trouble.get()

    fun take(): Trouble? = trouble.get().also { trouble.set(null) }

    /** A stored copy answered after all: what was noted since [mark] (a [peek]) no longer counts. */
    fun restore(mark: Trouble?) = trouble.set(mark)

    /** A connection's status, noted when a later try may differ (GitHub's rate limit too). */
    fun status(connection: HttpURLConnection): Int {
        val code = connection.responseCode
        val now = System.currentTimeMillis()
        if (transientStatus(code)) {
            failed(retryAfterMs(connection.getHeaderField("Retry-After"), now),
                busy = code == 429 || code >= 500)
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
        failed(offline = isOffline(error))
        throw error
    }
}
