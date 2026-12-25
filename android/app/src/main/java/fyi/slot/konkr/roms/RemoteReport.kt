package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.CloudReport
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.DavResult
import fyi.slot.konkr.saves.cloud.PutCondition
import fyi.slot.konkr.saves.cloud.Redact
import fyi.slot.konkr.saves.cloud.WebDavApi
import java.net.URLEncoder
import java.util.Locale

/*
 * The answer to a `report` request (docs/debug-log.md, docs/rom-sync-spec/10-server.md 8): the device's status as JSON
 * and its Debug Log, into `slot-saves/_logs/<device>/` on the player's own server. Pure: RemoteReportSender collects.
 *
 * Everything is masked here, right before it is sent, whatever was masked when it was written: a log may hold lines
 * from before the account was set.
 */

/**
 * Masks the password, the server's name ([secrets]: `CloudPrefs.logSecrets()`), the [user] name as a whole word, every
 * Tailscale name, IP addresses, login headers and folder URIs. A failure throws: then nothing of that text is sent.
 */
internal open class RemoteScrub(private val secrets: List<String>, user: String, host: String = "") {
    /**
     * The host too, as a word: `logSecrets()` leaves out one of three letters or less. And its first label, which is
     * the computer's own name ("mypc" of "mypc.example"): the PC may use it in a request's text.
     */
    private val words: List<Regex> = listOf(user, host, shortName(host)).filter { it.isNotBlank() }
        .flatMap { listOf(it.trim(), URLEncoder.encode(it.trim(), "UTF-8")) }.distinct()
        .sortedByDescending { it.length }
        .map { Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(it) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE) }

    open fun line(text: String): String {
        var out = Redact.logLine(text, secrets)
        if (out.contains(".ts.net", ignoreCase = true)) out = TAILNET.replace(out, Redact.MASK)
        if (out.contains("content:", ignoreCase = true)) out = FOLDER_URI.replace(out, "<uri>")
        if (out.contains(':')) out = IPV6.replace(out, Redact.MASK)
        for (w in words) out = w.replace(out, Redact.MASK)
        return out
    }

    /** Every string in [v]. The names of a map's entries are the caller's own words, or already masked. */
    fun json(v: Any?): Any? = when (v) {
        is String -> line(v)
        is Map<*, *> -> v.entries.associateTo(LinkedHashMap<String, Any?>()) { it.key.toString() to json(it.value) }
        is List<*> -> v.map { json(it) }
        else -> v
    }

    /**
     * A log file, line by line. Its last line is left out when it has no end yet (it is still being written, and half a
     * name would not be recognised), and so is the first one when only the last [MAX_LOG] bytes are taken.
     */
    fun log(bytes: ByteArray): ByteArray {
        val from = (bytes.size - MAX_LOG).coerceAtLeast(0)
        var text = String(bytes, from, bytes.size - from, Charsets.UTF_8)
        if (from > 0) text = text.substringAfter('\n', "")
        val end = text.lastIndexOf('\n')
        if (end < 0) return ByteArray(0)
        val out = StringBuilder(end + 1)
        for (l in text.substring(0, end).split('\n')) out.append(line(l)).append('\n')
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private companion object {
        /** Empty for an IP address: a bare "192" names nobody. */
        fun shortName(host: String): String = host.trim().let { h ->
            if (h.contains(':') || h.all { it.isDigit() || it == '.' }) "" else h.substringBefore('.')
        }

        /** The app keeps 512 KiB a file. */
        const val MAX_LOG = 1024 * 1024
        val TAILNET = Regex("[\\p{L}\\p{N}_.-]{1,253}\\.ts\\.net(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        val FOLDER_URI = Regex("content:(?://|%2F%2F)[^\\s\"'|,;)]*", RegexOption.IGNORE_CASE)
        /** An IPv6 address without brackets or a slash before it, which Redact leaves: eight groups, or one `::`. */
        val IPV6 = Regex("(?<![\\p{L}\\p{N}:.])(?:(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}|" +
            "(?:[0-9a-f]{1,4}:){1,7}:(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,5})?)(?![\\p{L}\\p{N}:])", RegexOption.IGNORE_CASE)
    }
}

/** What Cloud Saves has stored: known in a cold process too. */
internal class RemoteCloudStored(
    val mode: String,
    val configured: Boolean,
    val lastStatus: String,
    val lastLaunchCheck: String,
    val notes: List<String>,
    val paused: Int,
    val clockSkewMs: Long?,
)

/** ROM Sync's side. */
internal class RemoteRoms(
    val configured: Boolean,
    val live: RomLive,
    val wait: RomWait?,
    val queue: List<RomQueueItem>,
    val needsYou: List<RomNeedsYou>,
    /** By server folder. */
    val modes: Map<String, RomMode>,
    val wifiOnly: Boolean,
    val chargingOnly: Boolean,
    val lastCheckMs: Long?,
    val lastFailMs: Long?,
    val lastFailCause: RomFailCause?,
    /** -1: unknown. */
    val freeBytes: Long,
)

internal class RemoteFacts(
    val device: String,
    val nowMs: Long,
    val utcOffsetMin: Int,
    val appVersion: String,
    val model: String,
    val androidApi: Int,
    val stored: RemoteCloudStored,
    /** Null in a cold process. */
    val cloud: CloudReport?,
    val roms: RemoteRoms,
    val requests: List<RomRequestStatus>,
)

internal object RemoteReport {
    const val STATUS = "status.json"
    const val MAX_ITEMS = 50
    const val MAX_FAILED = 20
    const val MAX_NEEDS_YOU = 100
    const val MAX_WAITING = 100

    fun dir(device: String): String = "slot-saves/_logs/" + RomSyncPlan.sanitizeDevice(device)

    private fun low(e: Enum<*>?): String? = e?.name?.lowercase(Locale.ROOT)

    private fun obj(vararg p: Pair<String, Any?>): LinkedHashMap<String, Any?> = linkedMapOf(*p)

    private fun cloud(s: RemoteCloudStored, c: CloudReport?): Map<String, Any?> = obj(
        "known" to (c != null),
        "mode" to s.mode.lowercase(Locale.ROOT),
        "configured" to s.configured,
        "icon" to low(c?.icon),
        "why" to c?.why,
        "trouble" to low(c?.trouble),
        "running" to c?.running,
        "by_itself" to c?.byItself,
        "unsent" to c?.unsent,
        "not_sent" to c?.notSent,
        "late" to c?.late,
        "waiting" to c?.waiting.orEmpty().take(MAX_WAITING).map { obj("kind" to it.kind, "game" to it.game, "why" to it.why) },
        "wanted" to c?.wanted.orEmpty().take(MAX_WAITING).map { obj("game" to it.title, "why" to it.why, "soon" to it.soon) },
        "last_status" to s.lastStatus,
        "last_launch_check" to s.lastLaunchCheck,
        "notes" to s.notes,
        "paused" to s.paused,
        "clock_skew_ms" to s.clockSkewMs,
    )

    private fun roms(r: RemoteRoms, scrub: RemoteScrub): Map<String, Any?> {
        val open = r.queue.filter { it.state != RomQState.DONE && it.state != RomQState.FAILED }
        val failed = r.queue.filter { it.state == RomQState.FAILED }
        val path = r.live.path
        return obj(
            "configured" to r.configured,
            "state" to r.live.state.wire,
            // An idle queue says nothing about a check that failed.
            "reason" to (r.live.reason ?: r.lastFailCause?.takeIf { r.lastFailMs != null }?.let { "the last check failed: " + it.text }),
            "wait" to low(r.wait),
            "current" to if (path == null) null else obj("path" to path, "op" to r.live.op,
                "bytes_done" to r.live.done, "bytes_total" to r.live.total),
            "queue" to obj("open" to open.size, "failed" to failed.size),
            // The target is a folder address on the device: left out.
            "items" to (open.take(MAX_ITEMS) + failed.takeLast(MAX_FAILED)).map {
                obj("path" to it.path, "op" to it.op, "state" to it.state.wire, "error" to it.error)
            },
            "needs_you" to r.needsYou.take(MAX_NEEDS_YOU).map { obj("path" to it.path, "reason" to it.reason) },
            "modes" to r.modes.entries.associateTo(LinkedHashMap<String, Any?>()) { scrub.line(it.key) to RomUiText.modeWire(it.value) },
            "wifi_only" to r.wifiOnly,
            "charging_only" to r.chargingOnly,
            "last_check" to r.lastCheckMs?.let { RomTime.iso(it) },
            "last_fail" to r.lastFailMs?.let { RomTime.iso(it) },
            "free_bytes" to r.freeBytes,
        )
    }

    /** `status.json`, version 1. [logs]: what was uploaded, by name. Masked value by value, then written. */
    fun status(f: RemoteFacts, requestId: String, logs: List<Pair<String, Int>>, scrub: RemoteScrub): String {
        val body = obj(
            "version" to 1,
            "request_id" to null,
            "device" to RomSyncPlan.sanitizeDevice(f.device),
            "generated" to RomTime.iso(f.nowMs),
            "utc_offset_min" to f.utcOffsetMin,
            "app_version" to f.appVersion,
            "model" to f.model,
            "android_api" to f.androidApi,
            "cloud" to cloud(f.stored, f.cloud),
            "roms" to roms(f.roms, scrub),
            "requests" to f.requests.map { obj("id" to it.id, "state" to it.state, "summary" to it.summary) },
            "logs" to logs.map { (name, bytes) -> obj("name" to name, "bytes" to bytes) },
        )
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in body) out[k] = scrub.json(v)
        // The server's own word, given back unchanged: the PC compares it.
        out["request_id"] = requestId
        return RomJson.write(out) + "\n"
    }

    /**
     * Masks and uploads: [logs] (name and content) first, `status.json` last, so that its request id says that the
     * answer is complete. Logs that cannot be masked are left out; a status that cannot be is a failure.
     */
    fun send(api: WebDavApi, f: RemoteFacts, requestId: String, logs: List<Pair<String, ByteArray>>, scrub: RemoteScrub): RomReportResult {
        val clean: List<Pair<String, ByteArray>> = try {
            logs.map { (name, bytes) -> name to scrub.log(bytes) }
        } catch (e: Throwable) { // no memory for it is no reason to fail either
            emptyList()
        }
        val status = try {
            status(f, requestId, clean.map { (name, bytes) -> name to bytes.size }, scrub).toByteArray(Charsets.UTF_8)
        } catch (e: Exception) {
            return RomReportResult.failed("it could not be masked")
        }
        val dir = dir(f.device)
        val made = api.mkdirs(dir)
        if (made is DavFailure) return ended(made)
        for ((name, bytes) in clean + (STATUS to status)) {
            val r = put(api, "$dir/$name", bytes)
            if (r is DavFailure) return ended(r)
        }
        return RomReportResult.SENT
    }

    /** Replaces exactly what is there (the server wants a precondition); one more look when it changed in between. */
    private fun put(api: WebDavApi, path: String, bytes: ByteArray): DavResult<*> {
        var r = putOnce(api, path, bytes)
        if (r is DavFailure.PreconditionFailed) r = putOnce(api, path, bytes)
        return r
    }

    private fun putOnce(api: WebDavApi, path: String, bytes: ByteArray): DavResult<*> {
        val condition = when (val s = api.stat(path)) {
            is DavOk -> PutCondition.IfMatch(s.value.etag ?: return DavFailure.Refused("no ETag"))
            is DavFailure.NotFound -> PutCondition.CreateOnly
            is DavFailure -> return s
        }
        return api.romPut(path, bytes, condition)
    }

    /** Only the kind of the failure: its detail may name the server, and this ends up in the status file. */
    private fun ended(f: DavFailure): RomReportResult = when {
        f is DavFailure.Network -> RomReportResult.retry("the server isn't answering")
        f is DavFailure.PreconditionFailed -> RomReportResult.retry("something else is writing it")
        f.status in 500..599 -> RomReportResult.retry("the server sent an error (" + f.status + ")")
        f.status > 0 -> RomReportResult.failed("the server refused it (" + f.status + ")")
        else -> RomReportResult.failed("it could not be sent (" + f.javaClass.simpleName + ")")
    }
}
