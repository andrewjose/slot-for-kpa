package fyi.slot.konkr.roms

import java.util.Locale

/** Per-system mode on a device (30-operations.md 9, 40-app.md 3). */
internal enum class RomMode { AUTO, ON_DEMAND, OFF }

/** The per-file classes of 30-operations.md 2.2. [DEFERRED]: the server listing was not trustworthy enough to decide. */
internal enum class RomClass {
    IGNORED, REMOVED_HERE, MISSING, SAME, SAME_UNVERIFIED, UPDATED_ON_SERVER, CHANGED_HERE, CONFLICT,
    GONE_FROM_SERVER, LOCAL_ONLY, NEW_HERE, DEFERRED,
    /** The same file is in another folder of the same shelf, on the side that would have received it. */
    ELSEWHERE
}

internal enum class RomOp(val wire: String) {
    GET("get"), UPDATE("update"), PUSH("push"), CONFLICT("conflict"), SKIP("skip"), NEEDS_YOU("needs_you")
}

/** [SYNC]: Sync this system (everything). [AUTO]: an automatic pass (downloads only in auto-sync mode, pushes in auto and on-demand). */
internal enum class RomRun { SYNC, AUTO }

/** One file of `/roms/index.json` (10-server.md 7.2). [ignored] is the rule text the server reported, or null. */
internal data class RomServerFile(
    val path: String,
    val size: Long,
    val hash: String?,
    val etag: String?,
    val mtime: Long,
    val unit: String?,
    val ignored: String?,
)

/** The listing: [complete] is false while the server still hashes (hashes may be null). */
internal class RomIndexData(
    val complete: Boolean,
    val serverRules: String,
    val files: List<RomServerFile>,
    unitsIn: List<RomUnit>,
) {
    /** The server's units, or ours when the listing had none (`units=0`). */
    val units: List<RomUnit> = if (unitsIn.isNotEmpty() || files.isEmpty()) unitsIn
    else RomUnits.group(files.map { it.path }, emptyMap())

    companion object {
        fun fromJson(v: Any?): RomIndexData {
            val o = RomJson.obj(v, "index")
            val files = ArrayList<RomServerFile>()
            for (fv in RomJson.list(o["files"], "files")) {
                val f = RomJson.obj(fv, "file")
                files.add(RomServerFile(
                    RomJson.str(f["path"], "path"), RomJson.long(f["size"], "size"), RomJson.strOrNull(f["hash"]),
                    RomJson.strOrNull(f["etag"]), (f["mtime_ns"] as? Number)?.toLong()?.div(1_000_000L) ?: 0L,
                    RomJson.strOrNull(f["unit"]), RomJson.strOrNull(f["ignored"])))
            }
            val units = ArrayList<RomUnit>()
            val uv = o["units"]
            if (uv is List<*>) for (x in uv) {
                val u = RomJson.obj(x, "unit")
                units.add(RomUnit(
                    RomJson.str(u["id"], "id"), RomJson.str(u["system"], "system"), RomJson.str(u["title"], "title"),
                    RomJson.str(u["kind"], "kind"), RomJson.str(u["primary"], "primary"),
                    RomJson.list(u["files"], "files").map { RomJson.str(it, "file") },
                    (u["missing"] as? List<*>)?.map { it.toString() } ?: emptyList()))
            }
            val rules = (o["server_rules"] as? Map<*, *>)?.get("text") as? String ?: ""
            return RomIndexData(o["complete"] == true, rules, files, units)
        }
    }
}

/** A device file: [path] is its server path (`<system folder>/<rest>`), [ref] the caller's handle (file path or SAF uri). */
internal data class RomLocalFile(val path: String, val size: Long, val mtime: Long, val ref: String = path, val readOnly: Boolean = false)

/** The guard input for the removed-here detection (30-operations.md 8.1). */
internal data class RomRootStatus(val readable: Boolean = true)

internal class RomPlanInput(
    val run: RomRun,
    /** System folders in scope (any case). */
    val systems: List<String>,
    /** Null when the listing failed. */
    val index: RomIndexData?,
    /** False when the listing is stale or came from a failed refresh. */
    val listingOk: Boolean = true,
    val local: List<RomLocalFile>,
    /** Text of local sheet files (.m3u .cue .gdi), by path, for grouping local files into units. */
    val localSheets: Map<String, String> = emptyMap(),
    val state: RomSyncIndex = RomSyncIndex(),
    val removedHere: RomRemovedHere = RomRemovedHere(),
    val localOnly: RomLocalOnly = RomLocalOnly(),
    /** Systems whose first-push question has been answered with anything but Not now. */
    val pushAnswered: Set<String> = emptySet(),
    val ignore: IgnoreSet = IgnoreRules.layered("", ""),
    /** By lower-case system; missing means on demand. */
    val modes: Map<String, RomMode> = emptyMap(),
    val rootStatus: Map<String, RomRootStatus> = emptyMap(),
    /** The device's own grouping of its files into units, when the caller has one; else computed from [local] and [localSheets]. */
    val localUnits: List<RomUnit>? = null,
    val device: String = "device",
    /** Free bytes on the device, negative when unknown (no space check). */
    val freeBytes: Long = -1L,
    /** The local hash of a file, called lazily; null when it cannot be read. */
    val localHash: (RomLocalFile) -> String? = { null },
    /**
     * When the listing in [index] was fetched (ISO-8601 UTC), or null when unknown. A file this device synced after
     * that moment can be missing from the listing only because the listing is older, so it is never GONE_FROM_SERVER.
     */
    val listingFetched: String? = null,
    /**
     * Files of the shelf's other device folders that [local] does not hold (folders out of scope, Off ones and
     * [RomBinding.unsynced] included), so the same file under another folder name is neither fetched nor uploaded again.
     */
    val siblings: List<RomLocalFile> = emptyList(),
    /** By lower-case server folder: the folder's name on the device, where it differs; used in messages only. */
    val deviceDirs: Map<String, String> = emptyMap(),
    /**
     * True only when the person sees this plan and confirms it before it runs (Get and Sync in the Server Library).
     * Otherwise a file that differs here is NEEDS_YOU: nothing of its game is renamed, replaced, fetched or uploaded.
     */
    val confirmConflicts: Boolean = false,
)

internal data class RomAction(
    val op: RomOp,
    val path: String,
    val unit: String?,
    val size: Long,
    val reason: String,
    /** CONFLICT: local renames, old server-form path to new. */
    val moves: List<Pair<String, String>> = emptyList(),
)

internal data class RomFirstPush(val system: String, val files: List<String>, val bytes: Long)

/**
 * 3d (D4): "Not now" on the first-push question holds for 24 hours or until the set of new files changes. [files] is
 * [fileSet] of the files asked about. Sync This System is an explicit action and does not look at this.
 */
internal data class RomPushSnooze(val until: Long, val files: String) {
    companion object {
        const val MS: Long = 24L * 60 * 60 * 1000

        /** SHA-256 over the sorted paths. */
        fun fileSet(files: List<String>): String {
            val d = java.security.MessageDigest.getInstance("SHA-256").digest(files.sorted().joinToString("\n").toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(64)
            for (b in d) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xff))
            return sb.toString()
        }

