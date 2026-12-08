package fyi.slot.konkr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import fyi.slot.konkr.SlotLog as Log

/**
 * The N64 shelf is a launcher, like the PSP's: slot. shows the games and
 * hands each one to the Joey64 app (Andrew, 2026-11-30). Joey64's README
 * documents frontend launches: its MainActivity, ACTION_VIEW with the
 * game's content:// URI and read permission, no extras. A game started this
 * way never loads Joey64's automatic state, and quitting returns here.
 */
internal object Joey64Handoff {
    private const val TAG = "SlotJoey64Handoff"
    const val PACKAGE = "com.joeysretro.joey64"
    const val ACTIVITY = "com.joeysretro.joey64.MainActivity"

    fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun intent(uri: Uri): Intent = Intent(Intent.ACTION_VIEW).apply {
        component = ComponentName(PACKAGE, ACTIVITY)
        setDataAndType(uri, "application/octet-stream")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    /** Starts the game in Joey64; false when Joey64 isn't installed or refuses it. */
    fun launch(context: Context, uri: Uri): Boolean {
        if (!installed(context)) return false
        return try {
            context.startActivity(intent(uri))
            Log.i(TAG, "N64 game handed to Joey64")
            true
        } catch (error: Exception) {
            Log.w(TAG, "Joey64 refused the game", error)
            false
        }
    }
}
