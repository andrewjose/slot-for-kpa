package fyi.slot.konkr

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * The AYN Thor's lower screen while a game plays (Andrew, 2026-11-28). A
 * status bar (clock, battery; tap the battery for its percentage), then one
 * of these, picked from the tabs and remembered:
 *
 *  - Buttons: what the hotkeys do (save / load state, rewind and fast
 *    forward while held, screenshot, screen size, shader, the Screen page,
 *    the game menu).
 *  - Trackball: the screen as a mouse for games that take one (SNES Mouse,
 *    PlayStation Mouse, ...).
 *  - Light Gun: aim and shoot at the picture (Zapper, Super Scope, Menacer,
 *    GunCon, ...); off the picture reloads.
 *
 * Only on a Thor (its model or device name says so) with a second display
 * Android offers for presentations, so an HDMI screen on another handheld
 * never gets the panel. The panel's window never takes key focus: the
 * handheld's buttons keep going to the game.
 */
class LowerScreenPanel(private val activity: MainActivity) {
    private var shown: Panel? = null
    /** When the lower screen last refused the panel: tried again 30 s later. */
    private var failedAt = 0L
    /** Fast Forward / Rewind held down now: released if the panel goes
     *  away mid-press (pause, dismissal), which never sends ACTION_UP. */
    private val held = mutableSetOf<Int>()

    private val prefs by lazy { activity.getSharedPreferences("lower_screen", Context.MODE_PRIVATE) }

    /** Screen Timeout: the panel holds the Thor's screens awake only while the
     *  main window does (MainActivity.holdScreenAwake). */
    fun keepAwake(on: Boolean) {
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        keepAwake = on
        shown?.window?.let { if (on) it.addFlags(flag) else it.clearFlags(flag) }
    }
    private var keepAwake = true

    /** Whether this is a Thor: other devices never poll the panel (review 2026-11-30). */
    val onThor: Boolean get() = thor

    private val thor: Boolean by lazy {
        listOf(Build.MODEL, Build.DEVICE, Build.PRODUCT)
            .any { it.orEmpty().contains("thor", ignoreCase = true) }
    }

    /** Show the panel while a game plays, hide it otherwise. Main thread. */
    fun update(playing: Boolean) {
        if (!thor) return
        if (playing && shown == null) {
            if (failedAt != 0L && android.os.SystemClock.elapsedRealtime() - failedAt < 30_000L) return
            show()
        } else if (!playing && shown != null) hide()
    }

    fun hide() {
        val panel = shown ?: return
        releaseHeld()
        activity.nativePointerMode(POINTER_NONE)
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
        var made: Panel? = null
        try {
            val panel = Panel(activity, display)
            made = panel
            panel.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            if (keepAwake) panel.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            panel.setOnDismissListener {
                releaseHeld()
                panel.stop()
                activity.nativePointerMode(POINTER_NONE)
                if (shown === panel) shown = null
            }
            panel.show()
            shown = panel
        } catch (e: Exception) {
            // A display that refuses a window (gone, or mid-change): stop the
            // half-made panel's ticker, and try again in a while.
            Log.w("SlotLowerScreen", "Lower screen unavailable", e)
            made?.stop()
            activity.nativePointerMode(POINTER_NONE)
            failedAt = android.os.SystemClock.elapsedRealtime()
        }
    }

