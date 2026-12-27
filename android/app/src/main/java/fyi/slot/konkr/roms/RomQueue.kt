package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.AtomicText
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Queue item states (40-app.md 6.3). */
internal enum class RomQState(val wire: String) {
    QUEUED("queued"), RUNNING("running"), PAUSED("paused"), FAILED("failed"), DONE("done");

    companion object {
        fun fromWire(s: String?): RomQState = values().firstOrNull { it.wire == s } ?: QUEUED
    }
}

/**
 * One transfer in `files/rom-sync/queue.json` (40-app.md 6.3). [op] is `get`, `update`, `conflict` (the three
 * download kinds) or `push`. [target] is where the file goes (download) or comes from (push): see [RomTargets].
 * [offset] is only a hint: after a restart the part file's real size wins.
 */
internal data class RomQueueItem(
    val id: String,
    val op: String,
    val path: String,
    val unit: String?,
    val size: Long,
    val etag: String?,
    val hash: String?,
    val target: String,
    val uploadId: String? = null,
    val offset: Long = 0L,
    val requestId: String? = null,
    val state: RomQState = RomQState.QUEUED,
    val error: String? = null,
    val added: String = "",
    /** When it reached done or failed (extra field, not in the 40-app sketch; used by the status file). */
    val at: String? = null,
    /** How often slot put it back by itself after a network failure; 0 in older queue files. */
    val autoRetries: Int = 0,
) {
    val isPush: Boolean get() = op == "push"
    val isDownload: Boolean get() = op == "get" || op == "update" || op == "conflict"

    fun toJson(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["id"] = id; m["op"] = op; m["path"] = path; m["unit"] = unit; m["size"] = size
        m["etag"] = etag; m["hash"] = hash; m["target"] = target; m["upload_id"] = uploadId
        m["offset"] = offset; m["request_id"] = requestId; m["state"] = state.wire; m["error"] = error
        m["added"] = added; m["at"] = at
        if (autoRetries > 0) m["auto_retries"] = autoRetries.toLong()
        return m
    }

    companion object {
        fun fromJson(v: Any?): RomQueueItem {
            val o = RomJson.obj(v, "queue item")
            return RomQueueItem(
                id = RomJson.str(o["id"], "id"),
                op = RomJson.str(o["op"], "op"),
                path = RomJson.str(o["path"], "path"),
                unit = RomJson.strOrNull(o["unit"]),
                size = RomJson.long(o["size"], "size"),
                etag = RomJson.strOrNull(o["etag"]),
                hash = RomJson.strOrNull(o["hash"]),
                target = RomJson.str(o["target"], "target"),
                uploadId = RomJson.strOrNull(o["upload_id"]),
                offset = (o["offset"] as? Number)?.toLong() ?: 0L,
                requestId = RomJson.strOrNull(o["request_id"]),
                state = RomQState.fromWire(RomJson.strOrNull(o["state"])),
                error = RomJson.strOrNull(o["error"]),
                added = RomJson.strOrNull(o["added"]) ?: "",
                at = RomJson.strOrNull(o["at"]),
                autoRetries = (o["auto_retries"] as? Number)?.toInt() ?: 0,
            )
        }
    }
}

private val ROM_SHEET_EXTS = setOf("cue", "gdi", "m3u", "ccd", "mds")
private val ROM_TRACK_DISC = Regex("""\s*\((?:track|disc|disk|cd)\s*\d+[^)]*\)""", RegexOption.IGNORE_CASE)

/** A sheet file (names the data files of a disc game). */
internal fun romIsSheet(path: String): Boolean = path.substringAfterLast('/').substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in ROM_SHEET_EXTS

/**
 * The game an item belongs to for ordering: its planner unit id, else (uploads have none) the folder plus the file name
 * without extension and without `(Track N)` / `(Disc N)`, so `Game.cue` and `Game (Track 1).bin` group together.
 */
