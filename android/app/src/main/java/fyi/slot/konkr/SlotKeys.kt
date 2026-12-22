package fyi.slot.konkr

import android.app.Activity
import android.app.Dialog
import android.view.KeyEvent
import fyi.slot.konkr.ui.SlotNoticeBanner
import fyi.slot.konkr.ui.SlotSkin

/**
 * A controller key as slot.'s menus read it, for the pages Android draws
 * (Apps, slot.'s dialogs, the RetroAchievements account). The shelf follows
 * Settings > Controls; these pages read Android's codes as they came, so a
 * player with A and B swapped launched an app with B (issue #123).
 */
internal object SlotKeys {
    /** A controller key with no slot. button: the page ignores it. */
    const val NONE = -1

    @JvmStatic private external fun nativeMenuKey(device: Int, code: Int): Int

    /** Settings > Controls > Swap Menu A/B (upstream #127). */
    @JvmStatic private external fun nativeMenuSwap(): Boolean

    /** Whether the menus read A and B the other way round. */
    fun menuSwap(): Boolean = try { nativeMenuSwap() } catch (_: UnsatisfiedLinkError) { false }

    /** The keycap a legend shows for `key`: A and B trade places when swapped,
     *  as the shelf's own hints do (controls::menu_keycap). */
    fun cap(key: String): String = SlotSkin.cap(key, menuSwap())

    /**
     * A key that reached [dialog] while it fades out: to the screen under it (upstream f9fcb30c), but only when
     * that is what the player sees. With another page open (the one below, or the next one) it is dropped, or a
     * second A would act on the shelf behind that page. So are a held key's repeats.
     */
    fun afterClose(activity: Activity, dialog: Dialog, event: KeyEvent): Boolean {
        if (activity.isFinishing || activity.isDestroyed || event.repeatCount > 0 ||
            SlotNoticeBanner.hasOtherDialog(activity, dialog)) return true
        return activity.dispatchKeyEvent(event)
    }

    /**
     * The slot. button (its Android code) that `event`'s key is, as on the
     * shelf. Keys not from a controller (touch Back, a keyboard) and D-pad
     * keys Android made from a stick stay as they are.
     */
    fun menuCode(event: KeyEvent): Int {
        val code = event.keyCode
        val device = event.device ?: return code
        if (device.isVirtual || event.deviceId <= 0) return code
        if ((event.flags and KeyEvent.FLAG_FALLBACK) != 0) return code
        val dpad = code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN ||
            code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
        if (!dpad && !KeyEvent.isGamepadButton(code)) return code
        return try {
            nativeMenuKey(event.deviceId, code)
        } catch (_: UnsatisfiedLinkError) {
            code
        }
    }
}
