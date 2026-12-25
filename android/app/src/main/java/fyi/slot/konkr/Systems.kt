package fyi.slot.konkr

import java.util.Locale

/**
 * The systems slot. runs, in one place: which cartridge files belong to
 * which shelf, which libretro cores run them (by their libretro key, as
 * the native side names them) and the RetroArch folder each core saves
 * into. Mirrors slot_store::Platform and slot_store::Core.
 */
internal object Systems {
    /** Shelf platform names, as the native side parses them. */
    const val GBA = "GBA"
    const val GB = "GB"
    const val GBC = "GBC"
    const val NES = "NES"
    const val SNES = "SNES"
    const val MD = "MD"
    const val PSX = "PSX"
    const val TGCD = "TGCD"
    /** A launcher shelf: its games are handed to the PPSSPP app (PspHandoff). */
    const val PSP = "PSP"
    /** A launcher shelf: its games are handed to the Joey64 app (Joey64Handoff). */
    const val N64 = "N64"
    /** A launcher shelf: its games are handed to the ARMSX2 app (Armsx2Handoff). */
    const val PS2 = "PS2"
    /** A launcher shelf: its games are handed to the YabaSanshiro 2 app (YabaSanshiroHandoff). */
    const val SATURN = "SATURN"
    /** A launcher shelf: its games are handed to the Flycast app (FlycastHandoff). */
    const val DREAMCAST = "DREAMCAST"
    /** Neo Geo: a built-in libretro core (Geolith) plays its .neo files. Equal
     *  to slot_store::Platform::NeoGeo.dir_name(). */
    const val NEOGEO = "NEOGEO"
    /** Famicom Disk System: the NES cores (FCEUmm, Nestopia) play its disks
     *  with disksys.rom from the BIOS folder. Equal to
     *  slot_store::Platform::Fds.dir_name(). */
    const val FDS = "FDS"
    /** Neo Geo Pocket and Pocket Color: one shelf, played by Beetle NeoPop
     *  or RACE. Equal to slot_store::Platform::Ngp.dir_name(). */
    const val NGP = "NGP"
    /** WonderSwan and WonderSwan Color: one shelf, played by Beetle
     *  WonderSwan. Equal to slot_store::Platform::Ws.dir_name(). */
    const val WS = "WS"

    private val NES_EXT = setOf("nes", "fc", "unf", "unif")
    private val SNES_EXT = setOf("sfc", "smc")
    // .bin is shared with other systems: only a SEGA header makes it a Mega Drive cart.
    private val MD_EXT = setOf("md", "gen", "smd", "bin")
    /** Nintendo 64 dumps in all three byte orders (Joey64 reads each). */
    val N64_EXT = setOf("z64", "n64", "v64")
    /** Neo Geo carts: Geolith's .neo files only (no .zip sets, no FinalBurn Neo). */
    val NEOGEO_EXT = setOf("neo")
    /** Disk System images: .fds (with or without the fwNES header) and .qd (Quick Disk). */
    val FDS_EXT = setOf("fds", "qd")
    /** Neo Geo Pocket carts (.ngc and .ngpc are Pocket Color dumps). */
    val NGP_EXT = setOf("ngp", "ngc", "ngpc")
    /** WonderSwan carts (.wsc is a WonderSwan Color's). */
    val WS_EXT = setOf("ws", "wsc")
    /** PlayStation discs: CHD, PBP, ISO, a cue sheet (its .bin tracks are
     *  found beside it at launch, DiscSource) or a playlist of them. */
    val DISC_EXT = setOf("chd", "pbp", "iso", "cue", "m3u")
    /** PSP games: a CSO anywhere; an ISO, CHD or PBP in a PSP folder
     *  (elsewhere those are PlayStation discs). */
    val PSP_EXT = setOf("iso", "cso", "chd", "pbp")
    private val PSP_FOLDERS = setOf("psp", "playstation portable", "playstationportable",
        "sony psp", "playstation_portable")

    /** A folder whose ISOs, CHDs and PBPs are PSP games. */
    fun isPspFolder(name: String) = lower(name) in PSP_FOLDERS

    /** PS2 discs, in a PS2 folder only (an ISO or CHD elsewhere is a
     *  PlayStation's, a CSO a PSP's). ZSO and GZ are ARMSX2's compressed
     *  ISOs; outside a PS2 folder the scan skips them (PS2_ONLY_EXT). */
    val PS2_EXT = setOf("iso", "chd", "cso", "zso", "gz")
    val PS2_ONLY_EXT = setOf("zso", "gz")
    private val PS2_FOLDERS = setOf("ps2", "playstation 2", "playstation2", "sony ps2",
        "playstation_2", "sony playstation 2")

