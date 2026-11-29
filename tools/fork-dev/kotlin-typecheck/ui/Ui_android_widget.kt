@file:Suppress("unused", "UNUSED_PARAMETER")

package android.widget
import android.view.ViewGroup
class TextView(c: android.content.Context) : android.view.View(c) {
    var text: CharSequence = ""; var textSize = 0f; var gravity = 0
    var typeface: android.graphics.Typeface? = null; var letterSpacing = 0f
    fun setTextColor(c: Int) {}
}
class FrameLayout(c: android.content.Context) : ViewGroup(c) {
    class LayoutParams(w: Int, h: Int) : ViewGroup.MarginLayoutParams(w, h) }
class LinearLayout(c: android.content.Context) : ViewGroup(c) {
    var orientation = 0; var gravity = 0
    class LayoutParams(w: Int, h: Int, weight: Float = 0f) : ViewGroup.MarginLayoutParams(w, h)
    companion object { const val VERTICAL = 1; const val HORIZONTAL = 0 }
}
class GridLayout(c: android.content.Context) : ViewGroup(c) {
    var columnCount = 0; var rowCount = 0
    class Spec
    class LayoutParams(r: Spec, c: Spec) : ViewGroup.MarginLayoutParams(0, 0)
    companion object { const val UNDEFINED = Int.MIN_VALUE; @JvmStatic fun spec(s: Int, w: Float) = Spec() }
}
class Toast { fun show() {}
    companion object { const val LENGTH_SHORT = 0; @JvmStatic fun makeText(c: android.content.Context, t: CharSequence, d: Int) = Toast() } }
