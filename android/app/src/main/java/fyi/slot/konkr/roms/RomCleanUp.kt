package fyi.slot.konkr.roms

import java.time.Instant
import kotlin.math.abs

/** One game (unit) the server no longer has: its local files from the sync index. */
internal data class RomCleanUpItem(
    val unitId: String,
    val system: String,
    val title: String,
    val files: List<RomIndexEntry>,
    val bytes: Long,
    /** The most recent `synced` stamp of its files (ISO text), or null. */
    val lastSynced: String?,
)

/**
 * The device copy of an index entry as it is now (test5): [size] in bytes (-1: no file), [mtime] in ms (0: unknown)
 * and its content hash, computed only when asked ([hash] returns null when the file cannot be read).
 */
internal class RomLocalNow(val size: Long, val mtime: Long, val hash: () -> String?)

/** What the Clean Up ROMs page shows. Only [Ready] ever lists anything to remove. */
internal sealed class RomCleanUpResult {
    /**
     * [items] empty means "Everything ... is still on the server". [cache] is the listing used (the caller saves it when
     * [refreshed]). [kept]: games the server no longer has but whose copy here changed since its sync (test5); they are
     * shown for information only and can never be removed by Clean Up.
     */
    class Ready(val items: List<RomCleanUpItem>, val cache: RomServerIndexCache, val refreshed: Boolean,
                val kept: List<RomCleanUpItem> = emptyList(),
                /** test5 round 2: systems (lower case) whose ROM folder here is missing or unreadable; their games are not listed. */
                val unreadable: List<String> = emptyList(),
                /**
                 * 3a: systems (lower case) where the server lists so few of the synced games that its ROM drive is more
                 * likely unplugged than purged. The page warns before it shows any list.
                 */
                val suspect: List<String> = emptyList()) : RomCleanUpResult()

    /** Nothing to remove, with the reason to show (offline, listing incomplete, ...). Never remove on this. */
    class Unavailable(val reason: String) : RomCleanUpResult()
}

/** What a removal did. */
internal class RomRemoveReport(
    val removedUnits: Int, val removedFiles: Int, val freedBytes: Long, val failedPaths: List<String>,
    /** test5 round 2: titles of games left whole because a file of them changed (or could not be checked) since the list. */
    val kept: List<String> = emptyList(),
    /** How many of [failedPaths] belong to [kept] games (left on purpose, not failed deletes). */
    val keptFiles: Int = 0,
)

/**
 * Library > ROM Sync > Clean Up ROMs, "No longer on the server" (40-app.md 5, 30-operations.md 8.2). Pure logic:
 * the caller supplies the cached listing, the clock, a refresh function and a delete function.
 *
 * Rules: the list is built only from a FRESH complete listing (always fetched when the page opens; a stored
 * copy is never trusted, since a file pushed after it was fetched would look gone); with no server reachable
 * nothing is offered; a file whose index entry was synced after the listing was fetched is never offered;
 * removal deletes the local files and their index entries and records NOTHING in removed-here (the server no
 * longer has them). test5: a game is offered only when every file of it is still the copy that was synced (same
 * content hash as its index base); a game patched or otherwise changed here is listed as kept and is never deleted,
 * and [remove] checks every file of a game again before deleting any of them (all or nothing, test5 round 2).
 * Turnkey F1: a game with a file whose name is in another server folder of the same shelf is not offered at all (the
 * folder was renamed, or the game moved); the file on this device is then likely that folder's copy. The same for a
 * game with a file that an ignore rule skips.
 */
internal object RomCleanUp {
    const val STALE_MS: Long = 24L * 60 * 60 * 1000
    const val EMPTY_TEXT = "Everything on this device that came from the server is still on the server."
    const val OFFLINE_TEXT = "The server can't be reached, so there is nothing to remove right now."
    const val KEPT_TEXT = "Changed on this device since it was synced, so it is kept"
    /** 3a: a system is warned about from this many synced games, and only when more than half are gone. */
    const val SUSPECT_MIN_GAMES = 20

