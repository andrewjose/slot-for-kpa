package fyi.slot.konkr.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import fyi.slot.konkr.SlotToast
import fyi.slot.konkr.SlotUi
import java.util.Locale
import fyi.slot.konkr.SlotLog as Log

/**
 * Draws [SlotNotice] as a plate across the top of whichever slot window is in front (TOASTS.md 4.4): an
 * activity, or a dialog over it. Every app-owned window calls [attach] once; nothing is added to it until
 * there is something to say. The lower screen's panel is not a host: notices stay on the main screen.
 * Main thread only, except what arrives through SlotNotice.
 */
internal object SlotNoticeBanner {
    private const val TAG = "SlotNotice"

    private val hosts = NoticeHosts<Window, Activity>()
    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null

    private var plate: Plate? = null
    private var window: Window? = null
    /** The notice the fallback toast already said, so a window that refuses the plate says it once. */
    private var toasted: Notice? = null

    // Two runnables: cancelling the timer must never drop a change posted from another thread.
    private val changed = Runnable { render() }
    private val timer = Runnable { render() }

    /** The activity's own window. Call from onCreate, after setContentView. */
    fun attach(activity: Activity) {
        install(activity.application)
        hosts.add(activity.window, activity, dialog = false)
        render()
    }

    /** A dialog over [activity]. Call after dialog.show(). */
    fun attach(activity: Activity, dialog: Dialog) {
        val window = dialog.window ?: return
        install(activity.application)
        hosts.add(window, activity, dialog = true)
        render()
    }

    fun detach(dialog: Dialog) {
        dialog.window?.let { hosts.remove(it) }
        render()
    }

    /** For SlotKeys.afterClose: another of slot's pages is open over [activity]. */
    fun hasOtherDialog(activity: Activity, dialog: Dialog): Boolean =
        dialog.window?.let { hosts.hasOtherDialog(activity, it) } ?: false

    private fun install(application: Application) {
        if (appContext != null) return
        appContext = application
        SlotNotice.clock = { SystemClock.elapsedRealtime() }
        SlotNotice.rewrite = { SlotToast.userMessage(it) }
        SlotNotice.queue.log = { Log.w(TAG, it) }
        SlotNotice.onChange = {
            main.removeCallbacks(changed)
            main.post(changed)
        }
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                hosts.resumed(activity)
                render()
            }

            override fun onActivityPaused(activity: Activity) {
                hosts.paused(activity)
                // Posted: in a switch between two slot screens the next one resumes first.
                main.removeCallbacks(changed)
                main.post(changed)
            }

            override fun onActivityDestroyed(activity: Activity) {
                hosts.destroyed(activity)
                render()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })
    }

    private fun render() {
        main.removeCallbacks(timer)
        val front = hosts.front()
        val now = SystemClock.elapsedRealtime()
        SlotNotice.queue.setFront(front != null, now)
        val notice = SlotNotice.queue.advance(now)
        if (front == null || notice == null) {
            remove()
        } else {
            show(front, notice)
        }
        SlotNotice.queue.nextChangeAt()?.let { main.postDelayed(timer, (it - now).coerceAtLeast(1L)) }
    }

    /** Never throws into its window: one that cannot take the plate gets the old toast instead. */
    private fun show(target: Window, notice: Notice) {
        try {
            val content = target.findViewById<ViewGroup>(android.R.id.content)
            var view = plate
            // A new window, or one whose content was rebuilt.
            if (view == null || window !== target || view.parent !== content) {
                remove()
                view = Plate(target.context)
                target.addContentView(view, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
                plate = view
                window = target
            }
            view.bind(notice)
            view.bringToFront()
        } catch (error: Exception) {
            Log.w(TAG, "Couldn't draw a notice", error)
            remove()
            if (toasted !== notice) {
                toasted = notice
                appContext?.let { SlotToast.fallback(it, "${notice.title}\n${notice.hint}".trim()) }
            }
        }
    }

    private fun remove() {
        val view = plate ?: return
        plate = null
        window = null
        view.stop()
        try {
            (view.parent as? ViewGroup)?.removeView(view)
        } catch (error: Exception) {
            Log.w(TAG, "Couldn't remove a notice", error)
        }
    }

    /** The look of the in-game "State Saved" plate, on the 480-high canvas. Takes no touch and no focus. */
    private class Plate(context: Context) : LinearLayout(context) {
        private fun px(canvas: Int) = SlotUi.menuPixel(context, canvas)

        private val mark = View(context).apply { setBackgroundColor(SlotUi.ink) }
        private val title = line(16, SlotUi.ink)
        private val hint = line(14, SlotUi.muted)
        private var pulse: ObjectAnimator? = null

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = px(40)
            setPadding(px(32), px(6), px(32), px(6))
            setBackgroundColor(Color.argb(184, 0, 0, 0))
            val first = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
            }
            first.addView(mark, LayoutParams(px(8), px(8)).apply { rightMargin = px(10) })
            first.addView(title, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(first, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(hint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(3)
            })
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        private fun line(size: Int, color: Int) = TextView(context).apply {
            typeface = SlotUi.font(context)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size).toFloat())
            letterSpacing = .09f
            includeFontPadding = false
            setTextColor(color)
            gravity = Gravity.CENTER
            // New texts are one line each; the older long ones wrap until they are rewritten.
            maxLines = 6
        }

        fun bind(notice: Notice) {
            write(title, notice.title)
            write(hint, notice.hint)
            hint.visibility = if (notice.hint.isEmpty()) View.GONE else View.VISIBLE
            val busy = notice.kind == NoticeKind.PROGRESS
            mark.visibility = if (busy) View.VISIBLE else View.GONE
            if (!busy) stop() else if (pulse == null) {
                pulse = ObjectAnimator.ofFloat(mark, View.ALPHA, 1f, .15f).apply {
                    duration = 600L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }
        }

        private fun write(view: TextView, text: String) {
            val upper = text.uppercase(Locale.ROOT)
            if (view.text.toString() == upper) return
            view.contentDescription = text
            view.text = upper
        }

        fun stop() {
            pulse?.cancel()
            pulse = null
        }
    }
}
