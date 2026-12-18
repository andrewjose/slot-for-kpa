package fyi.slot.konkr.saves.cloud

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An in-memory WebDAV server on a plain java.net.ServerSocket (com.sun.net.httpserver is not on the
 * Android unit-test classpath) that behaves like
 * tools/save-server/save_server.py for everything the fixtures cover (Basic test/secret,
 * sha256 ETags, If-Match / If-None-Match: *, MKCOL 405/409, COPY Overwrite: F, DELETE 405,
 * traversal 403). It records every request exactly as received.
 */
internal class FakeDavServer(
    private val user: String = "test",
    private val password: String = "secret",
    /** Send non-empty bodies chunked instead of with Content-Length. */
    var chunked: Boolean = false,
) : AutoCloseable {
    class Recorded(val method: String, val rawPath: String, private val headers: Map<String, List<String>>, val body: ByteArray) {
        fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]?.firstOrNull()
        fun has(name: String): Boolean = headers.containsKey(name.lowercase(Locale.ROOT))
    }

    val requests = CopyOnWriteArrayList<Recorded>()
    val files = HashMap<String, ByteArray>()
    val dirs = HashSet<String>().apply { add("/") }
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    val url: String get() = "http://127.0.0.1:$port/"

    init {
        val t = Thread {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                try {
                    socket.soTimeout = 5_000
                    handle(socket)
                } catch (e: Exception) {
                    // the client went away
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

    /** One request per connection (the client always sends Connection: close, and we answer with it too). */
    private fun handle(socket: Socket) {
        val input = socket.getInputStream()
        val ex = Exchange(socket)
        val rec = readRequest(input) ?: return
        requests += rec
        try {
            synchronized(this) { respond(ex, rec) }
        } catch (e: Exception) {
            if (!ex.sent) send(ex, 500)
        }
        socket.getOutputStream().flush()
    }

    private class Exchange(val socket: Socket) {
        var sent = false
    }

    private fun readLine(input: InputStream): String? {
        val sb = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.size() == 0) null else sb.toString("ISO-8859-1")
            if (b == '\n'.code) return sb.toString("ISO-8859-1").removeSuffix("\r")
            sb.write(b)
        }
    }

    private fun readRequest(input: InputStream): Recorded? {
        val line = readLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 3) return null
        val headers = LinkedHashMap<String, MutableList<String>>()
        while (true) {
            val h = readLine(input) ?: return null
            if (h.isEmpty()) break
            val name = h.substringBefore(':').trim().lowercase(Locale.ROOT)
            headers.getOrPut(name) { ArrayList() } += h.substringAfter(':').trim()
        }
        val body = ByteArrayOutputStream()
        if (headers["transfer-encoding"]?.any { it.contains("chunked", ignoreCase = true) } == true) {
            while (true) {
                val size = readLine(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: return null
                if (size == 0) {
                    while (readLine(input).let { it != null && it.isNotEmpty() }) { /* trailers */ }
                    break
                }
                body.write(readFully(input, size))
                readLine(input) // CRLF after the chunk
            }
        } else {
            val length = headers["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
            body.write(readFully(input, length))
        }
        return Recorded(parts[0], parts[1].substringBefore('?'), headers, body.toByteArray())
    }

    private fun readFully(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val r = input.read(buf, off, length - off)
            if (r < 0) break
            off += r
        }
        return buf
    }

    private fun respond(ex: Exchange, rec: Recorded) {
        val expected = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())
        if (rec.header("Authorization") != expected) {
            return send(ex, 401, mapOf("WWW-Authenticate" to "Basic realm=\"slot-saves\""))
        }
        val key = keyOf(rec.rawPath) ?: return send(ex, 403)
        when (rec.method) {
            "OPTIONS" -> send(ex, 200, mapOf("DAV" to "1", "Allow" to ALLOW))
            "MKCOL" -> when {
                rec.body.isNotEmpty() -> send(ex, 415)
                key in dirs || key in files -> send(ex, 405, mapOf("Allow" to ALLOW))
                parentOf(key) !in dirs -> send(ex, 409)
                else -> {
                    dirs += key
                    send(ex, 201)
                }
            }
            "PUT" -> {
                if (parentOf(key) !in dirs) return send(ex, 409)
                if (key in dirs) return send(ex, 405, mapOf("Allow" to ALLOW))
                val cur = files[key]
                val ifMatch = rec.header("If-Match")?.trim()
                if (ifMatch != null && (cur == null || (ifMatch != "*" && ifMatch != etag(cur)))) return send(ex, 412)
                val ifNone = rec.header("If-None-Match")?.trim()
                if (ifNone != null && cur != null && (ifNone == "*" || ifNone == etag(cur))) return send(ex, 412)
                files[key] = rec.body
                send(ex, if (cur == null) 201 else 204, mapOf("ETag" to etag(rec.body)))
            }
            "GET", "HEAD" -> {
                if (key in dirs) return send(ex, 405, mapOf("Allow" to ALLOW))
                val cur = files[key] ?: return send(ex, 404)
                val h = mapOf("ETag" to etag(cur), "Last-Modified" to LAST_MODIFIED, "Content-Type" to "application/octet-stream")
                if (rec.method == "HEAD") {
                    send(ex, 200, h, ByteArray(0), headLength = cur.size)
                } else {
                    send(ex, 200, h, cur)
                }
            }
            "PROPFIND" -> {
                val depth = rec.header("Depth")?.trim()
                if (depth != "0" && depth != "1") return send(ex, 403)
                if (key !in dirs && key !in files) return send(ex, 404)
                val out = StringBuilder()
                // RFC 4331 quota, like save_server.py: on "/" or "/slot-saves" when the body names
                // quota- properties, and always on a Depth 0 of "/slot-saves".
                val quota = key in dirs && key in QUOTA_KEYS &&
                    (String(rec.body, Charsets.UTF_8).contains("quota-") || (depth == "0" && key == "/slot-saves"))
                out.append(entry(key, quota))
                if (depth == "1" && key in dirs) {
                    val prefix = if (key == "/") "/" else "$key/"
                    (dirs + files.keys).filter { it != key && it.startsWith(prefix) && !it.substring(prefix.length).contains('/') }
                        .sorted().forEach { out.append(entry(it)) }
                }
                val xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">$out</D:multistatus>"
                send(ex, 207, mapOf("Content-Type" to "application/xml; charset=\"utf-8\""), xml.toByteArray())
            }
            "COPY" -> {
                val dest = rec.header("Destination") ?: return send(ex, 400)
                val dkey = keyOf(URI(dest).rawPath ?: dest) ?: return send(ex, 403)
                val src = files[key] ?: return send(ex, if (key in dirs) 403 else 404)
                if (dkey == key) return send(ex, 403)
                if (parentOf(dkey) !in dirs) return send(ex, 409)
                val existed = dkey in files || dkey in dirs
                if (existed) return send(ex, 412) // COPY never replaces anything, like save_server.py
                files[dkey] = src.copyOf()
                send(ex, 201)
            }
            else -> send(ex, 405, mapOf("Allow" to ALLOW))
        }
    }

    private fun entry(key: String, quota: Boolean = false): String {
        val isDir = key in dirs
        val href = (if (key == "/") "/" else key.split('/').filter { it.isNotEmpty() }.joinToString("/", prefix = "/") { enc(it) }) +
            if (isDir && key != "/") "/" else ""
        val props = StringBuilder("<D:getlastmodified>$LAST_MODIFIED</D:getlastmodified>")
        if (isDir) {
            props.append("<D:resourcetype><D:collection/></D:resourcetype>")
            if (quota) {
                props.append("<D:quota-used-bytes>${files.values.sumOf { it.size.toLong() }}</D:quota-used-bytes>")
                props.append("<D:quota-available-bytes>$QUOTA_AVAILABLE</D:quota-available-bytes>")
            }
        } else {
            val bytes = files.getValue(key)
            props.append("<D:resourcetype/><D:getcontentlength>${bytes.size}</D:getcontentlength><D:getetag>${etag(bytes)}</D:getetag>")
        }
        return "<D:response><D:href>$href</D:href><D:propstat><D:prop>$props</D:prop>" +
            "<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
    }

    private fun send(
        ex: Exchange,
        status: Int,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        headLength: Int? = null,
    ) {
        val out = ByteArrayOutputStream()
        out.write("HTTP/1.1 $status ${REASONS[status] ?: "Status"}\r\n".toByteArray(Charsets.ISO_8859_1))
        headers.forEach { (k, v) -> out.write("$k: $v\r\n".toByteArray(Charsets.ISO_8859_1)) }
        // Every response carries Date (RFC 7231 IMF-fixdate), like save_server.py.
        out.write("Date: ${DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.now().atOffset(ZoneOffset.UTC))}\r\n".toByteArray())
        out.write("Connection: close\r\n".toByteArray())
        when {
            headLength != null -> out.write("Content-Length: $headLength\r\n\r\n".toByteArray())
            body.isEmpty() -> out.write("Content-Length: 0\r\n\r\n".toByteArray())
            chunked -> {
                out.write("Transfer-Encoding: chunked\r\n\r\n".toByteArray())
                var off = 0
                while (off < body.size) {
                    val n = minOf(CHUNK, body.size - off)
                    out.write("${n.toString(16)}\r\n".toByteArray())
                    out.write(body, off, n)
                    out.write("\r\n".toByteArray())
                    off += n
                }
                out.write("0\r\n\r\n".toByteArray())
            }
            else -> {
                out.write("Content-Length: ${body.size}\r\n\r\n".toByteArray())
                out.write(body)
            }
        }
        ex.sent = true
        ex.socket.getOutputStream().write(out.toByteArray())
    }

    companion object {
        private const val CHUNK = 7
        private val REASONS = mapOf(
            200 to "OK", 201 to "Created", 204 to "No Content", 207 to "Multi-Status", 400 to "Bad Request",
            401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed",
            409 to "Conflict", 412 to "Precondition Failed", 415 to "Unsupported Media Type", 500 to "Internal Server Error",
        )
        const val ALLOW = "OPTIONS, PROPFIND, GET, HEAD, PUT, MKCOL, COPY"
        val QUOTA_KEYS = setOf("/", "/slot-saves")
        const val QUOTA_AVAILABLE = 123_456_789_012L
        val LAST_MODIFIED: String = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochSecond(1_800_000_000L).atOffset(ZoneOffset.UTC))

        fun etag(bytes: ByteArray): String =
            "\"sha256-" + MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } + "\""

        /** Decoded "/a/b" key, or null for "." / ".." segments (403, like the Python server). */
        fun keyOf(rawPath: String): String? {
            val segs = ArrayList<String>()
            for (s in rawPath.split('/')) {
                if (s.isEmpty()) continue
                val d = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
                if (d == "." || d == ".." || d.contains('/') || d.contains('\\')) return null
                segs += d
            }
            return "/" + segs.joinToString("/")
        }

        fun parentOf(key: String): String = key.substringBeforeLast('/').ifEmpty { "/" }

        /** RFC 3986 unreserved stay literal; everything else %XX (independent of the client's encoder). */
        fun enc(seg: String): String = seg.toByteArray(Charsets.UTF_8).joinToString("") {
            val c = it.toInt() and 0xff
            if (c.toChar().isLetterOrDigit() && c < 128 || c.toChar() in "-._~") c.toChar().toString() else "%%%02X".format(c)
        }
    }
}

