package fyi.slot.konkr.saves.cloud

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.net.ssl.SSLException
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * [WebDavApi] over [HttpTransport] (normally [MiniHttp]) (task G, WG1).
 *
 * [baseUrl] is the server address the player typed, for example `https://pc.tail1234.ts.net/`
 * or `https://host/dav/`; every path is relative to it. It must be https, or http to this device
 * only (see [checkUrl]); an unusable address makes every call return [DavFailure.Refused].
 * [user] empty means no Authorization header. The password is never logged and never appears
 * in [toString] or in a failure's detail.
 *
 * The request shapes are pinned by tools/save-server/fixtures/\*.http (WebDavClientTest replays them).
 */
internal class WebDavClient(
    baseUrl: String,
    private val user: String,
    private val password: String,
    private val transport: HttpTransport = MiniHttp(),
    private val timeouts: DavTimeouts = DavTimeouts.DEFAULT,
) : WebDavApi {

    private val base: Base? = parseBase(baseUrl)
    private val baseError: String? = if (base == null) checkUrl(baseUrl) ?: "unusable server address" else null
    private val baseUrlText = baseUrl

    override fun withTimeouts(timeouts: DavTimeouts): WebDavApi =
        WebDavClient(baseUrlText, user, password, transport, timeouts)

    override fun toString(): String = "WebDavClient(${base?.origin ?: "invalid"}${base?.rawPath ?: ""})"

    // ---------------------------------------------------------------------------------------------
    // Calls
    // ---------------------------------------------------------------------------------------------

    override fun options(): DavResult<DavServerInfo> {
        val url = urlFor("", collection = true) ?: return refusedPath("")
        return call("OPTIONS", url, emptyList(), null, DAV_MAX_BODY) { r ->
            if (r.status == 200 || r.status == 204) {
                val allow = r.header("Allow").orEmpty().split(',')
                    .map { it.trim().uppercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
                DavOk(DavServerInfo(r.header("DAV"), allow, DavXml.parseHttpDate(r.header("Date"))))
            } else {
                failureFor(r)
            }
        }
    }

    override fun propfind(path: String, depth: Int): DavResult<List<DavEntry>> {
        if (depth != 0 && depth != 1) return DavFailure.Refused("Depth must be 0 or 1")
        val segments = segmentsOf(path) ?: return refusedPath(path)
        // Depth 1 lists a collection, so the URL ends in "/". Depth 0 asks for exactly what was named
        // ("dir/" with the slash asks for the collection form, which some servers want).
        val collection = depth == 1 || segments.isEmpty() || path.endsWith("/")
        val url = urlFor(segments, collection) ?: return refusedPath(path)
        val b = base ?: return DavFailure.Refused(baseError.orEmpty())
        // Depth 0 names the four properties; depth 1 sends no body (RFC 4918: allprop), as the fixtures pin.
        val headers: List<Pair<String, String>>
        val body: ByteArray?
        if (depth == 0) {
            headers = listOf("Depth" to "0", "Content-Type" to "application/xml")
            body = PROPFIND_BODY
        } else {
            headers = listOf("Depth" to "1")
            body = null
        }
        return call("PROPFIND", url, headers, body, DAV_MAX_BODY) { r ->
            if (r.status == 207) {
                val parsed = DavXml.parseMultistatus(r.body, b.decodedSegments)
                if (parsed == null) {
                    DavFailure.Protocol(r.status, "unreadable multistatus")
                } else {
                    val self = segments.joinToString("/")
                    // The requested resource first, then the rest in server order.
                    DavOk(parsed.filter { it.path == self } + parsed.filter { it.path != self })
                }
            } else {
                failureFor(r)
            }
        }
    }

    override fun stat(path: String): DavResult<DavEntry> {
        val self = segmentsOf(path)?.joinToString("/") ?: return refusedPath(path)
        return when (val r = propfind(path, 0)) {
            is DavOk -> r.value.firstOrNull { it.path == self }?.let { DavOk(it) }
                ?: DavFailure.Protocol(207, "the server did not describe the requested resource")
            is DavFailure -> r
        }
    }

    override fun head(path: String): DavResult<DavEntry> {
        val segments = segmentsOf(path) ?: return refusedPath(path)
        if (segments.isEmpty()) return refusedPath(path)
        val url = urlFor(segments, collection = false) ?: return refusedPath(path)
        return call("HEAD", url, emptyList(), null, DAV_MAX_BODY) { r ->
            if (r.status == 200) {
                val size = r.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                DavOk(DavEntry(segments.joinToString("/"), false, size, r.header("ETag"), DavXml.parseHttpDate(r.header("Last-Modified"))))
            } else {
                failureFor(r)
            }
        }
    }

    override fun get(path: String, maxBytes: Int): DavResult<DavFile> {
        if (maxBytes < 0) return DavFailure.Refused("negative size cap")
        val segments = segmentsOf(path) ?: return refusedPath(path)
        if (segments.isEmpty()) return refusedPath(path)
        val url = urlFor(segments, collection = false) ?: return refusedPath(path)
        return call("GET", url, emptyList(), null, maxBytes) { r ->
            if (r.status == 200) {
                DavOk(DavFile(r.body, r.header("ETag"), DavXml.parseHttpDate(r.header("Last-Modified"))))
            } else {
                failureFor(r)
            }
        }
    }

    override fun put(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> {
        if (bytes.size > DAV_MAX_BODY) return DavFailure.TooLarge(0, "upload of ${bytes.size} bytes is over the cap")
        val segments = segmentsOf(path) ?: return refusedPath(path)
        if (segments.isEmpty()) return refusedPath(path)
        val url = urlFor(segments, collection = false) ?: return refusedPath(path)
        val headers = ArrayList<Pair<String, String>>(3)
        when (condition) {
            is PutCondition.Unconditional -> Unit
            is PutCondition.CreateOnly -> headers += "If-None-Match" to "*"
            is PutCondition.IfMatch -> {
                val tag = condition.etag.trim()
                if (tag.isEmpty() || tag.any { it.code < 0x20 || it.code > 0x7e }) return DavFailure.Refused("bad etag")
                headers += "If-Match" to tag
            }
        }
        headers += "Content-Type" to "application/octet-stream"
        return call("PUT", url, headers, bytes, DAV_MAX_BODY) { r ->
            when (r.status) {
                200, 201, 204 -> DavOk(DavPutResult(r.header("ETag"), created = r.status == 201))
                else -> failureFor(r)
            }
        }
    }

    /** Streams the body into [dest] when the transport can (MiniHttp), else the buffered default. */
    override fun getToFile(path: String, dest: File, maxBytes: Long): DavResult<DavEntry> {
        val streaming = transport as? StreamingTransport ?: return super.getToFile(path, dest, maxBytes)
        if (maxBytes < 0) return DavFailure.Refused("negative size cap")
        val segments = segmentsOf(path) ?: return refusedPath(path)
        if (segments.isEmpty()) return refusedPath(path)
        val url = urlFor(segments, collection = false) ?: return refusedPath(path)
        var ok = false
        try {
            val out = try {
                FileOutputStream(dest)
            } catch (e: IOException) {
                return DavFailure.Refused("cannot write the download: ${e.javaClass.simpleName}")
            }
            val result = out.use { sink ->
                callStreaming(streaming, "GET", url, emptyList(), null, sink, maxBytes) { r ->
                    if (r.status == 200) {
                        DavOk(DavEntry(segments.joinToString("/"), false, dest.length(), r.header("ETag"),
                            DavXml.parseHttpDate(r.header("Last-Modified"))))
                    } else {
                        failureFor(r)
                    }
                }
            }
            ok = result is DavOk
            return if (result is DavOk) DavOk(result.value.copy(size = dest.length())) else result
        } finally {
            if (!ok) dest.delete()
        }
    }

    /** Streams [src] as the PUT body when the transport can (MiniHttp), else the buffered default. */
    override fun putFile(path: String, src: File, condition: PutCondition): DavResult<DavPutResult> {
        val streaming = transport as? StreamingTransport ?: return super.putFile(path, src, condition)
        if (!src.isFile) return DavFailure.Refused("upload is not a file")
        val segments = segmentsOf(path) ?: return refusedPath(path)
        if (segments.isEmpty()) return refusedPath(path)
        val url = urlFor(segments, collection = false) ?: return refusedPath(path)
        val headers = ArrayList<Pair<String, String>>(3)
        when (condition) {
            is PutCondition.Unconditional -> Unit
            is PutCondition.CreateOnly -> headers += "If-None-Match" to "*"
            is PutCondition.IfMatch -> {
                val tag = condition.etag.trim()
                if (tag.isEmpty() || tag.any { it.code < 0x20 || it.code > 0x7e }) return DavFailure.Refused("bad etag")
                headers += "If-Match" to tag
            }
        }
        headers += "Content-Type" to "application/octet-stream"
        return callStreaming(streaming, "PUT", url, headers, src, null, 0L) { r ->
            when (r.status) {
                200, 201, 204 -> DavOk(DavPutResult(r.header("ETag"), created = r.status == 201))
                else -> failureFor(r)
            }
        }
    }

    override fun mkcol(path: String): DavResult<Unit> {
        val segments = segmentsOf(path) ?: return refusedPath(path)
        if (segments.isEmpty()) return refusedPath(path)
        val url = urlFor(segments, collection = true) ?: return refusedPath(path)
        return call("MKCOL", url, emptyList(), null, DAV_MAX_BODY) { r ->
            if (r.status == 200 || r.status == 201) DavOk(Unit) else failureFor(r)
        }
    }

    override fun mkdirs(path: String): DavResult<Unit> {
        val segments = segmentsOf(path) ?: return refusedPath(path)
        if (segments.isEmpty()) return DavOk(Unit)
        for (i in 1..segments.size) {
            when (val r = mkcol(segments.subList(0, i).joinToString("/"))) {
                is DavOk -> Unit
                is DavFailure.NotAllowed -> Unit // already there
                is DavFailure -> return r
            }
        }
        return DavOk(Unit)
    }

    override fun copy(from: String, to: String, overwrite: Boolean): DavResult<Unit> {
        val src = segmentsOf(from) ?: return refusedPath(from)
        val dst = segmentsOf(to) ?: return refusedPath(to)
        if (src.isEmpty() || dst.isEmpty()) return DavFailure.Refused("cannot copy the root")
        if (src == dst) return DavFailure.Refused("source and destination are the same")
        val b = base ?: return DavFailure.Refused(baseError.orEmpty())
        val url = urlFor(src, collection = false) ?: return refusedPath(from)
        val destination = b.origin + b.rawPath + encodeSegments(dst)
        val headers = listOf("Destination" to destination, "Overwrite" to if (overwrite) "T" else "F")
        return call("COPY", url, headers, null, DAV_MAX_BODY) { r ->
            if (r.status == 201 || r.status == 204) DavOk(Unit) else failureFor(r)
        }
    }

    override fun quota(): DavResult<DavQuota> {
        val url = urlFor(emptyList(), collection = true) ?: return refusedPath("")
        val b = base ?: return DavFailure.Refused(baseError.orEmpty())
        val headers = listOf("Depth" to "0", "Content-Type" to "application/xml")
        return call("PROPFIND", url, headers, QUOTA_BODY, DAV_MAX_BODY) { r ->
            if (r.status == 207) {
                DavXml.parseQuota(r.body, b.decodedSegments)?.let { DavOk(it) }
                    ?: DavFailure.Protocol(r.status, "unreadable multistatus")
            } else {
                failureFor(r)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Plumbing
    // ---------------------------------------------------------------------------------------------

    private fun <T> call(
        method: String,
        url: URI,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
        maxBody: Int,
        onResponse: (HttpResponse) -> DavResult<T>,
    ): DavResult<T> {
        val all = if (user.isEmpty() && password.isEmpty()) headers else listOf("Authorization" to authorization()) + headers
        val limits = HttpLimits(timeouts.connectMillis, timeouts.readMillis, timeouts.totalMillis, maxBody)
        val response = try {
            transport.execute(HttpRequest(method, url, all, body), limits)
        } catch (e: HttpRefusedException) {
            return DavFailure.Refused(clean(e))
        } catch (e: HttpBodyTooLargeException) {
            return DavFailure.TooLarge(0, clean(e))
        } catch (e: HttpProtocolException) {
            return DavFailure.Protocol(0, clean(e))
        } catch (e: SSLException) {
            return DavFailure.Tls(clean(e))
        } catch (e: IOException) {
            return DavFailure.Network(clean(e))
        } catch (e: RuntimeException) {
            // e.g. an unresolvable or malformed host from InetSocketAddress, a SecurityException.
            return DavFailure.Network(clean(e))
        }
        return onResponse(response)
    }

    /** [call] over a [StreamingTransport]: the body from [upload], a 200 body to [download]. */
    private fun <T> callStreaming(
        transport: StreamingTransport,
        method: String,
        url: URI,
        headers: List<Pair<String, String>>,
        upload: File?,
        download: java.io.OutputStream?,
        maxDownload: Long,
        onResponse: (HttpResponse) -> DavResult<T>,
    ): DavResult<T> {
        val all = if (user.isEmpty() && password.isEmpty()) headers else listOf("Authorization" to authorization()) + headers
        val limits = HttpLimits(timeouts.connectMillis, timeouts.readMillis, timeouts.totalMillis, DAV_MAX_BODY)
        val response = try {
            transport.executeStreaming(HttpRequest(method, url, all, null), upload, download, maxDownload, limits)
        } catch (e: HttpRefusedException) {
            return DavFailure.Refused(clean(e))
        } catch (e: HttpBodyTooLargeException) {
            return DavFailure.TooLarge(0, clean(e))
        } catch (e: HttpProtocolException) {
            return DavFailure.Protocol(0, clean(e))
        } catch (e: SSLException) {
            return DavFailure.Tls(clean(e))
        } catch (e: IOException) {
            return DavFailure.Network(clean(e))
        } catch (e: RuntimeException) {
            return DavFailure.Network(clean(e))
        }
        return onResponse(response)
    }

    private fun authorization(): String =
        "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))

    /** Exception class and message, with the password scrubbed in case a layer echoed it. */
    private fun clean(e: Exception): String {
        val msg = e.message?.takeIf { it.isNotBlank() }?.let { "${e.javaClass.simpleName}: $it" } ?: e.javaClass.simpleName
        return if (password.isNotEmpty()) msg.replace(password, "***") else msg
    }

    private fun refusedPath(path: String): DavFailure =
        if (base == null) DavFailure.Refused(baseError.orEmpty()) else DavFailure.Refused("unsafe path: ${printable(path)}")

    private fun urlFor(path: String, collection: Boolean): URI? = segmentsOf(path)?.let { urlFor(it, collection) }

    private fun urlFor(segments: List<String>, collection: Boolean): URI? {
        val b = base ?: return null
        val tail = encodeSegments(segments)
        val raw = b.rawPath + tail + if (collection && segments.isNotEmpty()) "/" else ""
        return try {
            URI(b.origin + raw)
        } catch (e: URISyntaxException) {
            null
        }
    }

    private class Base(val origin: String, val rawPath: String, val decodedSegments: List<String>)

    companion object {
        private val PROPFIND_BODY: ByteArray = (
            "<?xml version=\"1.0\"?><propfind xmlns=\"DAV:\"><prop><getetag/><getlastmodified/>" +
                "<getcontentlength/><resourcetype/></prop></propfind>"
            ).toByteArray(Charsets.UTF_8)

        /** The RFC 4331 quota PROPFIND body, exactly as fixture 10b pins it. */
        internal val QUOTA_BODY: ByteArray = (
            "<?xml version=\"1.0\"?><propfind xmlns=\"DAV:\"><prop><quota-used-bytes/>" +
                "<quota-available-bytes/></prop></propfind>"
            ).toByteArray(Charsets.UTF_8)

        /**
         * Why [url] cannot be used as the server address, or null when it is fine. For the
         * settings page: https to any host; http only to 127.0.0.1 / localhost; no user:password@,
         * no query or fragment.
         */
        fun checkUrl(url: String): String? {
            val uri = try {
                URI(url.trim())
            } catch (e: URISyntaxException) {
                return "not a valid address"
            }
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return "the address must start with https://"
            val host = uri.host?.takeIf { it.isNotEmpty() } ?: return "the address has no server name"
            if (uri.rawUserInfo != null) return "put the user and password in their own fields, not in the address"
            if (uri.rawQuery != null || uri.rawFragment != null) return "the address must not contain ? or #"
            return when (scheme) {
                "https" -> null
                "http" -> if (MiniHttp.isLoopbackHost(host)) null else "use https:// (plain http only works to this device)"
                else -> "the address must start with https://"
            }
        }

        private fun parseBase(url: String): Base? {
            if (checkUrl(url) != null) return null
            val uri = try {
                URI(url.trim())
            } catch (e: URISyntaxException) {
                return null
            }
            val scheme = uri.scheme.lowercase(Locale.ROOT)
            val host = uri.host ?: return null // IPv6 literals keep their brackets here
            val port = if (uri.port == -1) "" else ":${uri.port}"
            val origin = "$scheme://$host$port"
            val rawPath = uri.rawPath.orEmpty()
            val decoded = ArrayList<String>()
            for (seg in rawPath.split('/')) {
                if (seg.isEmpty()) continue
                val d = percentDecode(seg) ?: return null
                if (!safeSegment(d)) return null
                decoded += d
            }
            // Re-encode so the base path is in the same canonical form as the paths built on it.
            val canonical = "/" + encodeSegments(decoded) + if (decoded.isEmpty()) "" else "/"
            return Base(origin, canonical, decoded)
        }

        /** Splits a relative path into checked segments; null when any segment is unsafe. */
        internal fun segmentsOf(path: String): List<String>? {
            val out = ArrayList<String>()
            for (seg in path.split('/')) {
                if (seg.isEmpty()) continue
                if (!safeSegment(seg)) return null
                out += seg
            }
            return out
        }

        /** No ".", "..", backslash or control characters (the server refuses them too). */
        internal fun safeSegment(seg: String): Boolean =
            seg.isNotEmpty() && seg != "." && seg != ".." && seg.length <= 255 &&
                seg.none { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7f }

        /** Percent-encodes each segment (UTF-8; only A-Z a-z 0-9 - . _ ~ stay literal) and joins with "/". */
        internal fun encodeSegments(segments: List<String>): String = segments.joinToString("/") { encodeSegment(it) }

        internal fun encodeSegment(seg: String): String {
            val sb = StringBuilder(seg.length + 16)
            for (b in seg.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xff
                if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                    c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
                ) {
                    sb.append(c.toChar())
                } else {
                    sb.append('%').append(HEX[c shr 4]).append(HEX[c and 0x0f])
                }
            }
            return sb.toString()
        }

        /** Decodes %XX escapes as UTF-8 ("+" stays "+"); null on a malformed escape or invalid UTF-8. */
        internal fun percentDecode(s: String): String? {
            if (s.indexOf('%') < 0) return s
            val out = java.io.ByteArrayOutputStream(s.length)
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (ch == '%') {
                    if (i + 2 >= s.length) return null
                    val hi = Character.digit(s[i + 1], 16)
                    val lo = Character.digit(s[i + 2], 16)
                    if (hi < 0 || lo < 0) return null
                    out.write(hi * 16 + lo)
                    i += 3
                } else {
                    var end = s.indexOf('%', i)
                    if (end < 0) end = s.length
                    val bytes = s.substring(i, end).toByteArray(Charsets.UTF_8)
                    out.write(bytes, 0, bytes.size)
                    i = end
                }
            }
            val bytes = out.toByteArray()
            val decoder = Charsets.UTF_8.newDecoder()
            return try {
                decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            } catch (e: java.nio.charset.CharacterCodingException) {
                null
            }
        }

        private fun printable(s: String): String =
            s.map { if (it.code < 0x20 || it.code == 0x7f) '?' else it }.joinToString("").take(200)

        private val HEX = "0123456789ABCDEF".toCharArray()

        /** Maps a non-success status to its [DavFailure]. */
        internal fun failureFor(r: HttpResponse): DavFailure {
            val detail = "HTTP ${r.status}${if (r.reason.isEmpty()) "" else " ${r.reason}"}"
            return when (r.status) {
                401 -> DavFailure.Unauthorized(detail)
                403 -> DavFailure.Forbidden(detail)
                404 -> DavFailure.NotFound(detail)
                405 -> DavFailure.NotAllowed(detail)
                409 -> DavFailure.Conflict(detail)
                412 -> DavFailure.PreconditionFailed(detail)
                413 -> DavFailure.TooLarge(413, detail)
                in 500..599 -> DavFailure.ServerError(r.status, detail)
                else -> DavFailure.Unexpected(r.status, detail)
            }
        }
    }
}

/** PROPFIND multistatus parsing and HTTP dates. No android.* types: runs in JVM tests. */
internal object DavXml {
    private const val DAV_NS = "DAV:"

    /**
     * Parses a 207 multistatus into entries relative to the base whose decoded path segments are
     * [baseSegments]. Responses outside the base, with unsafe names, or with no 2xx propstat are
     * dropped. Null when the XML is unreadable or declares a DOCTYPE (refused: no entities, no XXE).
     */
    fun parseMultistatus(xml: ByteArray, baseSegments: List<String>): List<DavEntry>? {
        if (!safeToParse(xml)) return null
        val doc = try {
            newFactory().newDocumentBuilder().parse(ByteArrayInputStream(xml))
        } catch (e: Exception) {
            return null
        }
        val root = doc.documentElement ?: return null
        if (root.namespaceURI != DAV_NS || root.localName != "multistatus") return null
        val out = ArrayList<DavEntry>()
        for (response in childElements(root, "response")) {
            val href = childElements(response, "href").firstOrNull()?.textContent?.trim() ?: continue
            val segments = hrefSegments(href) ?: continue
            if (segments.size < baseSegments.size || segments.subList(0, baseSegments.size) != baseSegments) continue
            val rel = segments.subList(baseSegments.size, segments.size)
            if (rel.any { !WebDavClient.safeSegment(it) }) continue

            var isDir = href.endsWith("/")
            var size = -1L
            var etag: String? = null
            var mtime = 0L
            var anyOk = false
            for (propstat in childElements(response, "propstat")) {
                val status = childElements(propstat, "status").firstOrNull()?.textContent?.trim()
                if (status != null && !statusIs2xx(status)) continue
                anyOk = true
                for (prop in childElements(propstat, "prop")) {
                    for (p in childElements(prop, null)) {
                        when (p.localName) {
                            "resourcetype" -> if (childElements(p, "collection").isNotEmpty()) isDir = true
                            "getcontentlength" -> size = p.textContent.trim().toLongOrNull() ?: size
                            "getetag" -> etag = p.textContent.trim().takeIf { it.isNotEmpty() } ?: etag
                            "getlastmodified" -> mtime = parseHttpDate(p.textContent.trim()).takeIf { it != 0L } ?: mtime
                        }
                    }
                }
            }
            if (!anyOk) continue
            out += DavEntry(rel.joinToString("/"), isDir, if (isDir) -1L else size, if (isDir) null else etag, mtime)
        }
        return out
    }

    /**
     * The RFC 4331 quota of the base collection itself from a 207 multistatus (same hardening as
     * [parseMultistatus]: DOCTYPE/ENTITY refused). Only the response whose href is the base counts;
     * properties in a non-2xx propstat (RFC 4918: 404 for unknown properties) are ignored, as are
     * negative or unreadable numbers. Null when the XML is unreadable or the base is not described.
     */
    fun parseQuota(xml: ByteArray, baseSegments: List<String>): DavQuota? {
        if (!safeToParse(xml)) return null
        val doc = try {
            newFactory().newDocumentBuilder().parse(ByteArrayInputStream(xml))
        } catch (e: Exception) {
            return null
        }
        val root = doc.documentElement ?: return null
        if (root.namespaceURI != DAV_NS || root.localName != "multistatus") return null
        for (response in childElements(root, "response")) {
            val href = childElements(response, "href").firstOrNull()?.textContent?.trim() ?: continue
            if (hrefSegments(href) != baseSegments) continue
            var used: Long? = null
            var available: Long? = null
            for (propstat in childElements(response, "propstat")) {
                val status = childElements(propstat, "status").firstOrNull()?.textContent?.trim()
                if (status != null && !statusIs2xx(status)) continue
                for (prop in childElements(propstat, "prop")) {
                    for (p in childElements(prop, null)) {
                        val n = p.textContent.trim().toLongOrNull()?.takeIf { it >= 0 }
                        when (p.localName) {
                            "quota-used-bytes" -> used = n ?: used
                            "quota-available-bytes" -> available = n ?: available
                        }
                    }
                }
            }
            return DavQuota(used, available)
        }
        return null
    }

    private val XML_ENCODING = Regex("^\\s*<\\?xml[^>]*?encoding\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)

    /**
     * The guard that stands in for parser hardening on every platform: the whole body (at most
     * [DAV_MAX_BODY]) is scanned for a DOCTYPE or ENTITY declaration, and anything the scan
     * could be blind to is refused: NUL bytes and UTF-16/32 byte-order marks (the text would
     * not be ASCII-visible), and a declared encoding other than UTF-8 / US-ASCII.
     */
    internal fun safeToParse(xml: ByteArray): Boolean {
        if (xml.size > DAV_MAX_BODY) return false
        if (xml.any { it.toInt() == 0 }) return false
        if (xml.size >= 2) {
            val b0 = xml[0].toInt() and 0xff
            val b1 = xml[1].toInt() and 0xff
            if ((b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE)) return false
        }
        val text = String(xml, Charsets.ISO_8859_1)
        if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true)) return false
        val start = if (text.startsWith("\u00EF\u00BB\u00BF")) 3 else 0
        val declared = XML_ENCODING.find(text.substring(start, minOf(text.length, start + 1024)))?.groupValues?.get(1)
        if (declared != null) {
            val enc = declared.trim().lowercase(Locale.ROOT)
            if (enc != "utf-8" && enc != "utf8" && enc != "us-ascii") return false
        }
        return true
    }

    /** "Sun, 13 Dec 2026 10:15:00 GMT" -> epoch millis; 0 when absent or unreadable. */
    fun parseHttpDate(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        return try {
            ZonedDateTime.parse(text.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        } catch (e: Exception) {
            0L
        }
    }

    private fun statusIs2xx(statusLine: String): Boolean {
        // "HTTP/1.1 200 OK"
        val code = statusLine.substringAfter(' ', "").trim().substringBefore(' ')
        return code.length == 3 && code.startsWith("2")
    }

    /** Decoded path segments of an href (absolute URL or absolute path); null when unusable. */
    private fun hrefSegments(href: String): List<String>? {
        var path = href
        val schemeEnd = path.indexOf("://")
        if (schemeEnd in 1..10) {
            val slash = path.indexOf('/', schemeEnd + 3)
            path = if (slash < 0) "/" else path.substring(slash)
        }
        path = path.substringBefore('?').substringBefore('#')
        if (!path.startsWith("/")) return null
        val out = ArrayList<String>()
        for (seg in path.split('/')) {
            if (seg.isEmpty()) continue
            out += WebDavClient.percentDecode(seg) ?: return null
        }
        return out
    }

    /** Direct child elements in the DAV: namespace named [localName] (any name when null). */
    private fun childElements(parent: Element, localName: String?): List<Element> {
        val out = ArrayList<Element>()
        var n: Node? = parent.firstChild
        while (n != null) {
            if (n is Element && n.namespaceURI == DAV_NS && (localName == null || n.localName == localName)) out += n
            n = n.nextSibling
        }
        return out
    }

    private fun newFactory(): DocumentBuilderFactory {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        f.isValidating = false
        f.isExpandEntityReferences = false
        // Android's parser rejects features it does not know, so each hardening step is best effort;
        // the DOCTYPE check above is the guarantee on every platform.
        for (feature in listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
            XMLConstants.FEATURE_SECURE_PROCESSING to true,
        )) {
            try {
                f.setFeature(feature.first, feature.second)
            } catch (e: Exception) {
            }
        }
        for (attr in listOf(
            // Literal property names: the XMLConstants fields for these do not exist in Android's API.
            "http://javax.xml.XMLConstants/property/accessExternalDTD",
            "http://javax.xml.XMLConstants/property/accessExternalSchema",
        )) {
            try {
                f.setAttribute(attr, "")
            } catch (e: Exception) {
            }
        }
        try {
            f.isXIncludeAware = false
        } catch (e: Exception) {
        }
        return f
    }
}
