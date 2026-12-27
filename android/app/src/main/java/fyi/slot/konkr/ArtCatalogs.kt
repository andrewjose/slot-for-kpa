package fyi.slot.konkr

import android.content.Context
import android.util.AtomicFile
import fyi.slot.konkr.SlotLog as Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * The official names ArtGuess chooses from, kept a week in the cache and
 * parsed once per app run:
 * - each cart system's No-Intro DAT (libretro-database), with CRCs, so a
 *   guessed game's label is asked for by that game's own CRC;
 * - the PlayStation and PlayStation 2 Redump DATs, for a disc's product code
 *   -> its name;
 * - the box art libretro-thumbnails holds for each disc system (its file
 *   list, from GitHub's API), which is what a disc's label is cut from.
 * A stale copy is used offline; nothing is fetched during gameplay (the
 * label passes only run on the idle shelf).
 */
internal object ArtCatalogs {
    private const val TAG = "SlotArtCatalogs"
    private const val DB = "https://raw.githubusercontent.com/libretro/libretro-database/master/metadat/"
    private const val THUMBS_API = "https://api.github.com/repos/libretro-thumbnails/"
    const val THUMBS_RAW = "https://raw.githubusercontent.com/libretro-thumbnails/"
    private const val MAX_BYTES = 6 * 1024 * 1024
    private const val FRESH_MS = 7L * 24 * 60 * 60 * 1000

    private val dats = mapOf(
        Systems.GB to "no-intro/Nintendo - Game Boy.dat",
        Systems.GBC to "no-intro/Nintendo - Game Boy Color.dat",
        Systems.GBA to "no-intro/Nintendo - Game Boy Advance.dat",
        Systems.NES to "no-intro/Nintendo - Nintendo Entertainment System.dat",
        Systems.SNES to "no-intro/Nintendo - Super Nintendo Entertainment System.dat",
        Systems.MD to "no-intro/Sega - Mega Drive - Genesis.dat",
        Systems.PSX to "redump/Sony - PlayStation.dat",
        Systems.PS2 to "redump/Sony - PlayStation 2.dat",
        Systems.WS to "no-intro/Bandai - WonderSwan.dat",
        WSC to "no-intro/Bandai - WonderSwan Color.dat",
        Systems.NGP to "no-intro/SNK - Neo Geo Pocket.dat",
        NGPC to "no-intro/SNK - Neo Geo Pocket Color.dat",
    )

    /** Catalog keys of the Color DATs: not shelves of their own, their games
     *  are tagged with the shelf they play on (WS, NGP). */
    const val WSC = "WSC"
    const val NGPC = "NGPC"
    private val datShelf = mapOf(WSC to Systems.WS, NGPC to Systems.NGP)

    /** libretro-thumbnails repositories of the pocket carts, mono then Color.
     *  They hold no slot. art set index, so a guessed game's label is its
     *  box art from here (HomeCartLabels.guessLabel). */
    val cartThumbRepos = mapOf(
        Systems.WS to listOf("Bandai_-_WonderSwan", "Bandai_-_WonderSwan_Color"),
        Systems.NGP to listOf("SNK_-_Neo_Geo_Pocket", "SNK_-_Neo_Geo_Pocket_Color"),
    )

    /** Whether any DAT names this shelf's games: without one nothing can be
     *  guessed, and that is a final answer, not an outage. */
    fun hasCartCatalog(platform: String): Boolean = dats.containsKey(platform)

    /** A catalog key's DAT path under libretro-database's metadat/ (tests). */
    internal fun datPath(key: String): String? = dats[key]

    /** The shelf a catalog key's games are tagged with. */
    internal fun datTag(key: String): String = datShelf[key] ?: key

    /** The repositories to look in for a cart: its own generation's first
     *  (.wsc, .ngc and .ngpc are the Color ones). */
    fun cartThumbRepoOrder(platform: String, filename: String): List<String> {
        val repos = cartThumbRepos[platform] ?: return emptyList()
        val ext = filename.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        return if (ext == "wsc" || ext == "ngc" || ext == "ngpc") repos.reversed() else repos
    }

    /** A pocket cart's picture in libretro-thumbnails: dir is Named_Boxarts,
     *  Named_Titles or Named_Snaps. */
    fun cartThumbUrl(repo: String, dir: String, name: String): String {
        val file = java.net.URLEncoder.encode("${ArtGuess.thumbnailName(name)}.png", "UTF-8").replace("+", "%20")
        return "$THUMBS_RAW$repo/master/$dir/$file"
    }

    /** libretro-thumbnails repository of each disc system. */
    val thumbRepos = mapOf(
        Systems.PSX to "Sony_-_PlayStation",
        Systems.TGCD to "NEC_-_PC_Engine_CD_-_TurboGrafx-CD",
        Systems.PSP to "Sony_-_PlayStation_Portable",
        Systems.N64 to "Nintendo_-_Nintendo_64",
        Systems.PS2 to "Sony_-_PlayStation_2",
        Systems.NEOGEO to "SNK_-_Neo_Geo",
        Systems.FDS to "Nintendo_-_Family_Computer_Disk_System",
        Systems.SATURN to "Sega_-_Saturn",
        Systems.DREAMCAST to "Sega_-_Dreamcast",
    )

    private val parsed = HashMap<String, List<ArtGuess.Known>>()
    private val failures = HashMap<String, Int>()
    private val askAgainAt = HashMap<String, Long>()
    /** Catalogs whose last failure was the server's or the network's. */
    private val outages = HashMap<String, LabelNet.Trouble>()

    /** The network came back: a failed catalog is asked for again. */
    @Synchronized
    fun networkBack() {
        askAgainAt.clear()
        failures.clear()
    }

    /** A catalog that found no network is asked for again. */
    @Synchronized
    fun offlineBack() {
        for ((name, trouble) in outages) if (trouble.offline) askAgainAt.remove(name)
    }

    private fun dir(context: Context) = File(context.cacheDir, "slot-art-catalogs").apply { mkdirs() }

    /** One catalog request, timed: CATALOG <key> code= ms= bytes= retry_after= (no URL). */
    private fun download(url: String, accept: String, key: String, shouldContinue: () -> Boolean): ByteArray? {
        val start = LabelTiming.clock()
        var code = 0
        var size = 0
        try {
            return request(url, accept, shouldContinue) { code = it }.also { size = it?.size ?: 0 }
        } finally {
            Log.i(LabelTiming.TAG, LabelTiming.catalog(key, code, LabelTiming.clock() - start, size,
                LabelNet.peek()?.retryAfterMs ?: 0L))
        }
    }

    private fun request(url: String, accept: String, shouldContinue: () -> Boolean,
                        answered: (Int) -> Unit): ByteArray? = LabelNet.noting {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 9_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", "slot-for-android")
        }
        try {
            val code = LabelNet.status(connection)
            answered(code)
            if (code != 200) {
                Log.w(TAG, "HTTP $code for ${url.takeLast(90)}")
                return@noting null
            }
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    if (!shouldContinue()) return@noting null
                    val n = LabelNet.noting { input.read(buf) }
                    if (n < 0) break
                    if (out.size() + n > MAX_BYTES) return@noting null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    private fun save(file: File, bytes: ByteArray) {
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(bytes)
            atomic.finishWrite(out)
        } catch (error: Exception) {
            atomic.failWrite(out)
            Log.w(TAG, "Catalog cache not writable", error)
        }
    }

    /** A cached file, refreshed when older than a week; the old copy offline. */
    @Synchronized
    internal fun fetched(dir: File, name: String, shouldContinue: () -> Boolean,
                         elapsedMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
                         store: (File, ByteArray) -> Unit = ::save,
                         get: () -> ByteArray?): ByteArray? {
        val file = File(dir, name)
        val fresh = file.isFile && file.length() in 1..MAX_BYTES.toLong() &&
            System.currentTimeMillis() - file.lastModified() < FRESH_MS
        val mark = LabelNet.peek()
        if (!fresh && shouldContinue()) {
            val now = elapsedMs()
            val wait = (askAgainAt[name] ?: 0L) - now
            // An outage is asked again later, not for every cart: the wait grows as the carts' does.
            if (wait <= 0L) {
                LabelNet.restore(null)
                val bytes = try { LabelTiming.time(LabelTiming.Kind.CATALOG) { get() } } catch (error: Exception) {
                    Log.w(TAG, "Catalog $name unavailable", error); null
                }
                val trouble = LabelNet.peek()
                LabelNet.restore(mark)
                if (bytes != null) {
                    store(file, bytes)
                    askAgainAt.remove(name)
                    failures.remove(name)
                    outages.remove(name)
                    return bytes
                }
                // Stopped for a game: nothing failed.
                if (shouldContinue()) {
                    val delay = if (trouble?.offline == true) LabelNet.offlineDelayMs(1) else {
                        val count = (failures[name] ?: 0) + 1
                        failures[name] = count
                        LabelNet.delayMs(count, trouble?.retryAfterMs ?: 0L, trouble?.busy == true)
                    }
                    askAgainAt[name] = elapsedMs() + delay
                    if (trouble != null) {
                        outages[name] = trouble
                        LabelNet.failed(trouble)
                    } else outages.remove(name)
                }
            } else {
                outages[name]?.let { LabelNet.failed(it.copy(retryAfterMs = wait)) }
            }
        }
        if (file.isFile && file.length() in 1..MAX_BYTES.toLong()) {
            // The stored copy answers.
            runCatching { file.readBytes() }.getOrNull()?.let { LabelNet.restore(mark); return it }
        }
        return null
    }

    /** The DATs a personal build holds (tools/fork-dev/personal-apk/add_dats.py): no download needed. */
    const val BUNDLED_DATS = "personal/dats"

    /** A bundled DAT by catalog key (WS, WSC, NGP, NGPC); null when there is none or it is not one. */
    internal fun bundledDat(open: (String) -> java.io.InputStream?, key: String): ByteArray? {
        val bytes = try {
            open("$BUNDLED_DATS/$key.dat")?.use { it.readBytes() }
        } catch (_: java.io.IOException) { null } ?: return null
        return bytes.takeIf { it.size <= MAX_BYTES && isDat(it) }
    }

    private fun isDat(bytes: ByteArray) =
        String(bytes, 0, minOf(12, bytes.size), Charsets.UTF_8) == "clrmamepro ("

    /** A system's DAT as downloaded: the one copy every pass reads, and the one wait after a
     *  failure. Null when it can't be had yet. */
    @Synchronized
    fun datBytes(context: Context, platform: String, shouldContinue: () -> Boolean): ByteArray? {
        val path = dats[platform] ?: return null
        return bundledDat({ context.assets.open(it) }, platform)
            ?: fetched(dir(context), "$platform.dat", shouldContinue) {
                download(DB + path.replace(" ", "%20"), "text/plain", "$platform.dat", shouldContinue)
                    ?.takeIf(::isDat)
            }
    }

    /** A system's official names from its DAT; null when it can't be had yet. */
    @Synchronized
    fun dat(context: Context, platform: String, shouldContinue: () -> Boolean): List<ArtGuess.Known>? {
        parsed["dat:$platform"]?.let { return it }
        val bytes = datBytes(context, platform, shouldContinue) ?: return null
        val known = ArtGuess.parseDat(String(bytes, Charsets.UTF_8)).map { it.copy(tag = datTag(platform)) }
        if (known.isEmpty()) return null
        parsed["dat:$platform"] = known
        return known
    }

    /** The games a cart may be: a Game Boy hack may be a Color one's and back
     *  (likewise WonderSwan and Neo Geo Pocket). */
    fun cartCatalog(context: Context, platform: String, shouldContinue: () -> Boolean): List<ArtGuess.Known>? {
        val group = when (platform) {
            Systems.GB, Systems.GBC -> listOf(platform, if (platform == Systems.GB) Systems.GBC else Systems.GB)
            // One shelf, two DATs (tagged WS / NGP either way).
            Systems.WS -> listOf(Systems.WS, WSC)
            Systems.NGP -> listOf(Systems.NGP, NGPC)
            else -> listOf(platform)
        }
        val own = dat(context, group.first(), shouldContinue) ?: return null
        val other = group.drop(1).flatMap { dat(context, it, shouldContinue).orEmpty() }
        return own + other
    }

    /** A disc system's box art names (without ".png"), as libretro-thumbnails
     *  names them; null when the list can't be had yet. */
    @Synchronized
    fun boxArts(context: Context, platform: String, shouldContinue: () -> Boolean): List<ArtGuess.Known>? {
        parsed["box:$platform"]?.let { return it }
        val repo = thumbRepos[platform] ?: return null
        val bytes = fetched(dir(context), "$platform.boxarts.txt", shouldContinue) {
            val root = download("$THUMBS_API$repo/git/trees/master", "application/vnd.github+json",
                "$platform.boxarts", shouldContinue) ?: return@fetched null
            val tree = JSONObject(String(root, Charsets.UTF_8)).optJSONArray("tree") ?: return@fetched null
            val sha = (0 until tree.length()).map { tree.getJSONObject(it) }
                .firstOrNull { it.optString("path") == "Named_Boxarts" }?.optString("sha")
                ?: return@fetched null
            val list = download("$THUMBS_API$repo/git/trees/$sha", "application/vnd.github+json",
                "$platform.boxarts", shouldContinue) ?: return@fetched null
            val files: JSONArray = JSONObject(String(list, Charsets.UTF_8)).optJSONArray("tree")
                ?: return@fetched null
            (0 until files.length()).map { files.getJSONObject(it).optString("path") }
                .filter { it.endsWith(".png") }
                .joinToString("\n") { it.removeSuffix(".png") }
                .takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
        } ?: return null
        val known = String(bytes, Charsets.UTF_8).lines().filter { it.isNotBlank() }
            .map { ArtGuess.Known(it, tag = platform) }
        if (known.isEmpty()) return null
        parsed["box:$platform"] = known
        return known
    }

    /** A box art's URL in libretro-thumbnails. */
    fun boxArtUrl(platform: String, name: String): String? {
        val repo = thumbRepos[platform] ?: return null
        val file = java.net.URLEncoder.encode("$name.png", "UTF-8").replace("+", "%20")
        return "$THUMBS_RAW$repo/master/Named_Boxarts/$file"
    }

    /** Official names of a disc with this product code (all its discs). */
    fun discNames(context: Context, platform: String, serial: String,
                  shouldContinue: () -> Boolean): List<String> {
        val want = serial.uppercase().filter { it.isLetterOrDigit() }
        return dat(context, platform, shouldContinue).orEmpty().filter { k ->
            k.serial?.split(',', ' ', '/')?.any { s -> s.uppercase().filter { it.isLetterOrDigit() } == want } == true
        }.map { it.name }
    }
}
