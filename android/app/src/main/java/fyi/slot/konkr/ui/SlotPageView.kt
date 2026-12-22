package fyi.slot.konkr.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import fyi.slot.konkr.SlotBarLayout
import fyi.slot.konkr.SlotUi
import java.util.Locale

/**
 * Draws one [PageContent] in slot's look, on the 480-high canvas: heading at (32, 33), the note under it, rows on
 * a 52 pitch centred as the shelf's (six at most, then they scroll), values right-aligned, the gliding bar, the
 * legend at 427. It holds no state of its own; [bind] shows what it is given. Touch: a tap on a row is [onTap].
 */
internal class SlotPageView(context: Context, private val onTap: (Int) -> Unit) : FrameLayout(context) {
    private fun px(canvas: Int) = SlotUi.menuPixel(context, canvas)

    private var rowViews: List<View> = emptyList()
    private var selected = -1
    private var shape: List<Any?> = emptyList()

    private val page: SlotBarLayout = SlotBarLayout(context,
        selected = { rowViews.getOrNull(selected) },
        inset = { if (it is RowView) px(SlotSkin.BAR_INSET) else 0 },
        viewport = { scroll },
    )
    private val heading = FrameLayout(context)
    private val note = TextView(context).apply {
        typeface = SlotUi.font(context)
        letterSpacing = .09f
        includeFontPadding = false
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(SlotUi.muted)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, px(15).toFloat())
    }
    private val noteArea = FrameLayout(context)
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val scroll: ScrollView = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        isFocusable = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(column, LayoutParams(-1, -2))
        setOnScrollChangeListener { _, _, _, _, _ -> page.invalidate() }
    }
    private val legend = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
    }
    private var legendShown: List<LegendEntry> = emptyList()

    init {
        setBackgroundColor(SlotUi.menuBackground)
        page.addView(heading, LinearLayout.LayoutParams(-1, px(32)).apply {
            topMargin = px(SlotSkin.HEADING_Y)
            leftMargin = px(SlotSkin.HEADING_X)
            rightMargin = px(SlotSkin.ROW_X)
        })
        noteArea.addView(note, LayoutParams(-1, -2).apply {
            topMargin = px(4)
            leftMargin = px(SlotSkin.TEXT_X)
            rightMargin = px(SlotSkin.ROW_X)
        })
        page.addView(noteArea, LinearLayout.LayoutParams(-1, 0))
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0))
        addView(page, LayoutParams(-1, -1))
        // The legend keeps its place whatever the rows do.
        addView(legend, LayoutParams(-1, px(SlotSkin.LEGEND_HEIGHT), Gravity.BOTTOM))
    }

    private var title: String? = null

    fun bind(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) {
        if (title != content.title) {
            title = content.title
            heading.removeAllViews()
            heading.addView(SlotUi.menuHeading(context, content.title), LayoutParams(-1, -1))
        }
        // A tick or a value changes a row in place; rows added, removed or moved are laid out again.
        val now = listOf(content.body, content.hasNote) + content.rows.map { Triple(it.kind, it.key, it.lines.size) }
        if (newPage || now != shape) {
            shape = now
            build(content)
        }
        content.rows.forEachIndexed { i, row ->
            val view = rowViews[i]
            val chosen = i == cursor.selected
            when (view) {
                is RowView -> view.bind(row, chosen)
                is CardView -> view.bind(row)
            }
            view.alpha = if (busy || !row.enabled) .52f else 1f
        }
        selected = cursor.selected
        val row = cursor.row(content)
        note.text = content.noteFor(row).orEmpty()
        bindLegend(content.legend(row))
        page.invalidate()
        place(content, cursor)
        if (newPage) {
            page.reset()
            // As a page opens: 160 ms of slot's fade and rise.
            page.alpha = 0f
            page.translationY = px(8).toFloat()
            page.animate().alpha(1f).translationY(0f).setDuration(160L)
                .setInterpolator(PathInterpolator(.2f, .8f, .2f, 1f)).start()
        }
    }

    private fun build(content: PageContent) {
        column.removeAllViews()
        val uniform = content.body == null && content.rows.none { it.kind == RowKind.CARD }
        content.body?.let { text ->
            column.addView(SlotUi.label(context, text, 15f, SlotUi.muted, upper = false).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_PX, px(17).toFloat())
                setLineSpacing(px(4).toFloat(), 1f)
                setPadding(px(SlotSkin.TEXT_X), 0, px(SlotSkin.ROW_X), px(14))
            }, LinearLayout.LayoutParams(-1, -2))
        }
        rowViews = content.rows.mapIndexed { i, row ->
            val view = if (row.kind == RowKind.CARD) CardView(context, row.lines.size) else RowView(context)
            view.setOnClickListener { onTap(i) }
            column.addView(view, LinearLayout.LayoutParams(-1,
                if (row.kind == RowKind.CARD) -2 else px(SlotSkin.ROW_PITCH)))
            view
        }
        // With paragraphs or cards the page is one scrolling column under the heading (and note).
        val top = if (uniform) SlotPageRules.rowsTop(content.rows.size, content.hasNote)
            else if (content.hasNote) SlotPageRules.NOTE_BOTTOM else 84
        noteArea.layoutParams = noteArea.layoutParams.apply { height = px(top) - px(SlotSkin.HEADING_Y) - px(32) }
        scroll.layoutParams = scroll.layoutParams.apply {
            height = if (uniform) px(SlotSkin.ROW_PITCH) * content.rows.size.coerceAtMost(SlotPageRules.VISIBLE)
                else px(424) - px(top)
        }
        scroll.scrollTo(0, 0)
    }

    private fun place(content: PageContent, cursor: PageCursor) {
        val uniform = content.body == null && content.rows.none { it.kind == RowKind.CARD }
        scroll.post {
            if (uniform) {
                scroll.scrollTo(0, cursor.offset * px(SlotSkin.ROW_PITCH))
            } else {
                val view = rowViews.getOrNull(cursor.selected)
                val first = content.rows.indexOfFirst { it.selectable }
                if (view != null) {
                    // The top of the page when the first row shows from there.
                    if (cursor.selected == first && view.bottom <= scroll.height) scroll.scrollTo(0, 0)
                    else if (view.top < scroll.scrollY) scroll.scrollTo(0, view.top)
                    else if (view.bottom > scroll.scrollY + scroll.height) scroll.scrollTo(0, view.bottom - scroll.height)
                }
            }
            page.invalidate()
        }
    }

    /** Up / down where there is nothing to choose (a help page): scroll the text. */
    fun scrollLines(delta: Int) {
        scroll.scrollBy(0, delta * px(SlotSkin.ROW_PITCH))
    }

    private fun bindLegend(entries: List<LegendEntry>) {
        if (entries == legendShown) return
        legendShown = entries
        legend.removeAllViews()
        entries.forEachIndexed { i, entry ->
            val view = if (entry.key == LegendEntry.ARROWS) arrows(entry.word)
                else SlotUi.nativeHint(context, entry.key, entry.word.uppercase(Locale.ROOT))
            legend.addView(view, LinearLayout.LayoutParams(-2, -2).apply {
                if (i > 0) leftMargin = px(SlotSkin.LEGEND_GAP)
            })
        }
    }

    private fun arrows(word: String): View {
        val scale = SlotUi.canvasScale(context)
        val face = if (!SlotUi.NATIVE_SKIN) null
            else MenuNative.face(word, MenuNativeFormat.ARROWS, scale)
        if (face == null) return SlotUi.hint(context, "< >", word)
        val image = ImageView(context).apply {
            setImageBitmap(face.bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            contentDescription = "Left and right $word"
        }
        return FrameLayout(context).apply { addView(image, LayoutParams(face.width(scale), face.height(scale))) }
    }

    /** One 52-high row: label at x=37, value ending at width-34, carets round the selected row's changing value. */
    private class RowView(context: Context) : View(context) {
        private var row: PageRow? = null
        private var chosen = false
        private var pulse: ObjectAnimator? = null
        private val facePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = SlotUi.font(context)
            letterSpacing = .09f
        }
        private val target = RectF()
        private val scale = SlotUi.canvasScale(context)

        fun bind(next: PageRow, selected: Boolean) {
            row = next
            chosen = selected
            contentDescription = listOfNotNull(next.label, next.value).joinToString(" ")
            if (next.kind == RowKind.BUSY && pulse == null) {
                pulse = ObjectAnimator.ofFloat(this, "alpha", 1f, .35f).apply {
                    duration = 600L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }
            invalidate()
        }

        override fun onDetachedFromWindow() {
            pulse?.cancel()
            pulse = null
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val row = row ?: return
            val top = SlotSkin.ROW_TEXT_TOP * scale
            var end = width - 34f * scale
            val value = row.value
            val carets = chosen && row.changes && row.kind != RowKind.TICK
            if (carets) end -= paintFace(canvas, ">", MenuNativeFormat.CARET_RIGHT, end, top, 1f, right = true)
            if (!value.isNullOrEmpty()) {
                // A value may take half the row; a long one shrinks.
                val kind = if (row.kind == RowKind.INFO) MenuNativeFormat.DIM else MenuNativeFormat.TEXT
                val alpha = if (chosen || row.kind == RowKind.INFO) 1f else .62f
                end -= paintFace(canvas, value, kind, end, top, alpha, right = true, room = width / 2f)
                if (carets) paintFace(canvas, "<", MenuNativeFormat.CARET_LEFT, end - 8f * scale, top, 1f, right = true)
                end -= 12f * scale
            }
            val x = SlotSkin.ROW_X * scale
            paintFace(canvas, row.label, MenuNativeFormat.TEXT, x, top, 1f, right = false,
                room = (if (value.isNullOrEmpty()) width - SlotSkin.ROW_X * scale else end) - x)
        }

        /**
         * A face (or Android text where the face can't be) at [at], its left edge or its right one. Returns the
         * width it took.
         */
        private fun paintFace(canvas: Canvas, text: String, kind: Int, at: Float, top: Float, alpha: Float,
                         right: Boolean, room: Float = Float.MAX_VALUE): Float {
            val caret = kind == MenuNativeFormat.CARET_LEFT || kind == MenuNativeFormat.CARET_RIGHT
            val face = if (caret && SlotUi.NATIVE_SKIN) MenuNative.face(text, kind, scale)
                else SlotUi.slotFace(context, text)?.let {
                    if (kind == MenuNativeFormat.DIM)
                        MenuNative.face(text, MenuNativeFormat.DIM, scale) ?: it else it
                }
            if (face != null) {
                val wide = face.width(scale) / scale
                val size = if (caret) 1f else SlotSkin.faceSize(wide, room / scale)
                val w = face.width(scale, size).toFloat()
                val left = if (right) at - w else at
                target.set(left, top, left + w, top + face.height(scale, size))
                facePaint.alpha = (alpha * 255f + .5f).toInt()
                canvas.drawBitmap(face.bitmap, null, target, facePaint)
                return w
            }
            val shown = if (caret) text else text.uppercase(Locale.ROOT)
            // Android text keeps the face's transparent side, so both line up.
            val gutter = SlotSkin.FACE_GUTTER * scale
            textPaint.textSize = 22f * scale
            textPaint.color = if (kind == MenuNativeFormat.DIM) SlotUi.muted else SlotUi.ink
            textPaint.alpha = (alpha * 255f + .5f).toInt()
            var w = textPaint.measureText(shown)
            if (w > room - 2 * gutter && w > 0f) {
                textPaint.textSize *= ((room - 2 * gutter) / w).coerceAtLeast(.4f)
                w = textPaint.measureText(shown)
            }
            val left = if (right) at - w - gutter else at + gutter
            canvas.drawText(shown, left, top + 24f * scale, textPaint)
            return w + 2 * gutter
        }
    }

    /** A picture on the left and a few lines, as SlotModalDialog's cards. */
    private class CardView(context: Context, count: Int) : LinearLayout(context) {
        private fun px(canvas: Int) = SlotUi.menuPixel(context, canvas)
        private val picture = ImageView(context).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        private val lines = ArrayList<TextView>()

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(SlotSkin.TEXT_X), px(8), px(SlotSkin.ROW_X), px(8))
            addView(picture, LayoutParams(px(128), px(96)).apply { rightMargin = px(14) })
            val text = LinearLayout(context).apply { orientation = VERTICAL }
            repeat(count) { i ->
                val line = SlotUi.label(context, "", 15f, if (i == 0) SlotUi.ink else SlotUi.muted, upper = false)
                line.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(if (i == 0) 18 else 16).toFloat())
                lines.add(line)
                text.addView(line)
            }
            addView(text, LayoutParams(0, -2, 1f))
        }

        fun bind(row: PageRow) {
            row.lines.forEachIndexed { i, line -> lines.getOrNull(i)?.text = line }
            contentDescription = row.lines.joinToString(" ")
            val bitmap = row.picture as? Bitmap
            picture.setImageBitmap(bitmap)
            picture.visibility = if (bitmap == null) View.GONE else View.VISIBLE
        }
    }
}
