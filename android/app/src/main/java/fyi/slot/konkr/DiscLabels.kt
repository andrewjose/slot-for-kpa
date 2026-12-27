package fyi.slot.konkr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.AtomicFile
import fyi.slot.konkr.SlotLog as Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Labels for PlayStation, PlayStation 2 and other discs: the game's front cover from
 * libretro-thumbnails, which the shelf fits into the cart's label like any
 * other picture.
 *
 * Which cover: a PlayStation or PS2 disc's product code (read from the CHD, ISO
 * or PBP itself, DiscId) names the game in Redump's list, so a renamed, translated
 * or hacked disc still gets its game's cover. Otherwise, and for every
 * TurboGrafx-CD disc (they carry no code), the closest box art name to the
 * filename (ArtGuess). A wrong guess is replaced in Cart Studio (slot. label,
 * Picture...), and a label Cart Studio saved is never overwritten.
 *
 * Bounded like the cart passes: a few discs per pass, only on the idle shelf,
 * and a disc with no cover close enough isn't asked again until its file
 * changes.
 */
internal object DiscLabels {
    private const val TAG = "SlotDiscLabels"
    private const val LIBRARY = "rom-library-cache-v1.json"
    // v2 (2026-11-29): discs libretro had no box for are asked again (LaunchBox).
    // v3 (2026-12-08): PS2 discs are looked up by product code (Redump PS2 DAT),
    // so their misses recorded before retry; v2's other misses carry over
    // (state()), so the bump does not re-ask every other disc.
    internal const val STATE = "disc-labels-v3.json"
    internal const val OLD_STATE = "disc-labels-v2.json"
    /** The covers as downloaded, for Cart Studio's Real Label. */
    private const val COVERS = "disc-covers"
    private const val MAX_LIBRARY_BYTES = RomLibrary.CACHE_MAX_BYTES.toLong()
    private const val MAX_IMAGE = 8 * 1024 * 1024
    private const val MAX_PER_PASS = 24
    /** Covers are kept this tall: the label well is far smaller. */
    private const val COVER_H = 720

    private val retry = AutoLabelRetryPolicy()

    /** A disc is identified once per run of the app: its product code, and the box chosen for it. */
    private val serials = LabelMemo<String>()
    private val choices = LabelMemo<String>()

    internal fun serialOf(disc: Disc, read: () -> String?): String? =
        serials.get(disc.uri, disc.size, disc.modified)
            ?: read()?.also { serials.put(disc.uri, disc.size, disc.modified, it) }

    /** `pick`: the name, and whether it was chosen with everything at hand (else not kept). */
    internal fun chosen(disc: Disc, pick: () -> Pair<String?, Boolean>): String? {
        choices.get(disc.uri, disc.size, disc.modified)?.let { return it.ifEmpty { null } }
        val (name, settled) = pick()
        if (settled) choices.put(disc.uri, disc.size, disc.modified, name.orEmpty())
        return name
    }

    private fun forgetIdentity(uri: String) {
        serials.forget(uri)
        choices.forget(uri)
    }

    /** Redo All Labels: this session's finished and failed carts are tried again. */
    fun forgetTries() {
        retry.forgetAll()
        serials.clear()
        choices.clear()
    }

    internal fun rearmExhausted(nowMs: Long): Int = retry.rearmExhausted(nowMs)

    internal fun networkBack(nowMs: Long) = retry.networkBack(nowMs)

    internal fun offlineBack(nowMs: Long) = retry.offlineBack(nowMs)

    @Volatile private var waitMs = 0L

    /** How long until a disc is due again, after [fill] said more are waiting. */
    fun nextDelayMs(): Long = waitMs

