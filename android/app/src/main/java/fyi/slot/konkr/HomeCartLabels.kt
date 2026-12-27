package fyi.slot.konkr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.AtomicFile
import android.util.Base64
import fyi.slot.konkr.SlotLog as Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.zip.CRC32

/**
 * Automatic labels for NES / Famicom, Super Nintendo and Mega Drive carts,
 * from ScreenScraper (jeuInfos.php by CRC, then name and size), with slot.'s
 * own developer credentials: the label scan ("support-texture") of the
 * region the shell is drawn in, else the label cut out of the cart's
 * front render ("support-2D"). One request at a time, a batch of carts per pass,
 * nothing during gameplay; a cart ScreenScraper doesn't know is not asked
 * again until its file changes. Manual and Studio labels always win.
 */
internal object HomeCartLabels {
    private const val TAG = "SlotHomeLabels"
    private const val LIBRARY = "rom-library-cache-v1.json"
    private const val STATE = "home-labels-v1.json"
    /** The scanned label kept for Cart Studio's "Real label", by checksum
     *  (the cart's own label file is the one a Studio choice replaces). */
    internal const val REAL_DIR = "home-real-labels"
    private const val REAL_DONE = "home-real-labels/done.json"
    private const val API = "https://api.screenscraper.fr/api2/jeuInfos.php"
    private const val MAX_LIBRARY_BYTES = RomLibrary.CACHE_MAX_BYTES.toLong()
    private const val MAX_JSON = 2 * 1024 * 1024
    private const val MAX_IMAGE = 6 * 1024 * 1024
    // One request at a time, but enough carts per pass that a library fills
    // in minutes, not hours (each pass waits for the next shelf idle).
    /** Carts whose checksums and own labels are fetched side by side. */
    private const val PREFETCH = 12
    /** Labels saved since the app started, for the shelf's counter. */
    @Volatile private var savedTotal = 0
    private const val MAX_ATTEMPTS = 40
    private const val LABEL_MAX = 960
    private const val PERSONAL = "personal"

    private val retry = AutoLabelRetryPolicy()

    /** A cart is hashed once per run of the app (not written to disk). */
    private val hashes = LabelMemo<Pair<String, String?>>()

    internal fun checksumsOf(rom: Rom, read: () -> Pair<String, String?>): Pair<String, String?> =
        hashes.get(rom.uri, rom.size, rom.modified)
            ?: read().also { hashes.put(rom.uri, rom.size, rom.modified, it) }

    /** Redo All Labels: this session's finished and failed carts are tried again. */
    fun forgetTries() {
        retry.forgetAll()
        hashes.clear()
    }

    internal fun rearmExhausted(nowMs: Long): Int = retry.rearmExhausted(nowMs)

    internal fun networkBack(nowMs: Long) = retry.networkBack(nowMs)

    internal fun offlineBack(nowMs: Long) = retry.offlineBack(nowMs)

    @Volatile private var waitMs = 0L

    /** How long until a cart is due again, after [fill] said more are waiting. */
    fun nextDelayMs(): Long = waitMs

    /** Whether this build holds its own pocket labels (a personal build). */
    fun hasBundledLabels(context: Context): Boolean =
        openAsset(context)(PersonalLabels.VERSION_ASSET)?.use { true } == true

