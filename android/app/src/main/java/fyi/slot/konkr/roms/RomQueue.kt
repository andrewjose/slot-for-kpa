package fyi.slot.konkr.roms

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
) {
    val isPush: Boolean get() = op == "push"
    val isDownload: Boolean get() = op == "get" || op == "update" || op == "conflict"

    fun toJson(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["id"] = id; m["op"] = op; m["path"] = path; m["unit"] = unit; m["size"] = size
        m["etag"] = etag; m["hash"] = hash; m["target"] = target; m["upload_id"] = uploadId
        m["offset"] = offset; m["request_id"] = requestId; m["state"] = state.wire; m["error"] = error
        m["added"] = added; m["at"] = at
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

/**
 * Durable replace of a small state file (test5): write `.<name>.tmp`, flush and fsync it, then rename it over [f]
 * (atomic where the file system can), then fsync the folder where the platform allows it. A crash or power cut leaves
 * either the old or the new file, never an empty or half-written one. Throws [IOException] when the write fails;
 * the old file is untouched then.
 */
internal object RomAtomicFile {
    fun write(f: File, text: String) {
        val dir = f.absoluteFile.parentFile
        dir?.mkdirs()
        val tmp = File(dir, "." + f.name + ".tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        try {
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        // The rename itself is durable only once the folder is synced; best effort (not every platform allows it).
        if (dir != null) try {
            java.nio.channels.FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        } catch (e: Exception) {
        }
    }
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
     * merged (the existing item stays, its id is returned). A finished or failed duplicate is replaced.
     */
    fun add(item: RomQueueItem): String = synchronized(lock) {
        val key = romKey(item.path)
        val idx = items.indexOfFirst { romKey(it.path) == key && it.op == item.op }
        if (idx >= 0) {
            val ex = items[idx]
            if (ex.state == RomQState.QUEUED || ex.state == RomQState.RUNNING || ex.state == RomQState.PAUSED) return ex.id
            items.removeAt(idx)
        }
        val id = if (item.id.isEmpty()) "q-" + RomTime.stamp(now()) + "-" + (++seq) else item.id
        items.add(item.copy(id = id, added = if (item.added.isEmpty()) RomTime.iso(now()) else item.added, state = RomQState.QUEUED, error = null))
        persistLocked()
        id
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
        cur.copy(state = state, error = error, at = if (finished) RomTime.iso(now()) else cur.at)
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

    /** Cancel all: drops everything that is not finished. Part files stay (the sink keeps them 7 days). */
    fun clearUnfinished(): Int = synchronized(lock) {
        val n = items.count { it.state != RomQState.DONE && it.state != RomQState.FAILED }
        items.removeAll { it.state != RomQState.DONE && it.state != RomQState.FAILED }
        persistLocked()
        n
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

    /** After a restart no transfer is running: `running` items go back to `queued` and resume from their part. */
    fun recover(): Int = synchronized(lock) {
        var n = 0
        for (i in items.indices) if (items[i].state == RomQState.RUNNING) { items[i] = items[i].copy(state = RomQState.QUEUED); n++ }
        if (n > 0) persistLocked()
        n
    }

    /** Pause every queued item (Pause on the notification pauses the engine instead; this is per item). */
    fun pauseItem(id: String): Boolean = update(id) { if (it.state == RomQState.QUEUED) it.copy(state = RomQState.PAUSED) else it } != null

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
    fun next(): RomQueueItem? = synchronized(lock) {
        pick(false) ?: pick(true)
    }

    private fun pick(push: Boolean): RomQueueItem? {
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
        return active.filter { (_, it) -> it.state == RomQState.QUEUED && !held(it) }
            .minWithOrNull(compareBy<IndexedValue<RomQueueItem>>({ total[romUnitKey(it.value)] ?: 0L }, { first[romUnitKey(it.value)] ?: 0 }, { it.index }))
            ?.value
    }

    /**
     * True when a queued item of ANOTHER game, whose game is smaller than [limit] and than [current]'s game, would run
     * before [current] once it steps aside (test4 yield): for a running download only waiting downloads count, for a
     * running upload any waiting item does. Items of [current]'s own unit or folder and sheets never count.
     */
    fun smallerWaiting(current: RomQueueItem, limit: Long): Boolean = synchronized(lock) {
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
            if (it.id == current.id || it.state != RomQState.QUEUED || romIsSheet(it.path)) return@any false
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
}
