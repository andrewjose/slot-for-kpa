package fyi.slot.konkr.saves

import fyi.slot.konkr.Systems
import java.io.File
import java.io.IOException
import java.util.Locale

/** How an archive file compares with what the game has now. */
internal enum class ImportClass {
    /** Nothing at the destination yet. */
    NEW,

    /** Same content already there. */
    SAME,

    /** The archive's copy is newer than the one there. */
    NEWER,

    /** The archive's copy is older than the one there (or its age is unknown). */
    OLDER,

    /** No library game to put it in (or no usable location): kept in the plan, never written. */
    NO_GAME,
}

internal enum class ConflictPolicy {
    /** Writes NEW only. */
    SKIP,

    /** Writes NEW and NEWER (the default). */
    OVERWRITE_OLDER,

    /** Writes NEW, NEWER and OLDER. */
    OVERWRITE_ALL;

    fun writes(cls: ImportClass): Boolean = when (this) {
        SKIP -> cls == ImportClass.NEW
        OVERWRITE_OLDER -> cls == ImportClass.NEW || cls == ImportClass.NEWER
        OVERWRITE_ALL -> cls == ImportClass.NEW || cls == ImportClass.NEWER || cls == ImportClass.OLDER
    }

    companion object {
        val DEFAULT: ConflictPolicy = OVERWRITE_OLDER
    }
}

/**
 * One archive save and where it would go. [game] and [key] are set unless [cls] is NO_GAME.
 * [candidates] lists the games an ambiguous name could belong to (then [game] is null and
 * [ambiguous] is true): such a file is flagged for the player, never guessed.
 */
internal data class PlanItem(
    val entry: ArchiveEntry,
    val game: LibraryGame?,
    val key: SaveKey?,
    val cls: ImportClass,
    val note: String = "",
    val candidates: List<LibraryGame> = emptyList(),
) {
    val ambiguous: Boolean get() = candidates.size > 1
}

/** The read-only plan the dialog shows. States in the archive are never imported ([statesIgnored]). */
internal class ImportPlan(
    val contents: ArchiveContents,
    val items: List<PlanItem>,
    val statesIgnored: Int,
) {
    val rejected: List<RejectedEntry> get() = contents.rejected

    fun count(cls: ImportClass): Int = items.count { it.cls == cls }

    val ambiguousItems: List<PlanItem> get() = items.filter { it.ambiguous }

    /** The items [policy] writes. */
    fun itemsToWrite(policy: ConflictPolicy): List<PlanItem> =
        items.filter { it.game != null && it.key != null && policy.writes(it.cls) }

    /** "3 new, 1 newer (will overwrite), 0 older (skip), 2 same, 1 no matching game". */
    fun summary(): String =
        "${count(ImportClass.NEW)} new, ${count(ImportClass.NEWER)} newer (will overwrite), " +
            "${count(ImportClass.OLDER)} older (skip), ${count(ImportClass.SAME)} same, " +
            "${count(ImportClass.NO_GAME)} no matching game"
}

/**
 * Builds an [ImportPlan] from an inspected archive. Matching, per entry: (core, stem) in the
 * library; else the stem alone (case-insensitive; the same core wins when several games share
 * it), also through the zip's SaveNames.tsv back to the plain stem of a "Game [xxxxxxxx]"
 * name; else the ROM name (as RetroArch would name the save). A name-only match must be of the
 * same system (see [fits]). Several games left means
 * ambiguous: flagged, not written. The destination is the game's CURRENT location, and the
 * game's own save stem and core are used there.
 */
internal class ImportPlanner(private val index: LibraryIndex, private val locator: SaveLocator) {

    private class Match(val game: LibraryGame?, val candidates: List<LibraryGame>, val exact: Boolean)

    fun plan(contents: ArchiveContents): ImportPlan {
        val rows = SaveNamesTsv.parse(contents.saveNamesTsv)
        val saves = contents.saves
        val matches = saves.map { match(it, rows) }

        // Entries from the game's own core folder claim a destination before the others do.
        val order = saves.indices.sortedBy { if (matches[it].exact) 0 else 1 }
        val claimed = HashMap<String, String>()
        val items = arrayOfNulls<PlanItem>(saves.size)
        for (i in order) {
            val entry = saves[i]
            val m = matches[i]
            val game = m.game
            items[i] = when {
                game == null -> PlanItem(
                    entry, null, null, ImportClass.NO_GAME,
                    if (m.candidates.size > 1) "name fits ${m.candidates.size} games, pick by hand" else "no matching game",
                    m.candidates,
                )
                entry.ext !in SaveKinds.extsFor(game.core) ->
                    PlanItem(entry, null, null, ImportClass.NO_GAME, ".${entry.ext} is not used by ${game.core}")
                else -> {
                    val key = game.key(entry.ext)
                    val claim = game.uri + "|" + key.ext
                    val other = claimed[claim]
                    if (other != null) {
                        PlanItem(entry, null, null, ImportClass.NO_GAME, "same destination as $other")
                    } else {
                        claimed[claim] = entry.path
                        classify(entry, game, key)
                    }
                }
            }
        }
        return ImportPlan(contents, items.map { it!! }, contents.states.size)
    }

