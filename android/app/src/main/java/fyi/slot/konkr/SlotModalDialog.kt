package fyi.slot.konkr

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.WindowInsets
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import fyi.slot.konkr.ui.SlotNoticeBanner
import fyi.slot.konkr.ui.SlotSkin

/**
 * Single native-Slot-style confirmation / form surface for application-owned
 * dialogs. A vertical selected-row list, authentic font and controller legend
 * match Slot's menus. Android-owned permission and IME screens stay native.
 *
 * B cancels; D-pad up/down navigates all fields/actions (held, it repeats); A selects
 * (or edits a field).
 * Sensitive confirmations default to the first, caller-provided safe action.
 */
internal class SlotModalDialog(
    private val activity: Activity,
    title: String,
    message: String,
    /** 3.0.20: lines of the message shown (5 by default; a screen that must explain more asks for more). */
    private val messageLines: Int = 5,
    /**
     * 3.0.20 (U5): the rows scroll together with the message and cards (a screen with cards and many rows still
     * reaches every row on the 480-unit canvas; the focused row is scrolled into view).
     */
    private val scrollButtons: Boolean = false,
    private val onDismiss: () -> Unit = {},
) {
    private val isRaLogin = title.equals("RETROACHIEVEMENTS", ignoreCase = true)
    private val isRaSignOut = title.equals("SIGN OUT", ignoreCase = true)
    private var busy = false
    private val native = SlotUi.NATIVE_SKIN
    /** The D-pad key whose first press this page saw; only that one repeats. */
    private var heldDpad = KeyEvent.KEYCODE_UNKNOWN
    private val buttons = ArrayList<TextView>()

    /** 3.0.20 (H/I): clickable cards in the scrolling body (a picture and a few lines); A or a tap runs them. */
    private val cards = ArrayList<View>()
    private val secretFields = ArrayList<EditText>()
    private val fields = ArrayList<EditText>()
    private val dialog = object : Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {
        /** Closing: its window still takes the keys while it fades out,
         *  so an A pressed right after B reached it and was lost; they go
         *  to slot. instead (upstream f9fcb30c). */
        private var closing = false

        override fun dismiss() {
            closing = true
            super.dismiss()
        }

        override fun onStart() {
            super.onStart()
            closing = false
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (closing) return SlotKeys.afterClose(activity, this, event)
            // Controller keys as the shelf reads them (Settings > Controls),
            // so a swapped A / B works here too (upstream #123).
            val keyCode = SlotKeys.menuCode(event)
            if (keyCode == SlotKeys.NONE) return true
            pageKeys?.let { return it(keyCode, event) || super.dispatchKeyEvent(event) }
            when (keyCode) {
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> {
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        event.repeatCount == 0 && !busy) {
                        // B while typing closes the keyboard only: the page
                        // and its text stay (Siham 2026-11-09).
                        val imeShown = window?.decorView?.rootWindowInsets
                            ?.isVisible(WindowInsets.Type.ime()) == true
                        val focus = currentFocus
                        if (imeShown && focus is EditText) {
                            (activity.getSystemService(Context.INPUT_METHOD_SERVICE)
                                as? InputMethodManager)?.hideSoftInputFromWindow(focus.windowToken, 0)
                        } else dismiss()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN && !busy) {
                        val (held, move) = SlotSkin.repeat(heldDpad, keyCode, event.repeatCount)
                        heldDpad = held
                        if (move) moveFocus(if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    // Preserve editing/cursor semantics when IME has focus.
                    // Elsewhere they do nothing, as on the shelf's row pages.
                    if (currentFocus is EditText) return super.dispatchKeyEvent(event)
                    return true
                }
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER -> {
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        event.repeatCount == 0 && !busy) {
                        val focus = currentFocus
                        if (focus is EditText) {
                            focus.requestFocus()
                            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE)
                                as? InputMethodManager
                            imm?.showSoftInput(focus, InputMethodManager.SHOW_IMPLICIT)
                        } else {
                            if (focus != null && focus in cards && focus.isEnabled) focus.performClick()
                            else (focus as? TextView)?.takeIf { it in buttons && it.isEnabled }
                                ?.performClick()
                        }
                    }
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }
    }
    private val root = SlotBarLayout(activity,
        selected = { dialog.currentFocus?.takeIf { native && (it in buttons || it in cards) } },
        inset = { if (it in cards) 0 else SlotUi.menuPixel(activity, SlotSkin.BAR_INSET) },
        viewport = { scroll },
    ).apply {
        // The new skin has no side padding: the bar is the page's full width.
        if (!native) setPadding(SlotUi.menuPixel(activity, 32), SlotUi.menuPixel(activity, 33),
            SlotUi.menuPixel(activity, 32), dp(9))
        else setPadding(0, SlotUi.menuPixel(activity, SlotSkin.HEADING_Y), 0, 0)
        setBackgroundColor(SlotUi.menuBackground)
    }
    private val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        // The RA heading image contains a ~16 logical-pixel transparent
        // gutter; its first visible letter begins at x=32+16. Native Slot
        // menu entries begin 5 pixels after the title's visible ink.
        // Match the account dashboard: text and inputs begin at x=53.
        // Keep the smaller trailing inset to preserve input-field width.
        val inset = if (isRaLogin) {
            SlotUi.menuPixel(activity, 16) + SlotUi.menuEntryInset(activity)
        } else if (isRaSignOut) {
            SlotUi.dp(activity, 12)
        } else {
            SlotUi.menuEntryInset(activity)
        }
        // New skin: text starts where the rows' letters do.
        if (native) setPadding(SlotUi.menuPixel(activity, SlotSkin.TEXT_X), 0,
            SlotUi.menuPixel(activity, SlotSkin.ROW_X), 0)
        else setPadding(inset, 0, if (isRaLogin) SlotUi.menuEntryInset(activity) else inset, 0)
    }
    private val scroll = ScrollView(activity).apply {
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        isFillViewport = false
    }
    private val actions = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val errorText = SlotUi.label(activity, "", 12f, SlotUi.error, upper = false).apply {
        visibility = View.GONE
        setPadding(0, dp(8), 0, 0)
    }

    private fun focusTargets(): List<View> =
        (fields + cards + buttons).filter { it.isEnabled && it.visibility == View.VISIBLE }

    private fun moveFocus(delta: Int) {
        val items = focusTargets()
        if (items.isEmpty()) return
        val active = items.indexOf(dialog.currentFocus)
        val next = if (active < 0) 0
            else (active + delta + items.size) % items.size
        items[next].requestFocus()
        // E3: back on the first row of a scrolling screen: show the headline above it again.
        if (scrollButtons && next == 0) scroll.post { scroll.smoothScrollTo(0, 0) }
    }

    init {
        root.addView(SlotUi.menuHeading(activity, title),
            LinearLayout.LayoutParams(-1, SlotUi.menuPixel(activity, 32)).apply {
                if (native) {
                    leftMargin = SlotUi.menuPixel(activity, SlotSkin.HEADING_X)
                    rightMargin = SlotUi.menuPixel(activity, SlotSkin.ROW_X)
                }
            })
        root.addView(View(activity), LinearLayout.LayoutParams(-1,
            SlotUi.menuPixel(activity, if (isRaLogin) 9 else 19)))
        if (message.isNotBlank()) {
            body.addView(SlotUi.label(activity, message, 15f, SlotUi.muted,
                upper = false).apply {
                setPadding(0, 0, 0, dp(14))
                maxLines = if (isRaLogin) 1 else messageLines
            })
        }
        body.addView(errorText)
        // Rows that scroll sit beside the body, not in it: the body is inset, rows are not.
        val column: LinearLayout = if (native) LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(body, LinearLayout.LayoutParams(-1, -2))
        } else body
        scroll.addView(column, android.widget.FrameLayout.LayoutParams(-1, -2))
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> root.invalidate() }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        if (scrollButtons) column.addView(actions, LinearLayout.LayoutParams(-1, -2))
        else root.addView(actions, LinearLayout.LayoutParams(-1, -2))
        val legend = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            // New skin: the keycaps' top is at y=427, as on the shelf.
            gravity = if (native) Gravity.CENTER_HORIZONTAL or Gravity.TOP else Gravity.CENTER
        }
        legend.addView(SlotUi.nativeHint(activity, "A", "SELECT"))
        legend.addView(SlotUi.nativeHint(activity, "B", "BACK"),
            LinearLayout.LayoutParams(-2, -2).apply {
                leftMargin = if (native) SlotUi.menuPixel(activity, SlotSkin.LEGEND_GAP) else dp(35)
            })
        root.addView(legend, LinearLayout.LayoutParams(-1,
            SlotUi.menuPixel(activity, SlotSkin.LEGEND_HEIGHT)))
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            SlotNoticeBanner.detach(dialog)
            secretFields.forEach { it.text.clear() }
            onDismiss()
        }
    }

    /** Set by [host]: the hosted page reads the keys in place of this dialog's rows. */
    private var pageKeys: ((Int, KeyEvent) -> Boolean)? = null

    /**
     * SPEC 4.3: the window shows `page` alone (a SlotPageView) and hands it the keys, already read as the shelf
     * reads them; a key [keys] returns false for stays Android's. Call before [show], with none of the add*
     * functions.
     */
    fun host(page: View, keys: (Int, KeyEvent) -> Boolean) {
        root.removeAllViews()
        root.setPadding(0, 0, 0, 0)
        root.addView(page, LinearLayout.LayoutParams(-1, -1))
        pageKeys = keys
    }

    fun addInput(label: String, hint: String, password: Boolean = false): EditText {
        // Fixed logical pixels are essential on the 960x640 KONKR:
        // high OEM density formerly made two 48dp fields overflow the RA
        // viewport until the first D-pad focus movement scrolled it.
        val labelHeight = if (isRaLogin) SlotUi.menuPixel(activity, 22) else dp(27)
        val fieldHeight = if (isRaLogin) SlotUi.menuPixel(activity, 45) else dp(48)
        val fieldGap = if (isRaLogin) SlotUi.menuPixel(activity, 16) else dp(10)
        body.addView(SlotUi.label(activity, label, 13f, SlotUi.muted),
            LinearLayout.LayoutParams(-1, labelHeight).apply {
                topMargin = if (isRaLogin) SlotUi.menuPixel(activity, 3) else dp(4)
                // Give USERNAME/PASSWORD visible breathing room above the box.
                // The compact 960x640 RA viewport still fits without scrolling.
                if (isRaLogin) bottomMargin = SlotUi.menuPixel(activity, 7)
            })
        val field = SlotUi.field(activity, hint, password)
        if (isRaLogin) {
            // The box is 45 canvas pixels: Android's 48dp minimum and 10dp
            // insets outgrew it on the KONKR and cut the text's top off.
            val side = SlotUi.menuPixel(activity, 13)
            field.setPadding(side, 0, side, 0)
            field.minHeight = 0
            field.minimumHeight = 0
            field.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            field.includeFontPadding = false
        }
        field.contentDescription = label
        body.addView(field, LinearLayout.LayoutParams(-1, fieldHeight).apply {
            bottomMargin = fieldGap
        })
        fields.add(field)
        if (password) secretFields.add(field)
        body.removeView(errorText)
        body.addView(errorText)
        return field
    }

    fun addButton(label: String, onClick: () -> Unit): TextView {
        val button = if (native) nativeRow(label) else plainRow(label)
        button.apply {
            isFocusable = true
            isClickable = true
            contentDescription = label
            setOnClickListener { if (!busy) onClick() }
        }
        actions.addView(button, LinearLayout.LayoutParams(-1,
            SlotUi.menuPixel(activity, SlotSkin.ROW_PITCH)))
        buttons.add(button)
        return button
    }

    /** A row in the shelf's own face, full ink; the page's bar shows the selection. */
    private fun nativeRow(label: String): TextView = SlotFaceText(activity).apply {
        text = label.uppercase(java.util.Locale.ROOT)
        textSize = 16f
        faceX = SlotUi.menuPixel(activity, SlotSkin.ROW_X)
        faceTop = SlotUi.menuPixel(activity, SlotSkin.ROW_TEXT_TOP)
        setPadding(SlotUi.menuPixel(activity, SlotSkin.TEXT_X), 0,
            SlotUi.menuPixel(activity, SlotSkin.ROW_X), 0)
        setOnFocusChangeListener { _, _ -> root.invalidate() }
    }

    private fun plainRow(label: String): TextView =
        SlotUi.label(activity, label, 16f, SlotUi.muted).apply {
            gravity = Gravity.CENTER_VERTICAL
            val inset = if (isRaLogin) {
                SlotUi.menuPixel(activity, 16) + SlotUi.menuEntryInset(activity)
            } else if (isRaSignOut) {
                SlotUi.dp(activity, 12)
            } else SlotUi.menuEntryInset(activity)
            setPadding(inset, 0, inset, 0)
            setOnFocusChangeListener { view, focused ->
                view.setBackgroundColor(if (focused) SlotUi.selected else Color.TRANSPARENT)
                setTextColor(if (focused) SlotUi.ink else SlotUi.muted)
            }
        }

    /**
     * 3.0.20 (H/I): a card in the scrolling body: an optional picture on the left (hidden until
     * [Card.setPicture]) and [lines] of text (the first one bright). Focusable like a row (D-pad, A)
     * and clickable by touch: Android delivers the tap, nothing in the native menu system changes.
     */
    fun addCard(lines: List<String>, onClick: () -> Unit): Card {
        val picture = android.widget.ImageView(activity).apply {
            visibility = View.GONE
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
        }
        val text = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val views = ArrayList<TextView>()
        lines.forEachIndexed { i, line ->
            val v = SlotUi.label(activity, line, if (i == 0) 15f else 13f,
                if (i == 0) SlotUi.ink else SlotUi.muted, upper = false)
            views.add(v)
            text.addView(v)
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            isFocusable = true
            isClickable = true
            // The page's bar marks the card: none of Android's over it.
            defaultFocusHighlightEnabled = !native
            contentDescription = lines.firstOrNull().orEmpty()
            addView(picture, LinearLayout.LayoutParams(dp(96), dp(72)).apply { rightMargin = dp(10) })
            addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            setOnFocusChangeListener { view, focused ->
                if (native) root.invalidate()
                else view.setBackgroundColor(if (focused) SlotUi.selected else Color.TRANSPARENT)
            }
            setOnClickListener { if (!busy) onClick() }
        }
        // Cards go above the rows (when the rows scroll with the body) and above the error line.
        val at = listOf(body.indexOfChild(errorText), if (scrollButtons) body.indexOfChild(actions) else -1)
            .filter { it >= 0 }.minOrNull() ?: body.childCount
        body.addView(card, at, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        cards.add(card)
        return Card(picture, views)
    }

    /** A card's picture slot and text lines; call on the UI thread. */
    class Card internal constructor(private val picture: android.widget.ImageView, private val lines: List<TextView>) {
        fun setLine(index: Int, text: String) {
            lines.getOrNull(index)?.text = text
        }

        fun setPicture(bitmap: android.graphics.Bitmap?) {
            // U3: the dialog may be gone by the time a picture arrives.
            if (bitmap == null || !picture.isAttachedToWindow) return
            picture.setImageBitmap(bitmap)
            picture.visibility = View.VISIBLE
        }
    }

    fun setError(message: String) {
        errorText.text = message
        errorText.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
    }

    fun setBusy(value: Boolean) {
        busy = value
        buttons.forEach { it.isEnabled = !value; it.alpha = if (value) .52f else 1f }
        cards.forEach { it.isEnabled = !value; it.alpha = if (value) .52f else 1f }
        dialog.setCancelable(!value)
    }

    fun show() {
        heldDpad = KeyEvent.KEYCODE_UNKNOWN
        dialog.show()
        SlotNoticeBanner.attach(activity, dialog)
        dialog.window?.apply {
            setWindowAnimations(R.style.SlotWindowAnimation)
            setBackgroundDrawable(ColorDrawable(SlotUi.menuBackground))
            addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT)
            decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
        if (pageKeys != null) return
        // Safe first choice on confirmations; first editable field on forms.
        // The initial focused EditText must not rely on D-pad scrolling to
        // finish its layout. Start at the top after all inputs are measured.
        if (isRaLogin) scroll.post { scroll.scrollTo(0, 0) }
        (initialFocus ?: fields.firstOrNull() ?: buttons.firstOrNull())?.requestFocus()
        // E3/F7: a scrolling screen opens at its headline, but only when the focused row stays visible that way
        // (otherwise the row the controller is on wins and the screen stays where focus put it).
        if (scrollButtons) scroll.post {
            val focused = dialog.currentFocus
            if (focused == null) {
                scroll.scrollTo(0, 0)
            } else {
                val r = android.graphics.Rect()
                focused.getDrawingRect(r)
                try {
                    scroll.offsetDescendantRectToMyCoords(focused, r)
                    if (r.bottom + scroll.scrollY <= scroll.height) scroll.scrollTo(0, 0)
                } catch (e: IllegalArgumentException) {
                    // not inside the scrolling body (a fixed row): nothing to adjust
                }
            }
        }
    }

    /** 3.0.20 (U10): the row focused when the dialog opens (default: the first field, else the first row). */
    var initialFocus: View? = null

    fun dismiss() = dialog.dismiss()
    fun isShowing(): Boolean = dialog.isShowing
    private fun dp(amount: Int) = SlotUi.dp(activity, amount)
}
