package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * An in-memory ROM server behind the transport interfaces (no sockets): it speaks the protocol of
 * docs/rom-sync-spec/10-server.md sections 5 to 8 closely enough for [WebDavClient] to be driven
 * through its ROM Sync calls. Every request is recorded as the client built it.
 */
internal class FakeRomTransport : HttpTransport, RangeTransport {
    class Stored(val bytes: ByteArray, val etag: String)

    class Part(val path: String, val total: Long) {
        val data = ByteArrayOutputStream()
    }

    val requests = ArrayList<HttpRequest>()
    val files = HashMap<String, Stored>()
    val parts = HashMap<String, Part>()

    /** Runs first for every request; a non-null answer replaces the normal handling. */
    var force: ((HttpRequest) -> HttpResponse?)? = null

    var indexBody: ByteArray = "{\"version\":1}".toByteArray(Charsets.UTF_8)
    var indexEtag: String = "\"idx-0123456789abcdef\""
    var queueFull = false
    private var nextRequestId = 1

    /** The largest piece handed to a sink in one write. */
    var maxPiece = 0

    fun put(path: String, bytes: ByteArray) {
        files[path] = Stored(bytes, etagOf(bytes))
    }

    fun methods(method: String): List<HttpRequest> = requests.filter { it.method == method }

    override fun execute(request: HttpRequest, limits: HttpLimits): HttpResponse {
        val r = handle(request)
        if (r.body.size > limits.maxBody) throw HttpBodyTooLargeException("body is over the cap")
        return r
    }

    override fun executeRange(
        request: HttpRequest,
        pickSink: (Int, List<Pair<String, String>>) -> OutputStream?,
        maxDownload: Long,
        limits: HttpLimits,
    ): HttpResponse {
        val r = handle(request)
        val streamable = request.method != "HEAD" && (r.status == 200 || r.status == 206)
        val sink = if (streamable) pickSink(r.status, r.headers) else null
        if (sink == null) return r
        if (r.body.size > maxDownload) throw HttpBodyTooLargeException("body is over the $maxDownload byte cap")
        var at = 0
        while (at < r.body.size) {
            val n = minOf(64 * 1024, r.body.size - at)
            if (n > maxPiece) maxPiece = n
            sink.write(r.body, at, n)
            at += n
        }
        return HttpResponse(r.status, r.reason, r.headers, ByteArray(0))
    }

    private fun header(r: HttpRequest, name: String): String? =
        r.headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    private fun reply(status: Int, reason: String, vararg headers: Pair<String, String>, body: ByteArray = ByteArray(0)): HttpResponse =
        HttpResponse(status, reason, headers.toList(), body)

    private fun handle(r: HttpRequest): HttpResponse {
        requests += r
        force?.invoke(r)?.let { return it }
        val path = WebDavClient.percentDecode(r.url.rawPath.orEmpty())!!.trim('/')
        return when (r.method) {
            "GET" -> get(r, path)
            "HEAD" -> head(r, path)
            "PUT" -> putChunk(r, path)
            "POST" -> post(r, path)
            else -> reply(405, "Method Not Allowed")
        }
    }

    private fun get(r: HttpRequest, path: String): HttpResponse {
        if (path == "roms/index.json") {
            if (header(r, "If-None-Match") == indexEtag) return reply(304, "Not Modified", "ETag" to indexEtag)
            return reply(200, "OK", "ETag" to indexEtag, body = indexBody)
        }
        val f = files[path] ?: return reply(404, "Not Found")
        val validators = arrayOf("ETag" to f.etag, "Last-Modified" to DATE, "Accept-Ranges" to "bytes")
        val range = header(r, "Range")
        val ifRange = header(r, "If-Range")
        if (range != null && (ifRange == null || ifRange == f.etag)) {
            val a = range.removePrefix("bytes=").removeSuffix("-").toLong()
            if (a >= f.bytes.size) return reply(416, "Range Not Satisfiable", "Content-Range" to "bytes */${f.bytes.size}")
            val slice = f.bytes.copyOfRange(a.toInt(), f.bytes.size)
            return reply(
                206, "Partial Content", *validators,
                "Content-Range" to "bytes $a-${f.bytes.size - 1}/${f.bytes.size}",
                body = slice,
            )
        }
        return reply(200, "OK", *validators, body = f.bytes)
    }

