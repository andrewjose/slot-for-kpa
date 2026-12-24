package fyi.slot.konkr.saves

/**
 * One ROM of the player's library as the save code sees it. The glue (AndroidSaves) builds
 * these from the ROM cache.
 *
 * @property uri the ROM's document URI (identity; differs between devices).
 * @property filename the ROM's file name with extension ("Game.gba").
 * @property romExt the ROM's extension without a dot, lower case.
 * @property platform the platform name as Systems uses it ("GBA").
 * @property core the save folder name of the core that runs it: the folder under Saves/
 *   ("mGBA", "Geolith", "Beetle NeoPop"), NOT the libretro key.
 * @property saveStem the stem its saves have: the ROM's stem wherever the file is, with a tag
 *   ("Stem [GBA]") when another system has that name in the same folders, or an older version's
 *   "Stem [xxxxxxxx]" until Clean Up Save Names (save_names.rs).
 * @property plainStem the stem the ROM file gives, before that.
 */
internal data class LibraryGame(
    val uri: String,
    val filename: String,
    val romExt: String,
    val platform: String,
    val core: String,
    val saveStem: String,
    val plainStem: String = filename.substringBeforeLast('.', filename).trim().take(200),
) {
    /** The ROM's file name without its extension. */
    val romStem: String get() = filename.substringBeforeLast('.')

    /** A name for dialogs. */
    val title: String get() = romStem

    /** The game's primary save key (extension "srm"). */
    val primaryKey: SaveKey get() = SaveKey.primary(core, saveStem)

    /** The key of this game's save with [ext]. */
    fun key(ext: String): SaveKey = SaveKey(core, saveStem, ext)

    /** The keys of every file this game's core can keep (srm, rtc, extras). */
    fun allKeys(): List<SaveKey> = SaveKinds.extsFor(core).map { key(it) }
}

/** A loose save file found beside a ROM, and the library games its name can belong to. */
internal data class LooseMatch(val stem: String, val ext: String, val games: List<LibraryGame>)

/**
 * Lookup tables over the library. Names compare without case (the save folder may be case-insensitive).
 *
 * [copies] is every ROM. Several can be one game, with one save; [games] has one of them for each save, the first.
 */
internal class LibraryIndex(val copies: List<LibraryGame>) {
    private val byCoreStemMap: Map<Pair<String, String>, LibraryGame> =
        LinkedHashMap<Pair<String, String>, LibraryGame>().also { map ->
            for (game in copies) map.putIfAbsent(saveOf(game), game)
        }
    val games: List<LibraryGame> = byCoreStemMap.values.toList()
    private val bySaveStem: Map<String, List<LibraryGame>> =
        copies.groupBy { it.saveStem.lowercase() }
    private val byRomStem: Map<String, List<LibraryGame>> =
        copies.groupBy { it.romStem.lowercase() }
    private val byUriMap: Map<String, LibraryGame> =
        LinkedHashMap<String, LibraryGame>().also { map ->
            for (game in copies) map.putIfAbsent(game.uri, game)
        }

    private fun saveOf(game: LibraryGame) = game.core.lowercase() to game.saveStem.lowercase()

    /** The entries of [games] that stand for [copies]. */
    private fun games(copies: List<LibraryGame>): List<LibraryGame> = copies.map { byCoreStemMap.getValue(saveOf(it)) }.distinct()

    /** Every game whose save stem is [stem]. */
    fun byStem(stem: String): List<LibraryGame> = games(bySaveStem[stem.lowercase()].orEmpty())

    /** Every ROM whose saves are named [stem] in the folders of [core]'s save family. */
    fun copiesOf(core: String, stem: String): List<LibraryGame> {
        val cores = SaveNameCleanup.familyFolders(core)
        return bySaveStem[stem.lowercase()].orEmpty().filter { it.core in cores }
    }

