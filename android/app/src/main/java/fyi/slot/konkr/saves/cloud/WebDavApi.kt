package fyi.slot.konkr.saves.cloud

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/*
 * The WebDAV calls cloud save sync needs, and nothing more (task G, WG1).
 *
 * WG2's sync engine codes against this interface only; WebDavClient (over MiniHttp) is the
 * real implementation and tests use an in-memory fake. Frozen once committed: later work may
 * add members, never change or remove one.
 *
 * There is deliberately NO delete and NO move: the design never propagates deletes, so the
 * client cannot remove anything on the server even through a bug. COPY with Overwrite: F is
 * how an old remote copy is kept in `_versions/` before it is replaced.
 *
 * Paths: relative to the configured server URL, "/"-joined and NOT percent-encoded, for example
 * "slot-saves/GBA/Game [1a2b3c4d].srm". The client encodes each segment. A leading "/" is
 * ignored; a trailing "/" only makes PROPFIND/stat depth 0 use the collection URL form ("dir/"). Segments "." and "..", a backslash and control characters are refused on the
 * client ([DavFailure.Refused]) before anything is sent.
 */

/** Largest response body read by default (4 MiB). Saves are capped at 2 MiB. */
internal const val DAV_MAX_BODY: Int = 4 * 1024 * 1024

internal interface WebDavApi {
    /** OPTIONS on the configured root: a cheap "can I reach and log in to the server" check. */
    fun options(): DavResult<DavServerInfo>

    /**
     * PROPFIND with Depth [depth] (0 or 1; anything else is refused). The result includes the
     * requested resource itself (its [DavEntry.path] equals [path] without slashes) followed by,
     * for depth 1 on a collection, its direct children. Entries whose href lies outside the
     * configured root, or that fail the path checks, are dropped. 404 -> [DavFailure.NotFound].
     */
    fun propfind(path: String, depth: Int): DavResult<List<DavEntry>>

    /** PROPFIND depth 0 reduced to the one entry for [path] (works for files and collections). */
    fun stat(path: String): DavResult<DavEntry>

    /** HEAD on a file: size, etag and mtime from the response headers. A collection gives 405. */
    fun head(path: String): DavResult<DavEntry>

    /** GET a file. A body larger than [maxBytes] is not read: [DavFailure.TooLarge]. */
    fun get(path: String, maxBytes: Int = DAV_MAX_BODY): DavResult<DavFile>

