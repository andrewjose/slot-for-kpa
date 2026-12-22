package fyi.slot.konkr.ui

import android.graphics.Bitmap
import fyi.slot.konkr.SlotKeys

/**
 * slot.'s menu colours and text faces for the pages Android draws, rastered by
 * the same code as the shelf's (`menu_native.rs`). Use [colours], [face] and
 * [legend]; all three give null when the library cannot answer, and the page
 * then draws its own.
 */
internal object MenuNative {
    init {
        // Harmless when MainActivity loaded it first; a page can be first.
        runCatching { System.loadLibrary("slot_android") }
    }

    /** Ground, bar, ink and dim ink as ARGB; ground and bar follow the theme. */
    @JvmStatic external fun palette(): IntArray?

    /**
     * Width, height, then RGBA for `text` as a [MenuNativeFormat] kind.
     * `scale` is pixels per Slot canvas pixel; zero takes the engine's.
     */
    @JvmStatic external fun textFace(text: String, kind: Int, scale: Float): ByteArray?

    data class Colours(val ground: Int, val bar: Int, val ink: Int, val dim: Int)

    /** Read when a page opens: a theme can change between two pages. */
    fun colours(): Colours? = try {
        palette()?.takeIf { it.size == 4 }?.let { Colours(it[0], it[1], it[2], it[3]) }
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    /** A bitmap rastered at `scale` pixels per canvas pixel. */
    class Face(val bitmap: Bitmap, private val scale: Float) {
        /** Screen pixels on a panel of `canvasScale` (SlotUi.canvasScale), drawn at `size`. */
        fun width(canvasScale: Float, size: Float = 1f): Int = screen(bitmap.width, canvasScale * size)
        fun height(canvasScale: Float, size: Float = 1f): Int = screen(bitmap.height, canvasScale * size)

        private fun screen(pixels: Int, factor: Float): Int =
            (pixels / scale * factor + .5f).toInt().coerceAtLeast(1)
    }

    private val faces = ByteLru<MenuNativeFormat.FaceKey, Face>(MenuNativeFormat.CACHE_BYTES) {
        it.bitmap.allocationByteCount
    }

    /**
     * The cached face for `text`; pass `SlotUi.canvasScale(context)`. Null for
     * text over [MenuNativeFormat.MAX_CHARS]: draw that as Android text.
     */
    fun face(text: String, kind: Int, canvasScale: Float): Face? {
        if (!MenuNativeFormat.fits(text) || !canvasScale.isFinite()) return null
        // The native side's own limits, so Face knows the scale it was drawn at.
        val scale = canvasScale.coerceIn(1f, 4f)
        val key = MenuNativeFormat.FaceKey(text, kind, scale)
        faces.get(key)?.let { return it }
        val bytes = try {
            textFace(text, kind, scale)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
        val pixels = MenuNativeFormat.parse(bytes) ?: return null
        val bitmap = Bitmap.createBitmap(pixels.argb, pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
        bitmap.density = Bitmap.DENSITY_NONE
        return Face(bitmap, scale).also { faces.put(key, it) }
    }

    /** A keycap and its word. A and B trade places under Swap Menu A/B. */
    fun legend(key: String, word: String, canvasScale: Float): Face? =
        face(MenuNativeFormat.legendText(SlotKeys.cap(key.uppercase()), word), MenuNativeFormat.LEGEND, canvasScale)
}
