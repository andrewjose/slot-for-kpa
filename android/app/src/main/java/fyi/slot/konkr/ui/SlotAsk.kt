package fyi.slot.konkr.ui

import android.app.Activity
import android.os.Looper
import fyi.slot.konkr.SlotLog as Log

/**
 * A question a worker waits for (a launch, a sync): the one form of the old askBlocking helpers.
 *
 *     val use = SlotAsk.blocking(activity, none = false) { answer ->
 *         SlotPage.question("no-save", "NO SAVE FOUND") {
 *             body("Use the copy from ...?")
 *             action("USE IT") { answer(true) }
 *             action("START WITHOUT") { answer(false) }
 *         }
 *     }
 */
internal object SlotAsk {
    /** How long the launch questions have always waited. */
    const val TIMEOUT_MS = 120_000L

    /**
     * Shows the page in a window of its own and BLOCKS until a row calls `answer` (which closes the window; no
     * close() needed). B, the time running out, a page that can't be shown and an Activity that goes away all give
     * [none], so [none] must be the answer that changes nothing. An answer after that is ignored, and the question
     * is taken down. The page ignores A for its first [SlotPageSession.ASK_QUIET_MS]; B and the D-pad count. Never on the UI thread: it gives [none] at once there. Never throws.
     */
    fun <T> blocking(activity: Activity, none: T, timeoutMs: Long = TIMEOUT_MS, page: ((T) -> Unit) -> SlotPage): T {
        if (Looper.myLooper() === Looper.getMainLooper()) {
            Log.e(TAG, "A blocking question on the UI thread", IllegalStateException())
            return none
        }
        val answer = OneAnswer(none)
        val host = SlotPageHost(activity, SlotPageSession.ASK_QUIET_MS, onClosed = { answer.give(none) })
        activity.runOnUiThread {
            try {
                host.open(page { answer.give(it); host.close() })
            } catch (e: Exception) {
                Log.e(TAG, "Cannot open a question", e)
                answer.give(none)
            }
        }
        val got = answer.await(timeoutMs)
        // Down with the question if nobody answered it, also when it had not come up yet.
        host.close()
        return got
    }

    private const val TAG = "SlotAsk"
}