internal fun romUnitKey(it: RomQueueItem): String {
    it.unit?.let { u -> return "u:" + romKey(u) }
    val name = it.path.substringAfterLast('/')
    val stem = name.substringBeforeLast('.', name).replace(ROM_TRACK_DISC, "").trim()
    return "s:" + romKey(it.path.substringBeforeLast('/', "") + "/" + stem)
}

/** A playlist (`.m3u`): the last tier, after every other file of its game including its cue/gdi/ccd/mds sheets (test5 round 2). */
internal fun romIsPlaylist(path: String): Boolean = path.substringAfterLast('/').substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) == "m3u"

/** What a sheet must wait for: its unit when known, else every data file of its folder. */
internal fun romSheetKey(it: RomQueueItem): String =
    it.unit?.let { "u:" + romKey(it) } ?: ("f:" + romKey(it.path.substringBeforeLast('/', "")))

/** Durable replace of a small state file (test5): see [AtomicText]. */
internal object RomAtomicFile {
    fun write(f: File, text: String) = AtomicText.write(f, text)
}

/** Time as the state files write it: `2026-12-18T17:10:00Z`. */
internal object RomTime {
    fun iso(ms: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date(ms))
    }

    fun stamp(ms: Long): String {
        val f = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date(ms))
    }
}

/**
 * The transfer queue (40-app.md 6.3). Thread-safe (the transfer thread and the UI both touch it). With a [file] it
 * is written atomically after every state change and every [PROGRESS_STEP] bytes of progress; without one (tests)
 * it stays in memory. A queue file that does not parse is moved to `<name>.corrupt-<n>` and the queue starts empty.
 */
internal class RomQueue(private val file: File? = null, private val now: () -> Long = { System.currentTimeMillis() }) {
    companion object {
        const val PROGRESS_STEP: Long = 16L * 1024 * 1024
        const val KEEP_FINISHED: Int = 50

        /** A sheet held back because a data file of its game is paused, failed or still waiting (test5). */
        const val SHEET_WAIT_TEXT = "Waiting for its data files"

        /** Failures slot may retry by itself, and space pauses it may lift, are known by how their text starts. */
        const val NETWORK_ERROR = "Network problem"
        const val SPACE_ERROR = "Not enough space"
        const val MAX_AUTO_RETRIES = 5
    }

    private val lock = Any()
    private val items = ArrayList<RomQueueItem>()
    private var seq = 0
    private var persistedOffset = HashMap<String, Long>()

    /** Set when loading moved an unreadable queue file aside. */
    var movedAside: File? = null
        private set

