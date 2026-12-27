package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavFetched
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.PutCondition
import fyi.slot.konkr.saves.cloud.WebDavApi
import java.io.File
import java.io.IOException

/** One entry of `slot-roms/_requests/<device>.json` (10-server.md 8). */
internal data class RomRequest(
    val id: String,
    val op: String,
    val query: String,
    val all: Boolean,
    val system: String?,
    val yes: Boolean,
    val dryRun: Boolean,
    val from: String,
    val at: String,
    val note: String,
    /** `report`: send the Debug Log too. */
    val logs: Boolean = true,
) {
    companion object {
        fun fromJson(v: Any?): RomRequest {
            val o = RomJson.obj(v, "request")
            @Suppress("UNCHECKED_CAST")
            val args = (o["args"] as? Map<String, Any?>) ?: emptyMap()
            return RomRequest(
                id = RomJson.str(o["id"], "id"),
                op = RomJson.strOrNull(o["op"]) ?: "",
                query = RomJson.strOrNull(args["query"]) ?: "",
                all = args["all"] == true,
                system = RomJson.strOrNull(args["system"])?.takeIf { it.isNotBlank() },
                yes = o["yes"] == true,
                dryRun = o["dry_run"] == true,
                from = RomJson.strOrNull(o["from"]) ?: "",
                at = RomJson.strOrNull(o["at"]) ?: "",
                note = RomJson.strOrNull(o["note"]) ?: "",
                logs = args["logs"] != false,
            )
        }
    }
}

/** States of a request on the device (`requests` in the status file). */
internal enum class RomReqState(val wire: String) {
    QUEUED("queued"), RUNNING("running"), DONE("done"), FAILED("failed"), WAITING("waiting");

    val terminal: Boolean get() = this == DONE || this == FAILED

    companion object {
        fun fromWire(s: String?): RomReqState = values().firstOrNull { it.wire == s } ?: QUEUED
    }
}

/**
 * What the device did with one request. [needsConfirm]: a `missing` or `sync` posted without `yes` waits for Do It or
 * Dismiss. [expected] is how many queue items the request created. [cleared]: its entry was removed from the server file.
 */
internal data class RomReqEntry(
    val id: String,
    val state: RomReqState,
    val summary: String,
    val needsConfirm: Boolean = false,
    val expected: Int = 0,
    val cleared: Boolean = false,
    /** How many of its queue items were cancelled on the device; the request then ends as failed. */
    val cancelled: Int = 0,
)

/**
 * The device's memory of requests it has already handled (`files/rom-sync/requests.json`), so a request that stays on
 * the server until it is answered is matched and queued exactly once. Corrupt files start empty.
 */
internal class RomRequestTracker(private val file: File? = null) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, RomReqEntry>()

    init {
        val f = file
        if (f != null && f.isFile) {
            try {
                val o = RomJson.obj(RomJson.parse(f.readText(Charsets.UTF_8)), "requests")
                for (x in RomJson.list(o["entries"], "entries")) {
                    val e = RomJson.obj(x, "entry")
                    val en = RomReqEntry(
                        RomJson.str(e["id"], "id"), RomReqState.fromWire(RomJson.strOrNull(e["state"])),
                        RomJson.strOrNull(e["summary"]) ?: "", e["needs_confirm"] == true,
                        (e["expected"] as? Number)?.toInt() ?: 0, e["cleared"] == true,
                        (e["cancelled"] as? Number)?.toInt() ?: 0)
                    entries[en.id] = en
                }
            } catch (ex: Exception) {
                entries.clear()
                try { f.renameTo(File(f.parentFile, f.name + ".corrupt")) } catch (_: Exception) {}
            }
        }
    }

    fun get(id: String): RomReqEntry? = synchronized(lock) { entries[id] }

    fun all(): List<RomReqEntry> = synchronized(lock) { ArrayList(entries.values) }

    /** Adds [n] cancelled files to request [id] in one step, so two cancels cannot lose a count. */
    fun addCancelled(id: String, n: Int) {
        synchronized(lock) {
            val e = entries[id] ?: return
            if (!e.state.terminal) put(e.copy(cancelled = e.cancelled + n))
        }
    }

    fun put(e: RomReqEntry) {
        synchronized(lock) {
            entries[e.id] = e
            // Keep the memory small: at most 40 entries, oldest cleared ones first.
            while (entries.size > 40) {
                val victim = entries.values.firstOrNull { it.cleared } ?: break
                entries.remove(victim.id)
            }
            save()
        }
    }

    private fun save() {
        val f = file ?: return
        val arr = ArrayList<Any?>()
        for (e in entries.values) {
            arr.add(linkedMapOf<String, Any?>("id" to e.id, "state" to e.state.wire, "summary" to e.summary,
                "needs_confirm" to e.needsConfirm, "expected" to e.expected.toLong(), "cleared" to e.cleared,
                "cancelled" to e.cancelled.toLong()))
        }
        try {
            RomAtomicFile.write(f, RomJson.write(linkedMapOf<String, Any?>("version" to 1L, "entries" to arr)) + "\n")
        } catch (e: IOException) {
            // A tracker that cannot be saved only costs a repeated match later; never fail a sync for it.
        }
    }

    /** Rows for `requests` in the status file. */
    fun statusRows(): List<RomRequestStatus> = all().filter { !it.cleared }.map { RomRequestStatus(it.id, it.state.wire, it.summary) }
}