    /** A folder whose discs are PS2 games. */
    fun isPs2Folder(name: String) = lower(name) in PS2_FOLDERS

    /** Sega Saturn discs, in a Saturn folder only (a CHD, cue sheet or ISO
     *  elsewhere is a PlayStation's). A cue sheet is the game and its .bin
     *  tracks are not (TRACK_SHEET_EXT); a lone .bin counts only here. MDS and
     *  CCD are Saturn-only images: the scan skips them outside a Saturn folder
     *  and platformFor(ext) stays null for them. */
    val SATURN_EXT = setOf("chd", "cue", "iso", "bin", "mds", "ccd")
    val SATURN_ONLY_EXT = setOf("mds", "ccd")
    /** ES-DE's folder names (saturn, saturnjp), segasaturn, and the usual others. */
    private val SATURN_FOLDERS = setOf("saturn", "saturnjp", "segasaturn", "sega saturn",
        "sega-saturn", "sega_saturn", "sega - saturn", "sega_-_saturn")

    /** A folder whose discs are Saturn games. */
    fun isSaturnFolder(name: String) = lower(name) in SATURN_FOLDERS

    /** Dreamcast discs, in a Dreamcast folder only. A GDI is the game and its
     *  .bin/.raw tracks are not; a CDI is one file. GDI and CDI are
     *  Dreamcast-only: the scan skips them outside a Dreamcast folder. */
    val DREAMCAST_EXT = setOf("chd", "gdi", "cdi", "cue", "iso", "bin")
    val DREAMCAST_ONLY_EXT = setOf("gdi", "cdi")
    /** ES-DE's folder names (dreamcast), segadreamcast, dc, and the usual others. */
    private val DREAMCAST_FOLDERS = setOf("dreamcast", "segadreamcast", "dc", "sega dreamcast",
        "sega-dreamcast", "sega_dreamcast", "sega - dreamcast", "sega_-_dreamcast")

    /** A folder whose discs are Dreamcast games. */
    fun isDreamcastFolder(name: String) = lower(name) in DREAMCAST_FOLDERS

    /** A sheet that owns its tracks: in a Saturn or Dreamcast folder holding
     *  one, every .bin is one of its tracks, never a game of its own. */
    val TRACK_SHEET_EXT = setOf("cue", "gdi")

    /** True for a file a Saturn or Dreamcast folder never lists as a game:
     *  a .bin beside a cue sheet or GDI (its track), and an .m3u (a playlist
     *  the hand-off can't resolve; its discs show on their own). */
    fun isNotAGameInDiscFolder(ext: String, folderHasSheet: Boolean): Boolean =
        (lower(ext) == "bin" && folderHasSheet) || lower(ext) == "m3u"

    /** TurboGrafx-CD discs: a CHD or a cue sheet, in a TurboGrafx-CD folder
     *  (neither says which system it is for; elsewhere it is a PlayStation's).
     *  No ISO: Beetle PCE Fast doesn't read one. */
    val TGCD_EXT = setOf("chd", "cue", "m3u")
    /** ES-DE's names for its folder, and the usual others. */
    private val TGCD_FOLDERS = setOf("tg-cd", "tgcd", "pcenginecd", "pcengine-cd", "pce-cd",
        "pcecd", "turbografx-cd", "turbografxcd", "turbografx cd", "pc engine cd")

    /** A folder whose discs are TurboGrafx-CD games. */
    fun isTgcdFolder(name: String) = lower(name) in TGCD_FOLDERS

    /** The shelf for a file found in a folder (`tgcdFolder`: in a
     *  TurboGrafx-CD folder, at any depth). */
    fun platformFor(ext: String, tgcdFolder: Boolean, pspFolder: Boolean = false,
                    ps2Folder: Boolean = false, saturnFolder: Boolean = false,
                    dreamcastFolder: Boolean = false): String? = when {
        dreamcastFolder && lower(ext) in DREAMCAST_EXT -> DREAMCAST
        saturnFolder && lower(ext) in SATURN_EXT -> SATURN
        ps2Folder && lower(ext) in PS2_EXT -> PS2
        pspFolder && lower(ext) in PSP_EXT -> PSP
        tgcdFolder && lower(ext) in TGCD_EXT -> TGCD
        else -> platformFor(ext)
    }

