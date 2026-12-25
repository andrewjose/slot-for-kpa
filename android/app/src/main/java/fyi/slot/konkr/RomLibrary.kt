package fyi.slot.konkr

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.HashSet
import java.util.Locale

/**
 * Read-only ROM discovery using the Storage Access Framework.
 * Only file names, small cartridge headers and opaque content URIs are read.
 * No commercial games, BIOS files, or writable access are requested or copied.
 */
internal object RomLibrary {
    /**
     * The most carts a shelf holds (library.rs keeps the same bound). 5,000
     * left a bigger folder with an empty shelf (upstream #122, 2.5.1).
     */
    internal const val MAX_ROMS = 10_000
    /** Files listed before reading: room for ZIPs and .bins that are not
     *  carts (other systems' ZIPs in folders with names slot. doesn't know). */
    private const val MAX_CANDIDATES = MAX_ROMS * 3
    private const val MAX_DIRECTORIES = 5000
    /** The saved index of MAX_ROMS carts, with long non-Latin names. */
    internal const val CACHE_MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_DEPTH = 12

    internal data class ScanResult(val json: String, val count: Int, val truncated: Boolean)
    /** Ignore SAF iteration order, but never hide real additions/removals. */
    internal data class IndexEntry(
        val uri: String, val title: String, val filename: String, val platform: String,
        val code: String, val colorOnly: Boolean, val size: Long, val modified: Long,
        val gbTitle: String = "", val gbCode: String = "",
        val gbJapan: Boolean = false, val gbCgbFlag: Int = -1,
        val homeTitle: String = "", val homeRegion: String = "",
        val homeBattery: Boolean = false, val homeMaker: String = "",
        val romExt: String = "", val homeRegionV: Int = 0,
        /** [RomCopies]' marks: a copy that hides or shows changes the shelf. */
        val copies: String = ""
    )
    internal fun equivalentEntries(left: List<IndexEntry>, right: List<IndexEntry>): Boolean {
        if (left.size != right.size) return false
        val a = left.associateBy { it.uri }
        val b = right.associateBy { it.uri }
        return a.size == left.size && b.size == right.size && a == b
    }
    internal fun indexEntries(json: String): List<IndexEntry> {
        val arr = JSONArray(json)
        require(arr.length() <= MAX_ROMS) { "ROM index exceeds bound" }
        return (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            IndexEntry(obj.getString("uri"), obj.optString("title"),
                obj.optString("filename"), obj.optString("platform"),
                obj.optString("code"), obj.optBoolean("color_only"),
                obj.optLong("size", -1), obj.optLong("modified", -1),
                obj.optString("gb_title"), obj.optString("gb_code"),
                obj.optBoolean("gb_japan"), obj.optInt("gb_cgb_flag", -1),
                obj.optString("home_title"), obj.optString("home_region"),
                obj.optBoolean("home_battery"), obj.optString("home_maker"),
                obj.optString("rom_ext"), obj.optInt("home_region_v", 0),
                listOf(RomCopies.COPY_OF, RomCopies.COPIES, RomCopies.COPY_FOLDER).joinToString("|") { obj.optString(it) })
        }
    }
    internal fun sameIndex(before: String, after: String): Boolean =
        equivalentEntries(indexEntries(before), indexEntries(after))
    /** `tgcd`: inside a TurboGrafx-CD folder (Systems.isTgcdFolder);
     *  `psp`: inside a PSP folder (Systems.isPspFolder);
     *  `ps2`: inside a PS2 folder (Systems.isPs2Folder);
     *  `saturn`, `dreamcast`: inside a Saturn / Dreamcast folder. */
    private data class Directory(val id: String, val depth: Int, val folder: String,
                                 val tgcd: Boolean = false, val psp: Boolean = false,
                                 val ps2: Boolean = false, val saturn: Boolean = false,
                                 val dreamcast: Boolean = false)
    /** A cart file listed in the first pass, read in the second. */
    private data class Candidate(val id: String, val name: String, val extension: String,
                                 val size: Long, val modified: Long, val dir: Directory)

    /** Every cartridge of Systems.ROM_EXTENSIONS, and ZIPs holding one. */
    internal fun isSupportedRomExtension(extension: String): Boolean =
        extension.lowercase(Locale.ROOT).let { it == "zip" || it in Systems.ROM_EXTENSIONS }