    private fun classify(entry: ArchiveEntry, game: LibraryGame, key: SaveKey): PlanItem {
        val found: SaveLocation? = try {
            locator.location(game)
        } catch (e: Exception) {
            null
        }
        val location = found
            ?: return PlanItem(entry, null, null, ImportClass.NO_GAME, "no save location for ${game.title}")
        val dest = existing(location, key)
        val cls = when {
            dest == null -> ImportClass.NEW
            dest.sha256 == entry.sha256 -> ImportClass.SAME
            entry.mtime > 0 && entry.mtime > dest.mtime -> ImportClass.NEWER
            else -> ImportClass.OLDER
        }
        return PlanItem(entry, game, key, cls, "")
    }

    private class Existing(val sha256: String, val mtime: Long)

    /** The file the game has now: the folder's copy, else the private working copy; null when none. */
    private fun existing(location: SaveLocation, key: SaveKey): Existing? {
        val path = location.path(key)
        try {
            val stat = location.store.stat(path)
            if (stat != null && !stat.isDir) {
                val bytes = location.store.read(path)
                return Existing(if (bytes == null) "" else sha256Hex(bytes), stat.mtime)
            }
        } catch (e: IOException) {
            // fall through to the private copy
        }
        val priv = File(location.privateDir, key.fileName)
        if (priv.isFile) {
            val bytes = if (priv.length() <= SaveKinds.MAX_SAVE) priv.readBytes() else null
            return Existing(if (bytes == null) "" else sha256Hex(bytes), priv.lastModified())
        }
        return null
    }

    private fun match(entry: ArchiveEntry, rows: List<SaveNameRow>): Match {
        index.byCoreStem(entry.core, entry.stem)?.takeIf { samePlatform(it, entry) }
            ?.let { return Match(it, listOf(it), true) }
        val plain = SaveNamesTsv.plainStem(rows, entry.stem)
        val stems = listOfNotNull(entry.stem, plain).distinctBy { it.lowercase(Locale.ROOT) }
        var ambiguous: List<LibraryGame> = emptyList()
        for (stem in stems) {
            val hits = index.byStem(stem).filter { fits(it, entry) }
            if (hits.isEmpty()) continue
            val picked = pick(hits, entry.core)
            if (picked != null) return Match(picked, hits, false)
            if (ambiguous.isEmpty()) ambiguous = hits
        }
        for (stem in stems) {
            val hits = index.matchLoose("$stem.srm")?.games.orEmpty().filter { fits(it, entry) }
            if (hits.isEmpty()) continue
            val picked = pick(hits, entry.core)
            if (picked != null) return Match(picked, hits, false)
            if (ambiguous.isEmpty()) ambiguous = hits
        }
        return Match(null, ambiguous, false)
    }

    /**
     * A name-only match may cross cores of one system (a Gambatte save for a Game Boy game that
     * mGBA runs) but never systems: Gambatte's Tetris.srm is not NES Tetris's save. When the
     * manifest names the entry's platform, [game] must be on that system first (review L4: mGBA
     * runs both GB and GBA, so the core alone does not tell). Then [game] fits when it uses the
     * entry's core, when the entry's core is one of the cores of [game]'s platform, or when the
     * manifest names the same platform.
     */
    private fun fits(game: LibraryGame, entry: ArchiveEntry): Boolean {
        if (!samePlatform(game, entry)) return false
        if (game.core.equals(entry.core, ignoreCase = true)) return true
        if (Systems.coreFoldersFor(game.platform).any { it.equals(entry.core, ignoreCase = true) }) return true
        return entry.platform.isNotEmpty() && entry.platform.equals(game.platform, ignoreCase = true)
    }

    /**
     * True when the entry names no platform, or names [game]'s, or a platform with the very same
     * cores (GB and GBC, NES and FDS: one system under two extensions).
     */
    private fun samePlatform(game: LibraryGame, entry: ArchiveEntry): Boolean {
        val named = entry.platform
        if (named.isEmpty() || named.equals(game.platform, ignoreCase = true)) return true
        val cores = Systems.coreFoldersFor(named)
        return cores.isNotEmpty() && cores == Systems.coreFoldersFor(game.platform)
    }

    /** One game out of [hits]: the only one, or the only one on [core]; null when still several. */
    private fun pick(hits: List<LibraryGame>, core: String): LibraryGame? {
        if (hits.size == 1) return hits[0]
        val sameCore = hits.filter { it.core.equals(core, ignoreCase = true) }
        return if (sameCore.size == 1) sameCore[0] else null
    }
}
