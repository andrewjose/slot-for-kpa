package fyi.slot.konkr

import java.io.File
import java.io.InputStream
import java.util.Locale

/**
 * A personal build's own cart labels for the pocket systems (WonderSwan and
 * WonderSwan Color, Neo Geo Pocket and Neo Geo Pocket Color): label scans
 * downloaded ahead of time (tools/fork-dev/personal-apk/add_labels.py packs
 * them as assets/personal/labels/<ws|ngp>/<CRC32>.webp, added after CI like
 * the BIOS files). The public APK has none, so nothing here changes it.
 *
 * A cart with no scan of its own keeps a plain text label: the box-art guess
 * (libretro-thumbnails) is no longer used for these systems, because a box
 * letterboxed onto a cart label read as the wrong picture.
 *
 * The pure parts are testable on the JVM; HomeCartLabels does the Android I/O.
 */
internal object PersonalLabels {
    const val DIR = "personal/labels"
    const val VERSION_ASSET = "$DIR/version.txt"

    /** HomeCartLabels' state key, per bundle: set once this bundle's labels were queued. */
    fun resetKey(version: String): String = "_pocket_labels_" + version.ifBlank { "none" }

    private val crcShape = Regex("[0-9A-F]{8}")

    /** The shelf folder a platform's labels are packed under, null for any other system. */
    fun folder(platform: String): String? = when (platform) {
        Systems.WS -> "ws"
        Systems.NGP -> "ngp"
        else -> null
    }

    /** The asset path of a dump's label, or null for another system or a malformed checksum. */
    fun assetPath(platform: String, crc: String): String? {
        val folder = folder(platform) ?: return null
        val key = crc.uppercase(Locale.ROOT)
        return if (crcShape.matches(key)) "$DIR/$folder/$key.webp" else null
    }

    /** The first dump checksum the bundle holds a label for, its bytes (at most `max`). */
    fun find(open: (String) -> InputStream?, platform: String, crcs: List<String>,
             max: Int = 2 * 1024 * 1024): ByteArray? {
        for (crc in crcs) {
            val path = assetPath(platform, crc) ?: return null
            val bytes = try {
                open(path)?.use { it.readNBytesCompat(max + 1) }
            } catch (_: java.io.IOException) { null } ?: continue
            if (bytes.size in 8..max) return bytes
        }
        return null
    }

    private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * Whether `label` is exactly a label the automatic pass saved (its bytes equal the
     * copy the pass keeps per checksum in `realDir`), as opposed to one Cart Studio or
     * the person made, which is never touched.
     */
    fun isUnchangedAuto(label: File, realDir: File, crcs: List<String>): Boolean {
        if (!label.isFile) return false
        val mine = try { label.readBytes() } catch (_: java.io.IOException) { return false }
        return crcs.any { crc ->
            val copy = File(realDir, "$crc.png")
            copy.isFile && copy.length() == mine.size.toLong() &&
                try { copy.readBytes().contentEquals(mine) } catch (_: java.io.IOException) { false }
        }
    }
}
