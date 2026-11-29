package fyi.slot.konkr
open class MainActivity : android.content.Context() {
    fun nativeTouchAction(action: Int, pressed: Boolean) {}
    fun nativeRewindStatus(): IntArray? = null
    fun nativeRewindPicture(picture: Int): IntArray? = null
    fun nativeRewindTo(picture: Int) {}
    fun nativeRewindScrub(back: Int) {}
    fun nativeLowerScreenShown(shown: Boolean) {}
    fun nativePointerMode(mode: Int) {}
    fun nativePointerMotion(dx: Int, dy: Int) {}
    fun nativePointerAim(x: Int, y: Int, offscreen: Boolean) {}
    fun nativePointerButtons(buttons: Int) {}
    fun nativePointerAvailable(): Int = 0
}
