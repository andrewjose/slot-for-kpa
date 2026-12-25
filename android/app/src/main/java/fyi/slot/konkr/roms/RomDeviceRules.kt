package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.Reach
import fyi.slot.konkr.saves.cloud.ReachCause
import fyi.slot.konkr.saves.cloud.ReachNetwork
import java.io.File
import java.io.IOException
import java.util.Locale

/*
 * The pure half of ROM Sync's Android glue (turnkey sync F1, F2, T4): which folders may be used, what the planner is
 * given, what Check Now says and what the status icon may read. No Android types.
 */

/** [RomFolderBinding.bind]'s answer without the shelves whose folder can't be read now ([unreadable], shelf names). */
internal class RomSafeBinding(val binding: RomBinding, val unreadable: Set<String>)

internal object RomBindings {
    /**
     * [subDirs] answers null for a tree that can't be read (card out, access lost). Such a tree never looks like one
     * without sub-folders: a shelf with its own unreadable tree is left out, and while an All Systems tree is unreadable
     * a shelf is kept only when each of its server folders is a folder that exists in a tree before the first unreadable
     * one. Nothing is planned for a left-out shelf, so nothing is recorded as removed and nothing is fetched twice.
     */
    fun bind(
        serverDirs: Collection<String>,
        listingComplete: Boolean,
        own: Map<String, String>,
        all: List<String>,
        subDirs: (String) -> List<String>?,
        mainDirs: Map<String, String> = emptyMap(),
        ownNames: Map<String, String> = emptyMap(),
    ): RomSafeBinding {
        val seen = HashMap<String, List<String>?>()
        fun list(t: String): List<String>? {
            if (!seen.containsKey(t)) seen[t] = subDirs(t)
            return seen[t]
        }
        val readable = all.takeWhile { list(it) != null }
        val broken = readable.size < all.size
        val bound = RomFolderBinding.bind(serverDirs, listingComplete, own, readable, { list(it).orEmpty() }, mainDirs, ownNames)
        val unreadable = LinkedHashSet<String>()
        for (shelf in RomSystems.SHELVES) {
            val tree = own[shelf]
            if (tree != null) {
                if (list(tree) == null) unreadable.add(shelf)
            } else if (broken) {
                val of = bound.folders.values.filter { it.shelf == shelf }
                val there = of.isNotEmpty() && of.all { f -> list(f.tree).orEmpty().any { it.equals(f.prefix, ignoreCase = true) } }
                if (!there) unreadable.add(shelf)
            }
        }
        if (unreadable.isEmpty()) return RomSafeBinding(bound, unreadable)
        val mains = LinkedHashMap(bound.mainDirs)
        for (shelf in unreadable) {
            val before = mainDirs[shelf]
            if (before == null) mains.remove(shelf) else mains[shelf] = before
        }
        return RomSafeBinding(
            RomBinding(bound.folders.filterValues { it.shelf !in unreadable }, mains, bound.notes,
                bound.unsynced.filter { it.shelf !in unreadable }),
            unreadable)
    }

    /**
     * The folder Clean Up checks for the system folder [sys]: its own binding, else (the server folder was renamed since
     * these files were synced) a folder of the same shelf, the one with that name on the device first.
     */
    fun cleanUpFolder(sys: String, folders: Map<String, RomBoundFolder>): RomBoundFolder? {
        val d = sys.lowercase(Locale.ROOT)
        folders[d]?.let { return it }
        val shelf = RomSystems.platformOf(d) ?: return null
        val of = folders.values.filter { it.shelf == shelf }.sortedBy { RomSystems.rank(it.dir) }
        return of.firstOrNull { it.prefix.equals(d, ignoreCase = true) } ?: of.firstOrNull()
    }

    /** The planner's `deviceDirs`: folders whose name on the device is not the server's. */
    fun deviceDirs(folders: Collection<RomBoundFolder>, ownNames: Map<String, String> = emptyMap()): Map<String, String> {
        val out = HashMap<String, String>()
        for (f in folders) {
            val name = f.deviceName ?: ownNames[f.shelf] ?: continue
            if (!name.equals(f.dir, ignoreCase = true)) out[f.dir] = name
        }
        return out
    }
}

