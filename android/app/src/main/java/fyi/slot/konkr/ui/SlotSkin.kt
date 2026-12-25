package fyi.slot.konkr.ui

import kotlin.math.abs
import kotlin.math.exp

/**
 * The shelf menus' measures and rules for the pages Android draws, in Slot
 * canvas pixels (the canvas is 480 high). No Android, so it is tested on the
 * JVM. The originals are `draw_menu_rows` in `runtime.rs`.
 */
internal object SlotSkin {
    const val HEADING_X = 32
    const val HEADING_Y = 33
    const val HEADING_ALPHA = .68f
    const val ROW_X = 37
    const val ROW_PITCH = 52
    /** A row's face starts this far under the row's top. */
    const val ROW_TEXT_TOP = 8
    /** The bar is this much inside its row, above and below (44 of 52). */
    const val BAR_INSET = 4
    /** Menu faces are drawn at this size (text_fit). */
    const val TEXT_SCALE = .79f
    /** The transparent side of a menu face (MENU_PAD), at [TEXT_SCALE]. */
    const val FACE_GUTTER = 14
    /** Where a row's first letter is; Android text beside rows starts here. */
    const val TEXT_X = ROW_X + FACE_GUTTER
    const val LEGEND_HEIGHT = 53
    const val LEGEND_GAP = 36
    /** A long legend closes up to this before its entries shrink. */
    const val LEGEND_MIN_GAP = 12
    /** Kept clear of a long legend at each side of the page. */
    const val LEGEND_SIDE = 8

    /** The shelf's glide: `response = 1 - exp(-dt * 24)` each frame. */
    private const val GLIDE_RATE = 24f

    /** Where the bar is `dt` seconds after being at `current`, going to `goal`. */
    fun glide(current: Float, goal: Float, dt: Float): Float {
        val next = current + (goal - current) * (1f - exp(-dt.coerceAtLeast(0f) * GLIDE_RATE))
        return if (abs(goal - next) < .5f) goal else next
    }

    /**
     * The gap between legend entries `widths` wide, and the size they are drawn at, so that all of them fit `room`
     * (canvas pixels): the usual gap and full size where that fits, then a smaller gap, then smaller entries.
     */
    fun legendFit(widths: List<Float>, room: Float): Pair<Float, Float> {
        val sum = widths.sum()
        val gaps = (widths.size - 1).coerceAtLeast(0)
        val gap = if (gaps == 0) LEGEND_GAP.toFloat()
            else ((room - sum) / gaps).coerceIn(LEGEND_MIN_GAP.toFloat(), LEGEND_GAP.toFloat())
        val left = (room - gap * gaps).coerceAtLeast(0f)
        return gap to if (sum > left) left / sum else 1f
    }

    /** The keycap shown for `key`: A and B trade places under Swap Menu A/B. */
    fun cap(key: String, swapped: Boolean): String = if (!swapped) key else when (key.uppercase()) {
        "A" -> "B"
        "B" -> "A"
        else -> key
    }

    /**
     * Whether slot.'s font can draw `text` as one line. The rest (other
     * scripts in file names, arrows, line breaks) stays Android text, which
     * has fallback fonts.
     */
    fun drawable(text: String): Boolean = text.isNotBlank() && text.all {
        it in ' '..'~' || it in '\u00a0'..'\u017f' || it in "\u2013\u2014\u2018\u2019\u201c\u201d\u2022\u2026"
    }

    /**
     * Whether a line `setWidth` wide (at the face's own 30 px) is safe on a
     * canvas `canvasWidth` wide: the native face drops words past the canvas.
     */
    fun fitsCanvas(setWidth: Float, canvasWidth: Float): Boolean = setWidth <= canvasWidth - 16f

    /** The size a face `faceWidth` wide is drawn at in `room` (both canvas pixels). */
    fun faceSize(faceWidth: Float, room: Float): Float =
        if (faceWidth <= 0f) TEXT_SCALE else minOf(TEXT_SCALE, room.coerceAtLeast(0f) / faceWidth)

    /**
     * Which held D-pad key may repeat: only one whose first press this page
     * saw, so a key already down when a question opens does not move off its
     * safe row. Returns the key now held, and whether this press moves.
     */
    fun repeat(held: Int, key: Int, repeatCount: Int): Pair<Int, Boolean> =
        if (repeatCount == 0) key to true else held to (held == key)
}