    private fun head(r: HttpRequest, path: String): HttpResponse {
        val id = header(r, "Slot-Upload-Id")
        val f = files[path]
        if (id != null) {
            if (f != null) return reply(412, "Precondition Failed")
            val held = parts[id]?.data?.size() ?: 0
            return reply(200, "OK", "Slot-Upload-Offset" to held.toString(), "Slot-Upload-Expires" to DATE)
        }
        f ?: return reply(404, "Not Found")
        return reply(200, "OK", "ETag" to f.etag, "Content-Length" to f.bytes.size.toString())
    }

    private fun putChunk(r: HttpRequest, path: String): HttpResponse {
        if (header(r, "If-None-Match") != "*") return reply(428, "Precondition Required")
        if (files.containsKey(path)) return reply(412, "Precondition Failed")
        val body = r.body ?: ByteArray(0)
        val id = header(r, "Slot-Upload-Id")
        if (id == null) {
            put(path, body)
            return reply(201, "Created", "ETag" to files[path]!!.etag)
        }
        val m = Regex("^bytes (\\d+)-(\\d+)/(\\d+)$").find(header(r, "Content-Range").orEmpty())
            ?: return reply(400, "Bad Request")
        val first = m.groupValues[1].toLong()
        val last = m.groupValues[2].toLong()
        val total = m.groupValues[3].toLong()
        val part = parts.getOrPut(id) { Part(path, total) }
        val held = part.data.size().toLong()
        if (first != held) return reply(409, "Conflict", "Slot-Upload-Offset" to held.toString())
        part.data.write(body)
        if (last + 1 == total) {
            val all = part.data.toByteArray()
            val wanted = header(r, "Slot-Content-Hash")
            if (wanted != null && wanted != "sha256:" + sha256(all)) {
                parts.remove(id)
                return reply(422, "Unprocessable Entity")
            }
            put(path, all)
            parts.remove(id)
            return reply(201, "Created", "ETag" to files[path]!!.etag)
        }
        return reply(202, "Accepted", "Slot-Upload-Offset" to (last + 1).toString())
    }

    private fun post(r: HttpRequest, path: String): HttpResponse {
        if (!path.startsWith("slot-roms/_requests/")) return reply(405, "Method Not Allowed")
        if (queueFull) return reply(507, "Insufficient Storage")
        val id = "r-20261218T170102Z-%04d".format(Locale.ROOT, nextRequestId++)
        return reply(201, "Created", "ETag" to "\"q-$id\"", body = "{\"id\": \"$id\"}".toByteArray(Charsets.UTF_8))
    }

    companion object {
        const val DATE = "Fri, 18 Dec 2026 17:00:00 GMT"

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }

        fun etagOf(bytes: ByteArray): String = "\"sha256-" + sha256(bytes) + "\""
    }
}

/** A [DavSink] that keeps what it is given in memory and notes how it was driven. */
internal class MemSink(initial: ByteArray = ByteArray(0)) : DavSink {
    private var out = ByteArrayOutputStream().also { it.write(initial) }
    val starts = ArrayList<DavRangeStart>()
    var maxWrite = 0
    var failWith: IOException? = null

    override fun begin(start: DavRangeStart) {
        starts += start
        if (start.restart) out = ByteArrayOutputStream()
    }

    override fun write(buf: ByteArray, off: Int, len: Int) {
        failWith?.let { throw it }
        if (len > maxWrite) maxWrite = len
        out.write(buf, off, len)
    }

    fun bytes(): ByteArray = out.toByteArray()
}

class RomDavTest {
    private val password = "hunter2-secret"
    private val uploadId = "upload-id-0123456789"
    private val romPath = "slot-roms/psx/Fear Effect (USA) (Disc 1).chd"

