package fyi.slot.konkr

import android.content.Context
import fyi.slot.konkr.SlotLog as Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Box art from the LaunchBox Games Database, for discs libretro-thumbnails
 * has no box for (Andrew, 2026-11-29: Gundam Battle Universe, Assault
 * Survive, SEED Rengou Portable and Tales NDX on PSP).
 *
 * The fork's "LaunchBox art index" workflow cuts LaunchBox's daily database
 * down to one small list per system (tools/launchbox-index/build.py),
 * published as assets of the "art-index" release:
 *   name <TAB> alternate|names <TAB> Region=FileName;Region=FileName
 * The image is https://images.launchbox-app.com/<FileName>. A Japanese or
 * translated disc prefers the Japanese box.
 */
internal object LaunchBoxArt {
    private const val TAG = "SlotLaunchBoxArt"
    private const val INDEX = "https://github.com/andrewjose/slot-for-kpa/releases/download/art-index/"
    private const val IMAGES = "https://images.launchbox-app.com/"
    private const val FRESH_MS = 7L * 24 * 60 * 60 * 1000
    private const val MAX_INDEX = 8 * 1024 * 1024
    private const val MAX_IMAGE = 8 * 1024 * 1024

    internal data class Entry(val name: String, val alternates: List<String>, val boxes: Map<String, String>)

    /** A picked box: the name it was found by, the image, whether it is Japan's. */
    internal data class Box(val name: String, val bytes: ByteArray, val japanese: Boolean)

    private val parsed = HashMap<String, List<Entry>>()
    private var failedAt = HashMap<String, Long>()

    private fun systemFile(platform: String): String? = when (platform) {
        Systems.PSP -> "launchbox-psp.tsv"
        Systems.PSX -> "launchbox-psx.tsv"
        Systems.TGCD -> "launchbox-tgcd.tsv"
        Systems.NEOGEO -> "launchbox-neogeo.tsv"
        Systems.N64 -> "launchbox-n64.tsv"
        Systems.PS2 -> "launchbox-ps2.tsv"
        Systems.FDS -> "launchbox-fds.tsv"
        Systems.SATURN -> "launchbox-saturn.tsv"
        Systems.DREAMCAST -> "launchbox-dreamcast.tsv"
        else -> null
    }

    internal fun parse(text: String): List<Entry> = text.lineSequence().mapNotNull { line ->
        val cols = line.split('\t')
        if (cols.size < 3 || cols[0].isBlank()) return@mapNotNull null
        val boxes = cols[2].split(';').mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0 || i == it.length - 1) null else it.substring(0, i) to it.substring(i + 1)
        }.toMap()
        if (boxes.isEmpty()) null
        else Entry(cols[0], cols[1].split('|').filter { it.isNotBlank() }, boxes)
    }.toList()

    private fun get(url: String, max: Int, shouldContinue: () -> Boolean): ByteArray? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 9_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "slot-for-android")
        }
        try {
            if (connection.responseCode != 200) {
                Log.w(TAG, "HTTP ${connection.responseCode} for ${url.takeLast(80)}")
                return null
            }
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    if (!shouldContinue()) return null
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > max) return null
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    /** This system's list: a week-old copy is used as is; null when out of reach. */
    fun index(context: Context, platform: String, shouldContinue: () -> Boolean): List<Entry>? {
        val name = systemFile(platform) ?: return null
        parsed[name]?.let { return it }
        val file = File(File(context.cacheDir, "slot-art-catalogs").apply { mkdirs() }, name)
        val fresh = file.isFile && file.length() in 1..MAX_INDEX.toLong() &&
            System.currentTimeMillis() - file.lastModified() < FRESH_MS
        if (!fresh && shouldContinue()) {
            val last = failedAt[name] ?: 0L
            if (last == 0L || android.os.SystemClock.elapsedRealtime() - last > 600_000L) {
                val bytes = try { get(INDEX + name, MAX_INDEX, shouldContinue) } catch (error: Exception) {
                    Log.w(TAG, "Art index $name unavailable", error); null
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    // Whole or not at all: a cut-off copy must never pass for a week's list.
                    try {
                        val part = File(file.parentFile, "$name.part")
                        part.writeBytes(bytes)
                        if (!part.renameTo(file)) { file.writeBytes(bytes); part.delete() }
                    } catch (_: Exception) {}
                } else {
                    failedAt[name] = android.os.SystemClock.elapsedRealtime()
                }
            }
        }
        // Out of reach (offline, GitHub down): a retry later, never a miss.
        if (!file.isFile || file.length() !in 1..MAX_INDEX.toLong()) {
            throw java.io.IOException("LaunchBox list $name unavailable")
        }
        return parse(file.readText(Charsets.UTF_8)).also { parsed[name] = it }
    }

    /** Which region's box: Japan's for a Japanese or translated disc, else
     *  the disc's own region's, then North America's, the world's, Europe's. */
    internal fun pickRegion(boxes: Map<String, String>, filename: String): String? {
        val own = ArtGuess.regionOf(filename)
        val japanese = own == "JAPAN" || (own == null && ArtGuess.translated(filename))
        val order = buildList {
            if (japanese) add("Japan")
            when (own) {
                "USA" -> add("North America")
                "EUROPE" -> add("Europe")
                else -> {}
            }
            addAll(listOf("North America", "United States", "World", "Europe", "Japan", "Any"))
        }
        return order.firstOrNull { it in boxes } ?: boxes.keys.firstOrNull()
    }

    /** The closest game's box for a disc file name, or null. */
    internal fun choose(entries: List<Entry>, filename: String): Pair<Entry, String>? {
        val known = entries.withIndex().flatMap { (i, e) ->
            (listOf(e.name) + e.alternates).map { ArtGuess.Known(it, tag = i.toString()) }
        }
        val best = ArtGuess.rank(ArtGuess.Clues(filename), known, 1).firstOrNull() ?: return null
        val entry = entries.getOrNull(best.known.tag.toIntOrNull() ?: return null) ?: return null
        val region = pickRegion(entry.boxes, filename) ?: return null
        Log.i(TAG, "GUESS ${filename.take(70)} -> ${entry.name} [$region] %.2f".format(best.score))
        return entry to region
    }

    /** The disc's box, or null when LaunchBox has none for it. Throws
     *  IOException when the list or the image is out of reach, so the disc
     *  is asked again later instead of being written off. */
    fun box(context: Context, platform: String, filename: String, shouldContinue: () -> Boolean): Box? {
        val entries = index(context, platform, shouldContinue) ?: return null
        val (entry, region) = choose(entries, filename) ?: return null
        val file = entry.boxes[region] ?: return null
        val url = IMAGES + file.split('/').joinToString("/") {
            java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        val bytes = get(url, MAX_IMAGE, shouldContinue)
            ?: if (shouldContinue()) throw java.io.IOException("LaunchBox cover unavailable") else return null
        return Box(entry.name, bytes, region == "Japan")
    }
}