        /** An end more than [MS] ahead means the clock was set back, so the snooze no longer counts. */
        fun holds(s: RomPushSnooze?, files: List<String>, nowMs: Long): Boolean =
            s != null && nowMs < s.until && s.until - nowMs <= MS && s.files == fileSet(files)
    }
}

internal data class RomFileClass(val path: String, val cls: RomClass, val reason: String?)

internal enum class RomUnitRoll { MISSING, INCOMPLETE, SAME, REMOVED_HERE, OTHER }

internal data class RomNewBase(val path: String, val hash: String, val etag: String? = null)

/** A server ETag for an entry that has none yet ([RomIndexEntry.etag]). */
internal data class RomNewEtag(val path: String, val etag: String)

/** A game ROM Sync left alone because the person has to decide; shown on the ROM Sync page. */
internal data class RomNeedsYou(val path: String, val reason: String)

internal data class RomHashNote(val path: String, val size: Long, val mtime: Long, val hash: String)

/**
 * Applies a freshly computed local hash to an index entry. A sampled (`samp1:`) hash reads only a few blocks, so it
 * cannot tell that a big file was patched in place: when the file's size or mtime moved but the sampled hash still
 * equals the sampled base, the entry keeps its OLD size and mtime. Clean Up trusts a `samp1:` base only while size and
 * mtime still match the entry, so recording the patched mtime here would make a patched game look unchanged again
 * (test5 round 2). The cost is one cheap sampled re-hash per pass for such a file.
 *
 * 3b: an entry recorded with no mtime (0) has no earlier date to protect, so it adopts the first one observed for a
 * file of the same size; without that the game could never be trusted again until downloaded anew.
 */
internal fun romApplyHashNote(cur: RomIndexEntry, n: RomHashNote, localRef: String?): RomIndexEntry {
    val sampled = cur.base?.startsWith("samp1:", ignoreCase = true) == true && n.hash.startsWith("samp1:", ignoreCase = true)
    val moved = n.size != cur.size || n.mtime != cur.mtime
    val firstDate = cur.mtime <= 0L && n.size == cur.size
    if (sampled && moved && !firstDate && n.hash.equals(cur.base, ignoreCase = true)) return cur.copy(local = localRef ?: cur.local)
    return cur.copy(hash = n.hash, size = n.size, mtime = n.mtime, local = localRef ?: cur.local)
}

internal class RomPlan(
    val actions: List<RomAction>,
    val classes: List<RomFileClass>,
    val unitRoll: Map<String, RomUnitRoll>,
    /** Files this device synced before that the server no longer has (Clean Up, 8.2). */
    val goneFromServer: List<String>,
    /** Removals found by this run, for `removed-here.json` (how = detected). */
    val newlyRemoved: List<RomRemovedEntry>,
    /** Bases to record for files found identical. */
    val newBases: List<RomNewBase>,
    /** Local hashes computed during the plan, to cache in the index. */
    val hashNotes: List<RomHashNote>,
    /** Systems waiting for the first-push answer. */
    val askFirstPush: List<RomFirstPush>,
    /** Removed-here paths an explicit get will clear. */
    val clearsRemoved: List<String>,
    /** Free-text lines: refusals, guards, space. */
    val notes: List<String>,
    /** Set when the space check stopped the plan; downloads from that file on are in [deferredDownloads]. */
    val blocked: String?,
    val deferredDownloads: List<RomAction>,
    val freeBytes: Long,
    val neededBytes: Long,
    val newEtags: List<RomNewEtag> = emptyList(),
    /** CONFLICT copies (new names) that stay on this device only, by the first-upload answer ([RomSyncPlan.keepMoved]). */
    val keepLocal: List<String> = emptyList(),
) {
    /** The games that wait for the person. */
    val needsYou: List<RomNeedsYou> get() = actions.filter { it.op == RomOp.NEEDS_YOU }.map { RomNeedsYou(it.path, it.reason) }

    fun count(op: RomOp): Int = actions.count { it.op == op }
    fun bytes(op: RomOp): Long = actions.filter { it.op == op }.sumOf { it.size }
    fun classOf(path: String): RomClass? = classes.firstOrNull { romKey(it.path) == romKey(path) }?.cls

    /** The plain text form of 30-operations.md 2.4. */
    fun toText(): String {
        val sb = StringBuilder()
        for (a in actions) {
            val verb = when (a.op) {
                RomOp.GET -> "GET"; RomOp.UPDATE -> "UPDATE"; RomOp.PUSH -> "PUSH"
                RomOp.CONFLICT -> "CONFLICT"; RomOp.SKIP -> "SKIP"; RomOp.NEEDS_YOU -> "NEEDS_YOU"
            }
            sb.append(verb.padEnd(9)).append(a.path)
            if (a.size > 0) sb.append("  ").append(RomSyncPlan.fmt(a.size))
            if (a.reason.isNotEmpty()) sb.append("  (").append(a.reason).append(')')
            sb.append('\n')
        }
        sb.append("--\n")
        sb.append("${count(RomOp.GET) + count(RomOp.UPDATE)} to download (${RomSyncPlan.fmt(bytes(RomOp.GET) + bytes(RomOp.UPDATE))}), ")
        sb.append("${count(RomOp.PUSH)} to upload (${RomSyncPlan.fmt(bytes(RomOp.PUSH))}), ${count(RomOp.CONFLICT)} conflict(s).")
        if (freeBytes >= 0) sb.append(" Free on device: ${RomSyncPlan.fmt(freeBytes)} after: ${RomSyncPlan.fmt(freeBytes - neededBytes)}.")
        if (blocked != null) sb.append('\n').append(blocked)
        return sb.toString()
    }
}

/**
 * The folders of the server listing that count as systems: those holding at least one listed file the server does not
 * ignore. A top-level file (`.dropin-manifest.json`) or an ignored folder (`_apks`, `bios`) is not a shelf.
 */
internal fun serverShelfDirs(files: List<RomServerFile>): Set<String> =
    files.filter { it.ignored == null && it.path.contains('/') }
        .map { it.path.substringBefore('/').lowercase(Locale.ROOT) }.toSet()

/** The Platform::dir_name list: the folders a device has a shelf for (30-operations.md 1). */
/**
 * The ONE folder that holds system [dir] on this device (test5: the sync passes and the Server Library both use this
 * rule through RomLocal, so they never disagree about which files are here): the system's own folder ([own]) when
 * chosen; else the first All Systems folder ([all], in Library order) with a sub-folder of that name in any case
 * ([subDirs] lists a tree's sub-folder names); else the lower-case name under the first All Systems folder. Null when
 * no folder is chosen. Returns (tree, prefix), prefix "" for an own folder. A same-named sub-folder in a later All
 * Systems folder is not synced (it would otherwise be scanned by one side and downloaded into by the other).
 */
internal fun romFolderFor(dir: String, own: String?, all: List<String>, subDirs: (String) -> List<String>): Pair<String, String>? {
    if (own != null) return own to ""
    for (t in all) {
        val hit = subDirs(t).firstOrNull { it.equals(dir, ignoreCase = true) }
        if (hit != null) return t to hit
    }
    return all.firstOrNull()?.let { it to dir.lowercase(Locale.ROOT) }
}