    private fun client(t: FakeRomTransport) = WebDavClient("http://127.0.0.1:9/", "user", password, t)

    private fun content(n: Int, seed: Int = 0): ByteArray = ByteArray(n) { ((it * 7 + seed) % 251).toByte() }

    private fun <T> ok(r: DavResult<T>): T {
        assertTrue("expected success, got $r", r is DavOk)
        return (r as DavOk<T>).value
    }

    private fun fileOf(bytes: ByteArray): File {
        val f = File.createTempFile("romdav", ".bin")
        f.deleteOnExit()
        f.writeBytes(bytes)
        return f
    }

    private fun header(r: HttpRequest, name: String): String? =
        r.headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    @Test
    fun rangeResumeContinuesFromTheHeldBytes() {
        val t = FakeRomTransport()
        val data = content(200_000)
        t.put(romPath, data)
        val etag = t.files[romPath]!!.etag
        val sink = MemSink(data.copyOfRange(0, 50_000))
        val r = ok(client(t).getRange(romPath, 50_000, etag, 1L shl 30, sink))
        assertFalse(r.restart)
        assertEquals(50_000L, r.firstByte)
        assertEquals(150_000L, r.bytes)
        assertEquals(200_000L, r.totalBytes)
        assertEquals(etag, r.etag)
        assertArrayEquals(data, sink.bytes())
        assertEquals(1, sink.starts.size)
        assertFalse(sink.starts[0].restart)
        val req = t.requests.single()
        assertEquals("bytes=50000-", header(req, "Range"))
        assertEquals(etag, header(req, "If-Range"))
        assertTrue(req.url.rawPath.contains("Fear%20Effect%20%28USA%29%20%28Disc%201%29.chd"))
        assertNotNull(header(req, "Authorization"))
        // Offset 0 is a plain GET: no Range, no If-Range.
        val whole = MemSink()
        ok(client(t).getRange(romPath, 0, etag, 1L shl 30, whole))
        assertNull(header(t.requests[1], "Range"))
        assertNull(header(t.requests[1], "If-Range"))
        assertFalse(whole.starts[0].restart)
        assertArrayEquals(data, whole.bytes())
    }

    @Test
    fun ifRangeMismatchRestartsFromZero() {
        val t = FakeRomTransport()
        val fresh = content(120_000, seed = 3)
        t.put(romPath, fresh)
        val stale = content(120_000, seed = 0)
        val sink = MemSink(stale.copyOfRange(0, 40_000))
        val r = ok(client(t).getRange(romPath, 40_000, "\"sha256-old-etag\"", 1L shl 30, sink))
        assertTrue(r.restart)
        assertEquals(0L, r.firstByte)
        assertEquals(120_000L, r.bytes)
        assertTrue(sink.starts.single().restart)
        assertArrayEquals(fresh, sink.bytes())
        // 416: the held part is longer than the file; the caller restarts. Not a restart signal by itself.
        val longer = client(t).getRange(romPath, 500_000, t.files[romPath]!!.etag, 1L shl 30, MemSink())
        assertTrue("$longer", longer is DavFailure.Unexpected && longer.status == 416)
        // A 206 that does not start where asked is refused as a protocol failure.
        t.force = { reply206(it) }
        val wrong = client(t).getRange(romPath, 100, null, 1L shl 30, MemSink())
        assertTrue("$wrong", wrong is DavFailure.Protocol)
    }

    private fun reply206(@Suppress("UNUSED_PARAMETER") r: HttpRequest): HttpResponse =
        HttpResponse(206, "Partial Content", listOf("Content-Range" to "bytes 0-3/10"), ByteArray(4))

