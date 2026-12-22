package fyi.slot.konkr.ui

/**
 * What goes to and from [MenuNative.textFace], kept free of Android so it can
 * be tested on the JVM. The other half is `menu_native.rs`.
 */
internal object MenuNativeFormat {
    /** A heading, row label or value. */
    const val TEXT = 0
    /** A dim value. */
    const val DIM = 1
    /** A keycap and its word: see [legendText]. */
    const val LEGEND = 2
    /** The left/right keys and a word. */
    const val ARROWS = 3
    const val CARET_LEFT = 4
    const val CARET_RIGHT = 5

    /** What one rastered face is cached under. */
    data class FaceKey(val text: String, val kind: Int, val scale: Float)

    /** Bytes of face pixels kept: about a hundred rows on the KONKR. */
    const val CACHE_BYTES = 8 * 1024 * 1024

    /** Characters (code points) of text the native side takes. */
    const val MAX_CHARS = 200

    /** No face is wider or taller than this, in pixels. */
    private const val MAX_SIDE = 4096
    private const val HEADER = 8

    /** A face's pixels as `Bitmap.createBitmap` takes them: straight-alpha ARGB. */
    class Pixels(val width: Int, val height: Int, val argb: IntArray)

    fun fits(text: String): Boolean = text.codePointCount(0, text.length) <= MAX_CHARS

    fun legendText(key: String, word: String): String = "$key\u001f$word"

    /**
     * Width and height (little-endian u32 each), then RGBA rows. Null for
     * anything else, including no bytes at all (a refused call).
     */
    fun parse(bytes: ByteArray?): Pixels? {
        if (bytes == null || bytes.size < HEADER) return null
        fun byte(at: Int) = bytes[at].toInt() and 0xff
        fun u32(at: Int) = byte(at) or (byte(at + 1) shl 8) or (byte(at + 2) shl 16) or (byte(at + 3) shl 24)
        val width = u32(0)
        val height = u32(4)
        if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE) return null
        if ((bytes.size - HEADER).toLong() != width.toLong() * height * 4) return null
        val argb = IntArray(width * height) { i ->
            val at = HEADER + i * 4
            (byte(at + 3) shl 24) or (byte(at) shl 16) or (byte(at + 1) shl 8) or byte(at + 2)
        }
        return Pixels(width, height, argb)
    }
}