    init { load() }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        try {
            val o = RomJson.obj(RomJson.parse(f.readText(Charsets.UTF_8)), "queue")
            for (x in RomJson.list(o["items"], "items")) items.add(RomQueueItem.fromJson(x))
        } catch (e: Exception) {
            items.clear()
            var n = 1
            var t = File(f.parentFile, f.name + ".corrupt-" + n)
            while (t.exists()) { n++; t = File(f.parentFile, f.name + ".corrupt-" + n) }
            try { Files.move(f.toPath(), t.toPath()); movedAside = t } catch (_: IOException) { try { f.delete() } catch (_: Exception) {} }
        }
    }

    private fun persistLocked() {
        val f = file ?: return
        val arr = ArrayList<Any?>()
        for (i in items) arr.add(i.toJson())
        val root = LinkedHashMap<String, Any?>()
        root["version"] = 1L
        root["items"] = arr
        RomAtomicFile.write(f, RomJson.write(root) + "\n")
    }

    /** `q-20261218-171000-1` style id. */
    fun newId(): String = synchronized(lock) { seq++; "q-" + RomTime.stamp(now()) + "-" + seq }

    fun snapshot(): List<RomQueueItem> = synchronized(lock) { ArrayList(items) }

    fun get(id: String): RomQueueItem? = synchronized(lock) { items.firstOrNull { it.id == id } }

    /**
     * Adds [item]; a duplicate (same path, case-insensitive, same op) that is still queued, running or paused is
     * merged (the existing item stays, its id is returned). A finished or failed duplicate is replaced, except one
     * that finished since [planStarted] (the plan behind [item] did not see it yet).
     */
    fun add(item: RomQueueItem, planStarted: String = ""): String = synchronized(lock) {
        val key = romKey(item.path)
        val idx = items.indexOfFirst { romKey(it.path) == key && it.op == item.op }
        var retried = item.autoRetries
        if (idx >= 0) {
            val ex = items[idx]
            if (ex.state == RomQState.QUEUED || ex.state == RomQState.RUNNING || ex.state == RomQState.PAUSED) return ex.id
            if (ex.state == RomQState.DONE && planStarted.isNotEmpty() && (ex.at ?: "") >= planStarted) return ex.id
            // a plan that queues a failed file again must not start its retry count over
            if (ex.state == RomQState.FAILED) retried = maxOf(retried, ex.autoRetries)
            items.removeAt(idx)
        }
        val id = if (item.id.isEmpty()) "q-" + RomTime.stamp(now()) + "-" + (++seq) else item.id
        items.add(item.copy(id = id, added = if (item.added.isEmpty()) RomTime.iso(now()) else item.added, state = RomQState.QUEUED, error = null, autoRetries = retried))
        persistLocked()
        id
    }

    /**
     * [add] for a plan made for a request ([requestId], null: none). An open item nobody asked for takes the request's
     * id. True when the item now counts for this plan: with a request, only when it carries that request's id, so a
     * request never waits for a file that another one queued or that is already done.
     */
    fun addFor(item: RomQueueItem, requestId: String?, planStarted: String = ""): Boolean = synchronized(lock) {
        val id = add(item.copy(requestId = requestId), planStarted)
        if (requestId == null) return true
        var cur = get(id) ?: return false
        if (cur.requestId == null && cur.state != RomQState.DONE && cur.state != RomQState.FAILED) {
            cur = update(id) { it.copy(requestId = requestId) } ?: return false
        }
        cur.requestId == requestId
    }

    /** Applies [change] to the item and saves. Returns the new item, or null when it is gone. */
    fun update(id: String, change: (RomQueueItem) -> RomQueueItem): RomQueueItem? = synchronized(lock) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val n = change(items[idx])
        items[idx] = n
        persistLocked()
        n
    }

    fun setState(id: String, state: RomQState, error: String? = null): RomQueueItem? = update(id) { cur ->
        val finished = state == RomQState.DONE || state == RomQState.FAILED
        cur.copy(state = state, error = error, at = if (finished) RomTime.iso(now()) else cur.at,
            autoRetries = if (state == RomQState.DONE) 0 else cur.autoRetries)
    }.also { trim() }

    /** Records progress; the queue file is rewritten only every [PROGRESS_STEP] bytes (the resume points). */
    fun noteProgress(id: String, offset: Long) {
        synchronized(lock) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx < 0) return
            items[idx] = items[idx].copy(offset = offset)
            val last = persistedOffset[id] ?: 0L
            if (offset - last >= PROGRESS_STEP || offset < last) {
                persistedOffset[id] = offset
                persistLocked()
            }
        }
    }

    fun remove(id: String): Boolean = synchronized(lock) {
        val gone = items.filter { it.id == id }
        val r = items.removeAll { it.id == id }
        if (r) { failOrphanSheetsLocked(gone); persistLocked() }
        r
    }

    /**
     * Takes every unfinished or failed item whose path [ignored] matches out of the queue (an ignore rule appeared after
     * it was queued). A running one is left to its cancel flag. Part files stay. Returns what left.
     */
    fun dropIgnored(ignored: (String) -> Boolean): List<RomQueueItem> = synchronized(lock) {
        val gone = items.filter { it.state != RomQState.DONE && it.state != RomQState.RUNNING && ignored(it.path) }
        if (gone.isNotEmpty()) {
            val ids = gone.mapTo(HashSet()) { it.id }
            items.removeAll { it.id in ids }
            failOrphanSheetsLocked(gone)
            persistLocked()
        }
        gone
    }

    /**
     * test5: a data file that leaves the queue unfinished (a Cancel, Clear Finished on a failed one, a 404 drop) must not
     * release the sheets that waited for it: those sheets fail with a reason naming the file, so a cue never reaches
     * the server or the shelf without its bins. Likewise a cue/gdi/ccd/mds that leaves unfinished fails the `.m3u` of its
     * game (test5 round 2). A Retry on the sheet is Andrew's explicit choice.
     */
    private fun failOrphanSheetsLocked(gone: List<RomQueueItem>) {
        for (g in gone) {
            // A data file holds every sheet of its game; a cue/gdi/ccd/mds holds the game's .m3u (test5 round 2).
            if (g.state == RomQState.DONE || romIsPlaylist(g.path)) continue
            val gSheet = romIsSheet(g.path)
            val key = romSheetKey(g)
            for (i in items.indices) {
                val s = items[i]
                if (s.isPush != g.isPush || !romIsSheet(s.path) || romSheetKey(s) != key) continue
                if (gSheet && !romIsPlaylist(s.path)) continue
                if (s.state != RomQState.QUEUED && s.state != RomQState.PAUSED) continue
                items[i] = s.copy(state = RomQState.FAILED, at = RomTime.iso(now()),
                    error = "Not " + (if (s.isPush) "uploaded" else "downloaded") + ": its " + (if (gSheet) "disc sheet " else "data file ") +
                        g.path.substringAfterLast('/') + " did not finish")
            }
        }
    }

    /**
     * A new plan says these paths need no transfer (the same on both sides, or listed under Needs You): their failed
     * items are over. Returns how many were dropped.
     */
    fun dropSettled(paths: Collection<String>): Int = synchronized(lock) {
        val keys = paths.mapTo(HashSet()) { romKey(it) }
        val before = items.size
        items.removeAll { it.state == RomQState.FAILED && romKey(it.path) in keys }
        if (items.size != before) persistLocked()
        before - items.size
    }

    /** Cancel all: drops everything that is not finished and returns it. Part files stay (the sink keeps them 7 days). */
    fun clearUnfinished(): List<RomQueueItem> = synchronized(lock) {
        val gone = items.filter { it.state != RomQState.DONE && it.state != RomQState.FAILED }
        items.removeAll { it.state != RomQState.DONE && it.state != RomQState.FAILED }
        persistLocked()
        gone
    }

    /**
     * Clear Finished (Transfers page): drops done and failed items (a sheet still waiting for a dropped bin fails too).
     * Returns how many items left the queue, those sheets included.
     */
    fun clearFinished(): Int = synchronized(lock) {
        val before = items.size
        val gone = items.filter { it.state == RomQState.DONE || it.state == RomQState.FAILED }
        items.removeAll { it.state == RomQState.DONE || it.state == RomQState.FAILED }
        failOrphanSheetsLocked(gone)
        // The sheets failed just now are dropped as well: Clear Finished leaves nothing finished behind.
        items.removeAll { it.state == RomQState.FAILED }
        persistLocked()
        before - items.size   // the cleared items plus the sheets failed and dropped with them
    }

    /** Retry (failed item): back to queued with the error cleared. */
    fun retry(id: String): Boolean = update(id) { it.copy(state = RomQState.QUEUED, error = null) } != null

    /**
     * T4, with the server reachable: files that failed on the network go back to the queue, each at most
     * [MAX_AUTO_RETRIES] times. Cancelled, hash, sign-in and file errors never do. Returns how many.
     */
    fun requeueNetworkFailures(): Int = synchronized(lock) {
        var n = 0
        for (i in items.indices) {
            val it = items[i]
            if (!retryable(it)) continue
            items[i] = it.copy(state = RomQState.QUEUED, error = null, autoRetries = it.autoRetries + 1)
            n++
        }
        if (n > 0) persistLocked()
        n
    }

    private fun retryable(i: RomQueueItem): Boolean =
        i.state == RomQState.FAILED && i.error?.startsWith(NETWORK_ERROR) == true && i.autoRetries < MAX_AUTO_RETRIES

    /** True when [requeueNetworkFailures] has something to do: a network return is then worth a check. */
    fun hasRetryable(): Boolean = synchronized(lock) { items.any { retryable(it) } }

    /**
     * T4: items paused for lack of space go back to the queue once the rest of the file and [margin] fit ([freeOf]:
     * free bytes where the item goes, negative when unknown). A pause by the player has no error text and stays.
     */
    fun resumeSpacePaused(margin: Long, freeOf: (RomQueueItem) -> Long): Int {
        val paused = snapshot().filter { it.state == RomQState.PAUSED && it.error?.startsWith(SPACE_ERROR) == true }
        var n = 0
        for (p in paused) {
            val free = freeOf(p) // outside the lock: it asks the file system
            if (free < 0 || free < (p.size - p.offset).coerceAtLeast(0L) + margin) continue
            update(p.id) { if (it.state == RomQState.PAUSED && it.error?.startsWith(SPACE_ERROR) == true) { n++; it.copy(state = RomQState.QUEUED, error = null) } else it }
        }
        return n
    }

    /** True when [next] would answer an item: held sheets and held updates are queued but not runnable. */
    fun hasRunnable(): Boolean = next() != null

    /** (not finished, failed) counts, without copying the queue. */
    fun counts(): Pair<Int, Int> = synchronized(lock) {
        var open = 0
        var failed = 0
        for (i in items) if (i.state == RomQState.FAILED) failed++ else if (i.state != RomQState.DONE) open++
        Pair(open, failed)
    }

    /** After a restart no transfer is running: `running` items go back to `queued` and resume from their part. */
    fun recover(): Int = synchronized(lock) {
        var n = 0
        for (i in items.indices) if (items[i].state == RomQState.RUNNING) { items[i] = items[i].copy(state = RomQState.QUEUED); n++ }
        if (n > 0) persistLocked()
        n
    }

    /** Pause every queued item (Pause on the notification pauses the engine instead; this is per item). */
    fun pauseItem(id: String): Boolean = update(id) { if (it.state == RomQState.QUEUED) it.copy(state = RomQState.PAUSED, error = null) else it } != null

    fun resumeItem(id: String): Boolean = update(id) { if (it.state == RomQState.PAUSED) it.copy(state = RomQState.QUEUED, error = null) else it } != null

    /**
     * The next queued item (test4): downloads first, then pushes (30-operations.md 2.5). Inside each direction the
     * smallest GAME first: items rank by the summed size of their unit's queued and running members ([romUnitKey]), ties
     * by the unit's first position in the queue, and a unit's own items keep queue order. A sheet (`.cue`, `.gdi`,
     * `.m3u`, `.ccd`, `.mds`) is picked only when every data file of the same unit or folder ([romSheetKey]) in the queue
     * is DONE (test5): one that waits, runs, is paused or failed holds it (QUEUED, error [SHEET_WAIT_TEXT]), so a cue
     * never arrives (or goes up) before all its bins. An `.m3u` is the last tier: it also waits for every cue/gdi/ccd/mds
     * of its game (test5 round 2). Data files that left the queue unfinished fail their sheets, and a cue/gdi/ccd/mds
     * that left unfinished fails its `.m3u` ([remove], [clearFinished], [trim]).
     */
    fun next(allowed: (RomQueueItem) -> Boolean = { true }): RomQueueItem? = synchronized(lock) {
        pick(false, allowed) ?: pick(true, allowed)
    }

    private fun pick(push: Boolean, allowed: (RomQueueItem) -> Boolean): RomQueueItem? {
        val active = items.withIndex().filter { (_, it) -> it.isPush == push && (it.state == RomQState.QUEUED || it.state == RomQState.RUNNING) }
        if (active.isEmpty()) return null
        val total = HashMap<String, Long>()
        val first = HashMap<String, Int>()
        for ((i, it) in active) {
            val k = romUnitKey(it)
            total[k] = (total[k] ?: 0L) + it.size.coerceAtLeast(0L)
            if (!first.containsKey(k)) first[k] = i
        }
        // Every data file not DONE (queued, running, paused, failed) holds the sheets of its unit or folder; every
        // non-playlist item not DONE (data files AND cue/gdi/ccd/mds sheets) holds its .m3u, the last tier (test5 round 2).
        val dataOpen = HashSet<String>()
        val nonPlaylistOpen = HashSet<String>()
        for (it in items) {
            if (it.isPush != push || it.state == RomQState.DONE || romIsPlaylist(it.path)) continue
            nonPlaylistOpen.add(romSheetKey(it))
            if (!romIsSheet(it.path)) dataOpen.add(romSheetKey(it))
        }
        val held = { it: RomQueueItem -> romIsSheet(it.path) && romSheetKey(it) in (if (romIsPlaylist(it.path)) nonPlaylistOpen else dataOpen) }
        var marked = false
        for ((i, it) in active) {
            if (it.state != RomQState.QUEUED || !held(it) || it.error == SHEET_WAIT_TEXT) continue
            items[i] = it.copy(error = SHEET_WAIT_TEXT)
            marked = true
        }
        if (marked) persistLocked()
        return active.filter { (_, it) -> it.state == RomQState.QUEUED && !held(it) && !RomTransferGate.holds(it) && allowed(it) }
            .minWithOrNull(compareBy<IndexedValue<RomQueueItem>>({ total[romUnitKey(it.value)] ?: 0L }, { first[romUnitKey(it.value)] ?: 0 }, { it.index }))
            ?.value
    }

    /**
     * True when a queued item of ANOTHER game, whose game is smaller than [limit] and than [current]'s game, would run
     * before [current] once it steps aside (test4 yield): for a running download only waiting downloads count, for a
     * running upload any waiting item does. Items of [current]'s own unit or folder and sheets never count.
     */
    fun smallerWaiting(current: RomQueueItem, limit: Long, allowed: (RomQueueItem) -> Boolean = { true }): Boolean = synchronized(lock) {
        val total = HashMap<String, Long>()
        for (it in items) {
            if (it.state != RomQState.QUEUED && it.state != RomQState.RUNNING && it.id != current.id) continue
            val size = if (it.id == current.id) current.size else it.size
            val k = (if (it.isPush) "p:" else "d:") + romUnitKey(it)
            total[k] = (total[k] ?: 0L) + size.coerceAtLeast(0L)
        }
        val curTotal = total[(if (current.isPush) "p:" else "d:") + romUnitKey(current)] ?: current.size
        val curUnit = romUnitKey(current)
        items.any {
            if (it.id == current.id || it.state != RomQState.QUEUED || romIsSheet(it.path) || RomTransferGate.holds(it) || !allowed(it)) return@any false
            if (!current.isPush && it.isPush) return@any false
            if (romUnitKey(it) == curUnit) return@any false  // its own game (sibling bins); sheets are skipped above
            val t = total[(if (it.isPush) "p:" else "d:") + romUnitKey(it)] ?: it.size
            t < limit && t < curTotal
        }
    }

    fun pending(): Int = synchronized(lock) { items.count { it.state == RomQState.QUEUED || it.state == RomQState.RUNNING } }

    /** Keeps the last [KEEP_FINISHED] done and the last [KEEP_FINISHED] failed items (oldest first in the list). */
    fun trim() {
        synchronized(lock) {
            var changed = false
            for (st in listOf(RomQState.DONE, RomQState.FAILED)) {
                val of = items.filter { it.state == st }
                val extra = of.size - KEEP_FINISHED
                if (extra > 0) {
                    val drop = of.take(extra).map { it.id }.toSet()
                    items.removeAll { it.id in drop }
                    failOrphanSheetsLocked(of.take(extra))
                    changed = true
                }
            }
            if (changed) persistLocked()
        }
    }
}