    fun looksUnplugged(synced: Int, gone: Int): Boolean = synced >= SUSPECT_MIN_GAMES && gone * 2 > synced

    fun suspectText(systems: List<String>): String =
        "The server lists almost none of your " + systems.joinToString(", ") { it.uppercase(java.util.Locale.ROOT) } +
            " games. If its ROM drive is unplugged, fix that first."

    /**
     * True when the device copy of [e] is still the synced one: no file at all (nothing to lose), or the same content
     * hash as the index base. The cached [RomIndexEntry.hash] is used when size and mtime are unchanged; otherwise
     * the file is hashed. A size that differs from the entry's, an unreadable file, or no base: changed.
     * A sampled base (`samp1:`, files above 64 MiB) cannot see a same-size patch outside its 16 blocks (an xdelta
     * translation of a big ISO), so it is trusted only when size AND mtime both equal the recorded ones; any other
     * mtime, or an unknown one, counts as changed (test5 round 2).
     */
    fun unchangedSinceSync(e: RomIndexEntry, now: RomLocalNow?): Boolean {
        if (now == null || now.size < 0L) return true
        val base = e.base ?: return false
        if (now.size != e.size) return false
        if (base.startsWith("samp1:", ignoreCase = true) && (now.mtime <= 0L || e.mtime <= 0L || now.mtime != e.mtime)) return false
        val cached = e.hash
        val h = if (cached != null && now.mtime > 0L && now.mtime == e.mtime) cached else (try { now.hash() } catch (x: Exception) { null })
        return h != null && h.equals(base, ignoreCase = true)
    }

    /** True when [fetched] (ISO-8601 UTC text) is more than 24 h before [nowMs] or cannot be read. */
    fun isStale(fetched: String, nowMs: Long): Boolean {
        val t = try { Instant.parse(fetched).toEpochMilli() } catch (e: Exception) { return true }
        return nowMs - t > STALE_MS
    }

    /** True when [fetched] is within [RECENT_MS] of [nowMs]: not worth asking the server again. */
    fun isRecent(fetched: String, nowMs: Long): Boolean {
        val t = try { Instant.parse(fetched).toEpochMilli() } catch (e: Exception) { return false }
        return abs(nowMs - t) <= RECENT_MS // a clock that was set back hides nothing
    }

    private const val RECENT_MS = 5L * 60_000L

