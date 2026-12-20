package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.PutCondition
import fyi.slot.konkr.saves.cloud.WebDavApi

/** The file being transferred (`current` in `roms-status.json`). */
internal data class RomCurrent(val path: String, val op: String, val bytesDone: Long, val bytesTotal: Long, val requestId: String?)

/** One row of `systems` in the status file. */
internal data class RomSystemStatus(val mode: String, val onServer: Int, val here: Int, val newHere: Int, val removedHere: Int)

/** One row of `requests` in the status file. */
internal data class RomRequestStatus(val id: String, val state: String, val summary: String)

/** Everything `roms-status.json` says (40-app.md 9). */
internal data class RomStatusSnapshot(
    val device: String,
    val appVersion: String,
    val updatedMs: Long,
    val state: RomRunState,
    val reason: String?,
    val current: RomCurrent?,
    val queued: List<RomQueueItem>,
    val done: List<RomQueueItem>,
    val failed: List<RomQueueItem>,
    val requests: List<RomRequestStatus>,
    val freeBytes: Long,
    val systems: Map<String, RomSystemStatus>,
)

internal object RomStatus {
    const val MAX_QUEUED = 100
    const val MAX_FINISHED = 50

    /** Builds a snapshot from the queue ([current] is left out of `queued`). */
    fun snapshot(
        device: String,
        appVersion: String,
        nowMs: Long,
        state: RomRunState,
        reason: String?,
        queue: List<RomQueueItem>,
        current: RomCurrent?,
        currentId: String?,
        requests: List<RomRequestStatus>,
        freeBytes: Long,
        systems: Map<String, RomSystemStatus>,
    ): RomStatusSnapshot {
        val queued = queue.filter { (it.state == RomQState.QUEUED || it.state == RomQState.PAUSED || it.state == RomQState.RUNNING) && it.id != currentId }
        return RomStatusSnapshot(
            device, appVersion, nowMs, state, reason, current,
            queued.take(MAX_QUEUED),
            queue.filter { it.state == RomQState.DONE }.takeLast(MAX_FINISHED),
            queue.filter { it.state == RomQState.FAILED }.takeLast(MAX_FINISHED),
            requests, freeBytes, systems,
        )
    }

    private fun item(i: RomQueueItem, withAt: Boolean, withError: Boolean): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["path"] = i.path
        m["op"] = i.op
        if (withError) m["error"] = i.error ?: "" else m["size"] = i.size
        if (withAt) m["at"] = i.at ?: ""
        return m
    }

    /** The JSON object of 40-app.md 9. */
    fun toJson(s: RomStatusSnapshot): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["version"] = 1L
        m["device"] = s.device
        m["updated"] = RomTime.iso(s.updatedMs)
        m["app_version"] = s.appVersion
        m["state"] = s.state.wire
        m["reason"] = s.reason
        val c = s.current
        m["current"] = if (c == null) null else linkedMapOf<String, Any?>(
            "path" to c.path, "op" to c.op, "bytes_done" to c.bytesDone, "bytes_total" to c.bytesTotal, "request_id" to c.requestId)
        m["queued"] = ArrayList<Any?>(s.queued.map { item(it, false, false) })
        m["done"] = ArrayList<Any?>(s.done.map { item(it, true, false) })
        m["failed"] = ArrayList<Any?>(s.failed.map { item(it, true, true) })
        m["requests"] = ArrayList<Any?>(s.requests.map { linkedMapOf<String, Any?>("id" to it.id, "state" to it.state, "summary" to it.summary) })
        m["free_bytes"] = s.freeBytes
        val sys = LinkedHashMap<String, Any?>()
        for ((k, v) in s.systems) {
            sys[k] = linkedMapOf<String, Any?>("mode" to v.mode, "on_server" to v.onServer.toLong(), "here" to v.here.toLong(),
                "new_here" to v.newHere.toLong(), "removed_here" to v.removedHere.toLong())
        }
        m["systems"] = sys
        return m
    }

    fun toText(s: RomStatusSnapshot): String = RomJson.write(toJson(s)) + "\n"
}

/**
 * Writes `slot-roms/_devices/<device>/roms-status.json` (10-server.md 9): an unconditional PUT (the folder is MKCOLed
 * first) at every state change, and otherwise at most every [minIntervalMs] while transferring. A failed write is
 * swallowed (the status is informational) and not retried before [minIntervalMs] has passed. Never logs credentials.
 */
internal class RomStatusWriter(
    private val api: WebDavApi,
    device: String,
    private val now: () -> Long,
    private val minIntervalMs: Long = 10_000L,
) {
    private val dev = RomSyncPlan.sanitizeDevice(device)
    private var lastAttempt = Long.MIN_VALUE
    private var lastKey: String? = null
    private var folderReady = false
    private var lastWriteOk = true

    /** `slot-roms/_devices/<device>/roms-status.json`. */
    val path: String get() = "slot-roms/_devices/$dev/roms-status.json"

    /** Writes [snap] when due. Returns true when a PUT was sent and answered. */
    fun publish(snap: RomStatusSnapshot, force: Boolean = false): Boolean {
        val t = now()
        val key = snap.state.wire + "|" + (snap.reason ?: "")
        val stateChanged = key != lastKey
        val sinceLast = if (lastAttempt == Long.MIN_VALUE) Long.MAX_VALUE else t - lastAttempt
        val due = when {
            force -> true
            stateChanged -> lastWriteOk || sinceLast >= minIntervalMs
            snap.state == RomRunState.RUNNING -> sinceLast >= minIntervalMs
            else -> false
        }
        if (!due) return false
        lastAttempt = t
        if (!folderReady) {
            if (api.mkdirs("slot-roms/_devices/$dev") is DavOk) folderReady = true else { lastWriteOk = false; return false }
        }
        val ok = api.romPut(path, RomStatus.toText(snap).toByteArray(Charsets.UTF_8), PutCondition.Unconditional) is DavOk
        lastWriteOk = ok
        if (ok) lastKey = key
        return ok
    }

}
