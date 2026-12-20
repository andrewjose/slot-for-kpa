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
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "." + f.name + ".tmp")
        tmp.writeText(RomJson.write(root) + "\n", Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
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
        val r = items.removeAll { it.id == id }
        if (r) persistLocked()
        r
    }

    /** Cancel all: drops everything that is not finished. Part files stay (the sink keeps them 7 days). */
    fun clearUnfinished(): Int = synchronized(lock) {
        val n = items.count { it.state != RomQState.DONE && it.state != RomQState.FAILED }
        items.removeAll { it.state != RomQState.DONE && it.state != RomQState.FAILED }
        persistLocked()
        n
    }

    /** Clear Finished (Transfers page): drops done and failed items. */
    fun clearFinished(): Int = synchronized(lock) {
        val n = items.count { it.state == RomQState.DONE || it.state == RomQState.FAILED }
        items.removeAll { it.state == RomQState.DONE || it.state == RomQState.FAILED }
        persistLocked()
        n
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
     * The next queued item: downloads first, then pushes (30-operations.md 2.5); inside each group the smallest file
     * first (test4), queue order breaking ties. Small files finish quickly instead of waiting behind a big disc image.
     */
    fun next(): RomQueueItem? = synchronized(lock) {
        items.filter { it.state == RomQState.QUEUED && !it.isPush }.minByOrNull { it.size }
            ?: items.filter { it.state == RomQState.QUEUED && it.isPush }.minByOrNull { it.size }
    }

    /**
     * True when a queued item smaller than [limit] would run before [current] once [current] steps aside: for a
     * running download only a waiting download counts (downloads run first anyway), for a running upload any waiting
     * item does. The engine asks this between chunks of a big transfer (test4 yield).
     */
    fun smallerWaiting(current: RomQueueItem, limit: Long): Boolean = synchronized(lock) {
        items.any {
            it.id != current.id && it.state == RomQState.QUEUED && it.size < limit && it.size < current.size &&
                (current.isPush || !it.isPush)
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