    /**
     * Builds the list. [cache] is the last stored listing (kept for the caller's signature; it is not used to
     * decide anything), [refresh] fetches a fresh complete one (null when the server cannot be reached; then
     * nothing is offered), [isIgnored] says whether a path matches the ignore rules (such a file is still on the
     * server, only hidden), [sheets] is optional sheet text for unit grouping. The result's `refreshed` is true
     * whenever a listing came back (the caller stores it).
     */
    fun load(
        index: RomSyncIndex,
        cache: RomServerIndexCache?,
        nowMs: Long,
        refresh: () -> RomServerIndexCache?,
        isIgnored: (String) -> Boolean = { false },
        sheets: Map<String, String> = emptyMap(),
        /** The device copy of an entry now (test5); null function: no check (tests of the listing rules only). */
        localNow: ((RomIndexEntry) -> RomLocalNow?)? = null,
        /**
         * test5 round 2: whether the ROM folder of a system (lower case) is there and readable, the planner's root-status
         * guard. Games of a system whose folder is not are neither offered nor kept (every file there would read as
         * gone). Null: no check (tests of the listing rules only).
         */
        rootReadable: ((String) -> Boolean)? = null,
    ): RomCleanUpResult {
        @Suppress("UNUSED_VARIABLE") val unused = cache
        val use = (try { refresh() } catch (e: Exception) { null }) ?: return RomCleanUpResult.Unavailable(OFFLINE_TEXT)
        val refreshed = true
        if (isStale(use.fetched, nowMs)) return RomCleanUpResult.Unavailable(OFFLINE_TEXT)
        val data = try { use.data() } catch (e: Exception) {
            return RomCleanUpResult.Unavailable("The server's list could not be read, so nothing can be removed.")
        }
        if (!data.complete) {
            return RomCleanUpResult.Unavailable("The server is still building its list. Try again in a few minutes; nothing is removed on a partial list.")
        }
        val candidates = candidates(index)
        if (data.files.isEmpty() && candidates.isNotEmpty()) {
            // A complete but empty listing while this device knows synced files is far more likely a wrong or empty root than a purge.
            return RomCleanUpResult.Unavailable("The server listed no ROMs at all, so nothing will be removed.")
        }
        val onServer = HashSet<String>()
        for (f in data.files) onServer.add(romKey(f.path))
        val missing = candidates.filter { !onServer.contains(romKey(it.path)) }
        fun waits(e: RomIndexEntry) = isIgnored(e.path) ||
            // synced (pushed or fetched) after this listing was made: the listing is older than the file
            RomSyncPlan.isoAfter(e.synced, use.fetched)
        val twins = RomSystems.Twins(data.files, RomSystems.realNested(data.files.map { it.path })) { it.path }
        // whole games only: one file with a twin, or one that an ignore rule skips, keeps every file of its game
        val (moved, grouped) = group(missing, sheets).partition { g -> g.files.any { waits(it) || twins.find(it.path).isNotEmpty() } }
        val movedKeys = moved.flatMapTo(HashSet()) { g -> g.files.map { romKey(it.path) } }
        val gone = missing.filter { romKey(it.path) !in movedKeys }
        val unreadable = if (rootReadable == null) emptyList()
            else grouped.map { systemOf(it) }.distinct().filter { !(try { rootReadable(it) } catch (x: Exception) { false }) }.sorted()
        val all = grouped.filter { systemOf(it) !in unreadable }
        val suspect = suspectSystems(group(candidates, sheets), gone, unreadable)
        if (localNow == null) return RomCleanUpResult.Ready(all, use, refreshed, unreadable = unreadable, suspect = suspect)
        val (offer, kept) = all.partition { g -> g.files.all { unchangedSinceSync(it, try { localNow(it) } catch (x: Exception) { RomLocalNow(0L, 0L) { null } }) } }
        return RomCleanUpResult.Ready(offer, use, refreshed, kept, unreadable, suspect)
    }

    /** 3a: counts games (not files) per system; a game counts as gone when any of its files is. */
    private fun suspectSystems(synced: List<RomCleanUpItem>, gone: List<RomIndexEntry>, unreadable: List<String>): List<String> {
        val goneKeys = gone.mapTo(HashSet()) { romKey(it.path) }
        return synced.groupBy { systemOf(it) }.filter { (system, games) ->
            system !in unreadable && looksUnplugged(games.size, games.count { g -> g.files.any { romKey(it.path) in goneKeys } })
        }.keys.sorted()
    }

    /** The system folder (lower case) of a game: the first segment of its files' server paths. */
    private fun systemOf(g: RomCleanUpItem): String =
        (g.files.firstOrNull()?.path?.substringBefore('/', "") ?: g.system).lowercase(java.util.Locale.ROOT)

    /** Index entries this device synced (a base exists) that still have a local file. */
    private fun candidates(index: RomSyncIndex): List<RomIndexEntry> =
        index.entries.values.filter { it.base != null && it.local != null }

    private fun group(gone: List<RomIndexEntry>, sheets: Map<String, String>): List<RomCleanUpItem> {
        if (gone.isEmpty()) return emptyList()
        val byKey = LinkedHashMap<String, RomIndexEntry>()
        for (e in gone) byKey[romKey(e.path)] = e
        val units = RomUnits.group(gone.map { it.path }, sheets)
        val used = HashSet<String>()
        val out = ArrayList<RomCleanUpItem>()
        for (u in units) {
            val files = ArrayList<RomIndexEntry>()
            for (p in u.files) {
                val e = byKey[romKey(p)] ?: continue
                if (used.add(romKey(p))) files.add(e)
            }
            if (files.isNotEmpty()) out.add(item(u.id, u.system, u.title, files))
        }
        for ((k, e) in byKey) if (!used.contains(k)) {
            out.add(item("file:$k", e.path.substringBefore('/', ""), e.path.substringAfterLast('/'), listOf(e)))
        }
        return out.sortedWith(compareBy({ it.system.lowercase() }, { it.title.lowercase() }))
    }

