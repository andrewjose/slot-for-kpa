@file:Suppress("unused", "UNUSED_PARAMETER")

package android.graphics
class Bitmap { fun recycle() {}; enum class Config { ARGB_8888 }
    companion object { @JvmStatic fun createBitmap(px: IntArray, w: Int, h: Int, c: Config) = Bitmap() } }
class RectF(var left: Float = 0f, var top: Float = 0f, var right: Float = 0f, var bottom: Float = 0f) {
    fun set(l: Float, t: Float, r: Float, b: Float) {}
    fun width() = right - left; fun height() = bottom - top
    fun centerX() = 0f; fun centerY() = 0f
    fun contains(x: Float, y: Float) = true
}
class Rect
open class Canvas {
    fun drawRoundRect(r: RectF, rx: Float, ry: Float, p: Paint) {}
    fun drawRect(l: Float, t: Float, r: Float, b: Float, p: Paint) {}
    fun drawCircle(x: Float, y: Float, r: Float, p: Paint) {}
    fun drawLine(a: Float, b: Float, c: Float, d: Float, p: Paint) {}
    fun drawText(s: String, x: Float, y: Float, p: Paint) {}
    fun drawBitmap(b: Bitmap, s: Rect?, d: RectF, p: Paint?) {}
}
class Paint(f: Int = 0) {
    enum class Style { FILL, STROKE }
    enum class Align { LEFT, CENTER, RIGHT }
    var style = Style.FILL; var color = 0; var strokeWidth = 0f; var textSize = 0f
    var textAlign = Align.LEFT; var typeface: Typeface? = null
    fun measureText(s: String) = 0f
    companion object { const val ANTI_ALIAS_FLAG = 1 }
}
class Typeface { companion object { @JvmField val DEFAULT_BOLD = Typeface() } }
object Color { @JvmStatic fun rgb(r: Int, g: Int, b: Int) = 0; @JvmStatic fun argb(a: Int, r: Int, g: Int, b: Int) = 0 }