    /** Every cartridge (and disc) extension, without the .zip container. */
    val ROM_EXTENSIONS: Set<String> = setOf("gba", "gb", "gbc") + NES_EXT + SNES_EXT + MD_EXT + DISC_EXT + "cso" +
        N64_EXT + PS2_ONLY_EXT + NEOGEO_EXT + FDS_EXT + NGP_EXT + WS_EXT + SATURN_ONLY_EXT + DREAMCAST_ONLY_EXT

    /** The cartridge home consoles: shells, labels and headers. */
    val HOME_PLATFORMS = setOf(NES, SNES, MD, NGP, WS)

    private fun lower(ext: String) = ext.lowercase(Locale.ROOT)

    /** The shelf for a cartridge extension. A .gb may still be a GBC cart. */
    fun platformFor(ext: String): String? = when (lower(ext)) {
        "gba" -> GBA
        "gb" -> GB
        "gbc" -> GBC
        in NES_EXT -> NES
        in SNES_EXT -> SNES
        in MD_EXT -> MD
        in DISC_EXT -> PSX
        // Only the PSP compresses its UMDs this way.
        "cso" -> PSP
        in N64_EXT -> N64
        in NEOGEO_EXT -> NEOGEO
        in FDS_EXT -> FDS
        in NGP_EXT -> NGP
        in WS_EXT -> WS
        else -> null
    }

    /** The shelf code of the name a Save Backups request carries (platform.rs `name()`), or null. */
    fun shelfCode(name: String): String? = when (name) {
        "Game Boy Advance" -> GBA
        "Game Boy" -> GB
        "Game Boy Color" -> GBC
        "Super Nintendo" -> SNES
        "Mega Drive" -> MD
        "PlayStation" -> PSX
        "TurboGrafx-CD" -> TGCD
        "Nintendo 64" -> N64
        "PlayStation 2" -> PS2
        "Neo Geo" -> NEOGEO
        "Famicom Disk System" -> FDS
        "Neo Geo Pocket" -> NGP
        "WonderSwan" -> WS
        "Sega Saturn" -> SATURN
        "Sega Dreamcast" -> DREAMCAST
        NES, PSP -> name
        else -> null
    }

    /** The cartridge extension a ZIP on [platform]'s shelf holds, for an index that did not note it. */
    fun zippedExtension(platform: String): String = when (platform) {
        GBA -> "gba"
        GBC -> "gbc"
        NES -> "nes"
        SNES -> "sfc"
        MD -> "md"
        N64 -> "z64"
        NEOGEO -> "neo"
        FDS -> "fds"
        NGP -> "ngp"
        WS -> "ws"
        else -> "gb"
    }

    /** The system a game's saves are filed under (save_names.rs): by the cart's own extension, else its shelf. */
    fun saveSystem(ext: String, platform: String): String = platformFor(ext) ?: platform

    /** Cartridge systems whose extension alone names the shelf, outside the
     *  Game Boy family and the home consoles' header reads. */
    private val OWN_SHELF = setOf(N64, NEOGEO, FDS)
    /** The same three shelves, for callers outside this object. */
    val CART_ONLY_SHELVES: Set<String> get() = OWN_SHELF

    /** The shelf of a cartridge that is not a home console's or a GBA's and
     *  has no colour Game Boy header: an N64, Neo Geo or Disk System file
     *  by its extension, else the Game Boy's. 3.0.7/3.0.8 filed .z64 / .n64
     *  / .v64 here as "GB": the N64 shelf stayed empty and an N64 folder of
     *  its own dropped all of them. */
    fun cartShelf(ext: String): String = ownShelf(ext) ?: GB

    /** N64, NEOGEO or FDS for those systems' extensions, else null. A saved
     *  index's entry for such a file takes this over its stored platform. */
    fun ownShelf(ext: String): String? = platformFor(ext)?.takeIf { it in OWN_SHELF }

    /** A home console game: a cart of HOME_PLATFORMS, or a disc. */
    fun isHome(ext: String) = platformFor(ext) in HOME_PLATFORMS || isDisc(ext)

    /** A disc image: read where it is, never copied into the cache. */
    fun isDisc(ext: String) = lower(ext) in DISC_EXT || lower(ext) == "cso" || lower(ext) in PS2_ONLY_EXT ||
        lower(ext) in SATURN_ONLY_EXT || lower(ext) in DREAMCAST_ONLY_EXT