/** What may pause the engine (40-app.md 6.2, D10). Order: the user, a running game, Wi-Fi, charging. */
internal enum class RomWait { PAUSED, PLAYING, WIFI, CHARGING }

/** Pure decision: why transfers must not run right now, or null. [manual]: Andrew started this run, so Wi-Fi-only and charging-only do not apply. */
internal object RomWaitPolicy {
    fun reason(
        userPaused: Boolean,
        playing: Boolean,
        wifiOnly: Boolean,
        onUnmetered: Boolean,
        chargingOnly: Boolean,
        charging: Boolean,
        manual: Boolean,
    ): RomWait? {
        if (userPaused) return RomWait.PAUSED
        if (playing) return RomWait.PLAYING
        if (!manual && wifiOnly && !onUnmetered) return RomWait.WIFI
        if (!manual && chargingOnly && !charging) return RomWait.CHARGING
        return null
    }
}

/**
 * The files the player asked for himself (ROM Sync's SYNC NOW, a transfer's Retry or Resume, the Server Library's
 * Get): Wi-Fi Only and Only While Charging do not apply to them, and to nothing else in the queue. Held in memory until
 * the run that takes them has ended. By operation and path, so a re-plan of the same file keeps it.
 */
internal class RomOwnRun {
    private val keys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun key(op: String, path: String) = op + "|" + romKey(path)

