package fyi.slot.konkr.saves.cloud

import java.io.File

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

    /** 5xx. */
    class ServerError(status: Int, detail: String = "") : DavFailure(status, detail) {
        override val transient: Boolean get() = true
    }

    /** Any other status, including 3xx (redirects are not followed). */
    class Unexpected(status: Int, detail: String = "") : DavFailure(status, detail)

    /** No answer: DNS, connect, timeout, connection reset. */
    class Network(detail: String) : DavFailure(0, detail) {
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