    /** libretro key -> RetroArch core name, also its saves/states folder. */
    private val FOLDERS = linkedMapOf(
        "mgba" to "mGBA",
        "gpsp" to "gpSP",
        "gambatte" to "Gambatte",
        "fceumm" to "FCEUmm",
        "nestopia" to "Nestopia",
        "snes9x" to "Snes9x",
        "bsnes" to "bsnes",
        "genesis_plus_gx" to "Genesis Plus GX",
        "picodrive" to "PicoDrive",
        "pcsx_rearmed" to "PCSX-ReARMed",
        "mednafen_pce_fast" to "Beetle PCE Fast",
        "geolith" to "Geolith",
        "mednafen_ngp" to "Beetle NeoPop",
        "race" to "RACE",
        "mednafen_wswan" to "Beetle WonderSwan",
    )

    val CORE_FOLDERS: Set<String> = FOLDERS.values.toSet()

    /** The libretro key of a RetroArch core folder: Slot's private file prefix. */
    fun keyForFolder(folder: String): String =
        FOLDERS.entries.firstOrNull { it.value == folder }?.key ?: folder.lowercase(Locale.ROOT)

    /** The two cores of each shelf: the default first. */
    private fun coresFor(platform: String?): List<String> = when (platform) {
        GBA -> listOf("mgba", "gpsp")
        GB, GBC -> listOf("mgba", "gambatte")
        NES -> listOf("fceumm", "nestopia")
        SNES -> listOf("snes9x", "bsnes")
        MD -> listOf("genesis_plus_gx", "picodrive")
        PSX -> listOf("pcsx_rearmed")
        TGCD -> listOf("mednafen_pce_fast")
        NEOGEO -> listOf("geolith")
        // The same two cores as the NES, FCEUmm first.
        FDS -> listOf("fceumm", "nestopia")
        // Beetle NeoPop first, RACE the alternate; the WonderSwan has one core.
        NGP -> listOf("mednafen_ngp", "race")
        WS -> listOf("mednafen_wswan")
        else -> emptyList()
    }

    /** The RetroArch core folders of a shelf's cores. */
    fun coreFoldersFor(platform: String): Set<String> =
        coresFor(platform).map { FOLDERS.getValue(it) }.toSet()

    /** The folder of the core that runs this cart: the one the native side
     *  picked when it runs this extension's system, else the system default. */
    fun coreFolder(key: String, ext: String): String {
        // A CHD may be a TurboGrafx-CD's: the native side's pick says.
        val cores = coresFor(platformFor(ext)) +
            (if (lower(ext) in TGCD_EXT) coresFor(TGCD) else emptyList())
        require(cores.isNotEmpty()) { "Unsupported ROM type" }
        val chosen = key.lowercase(Locale.ROOT).takeIf { it in cores } ?: cores.first()
        return FOLDERS.getValue(chosen)
    }

    /** A save flush names its core by key; unknown keys keep the old mGBA fallback. */
    fun folderForKey(key: String): String = FOLDERS[key.lowercase(Locale.ROOT)] ?: "mGBA"

    /** How many leading bytes the scanner needs to identify a cartridge. */
    fun headerBytes(ext: String): Int = when (platformFor(ext)) {
        // Both LoROM and HiROM headers, behind a possible 512-byte copier header.
        SNES -> 0x10200
        MD -> 0x200
        // N64: the default (0x150) already covers the header's first 0x40 bytes.
        else -> RomSource.MIN_ROM_BYTES
    }

    /** A .bin only counts as a Mega Drive cart with "SEGA" in its header. */
    fun acceptsHeader(ext: String, header: ByteArray): Boolean {
        if (lower(ext) != "bin") return true
        if (header.size < 0x110) return false
        val text = String(header, 0x100, 0x10, Charsets.ISO_8859_1)
        return text.contains("SEGA")
    }

    /** The NAME field of a .neo header (Geolith's container: "NEO" 0x01, NAME
     *  is 33 bytes at 44), or "" when it is not one, the field is empty or
     *  not printable ASCII. Mirrors neogeo_titles::header_name in Rust, which
     *  turns it (or a set table's title) into the shelf name. */
    fun neoName(header: ByteArray): String {
        if (header.size < 77 || header[0] != 'N'.code.toByte() || header[1] != 'E'.code.toByte() ||
            header[2] != 'O'.code.toByte() || header[3] != 1.toByte()) return ""
        var end = 44
        while (end < 77 && header[end] != 0.toByte()) end++
        val text = String(header, 44, end - 44, Charsets.ISO_8859_1)
        return if (text.all { it.code in 0x20..0x7e }) text.trim() else ""
    }