/**
 * Queue items an ignore rule took out ([RomQueue.dropIgnored]): their requests expect that many fewer, so they are
 * not reported as "no longer on the server"; a request with nothing left is done.
 */
internal fun RomRequestTracker.skipped(items: List<RomQueueItem>) {
    for ((id, n) in items.filter { it.state != RomQState.FAILED }.groupingBy { it.requestId }.eachCount()) {
        val e = get(id ?: continue) ?: continue
        if (e.state.terminal) continue
        val left = e.expected - n
        put(if (left > 0) e.copy(expected = left)
            else e.copy(state = RomReqState.DONE, summary = e.summary.substringBefore(": ") + ": skipped by an ignore rule", expected = 0))
    }
}

/** Queue items the player cancelled before they ran: each request counts them ([RomRequestProcessor.onQueue]). */
internal fun RomRequestTracker.cancelled(items: List<RomQueueItem>) {
    for ((id, n) in items.groupingBy { it.requestId }.eachCount()) addCancelled(id ?: continue, n)
}

/** What the app's planner did for a request (implemented by the Android glue / RomUi; a fake in tests). */
internal class RomHostResult(val items: Int, val bytes: Long, val error: String? = null)

/** How a `report` request ended. [error]: a few words without any address, for RETRY and FAILED. */
internal class RomReportResult private constructor(val kind: Kind, val error: String) {
    enum class Kind { SENT, OFF, RETRY, FAILED }

    companion object {
        val SENT = RomReportResult(Kind.SENT, "")
        /** Answer Debug Requests is off: nothing was sent. */
        val OFF = RomReportResult(Kind.OFF, "")
        /** Trying again later may work. */
        fun retry(error: String) = RomReportResult(Kind.RETRY, error)
        fun failed(error: String) = RomReportResult(Kind.FAILED, error)
    }
}

internal interface RomRequestHost {
    /** The server's units (from the cached index) for matching. */
    fun units(): List<RomUnit>

    /** Plans and enqueues the units (queue items carry [requestId]); [dryRun]: only count. */
    fun getUnits(unitIds: Set<String>, requestId: String, dryRun: Boolean): RomHostResult

    /** `missing` or `sync` for [system] (null = every non-off system); [dryRun]: only count. An off system is an [RomHostResult.error]. */
    fun bulk(op: String, system: String?, requestId: String, dryRun: Boolean): RomHostResult

    /** Sends this device's status, and its Debug Log with [logs], to the server; only when the player allowed it. */
    fun report(requestId: String, logs: Boolean): RomReportResult = RomReportResult.OFF

    /** The transfer queue as it is now; null: this host cannot tell, so no request is judged by it. */
    fun queueItems(): List<RomQueueItem>? = null
}

/** One pass over the request queue: what changed. [reportWaits]: a debug report could not be sent yet. */
internal class RomRefreshReport(val seen: Int, val started: Int, val error: String?, val unauthorized: Boolean = false,
                                val reportWaits: Boolean = false, val reportSent: Boolean = false,
                                /** Of [started], those that only ask for Do It. */
                                val asked: Int = 0)

/**
 * Reads this device's request queue, acts on new requests (40-app.md 7, D9) and removes finished ones with the
 * conditional PUT of 10-server.md 8. Pure: the server is a [WebDavApi], planning goes through [host], and Wi-Fi and
 * charging gates through [gate].
 */