    private inner class Panel(context: Context, display: Display) : Presentation(context, display) {
        private val ticker = Handler(Looper.getMainLooper())
        private var running = false
        private val tabs = mutableListOf<TextView>()
        private lateinit var content: FrameLayout
        private lateinit var clock: TextView
        private lateinit var battery: BatteryView
        /** Buttons to start with. Trackball and Light Gun unplug the game's
         *  pad, so they are never picked for you: tap them in the game that
         *  needs them. (A mode saved by 3.0.12 and earlier is ignored.) */
        private var mode = MODE_BUTTONS
        /** What the game takes (nativePointerAvailable). */
        private var available = 0

        // Touching the lower screen counts as input for Screen Timeout.
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && activity.noteInput()) return true
            return super.dispatchTouchEvent(ev)
        }

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(build())
            running = true
            tick()
        }

        fun stop() {
            running = false
            ticker.removeCallbacksAndMessages(null)
        }

        /** The status bar and the tabs' availability, twice a second. */
        private fun tick() {
            if (!running) return
            clock.text = DateFormat.getTimeFormat(context).format(java.util.Date())
            readBattery()
            val now = activity.nativePointerAvailable()
            if (now != available) {
                available = now
                styleTabs()
                // A Trackball or Light Gun the game doesn't take: Buttons.
                // Neither comes back by itself (Andrew, 2026-11-29: the
                // remembered Trackball unplugged the pad in every SNES game).
                if (!modeAvailable(mode)) select(MODE_BUTTONS, remember = false)
            }
            ticker.postDelayed({ tick() }, 500)
        }

        private fun readBattery() {
            val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
            val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            if (level < 0 || scale <= 0) return
            battery.set(level * 100 / scale, plugged, prefs.getBoolean(KEY_PERCENT, true))
        }

        private fun modeAvailable(m: Int) = when (m) {
            MODE_TRACKBALL -> available and 1 != 0
            MODE_GUN -> available and 2 != 0
            else -> true
        }

        private fun build(): View {
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(BG)
            }
            root.addView(statusBar(), LinearLayout.LayoutParams(MATCH, dp(30)))
            root.addView(tabRow(), LinearLayout.LayoutParams(MATCH, dp(40)).apply {
                setMargins(dp(10), 0, dp(10), dp(4))
            })
            content = FrameLayout(context)
            root.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
            select(mode, remember = false)
            return root
        }

        private fun statusBar(): View {
            val bar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), 0, dp(14), 0)
            }
            clock = label("", 13f, TEXT).apply { typeface = Typeface.DEFAULT_BOLD }
            bar.addView(clock, LinearLayout.LayoutParams(0, WRAP, 1f))
            battery = BatteryView(context).apply {
                setOnClickListener {
                    val percent = !prefs.getBoolean(KEY_PERCENT, true)
                    prefs.edit().putBoolean(KEY_PERCENT, percent).apply()
                    readBattery()
                }
            }
            bar.addView(battery, LinearLayout.LayoutParams(WRAP, MATCH))
            return bar
        }

        private fun tabRow(): View {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                background = rounded(TAB_BG, 10)
                setPadding(dp(3), dp(3), dp(3), dp(3))
            }
            for ((index, name) in MODES.withIndex()) {
                val tab = label(name, 13f, TEXT).apply {
                    gravity = Gravity.CENTER
                    typeface = Typeface.DEFAULT_BOLD
                    setOnClickListener {
                        if (modeAvailable(index)) select(index, remember = true)
                        else Toast.makeText(context,
                            if (index == MODE_GUN) "This game takes no light gun"
                            else "This game takes no mouse", Toast.LENGTH_SHORT).show()
                    }
                }
                tabs.add(tab)
                row.addView(tab, LinearLayout.LayoutParams(0, MATCH, 1f))
            }
            return row
        }

        private fun styleTabs() {
            for ((index, tab) in tabs.withIndex()) {
                val on = index == mode
                tab.background = if (on) rounded(ACCENT, 8) else null
                tab.setTextColor(when {
                    on -> BG
                    modeAvailable(index) -> TEXT
                    else -> DIM
                })
            }
        }

        private fun select(m: Int, remember: Boolean) {
            mode = m
            releaseHeld()
            activity.nativePointerMode(when (m) {
                MODE_TRACKBALL -> POINTER_MOUSE
                MODE_GUN -> POINTER_GUN
                else -> POINTER_NONE
            })
            activity.nativePointerButtons(0)
            content.removeAllViews()
            content.addView(when (m) {
                MODE_TRACKBALL -> trackball()
                MODE_GUN -> lightGun()
                else -> buttons()
            }, FrameLayout.LayoutParams(MATCH, MATCH))
            styleTabs()
        }

        // ---- Buttons ----

        private fun buttons(): View {
            val grid = GridLayout(context).apply {
                columnCount = 4
                rowCount = 3
                setPadding(dp(6), dp(2), dp(6), dp(8))
            }
            for ((label, action, hold) in BUTTONS) {
                grid.addView(actionButton(label, action, hold), GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED, 1f),
                    GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                    width = 0
                    height = 0
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                })
            }
            return grid
        }

        private fun actionButton(label: String, action: Int, hold: Boolean): View =
            pressable(label, invisible = action < 0, onDown = {
                activity.nativeTouchAction(action, true)
                if (hold) held.add(action) else activity.nativeTouchAction(action, false)
            }, onUp = {
                if (hold && held.remove(action)) activity.nativeTouchAction(action, false)
            })

        /** A rounded button lit while pressed. */
        @SuppressLint("ClickableViewAccessibility")
        private fun pressable(label: String, invisible: Boolean = false,
                              onDown: () -> Unit, onUp: () -> Unit): View {
            val idle = rounded(BUTTON, 12)
            val down = rounded(ACCENT, 12)
            return label(label, 15f, TEXT).apply {
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.04f
                background = idle
                if (invisible) {
                    visibility = View.INVISIBLE
                    return@apply
                }
                setOnTouchListener { view, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            view.background = down
                            (view as TextView).setTextColor(BG)
                            onDown()
                            view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            view.background = idle
                            (view as TextView).setTextColor(TEXT)
                            onUp()
                        }
                    }
                    true
                }
            }
        }

        // ---- Trackball and Light Gun ----

        /** Mouse buttons and gun buttons held now (native Pointer bits). */
        private var pointerButtons = 0

        private fun setPointerButton(bit: Int, down: Boolean) {
            pointerButtons = if (down) pointerButtons or bit else pointerButtons and bit.inv()
            activity.nativePointerButtons(pointerButtons)
        }

        private fun trackball(): View = column(TrackballView(context),
            "Left" to PTR_TRIGGER, "Right" to PTR_AUX_A)

        private fun lightGun(): View = column(GunView(context),
            "Reload" to PTR_RELOAD, "A" to PTR_AUX_A, "B" to PTR_AUX_B, "Start" to PTR_START)

        /** A touch area, a row of held buttons under it. */
        private fun column(area: View, vararg keys: Pair<String, Int>): View {
            pointerButtons = 0
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(2), dp(10), dp(8))
            }
            col.addView(area, LinearLayout.LayoutParams(MATCH, 0, 1f))
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for ((name, bit) in keys) {
                row.addView(pressable(name, onDown = { setPointerButton(bit, true) },
                    onUp = { setPointerButton(bit, false) }),
                    LinearLayout.LayoutParams(0, MATCH, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
            }
            col.addView(row, LinearLayout.LayoutParams(MATCH, dp(52)).apply { topMargin = dp(8) })
            return col
        }

        /** Drag to move the mouse; a flick keeps it rolling like a
         *  trackball; a quick tap clicks. */
        @SuppressLint("ViewConstructor")
        private inner class TrackballView(context: Context) : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            private var lastX = 0f
            private var lastY = 0f
            private var downAt = 0L
            private var travelled = 0f
            private var vx = 0f
            private var vy = 0f
            private var lastMoveAt = 0L
            private var restX = 0f
            private var restY = 0f
            private val unit = resources.displayMetrics.density / 2f

            private val roll = object : Runnable {
                override fun run() {
                    if (kotlin.math.abs(vx) < 0.3f && kotlin.math.abs(vy) < 0.3f) return
                    move(vx, vy)
                    vx *= 0.9f
                    vy *= 0.9f
                    postOnAnimation(this)
                }
            }

            /** Pixels to mouse units, carrying the fractions. */
            private fun move(dx: Float, dy: Float) {
                restX += dx / unit
                restY += dy / unit
                val ix = restX.toInt()
                val iy = restY.toInt()
                restX -= ix
                restY -= iy
                if (ix != 0 || iy != 0) activity.nativePointerMotion(ix, iy)
            }

            override fun onDraw(canvas: Canvas) {
                paint.style = Paint.Style.FILL
                paint.color = BUTTON
                val r = dp(18).toFloat()
                canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, paint)
                paint.color = DIM
                val step = dp(28).toFloat()
                var y = step / 2
                while (y < height) {
                    var x = step / 2
                    while (x < width) { canvas.drawCircle(x, y, dp(2).toFloat(), paint); x += step }
                    y += step
                }
                paint.color = TEXT
                paint.textSize = dp(13).toFloat()
                paint.textAlign = Paint.Align.CENTER
                canvas.drawText("Drag to move · tap to click", width / 2f, height - dp(14).toFloat(), paint)
            }

            override fun onDetachedFromWindow() {
                removeCallbacks(roll)
                super.onDetachedFromWindow()
            }

            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        removeCallbacks(roll)
                        vx = 0f; vy = 0f
                        lastX = event.x; lastY = event.y
                        downAt = event.eventTime
                        lastMoveAt = event.eventTime
                        travelled = 0f
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        lastX = event.x; lastY = event.y
                        travelled += kotlin.math.abs(dx) + kotlin.math.abs(dy)
                        val dt = (event.eventTime - lastMoveAt).coerceAtLeast(1)
                        lastMoveAt = event.eventTime
                        // Speed per 16 ms frame, for the roll after a flick.
                        vx = dx * 16f / dt
                        vy = dy * 16f / dt
                        move(dx, dy)
                    }
                    MotionEvent.ACTION_UP -> {
                        val tap = event.eventTime - downAt < 250 && travelled < dp(12)
                        if (tap) {
                            setPointerButton(PTR_TRIGGER, true)
                            postDelayed({ setPointerButton(PTR_TRIGGER, false) }, 80)
                        } else if (event.eventTime - lastMoveAt < 60) {
                            postOnAnimation(roll)
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> removeCallbacks(roll)
                }
                return true
            }
        }

        /** The game's picture as a target: touch it to aim and pull the
         *  trigger; touch outside it to shoot off-screen (a reload). */
        @SuppressLint("ViewConstructor")
        private inner class GunView(context: Context) : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val target = RectF()
            private var aimX = -1f
            private var aimY = -1f

            private fun layoutTarget() {
                val aspect = ((available shr 8) / 1000f).takeIf { it > 0.2f } ?: (4f / 3f)
                var w = width.toFloat()
                var h = w / aspect
                if (h > height) { h = height.toFloat(); w = h * aspect }
                val left = (width - w) / 2
                val top = (height - h) / 2
                target.set(left, top, left + w, top + h)
            }

            override fun onDraw(canvas: Canvas) {
                layoutTarget()
                paint.style = Paint.Style.FILL
                paint.color = BUTTON
                canvas.drawRoundRect(target, dp(6).toFloat(), dp(6).toFloat(), paint)
                paint.color = TEXT
                paint.textSize = dp(13).toFloat()
                paint.textAlign = Paint.Align.CENTER
                if (aimX < 0) {
                    canvas.drawText("Touch where you aim on the top screen", target.centerX(),
                        target.centerY(), paint)
                    canvas.drawText("Outside the box: off-screen (reload)", target.centerX(),
                        target.centerY() + dp(20), paint)
                    return
                }
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(2).toFloat()
                paint.color = ACCENT
                val r = dp(14).toFloat()
                canvas.drawCircle(aimX, aimY, r, paint)
                canvas.drawLine(aimX - r * 1.6f, aimY, aimX + r * 1.6f, aimY, paint)
                canvas.drawLine(aimX, aimY - r * 1.6f, aimX, aimY + r * 1.6f, paint)
            }

            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(event: MotionEvent): Boolean {
                layoutTarget()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        aim(event.x, event.y)
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                            setPointerButton(PTR_TRIGGER, true)
                            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> setPointerButton(PTR_TRIGGER, false)
                }
                invalidate()
                return true
            }

            private fun aim(x: Float, y: Float) {
                aimX = x; aimY = y
                val offscreen = !target.contains(x, y)
                val nx = ((x - target.left) / target.width()).coerceIn(0f, 1f)
                val ny = ((y - target.top) / target.height()).coerceIn(0f, 1f)
                activity.nativePointerAim((nx * 65534 - 32767).toInt(), (ny * 65534 - 32767).toInt(), offscreen)
            }
        }

        // ---- Bits ----

        private fun label(text: String, size: Float, colour: Int) = TextView(context).apply {
            this.text = text
            textSize = size
            setTextColor(colour)
        }

        private fun rounded(colour: Int, radius: Int) = GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(colour)
        }

        private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
    }

    /** A battery like the status bar's: outline, fill, the bolt while
     *  charging, then its percentage if wanted. */
    private class BatteryView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var percent = -1
        private var charging = false
        private var showPercent = true
        private val density = context.resources.displayMetrics.density

        fun set(percent: Int, charging: Boolean, showPercent: Boolean) {
            if (percent == this.percent && charging == this.charging && showPercent == this.showPercent) return
            val relayout = showPercent != this.showPercent
            this.percent = percent
            this.charging = charging
            this.showPercent = showPercent
            if (relayout) requestLayout()
            invalidate()
        }

        private fun text() = if (charging) "⚡ $percent%" else "$percent%"

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            paint.textSize = 13 * density
            val textW = if (showPercent) paint.measureText(text()) + 6 * density else 0f
            setMeasuredDimension((textW + 26 * density).toInt(),
                View.MeasureSpec.getSize(heightMeasureSpec))
        }

        override fun onDraw(canvas: Canvas) {
            if (percent < 0) return
            val cy = height / 2f
            val w = 22 * density
            val h = 11 * density
            val left = width - w - 2 * density
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f * density
            paint.color = TEXT
            canvas.drawRoundRect(RectF(left, cy - h / 2, left + w, cy + h / 2), 2 * density, 2 * density, paint)
            paint.style = Paint.Style.FILL
            canvas.drawRect(left + w, cy - h / 5, left + w + 2 * density, cy + h / 5, paint)
            paint.color = if (percent <= 15 && !charging) Color.rgb(255, 99, 88) else TEXT
            val inner = (w - 4 * density) * percent.coerceIn(0, 100) / 100f
            canvas.drawRect(left + 2 * density, cy - h / 2 + 2 * density,
                left + 2 * density + inner, cy + h / 2 - 2 * density, paint)
            if (!showPercent) return
            paint.color = TEXT
            paint.textSize = 13 * density
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.textAlign = Paint.Align.RIGHT
            canvas.drawText(text(), left - 6 * density, cy + 4.5f * density, paint)
        }
    }

    private companion object {
        const val KEY_MODE = "mode"
        const val KEY_PERCENT = "battery_percent"
        const val MODE_BUTTONS = 0
        const val MODE_TRACKBALL = 1
        const val MODE_GUN = 2
        val MODES = listOf("Buttons", "Trackball", "Light Gun")

        /** Native pointer_input modes. */
        const val POINTER_NONE = 0
        const val POINTER_MOUSE = 1
        const val POINTER_GUN = 2
        /** slot_retro::Pointer bits. */
        const val PTR_TRIGGER = 1
        const val PTR_AUX_A = 2
        const val PTR_AUX_B = 4
        const val PTR_START = 8
        const val PTR_RELOAD = 16

        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        val BG = Color.rgb(14, 14, 18)
        val TAB_BG = Color.rgb(28, 30, 38)
        val BUTTON = Color.rgb(36, 38, 46)
        val ACCENT = Color.rgb(127, 184, 255)
        val TEXT = Color.rgb(232, 234, 240)
        val DIM = Color.rgb(110, 114, 128)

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