    /** What the shelf draws from a home console header: the internal
     *  title, the region (J, U, E or empty when unknown) and whether the
     *  cart keeps a battery-backed save. A Mega Drive cart also gives its
     *  copyright field ("(C)T-50 1991.JUN" for Electronic Arts), which
     *  picks the publisher's shell. */
    data class HomeHeader(
        val title: String, val region: String, val battery: Boolean, val maker: String = ""
    )

    /** A Game Boy / Game Boy Color cart keeps its save on a battery when
     *  its cartridge type (header 0x147) says RAM+BATTERY (MBC1/2/3/5/7,
     *  MMM01, HuC1/HuC3, TAMA5, Pocket Camera). */
    fun gbBattery(header: ByteArray): Boolean {
        if (header.size <= 0x147) return false
        return (header[0x147].toInt() and 0xff) in setOf(
            0x03, 0x06, 0x09, 0x0d, 0x0f, 0x10, 0x13, 0x1b, 0x1e, 0x22, 0xfc, 0xfd, 0xfe, 0xff)
    }

    /** A Game Boy Advance cart has a battery when it saves to SRAM, or keeps
     *  a real-time clock (Pokémon Ruby, Sapphire, Emerald...): the save
     *  library and clock driver leave their names in the ROM. Flash and
     *  EEPROM carts need none. Reads the whole cart once, from a stream. */
    fun gbaBattery(input: java.io.InputStream): Boolean {
        val marks = listOf("SRAM_V", "SRAM_F_V", "SIIRTC_V").map { it.toByteArray(Charsets.US_ASCII) }
        val keep = marks.maxOf { it.size } - 1
        val buffer = ByteArray(256 * 1024 + keep)
        var carried = 0
        var total = 0L
        while (true) {
            if (Thread.currentThread().isInterrupted) return false
            val n = input.read(buffer, carried, buffer.size - carried)
            if (n <= 0) break
            total += n
            if (total > 64L * 1024 * 1024) return false
            val end = carried + n
            for (mark in marks) {
                var i = 0
                val last = end - mark.size
                while (i <= last) {
                    if (buffer[i] == mark[0]) {
                        var k = 1
                        while (k < mark.size && buffer[i + k] == mark[k]) k++
                        if (k == mark.size) return true
                    }
                    i++
                }
            }
            carried = minOf(keep, end)
            System.arraycopy(buffer, end - carried, buffer, 0, carried)
        }
        return false
    }

    fun homeHeader(ext: String, header: ByteArray, filename: String): HomeHeader {
        val fromName = regionFromName(filename)
        return when (platformFor(ext)) {
            NES -> nesHeader(header, fromName)
            SNES -> snesHeader(header, fromName)
            MD -> mdHeader(ext, header, fromName)
            N64 -> n64Header(header, fromName)
            else -> HomeHeader("", fromName, false)
        }
    }

    /** A WonderSwan cart keeps its save on a battery when its footer (the
     *  ROM's last 10 bytes) names SRAM (types 1 to 5); EEPROM needs none.
     *  Reads the cart once, from a stream, keeping only its tail. */
    fun wsBattery(input: java.io.InputStream): Boolean {
        val buffer = ByteArray(64 * 1024)
        val tail = ByteArray(10)
        var have = 0
        var total = 0L
        while (true) {
            if (Thread.currentThread().isInterrupted) return false
            val n = input.read(buffer)
            if (n <= 0) break
            total += n
            if (total > 64L * 1024 * 1024) return false
            if (n >= 10) {
                System.arraycopy(buffer, n - 10, tail, 0, 10)
                have = 10
            } else {
                val keep = minOf(have, 10 - n)
                System.arraycopy(tail, have - keep, tail, 0, keep)
                System.arraycopy(buffer, 0, tail, keep, n)
                have = keep + n
            }
        }
        if (have < 10) return false
        return (tail[5].toInt() and 0xff) in 0x01..0x05
    }

