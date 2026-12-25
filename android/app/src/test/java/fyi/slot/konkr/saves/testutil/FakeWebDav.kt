package fyi.slot.konkr.saves.testutil

import fyi.slot.konkr.saves.cloud.DavEntry
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavFile
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.DavPutResult
import fyi.slot.konkr.saves.cloud.DavQuota
import fyi.slot.konkr.saves.cloud.DavResult
import fyi.slot.konkr.saves.cloud.DavServerInfo
import fyi.slot.konkr.saves.cloud.DavTimeouts
import fyi.slot.konkr.saves.cloud.PutCondition
import fyi.slot.konkr.saves.cloud.WebDavApi
import fyi.slot.konkr.saves.sha256Hex
import java.util.TreeMap
import java.util.TreeSet

/**
 * An in-memory WebDAV server behind [WebDavApi], for the sync tests.
 *
 *  - Files have bytes, an ETag and an mtime ([now] at write time, or what [seed] says).
 *    [etagStyle] chooses opaque ETags (`"e<n>"`, the engine must GET to learn the content),
 *    the save server's `"sha256-<hex>"`, or none at all.
 *  - Every call is logged in [requests] as "METHOD path" (plus " [launch]" when made through
 *    a [withTimeouts] view with the launch-check limits, and the PUT condition).
 *  - Failure injection: [networkDown] fails every call with DavFailure.Network; [fail] can fail
 *    any single call; [beforePut] runs just before a PUT is applied (to simulate another device
 *    writing in between).
 *  - Safety checks: the WebDavApi offers no DELETE or MOVE at all, and this fake records a
 *    [violations] entry for anything that could still lose data: a PUT that replaces a
 *    non-empty save outside `_versions/` and `_devices/` without an identical copy already in
 *    `_versions/`, a COPY with Overwrite: T, and an unconditional PUT of a save. Call
 *    [assertSafe] at the end of every test.
 */