    /** A per-game rescrape: this disc is asked again (label worker only). Its
     *  miss record goes; its cached cover (Cart Studio's Real Label) stays
     *  until a new one is saved over it, so a failed rescrape loses nothing. */
    internal fun forgetOne(context: Context, uri: String) {
        retry.reset(uri)
        forgetIdentity(uri)
        try {
            val all = discs(context)
            val state = state(context, all)
            if (state.has(uri)) {
                state.remove(uri)
                writeAtomic(File(context.filesDir, STATE), state.toString().toByteArray(Charsets.UTF_8))
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not forget the disc label state of one cart", error)
        }
    }

    /** Labels moved or copied to another URI ([LabelAdopt]): a recorded miss
     *  goes with them (label worker only). Before the first current state file
     *  there is nothing to carry. */
    internal fun adopt(context: Context, moves: List<LabelAdopt.Move>) {
        val file = File(context.filesDir, STATE)
        val state = readState(file) ?: return
        var changed = false
        for (move in moves) {
            val old = state.optJSONObject(move.oldUri) ?: continue
            state.put(move.newUri, JSONObject(old.toString()).put("modified", move.modified))
            if (!move.copy) state.remove(move.oldUri)
            changed = true
        }
        if (changed) writeAtomic(file, state.toString().toByteArray(Charsets.UTF_8))
    }

    internal data class Disc(
        val uri: String, val platform: String, val title: String, val filename: String,
        val size: Long, val modified: Long,
        /** A multi-disc game's first disc: read for its code and named for
         *  its cover ("... (Disc 1)"). The cart's own file otherwise. */
        val firstUri: String = uri, val firstName: String = filename,
    )

    private fun discs(context: Context): List<Disc> {
        val file = File(context.filesDir, LIBRARY)
        if (!file.isFile || file.length() !in 1..MAX_LIBRARY_BYTES) return emptyList()
        val root = try { JSONObject(file.readText(Charsets.UTF_8)) } catch (_: Exception) { return emptyList() }
        val rows = root.optJSONArray("games") ?: return emptyList()
        return (0 until rows.length().coerceAtMost(RomLibrary.MAX_ROMS)).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val platform = row.optString("platform")
            val uri = row.optString("uri")
            if (platform !in ArtCatalogs.thumbRepos.keys || !uri.startsWith("content://")) return@mapNotNull null
            val firstUri = row.optJSONArray("discs")?.optString(0)?.takeIf { it.startsWith("content://") }
            val firstName = row.optJSONArray("disc_names")?.optString(0)?.takeIf { it.isNotBlank() }
            Disc(uri, platform, row.optString("title"), row.optString("filename"),
                row.optLong("size", -1), row.optLong("modified", -1),
                firstUri ?: uri, firstName ?: row.optString("filename"))
        }
    }

    private fun readState(file: File): JSONObject? = try {
        file.takeIf { it.isFile && it.length() < 4 * 1024 * 1024 }
            ?.readText(Charsets.UTF_8)?.let(::JSONObject)
    } catch (_: Exception) { null }

    /** Marks a state whose cart-shelf misses were dropped once for cart art. */
    internal const val CART_ART_KEY = "_cart_art_v2"

    /** 2026-12-08: N64, Neo Geo and Disk System discs, and PlayStation, PS2,
     *  Saturn and Dreamcast ones, that found no box are
     *  asked again, now that LaunchBox's cart or disc art may have one (3.0.15:
     *  only the Neo Geo still looks media art up; the rest show box art). Only
     *  once a LaunchBox list that carries media art (column 4) has actually
     *  been seen (`mediaSeen`): against an old 3-column list the recheck
     *  would be used up and find nothing. True when the state changed (to be
     *  written). */
    internal fun recheckCartMisses(state: JSONObject, all: List<Disc>, mediaSeen: Boolean): Boolean {
        if (state.optBoolean(CART_ART_KEY) || !mediaSeen) return false
        for (disc in all) if (CartArt.wantsMedia(disc.platform)) state.remove(disc.uri)
        state.put(CART_ART_KEY, true)
        return true
    }

    /** Marks a state that has dropped stale cart and disc scans of box-art
     *  systems (v1: 3.0.13; v2: 3.0.14 adds PlayStation; v3: 3.0.15 adds Saturn
     *  and Dreamcast). The marker lives in the state file, so a bump runs the
     *  pass once more for everyone who already ran the older one. */
    internal const val BOX_ART_KEY = "_box_art_v3"

