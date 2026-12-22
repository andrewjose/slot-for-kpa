package fyi.slot.konkr

import android.content.Context
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import fyi.slot.konkr.ui.MenuNative
import fyi.slot.konkr.ui.MenuNativeFormat
import fyi.slot.konkr.ui.SlotSkin
import java.util.Locale

/**
 * One visual vocabulary for app-owned Android surfaces, taken from Slot's
 * upstream label.ttf (SIL OFL) and its charcoal / cream palette.
 * OS file/permission/IME dialogs and the original Cart Studio web editor
 * intentionally remain owned by Android / upstream Studio.
 */
internal object SlotUi {
    /**
     * Pages look as the shelf's menus do: its colours, its text faces, its
     * selection bar. False draws them as before (Android text), should a face
     * go wrong on a device.
     */
    const val NATIVE_SKIN = true

    private fun shelfColours(): MenuNative.Colours? = if (NATIVE_SKIN) MenuNative.colours() else null

    val background: Int = Color.rgb(23, 22, 25)
    // The shelf's menu ground and bar (the theme's), read on each use so a
    // page opened after a theme change follows it.
    val menuBackground: Int get() = shelfColours()?.ground ?: Color.rgb(8, 8, 11)
    val surface: Int = Color.rgb(37, 36, 43)
    val selected: Int get() = shelfColours()?.bar ?: Color.rgb(68, 66, 77)
    val ink: Int get() = shelfColours()?.ink ?: Color.rgb(246, 244, 239)
    val muted: Int = Color.rgb(174, 171, 180)
    val rule: Int = Color.rgb(91, 89, 96)
    val accent: Int = Color.rgb(210, 188, 134)
    val error: Int = Color.rgb(241, 160, 146)

    @Volatile private var cachedFont: Typeface? = null

    fun font(context: Context): Typeface {
        cachedFont?.let { return it }
        val typeface = runCatching {
            Typeface.createFromAsset(context.applicationContext.assets, "label.ttf")
        }.getOrElse { Typeface.create("sans-serif-condensed", Typeface.BOLD) }
        cachedFont = typeface
        return typeface
    }

    fun dp(context: Context, amount: Int): Int =
        (context.resources.displayMetrics.density * amount + 0.5f).toInt()

    /** The KONKR's density, against which every other panel is matched. */
    const val KONKR_DPI = 240
    private const val KONKR_SHORT_SIDE = 640

    /** The display's short side in pixels (640 on the KONKR). */
    fun panelShortSide(context: Context): Int {
        val bounds = runCatching {
            context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        }.getOrNull()
        val metrics = context.resources.displayMetrics
        val (w, h) = bounds?.let { it.width() to it.height() }
            ?: (metrics.widthPixels to metrics.heightPixels)
        return minOf(w, h).coerceAtLeast(1)
    }

    /**
     * Android-drawn screens keep the KONKR's proportions on any panel: dp and
     * sp are rescaled so a dp covers the same share of the screen height.
     * The KONKR itself keeps its system density untouched.
     */
    fun panelDensityOverride(base: Context): Configuration? {
        val short = panelShortSide(base)
        if (short == KONKR_SHORT_SIDE) return null
        return Configuration().apply {
            densityDpi = (KONKR_DPI * short / KONKR_SHORT_SIDE.toFloat() + .5f).toInt()
                .coerceAtLeast(120)
        }
    }

    /** Panel pixels per Slot canvas pixel: the canvas is 480 high (4/3 on the KONKR). */
    fun canvasScale(context: Context): Float =
        context.resources.displayMetrics.let { minOf(it.widthPixels, it.heightPixels) } / 480f

