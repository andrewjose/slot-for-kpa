package fyi.slot.konkr.saves.cloud

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/*
 * A minimal HTTP/1.1 client over java.net.Socket / SSLSocket (task G, WG1).
 *
 * Why: HttpURLConnection refuses the WebDAV methods (PROPFIND, MKCOL, COPY, MOVE: setRequestMethod
 * throws ProtocolException) and OkHttp is not a dependency. One request per connection
 * (Connection: close); redirects are not followed; no compression, no proxies, no cookies.
 *
 * Security:
 * - https: the certificate chain is checked by the platform trust store during the handshake,
 *   the socket asks for endpoint identification "HTTPS", AND the host name is checked explicitly
 *   afterwards with [HostnameVerifier] (on Android the platform's strict verifier). A raw
 *   SSLSocket does neither by default, which is why both are spelled out here.
 * - http: only to loopback (127.0.0.1 / localhost) unless [cleartextAllowed] says otherwise,
 *   mirroring res/xml/ra_network_security_config.xml.
 * - Nothing here logs. Exception messages carry no headers, credentials or URL user info.
 * - Response headers and bodies are capped ([HttpLimits.maxBody], header block 64 KiB).
 */

/** One request. [url] is absolute (scheme, host, raw path); [headers] must not include Host,
 *  Content-Length, Connection or Transfer-Encoding (the client writes those). */
internal class HttpRequest(
    val method: String,
    val url: URI,
    val headers: List<Pair<String, String>> = emptyList(),
    val body: ByteArray? = null,
)

/** One response. Header names keep the server's spelling; look them up with [header]. */
internal class HttpResponse(
    val status: Int,
    val reason: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
) {
    /** First value of header [name] (case-insensitive), or null. */
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
}

/**
 * Limits for one request: connect timeout, per-read timeout, an optional overall budget
 * ([totalMillis] > 0) and the largest body accepted.
 */
internal class HttpLimits(
    val connectMillis: Int = 3_000,
    val readMillis: Int = 10_000,
    val totalMillis: Long = 0,
    val maxBody: Int = DAV_MAX_BODY,
)

/** Sends one request. Throws [IOException] (including the subclasses below) on failure. */
internal interface HttpTransport {
    fun execute(request: HttpRequest, limits: HttpLimits): HttpResponse
}

/**
 * A transport that can stream large bodies (3.0.18, cloud save states, up to 64 MiB): the request
 * body comes from a file and a 200 response body goes to a stream, 64 KiB at a time, so a big
 * state never has to fit in memory. Every other answer is read into memory as with
 * [HttpTransport.execute] (capped by [HttpLimits.maxBody]).
 */
internal interface StreamingTransport {
    /**
     * Sends [request] (its [HttpRequest.body] must be null) with the contents of [upload] as the
     * body when it is not null (Content-Length = its size). A 200 answer to a GET has its body
     * written to [download] (at most [maxDownload] bytes, [HttpBodyTooLargeException] otherwise)
     * and an empty [HttpResponse.body]. With [HttpLimits.totalMillis] > 0 the whole request,
     * uploads included, is cut off at that deadline (a watchdog closes the socket).
     */
    fun executeStreaming(
        request: HttpRequest,
        upload: File?,
        download: OutputStream?,
        maxDownload: Long,
        limits: HttpLimits,
    ): HttpResponse
}

/**
 * A transport that can stream a ranged download (ROM Sync, WP-9). Unlike [StreamingTransport] it
 * streams a 206 as well as a 200, and the caller chooses the destination only after seeing the
 * status line and headers: [pickSink] gets (status, headers) of a 200 or 206 answer and returns
 * where the body goes (it may throw [IOException], for example [HttpProtocolException], to
 * refuse the answer); null reads the body into memory as usual. Every other answer, and any
 * answer to HEAD, is read into memory capped by [HttpLimits.maxBody]. At most [maxDownload] bytes
 * are streamed ([HttpBodyTooLargeException] otherwise). A streamed answer has an empty body.
 */
internal interface RangeTransport {
    fun executeRange(
        request: HttpRequest,
        pickSink: (Int, List<Pair<String, String>>) -> OutputStream?,
        maxDownload: Long,
        limits: HttpLimits,
    ): HttpResponse
}

