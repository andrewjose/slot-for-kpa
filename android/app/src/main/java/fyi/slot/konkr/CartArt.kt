package fyi.slot.konkr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Cartridge and disc art for the shelf (Andrew, 2026-12-08: "If you have
 * access to cartridge label art or disc art, use that. Otherwise use the
 * box."). The pure parts (which systems, which part of the picture) are
 * testable on the JVM; labelPng() is the only Android part.
 *
 * LaunchBox's "Cart - Front" is a render of the whole cartridge on a
 * transparent background (PNG), and the shelf already draws a cartridge of
 * that system around the label well, so only the label's part of the render
 * is kept. WINDOWS says where that part sits as fractions of the render's
 * opaque outline. They are estimates from the real carts' proportions, not
 * measured on LaunchBox's files (the database could not be fetched when they
 * were written): tune them here once a published index is on a device.
 * "Disc" art is a round scan: it is only trimmed to its outline.
 */
internal object CartArt {
    /** Systems drawn as cartridges: cart art first, the box otherwise. Only
     *  the Neo Geo since 3.0.13. */
    val CART_SHELVES = setOf(Systems.NEOGEO)

    /** 3.0.13 (Andrew, after playtesting 3.0.12): the shelf item is the
     *  game's BOX ART in a box-shaped case, never a cart, disk or disc scan
     *  (the drawn cartridge, disk and disc did not look right on device). PlayStation
     *  joined in 3.0.14: its shelf item is the box in the jewel case, not a disc. */
    val BOX_ART_SYSTEMS = setOf(Systems.N64, Systems.FDS, Systems.PS2, Systems.PSX)

    /** Systems whose games the shelf can draw as a round disc (slot-ui's
     *  `HomeMould::Disc`, chosen per game from the `.kind` sidecar): their
     *  disc face is looked up first, the case and box art staying the
     *  fallback for a game that has none. PSP and TurboGrafx-CD discs are
     *  not here: the Rust side can draw a disc for them (Cart Studio, Shape
     *  = Disc) but their art is not looked up yet. */
    val DISC_SYSTEMS = setOf(Systems.SATURN, Systems.DREAMCAST)

    /** On since the shelf has a disc-shaped item. Set false to go back to
     *  boxes in cases everywhere (existing `.kind` = `disc` labels would then
     *  still draw as discs until they are redone). */
    const val DISC_ON_SHELF = true

    const val KIND_CART = "cart"
    const val KIND_DISC = "disc"

    fun wantsMedia(platform: String) = platform !in BOX_ART_SYSTEMS && platform in CART_SHELVES || (DISC_ON_SHELF && platform in DISC_SYSTEMS)

    /** What kind of media art a platform's lookup returns, for the sidecar. */
    fun kindOf(platform: String) = if (platform in DISC_SYSTEMS) KIND_DISC else KIND_CART

    /** A rectangle of pixels, right and bottom exclusive. */
    data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    /** x, y, w, h as fractions of the render's outline. */
    val WINDOWS: Map<String, FloatArray> = mapOf(
        // Neo Geo AES (3.0.13: slot.'s own mould, home_art.rs "neogeo"): the
        // label is the 145 x 97 well at the top of the 312 x 226 face, flush
        // with its top edge (x 84, y 1): 47% of the width, 43% of the height.
        Systems.NEOGEO to floatArrayOf(84f / 312, 1f / 226, 145f / 312, 97f / 226),
    )

    private const val OPAQUE = 128
    private const val CLEAR = 16
    const val MIN_SIDE = 16

    /** The opaque outline of a picture, or null when nothing is opaque. */
    fun outline(w: Int, h: Int, alpha: (Int, Int) -> Int): Rect? {
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        for (y in 0 until h) for (x in 0 until w) if (alpha(x, y) > OPAQUE) {
            if (x < x0) x0 = x; if (x > x1) x1 = x
            if (y < y0) y0 = y; if (y > y1) y1 = y
        }
        return if (x1 < x0 || y1 < y0) null else Rect(x0, y0, x1 + 1, y1 + 1)
    }

    /** A cut-out render (transparent corners) as against a flat scan. */
    fun isCutOut(w: Int, h: Int, alpha: (Int, Int) -> Int): Boolean =
        alpha(0, 0) < CLEAR && alpha(w - 1, 0) < CLEAR && alpha(0, h - 1) < CLEAR && alpha(w - 1, h - 1) < CLEAR

    /** The part of a picture to keep: a cart render's label window, a disc's
     *  outline, or all of a flat scan. Null when the picture is unusable. */
    fun keep(platform: String, w: Int, h: Int, alpha: (Int, Int) -> Int): Rect? {
        if (w < MIN_SIDE || h < MIN_SIDE) return null
        val whole = Rect(0, 0, w, h)
        if (!isCutOut(w, h, alpha)) return whole
        val outline = outline(w, h, alpha) ?: return null
        val window = if (platform in DISC_SYSTEMS) null else WINDOWS[platform]
        if (window == null) return outline.takeIf { it.width >= MIN_SIDE && it.height >= MIN_SIDE }
        val left = outline.left + (window[0] * outline.width).toInt()
        val top = outline.top + (window[1] * outline.height).toInt()
        val right = (left + (window[2] * outline.width).toInt()).coerceAtMost(outline.right)
        val bottom = (top + (window[3] * outline.height).toInt()).coerceAtMost(outline.bottom)
        return Rect(left, top, right, bottom).takeIf { it.width >= MIN_SIDE && it.height >= MIN_SIDE }
    }

    private const val MAX_SIDE = 2048

    /** The label for the shelf, as PNG, from a downloaded cart / disc picture. */
    fun labelPng(bytes: ByteArray, platform: String): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in MIN_SIDE..8192 || bounds.outHeight !in MIN_SIDE..8192) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        var cut: Bitmap? = null
        try {
            val pixels = IntArray(source.width * source.height)
            source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
            val rect = keep(platform, source.width, source.height) { x, y ->
                pixels[y * source.width + x] ushr 24
            } ?: return null
            cut = Bitmap.createBitmap(source, rect.left, rect.top, rect.width, rect.height)
            val out = ByteArrayOutputStream()
            return if (cut.compress(Bitmap.CompressFormat.PNG, 100, out)) out.toByteArray() else null
        } finally {
            cut?.recycle()
            source.recycle()
        }
    }

    /** `<label>.kind` says what the label picture is ("cart" or "disc"), so the
     *  shelf can tell a cart or disc face from a box; no file means a box. */
    fun markKind(label: File, kind: String?) {
        val marker = File(label.parentFile, label.nameWithoutExtension + ".kind")
        try {
            if (kind != null) marker.writeText(kind) else marker.delete()
        } catch (_: Exception) {}
    }

    /** A label 3.0.12 saved from a cart or disc scan for a box-art system. */
    fun isStaleScan(platform: String, label: File): Boolean =
        platform in BOX_ART_SYSTEMS && label.isFile && kindOf(label).let { it == KIND_CART || it == KIND_DISC }

    fun kindOf(label: File): String? = try {
        File(label.parentFile, label.nameWithoutExtension + ".kind").takeIf { it.isFile }?.readText()?.trim()
    } catch (_: Exception) { null }
}
