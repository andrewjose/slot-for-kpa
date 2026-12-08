package fyi.slot.konkr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import fyi.slot.konkr.SlotLog as Log

/**
 * The PS2 shelf is a launcher, like the PSP's and N64's: slot. shows the
 * games and hands each one to the ARMSX2 app (Andrew, 2026-12-05). ARMSX2's
 * BootSplashActivity is exported with VIEW filters for content:// URIs
 * ("Launchers send content:// URIs") and forwards the data, type and read
 * grant to its Main activity, which boots the disc.
 *
 * The activity's class keeps the com.armsx2 namespace in every build; only
 * the package differs: the stable release, the nightly, and the Play Store one.
 */
internal object Armsx2Handoff {
    private const val TAG = "SlotArmsx2Handoff"
    /** Tried in this order: the first one installed gets the game. */
    val PACKAGES = listOf("com.armsx2", "com.armsx2.nightly", "come.nanodata.armsx2")
    const val ACTIVITY = "com.armsx2.BootSplashActivity"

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

    /** Starts the game in ARMSX2; false when no ARMSX2 is installed or it refuses it. */
    fun launch(context: Context, uri: Uri): Boolean {
        val packageName = installedPackage(context) ?: return false
        return try {
            context.startActivity(intent(packageName, uri))
            Log.i(TAG, "PS2 game handed to $packageName")
            true
        } catch (error: Exception) {
            Log.w(TAG, "ARMSX2 refused the game", error)
            false
        }
    }
}