/** Refused before anything was sent (insecure scheme/host, malformed request). */
internal class HttpRefusedException(message: String) : IOException(message)

/** The response body (or header block) is larger than allowed. */
internal class HttpBodyTooLargeException(message: String) : IOException(message)

/** The server's answer is not valid HTTP/1.x. */
internal class HttpProtocolException(message: String) : IOException(message)

internal class MiniHttp(
    private val sslSocketFactory: () -> SSLSocketFactory = { SSLSocketFactory.getDefault() as SSLSocketFactory },
    private val hostnameVerifier: () -> HostnameVerifier = { HttpsURLConnection.getDefaultHostnameVerifier() },
    private val cleartextAllowed: (String) -> Boolean = { host -> MiniHttp.isLoopbackHost(host) },
    private val resolver: (String) -> InetAddress = { host -> InetAddress.getByName(host) },
) : HttpTransport, StreamingTransport, RangeTransport {

    override fun executeStreaming(
        request: HttpRequest,
        upload: File?,
        download: OutputStream?,
        maxDownload: Long,
        limits: HttpLimits,
    ): HttpResponse {
        if (request.body != null) throw HttpRefusedException("streaming request with an in-memory body")
        val target = checkRequest(request)
        val start = System.nanoTime()
        val token = CancelScope.current()
        if (token?.reason() != null) throw IOException("sync stopped")
        val deadline = withTokenDeadline(if (limits.totalMillis > 0) start + limits.totalMillis * 1_000_000L else Long.MAX_VALUE, token)
        val length = upload?.length()
        if (upload != null && (!upload.isFile || length == null || length < 0)) throw HttpRefusedException("upload is not a file")

        val raw = Socket()
        var socket: Socket = raw
        if (token != null && !token.register(raw)) throw IOException("sync stopped")
        // Writes have no socket timeout in Java: past the deadline a watchdog closes the socket,
        // which makes a write (or read) stuck on a stalled server fail at once.
        val watchdog = if (deadline == Long.MAX_VALUE) null else Thread({
            try {
                val waitMs = (deadline - System.nanoTime()) / 1_000_000L
                if (waitMs > 0) Thread.sleep(waitMs)
                try {
                    raw.close()
                } catch (ignored: IOException) {
                }
            } catch (e: InterruptedException) {
                // finished in time
            }
        }, "slot-cloud-watchdog").apply {
            isDaemon = true
            start()
        }
        try {
            raw.tcpNoDelay = true
            val address = resolve(target.host, limits, deadline)
            raw.connect(InetSocketAddress(address, target.port), stepTimeout(limits.connectMillis, deadline))
            if (target.tls) socket = startTls(raw, target, limits, deadline)
            val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
            socket.soTimeout = stepTimeout(limits.readMillis, deadline)
            out.write(requestHead(request, target, length))
            if (upload != null) {
                FileInputStream(upload).use { input ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sent += n
                        // The file grew while it was being sent: the length promised is wrong.
                        if (sent > length!!) throw IOException("upload changed while sending")
                        out.write(buf, 0, n)
                        if (deadline != Long.MAX_VALUE && System.nanoTime() > deadline) {
                            throw SocketTimeoutException("time budget spent")
                        }
                    }
                    if (sent != length) throw IOException("upload changed while sending")
                }
            }
            out.flush()
            val input = BufferedInputStream(DeadlineInputStream(socket, limits.readMillis, deadline), 64 * 1024)
            return readResponseStreaming(input, request.method, limits.maxBody, download, maxDownload)
        } catch (e: IOException) {
            // A socket closed by the watchdog surfaces as "Socket closed": report it as the timeout it is.
            if (deadline != Long.MAX_VALUE && System.nanoTime() >= deadline && e !is SocketTimeoutException) {
                throw SocketTimeoutException("time budget spent")
            }
            throw e
        } finally {
            token?.unregister(raw)
            watchdog?.interrupt()
            try {
                socket.close()
            } catch (ignored: IOException) {
            }
            if (socket !== raw) {
                try {
                    raw.close()
                } catch (ignored: IOException) {
                }
            }
        }
    }

    override fun executeRange(
        request: HttpRequest,
        pickSink: (Int, List<Pair<String, String>>) -> OutputStream?,
        maxDownload: Long,
        limits: HttpLimits,
    ): HttpResponse {
        if (request.body != null) throw HttpRefusedException("range request with a body")
        val target = checkRequest(request)
        val start = System.nanoTime()
        val token = CancelScope.current()
        if (token?.reason() != null) throw IOException("sync stopped")
        val deadline = withTokenDeadline(if (limits.totalMillis > 0) start + limits.totalMillis * 1_000_000L else Long.MAX_VALUE, token)

        val raw = Socket()
        var socket: Socket = raw
        if (token != null && !token.register(raw)) throw IOException("sync stopped")
        try {
            raw.tcpNoDelay = true
            val address = resolve(target.host, limits, deadline)
            raw.connect(InetSocketAddress(address, target.port), stepTimeout(limits.connectMillis, deadline))
            if (target.tls) socket = startTls(raw, target, limits, deadline)
            val out = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
            socket.soTimeout = stepTimeout(limits.readMillis, deadline)
            out.write(requestHead(request, target))
            out.flush()
            val input = BufferedInputStream(DeadlineInputStream(socket, limits.readMillis, deadline), 64 * 1024)
            return readResponseRange(input, request.method, limits.maxBody, pickSink, maxDownload)
        } finally {
            token?.unregister(raw)
            try {
                socket.close()
            } catch (ignored: IOException) {
            }
            if (socket !== raw) {
                try {
                    raw.close()
                } catch (ignored: IOException) {
                }
            }
        }
    }

    override fun execute(request: HttpRequest, limits: HttpLimits): HttpResponse {
        val target = checkRequest(request)
        val start = System.nanoTime()
        val token = CancelScope.current()
        if (token?.reason() != null) throw IOException("sync stopped")
        val deadline = withTokenDeadline(if (limits.totalMillis > 0) start + limits.totalMillis * 1_000_000L else Long.MAX_VALUE, token)

        val raw = Socket()
        var socket: Socket = raw
        if (token != null && !token.register(raw)) throw IOException("sync stopped")
        try {
            raw.tcpNoDelay = true
            val address = resolve(target.host, limits, deadline)
            raw.connect(InetSocketAddress(address, target.port), stepTimeout(limits.connectMillis, deadline))
            if (target.tls) socket = startTls(raw, target, limits, deadline)
            val out = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
            socket.soTimeout = stepTimeout(limits.readMillis, deadline)
            out.write(requestHead(request, target))
            request.body?.let { out.write(it) }
            out.flush()
            val input = BufferedInputStream(DeadlineInputStream(socket, limits.readMillis, deadline), 16 * 1024)
            return readResponse(input, request.method, limits.maxBody)
        } finally {
            token?.unregister(raw)
            try {
                socket.close()
            } catch (ignored: IOException) {
            }
            if (socket !== raw) {
                try {
                    raw.close()
                } catch (ignored: IOException) {
                }
            }
        }
    }

    /** The request's deadline, brought forward to the run's time cap (the cancellation token's) when that is sooner. */
    private fun withTokenDeadline(deadline: Long, token: CancelToken?): Long {
        if (token == null) return deadline
        val left = token.remainingNanos()
        if (left == Long.MAX_VALUE) return deadline
        return minOf(deadline, System.nanoTime() + left)
    }

    /** 5c: the lookup still running per host: at most one helper thread for each. */
    private val lookups = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.FutureTask<InetAddress>>()

    /**
     * The host's address. InetAddress.getByName cannot be interrupted or given a timeout, so a
     * name is looked up on a helper thread and waited for at most the connect timeout (or the
     * time left in the overall budget, whichever is smaller; 10 s at least when there is no
     * budget). A literal IP address needs no lookup.
     *
     * The wait is in short steps so that a stopped run (CANCEL SYNC) leaves at once. A lookup
     * that is given up on keeps running; the next request for that host waits for the same one.
     */
    private fun resolve(host: String, limits: HttpLimits, deadline: Long): InetAddress {
        if (isIpLiteral(host)) return resolver(host)
        val waitMs = if (deadline == Long.MAX_VALUE) maxOf(limits.connectMillis, 10_000) else stepTimeout(limits.connectMillis, deadline)
        val end = System.nanoTime() + waitMs * 1_000_000L
        val task = lookup(host)
        while (true) {
            if (CancelScope.stopped() != null) throw IOException("sync stopped")
            val leftMs = (end - System.nanoTime() + 999_999L) / 1_000_000L
            if (leftMs <= 0L) throw SocketTimeoutException("host lookup timed out")
            try {
                return task.get(minOf(leftMs, DNS_STEP_MS), java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                // look at the cancel flag and the time again
            } catch (e: java.util.concurrent.ExecutionException) {
                val cause = e.cause
                if (cause is IOException) throw cause
                throw IOException("host lookup failed: ${cause?.javaClass?.simpleName ?: "error"}")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("interrupted")
            }
        }
    }

    /** The pending lookup of [host], or a new one on its own daemon thread. */
    private fun lookup(host: String): java.util.concurrent.FutureTask<InetAddress> {
        var started: java.util.concurrent.FutureTask<InetAddress>? = null
        val task = lookups.compute(host) { _, old ->
            if (old != null && !old.isDone) old
            else java.util.concurrent.FutureTask<InetAddress> { resolver(host) }.also { started = it }
        }!!
        started?.let { fresh ->
            val thread = Thread({
                try {
                    fresh.run()
                } finally {
                    lookups.remove(host, fresh)
                }
            }, "slot-cloud-dns")
            thread.isDaemon = true
            thread.start()
        }
        return task
    }

    private class Target(val tls: Boolean, val host: String, val port: Int, val hostHeader: String, val requestTarget: String)

    private fun checkRequest(request: HttpRequest): Target {
        val method = request.method
        if (method.isEmpty() || method.length > 32 || !method.all { it in 'A'..'Z' }) {
            throw HttpRefusedException("bad method")
        }
        val url = request.url
        if (url.rawUserInfo != null) throw HttpRefusedException("user info in URL")
        if (url.rawFragment != null) throw HttpRefusedException("fragment in URL")
        val scheme = url.scheme?.lowercase(Locale.ROOT) ?: throw HttpRefusedException("no scheme")
        val host = url.host?.takeIf { it.isNotEmpty() } ?: throw HttpRefusedException("no host")
        val tls = when (scheme) {
            "https" -> true
            "http" -> if (cleartextAllowed(host)) false else throw HttpRefusedException("http:// is only allowed to this device; use https")
            else -> throw HttpRefusedException("unsupported scheme")
        }
        val port = if (url.port == -1) (if (tls) 443 else 80) else url.port
        if (port !in 1..65535) throw HttpRefusedException("bad port")
        val bareHost = host.removePrefix("[").removeSuffix("]")
        val hostPart = if (bareHost.contains(':')) "[$bareHost]" else bareHost
        val defaultPort = if (tls) 443 else 80
        val hostHeader = if (port == defaultPort) hostPart else "$hostPart:$port"
        val path = url.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        if (!path.startsWith("/")) throw HttpRefusedException("relative path")
        val requestTarget = if (url.rawQuery != null) "$path?${url.rawQuery}" else path
        if (!isPrintableAscii(requestTarget) || requestTarget.contains(' ')) throw HttpRefusedException("unencoded path")
        for ((name, value) in request.headers) {
            if (name.isEmpty() || !name.all { it.isLetterOrDigit() && it.code < 128 || it == '-' }) {
                throw HttpRefusedException("bad header name")
            }
            if (!isPrintableAscii(value)) throw HttpRefusedException("bad header value")
            if (name.lowercase(Locale.ROOT) in RESERVED_HEADERS) throw HttpRefusedException("reserved header")
        }
        return Target(tls, bareHost, port, hostHeader, requestTarget)
    }

    private fun startTls(raw: Socket, target: Target, limits: HttpLimits, deadline: Long): SSLSocket {
        val ssl = sslSocketFactory().createSocket(raw, target.host, target.port, true) as SSLSocket
        val params = ssl.sslParameters
        params.endpointIdentificationAlgorithm = "HTTPS"
        ssl.sslParameters = params
        ssl.useClientMode = true
        ssl.soTimeout = stepTimeout(limits.readMillis, deadline)
        ssl.startHandshake()
        // Explicit: a bare SSLSocket never checks that the certificate belongs to the host.
        if (!hostnameVerifier().verify(target.host, ssl.session)) {
            try {
                ssl.close()
            } catch (ignored: IOException) {
            }
            throw SSLPeerUnverifiedException("certificate does not match ${target.host}")
        }
        return ssl
    }

    private fun requestHead(request: HttpRequest, target: Target, streamedLength: Long? = null): ByteArray {
        val sb = StringBuilder(256)
        sb.append(request.method).append(' ').append(target.requestTarget).append(" HTTP/1.1\r\n")
        sb.append("Host: ").append(target.hostHeader).append("\r\n")
        for ((name, value) in request.headers) sb.append(name).append(": ").append(value).append("\r\n")
        request.body?.let { sb.append("Content-Length: ").append(it.size).append("\r\n") }
        if (request.body == null && streamedLength != null) sb.append("Content-Length: ").append(streamedLength).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    companion object {
        private val RESERVED_HEADERS = setOf("host", "content-length", "connection", "transfer-encoding")
        /** 5c: how often a host lookup wait looks at the cancel flag. */
        private const val DNS_STEP_MS = 100L
        private const val MAX_LINE = 8 * 1024
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_HEADERS = 100
        private const val MAX_INTERIM = 5

        /** The default cleartext policy: loopback only. */
        fun isLoopbackHost(host: String): Boolean {
            val h = host.removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
            return h == "127.0.0.1" || h == "localhost"
        }

        private fun isIpLiteral(host: String): Boolean =
            host.contains(':') || (host.isNotEmpty() && host.all { it in '0'..'9' || it == '.' })

        private fun isPrintableAscii(s: String): Boolean = s.all { it.code in 0x20..0x7e || it == '\t' }

        /** min(step, time left before [deadline]); throws when the budget is spent. */
        internal fun stepTimeout(stepMillis: Int, deadline: Long): Int {
            if (deadline == Long.MAX_VALUE) return stepMillis
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0) throw SocketTimeoutException("time budget spent")
            return minOf(stepMillis.toLong(), left).toInt().coerceAtLeast(1)
        }

        /** Parses one response from [input]. [method] decides whether a body follows (not for HEAD). */
        internal fun readResponse(input: InputStream, method: String, maxBody: Int): HttpResponse {
            val head = readHead(input)
            val body = readBody(input, method, head.status, head.headers, maxBody)
            return HttpResponse(head.status, head.reason, head.headers, body)
        }

        /**
         * [readResponse], but a 200 answer to anything but HEAD has its body copied to [sink] (at
         * most [maxStream] bytes) instead of read into memory; other answers are read as usual.
         */
        internal fun readResponseStreaming(
            input: InputStream,
            method: String,
            maxBody: Int,
            sink: OutputStream?,
            maxStream: Long,
        ): HttpResponse {
            val head = readHead(input)
            if (sink == null || head.status != 200 || method == "HEAD") {
                return HttpResponse(head.status, head.reason, head.headers, readBody(input, method, head.status, head.headers, maxBody))
            }
            streamBody(input, head.headers, sink, maxStream)
            return HttpResponse(head.status, head.reason, head.headers, ByteArray(0))
        }

        /**
         * [readResponse], but a 200 or 206 answer to anything but HEAD has its body copied to the
         * stream [pickSink] returns (at most [maxStream] bytes) instead of read into memory. A
         * null from [pickSink] reads the body as usual. Other answers are read as usual.
         */
        internal fun readResponseRange(
            input: InputStream,
            method: String,
            maxBody: Int,
            pickSink: (Int, List<Pair<String, String>>) -> OutputStream?,
            maxStream: Long,
        ): HttpResponse {
            val head = readHead(input)
            val streamable = method != "HEAD" && (head.status == 200 || head.status == 206)
            val sink = if (streamable) pickSink(head.status, head.headers) else null
            if (sink == null) {
                return HttpResponse(head.status, head.reason, head.headers, readBody(input, method, head.status, head.headers, maxBody))
            }
            streamBody(input, head.headers, sink, maxStream)
            return HttpResponse(head.status, head.reason, head.headers, ByteArray(0))
        }

        private class Head(val status: Int, val reason: String, val headers: List<Pair<String, String>>)

        /** The status line and headers of the final (non-1xx) response. */
        private fun readHead(input: InputStream): Head {
            var headerBytes = 0
            var interim = 0
            while (true) {
                val statusLine = readLine(input) ?: throw HttpProtocolException("no response")
                headerBytes += statusLine.length
                val status = parseStatus(statusLine)
                val headers = ArrayList<Pair<String, String>>()
                while (true) {
                    val line = readLine(input) ?: throw HttpProtocolException("headers cut off")
                    if (line.isEmpty()) break
                    headerBytes += line.length
                    if (headerBytes > MAX_HEADER_BYTES || headers.size >= MAX_HEADERS) {
                        throw HttpBodyTooLargeException("response headers too large")
                    }
                    val colon = line.indexOf(':')
                    if (colon <= 0 || line[0] == ' ' || line[0] == '\t') throw HttpProtocolException("bad header line")
                    headers += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
                }
                // 1xx interim answers (100 Continue, 102 Processing) precede the real one.
                if (status.first in 100..199) {
                    if (++interim > MAX_INTERIM) throw HttpProtocolException("too many interim responses")
                    continue
                }
                return Head(status.first, status.second, headers)
            }
        }

        /** Copies one body (chunked, Content-Length or to EOF) to [sink], at most [max] bytes. */
        private fun streamBody(input: InputStream, headers: List<Pair<String, String>>, sink: OutputStream, max: Long) {
            val buf = ByteArray(64 * 1024)
            fun copy(n: Long) {
                var left = n
                while (left > 0) {
                    val r = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (r < 0) throw EOFException("body cut off with $left bytes to go")
                    sink.write(buf, 0, r)
                    left -= r
                }
            }
            val te = headers.lastOrNull { it.first.equals("Transfer-Encoding", ignoreCase = true) }?.second
            if (te != null) {
                val last = te.substringAfterLast(',').trim().lowercase(Locale.ROOT)
                if (last != "chunked") throw HttpProtocolException("unsupported transfer coding")
                var total = 0L
                while (true) {
                    val line = readLine(input) ?: throw HttpProtocolException("chunked body cut off")
                    val hex = line.substringBefore(';').trim()
                    if (hex.isEmpty() || hex.length > 8 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                        throw HttpProtocolException("bad chunk size")
                    }
                    val size = hex.toLong(16)
                    if (size == 0L) break
                    total += size
                    if (total > max) throw HttpBodyTooLargeException("chunked body is over the $max byte cap")
                    copy(size)
                    val end = readLine(input) ?: throw HttpProtocolException("chunk not terminated")
                    if (end.isNotEmpty()) throw HttpProtocolException("chunk not terminated")
                }
                var trailerBytes = 0
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    trailerBytes += line.length
                    if (trailerBytes > MAX_HEADER_BYTES) throw HttpBodyTooLargeException("trailers too large")
                }
                return
            }
            val lengths = headers.filter { it.first.equals("Content-Length", ignoreCase = true) }
                .map { it.second.trim() }.distinct()
            if (lengths.size > 1) throw HttpProtocolException("conflicting Content-Length")
            if (lengths.size == 1) {
                val text = lengths[0]
                if (text.isEmpty() || text.length > 18 || !text.all { it in '0'..'9' }) {
                    throw HttpProtocolException("bad Content-Length")
                }
                val n = text.toLong()
                if (n > max) throw HttpBodyTooLargeException("body of $n bytes is over the $max byte cap")
                copy(n)
                return
            }
            var total = 0L
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                total += r
                if (total > max) throw HttpBodyTooLargeException("body is over the $max byte cap")
                sink.write(buf, 0, r)
            }
        }

        private fun parseStatus(line: String): Pair<Int, String> {
            if (!line.startsWith("HTTP/1.")) throw HttpProtocolException("bad status line")
            val firstSpace = line.indexOf(' ')
            if (firstSpace < 0) throw HttpProtocolException("bad status line")
            val rest = line.substring(firstSpace + 1)
            val codeText = rest.substringBefore(' ')
            val code = codeText.toIntOrNull()
            if (codeText.length != 3 || code == null || code < 100) throw HttpProtocolException("bad status code")
            val reason = if (rest.length > 3) rest.substring(3).trim() else ""
            return code to reason
        }

        private fun readBody(
            input: InputStream,
            method: String,
            status: Int,
            headers: List<Pair<String, String>>,
            maxBody: Int,
        ): ByteArray {
            if (method == "HEAD" || status == 204 || status == 304) return ByteArray(0)
            val te = headers.lastOrNull { it.first.equals("Transfer-Encoding", ignoreCase = true) }?.second
            if (te != null) {
                val last = te.substringAfterLast(',').trim().lowercase(Locale.ROOT)
                if (last != "chunked") throw HttpProtocolException("unsupported transfer coding")
                return readChunked(input, maxBody)
            }
            val lengths = headers.filter { it.first.equals("Content-Length", ignoreCase = true) }
                .map { it.second.trim() }.distinct()
            if (lengths.size > 1) throw HttpProtocolException("conflicting Content-Length")
            if (lengths.size == 1) {
                val text = lengths[0]
                if (text.isEmpty() || text.length > 18 || !text.all { it in '0'..'9' }) {
                    throw HttpProtocolException("bad Content-Length")
                }
                val n = text.toLong()
                if (n > maxBody) throw HttpBodyTooLargeException("body of $n bytes is over the $maxBody byte cap")
                return readExactly(input, n.toInt())
            }
            // No length: the body runs until the server closes the connection.
            return readToEof(input, maxBody)
        }

        private fun readChunked(input: InputStream, maxBody: Int): ByteArray {
            val out = ByteArrayOutputStream()
            while (true) {
                val line = readLine(input) ?: throw HttpProtocolException("chunked body cut off")
                val hex = line.substringBefore(';').trim()
                if (hex.isEmpty() || hex.length > 8 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                    throw HttpProtocolException("bad chunk size")
                }
                val size = hex.toLong(16)
                if (size == 0L) break
                if (out.size() + size > maxBody) throw HttpBodyTooLargeException("chunked body is over the $maxBody byte cap")
                out.write(readExactly(input, size.toInt()))
                val end = readLine(input) ?: throw HttpProtocolException("chunk not terminated")
                if (end.isNotEmpty()) throw HttpProtocolException("chunk not terminated")
            }
            // Trailers, ignored, up to the empty line.
            var trailerBytes = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                trailerBytes += line.length
                if (trailerBytes > MAX_HEADER_BYTES) throw HttpBodyTooLargeException("trailers too large")
            }
            return out.toByteArray()
        }

        private fun readExactly(input: InputStream, n: Int): ByteArray {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) throw EOFException("body cut off after $off of $n bytes")
                off += r
            }
            return buf
        }

        private fun readToEof(input: InputStream, maxBody: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                if (out.size() + r > maxBody) throw HttpBodyTooLargeException("body is over the $maxBody byte cap")
                out.write(buf, 0, r)
            }
            return out.toByteArray()
        }

        /** One CRLF (or bare LF) terminated line in ISO-8859-1, without the terminator; null at EOF before any byte. */
        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) {
                    if (sb.isEmpty()) return null
                    throw HttpProtocolException("line cut off")
                }
                if (b == '\n'.code) break
                if (sb.length >= MAX_LINE) throw HttpBodyTooLargeException("response line too long")
                sb.append(b.toChar())
            }
            if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
            return sb.toString()
        }
    }

    /**
     * Reads from [socket], setting the socket timeout before each read to the per-read limit or
     * the time left in the overall budget, whichever is smaller.
     */
    private class DeadlineInputStream(
        private val socket: Socket,
        private val readMillis: Int,
        private val deadline: Long,
    ) : InputStream() {
        private val inner: InputStream = socket.getInputStream()

        override fun read(): Int {
            socket.soTimeout = stepTimeout(readMillis, deadline)
            return inner.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            socket.soTimeout = stepTimeout(readMillis, deadline)
            return inner.read(b, off, len)
        }

        override fun close() = inner.close()
    }
}