    /** 3.0.13: N64, Disk System and PS2 games show box art only (PlayStation
     *  3.0.14, Saturn and Dreamcast 3.0.15). A label that
     *  3.0.12 saved from a cart or disc scan (its `.kind` sidecar says so) is
     *  deleted with its sidecars and cached cover, and the game's recorded
     *  miss is forgotten, so the box art is fetched once without Redo All
     *  Labels (the shelf ignores such a scan meanwhile). Labels without that
     *  sidecar (boxes, Cart Studio's) stay. True when the state changed. */
    internal fun dropStaleScans(filesDir: File, state: JSONObject, all: List<Disc>): Boolean {
        if (state.optBoolean(BOX_ART_KEY)) return false
        for (disc in all) {
            if (disc.platform !in CartArt.BOX_ART_SYSTEMS) continue
            state.remove(disc.uri)
            val label = CartLabelPaths.file(filesDir, disc.uri)
            if (!CartArt.isStaleScan(disc.platform, label)) continue
            label.delete()
            CartArt.markKind(label, null)
            CartLabelPaths.markBorrowed(label, false)
            coverFile(filesDir, disc.uri).delete()
        }
        state.put(BOX_ART_KEY, true)
        return true
    }

    /** Marks a state that has dropped 3.0.12's Neo Geo labels (3.0.13). */
    internal const val NEOGEO_ART_KEY = NeoGeoArt.RESET_KEY

    /** 3.0.13: Neo Geo labels 3.0.12 saved are dropped once (NeoGeoArt.dropOldLabels). */
    internal fun dropOldNeoGeoLabels(filesDir: File, state: JSONObject, all: List<Disc>): Boolean =
        NeoGeoArt.dropOldLabels(filesDir, File(filesDir, COVERS), state,
            all.filter { it.platform == Systems.NEOGEO }.map { it.uri })

    /** The miss list; before the first v3 write, v2's misses minus PS2 discs. */
    private fun state(context: Context, all: List<Disc>): JSONObject {
        val current = File(context.filesDir, STATE)
        if (current.exists()) return readState(current) ?: JSONObject()
        val old = readState(File(context.filesDir, OLD_STATE)) ?: return JSONObject()
        val kept = JSONObject()
        for (disc in all) {
            if (disc.platform == Systems.PS2) continue
            old.optJSONObject(disc.uri)?.let { kept.put(disc.uri, it) }
        }
        return kept
    }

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

    /** The disc was looked at and had no cover close enough (until it changes). */
    private fun known(state: JSONObject, disc: Disc): Boolean {
        val old = state.optJSONObject(disc.uri) ?: return false
        return old.optLong("size") == disc.size && old.optLong("modified") == disc.modified
    }

    private fun coverFile(filesDir: File, uri: String): File =
        File(File(filesDir, COVERS), CartLabelPaths.file(filesDir, uri).name)

    /** Which box art: by product code first, then the closest name. */
    internal fun choose(context: Context, disc: Disc, boxes: List<ArtGuess.Known>,
                        shouldContinue: () -> Boolean): String? {
        val name = disc.firstName.ifBlank { disc.title }
        val titles = ArrayList<String>()
        if (disc.platform == Systems.PSX || disc.platform == Systems.PS2) {
            val ext = name.substringAfterLast('.', "").lowercase()
            val serial = serialOf(disc) {
                LabelTiming.time(LabelTiming.Kind.HASH) { DiscId.serial(context, disc.firstUri, ext) }
            }
            if (serial != null) {
                val official = ArtCatalogs.discNames(context, disc.platform, serial, shouldContinue)
                val have = boxes.map { it.name }.toHashSet()
                val exact = official.map(ArtGuess::thumbnailName).filter { it in have }
                if (exact.isNotEmpty()) {
                    // Several discs of one game: the file's own disc number.
                    val number = ArtGuess.discOf(name)
                    val pick = exact.firstOrNull { number != null && ArtGuess.discOf(it) == number } ?: exact.first()
                    Log.i(TAG, "BY_CODE $serial ${name.take(70)} -> $pick")
                    return pick
                }
                titles += official
            }
        }
        if (disc.platform == Systems.NEOGEO) {
            // A Neo Geo file is named after its MAME set ("mslug.neo"), libretro's
            // box art after the dat's whole title ("Samurai Shodown _ Samurai
            // Spirits (NGM-045)"): NeoGeoSets says which, and a clone with no box
            // of its own wears its parent's.
            val set = NeoGeoSets.setOf(context, name)
            val own = NeoGeoSets.fullTitleOfSet(context, set)
            val parent = NeoGeoSets.parentOf(context, set)?.let { NeoGeoSets.fullTitleOfSet(context, it) }.orEmpty()
            val dat = listOf(own, parent).filter { it.isNotEmpty() }
            val have = boxes.map { it.name }.toHashSet()
            val exact = dat.map(ArtGuess::thumbnailName).firstOrNull { it in have }
            if (exact != null) {
                Log.i(TAG, "BY_SET $set ${name.take(70)} -> $exact")
                return exact
            }
            titles += dat.flatMap { listOf(it, NeoGeoSets.shelfTitle(it)) }
        }
        val best = ArtGuess.rank(ArtGuess.Clues(name, titles), boxes, 1).firstOrNull() ?: return null
        Log.i(TAG, "GUESS ${name.take(70)} -> ${best.known.name} %.2f".format(best.score))
        return best.known.name
    }