    /** No-Intro / GoodTools tags: (Japan), (USA), (Europe), (J), (U), (E)... */
    internal fun regionFromName(filename: String): String {
        val tags = Regex("""\(([^)]*)\)""").findAll(filename)
            .flatMap { it.groupValues[1].split(',').asSequence() }
            .map { it.trim().lowercase(Locale.ROOT) }
            .toList()
        for (tag in tags) {
            when (tag) {
                "japan", "j", "jp", "jpn" -> return "J"
                "usa", "u", "us", "world", "w", "canada" -> return "U"
                "europe", "e", "eu", "pal", "france", "germany", "spain", "italy",
                "uk", "australia", "sweden", "netherlands", "f", "g" -> return "E"
            }
        }
        return ""
    }

    /** The N64 header in big-endian (.z64) order: 80 37 12 40. A .v64 is
     *  byte-swapped in pairs (37 80 40 12), an .n64 word-swapped (40 12 37 80);
     *  the format comes from the first four bytes, not the extension. Returns
     *  the first 0x40 bytes put in .z64 order, or null when it is none of
     *  the three or the header is short. */
    internal fun n64Normalized(header: ByteArray): ByteArray? {
        if (header.size < 0x40) return null
        fun at(i: Int) = header[i].toInt() and 0xff
        val out = ByteArray(0x40)
        when {
            at(0) == 0x80 && at(1) == 0x37 && at(2) == 0x12 && at(3) == 0x40 ->
                for (i in 0 until 0x40) out[i] = header[i]
            at(0) == 0x37 && at(1) == 0x80 && at(2) == 0x40 && at(3) == 0x12 ->
                for (i in 0 until 0x40) out[i] = header[i xor 1]
            at(0) == 0x40 && at(1) == 0x12 && at(2) == 0x37 && at(3) == 0x80 ->
                for (i in 0 until 0x40) out[i] = header[(i and 3.inv()) + 3 - (i and 3)]
            else -> return null
        }
        return out
    }

    /** The N64 country byte (0x3E in .z64 order) as a shelf region: J for
     *  Japan, U for North America (E, N), E for the PAL countries; "" when
     *  unknown (a "7" Beta, "A" Asia/NTSC and others have no mould). */
    internal fun n64Region(country: Int): String = when (country.toChar()) {
        'J' -> "J"
        'E', 'N' -> "U"
        'P', 'D', 'F', 'I', 'S', 'U', 'W', 'X', 'Y', 'H' -> "E"
        else -> ""
    }

    /** The internal title (20 bytes at 0x20, Shift-JIS/ASCII, space padded)
     *  and region of an N64 cart; the name's region tag still wins. */
    internal fun n64Header(header: ByteArray, nameRegion: String): HomeHeader {
        val z = n64Normalized(header) ?: return HomeHeader("", nameRegion, false)
        val title = String(z, 0x20, 20, Charsets.ISO_8859_1)
            .map { if (it.code in 0x20..0x7e) it else ' ' }.joinToString("").trim()
        return HomeHeader(title, nameRegion.ifEmpty { n64Region(z[0x3E].toInt() and 0xff) }, false)
    }

    /** Index entries carry this marker: their region was read from the disc
     *  or cart itself, so an empty one is final, but only for a reader of
     *  this version or newer. 3: the CHD reader of 3.1 (a Saturn or PS1 CHD
     *  scanned by the earlier reader kept an empty region for good). */
    const val HOME_REGION_VERSION = 3

    /** Whether an index entry's "home_region_v" (0 when absent) was written by
     *  a reader as good as this one, so its empty region need not be read again. */
    internal fun regionMarkCurrent(version: Int): Boolean = version >= HOME_REGION_VERSION

    /** The disc extensions DiscId / disc_serial.rs actually read. */
    private val HEADER_REGION_DISC_EXT = setOf("chd", "iso", "bin", "cue", "pbp")

    /** Whether the scan should read a region from the disc or N64 cart itself:
     *  only for those systems, only when the name and the header already read
     *  gave none, and for a cached entry only once (no marker yet). */
    internal fun needsHeaderRegion(platform: String, ext: String, region: String,
                                   marked: Boolean, zipped: Boolean = false): Boolean {
        if (region.isNotEmpty() || marked) return false
        return when (platform) {
            PSX, PS2, PSP, SATURN -> lower(ext) in HEADER_REGION_DISC_EXT && !zipped
            N64 -> lower(ext) in N64_EXT && !zipped
            else -> false
        }
    }

