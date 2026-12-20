package fyi.slot.konkr

import android.content.Context
import fyi.slot.konkr.SlotLog as Log
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/**
 * Andrew's personal build carries his default wallpaper as
 * assets/personal/wallpaper.png, added after CI like his BIOS (it is not his
 * art, so it never goes in the public repo or a release). On a fresh install
 * it becomes Wallpapers/user.png before slot. reads its settings, and the
 * fresh-install settings then show it (Settings::load_for_device).
 *
 * 3.0.21 (Andrew, 2026-12-15): an install that already has settings gets it
 * once too, unless he picked a wallpaper of his own. Rust reads the
 * PENDING_FILE this leaves, saves the choice, and removes the file.
 */
internal object PersonalDefaults {
    private const val TAG = "SlotPersonal"
    const val WALLPAPER_ASSET = "personal/wallpaper.png"
    /** Equal to slot_android::settings::PERSONAL_WALLPAPER_PENDING. */
    const val PENDING_FILE = "personal-wallpaper.pending"
    /** Written once the question has been settled, so it is asked only once. */
    const val DONE_FILE = "personal-wallpaper-applied"

    /** Written once Fast Forward Sound has been forced Off (Andrew, 2026-12-20: "force it to off on update"). */
    const val FF_SOUND_DONE_FILE = "personal-ff-sound-off-applied"

    enum class Once { SKIP, WRITE_AND_PENDING, PENDING_ONLY }

    /** The settings JSON with the Fast Forward Sound switch set to Off; null when it already is, or is unreadable.
     *  Pure, for the JVM tests. */
    fun withFfSoundOff(settingsJson: String): String? {
        val obj = try { JSONObject(settingsJson) } catch (_: Exception) { return null }
        if (obj.has("ff_sound") && !obj.optBoolean("ff_sound", true)) return null
        obj.put("ff_sound", false)
        return obj.toString()
    }

    /** Personal build only (it carries the wallpaper asset): once per install, turn Fast Forward Sound Off in the
     *  saved settings before slot. reads them. A later switch back On by hand is kept (the marker stops a repeat). */
    private fun forceFfSoundOff(context: Context, root: File) {
        val done = File(root, FF_SOUND_DONE_FILE)
        if (done.exists()) return
        try {
            context.assets.open(WALLPAPER_ASSET).use { it.read() } // present only in the personal build
        } catch (_: Exception) {
            return
        }
        try {
            val settings = File(root, SlotOrientation.SETTINGS_FILE)
            val updated = withFfSoundOff(settings.readText(Charsets.UTF_8))
            if (updated != null) {
                val file = AtomicFile(settings)
                val out = file.startWrite()
                try {
                    out.write(updated.toByteArray(Charsets.UTF_8))
                    file.finishWrite(out)
                } catch (error: Exception) {
                    file.failWrite(out)
                    throw error
                }
            }
            done.writeText("1")
            Log.i(TAG, "Updated install: Fast Forward Sound forced Off")
        } catch (error: Exception) {
            Log.w(TAG, "Fast Forward Sound not changed on this update", error)
        }
    }

    /** What an updated install gets. Pure, for the JVM tests: [settingsJson] is
     *  the settings file, [existing] the bytes of Wallpapers/user.png if any. */
    fun onceDecision(settingsJson: String?, existing: ByteArray?, asset: ByteArray): Once {
        val pick = try { JSONObject(settingsJson ?: "{}").opt("wallpaper") } catch (_: Exception) { null }
        if (pick is JSONObject) {
            // {"file": "name.png"}: his own picture, or already this one.
            return Once.SKIP
        }
        if (existing != null) return if (existing.contentEquals(asset)) Once.PENDING_ONLY else Once.SKIP
        return Once.WRITE_AND_PENDING
    }

    fun seed(context: Context) {
        val root = context.filesDir
        val target = File(root, "Wallpapers/user.png")
        if (File(root, SlotOrientation.SETTINGS_FILE).exists()) {
            forceFfSoundOff(context, root)
            updatedInstall(context, root, target)
            return
        }
        if (target.exists()) return
        val bytes = try {
            context.assets.open(WALLPAPER_ASSET).use { it.readBytes() }
        } catch (_: FileNotFoundException) {
            return // the public build: no personal wallpaper
        } catch (error: Exception) {
            Log.w(TAG, "Personal wallpaper unreadable", error)
            return
        }
        try {
            target.parentFile?.mkdirs()
            val file = AtomicFile(target)
            val out = file.startWrite()
            try {
                out.write(bytes)
                file.finishWrite(out)
            } catch (error: Exception) {
                file.failWrite(out)
                throw error
            }
            Log.i(TAG, "Fresh install: personal wallpaper in place")
        } catch (error: Exception) {
            Log.w(TAG, "Personal wallpaper not written", error)
        }
    }

    private fun updatedInstall(context: Context, root: File, target: File) {
        val done = File(root, DONE_FILE)
        if (done.exists()) return
        val asset = try {
            context.assets.open(WALLPAPER_ASSET).use { it.readBytes() }
        } catch (_: FileNotFoundException) {
            return // the public build
        } catch (error: Exception) {
            Log.w(TAG, "Personal wallpaper unreadable", error)
            return
        }
        try {
            val settings = File(root, SlotOrientation.SETTINGS_FILE).readText(Charsets.UTF_8)
            val existing = if (target.isFile) target.readBytes() else null
            val once = onceDecision(settings, existing, asset)
            if (once == Once.WRITE_AND_PENDING) {
                target.parentFile?.mkdirs()
                val file = AtomicFile(target)
                val out = file.startWrite()
                try {
                    out.write(asset)
                    file.finishWrite(out)
                } catch (error: Exception) {
                    file.failWrite(out)
                    throw error
                }
            }
            if (once != Once.SKIP) File(root, PENDING_FILE).writeText("1")
            done.writeText("1")
            Log.i(TAG, "Updated install: personal wallpaper $once")
        } catch (error: Exception) {
            Log.w(TAG, "Personal wallpaper not applied on this update", error)
        }
    }
}