internal class RomRequestProcessor(
    private val api: WebDavApi,
    device: String,
    private val tracker: RomRequestTracker,
    private val host: RomRequestHost,
    private val gate: () -> RomWait? = { null },
) {
    private companion object {
        const val REPORT = "report"
    }

    private val dev = RomSyncPlan.sanitizeDevice(device)
    val path: String get() = "slot-roms/_requests/$dev.json"

    private var etag: String? = null
    private var raw: Map<String, Any?>? = null
    private var requests: List<RomRequest> = emptyList()

    /** The last read found no queue file. */
    private var absent = false

    private var sentReports = 0

    /** The requests on the server as of the last read. */
    fun current(): List<RomRequest> = requests

    private fun load(conditional: Boolean): DavFailure? {
        return when (val r = api.getIfChanged(path, null, if (conditional) etag else null)) {
            is DavOk -> when (val v = r.value) {
                is DavFetched.NotModified -> null
                is DavFetched.Changed -> {
                    try {
                        val o = RomJson.obj(RomJson.parse(String(v.bytes, Charsets.UTF_8)), "requests")
                        val list = ArrayList<RomRequest>()
                        for (x in RomJson.list(o["requests"], "requests")) {
                            try { list.add(RomRequest.fromJson(x)) } catch (_: IllegalArgumentException) { /* skip a malformed entry */ }
                        }
                        raw = o
                        requests = list
                        etag = v.etag
                        absent = false
                        null
                    } catch (e: Exception) {
                        DavFailure.Protocol(200, "unreadable request file")
                    }
                }
            }
            is DavFailure.NotFound -> { raw = null; requests = emptyList(); etag = null; absent = true; null }
            is DavFailure -> r
        }
    }

    /** Reads the queue and starts every request not handled before. */
    fun refresh(): RomRefreshReport {
        val f = load(true)
        if (f != null) return RomRefreshReport(0, 0, f.javaClass.simpleName + (if (f.status > 0) " (" + f.status + ")" else ""), f is DavFailure.Unauthorized)
        // Taken before anything is handled: a request started by this refresh is never judged as an orphan by it.
        val openBefore = tracker.all().filter { it.state == RomReqState.QUEUED || it.state == RomReqState.RUNNING }.map { it.id }.toSet()
        val reportsBefore = sentReports
        val reportWaits = answerReports()
        var started = 0
        var asked = 0
        for (req in requests) {
            if (req.op == REPORT || !isOpen(req)) continue
            if (!handle(req, confirmed = false)) continue
            started++
            if (tracker.get(req.id)?.needsConfirm == true) asked++
        }
        closeGone(openBefore)
        return RomRefreshReport(requests.size, started, null, reportWaits = reportWaits, reportSent = sentReports > reportsBefore, asked = asked)
    }

    /**
     * A cancelled request ends here even when no transfer runs to move it along, and so does one whose items left the
     * queue some other way: it would stay "queued" on the PC for ever.
     */
    private fun closeGone(openBefore: Set<String>) {
        val items = host.queueItems() ?: return
        onQueue(items)
        val present = items.mapNotNullTo(HashSet()) { it.requestId }
        for (id in openBefore) {
            val e = tracker.get(id) ?: continue
            if (e.state.terminal || e.needsConfirm || e.expected <= 0 || id in present) continue
            tracker.put(e.copy(state = RomReqState.FAILED, summary = e.summary.substringBefore(": ") + ": its transfers are no longer queued on this device"))
        }
    }

    /** Not handled yet, or waiting for something other than the player. */
    private fun isOpen(req: RomRequest): Boolean {
        val e = tracker.get(req.id) ?: return true
        return e.state == RomReqState.WAITING && !e.needsConfirm
    }

    /**
     * Debug reports: the newest open one is answered (the server appends, so it is the last), whatever Wi-Fi Only and
     * Only While Charging say (about 1 MB at most). True: it could not be sent yet and waits for the next read.
     */
    private fun answerReports(): Boolean {
        val open = requests.filter { it.op == REPORT && isOpen(it) }
        val newest = open.lastOrNull() ?: return false
        val older = open.dropLast(1)
        val r = host.report(newest.id, newest.logs)
        when (r.kind) {
            RomReportResult.Kind.SENT -> {
                sentReports++
                older.forEach { set(it, RomReqState.DONE, "answered by a newer request") }
                set(newest, RomReqState.DONE, "debug report sent")
            }
            RomReportResult.Kind.OFF -> open.forEach { set(it, RomReqState.FAILED, "debug requests are off on this device") }
            RomReportResult.Kind.FAILED -> open.forEach { set(it, RomReqState.FAILED, "debug report: " + r.error) }
            RomReportResult.Kind.RETRY -> {
                // The older ones stay open: the newest answers for them once it is through.
                set(newest, RomReqState.WAITING, "debug report: " + r.error + ", trying again")
                return true
            }
        }
        return false
    }

    private fun set(req: RomRequest, state: RomReqState, summary: String, needsConfirm: Boolean = false, expected: Int = 0) {
        tracker.put(RomReqEntry(req.id, state, summary, needsConfirm, expected, tracker.get(req.id)?.cleared ?: false))
    }

    private fun describe(req: RomRequest): String = when (req.op) {
        "get" -> "get " + req.query
        "missing" -> "missing " + (req.system ?: "all systems")
        "sync" -> "sync " + (req.system ?: "")
        else -> req.op
    }.trim()

    /** True when the request now has work queued (or waits for confirmation). */
    private fun handle(req: RomRequest, confirmed: Boolean): Boolean {
        val label = describe(req)
        if (req.op != "get" && req.op != "missing" && req.op != "sync") {
            set(req, RomReqState.FAILED, "unknown request: " + req.op)
            return false
        }
        if (!req.dryRun) {
            val w = gate()
            if (w == RomWait.WIFI || w == RomWait.CHARGING) {
                set(req, RomReqState.WAITING, label + ": waiting for " + (if (w == RomWait.WIFI) "Wi-Fi" else "charging"))
                return false
            }
        }
        return when (req.op) {
            "get" -> handleGet(req, label)
            else -> handleBulk(req, label, confirmed)
        }
    }

    private fun handleGet(req: RomRequest, label: String): Boolean {
        val units = host.units()
        val systems = units.map { it.system }.distinct()
        val m = RomNames.match(units.map { it.toCandidate() }, req.query, systems)
        if (m.ids.isEmpty()) {
            set(req, RomReqState.FAILED, label + ": no match")
            return false
        }
        if (m.ids.size > 1 && !req.all) {
            val byId = units.associateBy { it.id }
            val names = m.ids.take(8).map { id -> byId[id]?.let { it.system + "/" + it.title } ?: id }
            val more = if (m.ids.size > 8) " and " + (m.ids.size - 8) + " more" else ""
            set(req, RomReqState.FAILED, label + ": ambiguous, " + m.ids.size + " matches: " + names.joinToString("; ") + more)
            return false
        }
        val res = host.getUnits(m.ids.toSet(), req.id, req.dryRun)
        return finishPlan(req, label, res)
    }

    private fun handleBulk(req: RomRequest, label: String, confirmed: Boolean): Boolean {
        if (req.op == "sync" && req.system == null) {
            set(req, RomReqState.FAILED, "sync needs a system")
            return false
        }
        if (req.dryRun) return finishPlan(req, label, host.bulk(req.op, req.system, req.id, true))
        if (!req.yes && !confirmed) {
            val p = host.bulk(req.op, req.system, req.id, true)
            if (p.error != null) { set(req, RomReqState.FAILED, label + ": " + p.error); return false }
            val who = req.from.ifEmpty { "A request" }
            val what = if (req.op == "missing") "fetch missing " + (req.system ?: "") + " games" else "sync " + req.system
            set(req, RomReqState.WAITING, "$who asked: ${what.replace("  ", " ")} (${p.items}, ${RomSyncPlan.fmt(p.bytes)})", needsConfirm = true)
            return true
        }
        return finishPlan(req, label, host.bulk(req.op, req.system, req.id, false))
    }

    private fun finishPlan(req: RomRequest, label: String, res: RomHostResult): Boolean {
        if (res.error != null) {
            set(req, RomReqState.FAILED, label + ": " + res.error)
            return false
        }
        if (req.dryRun) {
            set(req, RomReqState.DONE, "dry run, " + label + ": " + res.items + " files (" + RomSyncPlan.fmt(res.bytes) + ")")
            return false
        }
        if (res.items == 0) {
            set(req, RomReqState.DONE, label + ": nothing to fetch, already on this device")
            return false
        }
        set(req, RomReqState.QUEUED, label + ": " + res.items + (if (res.items == 1) " file" else " files"), expected = res.items)
        return true
    }

    /** "Do It" on a request that waited for confirmation. */
    fun confirm(id: String): Boolean {
        val e = tracker.get(id) ?: return false
        val req = requests.firstOrNull { it.id == id } ?: return false
        if (!e.needsConfirm) return false
        return handle(req, confirmed = true)
    }

    /** "Dismiss": the request is finished without doing anything. */
    fun dismiss(id: String) {
        val e = tracker.get(id) ?: return
        tracker.put(e.copy(state = RomReqState.DONE, summary = e.summary + " (dismissed)", needsConfirm = false))
    }

    /** Requests that wait for Do It or Dismiss. */
    fun pendingConfirmations(): List<RomReqEntry> = tracker.all().filter { it.needsConfirm && !it.state.terminal }

    /** Moves running requests along from the queue (items carry the request id). */
    fun onQueue(items: List<RomQueueItem>) {
        for (e in tracker.all()) {
            if (e.state != RomReqState.QUEUED && e.state != RomReqState.RUNNING) continue
            val mine = items.filter { it.requestId == e.id }
            val open = mine.any { it.state == RomQState.QUEUED || it.state == RomQState.RUNNING || it.state == RomQState.PAUSED }
            if (e.cancelled > 0 && !open) {
                val done = mine.count { it.state == RomQState.DONE }
                val some = if (done > 0) ", " + done + " of " + e.expected + " files done" else ""
                tracker.put(e.copy(state = RomReqState.FAILED, summary = e.summary.substringBefore(": ") + ": cancelled on the device" + some))
                continue
            }
            if (mine.isEmpty()) continue
            val failed = mine.firstOrNull { it.state == RomQState.FAILED }
            val label = e.summary.substringBefore(": ")
            when {
                open && mine.any { it.state == RomQState.RUNNING } -> if (e.state != RomReqState.RUNNING) tracker.put(e.copy(state = RomReqState.RUNNING))
                open -> Unit
                failed != null -> tracker.put(e.copy(state = RomReqState.FAILED, summary = label + ": " + mine.count { it.state == RomQState.FAILED } + " failed, " + (failed.error ?: "error")))
                mine.size < e.expected -> tracker.put(e.copy(state = RomReqState.FAILED, summary = label + ": " + (e.expected - mine.size) + " of " + e.expected + " files are no longer on the server"))
                else -> tracker.put(e.copy(state = RomReqState.DONE, summary = label + ": done, " + mine.size + (if (mine.size == 1) " file" else " files")))
            }
        }
    }

    /** A request whose queue items are all gone (dropped on 404) finishes as failed. */
    fun onItemsDropped(requestId: String, reason: String) {
        val e = tracker.get(requestId) ?: return
        if (e.state.terminal) return
        tracker.put(e.copy(state = RomReqState.FAILED, summary = e.summary.substringBefore(": ") + ": " + reason))
    }

    /**
     * Removes every finished request (done or failed) from the server file with a conditional PUT that only drops
     * entries (10-server.md 8). A stale ETag (412) re-reads and retries up to three times. Returns how many were removed.
     */
    fun clearFinished(): Int {
        if (absent) return 0 // there was no file a moment ago: no second request
        for (attempt in 0 until 3) {
            if (attempt > 0 || raw == null) { if (load(false) != null) return 0 }
            val base = raw ?: return 0
            val onServer = requests.map { it.id }.toSet()
            val finished = tracker.all().filter { it.state.terminal && !it.needsConfirm && it.id in onServer }.map { it.id }.toSet()
            if (finished.isEmpty()) return 0
            val tag = etag ?: return 0
            val kept = ArrayList<Any?>()
            for (x in RomJson.list(base["requests"], "requests")) {
                val id = (x as? Map<*, *>)?.get("id") as? String
                if (id == null || id !in finished) kept.add(x)
            }
            val out = LinkedHashMap<String, Any?>(base)
            out["requests"] = kept
            val body = (RomJson.write(out) + "\n").toByteArray(Charsets.UTF_8)
            when (val r = api.romPut(path, body, PutCondition.IfMatch(tag))) {
                is DavOk -> {
                    for (id in finished) tracker.get(id)?.let { tracker.put(it.copy(cleared = true)) }
                    requests = requests.filter { it.id !in finished }
                    raw = out
                    etag = r.value.etag
                    if (etag == null) raw = null
                    return finished.size
                }
                is DavFailure.PreconditionFailed -> { raw = null; etag = null }
                is DavFailure -> return 0
            }
        }
        return 0
    }
}