internal class FakeWebDav private constructor(
    private val state: State,
    private val label: String,
) : WebDavApi {
    enum class EtagStyle { OPAQUE, SHA256, NONE }

    class Node(val bytes: ByteArray, val etag: String?, val mtime: Long)

    private class State(var now: Long, val etagStyle: EtagStyle) {
        val files = TreeMap<String, Node>()
        val dirs = TreeSet<String>().also { it.add("") }
        val requests = ArrayList<String>()
        val violations = ArrayList<String>()
        var counter = 0
        var networkDown = false
        var fail: (method: String, path: String) -> DavFailure? = { _, _ -> null }
        var lost: (method: String, path: String) -> DavFailure? = { _, _ -> null }
        var beforePut: (path: String) -> Unit = {}
        var honourPreconditions = true
        val timeoutsSeen = ArrayList<DavTimeouts>()
        var serverDate: Long = 0L
        var mangle: (path: String, bytes: ByteArray) -> ByteArray = { _, b -> b }
        var corruptGet: (path: String, bytes: ByteArray) -> ByteArray = { _, b -> b }
        var quota: DavQuota? = null
    }

    constructor(now: Long = 1_000L, etagStyle: EtagStyle = EtagStyle.OPAQUE) : this(State(now, etagStyle), "")

    // -- test controls -----------------------------------------------------------------------

    var now: Long
        get() = state.now
        set(value) { state.now = value }

    var networkDown: Boolean
        get() = state.networkDown
        set(value) { state.networkDown = value }

    var fail: (method: String, path: String) -> DavFailure?
        get() = state.fail
        set(value) { state.fail = value }

    /** As [fail], but after the server has done a PUT or a COPY: the work stands and only its reply is lost. */
    var lost: (method: String, path: String) -> DavFailure?
        get() = state.lost
        set(value) { state.lost = value }

    var beforePut: (path: String) -> Unit
        get() = state.beforePut
        set(value) { state.beforePut = value }

    /** False: If-None-Match / If-Match are ignored (a sloppy server): every PUT just overwrites. */
    var honourPreconditions: Boolean
        get() = state.honourPreconditions
        set(value) { state.honourPreconditions = value }

    /** The `Date` OPTIONS reports (epoch ms; 0 = no Date header). */
    var serverDate: Long
        get() = state.serverDate
        set(value) { state.serverDate = value }

    /** What the server really stores for a PUT (a broken server or disk): identity by default. */
    var mangle: (path: String, bytes: ByteArray) -> ByteArray
        get() = state.mangle
        set(value) { state.mangle = value }

    /** What a GET hands back (a transfer damaged on the way): identity by default; the ETag is unchanged. */
    var corruptGet: (path: String, bytes: ByteArray) -> ByteArray
        get() = state.corruptGet
        set(value) { state.corruptGet = value }

    /** RFC 4331 quota; null = "not supported" (the interface default, like rclone). */
    var quotaReport: DavQuota?
        get() = state.quota
        set(value) { state.quota = value }

    val requests: List<String> get() = state.requests
    val violations: List<String> get() = state.violations

    /** The time limits passed to [withTimeouts], in order. */
    val timeoutsSeen: List<DavTimeouts> get() = state.timeoutsSeen

    /** Methods of [requests] ("PROPFIND", "PUT", ...). */
    fun methods(): List<String> = state.requests.map { it.substringBefore(' ') }

    fun clearLog() = state.requests.clear()

    /** Puts a file without logging it, creating its parent collections. */
    fun seed(path: String, bytes: ByteArray, mtime: Long = state.now) {
        val p = norm(path)
        addParents(p)
        state.files[p] = Node(bytes.copyOf(), newEtag(bytes), mtime)
    }

    fun bytes(path: String): ByteArray? = state.files[norm(path)]?.bytes?.copyOf()
    fun text(path: String): String? = bytes(path)?.let { String(it) }
    fun etag(path: String): String? = state.files[norm(path)]?.etag
    fun exists(path: String): Boolean = state.files.containsKey(norm(path))
    fun paths(): List<String> = state.files.keys.toList()
    fun paths(prefix: String): List<String> = state.files.keys.filter { it.startsWith(prefix) }

    /** No DELETE/MOVE was possible, and none of the data-losing patterns happened. */
    fun assertSafe() {
        val destructive = state.requests.filter { it.startsWith("DELETE") || it.startsWith("MOVE") }
        check(destructive.isEmpty()) { "destructive requests: $destructive" }
        check(state.violations.isEmpty()) { "violations: ${state.violations}" }
    }

    // -- WebDavApi ---------------------------------------------------------------------------

    override fun options(): DavResult<DavServerInfo> {
        gate("OPTIONS", "")?.let { return it }
        return DavOk(DavServerInfo("1, 2", setOf("OPTIONS", "PROPFIND", "GET", "HEAD", "PUT", "MKCOL", "COPY"), state.serverDate))
    }

    override fun quota(): DavResult<DavQuota> {
        gate("QUOTA", "")?.let { return it }
        return state.quota?.let { DavOk(it) } ?: DavFailure.Refused("quota is not supported by this client")
    }

    override fun propfind(path: String, depth: Int): DavResult<List<DavEntry>> {
        val p = safe(path) ?: return refused(path)
        gate("PROPFIND", "$p depth=$depth")?.let { return it }
        if (depth != 0 && depth != 1) return DavFailure.Refused("depth $depth")
        state.files[p]?.let { return DavOk(listOf(entry(p, it))) }
        if (p !in state.dirs) return DavFailure.NotFound(p)
        val out = arrayListOf(DavEntry(p, true, -1, null, 0))
        if (depth == 1) {
            val prefix = if (p.isEmpty()) "" else "$p/"
            for (d in state.dirs) {
                if (d.startsWith(prefix) && d != p && !d.substring(prefix.length).contains('/')) {
                    out.add(DavEntry(d, true, -1, null, 0))
                }
            }
            for ((f, node) in state.files) {
                if (f.startsWith(prefix) && !f.substring(prefix.length).contains('/')) out.add(entry(f, node))
            }
        }
        return DavOk(out)
    }

    override fun stat(path: String): DavResult<DavEntry> {
        val p = safe(path) ?: return refused(path)
        gate("STAT", p)?.let { return it }
        state.files[p]?.let { return DavOk(entry(p, it)) }
        if (p in state.dirs) return DavOk(DavEntry(p, true, -1, null, 0))
        return DavFailure.NotFound(p)
    }

    override fun head(path: String): DavResult<DavEntry> {
        val p = safe(path) ?: return refused(path)
        gate("HEAD", p)?.let { return it }
        state.files[p]?.let { return DavOk(entry(p, it)) }
        if (p in state.dirs) return DavFailure.NotAllowed(p)
        return DavFailure.NotFound(p)
    }

    override fun get(path: String, maxBytes: Int): DavResult<DavFile> {
        val p = safe(path) ?: return refused(path)
        gate("GET", p)?.let { return it }
        val node = state.files[p] ?: return if (p in state.dirs) DavFailure.NotAllowed(p) else DavFailure.NotFound(p)
        if (node.bytes.size > maxBytes) return DavFailure.TooLarge(0, "over $maxBytes")
        return DavOk(DavFile(state.corruptGet(p, node.bytes.copyOf()), node.etag, node.mtime))
    }

    override fun put(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> {
        val p = safe(path) ?: return refused(path)
        val cond = when (condition) {
            PutCondition.Unconditional -> "unconditional"
            PutCondition.CreateOnly -> "create-only"
            is PutCondition.IfMatch -> "if-match ${condition.etag}"
        }
        gate("PUT", "$p $cond")?.let { return it }
        state.beforePut(p)
        if (p in state.dirs) return DavFailure.NotAllowed(p)
        if (parent(p) !in state.dirs) return DavFailure.Conflict("no parent for $p")
        val old = state.files[p]
        when (condition) {
            PutCondition.Unconditional -> if (isSave(p)) {
                // Like tools/save-server: no write without a condition under slot-saves/ outside _devices/.
                state.violations.add("unconditional PUT of a save: $p")
                return DavFailure.Unexpected(428, "HTTP 428 Precondition Required")
            }
            PutCondition.CreateOnly -> if (old != null && state.honourPreconditions) return DavFailure.PreconditionFailed(p)
            is PutCondition.IfMatch ->
                if (state.honourPreconditions && (old == null || old.etag != condition.etag)) return DavFailure.PreconditionFailed(p)
        }
        if (old != null && old.bytes.isNotEmpty() && isSave(p)) {
            val kept = state.files.any { (f, n) -> f.startsWith(VERSIONS_PREFIX) && n.bytes.contentEquals(old.bytes) }
            if (!kept) state.violations.add("PUT replaced $p without a copy in _versions")
        }
        val stored = state.mangle(p, bytes.copyOf())
        val node = Node(stored, newEtag(stored), state.now)
        state.files[p] = node
        return state.lost("PUT", p) ?: DavOk(DavPutResult(node.etag, created = old == null))
    }

    override fun mkcol(path: String): DavResult<Unit> {
        val p = safe(path) ?: return refused(path)
        gate("MKCOL", p)?.let { return it }
        if (p in state.dirs || state.files.containsKey(p)) return DavFailure.NotAllowed(p)
        if (parent(p) !in state.dirs) return DavFailure.Conflict(p)
        state.dirs.add(p)
        return DavOk(Unit)
    }

    override fun mkdirs(path: String): DavResult<Unit> {
        val p = safe(path) ?: return refused(path)
        if (p.isEmpty()) return DavOk(Unit)
        val parts = p.split('/')
        for (i in parts.indices) {
            val sub = parts.subList(0, i + 1).joinToString("/")
            when (val r = mkcol(sub)) {
                is DavOk -> {}
                is DavFailure.NotAllowed -> if (state.files.containsKey(sub)) return DavFailure.Conflict(sub)
                is DavFailure -> return r
            }
        }
        return DavOk(Unit)
    }

    override fun copy(from: String, to: String, overwrite: Boolean): DavResult<Unit> {
        val f = safe(from) ?: return refused(from)
        val t = safe(to) ?: return refused(to)
        gate("COPY", "$f -> $t${if (overwrite) " overwrite" else ""}")?.let { return it }
        if (overwrite) state.violations.add("COPY with Overwrite: T to $t")
        val node = state.files[f] ?: return DavFailure.NotFound(f)
        if (parent(t) !in state.dirs) return DavFailure.Conflict(t)
        if (state.files.containsKey(t) && !overwrite) return DavFailure.PreconditionFailed(t)
        state.files[t] = Node(node.bytes.copyOf(), newEtag(node.bytes), node.mtime)
        return state.lost("COPY", f) ?: DavOk(Unit)
    }

    override fun withTimeouts(timeouts: DavTimeouts): WebDavApi {
        state.timeoutsSeen.add(timeouts)
        return FakeWebDav(state, if (timeouts.totalMillis in 1..2_000L && timeouts.connectMillis <= 2_000) " [launch]" else " [custom]")
    }

    // -- internals ---------------------------------------------------------------------------

    private fun gate(method: String, detail: String): DavFailure? {
        state.requests.add("$method $detail$label")
        if (state.networkDown) return DavFailure.Network("network down")
        return state.fail(method, detail.substringBefore(' '))
    }

    private fun entry(path: String, node: Node) = DavEntry(path, false, node.bytes.size.toLong(), node.etag, node.mtime)

    private fun newEtag(bytes: ByteArray): String? = when (state.etagStyle) {
        EtagStyle.OPAQUE -> "\"e${++state.counter}\""
        EtagStyle.SHA256 -> "\"sha256-${sha256Hex(bytes)}\""
        EtagStyle.NONE -> null
    }

    private fun addParents(path: String) {
        var slash = path.lastIndexOf('/')
        while (slash > 0) {
            state.dirs.add(path.substring(0, slash))
            slash = path.lastIndexOf('/', slash - 1)
        }
    }

    private fun parent(path: String): String = path.substringBeforeLast('/', "")

    private fun isSave(path: String): Boolean =
        path.startsWith("slot-saves/") && !path.startsWith(VERSIONS_PREFIX) && !path.startsWith("slot-saves/_devices/")

    private fun refused(path: String) = DavFailure.Refused("unsafe path $path").also {
        state.requests.add("REFUSED $path$label")
    }

    companion object {
        private const val VERSIONS_PREFIX = "slot-saves/_versions/"

        /** WebDavApi's path rules: trims slashes; refuses ".", "..", empty segments, backslash, controls. */
        fun safe(path: String): String? {
            val p = path.trim('/')
            if (p.isEmpty()) return p
            if (p.any { it == '\\' || it.isISOControl() }) return null
            if (p.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
            return p
        }

        private fun norm(path: String): String = requireNotNull(safe(path)) { "unsafe path $path" }
    }
}