/** What the planner is given about this device. */
internal class RomGathered(
    val local: List<RomLocalFile>,
    val siblings: List<RomLocalFile>,
    val rootStatus: Map<String, RomRootStatus>,
)

internal object RomGather {
    /**
     * Scans the folders of [wanted] (server folders, lower case) that [inLocal] accepts, and every other folder of their
     * shelves (Off, out of scope and not-synced ones included) as siblings. [scan] answers null for a folder it can't
     * read. A sibling that can't be read makes the wanted folders of its shelf unreadable: without it a game could be
     * fetched or uploaded a second time.
     */
    fun gather(
        binding: RomBinding,
        wanted: Collection<String>,
        inLocal: (String) -> Boolean,
        scan: (RomBoundFolder) -> List<RomLocalFile>?,
    ): RomGathered {
        val local = ArrayList<RomLocalFile>()
        val siblings = ArrayList<RomLocalFile>()
        val roots = HashMap<String, RomRootStatus>()
        val mine = HashSet<String>()
        for (d in wanted) {
            val f = binding.folders[d] ?: continue
            if (!inLocal(d)) continue
            mine.add(d)
            val files = scan(f)
            roots[d] = RomRootStatus(files != null)
            if (files != null) local.addAll(files)
        }
        val shelves = wanted.mapNotNullTo(HashSet()) { RomSystems.platformOf(it) }
        val others = binding.folders.values.filter { it.dir !in mine } + binding.unsynced
        for (f in others) {
            if (f.shelf !in shelves) continue
            val files = scan(f)
            if (files != null) siblings.addAll(files)
            else for (d in mine) if (RomSystems.platformOf(d) == f.shelf) roots[d] = RomRootStatus(false)
        }
        return RomGathered(local, siblings, roots)
    }
}

/** Why the last check did not get a fresh list. */
internal enum class RomFailCause(val text: String) {
    NO_NETWORK("No network connection"),
    TAILSCALE("Tailscale isn't connected"),
    SERVER("The server isn't answering"),
    SIGN_IN("Sign-in failed"),
    ERROR("The server sent an error");

    companion object {
        fun of(failure: DavFailure?, url: String, networks: List<ReachNetwork>): RomFailCause {
            if (failure is DavFailure.Unauthorized) return SIGN_IN
            val c = failure?.let { Reach.cause(it, Reach.hostOf(url), networks) }
            return when (c) {
                ReachCause.NO_NETWORK -> NO_NETWORK
                ReachCause.TAILSCALE_DOWN -> TAILSCALE
                ReachCause.SERVER_SILENT -> SERVER
                null -> ERROR
            }
        }

        fun parse(name: String?): RomFailCause? = values().firstOrNull { it.name == name }
    }
}

/** What an automatic pass or Check Now found (F2). */
internal class RomPassResult(
    val queued: Int,
    /** False when the server could not be reached and nothing was cached. */
    val reachable: Boolean,
    /** False when the plan used a stored listing (the refresh failed). */
    val listingOk: Boolean,
    val askFirstPush: List<RomFirstPush> = emptyList(),
    /** Set when the list is not fresh. */
    val cause: RomFailCause? = null,
    /** Auto-sync server folders with games and no ROM folder to put them in. */
    val noFolder: List<String> = emptyList(),
    /** Server folders (not Off) whose ROM folder can't be read. */
    val unreadable: List<String> = emptyList(),
    /** The space check's sentence, with the first download that does not fit. */
    val blocked: String? = null,
    val neededBytes: Long = 0L,
    val freeBytes: Long = -1L,
    /** True when some ROM folder is chosen. */
    val anyFolder: Boolean = true,
    /** Games left alone because they differ here and on the server. */
    val needsYou: Int = 0,
    /** Every system the server has is Off. */
    val allOff: Boolean = false,
) {
    /** What [RomAutoPolicy] is told: a pass that only had an old listing did not get through. */
    fun policyResult(): RomAutoPolicy.Result = when {
        listingOk -> RomAutoPolicy.Result.OK
        cause == RomFailCause.NO_NETWORK -> RomAutoPolicy.Result.UNREACHABLE_NO_NET
        else -> RomAutoPolicy.Result.UNREACHABLE
    }
}

