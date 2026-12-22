package fyi.slot.konkr.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import fyi.slot.konkr.BuildConfig
import fyi.slot.konkr.SlotModalDialog
import fyi.slot.konkr.SlotLog as Log

/**
 * One window of slot pages over an Activity: `SlotPageHost(activity).open(page)`. Sub-pages replace the content of
 * the same window; see [PageNav] for moving about and [SlotPageSession] for [onClosed] and [onBackedOut] (both also
 * run when the Activity is destroyed under the window: check that it is alive before opening anything there).
 * A worker that finishes later checks [isCurrent] before it uses its result; open() after close() opens a new
 * window. A question a worker waits for is [SlotAsk].
 */
internal class SlotPageHost(
    private val activity: Activity,
    quietMs: Long = SlotPageSession.QUIET_MS,
    private val onClosed: () -> Unit = {},
    private val onBackedOut: () -> Unit = {},
) : PageNav {
    private var dialog: SlotModalDialog? = null
    private var view: SlotPageView? = null
    /** The text entry open over the page. */
    private var prompt: SlotModalDialog? = null
    /** The Activity went away and that was reported: opening again there does nothing, quietly. */
    private var gone = false
    /** Takes the window down with its Activity: it would leak, and a worker waiting for an answer would wait on. */
    private val watch = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityDestroyed(a: Activity) {
            gone = true
            drop()
            try {
                session.dismissed()
            } catch (e: Exception) {
                // What it would go on to do may need workers that have stopped.
                Log.w(TAG, "Page closed with its screen", e)
            }
        }
        override fun onActivityCreated(a: Activity, state: Bundle?) {}
        override fun onActivityStarted(a: Activity) {}
        override fun onActivityResumed(a: Activity) {}
        override fun onActivityPaused(a: Activity) {}
        override fun onActivityStopped(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
    }
    /** The D-pad key whose first press this page saw; only that one repeats. */
    private var heldDpad = KeyEvent.KEYCODE_UNKNOWN

    private val session: SlotPageSession = SlotPageSession(object : PageSurface {
        override fun render(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) =
            draw(content, cursor, busy, newPage)

        override fun dismiss() = drop()

        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {
            if (prompt != null || !alive()) return
            try {
                var mine: SlotModalDialog? = null
                // It reports late: by then another may be open.
                val over = { if (prompt === mine) prompt = null }
                mine = SlotPrompt.text(activity, title, initial, secret, hint, onClosed = over) {
                    over()
                    onDone(it)
                }
                prompt = mine
            } catch (e: Exception) {
                Log.e(TAG, "Cannot open the text entry", e)
            }
        }

        override fun failed(error: Exception) {
            Log.e(TAG, "Cannot build a page", error)
        }

        override fun onUi(block: () -> Unit) {
            if (Looper.myLooper() === Looper.getMainLooper()) block() else activity.runOnUiThread { block() }
        }

        override fun now(): Long = SystemClock.uptimeMillis()
    }, quietMs, { onClosed() }, { onBackedOut() })

    val isShowing: Boolean get() = session.isShowing
    val currentId: String? get() = session.currentId

    override fun isCurrent(page: SlotPage): Boolean = session.isCurrent(page)
    override fun open(page: SlotPage) = session.open(page)
    override fun replace(page: SlotPage) = session.replace(page)
    override fun back() = session.back()
    override fun close() = session.close()
    override fun update() = session.update()
    override var busy: Boolean
        get() = session.busy
        set(value) { session.busy = value }
    override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) =
        session.prompt(title, initial, secret, hint, onDone)

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    /** Takes the window (and a text entry over it) down; the session is not told. */
    private fun drop() {
        val open = listOfNotNull(prompt, dialog)
        prompt = null
        if (dialog != null) activity.unregisterActivityLifecycleCallbacks(watch)
        dialog = null
        view = null
        for (d in open) try {
            d.dismiss()
        } catch (e: Exception) {
            Log.w(TAG, "Cannot close a page window", e)
        }
    }

    private fun draw(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) {
        if (!alive()) {
            drop()
            // Once: what runs on backing out may try to open a page again.
            if (gone) session.close() else {
                gone = true
                session.dismissed()
            }
            return
        }
        // A key still down from the last page does not repeat on this one.
        if (newPage) heldDpad = KeyEvent.KEYCODE_UNKNOWN
        if (BuildConfig.DEBUG && newPage) content.faults().forEach { Log.w(TAG, it) }
        try {
            val open = dialog
            if (open == null) {
                val pageView = SlotPageView(activity) { row, top -> session.tap(row, top, SystemClock.uptimeMillis()) }
                lateinit var d: SlotModalDialog
                d = SlotModalDialog(activity, content.title, "") {
                    // Only the window still in use: a closed one reports late.
                    if (dialog === d) {
                        drop()
                        session.dismissed()
                    }
                }
                d.host(pageView) { key, event -> onKey(key, event) }
                dialog = d
                view = pageView
                activity.registerActivityLifecycleCallbacks(watch)
                pageView.bind(content, cursor, busy, newPage = false)
                d.show()
            } else {
                view?.bind(content, cursor, busy, newPage)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cannot show a page", e)
            drop()
            session.dismissed()
        }
    }

    /** A key as slot's menus read it; false leaves it to Android. */
    private fun onKey(key: Int, event: KeyEvent): Boolean {
        val input = when (key) {
            KeyEvent.KEYCODE_DPAD_UP -> PageInput.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> PageInput.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> PageInput.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> PageInput.RIGHT
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> PageInput.A
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> PageInput.B
            KeyEvent.KEYCODE_BUTTON_X -> PageInput.X
            KeyEvent.KEYCODE_BUTTON_Y -> PageInput.Y
            KeyEvent.KEYCODE_BUTTON_L1 -> PageInput.L1
            KeyEvent.KEYCODE_BUTTON_R1 -> PageInput.R1
            KeyEvent.KEYCODE_BUTTON_START -> PageInput.START
            else -> return false
        }
        if (event.action != KeyEvent.ACTION_DOWN) return true
        val dpad = input == PageInput.UP || input == PageInput.DOWN || input == PageInput.LEFT ||
            input == PageInput.RIGHT
        if (dpad) {
            val (held, move) = SlotSkin.repeat(heldDpad, key, event.repeatCount)
            heldDpad = held
            if (!move) return true
        } else if (event.repeatCount > 0) {
            return true
        }
        val content = session.content
        val pageView = view
        if (content != null && pageView != null && content.flowing && !session.busy) {
            // Text above or below the rows is reached before the cursor goes round.
            if (input == PageInput.UP && pageView.nudge(content, -1)) return true
            if (input == PageInput.DOWN && pageView.nudge(content, 1)) return true
            // Never act on a row that is scrolled out of sight: show it first.
            if (input == PageInput.A && pageView.reveal()) return true
        }
        session.key(input, event.eventTime)
        return true
    }

    private companion object {
        const val TAG = "SlotPage"
    }
}