    private fun get(url: String, shouldContinue: () -> Boolean): Pair<Int, ByteArray?> {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 9_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "slot-for-android")
        }
        try {
            val code = LabelNet.noting { LabelNet.status(connection) }
            if (code != 200) return code to null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    if (!shouldContinue()) return -1 to null
                    val n = LabelNet.noting { input.read(buf) }
                    if (n < 0) break
                    if (out.size() + n > MAX_IMAGE) return -1 to null
                    out.write(buf, 0, n)
                }
            }
            return 200 to out.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    private fun isImage(b: ByteArray) = b.size >= 8 &&
        ((b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte()) ||
            (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()))

    /** The cover as a PNG at most COVER_H tall; null on a 404. Throws on a
     *  network error (the disc is asked again later). */
    private fun cover(platform: String, name: String, shouldContinue: () -> Boolean): ByteArray? {
        var target = name
        repeat(3) {
            val url = ArtCatalogs.boxArtUrl(platform, target) ?: return null
            val (code, body) = get(url, shouldContinue)
            if (code == 404) return null
            if (code != 200 || body == null) throw IllegalStateException("Cover HTTP $code")
            if (isImage(body)) return shrink(body)
            // A git symlink: raw.githubusercontent serves the linked path.
            val link = String(body, Charsets.UTF_8).trim()
            if (body.size > 400 || !link.endsWith(".png")) return null
            target = link.substringAfterLast('/').removeSuffix(".png")
        }
        return null
    }

    private fun shrink(bytes: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192) return null
        var sample = 1
        while (bounds.outHeight / (sample * 2) >= COVER_H) sample *= 2
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }) ?: return null
        val scaled = if (source.height > COVER_H) Bitmap.createScaledBitmap(source,
            (source.width * COVER_H / source.height).coerceAtLeast(1), COVER_H, true) else source
        return try {
            val out = ByteArrayOutputStream()
            if (scaled.compress(Bitmap.CompressFormat.PNG, 100, out)) out.toByteArray() else null
        } finally {
            if (scaled !== source) scaled.recycle()
            source.recycle()
        }
    }

    /**
     * Cart Studio opened on a disc: its system's box art names for Search
     * game... (ArtNames/<system>.tsv, "name<TAB>name": the first column is
     * what a pick sends back), and its downloaded cover as the Real Label.
     */
    fun studio(context: Context, uri: String): Pair<ByteArray?, ByteArray?> {
        val disc = discs(context).firstOrNull { it.uri == uri } ?: return null to null
        try {
            val names = File(File(context.filesDir, "ArtNames").apply { mkdirs() }, "${disc.platform}.tsv")
            if (!names.isFile || System.currentTimeMillis() - names.lastModified() > 24L * 60 * 60 * 1000) {
                ArtCatalogs.boxArts(context, disc.platform) { true }?.let { boxes ->
                    writeAtomic(names, boxes.joinToString("") { "${it.name}\t${it.name}\n" }
                        .toByteArray(Charsets.UTF_8))
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Box art names unavailable for Cart Studio", error)
        }
        return studioArt(context, uri)
    }

    /** Search game... picked a box art name: that cover, or null. */
    fun studioCover(platform: String, name: String): ByteArray? = try {
        cover(platform, name) { true }
    } catch (error: Exception) {
        Log.w(TAG, "Cover unavailable: $name", error); null
    }

    /** Cart Studio's Real Label for a disc: its downloaded cover. */
    fun studioArt(context: Context, uri: String): Pair<ByteArray?, ByteArray?> {
        val file = coverFile(context.filesDir, uri)
        val cover = if (file.isFile && file.length() in 8L..MAX_IMAGE.toLong())
            runCatching { file.readBytes() }.getOrNull() else null
        return cover to null
    }

    /** Returns true when more discs are waiting (another pass is wanted). */
    fun fill(context: Context, shouldContinue: () -> Boolean, onSaved: (String) -> Unit,
             only: String? = null): Boolean {
        if (!shouldContinue()) return false
        val all = discs(context)
        if (all.isEmpty()) return false
        val state = state(context, all)
        var dirty = dropStaleScans(context.filesDir, state, all)
        dirty = dropOldNeoGeoLabels(context.filesDir, state, all) || dirty
        if (!state.optBoolean(CART_ART_KEY)) {
            // Load the media platforms' lists (the old 3-column ones are
            // refetched once); the recheck waits until one has cart/disc art.
            val seen = all.map { it.platform }.distinct().filter { CartArt.wantsMedia(it) }
                .map { LaunchBoxArt.mediaListSeen(context, it, shouldContinue) }
            dirty = recheckCartMisses(state, all, seen.any { it }) || dirty
        }
        val missing = all.filter {
            !CartLabelPaths.file(context.filesDir, it.uri).exists() && !known(state, it) && retry.pending(it.uri) &&
                (only == null || it.uri == only)
        }
        if (missing.isEmpty()) return false
        val now = android.os.SystemClock.elapsedRealtime()
        var done = 0
        val due = missing.filter { retry.ready(it.uri, now) }
        var saved = 0
        var notFound = 0
        var retried = 0
        val started = LabelTiming.clock()
        LabelTiming.reset()
        for (disc in due) {
            if (!shouldContinue() || done >= MAX_PER_PASS) break
            done++
            @Suppress("NAME_SHADOWING")
            val shouldContinue = StopLatch(shouldContinue)
            var outcome = "NOT_FOUND"
            LabelNet.take()
            try {
                val fileName = disc.firstName.ifBlank { disc.title }
                var name: String? = null
                var png: ByteArray? = null
                var japanese = false
                var kind: String? = null
                if (disc.platform == Systems.NEOGEO) {
                    // 3.0.13: slot. for Android's own art set first (its label
                    // scans fit the AES cart's well); LaunchBox's cart scan and
                    // libretro's box art stay behind it, in that order.
                    try {
                        LabelTiming.time(LabelTiming.Kind.OWN) {
                            NeoGeoArt.fetch(context, fileName, disc.title)
                        }?.let { scan ->
                            shrink(scan)?.let { cut ->
                                png = cut
                                name = fileName
                                kind = CartArt.KIND_CART
                            }
                        }
                    } catch (error: Exception) {
                        Log.w(TAG, "Own art set unavailable for ${fileName.take(60)}", error)
                    }
                    if (!shouldContinue()) { outcome = "INTERRUPTED"; break }
                }
                if (png == null && CartArt.wantsMedia(disc.platform)) {
                    // Cart or disc art first; the box exactly as before when
                    // LaunchBox has none (or can't be reached right now).
                    try {
                        LabelTiming.time(LabelTiming.Kind.SOURCE) {
                            LaunchBoxArt.fetch(context, disc.platform, fileName, LaunchBoxArt.Kind.MEDIA,
                                shouldContinue)
                        }?.let { media ->
                            if (isImage(media.bytes)) {
                                CartArt.labelPng(media.bytes, disc.platform)?.let { cut ->
                                    png = shrink(cut)
                                    name = media.name
                                    japanese = media.japanese
                                    kind = CartArt.kindOf(disc.platform)
                                }
                            }
                        }
                    } catch (error: java.io.IOException) {
                        Log.w(TAG, "Cart art unavailable for ${fileName.take(60)}; using the box", error)
                    }
                    if (!shouldContinue()) { outcome = "INTERRUPTED"; break }
                }
                if (png == null) {
                    // libretro-thumbnails, else LaunchBox's box (Andrew, 2026-11-29): also
                    // when libretro failed. A LaunchBox box saved then is kept.
                    val boxes = ArtCatalogs.boxArts(context, disc.platform, shouldContinue)
                    class Cover(val png: ByteArray, val name: String, val japanese: Boolean)
                    val found = LabelOutcome.withFallback(shouldContinue, {
                        checkNotNull(boxes) { "Box art list unavailable" }
                        val pickedName = chosen(disc) {
                            val pick = choose(context, disc, boxes, shouldContinue)
                            // Without the Redump list the pick is by file name only: asked again.
                            val byCode = disc.platform == Systems.PSX || disc.platform == Systems.PS2
                            pick to (shouldContinue() && (!byCode ||
                                ArtCatalogs.dat(context, disc.platform, shouldContinue) != null))
                        }
                        pickedName?.let { picked ->
                            LabelTiming.time(LabelTiming.Kind.SOURCE) {
                                cover(disc.platform, picked, shouldContinue)
                            }?.let { Cover(it, picked, picked.contains("(Japan", ignoreCase = true)) }
                        }
                    }, {
                        LabelTiming.time(LabelTiming.Kind.SOURCE) {
                            LaunchBoxArt.box(context, disc.platform, fileName, shouldContinue)
                        }?.let { box ->
                            if (!isImage(box.bytes)) null
                            else shrink(box.bytes)?.let { Cover(it, box.name, box.japanese) }
                        }
                    }, { error -> Log.w(TAG, "libretro cover unavailable for ${fileName.take(60)}", error) })
                    png = found.value?.png
                    name = found.value?.name
                    japanese = found.value?.japanese == true
                    if (found.value == null && found.primaryFailed) {
                        outcome = "NETWORK_ERROR"
                        continue
                    }
                }
                val label = png ?: continue
                val shown = name ?: continue
                if (!shouldContinue()) { outcome = "INTERRUPTED"; break }
                writeAtomic(coverFile(context.filesDir, disc.uri), label)
                val target = CartLabelPaths.file(context.filesDir, disc.uri)
                // Never over a label Cart Studio saved meanwhile.
                if (target.exists()) { outcome = "EXISTS"; continue }
                // Another game's cover (a hack keeps its game's product code):
                // the shelf adds the disc's file name.
                // A Japanese cover too: the file's English name goes on it
                // (Andrew, 2026-11-29).
                CartLabelPaths.markBorrowed(target,
                    CartLabelPaths.differs(fileName, shown) || japanese)
                writeAtomic(target, label)
                CartArt.markKind(target, kind)
                outcome = "SAVED"
                onSaved(disc.uri)
            } catch (error: Exception) {
                outcome = "NETWORK_ERROR"
                Log.w(TAG, "Disc label deferred for ${disc.title.take(80)}", error)
            } finally {
                val trouble = LabelNet.take()
                // Cut short or a failed server: never a disc without a cover.
                outcome = LabelOutcome.settle(outcome, trouble, shouldContinue.stopped)
                when (outcome) {
                    "SAVED", "EXISTS" -> retry.finished(disc.uri)
                    "NOT_FOUND" -> {
                        retry.finished(disc.uri)
                        state.put(disc.uri, JSONObject().put("size", disc.size).put("modified", disc.modified))
                        dirty = true
                    }
                    "NETWORK_ERROR" -> android.os.SystemClock.elapsedRealtime().let { at ->
                        if (trouble != null) retry.outage(disc.uri, at, trouble) else retry.transient(disc.uri, at)
                    }
                }
                when (outcome) {
                    "SAVED" -> saved++
                    "NOT_FOUND" -> notFound++
                    "NETWORK_ERROR" -> retried++
                }
                Log.i(TAG, "DISC_ART_RESULT $outcome [${disc.platform}] ${disc.title.take(90)}")
            }
            Thread.sleep(100L)
        }
        if (due.isNotEmpty()) Log.i(LabelTiming.TAG, LabelTiming.step("disc", due.size, saved, notFound,
            retried, LabelTiming.clock() - started))
        if (dirty) try {
            writeAtomic(File(context.filesDir, STATE), state.toString().toByteArray(Charsets.UTF_8))
        } catch (error: Exception) {
            Log.w(TAG, "Could not remember disc label misses", error)
        }
        waitMs = retry.nextDelayMs(missing.map { it.uri }, android.os.SystemClock.elapsedRealtime())
        return missing.any { retry.pending(it.uri) } && shouldContinue()
    }
}
