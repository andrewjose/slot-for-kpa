package fyi.slot.konkr

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The AYN Thor's lower screen while a game plays: touch buttons for what the
 * hotkeys do (save and load state, rewind and fast forward while held,
 * screenshot, screen size, shader, the Screen page, the game menu). Andrew,
 * 2026-11-28.
 *
 * Only on a Thor (its model or device name says so) with a second display
 * Android offers for presentations, so an HDMI screen on another handheld
 * never gets buttons. The panel's window never takes key focus: the
 * handheld's buttons keep going to the game.
 *
 * Each button sends its number in the native TOUCH_ACTIONS list.
 */
class LowerScreenPanel(private val activity: MainActivity) {
    private var shown: Presentation? = null
    private var failed = false
    /** Fast Forward / Rewind held down now: released if the panel goes
     *  away mid-press (pause, dismissal), which never sends ACTION_UP. */
    private val held = mutableSetOf<Int>()

    private val thor: Boolean by lazy {
        listOf(Build.MODEL, Build.DEVICE, Build.PRODUCT)
            .any { it.orEmpty().contains("thor", ignoreCase = true) }
    }

    /** Show the panel while a game plays, hide it otherwise. Main thread. */
    fun update(playing: Boolean) {
        if (!thor || failed) return
        if (playing && shown == null) show() else if (!playing) hide()
    }

    fun hide() {
        releaseHeld()
        val panel = shown ?: return
        shown = null
        try { panel.dismiss() } catch (_: Exception) {}
    }

    private fun releaseHeld() {
        for (action in held) activity.nativeTouchAction(action, false)
        held.clear()
    }

    private fun lowerDisplay(): Display? {
        val displays = activity.getSystemService(DisplayManager::class.java)
            ?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION) ?: return null
        return displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
    }

    private fun show() {
        val display = lowerDisplay() ?: return
        try {
            val panel = Panel(activity, display)
            panel.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            panel.setOnDismissListener {
                releaseHeld()
                if (shown === panel) shown = null
            }
            panel.show()
            shown = panel
        } catch (e: Exception) {
            // A display that refuses a window (gone, or not ours): stop trying.
            Log.w("SlotLowerScreen", "Lower screen unavailable", e)
            failed = true
        }
    }

    private inner class Panel(context: Context, display: Display) : Presentation(context, display) {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(build())
        }

        private fun build(): View {
            val grid = GridLayout(context).apply {
                columnCount = 4
                rowCount = 3
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setBackgroundColor(Color.rgb(14, 14, 18))
            }
            for ((label, action, hold) in BUTTONS) {
                grid.addView(button(label, action, hold), GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED, 1f),
                    GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                    width = 0
                    height = 0
                    setMargins(dp(5), dp(5), dp(5), dp(5))
                })
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.rgb(14, 14, 18))
                addView(grid, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT))
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        private fun button(label: String, action: Int, hold: Boolean): View {
            val idle = rounded(Color.rgb(36, 38, 46))
            val down = rounded(Color.rgb(127, 184, 255))
            return TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.04f
                setTextColor(Color.rgb(232, 234, 240))
                background = idle
                if (action < 0) {
                    visibility = View.INVISIBLE
                    return@apply
                }
                setOnTouchListener { view, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            view.background = down
                            (view as TextView).setTextColor(Color.rgb(14, 14, 18))
                            activity.nativeTouchAction(action, true)
                            if (hold) held.add(action) else activity.nativeTouchAction(action, false)
                            view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            view.background = idle
                            (view as TextView).setTextColor(Color.rgb(232, 234, 240))
                            if (hold && held.remove(action)) activity.nativeTouchAction(action, false)
                        }
                    }
                    true
                }
            }
        }

        private fun rounded(colour: Int) = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(colour)
        }

        private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
    }

    private companion object {
        /** Label, native action number (TOUCH_ACTIONS; -1 = empty cell), held. */
        val BUTTONS = listOf(
            Triple("Save State", 0, false), Triple("Load State", 1, false),
            Triple("Screenshot", 4, false), Triple("Game Menu", 10, false),
            Triple("◀◀ Rewind", 3, true), Triple("Fast Fwd ▶▶", 2, true),
            Triple("Screen", 9, false), Triple("", -1, false),
            Triple("Size −", 5, false), Triple("Size +", 6, false),
            Triple("◀ Shader", 7, false), Triple("Shader ▶", 8, false),
        )
    }
}