    /**
     * PUT [bytes] at [path] under [condition]. A failed precondition (the remote changed since
     * the etag was read, or the file exists for [PutCondition.CreateOnly]) is
     * [DavFailure.PreconditionFailed]; the caller re-plans. A missing parent collection is
     * [DavFailure.Conflict] (409).
     */
    fun put(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult>

    /** MKCOL one collection. Already exists -> [DavFailure.NotAllowed] (405); missing parent -> 409. */
    fun mkcol(path: String): DavResult<Unit>

    /** MKCOL every collection along [path] (like `mkdir -p`). An existing one (405) is fine. */
    fun mkdirs(path: String): DavResult<Unit>

    /**
     * COPY [from] to [to] (Destination is sent as an absolute URL). With [overwrite] false
     * (Overwrite: F) an existing destination is [DavFailure.PreconditionFailed] and is left alone.
     * A missing destination parent is [DavFailure.Conflict].
     */
    fun copy(from: String, to: String, overwrite: Boolean = false): DavResult<Unit>

    /** The same server and credentials with other time limits (the launch check uses [DavTimeouts.LAUNCH_CHECK]). */
    fun withTimeouts(timeouts: DavTimeouts): WebDavApi

    /**
     * GET a file straight into [dest] (3.0.18, save states: bodies far over [DAV_MAX_BODY]). At
     * most [maxBytes] are accepted ([DavFailure.TooLarge] otherwise). On any failure [dest] is
     * left deleted. The result describes what was downloaded: its size, ETag and Last-Modified.
     *
     * This default buffers through [get] (fakes, and clients that cannot stream);
     * [WebDavClient] overrides it and streams through [MiniHttp] in 64 KiB pieces.
     */
    fun getToFile(path: String, dest: File, maxBytes: Long): DavResult<DavEntry> {
        val cap = minOf(maxBytes, Int.MAX_VALUE.toLong() - 16).toInt()
        return when (val r = get(path, cap)) {
            is DavOk -> try {
                dest.writeBytes(r.value.bytes)
                DavOk(DavEntry(path.trim('/'), false, r.value.bytes.size.toLong(), r.value.etag, r.value.mtime))
            } catch (e: java.io.IOException) {
                dest.delete()
                DavFailure.Network("cannot write the download: ${e.javaClass.simpleName}")
            }
            is DavFailure -> {
                dest.delete()
                r
            }
        }
    }

    /**
     * PUT the contents of [src] at [path] under [condition] (3.0.18, save states). Same results
     * as [put]. This default reads the file into memory and calls [put] (so it is capped like
     * [put]); [WebDavClient] overrides it and streams the file.
     */
    fun putFile(path: String, src: File, condition: PutCondition): DavResult<DavPutResult> {
        if (src.length() > Int.MAX_VALUE - 16) return DavFailure.TooLarge(0, "file too large")
        val bytes = try {
            src.readBytes()
        } catch (e: java.io.IOException) {
            return DavFailure.Refused("cannot read the upload: ${e.javaClass.simpleName}")
        }
        return put(path, bytes, condition)
    }

    /**
     * PROPFIND Depth 0 on the configured root asking for the RFC 4331 properties
     * `quota-used-bytes` and `quota-available-bytes` (3.0.18; tools/save-server answers them,
     * fixture 10b). A property the server did not report is null in [DavQuota]. This default
     * (fakes, other clients) is [DavFailure.Refused]: "not supported", nothing sent.
     */
    fun quota(): DavResult<DavQuota> = DavFailure.Refused("quota is not supported by this client")

    // ---------------------------------------------------------------------------------------------
    // ROM Sync additions (WP-9). Every member below has a default that sends nothing, so fakes and
    // older clients keep compiling; [WebDavClient] overrides them. They speak the protocol of
    // docs/rom-sync-spec/10-server.md sections 5, 6, 7 and 8. Their failures use the ROM mapping
    // (428, 422, 507 and 409 with Slot-Upload-Offset have their own [DavFailure] cases); the calls
    // above keep their old mapping.
    // ---------------------------------------------------------------------------------------------

    /**
     * GET [path] from byte [offset] on (Range: bytes=offset-, with If-Range: [ifRange] when given)
     * straight into [sink], never holding the file in memory (the client hands over at most 64 KiB
     * per [DavSink.write]). [sink].begin runs once before the first byte. At most [maxBytes] are
     * accepted ([DavFailure.TooLarge] otherwise). With [offset] 0 no Range header is sent.
     *
     * The server answers 206 (continue at [offset]) or, when the If-Range validator no longer
     * matches or Range was ignored, 200 with the whole file: then [DavRangeStart.restart] is true
     * and the sink must discard what it holds and start from byte 0. 416 (the held part is longer
     * than the file) is [DavFailure.Unexpected] with status 416: the caller restarts from 0.
     */
    fun getRange(path: String, offset: Long, ifRange: String?, maxBytes: Long, sink: DavSink): DavResult<DavRangeResult> =
        DavFailure.Refused("range downloads are not supported by this client")

    /**
     * HEAD [path] with `Slot-Upload-Id`: how many bytes of that upload the server holds (0 for an
     * unknown id). 412 ([DavFailure.PreconditionFailed]): the destination already exists.
     */
    fun uploadOffset(path: String, uploadId: String): DavResult<DavUploadOffset> =
        DavFailure.Refused("resumable uploads are not supported by this client")

    /**
     * PUT one chunk [bytes] of a resumable upload: it covers bytes first until first + size of
     * [total]. [hash] (`sha256:...` or `samp1:...` of the whole file) is sent only with the last
     * chunk. 202 gives [DavChunkResult] with finished false; the chunk that completes the file
     * gives finished true and the new ETag. A chunk that does not start where the server stopped
     * is [DavFailure.OffsetMismatch]; a hash that differs after assembly is [DavFailure.HashMismatch].
     */
    fun uploadChunk(path: String, uploadId: String, first: Long, bytes: ByteArray, total: Long, hash: String?): DavResult<DavChunkResult> =
        DavFailure.Refused("resumable uploads are not supported by this client")

    /**
     * Uploads [src] to [path] (create-only) as a resumable upload with the client-chosen
     * [uploadId] (16 to 64 characters of A-Z a-z 0-9 _ -): asks the server's offset first, so a
     * second call with the same id continues where the first stopped, then sends [chunkBytes] at a
     * time. A 409 with a different offset is recovered by asking again with HEAD (at most
     * [MAX_OFFSET_RECOVERIES] times), then the loop continues from the server's offset.
     * [progress] gets (bytes the server holds, total) before each chunk; returning false stops
     * with [DavFailure.Refused] "upload cancelled" (the server keeps the part). An empty file is
     * one plain create-only PUT. Only [chunkBytes] of the file are in memory at a time.
     */
    fun uploadFile(
        path: String,
        src: File,
        uploadId: String,
        hash: String?,
        chunkBytes: Int = DAV_ROM_CHUNK,
        progress: ((Long, Long) -> Boolean)? = null,
    ): DavResult<DavPutResult> {
        if (!src.isFile) return DavFailure.Refused("upload is not a file")
        if (chunkBytes < 1) return DavFailure.Refused("bad chunk size")
        val total = src.length()
        if (total == 0L) return romPut(path, ByteArray(0), PutCondition.CreateOnly)
        var offset = when (val r = uploadOffset(path, uploadId)) {
            is DavOk -> r.value.held
            is DavFailure -> return r
        }
        if (offset > total) return DavFailure.OffsetMismatch(offset, "the server holds more than this file")
        var recoveries = 0
        try {
            RandomAccessFile(src, "r").use { raf ->
                while (true) {
                    if (progress != null && !progress(offset, total)) return DavFailure.Refused("upload cancelled")
                    val n = minOf(chunkBytes.toLong(), total - offset).toInt()
                    val buf = ByteArray(n)
                    raf.seek(offset)
                    raf.readFully(buf)
                    when (val r = uploadChunk(path, uploadId, offset, buf, total, hash)) {
                        is DavOk -> {
                            if (r.value.finished) return DavOk(DavPutResult(r.value.etag, created = true))
                            val held = r.value.held
                            if (held <= offset || held >= total) return DavFailure.Protocol(202, "unexpected upload offset $held")
                            offset = held
                        }
                        is DavFailure.OffsetMismatch -> {
                            if (++recoveries > MAX_OFFSET_RECOVERIES) return r
                            when (val h = uploadOffset(path, uploadId)) {
                                is DavOk -> {
                                    if (h.value.held > total) return r
                                    offset = h.value.held
                                }
                                is DavFailure -> return h
                            }
                        }
                        is DavFailure -> return r
                    }
                }
            }
        } catch (e: IOException) {
            return DavFailure.Refused("cannot read the upload: ${e.javaClass.simpleName}")
        }
        return DavFailure.Refused("upload stopped")
    }

    /**
     * PUT [bytes] with the ROM failure mapping (428 [DavFailure.PreconditionRequired], 507
     * [DavFailure.NoSpace], 422 [DavFailure.HashMismatch]). For the small control files under
     * slot-roms: the status file (unconditional) and the request queue (If-Match).
     */
    fun romPut(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> =
        DavFailure.Refused("ROM requests are not supported by this client")

    /**
     * GET [path] (with [query], already percent-encoded, no leading "?") sending
     * `If-None-Match: [ifNoneMatch]` when given. 304 is [DavFetched.NotModified]: the caller keeps
     * its cached copy. 200 is [DavFetched.Changed]. At most [maxBytes] are read.
     */
    fun getIfChanged(path: String, query: String?, ifNoneMatch: String?, maxBytes: Int = DAV_MAX_BODY): DavResult<DavFetched> =
        DavFailure.Refused("conditional reads are not supported by this client")

    /**
     * GET `roms/index.json` (10-server.md 7.2) with the filters in [query] and `If-None-Match:
     * [ifNoneMatch]`. 304 keeps the cache; 413 (the full index is over 64 MiB) is
     * [DavFailure.TooLarge] and means "ask per system".
     */
    fun index(query: DavIndexQuery = DavIndexQuery(), ifNoneMatch: String? = null): DavResult<DavFetched> =
        getIfChanged("roms/index.json", query.encode(), ifNoneMatch, DAV_ROM_INDEX_MAX)

    /**
     * POST one JSON request object (at most 16 KiB) to [path] (`slot-roms/_requests/<device>.json`)
     * and return the id the server gave it (201 `{"id": "..."}`) and the file's new ETag.
     */
    fun post(path: String, json: ByteArray): DavResult<DavPostResult> =
        DavFailure.Refused("ROM requests are not supported by this client")
}

/** Largest body read for `roms/index.json` (the server answers 413 beyond 64 MiB). */
internal const val DAV_ROM_INDEX_MAX: Int = 64 * 1024 * 1024

/** Size of one chunk of a resumable upload (the server accepts up to 256 MiB per request). */
internal const val DAV_ROM_CHUNK: Int = 8 * 1024 * 1024

/** How often [WebDavApi.uploadFile] re-asks the server's offset after a 409 before giving up. */
internal const val MAX_OFFSET_RECOVERIES: Int = 3

/** Largest request body the server accepts for a POST to the request queue. */
internal const val DAV_POST_MAX: Int = 16 * 1024

/** Where a ranged download goes. [write] gets at most 64 KiB at a time; it may throw IOException. */
internal interface DavSink {
    /**
     * Called once, before the first byte, with what the server answered. When [DavRangeStart.restart]
     * is true the whole file follows from byte 0: discard what was written before.
     */
    fun begin(start: DavRangeStart)

    fun write(buf: ByteArray, off: Int, len: Int)
}

/**
 * The answer to a ranged GET before its body: [restart] (the server sent 200 for a request that
 * asked to continue at an offset above 0), the first byte that follows ([firstByte]), the whole
 * file size ([totalBytes], -1 when unknown), and the validators.
 */
internal data class DavRangeStart(
    val restart: Boolean,
    val firstByte: Long,
    val totalBytes: Long,
    val etag: String?,
    val mtime: Long,
)

/** A finished ranged GET: how many bytes were delivered to the sink, plus the answer's validators. */
internal data class DavRangeResult(
    val restart: Boolean,
    val firstByte: Long,
    val bytes: Long,
    val totalBytes: Long,
    val etag: String?,
    val mtime: Long,
)

/** What `HEAD` with `Slot-Upload-Id` said: [held] bytes kept, [expiresMs] from Slot-Upload-Expires (0 when absent). */
internal data class DavUploadOffset(val held: Long, val expiresMs: Long)

/** One accepted chunk: [held] bytes now on the server; [finished] true (with [etag]) for the last one. */
internal data class DavChunkResult(val held: Long, val finished: Boolean, val etag: String?)

/** The outcome of a conditional GET: the cache is current, or a new body. */
internal sealed class DavFetched {
    /** 304: keep the cached copy. */
    object NotModified : DavFetched()

    /** 200: [bytes] with the validators; remember [etag] for the next If-None-Match. */
    class Changed(val bytes: ByteArray, val etag: String?, val mtime: Long) : DavFetched()
}

/** The id the server gave a POSTed request and the request file's new ETag. */
internal data class DavPostResult(val id: String, val etag: String?)

/** Filters for `roms/index.json` (10-server.md 7.2). */
internal data class DavIndexQuery(
    val systems: List<String> = emptyList(),
    val q: String? = null,
    val includeIgnored: Boolean = false,
    val units: Boolean = true,
    val minFields: Boolean = false,
) {
    /** The query string without "?", every value percent-encoded; empty parts are left out. */
    fun encode(): String {
        val parts = ArrayList<String>()
        if (systems.isNotEmpty()) parts += "system=" + systems.joinToString("%2C") { WebDavClient.encodeSegment(it) }
        if (!q.isNullOrEmpty()) parts += "q=" + WebDavClient.encodeSegment(q)
        if (includeIgnored) parts += "include_ignored=1"
        parts += if (units) "units=1" else "units=0"
        if (minFields) parts += "fields=min"
        return parts.joinToString("&")
    }
}

/**
 * The server's RFC 4331 quota for the configured root, in bytes. Null when the server did not
 * report the property (or reported something unusable, such as a negative value).
 */
internal data class DavQuota(val usedBytes: Long?, val availableBytes: Long?)

/**
 * What OPTIONS reported. [davClasses] is the DAV header ("1", "1, 2"), null when absent.
 * [serverDateMs] is the response's `Date` header (epoch ms, 0 when absent or unreadable; 3.0.18,
 * the clock check G4: every HTTP/1.1 server sends one, RFC 9110 6.6.1).
 */
internal data class DavServerInfo(val davClasses: String?, val allow: Set<String>, val serverDateMs: Long = 0L)

/**
 * One resource as PROPFIND or HEAD reported it.
 *
 * @property path relative to the configured root, decoded, no leading or trailing "/"
 *   ("" is the root itself).
 * @property size bytes, -1 when unknown (collections).
 * @property etag the server's ETag exactly as sent, quotes included (`"sha256-..."`), so it can
 *   be echoed in If-Match; treat it as an opaque string. Null when the server sent none.
 * @property mtime last modified, epoch milliseconds, 0 when unknown.
 */
internal data class DavEntry(
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val etag: String?,
    val mtime: Long,
) {
    /** The last path segment ("" for the root). */
    val name: String get() = path.substringAfterLast('/')
}

/** A downloaded file. [etag] and [mtime] as in [DavEntry]. */
internal class DavFile(val bytes: ByteArray, val etag: String?, val mtime: Long)

/**
 * A successful PUT. [etag] is the new ETag when the server returned one (some servers do not:
 * then [WebDavApi.stat] it). [created] is true for 201 (new file), false for 200/204 (replaced).
 */
internal data class DavPutResult(val etag: String?, val created: Boolean)

/** The precondition sent with a PUT. */
internal sealed class PutCondition {
    /** No precondition. Sync should not use this for saves; it exists for informational files. */
    object Unconditional : PutCondition()

    /** `If-None-Match: *`: create only, fail when the file already exists. */
    object CreateOnly : PutCondition()

    /** `If-Match: <etag>`: replace only if the remote is still exactly what was last seen. */
    data class IfMatch(val etag: String) : PutCondition()
}

/**
 * Time limits for one request. [totalMillis] > 0 bounds the whole request (connect, TLS, send,
 * receive); 0 means only the per-step limits apply.
 */
internal data class DavTimeouts(val connectMillis: Int, val readMillis: Int, val totalMillis: Long) {
    companion object {
        /** Normal sync: connect 3 s, each read 10 s. */
        val DEFAULT = DavTimeouts(connectMillis = 3_000, readMillis = 10_000, totalMillis = 0)

        /** Pull-before-launch check: the whole request within 2 s. */
        val LAUNCH_CHECK = DavTimeouts(connectMillis = 2_000, readMillis = 2_000, totalMillis = 2_000)
    }
}

/** The outcome of one WebDAV call: [DavOk] or a [DavFailure]. */
internal sealed interface DavResult<out T>

internal data class DavOk<out T>(val value: T) : DavResult<T>

/**
 * Why a call failed. [status] is the HTTP status, 0 when no usable response arrived (network,
 * TLS, client-side refusal). [detail] is for the debug log and the status line; it never
 * contains credentials or request headers. [transient] failures are worth retrying later.
 */
internal sealed class DavFailure(val status: Int, val detail: String) : DavResult<Nothing> {
    open val transient: Boolean get() = false

    /** 401: missing or wrong user/password. */
    class Unauthorized(detail: String = "") : DavFailure(401, detail)

    /** 403: the server refused (bad path, Depth infinity, permissions). */
    class Forbidden(detail: String = "") : DavFailure(403, detail)

    /** 404: no such file or collection. */
    class NotFound(detail: String = "") : DavFailure(404, detail)

    /** 405: method not allowed here (MKCOL on an existing collection, GET on a collection). */
    class NotAllowed(detail: String = "") : DavFailure(405, detail)

    /** 409: the parent collection is missing (PUT, MKCOL, COPY destination). */
    class Conflict(detail: String = "") : DavFailure(409, detail)

    /** 412: If-Match / If-None-Match / Overwrite: F failed. Nothing was written. */
    class PreconditionFailed(detail: String = "") : DavFailure(412, detail)

    /** 413 from the server, or (status 0) a body over the client's size cap. */
    class TooLarge(status: Int, detail: String = "") : DavFailure(status, detail)

    /** 428 (ROM calls only): the server wants a create-only PUT (`If-None-Match: *`); ROMs are never replaced. */
    class PreconditionRequired(detail: String = "") : DavFailure(428, detail)

    /** 409 with `Slot-Upload-Offset` (ROM uploads only): the server holds [held] bytes, not where this chunk starts. */
    class OffsetMismatch(val held: Long, detail: String = "") : DavFailure(409, detail)

    /** 422 (ROM uploads only): the whole-file hash does not match what the server assembled; nothing was kept. */
    class HashMismatch(detail: String = "") : DavFailure(422, detail)

    /** 507 (ROM calls only): no room on the server, or its request queue is full. Not retried by itself. */
    class NoSpace(detail: String = "") : DavFailure(507, detail)

    /** 5xx. */
    class ServerError(status: Int, detail: String = "") : DavFailure(status, detail) {
        override val transient: Boolean get() = true
    }

    /** Any other status, including 3xx (redirects are not followed). */
    class Unexpected(status: Int, detail: String = "") : DavFailure(status, detail)

    /** No answer: DNS, connect, timeout, connection reset. [unresolved]: the server's name did not resolve. */
    class Network(detail: String, val unresolved: Boolean = false) : DavFailure(0, detail) {
        override val transient: Boolean get() = true
    }

    /** TLS failed: handshake, untrusted certificate, or the certificate does not match the host. */
    class Tls(detail: String) : DavFailure(0, detail)

    /** Refused on the client before sending: insecure or malformed URL, unsafe path, bad argument. */
    class Refused(detail: String) : DavFailure(0, detail)

    /** The server answered something unreadable (bad status line, malformed XML). */
    class Protocol(status: Int, detail: String) : DavFailure(status, detail)

    override fun toString(): String =
        "${javaClass.simpleName}($status${if (detail.isEmpty()) "" else ", $detail"})"
}

/** The value of a [DavOk], or null for a failure. */
internal fun <T> DavResult<T>.valueOrNull(): T? = (this as? DavOk<T>)?.value

/** The failure, or null for [DavOk]. */
internal fun DavResult<*>.failureOrNull(): DavFailure? = this as? DavFailure