    /** The game that uses [stem] in [core]'s folder (core name compared without case). */
    fun byCoreStem(core: String, stem: String): LibraryGame? =
        byCoreStemMap[core.lowercase() to stem.lowercase()]

    /** The ROM at [uri], also when another copy stands for its save in [games]. */
    fun byUri(uri: String): LibraryGame? = byUriMap[uri]

    /**
     * Matches a RetroArch-style save sitting beside the ROMs, named after the ROM ("Game.srm").
     * Games whose save stem equals the file's stem win; otherwise games whose ROM stem does.
     * Null when [fileName] is not a save name or no game matches. Several games in the list
     * means the name is ambiguous (the caller shows or skips it, never guesses).
     */
    fun matchLoose(fileName: String): LooseMatch? {
        val name = SaveKinds.parseName(fileName) ?: return null
        val lower = name.stem.lowercase()
        fun uses(game: LibraryGame) = name.ext in SaveKinds.extsFor(game.core) // other emulators' .sav files are none of slot.'s
        val hits = bySaveStem[lower].orEmpty().filter(::uses).ifEmpty { byRomStem[lower].orEmpty().filter(::uses) }
        if (hits.isEmpty()) return null
        return LooseMatch(name.stem, name.ext, games(hits))
    }

    /**
     * [matchLoose] for a file in one ROM folder: only games whose ROM document sits in that
     * folder ([here]) count, so "Zelda.srm" beside the SNES ROMs never goes into the Game Boy
     * Zelda in another folder. Save stems are tried first, then ROM stems, each among [here]'s games.
     * Null when [fileName] is not a save name or no game in the whole library has that name;
     * an EMPTY [LooseMatch.games] means the name fits games only in other folders (the caller
     * counts it and leaves it out).
     */
    fun matchLoose(fileName: String, here: (LibraryGame) -> Boolean): LooseMatch? {
        val name = SaveKinds.parseName(fileName) ?: return null
        val lower = name.stem.lowercase()
        val bySave = bySaveStem[lower].orEmpty()
        val byRom = byRomStem[lower].orEmpty()
        if (bySave.isEmpty() && byRom.isEmpty()) return null
        val hits = bySave.filter(here).ifEmpty { byRom.filter(here) }
        return LooseMatch(name.stem, name.ext, games(hits))
    }
}

/** One remembered row of Saves/SaveNames.tsv: `family<TAB>uri<TAB>stem<TAB>assigned`. */
internal data class SaveNameRow(val family: String, val uri: String, val stem: String, val assigned: String)

/** Read-only Kotlin port of crates/slot-android/src/save_names.rs parse(). Rust owns writes. */
internal object SaveNamesTsv {
    /**
     * Rows of either format: 4 columns (family, uri, stem, assigned) or the first format's
     * 3 columns (uri, stem, assigned; family ""). A line with any other number of fields
     * (a torn write) or an empty uri/stem/assigned is skipped.
     */
    fun parse(text: String): List<SaveNameRow> = text.lineSequence().mapNotNull { raw ->
        val line = raw.removeSuffix("\r")
        val parts = line.split('\t')
        val row = when (parts.size) {
            4 -> SaveNameRow(parts[0], parts[1], parts[2], parts[3])
            3 -> SaveNameRow("", parts[0], parts[1], parts[2])
            else -> null
        }
        if (row != null && row.uri.isNotEmpty() && row.stem.isNotEmpty() && row.assigned.isNotEmpty()) row else null
    }.toList()

    /**
     * The plain stem a suffixed save stem ("Game [1a2b3c4d]") was assigned for, per [rows];
     * null when no row has that assigned stem or the stem was not changed. Compared without
     * case. When several rows share the assigned name the first wins.
     */
    fun plainStem(rows: List<SaveNameRow>, assigned: String): String? {
        val row = rows.firstOrNull { it.assigned.equals(assigned, ignoreCase = true) } ?: return null
        return if (row.stem == row.assigned) null else row.stem
    }
}