internal val ROM_SLOT_SYSTEMS: Set<String> = setOf(
    "gba", "gb", "gbc", "nes", "snes", "md", "psx", "tgcd", "psp", "n64", "ps2", "neogeo", "fds", "saturn", "dreamcast", "ngp", "ws")

/**
 * The pure planner (30-operations.md section 2): no I/O, no clock. It takes the server index, the
 * local tree, the sync index, removed-here, local-only, the ignore set and the modes, and returns
 * a [RomPlan]. Transfers execute the plan.
 */
internal object RomSyncPlan {
    const val SPACE_MARGIN: Long = 256L * 1024 * 1024
    private val SHEET_KINDS = setOf("m3u", "cue", "gdi", "ccd", "mds")
    const val CHANGED_REASON = "changed on this device since the last sync"
    const val DIFFERENT_REASON = "different here and on the server"
    /** A big file with a new date on the PC, and nothing else to tell a new copy from a patched one. */
    const val REDATED_REASON = "has a new date on the PC and may have changed; Get downloads it again"
    /** The same, and the file here has another date than at the last sync too. */
    const val REDATED_BOTH_REASON = "has a new date here and on the PC, so the two may differ; Get keeps both"

    /**
     * True when a server path may be used as a local path: relative, `/`-separated, no empty, `.` or `..` segment, no
     * backslash or control character. The planner drops any other path (a broken or hostile listing must not write
     * outside the ROM folder).
     */
    fun safePath(path: String): Boolean {
        if (path.isEmpty() || path.startsWith("/") || path.endsWith("/")) return false
        if (path.any { it == '\\' || it.code < 0x20 || it.code == 0x7f }) return false
        if (path.length >= 2 && path[1] == ':') return false
        for (seg in path.split('/')) if (seg.isEmpty() || seg == "." || seg == "..") return false
        return true
    }

    /** True when ISO-8601 text [a] is strictly later than [b]; false when either cannot be read. */
    fun isoAfter(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return try { java.time.Instant.parse(a).isAfter(java.time.Instant.parse(b)) } catch (e: Exception) { false }
    }

