@file:Suppress("unused", "UNUSED_PARAMETER")

package android.view
class Display { val displayId = 0; companion object { const val DEFAULT_DISPLAY = 0 } }
class Window { fun addFlags(f: Int) {} }
object WindowManager { object LayoutParams { const val FLAG_NOT_FOCUSABLE = 8; const val FLAG_KEEP_SCREEN_ON = 128 } }
object Gravity { const val CENTER = 17; const val CENTER_VERTICAL = 16 }
object HapticFeedbackConstants { const val VIRTUAL_KEY = 1 }
class MotionEvent { val actionMasked = 0; val x = 0f; val y = 0f; val eventTime = 0L
    companion object { const val ACTION_DOWN = 0; const val ACTION_UP = 1; const val ACTION_MOVE = 2; const val ACTION_CANCEL = 3 } }
open class View(context: android.content.Context) {
    val context: android.content.Context = context
    val resources: android.content.res.Resources = android.content.res.Resources()
    val width = 0; val height = 0
    var visibility = 0
    var background: android.graphics.drawable.Drawable? = null
    fun setPadding(l: Int, t: Int, r: Int, b: Int) {}
    fun setBackgroundColor(c: Int) {}
    fun setOnClickListener(l: (View) -> Unit) {}
    fun setOnTouchListener(l: (View, MotionEvent) -> Boolean) {}
    fun performHapticFeedback(c: Int) = true
    fun invalidate() {}
    fun requestLayout() {}
    fun post(r: Runnable) = true
    fun postDelayed(r: Runnable, ms: Long) = true
    fun postDelayed(r: () -> Unit, ms: Long) = true
    fun postOnAnimation(r: Runnable) {}
    fun removeCallbacks(r: Runnable) = true
    fun setMeasuredDimension(w: Int, h: Int) {}
    open fun onDraw(canvas: android.graphics.Canvas) {}
    open fun onTouchEvent(event: MotionEvent) = false
    open fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {}
    open fun onAttachedToWindow() {}
    open fun onDetachedFromWindow() {}
    object MeasureSpec { @JvmStatic fun getSize(s: Int) = 0 }
    companion object { const val INVISIBLE = 4 }
}
open class ViewGroup(c: android.content.Context) : View(c) {
    fun addView(v: View, p: LayoutParams) {}
    fun removeAllViews() {}
    open class LayoutParams(var width: Int, var height: Int) {
        companion object { const val MATCH_PARENT = -1; const val WRAP_CONTENT = -2 } }
    open class MarginLayoutParams(w: Int, h: Int) : LayoutParams(w, h) {
        var topMargin = 0
        fun setMargins(l: Int, t: Int, r: Int, b: Int) {} }
}