    /** A per-game rescrape: this cart is asked again (label worker only). The
     *  miss record and the Studio "real label" mark for it go; its CRC-named
     *  real-label copy stays (it is overwritten by the new scrape). */
    internal fun forgetOne(context: Context, uri: String) {
        retry.reset(uri)
        hashes.forget(uri)
        try {
            val state = state(context)
            val real = realDone(context)
            if (state.has(uri)) { state.remove(uri); saveState(context, state) }
            if (real.has(uri)) {
                real.remove(uri)
                writeAtomic(File(context.filesDir, REAL_DONE), real.toString().toByteArray(Charsets.UTF_8))
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not forget the label state of one cart", error)
        }
    }
    /** Labels moved or copied to another URI ([LabelAdopt]): what was already
     *  looked up stays looked up (label worker only). */
    internal fun adopt(context: Context, moves: List<LabelAdopt.Move>) {
        val state = state(context)
        val real = realDone(context)
        var misses = false
        var labelled = false
        for (move in moves) {
            state.optJSONObject(move.oldUri)?.let { old ->
                state.put(move.newUri, JSONObject(old.toString()).put("modified", move.modified))
                if (!move.copy) state.remove(move.oldUri)
                misses = true
            }
            if (real.has(move.oldUri)) {
                real.put(move.newUri, real.get(move.oldUri))
                if (!move.copy) real.remove(move.oldUri)
                labelled = true
            }
        }
        if (misses) saveState(context, state)
        if (labelled) writeAtomic(File(context.filesDir, REAL_DONE), real.toString().toByteArray(Charsets.UTF_8))
    }

    /** Set when ScreenScraper refuses slot.'s credentials or closes its API. */
    @Volatile private var closedUntil = 0L

    internal data class Rom(
        val uri: String, val platform: String, val title: String, val filename: String,
        val size: Long, val modified: Long, val region: String, val maker: String,
        /** The title in the ROM's own header (SNES, Mega Drive), for guesses. */
        val headerTitle: String = "",
    )

    internal data class Media(val type: String, val region: String, val url: String)

    /** ScreenScraper's system ids. */
    internal fun systemId(platform: String): Int? = when (platform) {
        Systems.NES -> 3
        Systems.SNES -> 4
        Systems.MD -> 1
        // ScreenScraper's Neo Geo Pocket (Color is 82) and WonderSwan (Color is 46);
        // the shelf's label shape is the same for both of each pair.
        Systems.NGP -> 25
        Systems.WS -> 45
        else -> null
    }

    /** ScreenScraper keeps the Color systems apart from the mono ones, and a
     *  lookup under the wrong id finds nothing (3.0.21: NGPC and WSC carts got
     *  no label). The cart's extension picks the id to ask first; the sibling
     *  is the fallback, as dumps are often misnamed (.ngp holding a Color game,
     *  .ws holding a WonderSwan Color one). */
    internal fun systemIds(rom: Rom): List<Int> {
        val ext = rom.filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (rom.platform) {
            Systems.NGP -> if (ext == "ngc" || ext == "ngpc") listOf(82, 25) else listOf(25, 82)
            Systems.WS -> if (ext == "wsc") listOf(46, 45) else listOf(45, 46)
            else -> listOfNotNull(systemId(rom.platform))
        }
    }

    private fun credentials(): Triple<String, String, String>? {
        fun read(value: String) = try {
            String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) { "" }
        val id = read(BuildConfig.SCREENSCRAPER_DEV_ID)
        val password = read(BuildConfig.SCREENSCRAPER_DEV_PASSWORD)
        val soft = read(BuildConfig.SCREENSCRAPER_SOFTNAME).ifBlank { "slot" }
        return if (id.isBlank() || password.isBlank()) null else Triple(id, password, soft)
    }

    // ---------------------------------------------------------- regions ---

    /** The regions a No-Intro / GoodTools name lists: (Japan, USA, Europe). */
    internal fun nameRegions(filename: String): Triple<Boolean, Boolean, Boolean>? {
        var j = false; var u = false; var e = false
        Regex("""[(\[]([^)\]]*)[)\]]""").findAll(filename).forEach { m ->
            m.groupValues[1].split(',').map { it.trim().lowercase(Locale.ROOT) }.forEach {
                when (it) {
                    "japan", "j", "jp", "jpn", "asia" -> j = true
                    "usa", "u", "us", "canada", "world", "w" -> u = true
                    "europe", "e", "eu", "pal", "france", "germany", "spain", "italy", "uk",
                    "australia", "sweden", "netherlands", "f", "g", "scandinavia", "brazil" -> e = true
                }
            }
        }
        return if (j || u || e) Triple(j, u, e) else null
    }

    /** An explicit filename region: J/U/E, or OTHER for a real region tag
     *  outside those three (for example Korea). Null only when there is no
     *  explicit tag, so translation detection can never overwrite one. */
    internal fun explicitRegion(filename: String): String? {
        nameRegions(filename)?.let {
            return when {
                it.first && !it.second && !it.third -> "J"
                it.second -> "U"
                it.third -> "E"
                else -> "OTHER"
            }
        }
        // ArtGuess's shortRegion is uppercase-only; Home/Rust accept these
        // tags case-insensitively. Other real regions stay explicit OTHER.
        // Each comma-separated part counts, as in nameRegions and Rust
        // explicit_region: "(Korea, Taiwan)" is OTHER.
        Regex("""[(\[]([^)\]]*)[)\]]""").findAll(filename).forEach { tag ->
            tag.groupValues[1].split(',').forEach { part ->
                when (part.trim().lowercase(Locale.ROOT)) {
                    "ue", "ju", "jue" -> return "U"
                    "korea", "taiwan" -> return "OTHER"
                }
            }
        }
        // ArtGuess's prefix rule: "(USA Beta)" is USA, "(Brazil Beta)" OTHER.
        // Rust explicit_region copies it (region_prefix) so both agree.
        return when (ArtGuess.regionOf(filename)) {
            "JAPAN" -> "J"
            "USA", "WORLD" -> "U"
            "EUROPE" -> "E"
            null -> null
            else -> "OTHER"
        }
    }

    private val EUROPEAN = setOf("EUROPE", "FRANCE", "GERMANY", "SPAIN", "ITALY", "AUSTRALIA", "BRAZIL")
    private val JUE = setOf("JAPAN", "USA", "WORLD") + EUROPEAN

    /** The file name's explicit region for box and label art, in ArtGuess's
     *  words (JAPAN, USA, EUROPE...): the same tag that picks the Home case
     *  shape (explicitRegion), so a fetched cover never disagrees with its
     *  well: "(Japan, USA)" is USA, "(Asia)" and "(j)" JAPAN. A finer
     *  ArtGuess name of the same group is kept ("(World)" stays WORLD,
     *  "(France)" FRANCE). A region outside J/U/E is its ArtGuess name, else
     *  "OTHER" ("(Taiwan)"): never Japan. Null only when the name has no
     *  region tag; callers then apply translation -> JAPAN and the header. */
    internal fun artRegion(filename: String): String? {
        val own = ArtGuess.regionOf(filename)
        return when (explicitRegion(filename)) {
            null -> null
            "J" -> "JAPAN"
            "U" -> if (own == "WORLD") own else "USA"
            "E" -> if (own != null && own in EUROPEAN) own else "EUROPE"
            else -> own?.takeIf { it !in JUE } ?: "OTHER"
        }
    }

    /** One region rule everywhere: file-name tag, else a fan translation is
     *  Japanese, else the ROM header. Explicit multi-region names keep the
     *  old preference (USA, then Europe; Japan only when it is alone). */
    internal fun preferredRegion(rom: Rom): String {
        val name = rom.filename.ifBlank { rom.title }
        return explicitRegion(name) ?: if (ArtGuess.translated(name)) "J" else rom.region
    }

    /** The shell slot. draws for this cart (slot-ui's home_shell, without the
     *  Famicom table): its label must come from the same region. */
    internal fun shell(rom: Rom): String {
        val japanOnly = preferredRegion(rom) == "J"
        val usa = preferredRegion(rom) == "U"
        val maker = rom.maker.uppercase(Locale.ROOT)
        return when (rom.platform) {
            Systems.NES -> if (japanOnly) "fc" else "nes"
            Systems.SNES -> if (usa) "snes_us" else "snes"
            Systems.MD -> when {
                japanOnly -> "md_jp"
                usa && ("T-50" in maker || "ELECTRONIC ARTS" in maker) -> "md_ea"
                else -> "md"
            }
            Systems.NGP -> "ngp"
            // WS and WSC share the same outline and label window.
            Systems.WS -> "ws"
            else -> ""
        }
    }

    /** ScreenScraper media regions whose labels fit the shell, best first. */
    internal fun labelRegions(rom: Rom): List<String> {
        val europe = listOf("eu", "fr", "de", "uk", "sp", "it", "nl", "se", "au")
        val regions = nameRegions(rom.filename.ifBlank { rom.title })
        val japanOnly = preferredRegion(rom) == "J"
        val usaOnly = preferredRegion(rom) == "U" && regions?.third != true
        if (rom.platform == Systems.NGP || rom.platform == Systems.WS) {
            // One label shape across regions: the cart's own region first.
            val west = if (usaOnly) listOf("us", "wor") + europe else europe + listOf("us", "wor")
            return if (japanOnly) listOf("jp") + west + listOf("asi", "kr", "ss")
            else west + listOf("ss", "jp", "asi", "kr")
        }
        return when (shell(rom)) {
            "fc", "md_jp" -> listOf("jp")
            "snes_us", "md_ea" -> listOf("us")
            // Super Famicom labels have the PAL shape.
            "snes" -> if (japanOnly) listOf("jp") + europe + listOf("wor") else europe + listOf("jp", "wor")
            else -> if (usaOnly) listOf("us", "wor") + europe + listOf("ss") else europe + listOf("us", "wor", "ss")
        }
    }

    /** The label well inside a cart's front render, as fractions of its
     *  outline (slot-ui's mould table): x, y, w, h. */
    private val WINDOWS = mapOf(
        "nes" to floatArrayOf(126f / 312, 0f / 352, 145f / 312, 239f / 352),
        "snes" to floatArrayOf(22f / 312, 11f / 215, 269f / 312, 92f / 215),
        "snes_us" to floatArrayOf(63f / 312, 0f / 200, 185f / 312, 84f / 200),
        "md" to floatArrayOf(48f / 312, 0f / 210, 216f / 312, 179f / 210),
        "md_jp" to floatArrayOf(39f / 312, 0f / 209, 232f / 312, 175f / 209),
        "md_ea" to floatArrayOf(62f / 312, 0f / 290, 218f / 312, 240f / 290),
        // slot-ui's NGP and WonderSwan moulds (home_art.rs), 3.0.15.
        "ngp" to floatArrayOf(31f / 312, 66f / 280, 252f / 312, 138f / 280),
        "ws" to floatArrayOf(10f / 312, 26f / 188, 293f / 312, 108f / 188),
    )

    /** The label to fetch: the region's scan, else its front render when
     *  slot. knows where that shell's label sits. */
    internal fun pick(medias: List<Media>, rom: Rom): Media? {
        val regions = labelRegions(rom)
        fun best(type: String) = regions.firstNotNullOfOrNull { region ->
            medias.firstOrNull { it.type == type && it.region == region }
        }
        return best("support-texture")
            ?: best("support-2D")?.takeIf { shell(rom) in WINDOWS }
    }

    internal fun medias(json: JSONObject): List<Media> {
        val list = json.optJSONObject("response")?.optJSONObject("jeu")
            ?.optJSONArray("medias") ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val m = list.optJSONObject(i) ?: return@mapNotNull null
            val url = m.optString("url")
            if (!url.startsWith("https://")) return@mapNotNull null
            Media(m.optString("type"), m.optString("region"), url)
        }
    }