    /**
     * Re-scan the selected tree, but avoid re-opening every ROM header when
     * its exact SAF URI, display name, size and last-modified time match our
     * previously persisted library index. Unknown provider metadata still
     * forces a real header read (never trust size=0 or modified=0).
     *
     * Two passes: the folders are listed first (progress reports the carts
     * found, total 0), then each cart is read (progress reports done/total).
     *
     * `shelve` (RomFolders.shelve) gives the system each game is shelved as
     * in this folder, or null to leave it to another folder.
     */
    fun scan(context: Context, treeUri: Uri, oldGamesJson: String? = null,
             progress: ((done: Int, total: Int) -> Unit)? = null,
             shelve: ((platform: String, colorOnly: Boolean) -> String?)? = null,
             tgcdTree: Boolean = false, keepPrevious: Boolean = true,
             pspTree: Boolean = false, ps2Tree: Boolean = false,
             saturnTree: Boolean = false, dreamcastTree: Boolean = false): ScanResult {
        val previous = LinkedHashMap<String, JSONObject>()
        val cachedJson = oldGamesJson ?: try {
            val cache = java.io.File(context.filesDir, "rom-library-cache-v1.json")
            if (cache.length() > CACHE_MAX_BYTES) null
            else JSONObject(cache.readText(Charsets.UTF_8)).let { meta ->
                if (meta.optInt("schema") == 1 &&
                    meta.optString("root") == treeUri.toString())
                    meta.optJSONArray("games")?.toString()
                else null
            }
        } catch (_: Exception) { null }
        if (cachedJson != null) {
            try {
                val cached = JSONArray(cachedJson)
                for (index in 0 until cached.length().coerceAtMost(MAX_ROMS)) {
                    val entry = cached.optJSONObject(index) ?: continue
                    val uri = entry.optString("uri")
                    if (uri.startsWith("content://")) previous[uri] = entry
                }
            } catch (_: Exception) {
                // Bad cache affects speed only; discovery still reads headers.
            }
        }
        var headersRead = 0
        var headersReused = 0
        val resolver = context.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val pending = ArrayDeque<Directory>()
        val seen = HashSet<String>()
        // Search the user-selected SAF tree, including custom layouts, but
        // skip folders that ES-DE names after systems slot. does not run.
        pending.add(Directory(rootId, 0, "", tgcdTree, pspTree, ps2Tree, saturnTree, dreamcastTree))
        android.util.Log.i("SlotKonkr", "ROM scan scope: selected tree without other systems' folders")
        val games = JSONArray()
        var directories = 0
        var truncated = false
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        val found = ArrayList<Candidate>()
        while (pending.isNotEmpty()) {
            if (directories >= MAX_DIRECTORIES || found.size >= MAX_CANDIDATES) {
                truncated = true
                break
            }
            val dir = pending.removeFirst()
            if (!seen.add(dir.id)) continue
            directories++
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dir.id)
            // Null means provider unavailable, not an empty ROM folder.
            val listing = resolver.query(children, columns, null, null, null)
                ?: throw java.io.IOException("SAF folder listing unavailable")
            listing.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(columns[0])
                val nameIndex = cursor.getColumnIndexOrThrow(columns[1])
                val mimeIndex = cursor.getColumnIndexOrThrow(columns[2])
                // Cloud/document providers may omit these optional columns.
                val sizeIndex = cursor.getColumnIndex(columns[3])
                val modifiedIndex = cursor.getColumnIndex(columns[4])
                while (cursor.moveToNext()) {
                    val id = cursor.getString(idIndex) ?: continue
                    val name = cursor.getString(nameIndex) ?: continue
                    val mime = cursor.getString(mimeIndex) ?: continue
                    if (name.startsWith(".")) continue
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (dir.depth < MAX_DEPTH && !ignoredDirectory(name)) {
                            pending.add(Directory(id, dir.depth + 1, name,
                                dir.tgcd || Systems.isTgcdFolder(name),
                                dir.psp || Systems.isPspFolder(name),
                                dir.ps2 || Systems.isPs2Folder(name),
                                dir.saturn || Systems.isSaturnFolder(name),
                                dir.dreamcast || Systems.isDreamcastFolder(name)))
                        }
                        continue
                    }

                    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (!isSupportedRomExtension(extension)) continue
                    // A .gz or .zso is a PS2 disc only in a PS2 folder.
                    if (extension in Systems.PS2_ONLY_EXT && !dir.ps2) continue
                    // MDS/CCD are Saturn images, GDI/CDI Dreamcast ones: only in their folder.
                    if (extension in Systems.SATURN_ONLY_EXT && !dir.saturn) continue
                    if (extension in Systems.DREAMCAST_ONLY_EXT && !dir.dreamcast) continue
                    // An .m3u in a Saturn/Dreamcast folder is nobody's game (the
                    // hand-off can't resolve its relative paths): its discs show alone.
                    if ((dir.saturn || dir.dreamcast) && extension == "m3u") continue
                    if (found.size >= MAX_CANDIDATES) {
                        truncated = true
                        break
                    }
                    val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex))
                        cursor.getLong(sizeIndex) else -1L
                    val modified = if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex))
                        cursor.getLong(modifiedIndex) else -1L
                    found.add(Candidate(id, name, extension, size, modified, dir))
                }
            }
            progress?.invoke(found.size, 0)
        }
        // A .bin beside a cue sheet or GDI in a Saturn/Dreamcast folder is one of
        // its tracks, not a game (outside those folders a .bin is only ever a
        // Mega Drive cart, by its SEGA header).
        val sheetFolders = found.filter { (it.dir.saturn || it.dir.dreamcast) &&
            it.extension in Systems.TRACK_SHEET_EXT }.map { it.dir.id }.toHashSet()
        found.removeAll { (it.dir.saturn || it.dir.dreamcast) &&
            Systems.isNotAGameInDiscFolder(it.extension, it.dir.id in sheetFolders) }
        val sets = discSets(context, treeUri, found)
        for ((index, candidate) in found.withIndex()) {
            progress?.invoke(index, found.size)
            // A disc of a multi-disc game: on its game's cart, not its own.
            if (candidate.id in sets.consumed) continue
            if (games.length() >= MAX_ROMS) {
                truncated = true
                break
            }
            val (id, name, extension, size, modified, dir) = candidate
            val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
            // Keep the shelf title identical to the RetroArch save basename
            // (a grouped game's is its name without "(Disc N)", as its save).
            val title = (sets.titles[id] ?: name.substringBeforeLast('.')).trim().take(200)
            if (title.isEmpty()) continue
            val uriText = fileUri.toString()
            val old = previous[uriText]
            val reuse = old != null && canReuseHeader(
                old.optString("title"), old.optLong("size", -1),
                old.optLong("modified", -1), title, size, modified) &&
                // Old indexes lack the GB header metadata used by
                // Cart Studio. Read only 0x150 bytes once to migrate.
                // Older ones also lack whether a GB/GBA cart has a
                // battery (2026-11): read once more to learn it.
                (old.has("home_battery") && (old.optString("platform") == "GBA" ||
                    old.has("gb_cgb_flag") || old.has("home_maker"))) &&
                // A .neo's header NAME (3.0.9) is read once for older indexes.
                (extension != "neo" || old.has("home_title")) &&
                // A zipped N64 cart from an index before 3.0.21 has no rom_ext:
                // reused, it would fall back to "gb" and never get its region.
                // Read its ZIP once more.
                !(extension == "zip" && old.optString("platform") == Systems.N64 && !old.has("rom_ext"))
            // ZIP archives remain a single shelf cartridge identified
            // by the ZIP's SAF URI and filename. Resolve the embedded
            // ROM header/extension only on cache misses.
            val zipped = extension == "zip"
            val zipHeader = if (zipped && !reuse) {
                try {
                    resolver.openInputStream(fileUri)?.use { input ->
                        RomSource.inspect(input, name)
                    }
                } catch (error: Exception) {
                    android.util.Log.w("SlotKonkr",
                        "Skipping unsupported/corrupt cartridge ZIP: " +
                            name.take(80), error)
                    null
                }
            } else null
            if (zipped && !reuse && zipHeader == null) continue
            val knownZipExt = if (zipped) old?.optString("rom_ext")?.takeIf { it.isNotEmpty() } else null
            // An index up to 3.3.0-test19 did not note what a GB, GBA, Neo Geo or FDS ZIP holds: look once. A ZIP
            // that can't be read keeps its cart, and is looked at again at the next scan.
            val lookedExt = if (zipped && reuse && knownZipExt == null) try {
                resolver.openInputStream(fileUri)?.use { input -> RomSource.inspect(input, name).extension }
            } catch (_: Exception) { null } else null
            val embeddedExtension = zipHeader?.extension
                ?: if (zipped) knownZipExt ?: lookedExt
                    ?: Systems.zippedExtension(old?.optString("platform").orEmpty()) else extension
            val gba = embeddedExtension == "gba"
            val home = Systems.isHome(embeddedExtension)
            // An N64 cart is no HOME_PLATFORMS shelf, but its mould needs a region too.
            val n64 = Systems.platformFor(embeddedExtension) == Systems.N64
            var homeHeader = Systems.HomeHeader("", "", false)
            var code: String
            var colorOnly: Boolean
            var platform: String
            var gbTitle = ""
            var gbCode = ""
            var gbJapan = false
            var gbCgbFlag = -1
            if (reuse && old != null) {
                headersReused++
                code = old.optString("code")
                colorOnly = old.optBoolean("color_only")
                // A disc's shelf comes from its folder, not its header: an
                // index from before the TurboGrafx-CD shelf filed every CHD
                // as a PlayStation's.
                platform = if (Systems.isDisc(embeddedExtension))
                    Systems.platformFor(embeddedExtension, dir.tgcd, dir.psp, dir.ps2,
                        dir.saturn, dir.dreamcast)!!
                // An index from 3.0.7/3.0.8 filed N64 carts as "GB".
                else Systems.ownShelf(embeddedExtension) ?: old.optString("platform")
                gbTitle = old.optString("gb_title")
                gbCode = old.optString("gb_code")
                gbJapan = old.optBoolean("gb_japan")
                gbCgbFlag = old.optInt("gb_cgb_flag", -1)
                homeHeader = Systems.HomeHeader(old.optString("home_title"),
                    old.optString("home_region"), old.optBoolean("home_battery"),
                    old.optString("home_maker"))
            } else {
                headersRead++
                val header = zipHeader?.bytes
                    ?: cartridgeHeader(context, fileUri, Systems.headerBytes(embeddedExtension))
                // A .bin is a Mega Drive cart only with a SEGA header; in a
                // Saturn or Dreamcast folder it is a disc image, whatever its header.
                val discBin = embeddedExtension == "bin" && (dir.saturn || dir.dreamcast)
                if (!discBin && !Systems.acceptsHeader(embeddedExtension, header)) continue
                if (discBin) homeHeader = Systems.HomeHeader("", Systems.regionFromName(name), false)
                else if (home || n64) homeHeader = Systems.homeHeader(embeddedExtension, header, name)
                else if (!gba) homeHeader = Systems.HomeHeader(
                    if (embeddedExtension.lowercase(Locale.ROOT) in Systems.NEOGEO_EXT) Systems.neoName(header) else "",
                    "", Systems.gbBattery(header))
                else homeHeader = Systems.HomeHeader("", "", try {
                    resolver.openInputStream(fileUri)?.use { input ->
                        RomSource.useRom(input, name) { rom, _ -> Systems.gbaBattery(rom) }
                    } ?: false
                } catch (_: Exception) { false })
                // The WonderSwan's save type is in the footer, at the ROM's end.
                if (home && Systems.platformFor(embeddedExtension) == Systems.WS) {
                    homeHeader = homeHeader.copy(battery = try {
                        resolver.openInputStream(fileUri)?.use { input ->
                            RomSource.useRom(input, name) { rom, _ -> Systems.wsBattery(rom) }
                        } ?: false
                    } catch (_: Exception) { false })
                }
                // Use the exact Nintendo GB header fields read by
                // Cart Studio's automatic shell selector. Never infer
                // colours from the ROM filename or download artwork.
                if (!gba && !home && header.size >= 0x14b) {
                    gbTitle = String(header, 0x134, 11, Charsets.US_ASCII)
                        .substringBefore('\u0000').trim()
                    gbCode = String(header, 0x13f, 4, Charsets.US_ASCII)
                        .takeIf { value -> value.all { it in 'A'..'Z' || it in '0'..'9' } }
                        ?: ""
                    gbJapan = header[0x14a].toInt() == 0
                    gbCgbFlag = header[0x143].toInt() and 0xff
                }
                code = if (gba && header.size >= 0xb0) {
                    String(header, 0xac, 4, Charsets.US_ASCII)
                        .takeIf { it.all { c -> c in 'A'..'Z' || c in '0'..'9' } }
                        ?: ""
                } else ""
                colorOnly = !gba && !home && (embeddedExtension == "gbc" ||
                    (header.size > 0x143 && (header[0x143].toInt() and 0xff) == 0xc0))
                val container = dir.folder.lowercase(Locale.ROOT)
                val gbColor = !gba && !home && (embeddedExtension == "gbc" || colorOnly ||
                    container == "gbc" || container == "game boy color")
                platform = when {
                    home -> Systems.platformFor(embeddedExtension, dir.tgcd, dir.psp, dir.ps2,
                        dir.saturn, dir.dreamcast)!!
                    gba -> "GBA"
                    gbColor -> "GBC"
                    // A .gb is a Game Boy's; .z64/.n64/.v64, .neo and .fds/.qd
                    // name their own shelf (Systems.cartShelf).
                    else -> Systems.cartShelf(embeddedExtension)
                }
            }
            // The shelf mould's region (Saturn square case, N64 Japanese box, ...)
            // when neither the file name nor a cart header gave one: read it from
            // the disc or N64 cart itself. An index from before 3.0.21 has no
            // "home_region_v" marker, and one from an older reader has a smaller one,
            // so its empty region is read once more.
            var regionRead = true
            if ((home || n64) && Systems.needsHeaderRegion(platform, embeddedExtension, homeHeader.region,
                    Systems.regionMarkCurrent(old?.optInt("home_region_v", 0) ?: 0) && reuse, zipped) &&
                // A fresh N64 read already parsed its header above.
                (platform != Systems.N64 || reuse)) {
              if (Thread.currentThread().isInterrupted) {
                // Skipped, not read: leave the marker off so the next scan retries.
                regionRead = false
              } else {
                val found = if (platform == Systems.N64)
                    Systems.n64Header(cartridgeHeader(context, fileUri,
                        Systems.headerBytes(embeddedExtension)), "")
                else null
                val region = found?.region ?: DiscId.region(context, uriText, embeddedExtension, platform)
                android.util.Log.i("SlotKonkr", "Header region ${platform} ${name.take(80)}: " +
                    region.ifEmpty { "none" })
                if (region.isNotEmpty())
                    homeHeader = homeHeader.copy(region = region,
                        title = homeHeader.title.ifEmpty { found?.title.orEmpty() })
              }
            }
            if (shelve != null) platform = shelve(platform, colorOnly) ?: continue
            val game = JSONObject()
                .put("title", title)
                .put("filename", name)
                .put("platform", platform)
                .put("uri", uriText)
                .put("code", code)
                .put("color_only", colorOnly)
                .put("size", size)
                .put("modified", modified)
            if (home) {
                // The home console shells, labels and battery read
                // these; rom_ext lets a cached ZIP keep its system.
                game.put("rom_ext", embeddedExtension)
                    .put("home_title", homeHeader.title)
                    .put("home_region", homeHeader.region)
                    .put("home_battery", homeHeader.battery)
                    .put("home_maker", homeHeader.maker)
            } else {
                // GB/GBC/GBA: the board shows a battery only for a
                // cart that keeps its save on one.
                game.put("home_battery", homeHeader.battery)
                // N64: the Japanese box (3.0.21 reads the cart's country byte).
                if (n64) game.put("home_region", homeHeader.region)
                // A .neo's header NAME: the shelf's title when no table has the set.
                if (platform == Systems.NEOGEO) game.put("home_title", homeHeader.title)
            }
            // rom_ext keeps a reused zipped N64's platform and extension, and is what files a zipped cart's saves.
            // Never a guess: only what the ZIP was seen to hold.
            if (!home && (n64 || (zipped && (zipHeader != null || knownZipExt != null || lookedExt != null))))
                game.put("rom_ext", embeddedExtension)
            if ((home || n64) && regionRead)
                game.put("home_region_v", Systems.HOME_REGION_VERSION)
            sets.discs[id]?.let { discs ->
                game.put("discs", JSONArray(discs.map { it.first }))
                    .put("disc_names", JSONArray(discs.map { it.second }))
            }
            if (!home && !gba) {
                game.put("gb_title", gbTitle)
                    .put("gb_code", gbCode)
                    .put("gb_japan", gbJapan)
                    .put("gb_cgb_flag", gbCgbFlag)
            }
            games.put(game)
        }
        progress?.invoke(found.size, found.size)
        // A partial read never removes a cart: the carts of the last index
        // this scan didn't reach stay, after the ones it found (upstream
        // #122: a fresh install used to keep its empty shelf instead). With
        // per-system folders, scanRoots does this across all the folders.
        if (truncated && keepPrevious) {
            val listed = HashSet<String>(games.length() * 2)
            for (k in 0 until games.length()) listed.add(games.getJSONObject(k).optString("uri"))
            for ((uri, old) in previous) {
                if (games.length() >= MAX_ROMS) break
                if (uri !in listed) games.put(old)
            }
        }
        android.util.Log.i("SlotKonkr", "ROM scan: $directories folders, ${games.length()} carts, " +
            "headers read=$headersRead, reused=$headersReused")
        return ScanResult(games.toString(), games.length(), truncated)
    }

    /** Only stable nonzero provider metadata permits skipping a header read. */
    internal fun canReuseHeader(oldTitle: String?, oldSize: Long, oldModified: Long,
                                title: String, size: Long, modified: Long): Boolean =
        oldTitle == title && size > 0 && modified > 0 &&
            oldSize == size && oldModified == modified

    private fun ignoredDirectory(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower in IGNORED_DIRECTORIES || lower in OTHER_SYSTEM_DIRECTORIES
    }

    private val IGNORED_DIRECTORIES = setOf(
        "bios", "saves", "savestates", "states", "screenshots", "videos",
        "themes", "media", "images", "artwork", "covers", "system volume information",
        // ES-DE's scraped media, gamelists and its own folder: never ROMs.
        "downloaded_media", "gamelists", "manuals", "es-de"
    )

    /**
     * ES-DE ROM folder names of systems slot. does not run (the ES-DE
     * convention most handheld setups follow). Their folders can hold
     * thousands of files, and listing them through SAF is most of a scan's
     * time. Our own systems' folders (gb, gbc, gba, sgb, nes, famicom, snes,
     * sfc, snesna, megadrive, megadrivejp, genesis, psx) and any folder with an
     * unknown name are still searched, so custom layouts keep working.
     */
    internal val OTHER_SYSTEM_DIRECTORIES = setOf(
        "3do", "adam", "ags", "amiga", "amiga1200", "amiga600", "amigacd32", "amstradcpc",
        "android", "apple2", "apple2gs", "arcade", "arcadia", "archimedes", "arduboy",
        "astrocde", "atari2600", "atari5200", "atari7800", "atari800", "atarijaguar",
        "atarijaguarcd", "atarilynx", "atarist", "atarixe", "atomiswave", "bbcmicro", "c64",
        "cdimono1", "cdtv", "chailove", "channelf", "coco", "colecovision", "consolearcade",
        "cps", "cps1", "cps2", "cps3", "crvision", "daphne", "desktop", "doom", "dos",
        "dragon32", "easyrpg", "electron", "emulators", "epic", "fba", "fbneo",
        "flash", "fm7", "fmtowns", "fpinball", "gamate", "gameandwatch", "gamecom",
        "gamegear", "gc", "gmaster", "gx4000", "intellivision", "j2me", "kodi", "laserdisc",
        "lcdgames", "lowresnx", "lutro", "macintosh", "mame", "mame-advmame", "mastersystem",
        "megacd", "megacdjp", "megaduck", "mess", "model2", "model3", "moto", "msx", "msx1",
        "msx2", "msxturbor", "mugen", "multivision", "n3ds", "n64dd", "naomi",
        "naomi2", "naomigd", "nds", "neogeocd", "neogeocdjp", "ngage",
        "odyssey2", "openbor", "oric", "palm", "pc", "pc88", "pc98", "pcarcade",
        "pcengine", "pcfx", "pico8", "plus4", "pokemini", "ports", "ps3",
        "ps4", "psvita", "pv1000", "quake", "samcoupe",
        "scummvm", "scv", "sega32x", "sega32xjp", "sega32xna", "segacd", "sg-1000",
        "solarus", "spectravideo", "steam", "stv", "supergrafx", "supervision", "supracan",
        "switch", "symbian", "tanodragon", "tg16", "ti99", "tic80", "to8", "trs-80",
        "uzebox", "vectrex", "vic20", "videopac", "virtualboy", "vpinball", "vsmile",
        "wasm4", "wii", "wiiu", "windows", "windows3x", "windows9x",
        "x1", "x68000", "xbox", "xbox360", "zmachine", "zx81", "zxnext",
        "zxspectrum"
    )

    /** Multi-disc games found in a scan (DiscGroups): the discs of each
     *  cart, by its candidate id, the titles of grouped carts, and the discs
     *  that are on another cart. */
    private class DiscSets(
        val discs: Map<String, List<Pair<String, String>>>,
        val titles: Map<String, String>,
        val consumed: Set<String>,
    )

    private fun discSets(context: Context, treeUri: Uri, found: List<Candidate>): DiscSets {
        val discs = HashMap<String, List<Pair<String, String>>>()
        val titles = HashMap<String, String>()
        val consumed = HashSet<String>()
        val resolver = context.contentResolver
        val listings = HashMap<String, List<Pair<String, String>>>()
        fun children(dirId: String): List<Pair<String, String>> = listings.getOrPut(dirId) {
            val out = ArrayList<Pair<String, String>>()
            try {
                resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId),
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                    while (c.moveToNext() && out.size < 4000) {
                        val childId = c.getString(0) ?: continue
                        out.add(childId to (c.getString(1) ?: continue))
                    }
                }
            } catch (error: Exception) {
                android.util.Log.w("SlotKonkr", "Playlist folder unreadable", error)
            }
            out
        }
        // .m3u playlists: their discs, wherever under the playlist's folder.
        for (list in found.filter { it.extension == "m3u" }) {
            val text = try {
                resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(treeUri, list.id))
                    ?.use { input -> String(input.readNBytesCompat(64 * 1024), Charsets.UTF_8) }
            } catch (_: Exception) { null } ?: continue
            val resolved = DiscGroups.parseM3u(text).mapNotNull { line ->
                val path = DiscGroups.segments(line) ?: return@mapNotNull null
                var dirId = list.dir.id
                var hit: Pair<String, String>? = null
                for ((k, part) in path.withIndex()) {
                    hit = children(dirId).firstOrNull { it.second.equals(part, ignoreCase = true) }
                        ?: return@mapNotNull null
                    if (k < path.size - 1) dirId = hit.first
                }
                val (docId, docName) = hit ?: return@mapNotNull null
                val ext = docName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in setOf("chd", "pbp", "iso", "cue")) return@mapNotNull null
                docId to docName
            }
            if (resolved.isEmpty()) {
                // A playlist whose discs aren't there: no empty cart.
                consumed.add(list.id)
                continue
            }
            discs[list.id] = resolved.map { (docId, docName) ->
                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId).toString() to docName
            }
            consumed.addAll(resolved.map { it.first })
        }
        // "(Disc N)" images side by side, without a playlist.
        found.filter {
            it.id !in consumed && it.extension in setOf("chd", "pbp", "iso", "cue") && DiscGroups.discNumber(it.name) != null
        }.groupBy {
            it.dir.id + "\u0000" + DiscGroups.lower(DiscGroups.gameName(it.name)) + "\u0000" + it.extension
        }.values.filter { it.size >= 2 }.forEach { group ->
            val sorted = group.sortedBy { DiscGroups.discNumber(it.name) ?: 0 }
            val lead = sorted.first()
            discs[lead.id] = sorted.map {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, it.id).toString() to it.name
            }
            titles[lead.id] = DiscGroups.gameName(lead.name)
            consumed.addAll(sorted.drop(1).map { it.id })
        }
        return DiscSets(discs, titles, consumed)
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < limit) {
            val n = read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun cartridgeHeader(context: Context, fileUri: Uri, length: Int): ByteArray {
        return try {
            context.contentResolver.openInputStream(fileUri)?.use { stream ->
                val header = ByteArray(length)
                var n = 0
                while (n < header.size) {
                    val bytes = stream.read(header, n, header.size - n)
                    if (bytes <= 0) break
                    n += bytes
                }
                header.copyOf(n)
            } ?: byteArrayOf()
        } catch (_: Exception) {
            byteArrayOf()
        }
    }
}