    @Test
    fun chunkedUploadStartContinueFinish() {
        val t = FakeRomTransport()
        val data = content(250_000)
        val src = fileOf(data)
        val hash = "sha256:" + FakeRomTransport.sha256(data)
        val seen = ArrayList<Long>()
        val r = ok(client(t).uploadFile(romPath, src, uploadId, hash, 100_000) { held, total ->
            assertEquals(250_000L, total)
            seen += held
            true
        })
        assertTrue(r.created)
        assertEquals(t.files[romPath]!!.etag, r.etag)
        assertArrayEquals(data, t.files[romPath]!!.bytes)
        assertEquals(listOf(0L, 100_000L, 200_000L), seen)
        assertEquals(1, t.methods("HEAD").size)
        val puts = t.methods("PUT")
        assertEquals(3, puts.size)
        assertEquals("bytes 0-99999/250000", header(puts[0], "Content-Range"))
        assertEquals("bytes 100000-199999/250000", header(puts[1], "Content-Range"))
        assertEquals("bytes 200000-249999/250000", header(puts[2], "Content-Range"))
        for (p in puts) {
            assertEquals(uploadId, header(p, "Slot-Upload-Id"))
            assertEquals("*", header(p, "If-None-Match"))
        }
        assertNull(header(puts[0], "Slot-Content-Hash"))
        assertNull(header(puts[1], "Slot-Content-Hash"))
        assertEquals(hash, header(puts[2], "Slot-Content-Hash"))
        assertEquals(100_000, puts[0].body!!.size)
        assertEquals(50_000, puts[2].body!!.size)

        // A second run with the same id continues where the server stopped.
        val t2 = FakeRomTransport()
        t2.parts[uploadId] = FakeRomTransport.Part(romPath, 250_000L).also { it.data.write(data, 0, 100_000) }
        ok(client(t2).uploadFile(romPath, src, uploadId, hash, 100_000))
        assertEquals("bytes 100000-199999/250000", header(t2.methods("PUT")[0], "Content-Range"))
        assertEquals(2, t2.methods("PUT").size)
        assertArrayEquals(data, t2.files[romPath]!!.bytes)

        // Cancelling from the progress callback stops with nothing finished.
        val t3 = FakeRomTransport()
        val cancelled = client(t3).uploadFile(romPath, src, uploadId, hash, 100_000) { held, _ -> held < 100_000 }
        assertTrue("$cancelled", cancelled is DavFailure.Refused)
        assertTrue(t3.files.isEmpty())
        assertEquals(100_000, t3.parts[uploadId]!!.data.size())
        // An empty file is one plain create-only PUT.
        val t4 = FakeRomTransport()
        ok(client(t4).uploadFile(romPath, fileOf(ByteArray(0)), uploadId, null))
        assertEquals("*", header(t4.requests.single(), "If-None-Match"))
        assertNull(header(t4.requests.single(), "Slot-Upload-Id"))
        assertEquals(0, t4.files[romPath]!!.bytes.size)
        // A bad id never reaches the network.
        val t5 = FakeRomTransport()
        assertTrue(client(t5).uploadFile(romPath, src, "short", null) is DavFailure.Refused)
        assertTrue(t5.requests.isEmpty())
    }