    fun fmt(bytes: Long): String {
        val gib = 1024.0 * 1024 * 1024
        val mib = 1024.0 * 1024
        return when {
            bytes >= gib -> String.format(Locale.ROOT, "%.1f GiB", bytes / gib)
            bytes >= mib -> String.format(Locale.ROOT, "%.1f MiB", bytes / mib)
            bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    private fun sysOf(path: String): String = path.substringBefore('/', "")
    private fun dirOf(path: String): String = if (path.contains('/')) path.substringBeforeLast('/') else ""
    private fun extOf(path: String): String {
        val b = path.substringAfterLast('/')
        return if (b.indexOf('.', 1) >= 0) b.substring(b.lastIndexOf('.') + 1).lowercase(Locale.ROOT) else ""
    }

    /** `Game (Disc 1).chd` -> `Game (Disc 1) (from odin3).chd`; ` 2`, ` 3`... while [taken] (lower-case paths). */
    fun conflictName(path: String, device: String, taken: Set<String>): String {
        val dev = sanitizeDevice(device)
        val dir = dirOf(path)
        val base = path.substringAfterLast('/')
        val hasExt = base.indexOf('.', 1) >= 0
        val stem = if (hasExt) base.substring(0, base.lastIndexOf('.')) else base
        val ext = if (hasExt) base.substring(base.lastIndexOf('.')) else ""
        var n = 1
        while (true) {
            val tag = if (n == 1) "(from $dev)" else "(from $dev $n)"
            val candidate = (if (dir.isEmpty()) "" else "$dir/") + "$stem $tag$ext"
            if (romKey(candidate) !in taken) return candidate
            n++
        }
    }

    /** The folder a conflicting sheet unit moves into, `<folder>/<title> (from <device>)`, with ` 2` suffixes. */
    fun conflictFolder(dir: String, title: String, device: String, taken: Set<String>): String {
        val dev = sanitizeDevice(device)
        var n = 1
        while (true) {
            val tag = if (n == 1) "(from $dev)" else "(from $dev $n)"
            val candidate = (if (dir.isEmpty()) "" else "$dir/") + "$title $tag"
            val prefix = romKey(candidate) + "/"
            if (taken.none { it.startsWith(prefix) }) return candidate
            n++
        }
    }

    /** `[A-Za-z0-9 ._-]`, at most 24 characters. */
    fun sanitizeDevice(name: String): String {
        val s = name.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == ' ' || it == '.' || it == '_' || it == '-' }.trim()
        // Trimmed again after the cut: the server refuses a name that ends in a space.
        return (if (s.isEmpty()) "device" else s).take(24).trim()
    }

    /** The unit roll-up of 30-operations.md 2.3 over [units] given each file's class. */
    fun rollUp(units: List<RomUnit>, classOf: (String) -> RomClass?): Map<String, RomUnitRoll> {
        val out = LinkedHashMap<String, RomUnitRoll>()
        for (u in units) {
            val cs = u.files.map { classOf(it) }
            val missing = cs.count { it == RomClass.MISSING }
            out[u.id] = when {
                cs.isNotEmpty() && missing == cs.size -> RomUnitRoll.MISSING
                missing > 0 -> RomUnitRoll.INCOMPLETE
                cs.isNotEmpty() && cs.all { it == RomClass.SAME || it == RomClass.SAME_UNVERIFIED || it == RomClass.ELSEWHERE } ->
                    RomUnitRoll.SAME
                cs.isNotEmpty() && cs.all { it == RomClass.REMOVED_HERE } -> RomUnitRoll.REMOVED_HERE
                else -> RomUnitRoll.OTHER
            }
        }
        return out
    }

    /** `sync` and automatic passes. */
    fun plan(inp: RomPlanInput): RomPlan = Planner(inp, null).run()

    /**
     * `get` of whole units by id (an explicit request): works in every mode, fetches MISSING, INCOMPLETE and
     * UPDATED_ON_SERVER files (also one that only has a new date there), resolves conflicts, never pushes, and clears
     * removed-here for what it fetches.
     */
    fun planGet(inp: RomPlanInput, unitIds: Set<String>): RomPlan = Planner(inp, unitIds).run()

    /**
     * Records in [index] what [plan] learned about files that are the same on both sides: bases and server ETags.
     * [localOf] finds the device file of a path. [stamp]: the sync time of a new base, or null to keep the entry's own.
     * Returns true when something changed.
     */
    fun applyMatches(index: RomSyncIndex, plan: RomPlan, localOf: (String) -> RomLocalFile?, stamp: String? = null): Boolean {
        var any = false
        for (b in plan.newBases) {
            val l = localOf(b.path) ?: continue
            val cur = index.get(b.path)
            index.put(RomIndexEntry(b.path, l.ref, l.size, l.mtime, b.hash, b.hash, cur?.origin ?: "matched", stamp ?: cur?.synced, b.etag))
            any = true
        }
        for (n in plan.newEtags) {
            val cur = index.get(n.path) ?: continue
            if (cur.base == null || cur.etag != null) continue // synced again meanwhile
            index.put(cur.copy(etag = n.etag))
            any = true
        }
        return any
    }

    /** The conflict copies of [moves] (renames that succeeded) that [plan] keeps on this device only. */
    fun keepMoved(localOnly: RomLocalOnly, plan: RomPlan, moves: List<Pair<String, String>>): Boolean {
        val keep = plan.keepLocal.mapTo(HashSet()) { romKey(it) }
        val mine = moves.filter { romKey(it.second) in keep }
        for ((_, to) in mine) localOnly.add(to)
        return mine.isNotEmpty()
    }

    /**
     * After a conflict rename moved [moves] aside: drops the index entries of the old paths (test5). The file there is
     * gone until the server copy lands (the download records a fresh entry), so the next pass sees it as missing,
     * never as removed on this device. Returns true when an entry went. The Server Library calls it for the moves that
     * succeeded.
     */
    fun forgetMoved(index: RomSyncIndex, moves: List<Pair<String, String>>): Boolean {
        var any = false
        for ((from, _) in moves) if (index.remove(from) != null) any = true
        return any
    }

    /** What to store after the first-push answer: [uploadNow] pushes, [keep] adds the files to local-only. */
    enum class FirstPushAnswer { UPLOAD, NOT_NOW, KEEP_LOCAL }

    /** Applies the answer; returns the systems now answered (add to prefs) and mutates [localOnly]. True when pushes are allowed now. */
    fun applyFirstPush(ask: RomFirstPush, answer: FirstPushAnswer, localOnly: RomLocalOnly, answered: MutableSet<String>): Boolean {
        return when (answer) {
            FirstPushAnswer.UPLOAD -> { answered.add(ask.system.lowercase(Locale.ROOT)); true }
            FirstPushAnswer.NOT_NOW -> false
            FirstPushAnswer.KEEP_LOCAL -> {
                for (f in ask.files) localOnly.add(f)
                answered.add(ask.system.lowercase(Locale.ROOT))
                false
            }
        }
    }

    private class Planner(val inp: RomPlanInput, val getUnits: Set<String>?) {
        val explicit = getUnits != null
        val sess = inp.ignore.session()
        val actions = ArrayList<RomAction>()
        val classes = ArrayList<RomFileClass>()
        val gone = ArrayList<String>()
        val newlyRemoved = ArrayList<RomRemovedEntry>()
        val newBases = ArrayList<RomNewBase>()
        val newEtags = ArrayList<RomNewEtag>()
        val keepLocal = ArrayList<String>()
        val hashNotes = ArrayList<RomHashNote>()
        val asks = ArrayList<RomFirstPush>()
        val clears = ArrayList<String>()
        val notes = ArrayList<String>()
        val classByKey = HashMap<String, RomClass>()
        /** Files whose hashes are equal and whose server ETag is another one ([sampled]). */
        val redated = HashSet<String>()
        val skips = ArrayList<RomAction>()
        val renames = ArrayList<RomAction>()
        val downloads = ArrayList<RomAction>()
        val pushes = ArrayList<RomAction>()
        val listingOk = inp.listingOk && (inp.index?.complete ?: false)
        private val scope: Set<String> = inp.systems.map { it.lowercase(Locale.ROOT) }.toSet()
        private val listed: List<RomServerFile> = inp.index?.files?.filter { safePath(it.path) } ?: emptyList()
        private val serverByKey: Map<String, RomServerFile> = listed.associateBy { romKey(it.path) }
        /** The same folders the binding sees: one that holds only ignored files does not count as still there. */
        private val serverDirs: Set<String> = serverShelfDirs(listed)
        private val realNested: Set<String> = RomSystems.realNested(listed.map { it.path })
        private val device: List<RomLocalFile> = (inp.local + inp.siblings).filter { !isWorkFile(it.path) }
        private val deviceKeys: Set<String> = device.mapTo(HashSet()) { romKey(it.path) }
        private val serverTwins = RomSystems.Twins(listed, realNested) { it.path }
        private val localTwins = RomSystems.Twins(device, realNested) { it.path }
        private val serverUnits: Map<String, RomUnit> = HashMap<String, RomUnit>().also { m ->
            for (u in inp.index?.units ?: emptyList()) for (f in u.files) m[romKey(f)] = u
        }
        private val localUnitsBySys = HashMap<String, Map<String, RomUnit>>()
        private val hashes = HashMap<String, String?>()

        private fun isWorkFile(path: String): Boolean {
            val name = path.substringAfterLast('/')
            return name.startsWith(".") && (name.endsWith(".slot-part") || name.endsWith(".slot-old"))
        }

        fun record(path: String, cls: RomClass, reason: String? = null) {
            classes.add(RomFileClass(path, cls, reason))
            classByKey[romKey(path)] = cls
        }

        fun lhash(l: RomLocalFile): String? {
            val e = inp.state.get(l.path)
            if (e != null && e.hash != null && e.size == l.size && e.mtime == l.mtime) return e.hash
            val k = romKey(l.path)
            if (hashes.containsKey(k)) return hashes[k]
            val h = inp.localHash(l)
            if (h != null) hashNotes.add(RomHashNote(l.path, l.size, l.mtime, h))
            hashes[k] = h
            return h
        }

        /**
         * The layered ignore set (built-in, server rules from the listing, device rules) decides, so a device `!` rule
         * re-includes what the server ignores (D8). The listing's own `ignored` field is only a fallback for a listing
         * that carried no rule text, and never overrides a device re-include.
         */
        fun ignoreReason(path: String, s: RomServerFile?): String? {
            val r = sess.check(path, false)
            if (r.ignored) return "ignored by " + (r.rule?.label() ?: (if (r.reserved) "reserved path" else r.via ?: "rule"))
            val reincluded = r.rule?.negate == true
            if (s?.ignored != null && !reincluded && inp.index?.serverRules.isNullOrBlank()) {
                val t = s.ignored
                return "ignored by " + (if (t.startsWith("server:")) t else "server:$t")
            }
            return null
        }

        fun run(): RomPlan {
            val index = inp.index
            if (index == null) {
                notes.add("The server listing is unavailable; nothing planned.")
                return finish(emptyList())
            }
            val wanted: Set<String>? = getUnits?.let { ids ->
                index.units.filter { it.id in ids }.flatMap { it.files }.map { romKey(it) }.toSet()
            }
            val seenSystems = LinkedHashSet<String>()
            for (s in inp.systems) seenSystems.add(s.lowercase(Locale.ROOT))
            for (sys in seenSystems) planSystem(sys, index, wanted)
            return finish(index.units)
        }

        fun planSystem(sys: String, index: RomIndexData, wanted: Set<String>?) {
            val mode = inp.modes[sys] ?: RomMode.ON_DEMAND
            if (!explicit) {
                if (mode == RomMode.OFF) {
                    if (inp.run == RomRun.SYNC) notes.add("ROM Sync is off for ${sys.uppercase(Locale.ROOT)} on this device")
                    return
                }
            } else if (RomSystems.platformOf(sys) == null) {
                notes.add("slot has no shelf for the folder $sys")
                return
            }
            val allowDown = explicit || inp.run == RomRun.SYNC || mode == RomMode.AUTO
            // T5: a game that is already here is kept up to date in on-demand mode too.
            val allowUpdate = allowDown || mode == RomMode.ON_DEMAND
            val allowPush = !explicit && mode != RomMode.OFF
            val former = RomSystems.formerDirs(sys, serverDirs)
            val S = LinkedHashMap<String, RomServerFile>()
            for (f in index.files) {
                if (sysOf(f.path).lowercase(Locale.ROOT) != sys || (wanted != null && romKey(f.path) !in wanted)) continue
                if (!safePath(f.path)) { notes.add("Skipped a server path that is not a plain relative path"); continue }
                S[romKey(f.path)] = f
            }
            val L = LinkedHashMap<String, RomLocalFile>()
            for (f in inp.local) {
                if (isWorkFile(f.path)) continue
                if (sysOf(f.path).lowercase(Locale.ROOT) != sys) continue
                if (wanted != null && romKey(f.path) !in wanted) continue
                L[romKey(f.path)] = f
            }

            // Removed-here detection guard (8.1): never read an unavailable folder as "deleted everything".
            if (inp.rootStatus[sys]?.readable == false) {
                notes.add("ROM folder for ${sys.uppercase(Locale.ROOT)} looks unavailable; nothing recorded")
                return
            }
            // Fewer than half of the files known here are present: do not RECORD removals (a half-mounted card must
            // not turn into "removed on this device"), but the system still syncs (same rule as tools/slot-roms).
            var recordRemovals = true
            if (!explicit) {
                val known = inp.state.ofSystem(sys)
                val candidates = known.count { it.base != null && romKey(it.path) in S && romKey(it.path) !in L && !inp.removedHere.has(it.path) }
                if (candidates > 0) {
                    val present = known.count { romKey(it.path) in L }
                    if (present * 2 < known.size) {
                        notes.add("Most ${sys.uppercase(Locale.ROOT)} files known here are missing; not recording removals")
                        recordRemovals = false
                    }
                }
            }

            val conflicts = ArrayList<Pair<RomServerFile, RomLocalFile>>()
            val pushCandidates = ArrayList<RomLocalFile>()
            val updates = ArrayList<RomAction>()
            /** UPDATED_ON_SERVER by the date alone: fetched only by a Get of the game. */
            val unsure = ArrayList<Pair<RomServerFile, RomLocalFile>>()
            val keys = LinkedHashSet<String>()
            keys.addAll(S.keys); keys.addAll(L.keys)
            for (key in keys.sortedWith(RomNames.CP_ORDER)) {
                val s = S[key]
                val l = L[key]
                val shown = s?.path ?: l!!.path
                val why = ignoreReason(shown, s)
                if (why != null) {
                    record(shown, RomClass.IGNORED, why)
                    skips.add(RomAction(RomOp.SKIP, shown, s?.unit, s?.size ?: l!!.size, why))
                    continue
                }
                val b = inp.state.get(shown)?.base
                if (s != null && l == null) {
                    val other = localCopy(s, L)
                    if (other != null) { elsewhere(shown, s.unit, s.size, other, onServer = false); continue }
                    val here = inp.removedHere.has(shown)
                    val before = if (here) emptyList() else inp.removedHere.formerPaths(shown, former)
                    val removed = here || before.isNotEmpty()
                    if (removed && !explicit) {
                        // carried over from a folder that only looks gone: wait for a listing that can say so
                        if (!here && !listingOk) { deferred(shown, s.unit, s.size); continue }
                        record(shown, RomClass.REMOVED_HERE)
                        skips.add(RomAction(RomOp.SKIP, shown, s.unit, s.size, "removed on this device"))
                    } else if (!removed && !explicit && b != null && recordRemovals) {
                        if (!listingOk) { deferred(shown, s.unit, s.size); continue }
                        val e = inp.state.get(shown)!!
                        newlyRemoved.add(RomRemovedEntry(shown, e.size, e.hash ?: b, "", "detected"))
                        record(shown, RomClass.REMOVED_HERE)
                        skips.add(RomAction(RomOp.SKIP, shown, s.unit, s.size, "removed on this device"))
                    } else {
                        record(shown, RomClass.MISSING)
                        if (here) clears.add(shown)
                        clears.addAll(before)
                        val first = if (allowDown && !explicit) fetchedElsewhere(s) else null
                        if (first != null) skips.add(RomAction(RomOp.SKIP, shown, s.unit, s.size, "the same file is in $first on the server"))
                        else if (allowDown) downloads.add(RomAction(RomOp.GET, s.path, s.unit, s.size,
                            if (removed) "fetched, which you removed on this device before" else ""))
                    }
                } else if (s != null && l != null) {
                    var cls: RomClass
                    if (s.size == l.size) {
                        val lh = lhash(l)
                        cls = when {
                            s.hash == null || lh == null -> RomClass.SAME_UNVERIFIED
                            lh == s.hash -> sampled(s, l, lh)
                            else -> differ(s, l, b)
                        }
                        if (cls == RomClass.SAME && lh != null) {
                            // no base yet, or the player put this device's changed copy on the server: it is the base now
                            if (b == null || (listingOk && !b.equals(lh, ignoreCase = true))) newBases.add(RomNewBase(shown, lh, s.etag))
                            else if (isSampled(lh)) noteEtag(s, l)
                        }
                    } else {
                        cls = differ(s, l, b)
                    }
                    if (!listingOk && (cls == RomClass.UPDATED_ON_SERVER || cls == RomClass.CHANGED_HERE || cls == RomClass.CONFLICT)) {
                        deferred(shown, s.unit, s.size); continue
                    }
                    record(shown, cls)
                    when (cls) {
                        RomClass.UPDATED_ON_SERVER ->
                            if (!explicit && romKey(shown) in redated) unsure.add(s to l)
                            else if (allowUpdate) updates.add(RomAction(RomOp.UPDATE, s.path, s.unit, s.size, "server copy changed"))
                        RomClass.CHANGED_HERE, RomClass.CONFLICT -> conflicts.add(s to l)
                        else -> {}
                    }
                } else {
                    // server file absent
                    val lf = l!!
                    // Synced here under this name, or under the name this folder had before (a renamed server folder):
                    // a file the server deleted is not uploaded again because its folder has another name now.
                    val formerPaths = RomSystems.formerPaths(shown, former, realNested).filter {
                        // under a folder the server still has, only a path that no other file uses
                        sysOf(it).lowercase(Locale.ROOT) in former || (romKey(it) !in serverByKey && romKey(it) !in deviceKeys)
                    }
                    val known = (listOf(shown) + formerPaths).mapNotNull { inp.state.get(it) }.filter { it.base != null }
                    if (known.any { isoAfter(it.synced, inp.listingFetched) }) {
                        // synced after this listing was fetched (e.g. just pushed): the listing is older, not the server
                        deferred(shown, null, lf.size, "synced after the server list was fetched"); continue
                    }
                    val other = serverCopy(sys, lf, S)
                    if (other != null) { elsewhere(shown, null, lf.size, other, onServer = true); continue }
                    val cls = when {
                        known.isNotEmpty() -> RomClass.GONE_FROM_SERVER
                        inp.localOnly.has(shown) || formerPaths.any { inp.localOnly.has(it) } -> RomClass.LOCAL_ONLY
                        else -> RomClass.NEW_HERE
                    }
                    if (!listingOk && (cls == RomClass.GONE_FROM_SERVER || cls == RomClass.NEW_HERE)) {
                        deferred(shown, null, lf.size); continue
                    }
                    record(shown, cls)
                    if (cls == RomClass.GONE_FROM_SERVER) gone.add(shown)
                    if (cls == RomClass.NEW_HERE && allowPush) {
                        val first = uploadedElsewhere(sys, lf)
                        if (first != null) skips.add(RomAction(RomOp.SKIP, shown, null, lf.size, "the same file is uploaded from $first"))
                        else pushCandidates.add(lf)
                    }
                }
            }
            if (allowDown) downloads.addAll(updates) else downloads.addAll(wholeUpdates(updates, keys))
            // Only a plan the person confirms may rename; every other one leaves the whole game alone.
            val copies = ArrayList<RomLocalFile>()
            val held = if (inp.confirmConflicts && allowDown) {
                val before = downloads.size
                val stuck = resolveConflicts(sys, conflicts, S, L, allowPush, copies)
                // a game that is kept twice gets all its files from the server anyway
                val coming = downloads.drop(before).mapTo(HashSet()) { romKey(it.path) }
                stuck + (leaveToPerson(sys, unsure.filter { romKey(it.first.path) !in coming && romKey(it.first.path) !in stuck }) - coming)
            } else leaveToPerson(sys, conflicts + unsure)
            if (held.isNotEmpty()) downloads.removeAll { romKey(it.path) in held }
            planPushes(sys, pushCandidates.filter { romKey(it.path) !in held }, copies, allowPush)
        }

        /** NEEDS_YOU once per game of [conflicts]. Returns every path of those games, here and on the server. */
        private fun leaveToPerson(sys: String, conflicts: List<Pair<RomServerFile, RomLocalFile>>): Set<String> {
            val held = HashSet<String>()
            for ((s, l) in conflicts) {
                if (romKey(l.path) in held) continue
                val here = localUnit(sys, l.path)
                val there = serverUnits[romKey(s.path)]
                held.add(romKey(l.path))
                for (u in listOfNotNull(here, there)) u.files.mapTo(held) { romKey(it) }
                val sheet = here?.takeIf { it.kind != "single" && it.kind != "discs" }
                val cls = classByKey[romKey(s.path)]
                skips.add(RomAction(RomOp.NEEDS_YOU, sheet?.primary ?: s.path, s.unit, 0, when {
                    cls == RomClass.CHANGED_HERE -> CHANGED_REASON
                    romKey(s.path) !in redated -> DIFFERENT_REASON
                    cls == RomClass.CONFLICT -> REDATED_BOTH_REASON
                    else -> REDATED_REASON
                }))
            }
            return held
        }

        private fun isSampled(hash: String?): Boolean = hash != null && hash.startsWith("samp1:", ignoreCase = true)

        /**
         * The class of a file whose hash [lh] equals the server's. A sampled hash reads a few blocks of a big file, so a
         * same-size patch on the server can leave it equal; the server's ETag (which carries the file's time) tells that
         * something was done to the file. That can be a mere copy to another drive as well, so nothing is fetched for it
         * unasked ([redated]): a moved library would come down again as a whole.
         * An entry with no ETag yet, or one synced after this listing was fetched, says nothing.
         */
        private fun sampled(s: RomServerFile, l: RomLocalFile, lh: String): RomClass {
            val e = inp.state.get(l.path) ?: return RomClass.SAME
            if (!isSampled(lh) || !lh.equals(e.base, ignoreCase = true)) return RomClass.SAME
            if (e.etag == null || s.etag == null || e.etag == s.etag || isoAfter(e.synced, inp.listingFetched)) return RomClass.SAME
            redated.add(romKey(s.path))
            val untouched = e.size == l.size && e.mtime > 0L && e.mtime == l.mtime
            return if (untouched) RomClass.UPDATED_ON_SERVER else RomClass.CONFLICT
        }

        /** An entry from before ETags were stored takes the listed one, so the next change on the server shows. */
        private fun noteEtag(s: RomServerFile, l: RomLocalFile) {
            val e = inp.state.get(l.path) ?: return
            if (e.etag == null && s.etag != null && listingOk && !isoAfter(e.synced, inp.listingFetched)) newEtags.add(RomNewEtag(l.path, s.etag))
        }

        /**
         * On demand fetches no new file, so a game whose sheet changed while a file of it is not here keeps its old
         * files (the new sheet could name files this device does not have). The same goes for a game with a file that
         * was changed here: nothing of it is replaced.
         */
        private fun wholeUpdates(updates: List<RomAction>, keys: Set<String>): List<RomAction> {
            fun unit(path: String): String = serverUnits[romKey(path)]?.id ?: romKey(path)
            val changed = HashSet<String>()
            val incomplete = HashSet<String>()
            val renamedSheet = HashSet<String>()
            for (k in keys) when (classByKey[k]) {
                RomClass.CHANGED_HERE, RomClass.CONFLICT -> changed.add(unit(k))
                RomClass.MISSING, RomClass.REMOVED_HERE -> {
                    incomplete.add(unit(k))
                    // the sheet has another name now: the old one here would not fit the new tracks
                    if (pushRank(k) == 1) renamedSheet.add(unit(k))
                }
                else -> {}
            }
            val newSheet = renamedSheet + updates.filter { pushRank(it.path) > 0 }.map { unit(it.path) }.toSet()
            return updates.filter { val u = unit(it.path); u !in changed && !(u in incomplete && u in newSheet) }
        }

        /** Another folder of the shelf that holds a file of this name: [dir] and whether it is the same file. */
        private class Other(val dir: String, val name: String, val same: Boolean)

        private fun otherLocal(s: RomServerFile): Other? {
            val hits = localTwins.find(s.path)
            if (hits.isEmpty()) return null
            // hashed only on an equal size; an unreadable hash counts as different
            val same = hits.firstOrNull { it.size == s.size && s.hash != null && lhash(it) == s.hash }
            // A different file the server also lists under that other folder is a game of its own (nes/X and famicom/X).
            val hit = same ?: hits.firstOrNull { romKey(it.path) !in serverByKey || !surelyDiffer(it, s) } ?: return null
            return Other(sysOf(hit.path), hit.path.substringAfter('/'), same != null)
        }

        private fun otherOnServer(l: RomLocalFile): Other? {
            val hits = serverTwins.find(l.path)
            if (hits.isEmpty()) return null
            val same = hits.firstOrNull { it.size == l.size && it.hash != null && lhash(l) == it.hash }
            val hit = same ?: hits.firstOrNull { romKey(it.path) !in deviceKeys || !surelyDiffer(l, it) } ?: return null
            return Other(sysOf(hit.path), hit.path.substringAfter('/'), same != null)
        }

        private fun surelyDiffer(l: RomLocalFile, s: RomServerFile): Boolean =
            l.size != s.size || (s.hash != null && lhash(l).let { it != null && it != s.hash })

        /**
         * A game of several files is judged as a whole, so it is never left half here: nothing is said when a file of it
         * is already in this folder; a different file anywhere makes the whole game the player's; else it counts as
         * elsewhere only when every file of it is there.
         */
        private fun judge(path: String, unit: RomUnit?, here: (String) -> Boolean, look: (String) -> Other?): Other? {
            val self = romKey(path)
            val members = unit?.files?.map { romKey(it) }.orEmpty()
            if (members.size <= 1) return look(self)
            if (members.any(here)) return null
            val found = members.associateWith(look)
            val own = found[self]
            val different = found.values.firstOrNull { it != null && !it.same }
            if (different != null) return own ?: different
            return if (found.values.all { it != null }) own else null
        }

        private fun localCopy(s: RomServerFile, L: Map<String, RomLocalFile>): Other? =
            judge(s.path, serverUnits[romKey(s.path)], { it in L }) { k -> serverByKey[k]?.let { otherLocal(it) } }

        private fun serverCopy(sys: String, l: RomLocalFile, S: Map<String, RomServerFile>): Other? {
            val byKey = localByKey(sys)
            return judge(l.path, localUnit(sys, l.path), { it in S }) { k -> byKey[k]?.let { otherOnServer(it) } }
        }

        private val localFilesBySys = HashMap<String, Map<String, RomLocalFile>>()

        private fun localByKey(sys: String): Map<String, RomLocalFile> = localFilesBySys.getOrPut(sys) {
            inp.local.filter { sysOf(it.path).lowercase(Locale.ROOT) == sys }.associateBy { romKey(it.path) }
        }

        private fun localUnit(sys: String, path: String): RomUnit? = localUnitsBySys.getOrPut(sys) {
            val units = inp.localUnits?.filter { it.system.lowercase(Locale.ROOT) == sys }
                ?: RomUnits.group(localByKey(sys).values.map { it.path }, inp.localSheets)
            val m = HashMap<String, RomUnit>()
            for (u in units) for (f in u.files) m[romKey(f)] = u
            m
        }[romKey(path)]

        private fun modeOf(dir: String): RomMode = inp.modes[dir] ?: RomMode.ON_DEMAND

        /**
         * Two server folders of one shelf with the same file, neither here: only the earlier one (table order) is
         * fetched by itself. Returns that folder when this run fetches it, or it was removed on this device.
         */
        private fun fetchedElsewhere(s: RomServerFile): String? {
            if (s.hash == null || (serverUnits[romKey(s.path)]?.files?.size ?: 1) > 1) return null
            val rank = RomSystems.rank(sysOf(s.path))
            val first = serverTwins.find(s.path).firstOrNull { t ->
                val dir = sysOf(t.path).lowercase(Locale.ROOT)
                RomSystems.rank(dir) < rank && t.size == s.size && t.hash == s.hash && ignoreReason(t.path, t) == null &&
                    (inp.removedHere.has(t.path) || (dir in scope && inp.rootStatus[dir]?.readable != false &&
                        (modeOf(dir) == RomMode.AUTO || (inp.run == RomRun.SYNC && modeOf(dir) != RomMode.OFF))))
            }
            return first?.let { sysOf(it.path) }
        }

        /** The same for two device folders with the same new file: only the earlier one uploads it. */
        private fun uploadedElsewhere(sys: String, l: RomLocalFile): String? {
            if ((localUnit(sys, l.path)?.files?.size ?: 1) > 1) return null
            val rank = RomSystems.rank(sys)
            val first = localTwins.find(l.path).firstOrNull { t ->
                val dir = sysOf(t.path).lowercase(Locale.ROOT)
                RomSystems.rank(dir) < rank && dir in scope && modeOf(dir) != RomMode.OFF && t.size == l.size &&
                    romKey(t.path) !in serverByKey && !inp.localOnly.has(t.path) && ignoreReason(t.path, null) == null &&
                    lhash(t).let { it != null && it == lhash(l) }
            }
            return first?.let { sysOf(it.path) }
        }

        private fun elsewhere(path: String, unit: String?, size: Long, other: Other, onServer: Boolean) {
            val dir = if (onServer) other.dir else inp.deviceDirs[other.dir.lowercase(Locale.ROOT)] ?: other.dir
            if (other.same) {
                val why = (if (onServer) "already on the server as " else "already here as ") + "$dir/${other.name}"
                record(path, RomClass.ELSEWHERE, why)
                skips.add(RomAction(RomOp.SKIP, path, unit, size, why))
                if (explicit) notes.add("Already here as $dir/${other.name}")
            } else if (!listingOk) {
                // an old list, or one still without hashes: it cannot say that the copies differ
                deferred(path, unit, size)
            } else {
                val why = "another copy is in $dir"
                record(path, RomClass.CONFLICT, why)
                skips.add(RomAction(RomOp.NEEDS_YOU, path, unit, 0, why))
                if (explicit) notes.add("Not fetched, $why: ${other.name}")
            }
        }

        fun deferred(path: String, unit: String?, size: Long, why: String = "server listing incomplete") {
            record(path, RomClass.DEFERRED, why)
            skips.add(RomAction(RomOp.SKIP, path, unit, size, why))
        }

        /** The differ branch of 2.2 (sizes differ, or equal with different hashes). */
        fun differ(s: RomServerFile, l: RomLocalFile, b: String?): RomClass {
            if (b != null) {
                // A sampled (samp1) hash reads a few blocks only: when the file's mtime moved since it was recorded it may
                // have been patched in place, so "hash equals base" proves nothing. Keep both copies (test5 round 3).
                val e = inp.state.get(l.path)
                if (b.startsWith("samp1:", ignoreCase = true) && (e == null || e.mtime <= 0L || l.mtime <= 0L || e.mtime != l.mtime)) {
                    return RomClass.CONFLICT
                }
                if (lhash(l) == b) return RomClass.UPDATED_ON_SERVER
                if (s.hash == b) return RomClass.CHANGED_HERE
            }
            return RomClass.CONFLICT
        }

        /**
         * Keep both, for a plan the person confirms. The renamed copies follow the first-upload answer: kept here when the
         * file or anything of the system is kept on this device only, else into [copies] while the question is open.
         * Returns the paths of games that can't be moved as a whole: nothing of them is fetched.
         */
        fun resolveConflicts(sys: String, conflicts: List<Pair<RomServerFile, RomLocalFile>>,
                             S: Map<String, RomServerFile>, L: Map<String, RomLocalFile>, allowPush: Boolean,
                             copies: MutableList<RomLocalFile>): Set<String> {
            val held = HashSet<String>()
            if (conflicts.isEmpty()) return held
            val answered = inp.pushAnswered.any { it.equals(sys, true) }
            val keepsHere = inp.localOnly.paths.keys.any { it.startsWith("$sys/") }
            fun copy(from: String, to: String, lf: RomLocalFile, why: String) {
                if (keepsHere || inp.localOnly.has(from)) keepLocal.add(to)
                else if (allowPush && !answered) copies.add(lf.copy(path = to))
                else if (allowPush) pushes.add(RomAction(RomOp.PUSH, to, null, lf.size, why))
            }
            val sheetTexts = inp.localSheets
            val localUnits = inp.localUnits?.filter { it.system.lowercase(Locale.ROOT) == sys }
                ?: RomUnits.group(inp.local.filter { sysOf(it.path).lowercase(Locale.ROOT) == sys }.map { it.path }, sheetTexts)
            val unitOf = HashMap<String, RomUnit>()
            for (u in localUnits) for (f in u.files) unitOf[romKey(f)] = u
            val taken = HashSet<String>()
            for (f in inp.local) taken.add(romKey(f.path))
            for (f in inp.index?.files ?: emptyList()) taken.add(romKey(f.path))
            val doneUnits = HashSet<String>()
            val actioned = HashSet<String>()
            for ((s, l) in conflicts) {
                val u = unitOf[romKey(l.path)]
                if (u == null || u.kind == "single" || u.kind == "discs") {
                    val to = conflictName(l.path, inp.device, taken)
                    taken.add(romKey(to))
                    renames.add(RomAction(RomOp.CONFLICT, l.path, s.unit, l.size, "keep both: server copy here, this device's copy as \"${to.substringAfterLast('/')}\"", listOf(l.path to to)))
                    downloads.add(RomAction(RomOp.GET, s.path, s.unit, s.size, "conflict: server copy"))
                    copy(l.path, to, l, "renamed copy of ${l.path.substringAfterLast('/')}")
                    actioned.add(romKey(s.path))
                    continue
                }
                if (!doneUnits.add(u.id)) continue
                val dir = dirOf(u.primary)
                val outside = u.files.any { dir.isNotEmpty() && !romKey(it).startsWith(romKey(dir) + "/") }
                if (outside) {
                    skips.add(RomAction(RomOp.NEEDS_YOU, u.primary, s.unit, 0, "move or rename this game's files by hand"))
                    for (f in u.files) { actioned.add(romKey(f)); held.add(romKey(f)) }
                    continue
                }
                val folder = conflictFolder(dir, u.title, inp.device, taken)
                val moves = ArrayList<Pair<String, String>>()
                var total = 0L
                // Data files first, the sheet last (test5): the order of the GETs and PUSHes below follows the moves.
                for (f in u.files.sortedWith(compareBy<String>({ pushRank(it) }).thenComparator { a, b -> RomNames.CP_ORDER.compare(a, b) })) {
                    val rel = if (dir.isEmpty()) f else f.substring(dir.length + 1)
                    val to = "$folder/$rel"
                    moves.add(f to to)
                    taken.add(romKey(to))
                    total += L[romKey(f)]?.size ?: 0L
                }
                renames.add(RomAction(RomOp.CONFLICT, u.primary, s.unit, total, "keep both: server copy here, this device's copy in \"${folder.substringAfterLast('/')}/\"", moves))
                for ((from, to) in moves) {
                    val sv = S[romKey(from)]
                    if (sv != null && actioned.add(romKey(from))) downloads.add(RomAction(RomOp.GET, sv.path, sv.unit, sv.size, "conflict: server copy"))
                    val lf = L[romKey(from)]
                    if (lf != null) copy(from, to, lf, "moved copy of ${from.substringAfterLast('/')}")
                }
            }
            return held
        }

        /** [copies]: conflict copies under their new names, only while the first-upload question is open. */
        fun planPushes(sys: String, cands: List<RomLocalFile>, copies: List<RomLocalFile>, allowPush: Boolean) {
            if ((cands.isEmpty() && copies.isEmpty()) || !allowPush) return
            // Only the stored answer counts (prefs `push_answered`): an earlier upload (for example a conflict copy)
            // is not an answer to "upload new ROMs of this system?".
            val answered = inp.pushAnswered.any { it.equals(sys, true) }
            if (!answered) {
                val all = cands + copies
                asks.add(RomFirstPush(sys, all.map { it.path }, all.sumOf { it.size }))
                return
            }
            val sizeOf = cands.associateBy { romKey(it.path) }
            val units = inp.localUnits?.filter { it.system.lowercase(Locale.ROOT) == sys }
                ?: RomUnits.group(inp.local.filter { sysOf(it.path).lowercase(Locale.ROOT) == sys }.map { it.path }, inp.localSheets)
            val groups = ArrayList<List<RomLocalFile>>()
            val used = HashSet<String>()
            for (u in units) {
                val mem = u.files.mapNotNull { sizeOf[romKey(it)] }
                if (mem.isEmpty()) continue
                used.addAll(mem.map { romKey(it.path) })
                groups.add(mem.sortedWith(compareBy<RomLocalFile>({ pushRank(it.path) }).thenComparator { a, b -> RomNames.CP_ORDER.compare(a.path, b.path) }))
            }
            for (c in cands) if (romKey(c.path) !in used) groups.add(listOf(c))
            for (g in groups.sortedWith(compareBy<List<RomLocalFile>>({ it.sumOf { f -> f.size } }).thenComparator { a, b -> RomNames.CP_ORDER.compare(a[0].path, b[0].path) })) {
                for (f in g) pushes.add(RomAction(RomOp.PUSH, f.path, null, f.size, "new on this device"))
            }
        }

        /** Data files first, then .cue/.gdi/.ccd/.mds, then .m3u (the sheet last, 2.3). */
        fun pushRank(path: String): Int = when (extOf(path)) {
            "m3u" -> 2
            "cue", "gdi", "ccd", "mds" -> 1
            else -> 0
        }

        fun finish(units: List<RomUnit>): RomPlan {
            // Downloads: smallest unit first, units kept together.
            val unitSize = HashMap<String, Long>()
            for (d in downloads) unitSize[d.unit ?: d.path] = (unitSize[d.unit ?: d.path] ?: 0L) + d.size
            val ordered = downloads.sortedWith(
                compareBy<RomAction>({ unitSize[it.unit ?: it.path] ?: 0L })
                    .thenBy { it.unit ?: it.path }
                    .thenBy { pushRank(it.path) }   // inside a unit: data files first, the sheet last (test5)
                    .thenComparator { a, b -> RomNames.CP_ORDER.compare(a.path, b.path) })
            // Space check (2.5).
            val kept = ArrayList<RomAction>()
            val deferredDownloads = ArrayList<RomAction>()
            var remaining = inp.freeBytes
            var blocked: String? = null
            var needed = 0L
            for (d in ordered) {
                if (blocked != null) { deferredDownloads.add(d); continue }
                if (inp.freeBytes >= 0 && d.size + SPACE_MARGIN > remaining) {
                    blocked = "Not enough space for ${d.path.substringAfterLast('/')} (needs ${fmt(d.size + SPACE_MARGIN)}, ${fmt(maxOf(remaining, 0L))} free)"
                    deferredDownloads.add(d)
                    continue
                }
                remaining -= d.size
                needed += d.size
                kept.add(d)
            }
            val all = ArrayList<RomAction>()
            all.addAll(renames)
            all.addAll(skips.filter { it.op == RomOp.NEEDS_YOU })
            all.addAll(kept)
            all.addAll(pushes)
            all.addAll(skips.filter { it.op != RomOp.NEEDS_YOU })
            val roll = rollUp(units) { classByKey[romKey(it)] }
            return RomPlan(all, classes, roll, gone, newlyRemoved, newBases, hashNotes, asks, clears,
                notes, blocked, deferredDownloads, inp.freeBytes, needed, newEtags, keepLocal)
        }
    }
}
