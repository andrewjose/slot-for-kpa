package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavChunkResult
import fyi.slot.konkr.saves.cloud.DavEntry
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavFetched
import fyi.slot.konkr.saves.cloud.DavFile
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.DavPutResult
import fyi.slot.konkr.saves.cloud.DavRangeResult
import fyi.slot.konkr.saves.cloud.DavRangeStart
import fyi.slot.konkr.saves.cloud.DavResult
import fyi.slot.konkr.saves.cloud.DavServerInfo
import fyi.slot.konkr.saves.cloud.DavSink
import fyi.slot.konkr.saves.cloud.DavTimeouts
import fyi.slot.konkr.saves.cloud.DavUploadOffset
import fyi.slot.konkr.saves.cloud.PutCondition
import fyi.slot.konkr.saves.cloud.WebDavApi
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Deterministic test data. */
internal fun romBytes(n: Int, seed: Int = 7): ByteArray {
    val b = ByteArray(n)
    var x = seed
    for (i in 0 until n) { x = x * 1103515245 + 12345; b[i] = (x ushr 16).toByte() }
    return b
}

internal fun romHash(b: ByteArray): String = RomHash.contentHash(BytesRomSource(b))

/** An in-memory ROM server speaking the [WebDavApi] ROM calls (no HTTP). */
internal class FakeDav : WebDavApi {
    class Stored(var bytes: ByteArray, var etag: String)
    class Put(val path: String, val bytes: ByteArray, val condition: PutCondition)
    class RangeCall(val path: String, val offset: Long, val ifRange: String?)

    val files = HashMap<String, Stored>()
    val calls = ArrayList<String>()
    val rangeCalls = ArrayList<RangeCall>()
    val puts = ArrayList<Put>()
    val mkdirsCalls = ArrayList<String>()
    val chunks = ArrayList<Triple<String, Long, Int>>()
    val chunkHashes = ArrayList<String?>()
    val held = HashMap<String, ByteArrayOutputStream>()
    var piece = 256 * 1024
    private var ver = 1

    /** Scripted answers for the next getRange calls (null entry = behave normally). */
    val rangeScript = ArrayList<DavResult<DavRangeResult>?>()

    /** Cut the next getRange after this many bytes with a network error (-1 = off). */
    var dropAfter = -1L

    /** Scripted answers for the next uploadChunk calls. */
    val chunkScript = ArrayList<DavResult<DavChunkResult>?>()
    var offsetScript = ArrayList<DavResult<DavUploadOffset>?>()
    var failPut: DavFailure? = null
    var failMkdirs: DavFailure? = null

    /** When true, ETags look like the ROM server's (`"sha256-<hex>"`), so they prove the content hash. */
    var hashEtags = false
    val heads = ArrayList<String>()
    var headScript = ArrayList<DavResult<DavEntry>?>()

    fun setFile(path: String, bytes: ByteArray) {
        val tag = if (hashEtags) "\"" + romHash(bytes).replace(':', '-') + "\"" else "\"e-" + (ver++) + "\""
        files[path] = Stored(bytes, tag)
    }

    fun etagOf(path: String): String? = files[path]?.etag