    fun plate(context: Context, fill: Int = surface, focused: Boolean = false): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(context, 4).toFloat()
            setStroke(dp(context, if (focused) 2 else 1), if (focused) ink else rule)
        }

    fun label(
        context: Context, value: String, sp: Float = 13f,
        color: Int = ink, upper: Boolean = true,
    ): TextView = TextView(context).apply {
        text = if (upper) value.uppercase(Locale.ROOT) else value
        typeface = font(context)
        textSize = sp
        letterSpacing = .09f
        includeFontPadding = false
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
    }

    /** Native menus paint quick_value_face at (32, 33), with .79
     * geometry scale and .68 alpha, on a 720×480 canvas. Keep the real
     * Rust rasterization and transparent side padding, not Android text.
     */
    /** apps_controls PNGs are drawn at 3x Slot's logical pixels. */
    const val LEGEND_DENSITY = 3f

    fun menuPixel(context: Context, px: Int): Int =
        (px * canvasScale(context) + .5f).toInt()

    /** Native Slot menu headings start at x=32; entries begin at x=37. */
    fun menuEntryInset(context: Context): Int = menuPixel(context, 5)

    /**
     * `text` as the shelf rasters it, or null when it has to be Android text:
     * the old skin, another script, or a line wider than the canvas.
     */
    fun slotFace(context: Context, text: String): MenuNative.Face? {
        if (!NATIVE_SKIN || !SlotSkin.drawable(text)) return null
        val scale = canvasScale(context)
        val upper = text.uppercase(Locale.ROOT)
        // The face is set at 30 px with 3 px between letters (text::fit).
        val set = Paint().apply { typeface = font(context); textSize = 30f }.measureText(upper) +
            3f * (upper.length - 1)
        if (!SlotSkin.fitsCanvas(set, context.resources.displayMetrics.widthPixels / scale)) return null
        return MenuNative.face(text, MenuNativeFormat.TEXT, scale)
    }

    fun menuHeading(context: Context, title: String): View {
        if (NATIVE_SKIN) return SlotFaceText(context).apply {
            text = title.uppercase(Locale.ROOT)
            textSize = 16f
            faceAlpha = SlotSkin.HEADING_ALPHA
            setTextColor(muted)
            // Android text, if it comes to that, starts where the face's letters would.
            setPadding(menuPixel(context, SlotSkin.FACE_GUTTER), 0, 0, 0)
        }
        val asset = when (title.uppercase(Locale.ROOT)) {
            "APPS" -> "heading-apps.png"
            "RETROACHIEVEMENTS" -> "heading-ra.png"
            "SAVE CONFLICT" -> "heading-save-conflict.png"
            "SAVE STATE" -> "heading-save-state.png"
            "SIGN OUT" -> "heading-sign-out.png"
            "LINK — SHARE CARTRIDGE" -> "heading-link-consent.png"
            "MULTIPLAYER — DIRECT JOIN" -> "heading-direct-join.png"
            else -> null
        }
        val image = asset?.let { file ->
            runCatching {
                context.assets.open("apps_controls/$file").use {
                    BitmapFactory.decodeStream(it)
                }
            }.getOrNull()
        }
        if (image == null) return label(context, title, 16f, muted)
        return android.widget.FrameLayout(context).apply {
            addView(ImageView(context).apply {
                setImageBitmap(image)
                scaleType = ImageView.ScaleType.FIT_XY
                alpha = .68f
            }, android.widget.FrameLayout.LayoutParams(
                menuPixel(context, (image.width * .79f / LEGEND_DENSITY).toInt()),
                menuPixel(context, (image.height * .79f / LEGEND_DENSITY).toInt()),
                Gravity.START or Gravity.TOP))
        }
    }

    fun button(context: Context, value: String, onClick: () -> Unit): TextView =
        label(context, value, 13f).apply {
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            minHeight = dp(context, 41)
            setPadding(dp(context, 11), dp(context, 7), dp(context, 11), dp(context, 7))
            background = plate(context)
            setOnFocusChangeListener { view, focused ->
                view.background = plate(context, if (focused) selected else surface, focused)
            }
            setOnClickListener { onClick() }
        }

    /** Controller-key legend with a real Slot-font cream keycap, not Unicode. */
    fun hint(context: Context, key: String, action: String): android.widget.LinearLayout =
        slotHint(context, key, action) ?: android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val cap = label(context, key, 12f, SlotUi.background).apply {
                gravity = Gravity.CENTER
                minWidth = dp(context, 23)
                minHeight = dp(context, 21)
                setPadding(dp(context, 5), 0, dp(context, 5), 0)
                setBackgroundColor(ink)
            }
            addView(cap)
            val name = label(context, action, 12f, muted).apply {
                setPadding(dp(context, 7), 0, 0, 0)
            }
            addView(name)
        }

    /** The shelf's own keycap and word; `key` is drawn as given (already swapped). */
    private fun slotHint(context: Context, key: String, action: String): android.widget.LinearLayout? {
        if (!NATIVE_SKIN) return null
        val scale = canvasScale(context)
        val face = MenuNative.face(MenuNativeFormat.legendText(key.uppercase(Locale.ROOT), action),
            MenuNativeFormat.LEGEND, scale) ?: return null
        return android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            contentDescription = "$key $action"
            addView(ImageView(context).apply {
                setImageBitmap(face.bitmap)
                scaleType = ImageView.ScaleType.FIT_XY
            }, android.widget.LinearLayout.LayoutParams(face.width(scale), face.height(scale)))
        }
    }

    /** The same upstream-rastered keycaps used by the native Slot renderer.
     * Assets are generated at APK build-time by export_apps_legend.rs.
     * Retain the label-font approximation only as a safe asset fallback.
     */
    fun nativeHint(context: Context, key: String, action: String): View {
        if (NATIVE_SKIN) return hint(context, SlotKeys.cap(key), action)
        // Swapped A/B: no raster of that keycap exists, so draw it like the fallback.
        val cap = SlotKeys.cap(key)
        if (cap != key) return hint(context, cap, action)
        val assetName = when (key.uppercase(Locale.ROOT) to action.uppercase(Locale.ROOT)) {
            "A" to "SELECT" -> "select.png"
            "B" to "BACK" -> "back.png"
            "START" to "REFRESH" -> "refresh.png"
            "X" to "SIGN OUT" -> "sign-out.png"
            else -> return hint(context, key, action)
        }
        val image = runCatching {
            context.assets.open("apps_controls/$assetName").use { BitmapFactory.decodeStream(it) }
        }.getOrNull() ?: return hint(context, key, action)
        val scale = canvasScale(context).coerceIn(1f, 4f) / LEGEND_DENSITY
        // A centered container allows weighted RA footer cells and larger
        // Cart Studio bars without stretching upstream's exact 24px raster.
        return android.widget.FrameLayout(context).apply {
            contentDescription = "$key $action"
            addView(ImageView(context).apply {
                setImageBitmap(image)
                scaleType = ImageView.ScaleType.FIT_CENTER
                isClickable = false
            }, android.widget.FrameLayout.LayoutParams(
                (image.width * scale).toInt().coerceAtLeast(1),
                (image.height * scale).toInt().coerceAtLeast(1),
                Gravity.CENTER
            ))
        }
    }

    fun field(context: Context, hint: String, password: Boolean = false): EditText =
        EditText(context).apply {
            this.hint = hint
            isSingleLine = true
            inputType = if (password)
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            // Android changes a password field's font when inputType is set:
            // re-apply upstream label.ttf AFTER masking/IME flags.
            typeface = font(context)
            textSize = 15f
            setTextColor(ink)
            setHintTextColor(muted)
            letterSpacing = .04f
            imeOptions = if (password) EditorInfo.IME_ACTION_DONE
                else EditorInfo.IME_ACTION_NEXT
            setSelectAllOnFocus(false)
            setPadding(dp(context, 13), dp(context, 10),
                dp(context, 13), dp(context, 10))
            minHeight = dp(context, 48)
            background = plate(context)
            setOnFocusChangeListener { view, focused ->
                view.background = plate(context, surface, focused)
            }
        }
}

