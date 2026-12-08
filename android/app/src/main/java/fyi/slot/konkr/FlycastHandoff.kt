package fyi.slot.konkr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import fyi.slot.konkr.SlotLog as Log

/**
 * The Dreamcast shelf is a launcher, like the PSP's, N64's and PS2's: slot.
 * shows the games and hands each one to the standalone Flycast app (Andrew,
 * 2026-12-08; this is not libretro's flycast core).
 *
 * From Flycast's source (shell/android-studio/flycast/src/main/AndroidManifest.xml
 * and BaseGLActivity.java): com.flycast.emulator.MainActivity is an exported
 * activity-alias of NativeGLActivity with an ACTION_VIEW filter, and onCreate
 * reads intent.getData() and passes the string to native code
 * (JNIdc.setGameUri). The manifest's VIEW filter only matches file:// URIs and
 * *.gdi/.chd/.cdi/.cue/.lst/.bin/.dat/.zip/.7z paths, but an explicit component
 * skips the filter. NOT verified: that Flycast's native code opens a
 * content:// document (it does not call takePersistableUriPermission, so it
 * relies on the grant that rides with this intent), and that a .gdi or .cue
 * opened through one content URI can reach its sibling track files (a CHD or
 * CDI is one file and needs none).
 *
 * The release package is com.flycast.emulator. com.flycast.emulator.debug is a
 * guess at the debug build's id (the usual ".debug" suffix); the class name
 * keeps the com.flycast.emulator namespace in every package.
 */
internal object FlycastHandoff {
    private const val TAG = "SlotFlycastHandoff"
    /** Tried in this order: the first one installed gets the game. */
    val PACKAGES = listOf("com.flycast.emulator", "com.flycast.emulator.debug")
    const val ACTIVITY = "com.flycast.emulator.MainActivity"

    fun installedPackage(context: Context): String? = PACKAGES.firstOrNull { name ->
        try {
            context.packageManager.getPackageInfo(name, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun intent(packageName: String, uri: Uri): Intent = Intent(Intent.ACTION_VIEW).apply {
        component = ComponentName(packageName, ACTIVITY)
        setDataAndType(uri, "application/octet-stream")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    /** Starts the game in Flycast; false when Flycast isn't installed or refuses it. */
    fun launch(context: Context, uri: Uri): Boolean {
        val packageName = installedPackage(context) ?: return false
        return try {
            context.startActivity(intent(packageName, uri))
            Log.i(TAG, "Dreamcast game handed to $packageName")
            true
        } catch (error: Exception) {
            Log.w(TAG, "Flycast refused the game", error)
            false
        }
    }
}
