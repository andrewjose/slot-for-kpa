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
 *   name <TAB> alternate|names <TAB> Region=FileName;... <TAB> Region=FileName;...
 * Column 3 is the front boxes; the optional column 4 the system's physical
 * media art ("Cart - Front" for N64 / Neo Geo / Disk System, "Disc" for the
 * disc systems), absent in lists published before 2026-12-08.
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

    internal data class Entry(
        val name: String, val alternates: List<String>, val boxes: Map<String, String>,
        /** Cart or disc art by region (column 4); empty when the list has none. */
        val media: Map<String, String> = emptyMap(),
    )

    /** What a lookup is for: the front box, or the cart / disc itself. */
    internal enum class Kind { BOX, MEDIA }

    /** A picked box: the name it was found by, the image, whether it is Japan's. */
    internal data class Box(val name: String, val bytes: ByteArray, val japanese: Boolean)

    private val parsed = HashMap<String, List<Entry>>()
    private val failures = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val askAgainAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val troubles = java.util.concurrent.ConcurrentHashMap<String, LabelNet.Trouble>()

    /** The network came back: a failed list is asked for again. */
    fun networkBack() {
        askAgainAt.clear()
        failures.clear()
    }

    /** A list that found no network is asked for again. */
    fun offlineBack() {
        for ((name, trouble) in troubles) if (trouble.offline) askAgainAt.remove(name)
    }
    private val mediaRechecked = HashSet<String>()

    /** Whether a parsed list carries any cart or disc art (column 4). */
    internal fun hasMedia(entries: List<Entry>): Boolean = entries.any { it.media.isNotEmpty() }

    /** Whether this system's list (fetched if need be) has cart or disc art:
     *  false when it has none yet or cannot be reached. */
    fun mediaListSeen(context: Context, platform: String, shouldContinue: () -> Boolean): Boolean =
        try { index(context, platform, shouldContinue)?.let { hasMedia(it) } ?: false }
        catch (_: java.io.IOException) { false }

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

    private fun regionMap(column: String?): Map<String, String> = column.orEmpty().split(';').mapNotNull {
        val i = it.indexOf('=')
        if (i <= 0 || i == it.length - 1) null else it.substring(0, i) to it.substring(i + 1)
    }.toMap()

    /** A line with neither a box nor media art is dropped; a line with
     *  media art only (empty column 3) is kept. Three-column lists still parse. */
    internal fun parse(text: String): List<Entry> = text.lineSequence().mapNotNull { line ->
        val cols = line.split('\t')
        if (cols.size < 3 || cols[0].isBlank()) return@mapNotNull null
        val boxes = regionMap(cols[2])
        val media = regionMap(cols.getOrNull(3))
        if (boxes.isEmpty() && media.isEmpty()) null
        else Entry(cols[0], cols[1].split('|').filter { it.isNotBlank() }, boxes, media)
    }.toList()

    private fun get(url: String, max: Int, shouldContinue: () -> Boolean): ByteArray? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 9_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "slot-for-android")
        }
        try {
            val code = LabelNet.noting { LabelNet.status(connection) }
            if (code != 200) {
                Log.w(TAG, "HTTP $code for ${url.takeLast(80)}")
                return null
            }
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    if (!shouldContinue()) return null
                    val n = LabelNet.noting { input.read(buf) }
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
        // A list cached before the media column existed is stale once, so a
        // device does not wait up to a week for the new list. At most one
        // extra fetch per run and list (the published list may still be old).
        val legacy = fresh && CartArt.wantsMedia(platform) && name !in mediaRechecked &&
            !hasMedia(parse(file.readText(Charsets.UTF_8)))
        if (legacy) mediaRechecked.add(name)
        val mark = LabelNet.peek()
        if ((!fresh || legacy) && shouldContinue()) {
            val wait = (askAgainAt[name] ?: 0L) - android.os.SystemClock.elapsedRealtime()
            if (wait <= 0L) {
                LabelNet.restore(null)
                val bytes = try { LabelNet.noting { get(INDEX + name, MAX_INDEX, shouldContinue) } } catch (error: Exception) {
                    Log.w(TAG, "Art index $name unavailable", error); null
                }
                val trouble = LabelNet.peek()
                LabelNet.restore(mark)
                if (bytes != null && bytes.isNotEmpty()) {
                    // Whole or not at all: a cut-off copy must never pass for a week's list.
                    try {
                        val part = File(file.parentFile, "$name.part")
                        part.writeBytes(bytes)
                        if (!part.renameTo(file)) { file.writeBytes(bytes); part.delete() }
                    } catch (_: Exception) {}
                    askAgainAt.remove(name)
                    failures.remove(name)
                } else if (shouldContinue()) {
                    val delay = if (trouble?.offline == true) LabelNet.offlineDelayMs(1) else {
                        val count = (failures[name] ?: 0) + 1
                        failures[name] = count
                        LabelNet.delayMs(count, trouble?.retryAfterMs ?: 0L, trouble?.busy == true)
                    }
                    askAgainAt[name] = android.os.SystemClock.elapsedRealtime() + delay
                    if (trouble != null) {
                        troubles[name] = trouble
                        LabelNet.failed(trouble)
                    } else troubles.remove(name)
                }
            } else {
                LabelNet.failed((troubles[name] ?: LabelNet.Trouble()).copy(retryAfterMs = wait))
            }
        }
        // A stored copy answers.
        if (file.isFile && file.length() in 1..MAX_INDEX.toLong()) LabelNet.restore(mark)
        // Out of reach (offline, GitHub down): a retry later, never a miss.
        if (!file.isFile || file.length() !in 1..MAX_INDEX.toLong()) {
            throw java.io.IOException("LaunchBox list $name unavailable")
        }
        return parse(file.readText(Charsets.UTF_8)).also { parsed[name] = it }
    }

    /** Which region's box: Japan's for a Japanese or translated disc, else
     *  the disc's own region's, then North America's, the world's, Europe's. */
    internal fun pickRegion(boxes: Map<String, String>, filename: String): String? {
        // The same explicit tag as the Home case shape (HomeCartLabels.artRegion).
        val own = HomeCartLabels.artRegion(filename)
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

    private fun art(entry: Entry, kind: Kind) = if (kind == Kind.BOX) entry.boxes else entry.media

    /** The closest game's art of this kind for a file name, or null. Only
     *  games that have such art compete, so a game with media art alone
     *  never hides a better-named game's box. */
    internal fun choose(entries: List<Entry>, filename: String, kind: Kind = Kind.BOX): Pair<Entry, String>? {
        val (entry, region, score) = pick(entries, filename, kind) ?: return null
        Log.i(TAG, "GUESS ${kind.name.lowercase()} ${filename.take(70)} -> ${entry.name} [$region] %.2f".format(score))
        return entry to region
    }

    /** choose() without the log line (pure, for tests). */
    internal fun pick(entries: List<Entry>, filename: String, kind: Kind): Triple<Entry, String, Double>? {
        val having = entries.filter { art(it, kind).isNotEmpty() }
        val known = having.withIndex().flatMap { (i, e) ->
            (listOf(e.name) + e.alternates).map { ArtGuess.Known(it, tag = i.toString()) }
        }
        val best = ArtGuess.rank(ArtGuess.Clues(filename), known, 1).firstOrNull() ?: return null
        val entry = having.getOrNull(best.known.tag.toIntOrNull() ?: return null) ?: return null
        val region = pickRegion(art(entry, kind), filename) ?: return null
        return Triple(entry, region, best.score.toDouble())
    }

    private fun imageUrl(file: String) = IMAGES + file.split('/').joinToString("/") {
        java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
    }

    /** The game's box (Kind.BOX) or cart / disc art (Kind.MEDIA), or null when
     *  LaunchBox has none for it. Throws IOException when the list or the
     *  image is out of reach, so the disc is asked again later instead of
     *  being written off. */
    fun fetch(context: Context, platform: String, filename: String, kind: Kind,
              shouldContinue: () -> Boolean): Box? {
        val entries = index(context, platform, shouldContinue) ?: return null
        val (entry, region) = choose(entries, filename, kind) ?: return null
        val file = art(entry, kind)[region] ?: return null
        val bytes = get(imageUrl(file), MAX_IMAGE, shouldContinue)
            ?: if (shouldContinue()) throw java.io.IOException("LaunchBox image unavailable") else return null
        return Box(entry.name, bytes, region == "Japan")
    }

    fun box(context: Context, platform: String, filename: String, shouldContinue: () -> Boolean): Box? =
        fetch(context, platform, filename, Kind.BOX, shouldContinue)
}
