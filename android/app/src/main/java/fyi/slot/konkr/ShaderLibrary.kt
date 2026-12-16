package fyi.slot.konkr

import android.content.Context
import fyi.slot.konkr.SlotLog as Log
import java.io.File
import org.json.JSONObject

/**
 * Stages a bundled koko-aio shader set (personal APK only) from
 * assets/shaders/koko/ into filesDir/Shaders/koko/, where the native runner
 * reads it (nativeSetShaderRoot). The public build ships no such assets:
 * seedKoko then returns null and nothing changes. Called from the same
 * single-thread executor as the BIOS seeding.
 */
internal object ShaderLibrary {
    private const val TAG = "SlotShaders"
    private const val ASSET_DIR = "shaders/koko"
    private const val SHA_FILE = ".manifest-sha"

    /** Whether the bundled set must be copied: only when the APK has a set
     *  (its manifest sha is known) that differs from the installed one. */
    internal fun needsCopy(assetSha: String?, installedSha: String?): Boolean =
        assetSha != null && assetSha != installedSha

    /** The installed koko directory, or null when this build has no bundle or the copy failed. */
    fun seedKoko(context: Context): File? {
        try {
            val assets = context.assets
            if (assets.list(ASSET_DIR).isNullOrEmpty()) {
                Log.i(TAG, "Bundled koko shaders: none")
                return null
            }
            val manifestText = assets.open("$ASSET_DIR/manifest.json").use { it.readBytes().toString(Charsets.UTF_8) }
            val manifest = JSONObject(manifestText)
            val sha = manifest.optString("sha256", "").ifEmpty { null }
            val shaders = File(context.filesDir, "Shaders")
            val dir = File(shaders, "koko")
            val installed = File(dir, SHA_FILE).takeIf { it.isFile }?.readText()?.trim()
            if (sha == null) {
                Log.w(TAG, "Bundled koko manifest has no sha256: not installed")
                return null
            }
            if (!needsCopy(sha, installed)) return dir
            val started = System.nanoTime()
            val tmp = File(shaders, ".koko.tmp")
            val old = File(shaders, ".koko.old")
            tmp.deleteRecursively()
            old.deleteRecursively()
            if (!tmp.mkdirs()) throw java.io.IOException("cannot create $tmp")
            val paths = linkedSetOf("manifest.json", "LICENSE", "NOTICE.txt")
            val files = manifest.getJSONArray("files")
            for (i in 0 until files.length()) paths.add(files.getJSONObject(i).getString("path"))
            var count = 0
            var bytes = 0L
            for (path in paths) {
                // Same rule as add_koko.py: nothing absolute, nothing that climbs out.
                require(!path.startsWith("/") && path.split('/').none { it == ".." || it.isEmpty() }) { "bad path $path" }
                val target = File(tmp, path)
                target.parentFile?.mkdirs()
                assets.open("$ASSET_DIR/$path").use { input ->
                    target.outputStream().use { bytes += input.copyTo(it); count++ }
                }
            }
            File(tmp, SHA_FILE).writeText(sha)
            if (dir.exists() && !dir.renameTo(old)) throw java.io.IOException("cannot move $dir aside")
            if (!tmp.renameTo(dir)) {
                old.renameTo(dir) // put the previous set back
                throw java.io.IOException("cannot install $dir")
            }
            old.deleteRecursively()
            Log.i(TAG, "Bundled koko shaders installed: $count files, $bytes bytes, " +
                "${(System.nanoTime() - started) / 1_000_000} ms")
            return dir
        } catch (error: Exception) {
            Log.e(TAG, "Bundled koko shaders failed", error)
            return null
        }
    }
}