    @Test
    fun offsetMismatchRecoversByAskingHeadAgain() {
        val t = FakeRomTransport()
        val data = content(250_000)
        val src = fileOf(data)
        // After the first HEAD another session moves the server to 100000: the first chunk gets 409.
        var advanced = false
        t.force = { req ->
            if (req.method == "PUT" && !advanced) {
                advanced = true
                t.parts[uploadId] = FakeRomTransport.Part(romPath, 250_000L).also { it.data.write(data, 0, 100_000) }
            }
            null
        }
        val r = ok(client(t).uploadFile(romPath, src, uploadId, null, 100_000))
        assertTrue(r.created)
        assertArrayEquals(data, t.files[romPath]!!.bytes)
        assertEquals(2, t.methods("HEAD").size)
        val puts = t.methods("PUT")
        assertEquals("bytes 0-99999/250000", header(puts[0], "Content-Range"))
        assertEquals("bytes 100000-199999/250000", header(puts[1], "Content-Range"))

        // The failure itself carries the held offset.
        val t2 = FakeRomTransport()
        t2.parts[uploadId] = FakeRomTransport.Part(romPath, 250_000L).also { it.data.write(data, 0, 5) }
        val chunk = client(t2).uploadChunk(romPath, uploadId, 0, data.copyOf(10), 250_000L, null)
        assertTrue("$chunk", chunk is DavFailure.OffsetMismatch)
        assertEquals(5L, (chunk as DavFailure.OffsetMismatch).held)
        assertEquals(409, chunk.status)

        // A server that keeps disagreeing is given up on after three recoveries.
        val t3 = FakeRomTransport()
        t3.force = { req ->
            if (req.method == "PUT") HttpResponse(409, "Conflict", listOf("Slot-Upload-Offset" to "5"), ByteArray(0)) else null
        }
        val stuck = client(t3).uploadFile(romPath, src, uploadId, null, 100_000)
        assertTrue("$stuck", stuck is DavFailure.OffsetMismatch)
        assertEquals(4, t3.methods("PUT").size)
        assertEquals(4, t3.methods("HEAD").size)

        // A 409 without the header is the old missing-parent conflict.
        val t4 = FakeRomTransport()
        t4.force = { req -> if (req.method == "PUT") HttpResponse(409, "Conflict", emptyList(), ByteArray(0)) else null }
        assertTrue(client(t4).uploadFile(romPath, src, uploadId, null, 100_000) is DavFailure.Conflict)
    }

    @Test
    fun wrongHashAfterAssemblySurfacesAsHashMismatch() {
        val t = FakeRomTransport()
        val data = content(150_000)
        val src = fileOf(data)
        val r = client(t).uploadFile(romPath, src, uploadId, "sha256:" + "0".repeat(64), 100_000)
        assertTrue("$r", r is DavFailure.HashMismatch)
        r as DavFailure
        assertEquals(422, r.status)
        assertFalse(r.transient)
        assertTrue(t.files.isEmpty())
        assertTrue(t.parts.isEmpty())
        // A malformed hash never reaches the network.
        val t2 = FakeRomTransport()
        val bad = client(t2).uploadChunk(romPath, uploadId, 0, ByteArray(4), 4L, "md5:abc")
        assertTrue("$bad", bad is DavFailure.Refused)
        assertTrue(t2.requests.isEmpty())
    }

    @Test
    fun indexNotModifiedKeepsTheCache() {
        val t = FakeRomTransport()
        val c = client(t)
        val first = ok(c.index(DavIndexQuery(systems = listOf("psx", "neogeo")))) as DavFetched.Changed
        assertEquals(t.indexEtag, first.etag)
        assertArrayEquals(t.indexBody, first.bytes)
        val req0 = t.requests[0]
        assertEquals("/roms/index.json", req0.url.rawPath)
        assertEquals("system=psx%2Cneogeo&units=1", req0.url.rawQuery)
        assertNull(header(req0, "If-None-Match"))

        val second = ok(c.index(DavIndexQuery(systems = listOf("psx", "neogeo")), first.etag))
        assertTrue(second is DavFetched.NotModified)
        assertEquals(first.etag, header(t.requests[1], "If-None-Match"))

        // A changed index gives a new body and a new tag.
        t.indexBody = "{\"version\":1,\"files\":[]}".toByteArray(Charsets.UTF_8)
        t.indexEtag = "\"idx-fedcba9876543210\""
        val third = ok(c.index(DavIndexQuery(systems = listOf("psx", "neogeo")), first.etag)) as DavFetched.Changed
        assertEquals(t.indexEtag, third.etag)
        assertArrayEquals(t.indexBody, third.bytes)

        // Query encoding and the 413 "ask per system" answer.
        assertEquals(
            "system=psx&q=fear%20effect&include_ignored=1&units=0&fields=min",
            DavIndexQuery(listOf("psx"), "fear effect", includeIgnored = true, units = false, minFields = true).encode(),
        )
        t.force = { HttpResponse(413, "Payload Too Large", emptyList(), "too big".toByteArray()) }
        val big = c.index()
        assertTrue("$big", big is DavFailure.TooLarge)
        assertEquals(413, (big as DavFailure).status)

        // The same call reads the request queue file conditionally.
        t.force = null
        t.put("slot-roms/_requests/odin3.json", "{}".toByteArray())
        val q = ok(c.getIfChanged("slot-roms/_requests/odin3.json", null, null)) as DavFetched.Changed
        assertEquals(2, q.bytes.size)
    }

