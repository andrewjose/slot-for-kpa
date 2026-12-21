package fyi.slot.konkr.saves.cloud

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** One request as [RawServer] received it: request line + headers, and the body (Content-Length only). */
internal class RawRequest(val head: String, val body: ByteArray) {
    val requestLine: String get() = head.substringBefore("\r\n")

    /** All header lines after the request line. */
    val headerLines: List<String> get() = head.split("\r\n").drop(1).filter { it.isNotEmpty() }

    fun header(name: String): String? = headerLines
        .firstOrNull { it.substringBefore(':').trim().equals(name, ignoreCase = true) }
        ?.substringAfter(':')?.trim()
}

/**
 * A scripted HTTP server on 127.0.0.1 over a plain ServerSocket: [respond] gets each request and
 * the socket and writes whatever bytes it likes (bad framing, slow trickles, silence).
 */
internal class RawServer(private val respond: (RawRequest, Socket) -> Unit) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    val requests = CopyOnWriteArrayList<RawRequest>()

    /** Connections accepted, including ones that sent nothing. */
    @Volatile
    var connections = 0

    init {
        val t = Thread {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                connections++
                try {
                    socket.soTimeout = 5_000
                    val request = readRequest(socket.getInputStream())
                    if (request != null) {
                        requests += request
                        respond(request, socket)
                        socket.getOutputStream().flush()
                    }
                } catch (e: Exception) {
                    // the client went away; the test looks at what it got
                } finally {
                    try {
                        socket.close()
                    } catch (e: IOException) {
                    }
                }
            }
        }
        t.isDaemon = true
        t.start()
    }

    override fun close() {
        server.close()
    }

    companion object {
        fun reply(text: String): (RawRequest, Socket) -> Unit = { _, socket ->
            socket.getOutputStream().write(text.toByteArray(Charsets.ISO_8859_1))
        }

        private fun readRequest(input: InputStream): RawRequest? {
            val head = ByteArrayOutputStream()
            var matched = 0
            val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
            while (matched < 4) {
                val b = input.read()
                if (b < 0) return null
                head.write(b)
                matched = if (b.toByte() == end[matched]) matched + 1 else if (b == '\r'.code) 1 else 0
            }
            val text = head.toString("ISO-8859-1").removeSuffix("\r\n\r\n")
            val req = RawRequest(text, ByteArray(0))
            val length = req.header("Content-Length")?.toIntOrNull() ?: 0
            val body = ByteArray(length)
            var off = 0
            while (off < length) {
                val r = input.read(body, off, length - off)
                if (r < 0) break
                off += r
            }
            return RawRequest(text, body)
        }
    }
}

class MiniHttpTest {
    private val servers = ArrayList<RawServer>()

    @After
    fun closeServers() {
        servers.forEach { it.close() }
    }

    private fun server(respond: (RawRequest, Socket) -> Unit): RawServer = RawServer(respond).also { servers += it }

    private fun url(s: RawServer, path: String = "/x"): URI = URI("http://127.0.0.1:${s.port}$path")

    private val limits = HttpLimits(connectMillis = 2_000, readMillis = 3_000, totalMillis = 0, maxBody = 1024)

    private fun get(s: RawServer, method: String = "GET", l: HttpLimits = limits): HttpResponse =
        MiniHttp().execute(HttpRequest(method, url(s)), l)

    @Test
    fun readsContentLengthBodyAndHeadersCaseInsensitively() {
        val s = server(RawServer.reply("HTTP/1.1 200 OK\r\nContent-Length: 5\r\nETag: \"abc\"\r\n\r\nhello"))
        val r = get(s)
        assertEquals(200, r.status)
        assertEquals("OK", r.reason)
        assertEquals("\"abc\"", r.header("etag"))
        assertEquals("5", r.header("CONTENT-LENGTH"))
        assertEquals("hello", String(r.body))
    }