    // ------------------------------------------------------------ games ---

    private fun games(context: Context): List<Rom> {
        val file = File(context.filesDir, LIBRARY)
        if (!file.isFile || file.length() !in 1..MAX_LIBRARY_BYTES) return emptyList()
        val root = try { JSONObject(file.readText(Charsets.UTF_8)) } catch (_: Exception) { return emptyList() }
        val rows = root.optJSONArray("games") ?: return emptyList()
        return (0 until rows.length().coerceAtMost(RomLibrary.MAX_ROMS)).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val platform = row.optString("platform")
            val uri = row.optString("uri")
            if (platform !in Systems.HOME_PLATFORMS || !uri.startsWith("content://")) return@mapNotNull null
            Rom(uri, platform, row.optString("title"), row.optString("filename"),
                row.optLong("size", -1), row.optLong("modified", -1),
                row.optString("home_region"), row.optString("home_maker"),
                row.optString("home_title"))
        }
    }

    /** CRC32 of the whole file and without a dump header (iNES's 16 bytes,
     *  a copier's 512), streamed once. */
    internal fun checksums(input: InputStream): Pair<String, String?> {
        val whole = CRC32()
        val after16 = CRC32()
        val after512 = CRC32()
        val head = ByteArray(16)
        var total = 0L
        val buffer = ByteArray(32768)
        input.use { stream ->
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                whole.update(buffer, 0, n)
                if (total < 16) System.arraycopy(buffer, 0, head, total.toInt(), minOf(n.toLong(), 16 - total).toInt())
                fun skip(crc: CRC32, from: Long) {
                    val start = (from - total).coerceIn(0, n.toLong()).toInt()
                    if (start < n) crc.update(buffer, start, n - start)
                }
                skip(after16, 16)
                skip(after512, 512)
                total += n
            }
        }
        fun hex(c: CRC32) = java.lang.Long.toHexString(c.value).uppercase(Locale.ROOT).padStart(8, '0')
        val ines = head[0] == 'N'.code.toByte() && head[1] == 'E'.code.toByte() &&
            head[2] == 'S'.code.toByte() && head[3].toInt() == 0x1a
        val bare = when {
            ines -> hex(after16)
            total % 0x2000 == 512L -> hex(after512)
            else -> null
        }
        return hex(whole) to bare
    }

    // ------------------------------------------------------------- state ---

    private fun state(context: Context): JSONObject =
        try { JSONObject(File(context.filesDir, STATE).readText(Charsets.UTF_8)) }
        catch (_: Exception) { JSONObject() }

    private fun saveState(context: Context, state: JSONObject) {
        val atomic = AtomicFile(File(context.filesDir, STATE))
        val out = atomic.startWrite()
        try {
            out.write(state.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
        } catch (error: Exception) {
            atomic.failWrite(out)
            throw error
        }
    }

    private fun realDone(context: Context): JSONObject =
        try { JSONObject(File(context.filesDir, REAL_DONE).readText(Charsets.UTF_8)) }
        catch (_: Exception) { JSONObject() }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(bytes)
            atomic.finishWrite(out)
        } catch (error: Exception) {
            atomic.failWrite(out)
            throw error
        }
    }

    private fun pocketKey(context: Context): String {
        val version = try {
            context.assets.open(PersonalLabels.VERSION_ASSET).use { String(it.readBytes(), Charsets.UTF_8) }
                .filter { it.isLetterOrDigit() }.take(40)
        } catch (_: java.io.IOException) { "" }
        return PersonalLabels.resetKey(version)
    }

    /** The last pocket cart found to have no label of its own, with its checksums. */
    @Volatile private var pocketMiss: Pair<String, List<String>>? = null

    /** A rescrape asks whether its pass ended on "nothing for this cart" (clears it). */
    internal fun takePocketMiss(uri: String): List<String>? {
        val miss = pocketMiss
        pocketMiss = null
        return miss?.takeIf { it.first == uri }?.second
    }

    private fun logKept(rom: Rom, reason: String) =
        Log.i(TAG, "POCKET_LABEL kept reason=$reason [${rom.platform}] ${rom.title.take(96)}")

    /**
     * Once per label bundle (none, for the public APK): the WonderSwan and Neo Geo Pocket
     * carts are looked at again, so a personal scan replaces an earlier box art and a cart
     * with no scan loses it for a text label. True when the state changed.
     */
    private fun pocketQueue(context: Context, state: JSONObject, real: JSONObject): Boolean {
        val key = pocketKey(context)
        if (state.optBoolean(key)) return false
        for (rom in games(context)) {
            if (PersonalLabels.folder(rom.platform) == null) continue
            real.remove(rom.uri)
            state.remove(rom.uri)
        }
        state.put(key, true)
        return true
    }

    /** The miss recorded for this cart, while its file is unchanged. */
    private fun missRecord(state: JSONObject, rom: Rom): JSONObject? =
        state.optJSONObject(rom.uri)?.takeIf {
            it.optLong("size") == rom.size && it.optLong("modified") == rom.modified
        }

    // ------------------------------------------------------------- fetch ---

    private class Http(val code: Int, val body: ByteArray)

    /** Not an HTTP status: the read was stopped before the end. */
    private const val INTERRUPTED = -1

    private fun get(url: String, limit: Int, shouldContinue: () -> Boolean): Http {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 9_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "slot. for Android")
        }
        try {
            val code = LabelNet.noting { LabelNet.status(connection) }
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val out = ByteArrayOutputStream()
            var whole = stream == null
            stream?.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (shouldContinue()) {
                    val n = LabelNet.noting { input.read(buffer) }
                    if (n < 0) { whole = true; break }
                    if (out.size() + n > limit) throw IllegalStateException("response too large")
                    out.write(buffer, 0, n)
                }
            }
            // Stopped part way: never a 200 with half an image or half a
            // JSON reply (review 2026-11-29).
            return if (whole) Http(code, out.toByteArray()) else Http(INTERRUPTED, ByteArray(0))
        } finally {
            connection.disconnect()
        }
    }

    private fun lookup(rom: Rom, crc: String, creds: Triple<String, String, String>,
                       shouldContinue: () -> Boolean): Http {
        var reply: Http? = null
        for (system in systemIds(rom)) {
            reply = lookup(rom, crc, creds, system, shouldContinue)
            if (reply.code != 404 || !shouldContinue()) break
            Thread.sleep(150L)
        }
        return reply ?: Http(404, ByteArray(0))
    }

    private fun lookup(rom: Rom, crc: String, creds: Triple<String, String, String>, system: Int,
                       shouldContinue: () -> Boolean): Http {
        fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
        val (id, password, soft) = creds
        val url = "$API?devid=${enc(id)}&devpassword=${enc(password)}&softname=${enc(soft)}" +
            "&output=json&romtype=rom&systemeid=$system&crc=$crc" +
            "&romnom=${enc(rom.filename.ifBlank { rom.title })}" +
            (if (rom.size > 0) "&romtaille=${rom.size}" else "")
        return get(url, MAX_JSON, shouldContinue)
    }

    /** The label as stored for the shelf: the scan as it is (slot. covers it
     *  onto the label well), or the well cut out of the front render. */
    internal fun labelPng(bytes: ByteArray, media: Media, rom: Rom): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 32..4096 || bounds.outHeight !in 32..4096) return null
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        var cut: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            var image = source
            if (media.type == "support-2D") {
                val window = WINDOWS[shell(rom)] ?: return null
                // The render's outline: its opaque bounding box.
                var x0 = image.width; var y0 = image.height; var x1 = -1; var y1 = -1
                val row = IntArray(image.width)
                for (y in 0 until image.height) {
                    image.getPixels(row, 0, image.width, 0, y, image.width, 1)
                    for (x in row.indices) if ((row[x] ushr 24) > 128) {
                        if (x < x0) x0 = x; if (x > x1) x1 = x
                        if (y < y0) y0 = y; if (y > y1) y1 = y
                    }
                }
                if (x1 <= x0 || y1 <= y0) return null
                val w = x1 - x0 + 1; val h = y1 - y0 + 1
                val lx = x0 + (window[0] * w).toInt(); val ly = y0 + (window[1] * h).toInt()
                val lw = (window[2] * w).toInt().coerceAtMost(image.width - lx)
                val lh = (window[3] * h).toInt().coerceAtMost(image.height - ly)
                if (lw < 16 || lh < 16) return null
                cut = Bitmap.createBitmap(image, lx, ly, lw, lh)
                image = cut
            }
            val k = minOf(1f, LABEL_MAX.toFloat() / maxOf(image.width, image.height))
            if (k < 1f) {
                scaled = Bitmap.createScaledBitmap(image, (image.width * k).toInt().coerceAtLeast(1),
                    (image.height * k).toInt().coerceAtLeast(1), true)
                image = scaled
            }
            val out = ByteArrayOutputStream()
            return if (image.compress(Bitmap.CompressFormat.PNG, 100, out)) out.toByteArray() else null
        } finally {
            scaled?.recycle()
            cut?.recycle()
            source.recycle()
        }
    }

    /** A cart's label from slot. for Android's own art set: the media
     *  pick() chooses among the dump's stored scans and renders, and its
     *  bytes. Null when the set doesn't hold the dump or has no fitting label. */
    internal fun ownLabel(context: Context, rom: Rom, crcs: List<String>): Pair<Media, ByteArray>? {
        // A personal build's own scans (WonderSwan, Neo Geo Pocket), packed into the APK.
        PersonalLabels.find({ path ->
            try { context.assets.open(path) } catch (_: java.io.IOException) { null }
        }, rom.platform, crcs)?.let { return Media("support-texture", PERSONAL, "personal:${rom.platform}") to it }
        for (crc in crcs) {
            val entries = SlotArtSet.entries(context, rom.platform, crc) ?: continue
            val medias = entries.map { Media(it.type, it.region, it.url) }
            val media = pick(medias, rom) ?: return null
            val entry = entries.first { it.url == media.url }
            val bytes = SlotArtSet.file(context, entry) ?: return null
            return media to bytes
        }
        return null
    }

    /** Cart Studio's pictures for a NES, Super Nintendo or Mega Drive cart:
     *  its label as the automatic labels save it (the own art set first,
     *  ScreenScraper second) and the art set's logo. Null when none. */
    internal fun studioArt(context: Context, uri: String): Pair<ByteArray?, ByteArray?> {
        val rom = games(context).firstOrNull { it.uri == uri } ?: return null to null
        val stream = context.contentResolver.openInputStream(Uri.parse(rom.uri)) ?: return null to null
        val (whole, bare) = RomSource.useRom(stream, rom.filename.ifBlank { rom.title }) { input, _ ->
            checksums(input)
        }
        val crcs = listOfNotNull(whole, bare).distinct()
        var real: ByteArray? = try {
            ownLabel(context, rom, crcs)?.let { (media, bytes) -> labelPng(bytes, media, rom) }
        } catch (error: Exception) {
            Log.w(TAG, "Own art set lookup failed for Cart Studio", error); null
        }
        if (real == null) {
            real = try {
                studioLabel(context, rom.platform, rom.filename.ifBlank { rom.title }, crcs)
            } catch (error: Exception) {
                Log.w(TAG, "ScreenScraper lookup failed for Cart Studio", error); null
            }
        }
        val logo = try {
            crcs.firstNotNullOfOrNull { SlotArtSet.entries(context, rom.platform, it) }
                ?.firstOrNull { it.type == "wheel" }?.let { SlotArtSet.file(context, it) }
                ?.let(SlotArtSet::toPng)
        } catch (error: Exception) {
            Log.w(TAG, "Logo lookup failed for Cart Studio", error); null
        }
        return real to logo
    }

    /** Another game's label for a home cart, from the art set's entries for
     *  that game: the media pick() chooses for this cart's shell, prepared as
     *  the automatic labels prepare it. */
    internal fun studioGameLabel(context: Context, uri: String, entries: List<SlotArtSet.Entry>): ByteArray? {
        val rom = games(context).firstOrNull { it.uri == uri } ?: return null
        val medias = entries.map { Media(it.type, it.region, it.url) }
        val media = pick(medias, rom) ?: medias.firstOrNull { it.type == "support-texture" } ?: return null
        val entry = entries.first { it.url == media.url }
        val bytes = SlotArtSet.file(context, entry) ?: return null
        return labelPng(bytes, media, rom)
    }

    /** Games Cart Studio asked for that ScreenScraper doesn't know, this run. */
    private val studioMisses = java.util.Collections.synchronizedSet(HashSet<String>())

    /** The label of a home game picked by hand in Cart Studio (not one of the
     *  library's carts, so not scraped yet): fetched from ScreenScraper when
     *  Studio shows it and kept with the others, under each of its checksums
     *  tried in turn (a dump's own, then its headerless one). */
    fun studioLabel(context: Context, platform: String, name: String, crcs: List<String>): ByteArray? {
        if (systemId(platform) == null || crcs.isEmpty()) return null
        val dir = File(context.filesDir, REAL_DIR)
        crcs.map { File(dir, "$it.png") }.firstOrNull { it.isFile && it.length() in 8L..MAX_IMAGE.toLong() }
            ?.let { return it.readBytes() }
        val key = platform + ":" + crcs.joinToString(",")
        if (key in studioMisses) return null
        try {
            val chosen = Rom("", platform, name, name, -1, -1, "", "")
            ownLabel(context, chosen, crcs)?.let { (media, bytes) ->
                labelPng(bytes, media, chosen)?.let { png ->
                    writeAtomic(File(dir, "${crcs.first()}.png"), png)
                    return png
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Own art set lookup failed for Cart Studio", error)
        }
        val creds = credentials() ?: return null
        if (android.os.SystemClock.elapsedRealtime() < closedUntil) return null
        val rom = Rom("", platform, name, name, -1, -1, "", "")
        val go = { true }
        for (crc in crcs) {
            val reply = lookup(rom, crc, creds, go)
            when (reply.code) {
                200 -> {
                    val media = pick(medias(JSONObject(String(reply.body, Charsets.UTF_8))), rom)
                        ?: break
                    val image = get(media.url, MAX_IMAGE, go)
                    if (image.code != 200) return null
                    val png = labelPng(image.body, media, rom) ?: break
                    writeAtomic(File(dir, "$crc.png"), png)
                    return png
                }
                404 -> Thread.sleep(150L)
                400, 401, 403, 423, 426 -> {
                    closedUntil = android.os.SystemClock.elapsedRealtime() + 3_600_000L
                    Log.w(TAG, "ScreenScraper refused the request: HTTP ${reply.code}")
                    return null
                }
                else -> return null
            }
        }
        studioMisses.add(key)
        return null
    }

    /** Returns true while carts are left for a later pass. */
    /** A cart's checksums and its label from our own set, worked out ahead. */
    private class Prefetched(val whole: String, val bare: String?, val own: Pair<Media, ByteArray>?,
                             val trouble: LabelNet.Trouble?)

    /** Three low-priority threads: our own set has no quota, and the carousel
     *  keeps the device's attention. */
    private val workers = java.util.concurrent.Executors.newFixedThreadPool(3) { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "slot-home-labels").apply { isDaemon = true }
    }

    private fun hash(context: Context, rom: Rom): Pair<String, String?> =
        LabelTiming.time(LabelTiming.Kind.HASH) {
            val stream = context.contentResolver.openInputStream(Uri.parse(rom.uri))
                ?: throw IllegalStateException("ROM unreadable")
            RomSource.useRom(stream, rom.filename.ifBlank { rom.title }) { input, _ -> checksums(input) }
        }

    private fun prefetch(context: Context, roms: List<Rom>,
                         shouldContinue: () -> Boolean): Map<String, Prefetched> {
        val jobs = roms.map { rom ->
            rom.uri to workers.submit<Prefetched?> {
                if (!shouldContinue()) return@submit null
                try {
                    val (whole, bare) = checksumsOf(rom) { hash(context, rom) }
                    LabelNet.take()
                    val own = try {
                        LabelTiming.time(LabelTiming.Kind.OWN) {
                            ownLabel(context, rom, listOfNotNull(whole, bare).distinct())
                        }
                    }
                        catch (error: Exception) { Log.w(TAG, "Own art set lookup failed", error); null }
                    Prefetched(whole, bare, own, LabelNet.take())
                } catch (error: Exception) {
                    null // The pass itself tries again and reports it.
                }
            }
        }
        return jobs.mapNotNull { (uri, job) ->
            try { job.get()?.let { uri to it } } catch (_: Exception) { null }
        }.toMap()
    }

    /** The home carts still to label, out of all of them. */
    private fun missingOf(context: Context, state: JSONObject, real: JSONObject,
                          only: String? = null): Pair<List<Rom>, List<Rom>> {
        val all = games(context).filter { only == null || it.uri == only }
        // A cart is missing its label, or (scraped before Studio offered it)
        // the copy Cart Studio shows as its real label.
        // A pocket cart is also looked at once per label bundle, whenever it first
        // appears: both records carry the bundle's key.
        val key = pocketKey(context)
        val missing = all.filter {
            val labelled = CartLabelPaths.file(context.filesDir, it.uri).exists()
            val miss = missRecord(state, it)
            val wanted = if (PersonalLabels.folder(it.platform) != null)
                PersonalLabels.needsPocketLook(labelled, real.optString(it.uri), miss?.optString("pocket"), key)
            else (!labelled || !real.has(it.uri)) && miss == null
            wanted && retry.pending(it.uri)
        }
        return all to missing
    }

    /**
     * Counts the home carts into "LABELS n/total" before the handheld pass
     * runs, so the total is right from the start instead of growing when
     * this pass begins (Siham 2026-11-09).
     */
    fun announce(context: Context) {
        try {
            if (android.os.SystemClock.elapsedRealtime() < closedUntil) return
            val (all, missing) = missingOf(context, state(context), realDone(context))
            // Nothing is counted while every missing cart waits for its next try.
            val now = android.os.SystemClock.elapsedRealtime()
            if (missing.none { retry.ready(it.uri, now) }) return
            AutoCartLabelDiagnostics.start(all.size - missing.size, all.size, savedTotal,
                AutoCartLabelDiagnostics.HOME)
        } catch (error: Exception) {
            Log.w(TAG, "Home carts not counted ahead", error)
        }
    }

    /**
     * A cart nothing knows by its checksums (a hack, a translation, a renamed
     * dump): the label of the game it most likely is, from our own set, by its
     * name and header title (CartGuess). Null when nothing is close enough;
     * `unavailable` when the official names couldn't be had (retry later).
     */
    private var guessUnavailable = false
    /** The last thumbnail guess was the cart's own dump (its CRC is in the DAT entry). */
    private var guessExact = false
    internal fun guessLabel(context: Context, rom: Rom, crcs: List<String>,
                            shouldContinue: () -> Boolean): Pair<Media, ByteArray>? {
        guessUnavailable = false
        guessExact = false
        // A WonderSwan or Neo Geo Pocket cart with no scan of its own keeps a text label
        // (another box letterboxed onto the cart read as the wrong picture), unless a personal
        // build holds the scan of the official game it is a translation or hack of.
        if (rom.platform in ArtCatalogs.cartThumbRepos) return guessBundled(context, rom, shouldContinue)
        // No DAT names this shelf's games at all: a final miss, not an outage.
        if (!ArtCatalogs.hasCartCatalog(rom.platform)) return null
        val region = when (preferredRegion(rom)) { "U" -> "USA"; "E" -> "EUROPE"; "J" -> "JAPAN"; else -> null }
        if (rom.platform in ArtCatalogs.cartThumbRepos) {
            return guessThumbnail(context, rom, region, crcs, shouldContinue)
        }
        val picks = try {
            CartGuess.candidates(context, rom.platform, rom.filename.ifBlank { rom.title }, null,
                listOf(rom.headerTitle), region, shouldContinue)
        } catch (error: Exception) {
            Log.w(TAG, "Guess unavailable for ${rom.title.take(60)}", error); null
        }
        if (picks == null) { guessUnavailable = true; return null }
        for ((_, crc) in picks) {
            if (!shouldContinue()) return null
            if (crc in crcs) continue
            val found = try { ownLabel(context, rom, listOf(crc)) } catch (error: Exception) {
                Log.w(TAG, "Own art set lookup failed for a guess", error); null
            }
            if (found != null) return found
        }
        return null
    }

    private fun openAsset(context: Context): (String) -> java.io.InputStream? = { path ->
        try { context.assets.open(path) } catch (_: java.io.IOException) { null }
    }

    /**
     * A translated or hacked pocket cart (its checksum matches no official dump): the bundled
     * scan of the official game its name most likely is (ArtGuess against the No-Intro list).
     * Null with no network at all when the build holds no scans (the public APK).
     */
    private fun guessBundled(context: Context, rom: Rom, shouldContinue: () -> Boolean): Pair<Media, ByteArray>? {
        val open = openAsset(context)
        if (open(PersonalLabels.VERSION_ASSET)?.use { true } != true) return null
        if (!ArtCatalogs.hasCartCatalog(rom.platform)) return null
        val region = when (preferredRegion(rom)) { "U" -> "USA"; "E" -> "EUROPE"; "J" -> "JAPAN"; else -> null }
        val picks = try {
            CartGuess.ranked(context, rom.platform, rom.filename.ifBlank { rom.title }, null,
                listOf(rom.headerTitle), region, shouldContinue)
        } catch (error: Exception) {
            Log.w(TAG, "Guess unavailable for ${rom.title.take(60)}", error); null
        }
        if (picks == null) { guessUnavailable = true; return null }
        for (crc in PersonalLabels.titleCandidates(picks.map { it.score to it.known.crc })) {
            val bytes = PersonalLabels.find(open, rom.platform, listOf(crc)) ?: continue
            return Media("support-texture", PERSONAL, "personal:${rom.platform}") to bytes
        }
        return null
    }

    /**
     * WonderSwan and Neo Geo Pocket carts: no art set index holds them, so the
     * guessed game's label is its libretro-thumbnails box art (its title or
     * snap screen when there is no box art). A network failure throws, which
     * fill() retries; a game with no picture anywhere is a plain miss.
     */
    private fun guessThumbnail(context: Context, rom: Rom, region: String?, crcs: List<String>,
                               shouldContinue: () -> Boolean): Pair<Media, ByteArray>? {
        val filename = rom.filename.ifBlank { rom.title }
        val picks = try {
            CartGuess.ranked(context, rom.platform, filename, null,
                listOf(rom.headerTitle), region, shouldContinue)
        } catch (error: Exception) {
            Log.w(TAG, "Guess unavailable for ${rom.title.take(60)}", error); null
        }
        if (picks == null) { guessUnavailable = true; return null }
        val repos = ArtCatalogs.cartThumbRepoOrder(rom.platform, filename)
        // Pick by pick (the best three), so a game's own title screen beats another
        // game's box art: box art, then title screen, then snap, in each repo.
        val tries = picks.take(3).flatMap { pick ->
            listOf("Named_Boxarts", "Named_Titles", "Named_Snaps").flatMap { dir ->
                repos.map { Triple(it, dir, pick) }
            }
        }
        for ((repo, dir, pick) in tries) {
            if (!shouldContinue()) return null
            val name = pick.known.name
            Thread.sleep(100L)
            val url = ArtCatalogs.cartThumbUrl(repo, dir, name)
            var reply = get(url, MAX_IMAGE, shouldContinue)
            if (reply.code == INTERRUPTED) return null
            // A git symlink: raw.githubusercontent serves the linked path as text.
            if (reply.code == 200 && !isImage(reply.body) && reply.body.size < 400) {
                val link = String(reply.body, Charsets.UTF_8).trim()
                if (!link.endsWith(".png")) continue
                reply = get(ArtCatalogs.cartThumbUrl(repo, dir, link.substringAfterLast('/').removeSuffix(".png")),
                    MAX_IMAGE, shouldContinue)
                if (reply.code == INTERRUPTED) return null
            }
            if (reply.code == 404) continue
            if (reply.code != 200) throw IllegalStateException("Thumbnail HTTP ${reply.code}")
            if (!isImage(reply.body)) continue
            guessExact = pick.known.crc?.let { c -> crcs.any { it.equals(c, ignoreCase = true) } } == true
            return Media("box-art", "", url) to reply.body
        }
        return null
    }

    private fun isImage(b: ByteArray) = b.size >= 8 &&
        ((b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte()) ||
            (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()))

    fun fill(context: Context, shouldContinue: () -> Boolean, onSaved: (String) -> Unit,
             only: String? = null, pocketOnly: Boolean = false): Boolean {
        // `pocketOnly`: no validated network, only the pocket carts a personal build labels from its own files.
        // Without ScreenScraper's keys (a fork's build) our own set and the
        // guesses still label the carts; only ScreenScraper is skipped.
        val creds = if (pocketOnly) null else credentials()
        val now = android.os.SystemClock.elapsedRealtime()
        if (!shouldContinue()) return false
        if (!pocketOnly && now < closedUntil) {
            // ScreenScraper refused slot.: the carts still waiting get a timer for when it may open.
            waitMs = closedUntil - now
            return missingOf(context, state(context), realDone(context), only).second.isNotEmpty()
        }
        val state = state(context)
        val real = realDone(context)
        val queued = pocketQueue(context, state, real)
        var (all, missing) = missingOf(context, state, real, only)
        if (pocketOnly) {
            all = all.filter { PersonalLabels.folder(it.platform) != null }
            missing = missing.filter { PersonalLabels.folder(it.platform) != null }
        }
        if (missing.isEmpty()) {
            if (queued) try {
                saveState(context, state)
                writeAtomic(File(context.filesDir, REAL_DONE), real.toString().toByteArray(Charsets.UTF_8))
            } catch (error: Exception) { Log.w(TAG, "Could not remember the pocket labels pass", error) }
            return false
        }
        // The shelf's "LABELS n/total" counter, for the home carts' own pass.
        var checked = all.size - missing.size
        if (missing.any { retry.ready(it.uri, now) })
            AutoCartLabelDiagnostics.start(checked, all.size, savedTotal, AutoCartLabelDiagnostics.HOME)
        var saved = 0
        // Only ScreenScraper's lookups are bounded and paced: our own set has
        // no quota, so the carts it holds all come in one pass.
        var asks = 0
        var dirty = queued
        val ready = missing.filter { retry.ready(it.uri, now) }
        val pre = HashMap<String, Prefetched>()
        var prefetchedUntil = 0
        var written = 0
        var notFound = 0
        var retried = 0
        val started = LabelTiming.clock()
        LabelTiming.reset()
        for ((i, rom) in ready.withIndex()) {
            if (!shouldContinue() || asks >= MAX_ATTEMPTS) break
            if (i >= prefetchedUntil) {
                // The next few carts' checksums and own labels, side by side.
                prefetchedUntil = minOf(ready.size, i + PREFETCH)
                pre.clear()
                pre.putAll(prefetch(context, ready.subList(i, prefetchedUntil), shouldContinue))
                if (!shouldContinue()) break
            }
            var asked = false
            @Suppress("NAME_SHADOWING")
            val shouldContinue = StopLatch(shouldContinue)
            var outcome = "NOT_FOUND"
            var dumps: List<String> = emptyList()
            LabelNet.take()
            try {
                val early = pre[rom.uri]
                early?.trouble?.let(LabelNet::failed)
                val (whole, bare) = early?.let { it.whole to it.bare }
                    ?: checksumsOf(rom) { hash(context, rom) }
                dumps = listOfNotNull(whole, bare).distinct()
                // slot. for Android's own art set first (art.slot-android.app),
                // then ScreenScraper for the dumps it doesn't hold.
                val own = if (early != null) early.own
                    else try {
                        LabelTiming.time(LabelTiming.Kind.OWN) {
                            ownLabel(context, rom, listOfNotNull(whole, bare).distinct())
                        }
                    }
                    catch (error: Exception) { Log.w(TAG, "Own art set lookup failed", error); null }
                var guessed = false
                var media: Media? = own?.first
                var imageBytes: ByteArray? = own?.second
                val sums = listOfNotNull(whole, bare).distinct()
                if (own == null && creds == null) {
                    asks++
                    val guess = LabelTiming.time(LabelTiming.Kind.GUESS) {
                        guessLabel(context, rom, sums, shouldContinue)
                    }
                    if (guess == null) {
                        outcome = if (!shouldContinue()) "INTERRUPTED"
                            else if (guessUnavailable) "NETWORK_ERROR" else "NOT_FOUND"
                        continue
                    }
                    media = guess.first
                    imageBytes = guess.second
                    guessed = !guessExact
                } else if (own == null && creds != null) {
                    asks++
                    asked = true
                    var reply: Http? = null
                    for (crc in listOfNotNull(whole, bare).distinct()) {
                        if (!shouldContinue()) break
                        reply = LabelTiming.time(LabelTiming.Kind.SOURCE) { lookup(rom, crc, creds, shouldContinue) }
                        if (reply.code != 404) break
                        Thread.sleep(150L)
                    }
                    if (!shouldContinue()) { outcome = "INTERRUPTED"; break }
                    val answer = reply ?: continue
                    if (answer.code == 404) {
                        // ScreenScraper doesn't know the dump either: the game
                        // it most likely is, from our own set.
                        val guess = LabelTiming.time(LabelTiming.Kind.GUESS) {
                        guessLabel(context, rom, sums, shouldContinue)
                    }
                        if (guess == null) {
                            outcome = if (guessUnavailable) "NETWORK_ERROR" else "NOT_FOUND"
                            continue
                        }
                        media = guess.first
                        imageBytes = guess.second
                        guessed = !guessExact
                    } else when (answer.code) {
                        200 -> {}
                        400, 401, 403, 423, 426 -> {
                            // Refused credentials or a closed API: stop for an hour.
                            closedUntil = android.os.SystemClock.elapsedRealtime() + 3_600_000L
                            Log.w(TAG, "ScreenScraper refused the request: HTTP ${answer.code}")
                            outcome = "INTERRUPTED"
                            break
                        }
                        else -> { outcome = "NETWORK_ERROR"; continue }
                    }
                    if (media == null) {
                        val json = JSONObject(String(answer.body, Charsets.UTF_8))
                        val picked = pick(medias(json), rom) ?: continue
                        Thread.sleep(100L)
                        val image = LabelTiming.time(LabelTiming.Kind.SOURCE) {
                            get(picked.url, MAX_IMAGE, shouldContinue)
                        }
                        if (image.code != 200) { outcome = "NETWORK_ERROR"; continue }
                        media = picked
                        imageBytes = image.body
                    }
                }
                val chosen = media ?: continue
                val png = labelPng(imageBytes ?: continue, chosen, rom) ?: continue
                val target = CartLabelPaths.file(context.filesDir, rom.uri)
                // A personal scan replaces the label the automatic pass saved earlier (its bytes
                // equal the pass's own copy), never one Cart Studio or the person made.
                val pocket = PersonalLabels.folder(rom.platform) != null
                val picked = CartLabelReset.pickedMarker(target)
                val realDir = File(context.filesDir, REAL_DIR)
                val kept = PersonalLabels.keepReason(target, realDir, dumps, picked.exists())
                val replaces = chosen.region == PERSONAL && target.exists() && kept == null
                for (crc in dumps) {
                    // Another cart of the same dump may still wear the old copy.
                    if (pocket) PersonalLabels.keepPrevious(realDir, crc, png)
                    writeAtomic(File(realDir, "$crc.png"), png)
                }
                real.put(rom.uri, if (pocket) pocketKey(context) else true)
                dirty = true
                // The marker again: a pick can arrive while this cart is being fetched.
                if (target.exists() && (!replaces || picked.exists())) {
                    if (pocket && kept != null) logKept(rom, kept)
                    outcome = "EXISTS"; saved++; continue
                }
                target.parentFile?.mkdirs()
                // A guess is another game's label: the shelf adds the file name.
                CartLabelPaths.markBorrowed(target, guessed)
                val atomic = AtomicFile(target)
                val out = atomic.startWrite()
                try {
                    out.write(png)
                    atomic.finishWrite(out)
                } catch (error: Exception) {
                    atomic.failWrite(out)
                    throw error
                }
                saved++
                savedTotal++
                outcome = "SAVED"
                onSaved(rom.uri)
            } catch (error: Exception) {
                outcome = "NETWORK_ERROR"
                Log.w(TAG, "Label deferred for ${rom.title.take(80)}", error)
            } finally {
                val trouble = LabelNet.take()
                // Cut short or a failed server: nothing is remembered or taken away.
                outcome = LabelOutcome.settle(outcome, trouble, shouldContinue.stopped)
                when (outcome) {
                    "SAVED", "EXISTS" -> retry.finished(rom.uri)
                    "NOT_FOUND" -> {
                        // A pocket cart with no scan of its own is a text label: an earlier
                        // automatic box art goes (a label someone else made stays).
                        val pocket = PersonalLabels.folder(rom.platform) != null
                        if (pocket) try {
                            pocketMiss = rom.uri to dumps
                            val label = CartLabelPaths.file(context.filesDir, rom.uri)
                            val realDir = File(context.filesDir, REAL_DIR)
                            val kept = PersonalLabels.keepReason(label, realDir, dumps,
                                CartLabelReset.pickedMarker(label).exists())
                            if (kept != null) logKept(rom, kept)
                            else if (label.delete()) {
                                // The shared copy in realDir stays: another cart of the same
                                // dump compares against it to see its label is still automatic.
                                CartLabelPaths.markBorrowed(label, false)
                                real.remove(rom.uri)
                                // The shelf redraws it as a text label now, not at the next start.
                                onSaved(rom.uri)
                            }
                        } catch (error: Exception) { Log.w(TAG, "Pocket label not dropped", error) }
                        // ScreenScraper has no label for this file: don't ask
                        // again until the file changes.
                        retry.finished(rom.uri)
                        val miss = JSONObject().put("size", rom.size).put("modified", rom.modified)
                        if (pocket) miss.put("pocket", pocketKey(context))
                        state.put(rom.uri, miss)
                        dirty = true
                    }
                    "NETWORK_ERROR" -> {
                        val at = android.os.SystemClock.elapsedRealtime()
                        if (trouble != null) retry.outage(rom.uri, at, trouble) else retry.transient(rom.uri, at)
                        // A ROM that can't be read keeps whatever label it has.
                        if (dumps.isEmpty() && PersonalLabels.folder(rom.platform) != null &&
                            CartLabelPaths.file(context.filesDir, rom.uri).exists()) logKept(rom, "unreadable")
                    }
                }
                when (outcome) {
                    "SAVED" -> written++
                    "NOT_FOUND" -> notFound++
                    "NETWORK_ERROR" -> retried++
                }
                if (!retry.pending(rom.uri)) checked++
                AutoCartLabelDiagnostics.result(checked, savedTotal, outcome,
                    AutoCartLabelDiagnostics.HOME)
                Log.i(TAG, "HOME_ART_RESULT $outcome [${rom.platform}] ${rom.title.take(96)}")
            }
            if (asked) Thread.sleep(250L)
        }
        if (ready.isNotEmpty()) Log.i(LabelTiming.TAG, LabelTiming.step("home", ready.size, written, notFound,
            retried, LabelTiming.clock() - started))
        if (dirty) try {
            saveState(context, state)
            writeAtomic(File(context.filesDir, REAL_DONE), real.toString().toByteArray(Charsets.UTF_8))
        } catch (error: Exception) {
            Log.w(TAG, "Could not remember label misses", error)
        }
        waitMs = retry.nextDelayMs(missing.map { it.uri }, android.os.SystemClock.elapsedRealtime())
        val left = missing.any { retry.pending(it.uri) }
        val closedMs = closedUntil - android.os.SystemClock.elapsedRealtime()
        if (!pocketOnly && closedMs > 0L) waitMs = closedMs
        return left && shouldContinue()
    }
}