    @Test
    fun postRequestReturnsTheServerId() {
        val t = FakeRomTransport()
        val c = client(t)
        val body = "{\"op\":\"get\",\"args\":{\"query\":\"neogeo/Metal Slug 3\"},\"yes\":true}".toByteArray(Charsets.UTF_8)
        val r = ok(c.post("slot-roms/_requests/odin3.json", body))
        assertEquals("r-20261218T170102Z-0001", r.id)
        assertNotNull(r.etag)
        val req = t.requests.single()
        assertEquals("POST", req.method)
        assertEquals("application/json", header(req, "Content-Type"))
        assertArrayEquals(body, req.body)
        assertEquals("r-20261218T170102Z-0002", ok(c.post("slot-roms/_requests/odin3.json", body)).id)
        // Over 16 KiB: refused on the client. Queue full (507) is NoSpace. Another path is 405.
        val before = t.requests.size
        assertTrue(c.post("slot-roms/_requests/odin3.json", ByteArray(16 * 1024 + 1)) is DavFailure.TooLarge)
        assertEquals(before, t.requests.size)
        t.queueFull = true
        assertTrue(c.post("slot-roms/_requests/odin3.json", body) is DavFailure.NoSpace)
        t.queueFull = false
        assertTrue(c.post("slot-roms/psx/x.json", body) is DavFailure.NotAllowed)
        // An answer without an id is a protocol failure.
        t.force = { HttpResponse(201, "Created", emptyList(), "{}".toByteArray()) }
        assertTrue(c.post("slot-roms/_requests/odin3.json", body) is DavFailure.Protocol)
    }

    @Test
    fun preconditionRequiredAndFailedMapToTheirCases() {
        val t = FakeRomTransport()
        val c = client(t)
        t.put(romPath, content(10))
        // 428: a content PUT without If-None-Match.
        val noCond = c.romPut("slot-roms/psx/New.chd", ByteArray(3), PutCondition.Unconditional)
        assertTrue("$noCond", noCond is DavFailure.PreconditionRequired)
        assertEquals(428, (noCond as DavFailure).status)
        assertFalse(noCond.transient)
        // 412: create-only over an existing file, and HEAD for an upload whose destination exists.
        val exists = c.romPut(romPath, ByteArray(3), PutCondition.CreateOnly)
        assertTrue("$exists", exists is DavFailure.PreconditionFailed)
        assertTrue(c.uploadOffset(romPath, uploadId) is DavFailure.PreconditionFailed)
        assertTrue(c.uploadChunk(romPath, uploadId, 0, ByteArray(3), 3L, null) is DavFailure.PreconditionFailed)
        // Create-only on a new path works and says created.
        val created = ok(c.romPut("slot-roms/psx/New.chd", ByteArray(3), PutCondition.CreateOnly))
        assertTrue(created.created)
        // 507 and 401 through the ROM mapping; the secret never shows up.
        t.force = { HttpResponse(507, "Insufficient Storage", emptyList(), ByteArray(0)) }
        val full = c.romPut("slot-roms/psx/Other.chd", ByteArray(3), PutCondition.CreateOnly)
        assertTrue("$full", full is DavFailure.NoSpace)
        assertEquals(507, (full as DavFailure).status)
        assertFalse(full.transient)
        t.force = { HttpResponse(401, "Unauthorized", emptyList(), ByteArray(0)) }
        val denied = c.uploadOffset(romPath, uploadId)
        assertTrue("$denied", denied is DavFailure.Unauthorized)
        for (f in listOf(noCond, exists, full, denied)) {
            assertFalse((f as DavFailure).toString().contains("hunter2"))
            assertFalse(f.detail.contains("hunter2"))
        }
        // The older calls keep their old mapping: a 428 or 507 there is still the generic answer.
        t.force = { HttpResponse(428, "Precondition Required", emptyList(), ByteArray(0)) }
        val old = c.put("slot-roms/psx/Old.chd", ByteArray(1), PutCondition.Unconditional)
        assertTrue("$old", old is DavFailure.Unexpected && old.status == 428)
        t.force = { HttpResponse(507, "Insufficient Storage", emptyList(), ByteArray(0)) }
        val old2 = c.put("slot-roms/psx/Old.chd", ByteArray(1), PutCondition.Unconditional)
        assertTrue("$old2", old2 is DavFailure.ServerError && old2.transient)
        assertFalse(c.toString().contains("hunter2"))
    }