    fun add(op: String, path: String) { keys.add(key(op, path)) }

    /** Every file of [of]'s game that goes the same way: a disc's sheet waits for its data files and the other way round. */
    fun addGame(items: List<RomQueueItem>, of: RomQueueItem) {
        val game = romUnitKey(of)
        for (i in items) if (i.isPush == of.isPush && romUnitKey(i) == game) add(i.op, i.path)
    }

    fun covers(item: RomQueueItem): Boolean = key(item.op, item.path) in keys

    fun remove(item: RomQueueItem) { keys.remove(key(item.op, item.path)) }

    fun clear() = keys.clear()

    /**
     * A run of the queue is over. [drained]: it ended because nothing of these was left to run, so one that is queued
     * now was asked for just as it ended and keeps its mark for the run that follows. Otherwise all are dropped.
     */
    fun runEnded(items: List<RomQueueItem>, drained: Boolean) {
        val queued = if (drained) items.filter { it.state == RomQState.QUEUED }.mapTo(HashSet()) { key(it.op, it.path) } else emptySet<String>()
        keys.retainAll(queued)
    }
}

/**
 * Cancel requests shared by everything that can run the queue (test4, review 7d): the foreground service's worker and
 * a job's fallback runner. Cancel and Cancel All work the same whether or not the service is running: the UI sets
 * these flags (and clears the queue itself for Cancel All) instead of sending an intent a stopped service never sees.
 */
internal object RomCancelFlags {
    private val ids = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val all = java.util.concurrent.atomic.AtomicLong(0L)

    /** Cancel the transfer of queue item [id] (its part file stays). */
    fun request(id: String) { ids.add(id) }

    /** True once for a requested item (the request is used up). */
    fun consume(id: String): Boolean = ids.remove(id)

    /** Counts Cancel All presses; a runner that saw another value at its start must not re-plan afterwards. */
    fun cancelAll() { all.incrementAndGet() }
    fun allGeneration(): Long = all.get()
}

/** The flag `MainActivity` sets on game launch and exit (40-app.md 6.2). */
internal object RomTransferGate {
    @Volatile var playing: Boolean = false

    /**
     * A game is loaded, also with slot in the background (set by `MainActivity`, turnkey sync T4). Updates wait then:
     * a disc is read in place, so its file must not be replaced under the game.
     */
    @Volatile var gameLoaded: Boolean = false

    fun holds(item: RomQueueItem): Boolean = gameLoaded && item.op == "update"
}
