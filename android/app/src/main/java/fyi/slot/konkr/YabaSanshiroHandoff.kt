package fyi.slot.konkr

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import fyi.slot.konkr.SlotLog as Log

/**
 * The Saturn shelf is a launcher, like the PSP's, N64's and PS2's: slot. shows
 * the games and hands each one to YabaSanshiro 2 (Andrew, 2026-12-08).
 *
 * How the game goes in (from the forum evidence in TapiocaFox/Daijishou issue
 * 562, NOT checked against YabaSanshiro's own source, which could not be
 * fetched): the activity org.uoyabause.android.Yabause started with ACTION_MAIN
 * (its developer: "only supports MAIN, not VIEW") and the game as a String
 * extra, either
 *  - org.uoyabause.android.FileNameEx: an absolute file path (older Androids), or
 *  - org.uoyabause.android.FileNameUri: a content:// URI string (reported to fix
 *    launches on Android 12 and 13; ES-DE passes its %ROMSAF% there).
 * An extra carries no permission, so the URI also rides in the intent's
 * ClipData with FLAG_GRANT_READ_URI_PERMISSION: the grant covers that one
 * document only. A cue sheet's .bin tracks and a multi-file image are not
 * covered by it (YabaSanshiro may fail to open those through SAF).
 *
 * The Pro build is preferred, then the free one; both keep the same class.
 */
internal object YabaSanshiroHandoff {
    private const val TAG = "SlotYabaSanshiroHandoff"
    /** Tried in this order: the first one installed gets the game. */
    val PACKAGES = listOf("org.devmiyax.yabasanshioro2.pro", "org.devmiyax.yabasanshioro2")
    const val ACTIVITY = "org.uoyabause.android.Yabause"
    const val EXTRA_PATH = "org.uoyabause.android.FileNameEx"
    const val EXTRA_URI = "org.uoyabause.android.FileNameUri"
    /** The last Android that gets a path (R, API 30): from API 31 only the URI. */
    private const val LAST_PATH_SDK = 30
    private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

    fun installedPackage(context: Context): String? = PACKAGES.firstOrNull { name ->
        try {
            context.packageManager.getPackageInfo(name, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    /** "primary:ROMs/saturn/Game.cue" -> /storage/emulated/0/ROMs/saturn/Game.cue;
     *  "1A2B-3C4D:Games/x.chd" -> /storage/1A2B-3C4D/Games/x.chd; null when the
     *  id names no volume, no file, or climbs out with "..". */
    internal fun pathOfDocumentId(id: String): String? {
        val volume = id.substringBefore(':', "")
        val relative = id.substringAfter(':', "").trim('/')
        if (volume.isEmpty() || relative.isEmpty() || relative.split('/').any { it == ".." }) return null
        return if (volume == "primary") "/storage/emulated/0/$relative" else "/storage/$volume/$relative"
    }

    /** The absolute path of a document on shared or removable storage, or null
     *  (a cloud provider, a downloads document...). */
    internal fun externalPath(uri: Uri): String? = try {
        if (uri.authority != EXTERNAL_STORAGE) null
        else pathOfDocumentId(DocumentsContract.getDocumentId(uri))
    } catch (_: Exception) {
        null
    }

    /** The extra that carries the game: a path up to Android 11 when the
     *  document resolves to one, else the URI string. Returns name to value. */
    internal fun gameExtra(sdk: Int, uri: String, path: String?): Pair<String, String> =
        if (path != null && sdk <= LAST_PATH_SDK) EXTRA_PATH to path else EXTRA_URI to uri

    fun intent(packageName: String, uri: Uri, sdk: Int = Build.VERSION.SDK_INT): Intent {
        val (name, value) = gameExtra(sdk, uri.toString(), externalPath(uri))
        return Intent(Intent.ACTION_MAIN).apply {
            setClassName(packageName, ACTIVITY)
            putExtra(name, value)
            // The grant rides on the ClipData: an extra is not a permission carrier.
            clipData = ClipData.newRawUri("game", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
    }

    /** Starts the game in YabaSanshiro 2; false when neither build is installed
     *  or it refuses the game. */
    fun launch(context: Context, uri: Uri): Boolean {
        val packageName = installedPackage(context) ?: return false
        return try {
            context.startActivity(intent(packageName, uri))
            Log.i(TAG, "Saturn game handed to $packageName")
            true
        } catch (error: Exception) {
            Log.w(TAG, "YabaSanshiro 2 refused the game", error)
            false
        }
    }
}