    @Test
    fun writesTheRequestLineHostLengthAndBody() {
        val s = server(RawServer.reply("HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n"))
        val r = MiniHttp().execute(
            HttpRequest("PUT", url(s, "/a%20b/c%5B1%5D.srm"), listOf("If-None-Match" to "*", "X-Test" to "1"), "abc".toByteArray()),
            limits,
        )
        assertEquals(201, r.status)
        val req = s.requests.single()
        assertEquals("PUT /a%20b/c%5B1%5D.srm HTTP/1.1", req.requestLine)
        assertEquals("127.0.0.1:${s.port}", req.header("Host"))
        assertEquals("3", req.header("Content-Length"))
        assertEquals("close", req.header("Connection"))
        assertEquals("*", req.header("If-None-Match"))
        assertEquals("1", req.header("X-Test"))
        assertEquals("abc", String(req.body))
    }

    @Test
    fun noBodyMeansNoContentLength() {
        val s = server(RawServer.reply("HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n"))
        MiniHttp().execute(HttpRequest("MKCOL", url(s, "/dir/")), limits)
        val req = s.requests.single()
        assertEquals("MKCOL /dir/ HTTP/1.1", req.requestLine)
        assertNull(req.header("Content-Length"))
    }

    @Test
    fun anyMethodIsSent() {
        val s = server(RawServer.reply("HTTP/1.1 207 Multi-Status\r\nContent-Length: 2\r\n\r\nok"))
        for (m in listOf("PROPFIND", "COPY", "OPTIONS")) {
            assertEquals(207, MiniHttp().execute(HttpRequest(m, url(s)), limits).status)
        }
        assertEquals(listOf("PROPFIND", "COPY", "OPTIONS"), s.requests.map { it.requestLine.substringBefore(' ') })
    }

    @Test
    fun decodesChunkedBodiesWithExtensionsAndTrailers() {
        val s = server(
            RawServer.reply(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
                    "5;name=value\r\nhello\r\n6\r\n world\r\nA\r\n0123456789\r\n0\r\nX-Trailer: y\r\n\r\n",
            ),
        )
        assertEquals("hello world0123456789", String(get(s).body))
    }

    @Test
    fun chunkedBodyOverTheCapIsRefused() {
        val s = server(RawServer.reply("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n8\r\n01234567\r\n8\r\n89abcdef\r\n0\r\n\r\n"))
        try {
            get(s, l = HttpLimits(2_000, 3_000, 0, maxBody = 10))
            fail("expected the cap to trip")
        } catch (e: HttpBodyTooLargeException) {
        }
    }

    @Test
    fun contentLengthOverTheCapIsRefusedBeforeReading() {
        val s = server(RawServer.reply("HTTP/1.1 200 OK\r\nContent-Length: 999999\r\n\r\nxx"))
        try {
            get(s, l = HttpLimits(2_000, 3_000, 0, maxBody = 10))
            fail("expected the cap to trip")
        } catch (e: HttpBodyTooLargeException) {
        }
    }

    @Test
    fun bodyWithoutLengthRunsToEof() {
        val s = server(RawServer.reply("HTTP/1.0 200 OK\r\n\r\nuntil the end"))
        assertEquals("until the end", String(get(s).body))
    }

    @Test
    fun eofBodyOverTheCapIsRefused() {
        val s = server(RawServer.reply("HTTP/1.0 200 OK\r\n\r\n" + "x".repeat(50)))
        try {
            get(s, l = HttpLimits(2_000, 3_000, 0, maxBody = 10))
            fail("expected the cap to trip")
        } catch (e: HttpBodyTooLargeException) {
        }
    }

    @Test
    fun headReadsNoBodyEvenWithContentLength() {
        // The server keeps the connection open; reading a body would hang until it closes.
        val s = server { _, socket ->
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 8\r\nETag: \"e\"\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
            Thread.sleep(2_500)
        }
        val t0 = System.nanoTime()
        val r = get(s, method = "HEAD")
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(200, r.status)
        assertEquals("8", r.header("Content-Length"))
        assertEquals(0, r.body.size)
        assertTrue("HEAD waited for a body ($ms ms)", ms < 2_000)
    }