    private fun nesHeader(header: ByteArray, region: String): HomeHeader {
        val ines = header.size >= 16 && header[0] == 'N'.code.toByte() &&
            header[1] == 'E'.code.toByte() && header[2] == 'S'.code.toByte() &&
            header[3].toInt() == 0x1a
        // Byte 6 bit 1: battery-backed PRG RAM.
        val battery = ines && (header[6].toInt() and 0x02) != 0
        return HomeHeader("", region, battery)
    }

    private fun snesHeader(header: ByteArray, nameRegion: String): HomeHeader {
        // LoROM then HiROM, each also behind a 512-byte copier header: a
        // valid checksum wins, then a plausible homebrew header.
        val bases = listOf(0x7fc0, 0xffc0, 0x81c0, 0x101c0)
        val base = bases.firstOrNull { checksummed(header, it) }
            ?: bases.firstOrNull { plausible(header, it) }
            ?: return HomeHeader("", nameRegion, false)
        val title = String(header, base, 21, Charsets.ISO_8859_1).trim { it <= ' ' }
        val type = header[base + 0x16].toInt() and 0xff
        // ROM+RAM+battery: low nibble 2, 5 or 6 (also with coprocessors), 9/A (RTC).
        val battery = (type and 0x0f) in setOf(0x02, 0x05, 0x06, 0x09, 0x0a) &&
            (header[base + 0x18].toInt() and 0xff) in 1..0x0c
        val region = when (header[base + 0x19].toInt() and 0xff) {
            0x00 -> "J"
            0x01, 0x0d -> "U"
            in 0x02..0x0c, in 0x10..0x14 -> "E"
            else -> ""
        }
        return HomeHeader(title, nameRegion.ifEmpty { region }, battery)
    }

    private fun checksummed(header: ByteArray, base: Int): Boolean {
        if (base + 0x20 > header.size) return false
        val checksum = (header[base + 0x1e].toInt() and 0xff) or
            ((header[base + 0x1f].toInt() and 0xff) shl 8)
        val complement = (header[base + 0x1c].toInt() and 0xff) or
            ((header[base + 0x1d].toInt() and 0xff) shl 8)
        return checksum xor complement == 0xffff && plausible(header, base)
    }

    // Homebrew often skips the checksum: a printable title and a sane map mode.
    private fun plausible(header: ByteArray, base: Int): Boolean {
        if (base + 0x20 > header.size) return false
        val title = (0 until 21).all { (header[base + it].toInt() and 0xff) in 0x20..0x7e }
        val map = header[base + 0x15].toInt() and 0xff
        return title && (map and 0xe0) == 0x20
    }

    private fun mdHeader(ext: String, header: ByteArray, nameRegion: String): HomeHeader {
        // .smd dumps are interleaved behind a 512-byte header: the region
        // and save fields are not readable as is, so only the name decides.
        if (lower(ext) == "smd" || header.size < 0x200) return HomeHeader("", nameRegion, false)
        val title = String(header, 0x150, 0x30, Charsets.ISO_8859_1).trim { it <= ' ' }
            .ifEmpty { String(header, 0x120, 0x30, Charsets.ISO_8859_1).trim { it <= ' ' } }
        // "RA" then a type byte with bit 6 set: battery-backed SRAM.
        val battery = header[0x1b0] == 'R'.code.toByte() && header[0x1b1] == 'A'.code.toByte() &&
            (header[0x1b2].toInt() and 0x40) != 0
        val codes = String(header, 0x1f0, 3, Charsets.ISO_8859_1).trim().uppercase(Locale.ROOT)
        val region = when {
            'U' in codes -> "U"
            'E' in codes -> "E"
            'J' in codes -> "J"
            // Newer carts write one hex digit: bit 4 USA, bit 8 Europe, bit 1 Japan.
            codes.length == 1 && hexRegion(codes[0], 4) -> "U"
            codes.length == 1 && hexRegion(codes[0], 8) -> "E"
            codes.length == 1 && hexRegion(codes[0], 1) -> "J"
            else -> ""
        }
        val maker = String(header, 0x110, 0x10, Charsets.ISO_8859_1).trim { it <= ' ' }
        return HomeHeader(title, nameRegion.ifEmpty { region }, battery, maker)
    }

    private fun hexRegion(c: Char, bit: Int): Boolean {
        if (c !in '0'..'9' && c !in 'A'..'F') return false
        return (c.digitToInt(16) and bit) != 0
    }
}