/**
 * A heading or row drawn with the shelf's own face of its `text`, which callers
 * set as on any TextView. Text the face cannot carry is drawn as Android text,
 * inside the view's padding.
 */
internal class SlotFaceText(context: Context) : TextView(context) {
    /** Where the face's left edge (its transparent side) goes. */
    var faceX = 0
    /** How far the face starts under the view's top. */
    var faceTop = 0
    var faceAlpha = 1f

    private val facePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val target = RectF()

    init {
        typeface = SlotUi.font(context)
        letterSpacing = .09f
        includeFontPadding = false
        setTextColor(SlotUi.ink)
        gravity = Gravity.CENTER_VERTICAL
        // The page's bar is the only selection mark: none of Android's over it.
        defaultFocusHighlightEnabled = false
    }

    override fun onDraw(canvas: Canvas) {
        val face = SlotUi.slotFace(context, text.toString()) ?: return super.onDraw(canvas)
        val scale = SlotUi.canvasScale(context)
        // text_fit: .79, smaller only if it would pass the right margin.
        val wide = face.width(scale) / scale
        val room = (width - faceX) / scale
        val size = SlotSkin.faceSize(wide, room)
        val top = faceTop.toFloat()
        target.set(faceX.toFloat(), top,
            faceX + face.width(scale, size).toFloat(), top + face.height(scale, size))
        facePaint.alpha = (faceAlpha * 255f + .5f).toInt()
        canvas.drawBitmap(face.bitmap, null, target, facePaint)
    }
}