/** Passes requests through and keeps the last response, so fixture EXPECT lines can be checked on the wire. */
internal class RecordingTransport(private val inner: HttpTransport = MiniHttp()) : HttpTransport {
    @Volatile
    var last: HttpResponse? = null

    override fun execute(request: HttpRequest, limits: HttpLimits): HttpResponse =
        inner.execute(request, limits).also { last = it }
}

/** One tools/save-server/fixtures/NN-name.http file. */
internal class DavFixture(
    val name: String,
    val method: String,
    val rawPath: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
    val expects: List<String>,
) {
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    companion object {
        fun parse(name: String, text: String): DavFixture {
            val marker = "\n### EXPECT\n"
            val at = text.indexOf(marker)
            require(at >= 0) { "$name: no ### EXPECT" }
            val head = text.substring(0, at)
            val expects = text.substring(at + marker.length).lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            val sep = head.indexOf("\n\n")
            val block = if (sep >= 0) head.substring(0, sep) else head
            val body = if (sep >= 0) head.substring(sep + 2) else ""
            val lines = block.split("\n")
            val requestLine = lines[0].split(" ")
            val headers = lines.drop(1).filter { it.isNotEmpty() }
                .map { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
            return DavFixture(name, requestLine[0], requestLine[1], headers, body.toByteArray(Charsets.UTF_8), expects)
        }

        fun dir(): File {
            var d: File? = File("").absoluteFile
            while (d != null) {
                val f = File(d, "tools/save-server/fixtures")
                if (f.isDirectory) return f
                d = d.parentFile
            }
            throw AssertionError("tools/save-server/fixtures not found above ${File("").absolutePath}")
        }

        fun all(): List<DavFixture> = dir().listFiles { f -> f.name.endsWith(".http") }!!
            .sortedBy { it.name }
            .map { parse(it.name, it.readText(Charsets.UTF_8)) }

        /**
         * The saves fixtures (numbers below 40). Fixtures 40 and up are the ROM library's
         * (`/slot-roms`, WP-1): the Kotlin fake server and client get steps for them in WP-9.
         */
        fun saves(): List<DavFixture> = all().filter {
            (it.name.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0) < 40
        }
    }
}

/** What the client does for one fixture, and what it must get back. */
internal class FixtureStep(val run: () -> DavResult<*>, val check: (DavResult<*>) -> Unit)

class WebDavClientTest {
    private val closeables = ArrayList<AutoCloseable>()

    @After
    fun closeAll() {
        closeables.forEach { it.close() }
    }

    private fun fake(): FakeDavServer = FakeDavServer().also { closeables += it }
    private fun raw(respond: (RawRequest, java.net.Socket) -> Unit): RawServer = RawServer(respond).also { closeables += it }

    private val game = "slot-saves/GBA/Game [1a2b3c4d].srm"
    private val version = "slot-saves/_versions/GBA/Game [1a2b3c4d]/20261213-101500-phone.srm"
    private val tom = "slot-saves/GBA/Tom & Jerry (USA).srm"
    private val etag1 = "\"sha256-2caf6778d22d85cde6dfcf8b01d5a9190aa61105d46969b3d94392b463fe7a26\""
    private val etag2 = "\"sha256-d0c15fe7077fc26eb15b23e30138fe78edc3776f0e128ecba1b824516940c28f\""

    private fun checkExpect(f: DavFixture, r: HttpResponse) {
        for (line in f.expects) {
            val kind = line.substringBefore(':')
            val arg = line.substringAfter(": ", "")
            when (kind) {
                "status" -> assertEquals("${f.name}: $line", arg.trim().toInt(), r.status)
                "header" -> if (arg.contains(" = ")) {
                    assertEquals("${f.name}: $line", arg.substringAfter(" = "), r.header(arg.substringBefore(" = ").trim()))
                } else {
                    assertNotNull("${f.name}: $line", r.header(arg.trim()))
                }
                "body" -> assertEquals("${f.name}: $line", arg, String(r.body, Charsets.UTF_8))
                "body-contains" -> assertTrue("${f.name}: $line", String(r.body, Charsets.UTF_8).contains(arg))
                else -> fail("${f.name}: unknown check $line")
            }
        }
    }

    private fun <T> ok(r: DavResult<T>): T {
        if (r !is DavOk) throw AssertionError("expected success, got $r")
        return r.value
    }

    private fun entries(r: DavResult<*>): List<DavEntry> = (ok(r) as List<*>).map { it as DavEntry }

    // ---- fixtures ------------------------------------------------------------------------------

    /** The fake answers every fixture as the reference server does (raw replay through MiniHttp). */
    @Test
    fun fakeServerHonoursEveryFixture() {
        val server = fake()
        val fixtures = DavFixture.saves()
        assertTrue("expected the save-server fixtures", fixtures.size >= 26)
        for (f in fixtures) {
            val headers = f.headers.filter { !it.first.equals("Host", true) && !it.first.equals("Content-Length", true) }
            val req = HttpRequest(f.method, URI("http://127.0.0.1:${server.port}${f.rawPath}"), headers, f.body.takeIf { it.isNotEmpty() })
            checkExpect(f, MiniHttp().execute(req, HttpLimits()))
        }
    }

    /**
     * WebDavClient sends exactly the fixture requests (method, encoded path, the headers that
     * carry meaning, body) and reads the answers into the right results.
     */
    @Test
    fun clientProducesTheFixtureRequests() {
        val server = fake()
        val wire = RecordingTransport()
        val c = WebDavClient(server.url, "test", "secret", wire)
        val atRoot = WebDavClient(server.url + "slot-saves/", "test", "secret", wire)
        val anonymous = WebDavClient(server.url, "", "", wire)

        val mtime = 1_800_000_000_000L
        val steps: Map<String, FixtureStep> = mapOf(
            "01" to FixtureStep({ atRoot.options() }) { r ->
                val info = ok(r) as DavServerInfo
                assertTrue(info.allow.contains("PROPFIND"))
                // 3.0.18 G4: the Date header is read (whole seconds, so allow a little either way)
                assertTrue("${info.serverDateMs}", kotlin.math.abs(info.serverDateMs - System.currentTimeMillis()) < 60_000L)
            },
            "02" to FixtureStep({ c.mkcol("slot-saves") }) { r -> ok(r) },
            "03" to FixtureStep({ c.mkcol("slot-saves/GBA") }) { r -> ok(r) },
            "04" to FixtureStep({ c.mkcol("slot-saves/GBA") }) { r -> assertTrue("$r", r is DavFailure.NotAllowed) },
            "05" to FixtureStep({ c.put(game, "SAVE-ONE".toByteArray(), PutCondition.CreateOnly) }) { r ->
                assertEquals(DavPutResult(etag1, created = true), ok(r))
            },
            "06" to FixtureStep({ c.put(game, "SHOULD-NOT-LAND".toByteArray(), PutCondition.CreateOnly) }) { r ->
                assertTrue("$r", r is DavFailure.PreconditionFailed)
            },
            "07" to FixtureStep({ c.get(game) }) { r ->
                val file = ok(r) as DavFile
                assertEquals("SAVE-ONE", String(file.bytes))
                assertEquals(etag1, file.etag)
                assertEquals(mtime, file.mtime)
            },
            "08" to FixtureStep({ c.head(game) }) { r -> assertEquals(DavEntry(game, false, 8L, etag1, mtime), ok(r)) },
            "09" to FixtureStep({ c.propfind(game, 0) }) { r ->
                assertEquals(listOf(DavEntry(game, false, 8L, etag1, mtime)), ok(r))
            },
            "10" to FixtureStep({ c.propfind("slot-saves/GBA", 1) }) { r ->
                val list = entries(r)
                assertEquals(DavEntry("slot-saves/GBA", true, -1L, null, mtime), list[0])
                assertEquals(listOf("Game [1a2b3c4d].srm"), list.drop(1).map { it.name })
            },
            "10b" to FixtureStep({ c.quota() }) { r ->
                // Files so far: only the 8-byte save of fixture 05.
                assertEquals(DavQuota(usedBytes = 8L, availableBytes = FakeDavServer.QUOTA_AVAILABLE), ok(r))
            },
            "11" to FixtureStep({ c.propfind("slot-saves/GBA/nope.srm", 0) }) { r -> assertTrue("$r", r is DavFailure.NotFound) },
            "12" to FixtureStep({ c.put(game, "SAVE-TWO-LONGER".toByteArray(), PutCondition.IfMatch(etag1)) }) { r ->
                assertEquals(DavPutResult(etag2, created = false), ok(r))
            },
            "13" to FixtureStep({ c.put(game, "STALE-WRITE".toByteArray(), PutCondition.IfMatch(etag1)) }) { r ->
                assertTrue("$r", r is DavFailure.PreconditionFailed)
            },
            "14" to FixtureStep({ c.mkcol("slot-saves/_versions") }) { r -> ok(r) },
            "15" to FixtureStep({ c.mkcol("slot-saves/_versions/GBA") }) { r -> ok(r) },
            "15a" to FixtureStep({ c.mkcol("slot-saves/_versions/GBA/Game [1a2b3c4d]") }) { r -> ok(r) },
            "16" to FixtureStep({ c.copy(game, version, overwrite = false) }) { r -> ok(r) },
            "17" to FixtureStep({ c.copy(game, version, overwrite = false) }) { r ->
                assertTrue("$r", r is DavFailure.PreconditionFailed)
            },
            "17a" to FixtureStep({ c.copy(game, version, overwrite = true) }) { r ->
                assertTrue("$r", r is DavFailure.PreconditionFailed)
            },
            "18" to FixtureStep({ c.get(version) }) { r -> assertEquals("SAVE-TWO-LONGER", String((ok(r) as DavFile).bytes)) },
            "19" to FixtureStep({ c.put(tom, "AMP".toByteArray(), PutCondition.Unconditional) }) { r ->
                assertTrue((ok(r) as DavPutResult).created)
            },
            "20" to FixtureStep({ c.propfind("slot-saves/GBA", 1) }) { r ->
                val names = entries(r).map { it.name }
                assertTrue("$names", names.contains("Tom & Jerry (USA).srm"))
                assertTrue("$names", names.contains("Game [1a2b3c4d].srm"))
            },
            "21" to FixtureStep({ c.put("slot-saves/PSX/x.srm", "X".toByteArray(), PutCondition.Unconditional) }) { r ->
                assertTrue("$r", r is DavFailure.Conflict)
            },
            "24" to FixtureStep({ c.get("slot-saves/GBA/nope.srm") }) { r -> assertTrue("$r", r is DavFailure.NotFound) },
            "25" to FixtureStep({ c.get(game) }) { r -> assertEquals("SAVE-TWO-LONGER", String((ok(r) as DavFile).bytes)) },
            "26" to FixtureStep({ anonymous.get(game) }) { r -> assertTrue("$r", r is DavFailure.Unauthorized) },
        )
        // 22 (DELETE) and 22a (MOVE) have no client method at all; 23 (traversal) is refused before sending.
        val clientNeverSends = setOf("22", "22a", "23")

        for (f in DavFixture.saves()) {
            val id = f.name.substringBefore('-')
            if (id in clientNeverSends) {
                val before = server.requests.size
                if (id == "23") {
                    val r = c.get("slot-saves/../../etc/passwd")
                    assertTrue("$r", r is DavFailure.Refused)
                }
                assertEquals("${f.name}: nothing may reach the server", before, server.requests.size)
                continue
            }
            val step = steps[id] ?: throw AssertionError("${f.name}: new fixture without a client step in this test")
            val before = server.requests.size
            wire.last = null
            val result = step.run()
            assertEquals("${f.name}: one request", before + 1, server.requests.size)
            val rec = server.requests.last()

            assertEquals("${f.name}: method", f.method, rec.method)
            assertEquals("${f.name}: path", f.rawPath, rec.rawPath)
            assertEquals("${f.name}: body", String(f.body), String(rec.body))
            for ((name, value) in f.headers) {
                when (name.lowercase(Locale.ROOT)) {
                    "host" -> assertEquals("${f.name}: Host", "127.0.0.1:${server.port}", rec.header("Host"))
                    "destination" -> {
                        val sent = rec.header("Destination")
                        assertNotNull("${f.name}: Destination", sent)
                        assertTrue("${f.name}: Destination must be absolute: $sent", sent!!.startsWith(server.url))
                        assertEquals("${f.name}: Destination path", URI(value).rawPath, URI(sent).rawPath)
                    }
                    else -> assertEquals("${f.name}: $name", value, rec.header(name))
                }
            }
            for (name in listOf("Authorization", "If-Match", "If-None-Match", "Depth", "Destination", "Overwrite", "Content-Length")) {
                assertEquals("${f.name}: $name present?", f.header(name) != null, rec.has(name))
            }
            checkExpect(f, wire.last ?: throw AssertionError("${f.name}: no response recorded"))
            step.check(result)
        }
        assertFalse(server.requests.any { it.method == "DELETE" || it.method == "MOVE" })
    }

    // ---- API shape -----------------------------------------------------------------------------

    @Test
    fun apiHasNoDeleteOrMove() {
        for (cls in listOf(WebDavApi::class.java, WebDavClient::class.java)) {
            val names = cls.methods.map { it.name.lowercase(Locale.ROOT) }
            for (bad in listOf("delete", "move", "remove", "rmdir", "unlink")) {
                assertFalse("${cls.simpleName} has $bad", names.any { it.contains(bad) })
            }
        }
    }

    // ---- encoding and path safety -------------------------------------------------------------

    @Test
    fun segmentsArePercentEncodedLikeTheServer() {
        assertEquals("Game%20%5B1a2b3c4d%5D.srm", WebDavClient.encodeSegment("Game [1a2b3c4d].srm"))
        assertEquals("Tom%20%26%20Jerry%20%28USA%29.srm", WebDavClient.encodeSegment("Tom & Jerry (USA).srm"))
        assertEquals("100%25%20Done%2B%3F%23.srm", WebDavClient.encodeSegment("100% Done+?#.srm"))
        assertEquals("%E3%83%9D%E3%82%B1.srm", WebDavClient.encodeSegment("ポケ.srm"))
        assertEquals("a-b_c.d~e", WebDavClient.encodeSegment("a-b_c.d~e"))
        assertEquals("Tom & Jerry (USA).srm", WebDavClient.percentDecode("Tom%20%26%20Jerry%20%28USA%29.srm"))
        assertEquals("a+b", WebDavClient.percentDecode("a+b"))
        assertEquals("ポケ.srm", WebDavClient.percentDecode("%E3%83%9D%E3%82%B1.srm"))
        assertNull(WebDavClient.percentDecode("bad%2"))
        assertNull(WebDavClient.percentDecode("bad%zz"))
        assertNull(WebDavClient.percentDecode("%FF%FE"))
    }

    @Test
    fun unicodeAndOddNamesRoundTrip() {
        val server = fake()
        val c = WebDavClient(server.url, "test", "secret")
        ok(c.mkdirs("slot-saves/GBA"))
        val names = listOf("ポケモン (Japan).srm", "100% Done+.srm", "Tom & Jerry (USA).srm", "Game [1a2b3c4d].srm")
        for (n in names) ok(c.put("slot-saves/GBA/$n", n.toByteArray(), PutCondition.CreateOnly))
        assertTrue(server.requests.any { it.rawPath == "/slot-saves/GBA/%E3%83%9D%E3%82%B1%E3%83%A2%E3%83%B3%20%28Japan%29.srm" })
        val listed = ok(c.propfind("slot-saves/GBA/", 1)).drop(1).map { it.name }.toSet()
        assertEquals(names.toSet(), listed)
        for (n in names) assertEquals(n, String(ok(c.get("slot-saves/GBA/$n")).bytes))
    }

    @Test
    fun traversalAndUnsafeNamesAreRefusedOnTheClient() {
        val server = fake()
        val c = WebDavClient(server.url, "test", "secret")
        val bad = listOf("..", "slot-saves/../../etc/passwd", "slot-saves/./x.srm", "a\\b.srm", "x\u0000y.srm", "tab\tname.srm", "nl\nname")
        for (p in bad) {
            val results = listOf(
                c.get(p), c.head(p), c.stat(p), c.propfind(p, 0), c.propfind(p, 1), c.mkcol(p), c.mkdirs(p),
                c.put(p, ByteArray(1), PutCondition.CreateOnly), c.copy("slot-saves/ok.srm", p), c.copy(p, "slot-saves/ok.srm"),
            )
            for (r in results) assertTrue("$p -> $r", r is DavFailure.Refused)
        }
        assertTrue(c.propfind("slot-saves", 2) is DavFailure.Refused)
        assertTrue(c.get("") is DavFailure.Refused)
        assertTrue(c.put("/", ByteArray(1), PutCondition.Unconditional) is DavFailure.Refused)
        assertTrue(c.copy("slot-saves/a", "slot-saves/a") is DavFailure.Refused)
        assertEquals(0, server.requests.size)
    }

    @Test
    fun serverAddressRules() {
        assertNull(WebDavClient.checkUrl("https://pc.tail1234.ts.net/"))
        assertNull(WebDavClient.checkUrl("https://pc.tail1234.ts.net:8443/dav/"))
        assertNull(WebDavClient.checkUrl("http://127.0.0.1:8080/"))
        assertNull(WebDavClient.checkUrl("http://localhost:8080/"))
        assertNotNull(WebDavClient.checkUrl("http://pc.tail1234.ts.net/"))
        assertNotNull(WebDavClient.checkUrl("http://100.101.102.103:8080/"))
        assertNotNull(WebDavClient.checkUrl("https://user:pw@pc.tail1234.ts.net/"))
        assertNotNull(WebDavClient.checkUrl("https://pc.tail1234.ts.net/?x=1"))
        assertNotNull(WebDavClient.checkUrl("ftp://pc/"))
        assertNotNull(WebDavClient.checkUrl("pc.tail1234.ts.net"))
        assertNotNull(WebDavClient.checkUrl("https:// bad"))

        val server = raw(RawServer.reply("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"))
        val c = WebDavClient("http://100.64.0.1:${server.port}/", "u", "p")
        val r = c.get("slot-saves/x.srm")
        assertTrue("$r", r is DavFailure.Refused)
        assertTrue(c.options() is DavFailure.Refused)
        assertTrue(c.mkdirs("a/b") is DavFailure.Refused)
        assertEquals(0, server.connections)
    }

    @Test
    fun baseUrlWithAPathPrefixesEveryRequest() {
        val server = fake()
        ok(WebDavClient(server.url, "test", "secret").mkcol("my saves"))
        val c = WebDavClient(server.url + "my%20saves", "test", "secret") // no trailing slash on purpose
        ok(c.mkdirs("slot-saves/GBA"))
        ok(c.put("slot-saves/GBA/a b.srm", "1".toByteArray(), PutCondition.CreateOnly))
        assertEquals("/my%20saves/slot-saves/GBA/a%20b.srm", server.requests.last().rawPath)
        val list = ok(c.propfind("slot-saves/GBA", 1))
        assertEquals(listOf("slot-saves/GBA", "slot-saves/GBA/a b.srm"), list.map { it.path })
        assertEquals("", ok(c.stat("")).path)
        ok(c.mkdirs("slot-saves/_versions/GBA"))
        ok(c.copy("slot-saves/GBA/a b.srm", "slot-saves/_versions/GBA/a b.1.srm"))
        assertEquals(server.url + "my%20saves/slot-saves/_versions/GBA/a%20b.1.srm", server.requests.last().header("Destination"))
        assertEquals("1", String(server.files.getValue("/my saves/slot-saves/_versions/GBA/a b.1.srm")))
    }

    @Test
    fun mkdirsCreatesEachLevelAndToleratesExisting() {
        val server = fake()
        val c = WebDavClient(server.url, "test", "secret")
        ok(c.mkdirs("slot-saves/_versions/GBA/Game"))
        assertTrue("/slot-saves/_versions/GBA/Game" in server.dirs)
        ok(c.mkdirs("/slot-saves/_versions/GBA/Game/"))
        ok(c.mkdirs(""))
        ok(c.put("slot-saves/file.srm", "x".toByteArray(), PutCondition.CreateOnly))
        // A file in the way: MKCOL gives 405 (tolerated), then the child MKCOL hits 409.
        assertTrue(c.mkdirs("slot-saves/file.srm/sub") is DavFailure.Conflict)
    }

    @Test
    fun statWorksForFilesAndCollections() {
        val server = fake()
        val c = WebDavClient(server.url, "test", "secret")
        ok(c.mkdirs("slot-saves/GBA"))
        ok(c.put(game, "SAVE-ONE".toByteArray(), PutCondition.CreateOnly))
        assertEquals(DavEntry(game, false, 8, etag1, 1_800_000_000_000L), ok(c.stat(game)))
        val dir = ok(c.stat("slot-saves/GBA/"))
        assertTrue(dir.isDir)
        assertEquals("/slot-saves/GBA/", server.requests.last().rawPath)
        assertTrue(c.stat("slot-saves/none.srm") is DavFailure.NotFound)
        assertTrue(c.head("slot-saves/GBA") is DavFailure.NotAllowed)
    }

    // ---- chunked, caps ------------------------------------------------------------------------

    @Test
    fun chunkedResponsesWork() {
        val server = fake()
        val c = WebDavClient(server.url, "test", "secret")
        ok(c.mkdirs("slot-saves/GBA"))
        ok(c.put(game, "SAVE-ONE".toByteArray(), PutCondition.CreateOnly))
        server.chunked = true
        val wire = RecordingTransport()
        val cc = WebDavClient(server.url, "test", "secret", wire)
        assertEquals("SAVE-ONE", String(ok(cc.get(game)).bytes))
        assertEquals("chunked", wire.last!!.header("Transfer-Encoding")?.lowercase(Locale.ROOT))
        assertEquals(listOf("slot-saves/GBA", game), ok(cc.propfind("slot-saves/GBA", 1)).map { it.path })
    }

    @Test
    fun sizeCapsHold() {
        val server = fake()
        val c = WebDavClient(server.url, "test", "secret")
        ok(c.mkdirs("slot-saves/GBA"))
        ok(c.put(game, "SAVE-ONE".toByteArray(), PutCondition.CreateOnly))
        val small = c.get(game, maxBytes = 4)
        assertTrue("$small", small is DavFailure.TooLarge && small.status == 0)
        val before = server.requests.size
        val big = c.put("slot-saves/GBA/big.srm", ByteArray(DAV_MAX_BODY + 1), PutCondition.CreateOnly)
        assertTrue("$big", big is DavFailure.TooLarge)
        assertEquals(before, server.requests.size)
    }

    // ---- status mapping -----------------------------------------------------------------------

    @Test
    fun statusCodesMapToFailures() {
        val cases = listOf(
            "401 Unauthorized" to DavFailure.Unauthorized::class.java,
            "403 Forbidden" to DavFailure.Forbidden::class.java,
            "404 Not Found" to DavFailure.NotFound::class.java,
            "405 Method Not Allowed" to DavFailure.NotAllowed::class.java,
            "409 Conflict" to DavFailure.Conflict::class.java,
            "412 Precondition Failed" to DavFailure.PreconditionFailed::class.java,
            "413 Payload Too Large" to DavFailure.TooLarge::class.java,
            "500 Internal Server Error" to DavFailure.ServerError::class.java,
            "502 Bad Gateway" to DavFailure.ServerError::class.java,
            "503 Service Unavailable" to DavFailure.ServerError::class.java,
            "302 Found" to DavFailure.Unexpected::class.java,
            "400 Bad Request" to DavFailure.Unexpected::class.java,
        )
        for ((status, type) in cases) {
            val server = raw(RawServer.reply("HTTP/1.1 $status\r\nLocation: https://elsewhere/\r\nContent-Length: 4\r\n\r\nnope"))
            val c = WebDavClient("http://127.0.0.1:${server.port}/", "user", "hunter2-secret")
            val code = status.substringBefore(' ').toInt()
            val results = listOf(
                c.get(game), c.head(game), c.propfind("slot-saves", 1), c.mkcol("slot-saves/GBA"),
                c.put(game, ByteArray(1), PutCondition.IfMatch(etag1)), c.copy(game, version),
                c.options(),
            )
            for (r in results) {
                assertTrue("$status -> $r", type.isInstance(r))
                r as DavFailure
                assertEquals(code, r.status)
                assertEquals(code >= 500, r.transient)
                assertFalse(r.detail.contains("hunter2"))
                assertFalse(r.toString().contains("hunter2"))
            }
            assertFalse(c.toString().contains("hunter2"))
            // Redirects are not followed: exactly one request per call.
            assertEquals(results.size, server.requests.size)
        }
    }

    @Test
    fun putSendsConditionsAndCredentials() {
        val server = raw(RawServer.reply("HTTP/1.1 204 No Content\r\nETag: \"new\"\r\n\r\n"))
        val c = WebDavClient("http://127.0.0.1:${server.port}/", "user", "pässword")
        assertEquals(DavPutResult("\"new\"", created = false), ok(c.put(game, "x".toByteArray(), PutCondition.IfMatch("W/\"weak\""))))
        val req = server.requests.single()
        assertEquals("W/\"weak\"", req.header("If-Match"))
        assertNull(req.header("If-None-Match"))
        assertEquals("application/octet-stream", req.header("Content-Type"))
        assertEquals("Basic " + Base64.getEncoder().encodeToString("user:pässword".toByteArray(Charsets.UTF_8)), req.header("Authorization"))
        assertTrue(c.put(game, ByteArray(1), PutCondition.IfMatch("\"bad\r\nX: y\"")) is DavFailure.Refused)
        assertTrue(c.put(game, ByteArray(1), PutCondition.IfMatch("  ")) is DavFailure.Refused)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun noAnswerIsATransientNetworkFailure() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val r = WebDavClient("http://127.0.0.1:$port/", "u", "p").get(game)
        assertTrue("$r", r is DavFailure.Network && r.transient && r.status == 0)
    }

    @Test
    fun launchCheckBudgetIsShort() {
        val server = raw { _, _ -> Thread.sleep(6_000) }
        val c = WebDavClient("http://127.0.0.1:${server.port}/", "u", "p").withTimeouts(DavTimeouts.LAUNCH_CHECK)
        val t0 = System.nanoTime()
        val r = c.head(game)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("$r", r is DavFailure.Network)
        assertTrue("took $ms ms", ms < 3_500)
        // Same server and credentials after withTimeouts.
        assertEquals("Basic " + Base64.getEncoder().encodeToString("u:p".toByteArray()), server.requests.single().header("Authorization"))
    }

    @Test
    fun garbageMultistatusIsAProtocolFailure() {
        val server = raw(RawServer.reply("HTTP/1.1 207 Multi-Status\r\nContent-Length: 9\r\n\r\nnot xml!!"))
        val r = WebDavClient("http://127.0.0.1:${server.port}/", "u", "p").propfind("slot-saves", 1)
        assertTrue("$r", r is DavFailure.Protocol)
    }

    // ---- PROPFIND XML from other servers ------------------------------------------------------

    @Test
    fun parsesLowercasePrefixAndForeignPropsNextcloudStyle() {
        val xml = """<?xml version="1.0"?>
            <d:multistatus xmlns:d="DAV:" xmlns:s="http://sabredav.org/ns" xmlns:oc="http://owncloud.org/ns">
             <d:response><d:href>/remote.php/dav/files/user/slot-saves/GBA/</d:href>
              <d:propstat><d:prop><d:getlastmodified>Sun, 13 Dec 2026 10:15:00 GMT</d:getlastmodified>
               <d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
             </d:response>
             <d:response><d:href>/remote.php/dav/files/user/slot-saves/GBA/Game%20%5B1a2b3c4d%5D.srm</d:href>
              <d:propstat><d:prop><d:getetag>&quot;6578a1b2c3&quot;</d:getetag><d:getcontentlength>131072</d:getcontentlength>
               <d:getlastmodified>Sun, 13 Dec 2026 10:15:00 GMT</d:getlastmodified><d:resourcetype/></d:prop>
               <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              <d:propstat><d:prop><oc:fileid/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
             </d:response>
            </d:multistatus>""".toByteArray()
        val list = DavXml.parseMultistatus(xml, listOf("remote.php", "dav", "files", "user"))!!
        val mtime = Instant.parse("2026-12-13T10:15:00Z").toEpochMilli()
        assertEquals(
            listOf(
                DavEntry("slot-saves/GBA", true, -1, null, mtime),
                DavEntry("slot-saves/GBA/Game [1a2b3c4d].srm", false, 131072, "\"6578a1b2c3\"", mtime),
            ),
            list,
        )
    }

    @Test
    fun parsesApacheLiveNamespacePrefixesAndAbsoluteHrefs() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
            <D:multistatus xmlns:D="DAV:" xmlns:ns0="DAV:">
            <D:response xmlns:lp1="DAV:" xmlns:lp2="http://apache.org/dav/props/">
            <D:href>https://pc.tail1234.ts.net/slot-saves/GBA/Tom%20%26%20Jerry%20%28USA%29.srm</D:href>
            <D:propstat><D:prop>
            <lp1:resourcetype/><lp1:getcontentlength>3</lp1:getcontentlength>
            <lp1:getlastmodified>Sun, 13 Dec 2026 10:15:00 GMT</lp1:getlastmodified>
            <lp1:getetag>W/"3-5e1f"</lp1:getetag><lp2:executable>F</lp2:executable>
            </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
            </D:response>
            </D:multistatus>""".toByteArray()
        val e = DavXml.parseMultistatus(xml, emptyList())!!.single()
        assertEquals("slot-saves/GBA/Tom & Jerry (USA).srm", e.path)
        assertEquals("Tom & Jerry (USA).srm", e.name)
        assertEquals(3L, e.size)
        assertEquals("W/\"3-5e1f\"", e.etag)
        assertFalse(e.isDir)
    }

    @Test
    fun parsesDefaultNamespace() {
        val xml = """<multistatus xmlns="DAV:"><response><href>/slot-saves/</href><propstat><prop>
            <resourcetype><collection/></resourcetype></prop><status>HTTP/1.1 200 OK</status></propstat></response>
            <response><href>/slot-saves/a.srm</href><propstat><prop><getcontentlength>1</getcontentlength>
            <getetag>"x"</getetag></prop></propstat></response></multistatus>""".toByteArray()
        val list = DavXml.parseMultistatus(xml, listOf("slot-saves"))!!
        assertEquals(listOf(DavEntry("", true, -1, null, 0), DavEntry("a.srm", false, 1, "\"x\"", 0)), list)
    }

    @Test
    fun dropsEntriesOutsideTheBaseUnsafeOrFailed() {
        val xml = """<D:multistatus xmlns:D="DAV:">
            <D:response><D:href>/other/x.srm</D:href><D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
            <D:response><D:href>/slot-saves/a%2Fb.srm</D:href><D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
            <D:response><D:href>/slot-saves/%2e%2e/x.srm</D:href><D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
            <D:response><D:href>/slot-saves/gone.srm</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>
            <D:response><D:href>/slot-saves/denied.srm</D:href><D:propstat><D:prop><D:getetag>"d"</D:getetag></D:prop><D:status>HTTP/1.1 403 Forbidden</D:status></D:propstat></D:response>
            <D:response><D:href>/slot-saves/ok.srm</D:href><D:propstat><D:prop><D:getcontentlength>2</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
            </D:multistatus>""".toByteArray()
        assertEquals(listOf("ok.srm"), DavXml.parseMultistatus(xml, listOf("slot-saves"))!!.map { it.path })
    }

    @Test
    fun refusesDoctypeEntitiesAndJunk() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE m [<!ENTITY x SYSTEM "file:///etc/passwd">]>
            <D:multistatus xmlns:D="DAV:"><D:response><D:href>/a&x;</D:href></D:response></D:multistatus>""".toByteArray()
        assertNull(DavXml.parseMultistatus(xxe, emptyList()))
        val bomb = """<?xml version="1.0"?><!doctype m [<!entity a "aaaaaaaaaa"><!entity b "&a;&a;&a;&a;">]><m/>""".toByteArray()
        assertNull(DavXml.parseMultistatus(bomb, emptyList()))
        assertNull(DavXml.parseMultistatus("<<<".toByteArray(), emptyList()))
        assertNull(DavXml.parseMultistatus("<multistatus xmlns=\"urn:not-dav\"/>".toByteArray(), emptyList()))
        assertEquals(emptyList<DavEntry>(), DavXml.parseMultistatus("<D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), emptyList()))
    }

    @Test
    fun doctypeBeyondFirst64KiBIsRefused() {
        val pad = " ".repeat(100 * 1024)
        val late = "<?xml version=\"1.0\"?>$pad<!DOCTYPE m [<!ENTITY a \"b\">]><D:multistatus xmlns:D=\"DAV:\"/>".toByteArray()
        assertNull(DavXml.parseMultistatus(late, emptyList()))
        val fine = "<?xml version=\"1.0\"?>$pad<D:multistatus xmlns:D=\"DAV:\"/>".toByteArray()
        assertEquals(emptyList<DavEntry>(), DavXml.parseMultistatus(fine, emptyList()))
    }

    @Test
    fun refusesUtf16Utf32NulAndOtherEncodings() {
        val body = "<?xml version=\"1.0\"?><!DOCTYPE m []><D:multistatus xmlns:D=\"DAV:\"/>"
        assertNull(DavXml.parseMultistatus(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + body.toByteArray(Charsets.UTF_16BE), emptyList()))
        assertNull(DavXml.parseMultistatus(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + body.toByteArray(Charsets.UTF_16LE), emptyList()))
        assertNull(DavXml.parseMultistatus(body.toByteArray(Charsets.UTF_16LE), emptyList()))
        assertNull(DavXml.parseMultistatus("<D:multistatus xmlns:D=\"DAV:\"/>\u0000".toByteArray(), emptyList()))
        assertNull(DavXml.parseMultistatus("<?xml version=\"1.0\" encoding=\"UTF-16\"?><D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), emptyList()))
        assertNull(DavXml.parseMultistatus("<?xml version='1.0' encoding='ISO-8859-1'?><D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), emptyList()))
        val ok = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><D:multistatus xmlns:D=\"DAV:\"/>".toByteArray()
        assertEquals(emptyList<DavEntry>(), DavXml.parseMultistatus(ok, emptyList()))
        assertEquals(emptyList<DavEntry>(), DavXml.parseMultistatus(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + ok, emptyList()))
    }

    @Test
    fun httpDates() {
        assertEquals(Instant.parse("2026-12-13T10:15:00Z").toEpochMilli(), DavXml.parseHttpDate("Sun, 13 Dec 2026 10:15:00 GMT"))
        assertEquals(0L, DavXml.parseHttpDate(null))
        assertEquals(0L, DavXml.parseHttpDate("yesterday"))
    }

    @Test
    fun quotaBodyIsTheFixtureBody() {
        val f = DavFixture.all().first { it.name.startsWith("10b-") }
        val server = raw(RawServer.reply("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"))
        val r = WebDavClient("http://127.0.0.1:${server.port}/", "u", "p").quota()
        assertTrue("$r", r is DavFailure.NotFound)
        assertArrayEquals(f.body, server.requests.single().body)
    }

    @Test
    fun parsesQuotaOfTheBaseOnly() {
        val xml = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">
            <d:response><d:href>/dav/</d:href>
              <d:propstat><d:prop><d:quota-used-bytes>1024</d:quota-used-bytes></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              <d:propstat><d:prop><d:quota-available-bytes/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
            </d:response>
            <d:response><d:href>/dav/x/</d:href><d:propstat><d:prop><d:quota-used-bytes>9</d:quota-used-bytes>
              <d:quota-available-bytes>9</d:quota-available-bytes></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
            </d:multistatus>""".toByteArray()
        assertEquals(DavQuota(1024L, null), DavXml.parseQuota(xml, listOf("dav")))
        val negative = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/</D:href><D:propstat><D:prop>
            <D:quota-used-bytes>5</D:quota-used-bytes><D:quota-available-bytes>-3</D:quota-available-bytes>
            </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>""".toByteArray()
        assertEquals(DavQuota(5L, null), DavXml.parseQuota(negative, emptyList()))
        assertNull(DavXml.parseQuota("<!DOCTYPE x><D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), emptyList()))
        assertNull(DavXml.parseQuota(xml, listOf("other")))
    }

    @Test
    fun propfindBodyIsTheFixtureBody() {
        val f = DavFixture.all().first { it.name.startsWith("09-") }
        val server = raw(RawServer.reply("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"))
        WebDavClient("http://127.0.0.1:${server.port}/", "u", "p").propfind("x.srm", 0)
        assertArrayEquals(f.body, server.requests.single().body)
    }
}