    @Test
    fun noContentAndNotModifiedHaveNoBody() {
        for (status in listOf("204 No Content", "304 Not Modified")) {
            val s = server { _, socket ->
                socket.getOutputStream().write("HTTP/1.1 $status\r\n\r\n".toByteArray())
                socket.getOutputStream().flush()
                Thread.sleep(2_500)
            }
            val t0 = System.nanoTime()
            val r = get(s)
            assertEquals(status.substringBefore(' ').toInt(), r.status)
            assertEquals(0, r.body.size)
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000)
        }
    }

    @Test
    fun interimResponsesAreSkipped() {
        val s = server(RawServer.reply("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\nok"))
        val r = get(s)
        assertEquals(201, r.status)
        assertEquals("ok", String(r.body))
    }

    @Test
    fun tooManyInterimResponsesAreRefused() {
        val five = "HTTP/1.1 102 Processing\r\n\r\n".repeat(5)
        val ok = server(RawServer.reply(five + "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"))
        assertEquals(200, get(ok).status)
        val six = "HTTP/1.1 102 Processing\r\n\r\n".repeat(6)
        val bad = server(RawServer.reply(six + "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"))
        try {
            get(bad)
            fail("expected a protocol error")
        } catch (e: HttpProtocolException) {
            assertTrue(e.message!!.contains("interim"))
        }
    }

    @Test
    fun statusLineWithoutReasonIsAccepted() {
        // com.sun.net.httpserver writes "HTTP/1.1 207 " for codes it has no phrase for.
        val s = server(RawServer.reply("HTTP/1.1 207 \r\nContent-Length: 2\r\n\r\nok"))
        val r = get(s)
        assertEquals(207, r.status)
        assertEquals("", r.reason)
        val bare = server(RawServer.reply("HTTP/1.1 204\r\n\r\n"))
        assertEquals(204, get(bare).status)
    }

    @Test
    fun badResponsesAreProtocolErrors() {
        for (text in listOf("HELLO\r\n\r\n", "HTTP/1.1 2x0 OK\r\n\r\n", "HTTP/1.1 200 OK\r\nno colon here\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\nabc",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n")) {
            val s = server(RawServer.reply(text))
            try {
                get(s)
                fail("accepted: $text")
            } catch (e: HttpProtocolException) {
            }
        }
    }

    @Test
    fun truncatedBodyFails() {
        val s = server(RawServer.reply("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc"))
        try {
            get(s)
            fail("accepted a short body")
        } catch (e: IOException) {
        }
    }

    @Test
    fun cleartextOnlyToLoopback() {
        for (u in listOf("http://100.64.0.1:8080/x", "http://example.com/", "http://pc.tail1234.ts.net/", "ftp://127.0.0.1/x")) {
            try {
                MiniHttp().execute(HttpRequest("GET", URI(u)), limits)
                fail("not refused: $u")
            } catch (e: HttpRefusedException) {
            }
        }
        assertTrue(MiniHttp.isLoopbackHost("127.0.0.1"))
        assertTrue(MiniHttp.isLoopbackHost("LOCALHOST"))
        assertFalse(MiniHttp.isLoopbackHost("127.0.0.1.evil.com"))
        assertFalse(MiniHttp.isLoopbackHost("100.64.0.1"))
        // A wider policy (the WG5 option) is a constructor argument.
        val s = server(RawServer.reply("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"))
        val strict = MiniHttp(cleartextAllowed = { false })
        try {
            strict.execute(HttpRequest("GET", url(s)), limits)
            fail("policy ignored")
        } catch (e: HttpRefusedException) {
        }
        assertEquals(0, s.connections)
    }

    @Test
    fun malformedRequestsAreRefusedBeforeConnecting() {
        val s = server(RawServer.reply("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"))
        val bad = listOf(
            HttpRequest("GET", url(s), listOf("X-Evil" to "a\r\nInjected: yes")),
            HttpRequest("GET", url(s), listOf("Bad Name" to "v")),
            HttpRequest("GET", url(s), listOf("Host" to "other")),
            HttpRequest("GET", url(s), listOf("Content-Length" to "5")),
            HttpRequest("get", url(s)),
            HttpRequest("GET", URI("http://user:pw@127.0.0.1:${s.port}/x")),
            HttpRequest("GET", URI("http://127.0.0.1:${s.port}/x#frag")),
        )
        for (req in bad) {
            try {
                MiniHttp().execute(req, limits)
                fail("not refused: ${req.method} ${req.url}")
            } catch (e: HttpRefusedException) {
                assertFalse("the message must not echo credentials", e.message.orEmpty().contains("pw"))
            }
        }
        Thread.sleep(100)
        assertEquals(0, s.connections)
    }

    @Test
    fun readTimeoutFires() {
        val s = server { _, _ -> Thread.sleep(4_000) }
        val t0 = System.nanoTime()
        try {
            get(s, l = HttpLimits(2_000, readMillis = 300, totalMillis = 0, maxBody = 1024))
            fail("no timeout")
        } catch (e: SocketTimeoutException) {
        }
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_500)
    }

    @Test
    fun hostLookupIsBoundedByTheBudget() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val http = MiniHttp(
            cleartextAllowed = { true },
            resolver = { _ ->
                gate.await(30, java.util.concurrent.TimeUnit.SECONDS)
                java.net.InetAddress.getLoopbackAddress()
            },
        )
        val t0 = System.nanoTime()
        try {
            http.execute(HttpRequest("GET", URI("http://slow.example.test:1/")), HttpLimits(2_000, 2_000, totalMillis = 500, maxBody = 1024))
            fail("no timeout")
        } catch (e: SocketTimeoutException) {
            assertTrue(e.message!!.contains("lookup"))
        } finally {
            gate.countDown()
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 1_500)
    }

    private fun stalledResolver(gate: java.util.concurrent.CountDownLatch, calls: java.util.concurrent.atomic.AtomicInteger) =
        MiniHttp(
            cleartextAllowed = { true },
            resolver = { _ ->
                calls.incrementAndGet()
                gate.await(30, java.util.concurrent.TimeUnit.SECONDS)
                throw java.net.UnknownHostException("gone")
            },
        )

    private fun lookupOnly(http: MiniHttp, totalMillis: Long) = http.execute(
        HttpRequest("GET", URI("http://slow.example.test:1/")),
        HttpLimits(5_000, 5_000, totalMillis = totalMillis, maxBody = 1024),
    )

    @Test
    fun cancelEndsAHostLookupWait() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val http = stalledResolver(gate, java.util.concurrent.atomic.AtomicInteger())
        val token = CancelToken(0)
        Thread { Thread.sleep(200); token.cancel() }.start()
        val t0 = System.nanoTime()
        try {
            CancelScope.with(token) { lookupOnly(http, 0) }
            fail("not stopped")
        } catch (e: java.io.IOException) {
            assertEquals("sync stopped", e.message)
        } finally {
            gate.countDown()
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 1_500)
    }

    @Test
    fun onlyOneLookupRunsPerHost() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val http = stalledResolver(gate, calls)
        repeat(3) {
            try {
                lookupOnly(http, 150)
                fail("no timeout")
            } catch (e: SocketTimeoutException) {
            }
        }
        assertEquals(1, calls.get())
        gate.countDown()
        // Once it has finished, its answer is not kept: the next request asks again.
        repeat(100) {
            if (calls.get() < 2) {
                try { lookupOnly(http, 1_000) } catch (e: java.io.IOException) {}
                Thread.sleep(10)
            }
        }
        assertTrue(calls.get() >= 2)
    }

    @Test
    fun totalBudgetBoundsATrickle() {
        // One byte every 100 ms never trips the 5 s per-read limit; the 600 ms budget must.
        val s = server { _, socket ->
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nX-Slow: ".toByteArray())
            repeat(100) {
                out.write('a'.code)
                out.flush()
                Thread.sleep(100)
            }
        }
        val t0 = System.nanoTime()
        try {
            get(s, l = HttpLimits(2_000, readMillis = 5_000, totalMillis = 600, maxBody = 1024))
            fail("no timeout")
        } catch (e: SocketTimeoutException) {
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 2_500)
    }

    @Test
    fun connectionRefusedIsAnIoException() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        try {
            MiniHttp().execute(HttpRequest("GET", URI("http://127.0.0.1:$port/")), limits)
            fail("connected to a closed port")
        } catch (e: IOException) {
        }
    }

    // ---- TLS: hostname verification is explicit -------------------------------------------------

    @Test
    fun tlsHostnameMismatchIsRefusedBeforeAnyRequestByte() {
        val s = server(RawServer.reply("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"))
        val factory = PlainSslFactory()
        val asked = ArrayList<String>()
        val http = MiniHttp(
            sslSocketFactory = { factory },
            hostnameVerifier = { HostnameVerifier { host, _ -> asked += host; false } },
        )
        try {
            http.execute(HttpRequest("GET", URI("https://127.0.0.1:${s.port}/x")), limits)
            fail("unverified host accepted")
        } catch (e: SSLPeerUnverifiedException) {
        }
        assertEquals(listOf("127.0.0.1"), asked)
        val socket = factory.last!!
        assertEquals(1, socket.handshakes)
        assertEquals("HTTPS", socket.params.endpointIdentificationAlgorithm)
        Thread.sleep(200)
        assertTrue("no request may be sent", s.requests.isEmpty())
    }

    @Test
    fun tlsVerifiedHostProceeds() {
        val s = server(RawServer.reply("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"))
        val factory = PlainSslFactory()
        val http = MiniHttp(sslSocketFactory = { factory }, hostnameVerifier = { HostnameVerifier { _, _ -> true } })
        val r = http.execute(HttpRequest("GET", URI("https://127.0.0.1:${s.port}/x")), limits)
        assertEquals(200, r.status)
        assertArrayEquals("ok".toByteArray(), r.body)
        assertEquals("127.0.0.1:${s.port}", s.requests.single().header("Host"))
    }
}