    @Test
    fun downloadStreamsWithBoundedMemory() {
        val t = FakeRomTransport()
        val data = content(3 * 1024 * 1024 + 123)
        t.put(romPath, data)
        val sink = MemSink()
        val r = ok(client(t).getRange(romPath, 0, null, 1L shl 40, sink))
        assertEquals(data.size.toLong(), r.bytes)
        assertTrue("largest write ${sink.maxWrite}", sink.maxWrite in 1..(64 * 1024))
        assertTrue(t.maxPiece <= 64 * 1024)
        assertArrayEquals(data, sink.bytes())

        // The real HTTP reader copies a 206 body to the sink in pieces of at most 64 KiB.
        val total = 300_000
        val head = "HTTP/1.1 206 Partial Content\r\nContent-Length: $total\r\nContent-Range: bytes 100-${100 + total - 1}/400000\r\n\r\n"
        val wire = head.toByteArray(Charsets.ISO_8859_1) + ByteArray(total) { 7 }
        var biggest = 0
        var written = 0L
        val counting = object : OutputStream() {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len > biggest) biggest = len
                written += len
            }
        }
        var pickedStatus = 0
        val resp = MiniHttp.readResponseRange(ByteArrayInputStream(wire), "GET", 1024, { status, _ ->
            pickedStatus = status
            counting
        }, 1L shl 30)
        assertEquals(206, resp.status)
        assertEquals(206, pickedStatus)
        assertEquals(0, resp.body.size)
        assertEquals(total.toLong(), written)
        assertTrue("largest piece $biggest", biggest <= 64 * 1024)
        // An error answer is read into memory, never given to the sink, and HEAD never streams.
        val err = MiniHttp.readResponseRange(
            ByteArrayInputStream("HTTP/1.1 404 Not Found\r\nContent-Length: 4\r\n\r\nnope".toByteArray(Charsets.ISO_8859_1)),
            "GET", 1024, { _, _ -> counting }, 100,
        )
        assertEquals(404, err.status)
        assertEquals("nope", String(err.body, Charsets.ISO_8859_1))
        // The streaming cap holds.
        var capped = false
        try {
            MiniHttp.readResponseRange(ByteArrayInputStream(wire), "GET", 1024, { _, _ -> counting }, 1000)
        } catch (e: HttpBodyTooLargeException) {
            capped = true
        }
        assertTrue(capped)

        // Through the client: a cap below the file size is TooLarge, a full disk is NoSpace.
        val small = client(t).getRange(romPath, 0, null, 1000L, MemSink())
        assertTrue("$small", small is DavFailure.TooLarge)
        val full = MemSink().also { it.failWith = IOException("No space left on device") }
        val noSpace = client(t).getRange(romPath, 0, null, 1L shl 40, full)
        assertTrue("$noSpace", noSpace is DavFailure.NoSpace)
        val broken = MemSink().also { it.failWith = IOException("disk went away") }
        assertTrue(client(t).getRange(romPath, 0, null, 1L shl 40, broken) is DavFailure.Refused)
    }
}
