package fyi.slot.konkr.ui

import android.app.Activity
import android.view.KeyEvent
import fyi.slot.konkr.BuildConfig
import fyi.slot.konkr.SlotModalDialog
import fyi.slot.konkr.SlotLog as Log

/**
 * One window of slot pages over an Activity: `SlotPageHost(activity).open(page)`. Sub-pages replace the content of
 * the same window; see [PageNav] for moving about and [SlotPageSession] for [onBackedOut]. UI thread only. A
 * worker that finishes later should check [isShowing] (or [currentId]) before update(); open() after close()
 * opens a new window.
 */
internal class SlotPageHost(
    private val activity: Activity,
    private val onBackedOut: () -> Unit = {},
) : PageNav {
    private var dialog: SlotModalDialog? = null
    private var view: SlotPageView? = null
    /** The D-pad key whose first press this page saw; only that one repeats. */
    private var heldDpad = KeyEvent.KEYCODE_UNKNOWN

    private val session = SlotPageSession(object : PageSurface {
        override fun render(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) =
            draw(content, cursor, busy, newPage)

        override fun dismiss() {
            val d = dialog ?: return
            dialog = null
            view = null
            d.dismiss()
        }

        override fun prompt(title: String, initial: String, secret: Boolean, onDone: (String) -> Unit) =
            SlotPrompt.text(activity, title, initial, secret, onDone = onDone)

        override fun failed(error: Exception) {
            Log.e(TAG, "Cannot build a page", error)
        }
    }, { onBackedOut() })

    val isShowing: Boolean get() = session.isShowing
    val currentId: String? get() = session.currentId

    override fun open(page: SlotPage) = session.open(page)
    override fun replace(page: SlotPage) = session.replace(page)
    override fun back() = session.back()
    override fun close() = session.close()
    override fun update() = session.update()
    override var busy: Boolean
        get() = session.busy
        set(value) { session.busy = value }
    override fun prompt(title: String, initial: String, secret: Boolean, onDone: (String) -> Unit) =
        session.prompt(title, initial, secret, onDone)

    private fun draw(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) {
        if (activity.isDestroyed || activity.isFinishing) {
            session.dismissed()
            return
        }
        // A key still down from the last page does not repeat on this one.
        if (newPage) heldDpad = KeyEvent.KEYCODE_UNKNOWN
        if (BuildConfig.DEBUG && newPage) content.faults().forEach { Log.w(TAG, it) }
        try {
            val open = dialog
            if (open == null) {
                val pageView = SlotPageView(activity) { session.tap(it) }
                lateinit var d: SlotModalDialog
                d = SlotModalDialog(activity, content.title, "") {
                    // Only the window still in use: a closed one reports late.
                    if (dialog === d) {
                        dialog = null
                        view = null
                        session.dismissed()
                    }
                }
                d.host(pageView) { key, event -> onKey(key, event) }
                dialog = d
                view = pageView
                pageView.bind(content, cursor, busy, newPage = false)
                d.show()
            } else {
                view?.bind(content, cursor, busy, newPage)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cannot show a page", e)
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
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER -> PageInput.A
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> PageInput.B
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
        val nothingToChoose = session.content?.rows?.none { it.selectable } == true
        if (nothingToChoose && (input == PageInput.UP || input == PageInput.DOWN)) {
            view?.scrollLines(if (input == PageInput.DOWN) 1 else -1)
        } else {
            session.key(input)
        }
        return true
    }

    private companion object {
        const val TAG = "SlotPage"
    }
}