/** An "SSL" socket that does no TLS at all: it records what MiniHttp asked of it and passes bytes through. */
private class PlainSslSocket(private val raw: Socket) : SSLSocket() {
    var params = SSLParameters()
    var handshakes = 0

    private val session: SSLSession = Proxy.newProxyInstance(
        SSLSession::class.java.classLoader,
        arrayOf(SSLSession::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getPeerHost" -> "127.0.0.1"
            "toString" -> "stub-session"
            "hashCode" -> 0
            "equals" -> false
            else -> throw UnsupportedOperationException(method.name)
        }
    } as SSLSession

    override fun getSSLParameters(): SSLParameters = params
    override fun setSSLParameters(p: SSLParameters) {
        params = p
    }

    override fun getInputStream(): InputStream = raw.getInputStream()
    override fun getOutputStream(): OutputStream = raw.getOutputStream()
    override fun close() = raw.close()
    override fun setSoTimeout(timeout: Int) {
        raw.soTimeout = timeout
    }

    override fun getSoTimeout(): Int = raw.soTimeout
    override fun startHandshake() {
        handshakes++
    }

    override fun getSession(): SSLSession = session
    override fun getSupportedCipherSuites(): Array<String> = arrayOf()
    override fun getEnabledCipherSuites(): Array<String> = arrayOf()
    override fun setEnabledCipherSuites(suites: Array<String>) {}
    override fun getSupportedProtocols(): Array<String> = arrayOf()
    override fun getEnabledProtocols(): Array<String> = arrayOf()
    override fun setEnabledProtocols(protocols: Array<String>) {}
    override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) {}
    override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) {}
    override fun setUseClientMode(mode: Boolean) {}
    override fun getUseClientMode(): Boolean = true
    override fun setNeedClientAuth(need: Boolean) {}
    override fun getNeedClientAuth(): Boolean = false
    override fun setWantClientAuth(want: Boolean) {}
    override fun getWantClientAuth(): Boolean = false
    override fun setEnableSessionCreation(flag: Boolean) {}
    override fun getEnableSessionCreation(): Boolean = true
}

private class PlainSslFactory : SSLSocketFactory() {
    var last: PlainSslSocket? = null

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        PlainSslSocket(s).also { last = it }

    override fun getDefaultCipherSuites(): Array<String> = arrayOf()
    override fun getSupportedCipherSuites(): Array<String> = arrayOf()
    override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        throw UnsupportedOperationException()

    override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        throw UnsupportedOperationException()
}