    private fun item(id: String, system: String, title: String, files: List<RomIndexEntry>) =
        RomCleanUpItem(id, system, title, files, files.sumOf { it.size }, files.mapNotNull { it.synced }.maxOrNull())

    /** The one question before removing (40-app.md 5). */
    fun confirmText(items: List<RomCleanUpItem>): String {
        val n = items.size
        val bytes = items.sumOf { it.bytes }
        return "Remove $n ${if (n == 1) "game" else "games"} (${RomSyncPlan.fmt(bytes)}) from this device? The server no longer has them."
    }

    /**
     * Deletes the local files of [items] through [delete] (true = deleted or already absent) and drops
     * their entries from [index]. A file that fails to delete keeps its index entry. When [store] is
     * given the index is saved. Nothing is added to removed-here: this function has no access to it.
     */
    fun remove(
        items: List<RomCleanUpItem>,
        index: RomSyncIndex,
        store: RomSyncStore?,
        /** test5: the device copy now; a game with any file changed since its sync is not touched at all (listed as failed and kept). */
        localNow: ((RomIndexEntry) -> RomLocalNow?)? = null,
        /** test5 round 2: as in [load]; a game whose system folder is missing or unreadable now is left whole (nothing deleted, no entry dropped). */
        rootReadable: ((String) -> Boolean)? = null,
        delete: (RomIndexEntry) -> Boolean,
    ): RomRemoveReport {
        var units = 0
        var files = 0
        var bytes = 0L
        val failed = ArrayList<String>()
        val gone = ArrayList<String>()
        val kept = ArrayList<String>()
        var keptFiles = 0
        val readable = HashMap<String, Boolean>()
        for (g in items) {
            // Never act on an unreadable root (test5 round 2): there every file reads as "already gone".
            if (rootReadable != null && !readable.getOrPut(systemOf(g)) { try { rootReadable(systemOf(g)) } catch (x: Exception) { false } }) {
                for (e in g.files) failed.add(e.path)
                continue
            }
            // Check EVERY file of the game first (test5 round 2): one changed or uncheckable file keeps the whole game,
            // so a disc is never left half-deleted (Track 1 gone, Track 2 kept).
            val nows = g.files.map { e -> if (localNow == null) null else (try { localNow(e) } catch (x: Exception) { RomLocalNow(0L, 0L) { null } }) }
            if (localNow != null && g.files.indices.any { i -> !unchangedSinceSync(g.files[i], nows[i]) }) {
                kept.add(g.title)
                keptFiles += g.files.size
                for (e in g.files) failed.add(e.path)
                continue
            }
            var allOk = true
            for ((i, e) in g.files.withIndex()) {
                val now = nows[i]
                // No file there now: only the index entry goes (nothing is deleted on a file that could not be checked).
                val ok = if (now != null && now.size < 0L) true else try { delete(e) } catch (x: Exception) { false }
                if (ok) {
                    index.remove(e.path)
                    gone.add(e.path)
                    files++
                    bytes += e.size
                } else {
                    allOk = false
                    failed.add(e.path)
                }
            }
            if (allOk) units++
        }
        // Only the removed entries leave the current index file (test4, 7a): never a save of a stale copy.
        if (store != null && gone.isNotEmpty()) store.editIndex(index.server.ifEmpty { null }) { cur -> var any = false; for (p in gone) if (cur.remove(p) != null) any = true; any }
        return RomRemoveReport(units, files, bytes, failed, kept, keptFiles)
    }
}
