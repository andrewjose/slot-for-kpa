@file:Suppress("unused", "UNUSED_PARAMETER")

package android.app
open class Dialog(c: android.content.Context) {
    val context: android.content.Context = c
    open fun onCreate(savedInstanceState: android.os.Bundle?) {}
    val window: android.view.Window? = null
    fun setContentView(v: android.view.View) {}
    fun setOnDismissListener(l: (Any) -> Unit) {}
    fun show() {}
    fun dismiss() {}
}
open class Presentation(c: android.content.Context, d: android.view.Display) : Dialog(c)