/**
 * A page's column, which draws the shelf's selection bar under its children:
 * one bar, the page's full width, gliding to the selected row. [selected] is
 * that row (or null: no bar), [inset] how far inside it the bar stops above and
 * below, and [viewport] a scrolling parent of the row the bar must stay inside.
 */
internal class SlotBarLayout(
    context: Context,
    private val selected: () -> View?,
    private val inset: (View) -> Int,
    private val viewport: () -> View?,
) : LinearLayout(context) {
    private val paint = Paint()
    private val row = Rect()
    private val clip = Rect()
    private var barTop = 0f
    private var barHeight = 0f
    private var shown = false
    private var drawnAt = 0L

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
    }

    /** A new page: the bar is at its row at once, without gliding from the last page's. */
    fun reset() {
        shown = false
        drawnAt = 0L
        invalidate()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val view = selected()?.takeIf { it.isShown && it.height > 0 }
        if (view == null) {
            shown = false
            return
        }
        row.set(0, 0, view.width, view.height)
        offsetDescendantRectToMyCoords(view, row)
        val scroller = viewport()
        var inside: View? = view
        while (inside != null && inside !== scroller) inside = inside.parent as? View
        val margin = inset(view)
        val goalTop = (row.top + margin).toFloat()
        val goalHeight = (row.height() - 2 * margin).toFloat()
        val now = System.nanoTime()
        // A frame's time when the bar was resting, so a move starts at once.
        val dt = if (drawnAt == 0L) 1f / 60f else ((now - drawnAt) / 1e9f).coerceAtMost(.05f)
        // The first row of a page has the bar at once, as on the shelf.
        barTop = if (shown) SlotSkin.glide(barTop, goalTop, dt) else goalTop
        barHeight = if (shown) SlotSkin.glide(barHeight, goalHeight, dt) else goalHeight
        shown = true
        val moving = barTop != goalTop || barHeight != goalHeight
        drawnAt = if (moving) now else 0L
        paint.color = SlotUi.selected
        canvas.save()
        if (inside != null && scroller != null) {
            clip.set(0, 0, scroller.width, scroller.height)
            offsetDescendantRectToMyCoords(scroller, clip)
            // offsetDescendantRectToMyCoords takes the scroller's own scroll off; its frame does not move.
            clip.offset(scroller.scrollX, scroller.scrollY)
            canvas.clipRect(0, clip.top, width, clip.bottom)
        }
        canvas.drawRect(0f, barTop, width.toFloat(), barTop + barHeight, paint)
        canvas.restore()
        if (moving) postInvalidateOnAnimation()
    }
}