/** What Check Now shows: the first case that applies. */
internal enum class RomCheckShows {
    UNREACHABLE, NO_FOLDER_PAGE, UNREADABLE_PAGE, NO_SPACE, ASK_FIRST_PUSH, NEEDS_YOU, NO_FOLDER_NOTICE, NOTHING, QUIET;

    companion object {
        fun of(r: RomPassResult): RomCheckShows = when {
            !r.reachable -> UNREACHABLE
            r.noFolder.isNotEmpty() -> NO_FOLDER_PAGE
            r.unreadable.isNotEmpty() -> UNREADABLE_PAGE
            !r.listingOk -> UNREACHABLE
            r.queued == 0 && r.blocked != null -> NO_SPACE
            r.askFirstPush.isNotEmpty() -> ASK_FIRST_PUSH
            r.needsYou > 0 -> NEEDS_YOU
            r.queued == 0 && !r.anyFolder -> NO_FOLDER_NOTICE
            r.queued == 0 -> NOTHING
            else -> QUIET
        }
    }
}

/** What ROM Sync is doing, for a status icon. Read only. */
internal enum class RomWorkState { NONE, WORKING, WAITING, FAILED }

/** [open]: transfers not finished (queued, running or paused). [checkFailed]: the last check got no fresh list. */
internal data class RomWork(val state: RomWorkState, val open: Int = 0, val failed: Int = 0, val checkFailed: Boolean = false) {
    companion object {
        fun of(live: RomLive, checking: Boolean, open: Int, failed: Int, checkFailed: Boolean): RomWork {
            val state = when {
                checking || live.state == RomRunState.RUNNING -> RomWorkState.WORKING
                live.state == RomRunState.ERROR || live.failedSinceOpened -> RomWorkState.FAILED
                open > 0 -> RomWorkState.WAITING
                else -> RomWorkState.NONE
            }
            return RomWork(state, open, failed, checkFailed)
        }
    }
}

/**
 * Hashes of device files the sync index has no base for (above all the ELSEWHERE ones, which never get an entry), by
 * path, size, mtime and place, so a pass does not read them again. A file with no mtime is never cached. With no [file]
 * it stays in memory.
 */
internal class RomHashCache(private val file: File? = null, private val max: Int = 4000) {
    private val map = LinkedHashMap<String, String>(16, 0.75f, true)
    private var dirty = false

    init {
        val f = file
        if (f != null && f.isFile) {
            try {
                val o = RomJson.obj(RomJson.parse(f.readText(Charsets.UTF_8)), "hashes")
                for ((k, v) in o) if (v is String) map[k] = v
            } catch (e: Exception) {
                map.clear() // only a cache
            }
        }
    }

    private fun key(f: RomLocalFile): String? = if (f.mtime <= 0L) null else "${f.size}|${f.mtime}|${f.path}|${f.ref}"

    @Synchronized fun get(f: RomLocalFile): String? = key(f)?.let { map[it] }

    @Synchronized fun put(f: RomLocalFile, hash: String) {
        val k = key(f) ?: return
        map[k] = hash
        while (map.size > max) map.remove(map.keys.first())
        dirty = true
    }

    /** The cached hash, else [compute]'s, remembered. */
    fun of(f: RomLocalFile, compute: () -> String?): String? = get(f) ?: compute()?.also { put(f, it) }

    @Synchronized fun save() {
        val f = file ?: return
        if (!dirty) return
        try {
            f.parentFile?.mkdirs()
            RomAtomicFile.write(f, RomJson.write(LinkedHashMap<String, Any?>(map)) + "\n")
            dirty = false
        } catch (e: IOException) {
            // only a cache
        }
    }
}