    // ---- the abstract part of WebDavApi (unused by ROM Sync) ----
    override fun options(): DavResult<DavServerInfo> = DavFailure.Refused("fake")
    override fun propfind(path: String, depth: Int): DavResult<List<DavEntry>> = DavFailure.Refused("fake")
    override fun stat(path: String): DavResult<DavEntry> = DavFailure.Refused("fake")
    override fun head(path: String): DavResult<DavEntry> {
        calls.add("head $path")
        heads.add(path)
        if (headScript.isNotEmpty()) {
            val s = headScript.removeAt(0)
            if (s != null) return s
        }
        val f = files[path] ?: return DavFailure.NotFound("none")
        return DavOk(DavEntry(path, false, f.bytes.size.toLong(), f.etag, 0L))
    }
    override fun get(path: String, maxBytes: Int): DavResult<DavFile> = DavFailure.Refused("fake")
    override fun put(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> = DavFailure.Refused("fake")
    override fun mkcol(path: String): DavResult<Unit> = DavFailure.Refused("fake")
    override fun copy(from: String, to: String, overwrite: Boolean): DavResult<Unit> = DavFailure.Refused("fake")
    override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this

    override fun mkdirs(path: String): DavResult<Unit> {
        calls.add("mkdirs $path")
        mkdirsCalls.add(path)
        return failMkdirs ?: DavOk(Unit)
    }

    override fun getRange(path: String, offset: Long, ifRange: String?, maxBytes: Long, sink: DavSink): DavResult<DavRangeResult> {
        calls.add("getRange $path $offset")
        rangeCalls.add(RangeCall(path, offset, ifRange))
        if (rangeScript.isNotEmpty()) {
            val s = rangeScript.removeAt(0)
            if (s != null) return s
        }
        val f = files[path] ?: return DavFailure.NotFound("no such file")
        val total = f.bytes.size.toLong()
        if (offset > total) return DavFailure.Unexpected(416, "range not satisfiable")
        val restart = offset > 0 && ifRange != null && ifRange != f.etag
        val from = if (restart || offset == 0L) 0L else offset
        sink.begin(DavRangeStart(restart, from, total, f.etag, 0L))
        var pos = from.toInt()
        var sent = 0L
        try {
            while (pos < f.bytes.size) {
                val n = minOf(piece, f.bytes.size - pos)
                sink.write(f.bytes, pos, n)
                pos += n
                sent += n
                if (dropAfter in 0..sent) { dropAfter = -1; return DavFailure.Network("connection reset") }
            }
        } catch (e: IOException) {
            return DavFailure.Refused("cannot write the download: " + e.javaClass.simpleName)
        }
        return DavOk(DavRangeResult(restart, from, sent, total, f.etag, 0L))
    }

    override fun uploadOffset(path: String, uploadId: String): DavResult<DavUploadOffset> {
        calls.add("uploadOffset $path")
        if (offsetScript.isNotEmpty()) {
            val s = offsetScript.removeAt(0)
            if (s != null) return s
        }
        if (files.containsKey(path)) return DavFailure.PreconditionFailed("exists")
        return DavOk(DavUploadOffset((held[uploadId]?.size() ?: 0).toLong(), 0L))
    }

    override fun uploadChunk(path: String, uploadId: String, first: Long, bytes: ByteArray, total: Long, hash: String?): DavResult<DavChunkResult> {
        calls.add("uploadChunk $path $first")
        chunks.add(Triple(path, first, bytes.size))
        chunkHashes.add(hash)
        if (chunkScript.isNotEmpty()) {
            val s = chunkScript.removeAt(0)
            if (s != null) return s
        }
        if (files.containsKey(path)) return DavFailure.PreconditionFailed("exists")
        val h = held.getOrPut(uploadId) { ByteArrayOutputStream() }
        if (h.size().toLong() != first) return DavFailure.OffsetMismatch(h.size().toLong(), "offset")
        h.write(bytes)
        if (first + bytes.size >= total) {
            val all = h.toByteArray()
            if (hash != null && hash != romHash(all)) { held.remove(uploadId); return DavFailure.HashMismatch("hash") }
            setFile(path, all)
            held.remove(uploadId)
            return DavOk(DavChunkResult(total, true, files[path]!!.etag))
        }
        return DavOk(DavChunkResult(h.size().toLong(), false, null))
    }

    override fun romPut(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> {
        calls.add("romPut $path")
        puts.add(Put(path, bytes, condition))
        failPut?.let { return it }
        val cur = files[path]
        when (condition) {
            is PutCondition.IfMatch -> if (cur == null || cur.etag != condition.etag) return DavFailure.PreconditionFailed("stale")
            is PutCondition.CreateOnly -> if (cur != null) return DavFailure.PreconditionFailed("exists")
            is PutCondition.Unconditional -> {}
        }
        setFile(path, bytes)
        return DavOk(DavPutResult(files[path]!!.etag, cur == null))
    }

    override fun getIfChanged(path: String, query: String?, ifNoneMatch: String?, maxBytes: Int): DavResult<DavFetched> {
        calls.add("getIfChanged $path")
        val f = files[path] ?: return DavFailure.NotFound("none")
        if (ifNoneMatch != null && ifNoneMatch == f.etag) return DavOk(DavFetched.NotModified)
        return DavOk(DavFetched.Changed(f.bytes, f.etag, 0L))
    }
}

/** A RomFiles wrapper that reports a fixed amount of free space. */
internal class SpaceFiles(private val inner: RomFiles, private val free: Long) : RomFiles {
    override fun sinkFor(target: String): LocalSink {
        val s = inner.sinkFor(target)
        return object : LocalSink by s {
            override fun freeBytes(): Long = free
        }
    }
}

internal fun qItem(path: String, target: String, size: Long, hash: String?, etag: String?, op: String = "get", id: String = "", request: String? = null) =
    RomQueueItem(id, op, path, null, size, etag, hash, target, requestId = request)

internal class RecordingListener : RomTransferListener {
    val states = ArrayList<RomRunState>()
    val done = ArrayList<String>()
    val failed = ArrayList<Pair<String, String>>()
    val dropped = ArrayList<Pair<String, String>>()
    val replan = ArrayList<String>()
    override fun onState(state: RomRunState, reason: String?) { states.add(state) }
    override fun onItemDone(item: RomQueueItem) { done.add(item.path) }
    override fun onItemFailed(item: RomQueueItem, error: String) { failed.add(item.path to error) }
    override fun onItemDropped(item: RomQueueItem, reason: String) { dropped.add(item.path to reason) }
    override fun onReplan(item: RomQueueItem) { replan.add(item.path) }
}
