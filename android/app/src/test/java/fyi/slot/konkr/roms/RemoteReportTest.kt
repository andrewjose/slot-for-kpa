package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.CloudIndicator
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.CloudReport
import fyi.slot.konkr.saves.cloud.CloudReportWait
import fyi.slot.konkr.saves.cloud.DavEntry
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavPutResult
import fyi.slot.konkr.saves.cloud.DavResult
import fyi.slot.konkr.saves.cloud.MemoryKeyValueStore
import fyi.slot.konkr.saves.cloud.PutCondition
import fyi.slot.konkr.saves.cloud.WantedOpen
import fyi.slot.konkr.saves.cloud.WebDavApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The debug report (docs/debug-log.md): what it holds, how it is masked and how it is uploaded. */
class RemoteReportTest {
    private val fake = FakeDav()

    /** What stat answers instead, once each. */
    private val stats = ArrayList<DavResult<DavEntry>>()
    private var beforePut: (String) -> Unit = {}
    private val dav = object : WebDavApi by fake {
        override fun stat(path: String): DavResult<DavEntry> = if (stats.isNotEmpty()) stats.removeAt(0) else fake.head(path)
        override fun romPut(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> {
            beforePut(path)
            return fake.romPut(path, bytes, condition)
        }
    }

    private val account = CloudPrefs(MemoryKeyValueStore()).apply {
        url = "https://pc.example:8443/dav"
        user = "marla"
        password = "p&ss w0rd"
    }
    private val scrub = RemoteScrub(account.logSecrets(), account.user, "pc.example")
    private val dir = "slot-saves/_logs/odin3"

    private fun item(n: Int, state: RomQState, error: String? = null) =
        RomQueueItem("q$n", "get", "psx/Game $n.chd", null, 1, null, null, "content://tree/primary%3AROMs/psx", state = state, error = error)

    private fun facts(
        cloud: CloudReport? = CloudReport(CloudIndicator.SYNCING, "a sync is running", CloudIndicator.UNREACHABLE, "Checking for newer saves",
            2, 1, false, 0, listOf(CloudReportWait("Save", "Some Game", "Two versions")),
            listOf(WantedOpen("Other Game", "its sync is paused", false))),
        lastStatus: String = "Synced 17:22",
        queue: List<RomQueueItem> = emptyList(),
        needs: List<RomNeedsYou> = emptyList(),
    ) = RemoteFacts("odin3", 0L, -480, "3.3.0-test21", "Maker Model", 35,
        RemoteCloudStored("AUTOMATIC", true, lastStatus, "", listOf("a note"), 1, null), cloud,
        RemoteRoms(true, RomLive(), RomWait.WIFI, queue, needs, mapOf("psx" to RomMode.AUTO, "gba" to RomMode.OFF), true, false, 0L, null, null, -1L),
        listOf(RomRequestStatus("r-1", "done", "get x: done, 1 file")))

    private fun log(text: String) = "slot-log.txt" to text.toByteArray()
    private fun text(name: String) = String(fake.files.getValue("$dir/$name").bytes, Charsets.UTF_8)
    @Suppress("UNCHECKED_CAST")
    private fun status() = RomJson.parse(text("status.json")) as Map<String, Any?>
    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.obj(key: String) = getValue(key) as Map<String, Any?>
    private fun Map<String, Any?>.list(key: String) = getValue(key) as List<*>
    private fun send(f: RemoteFacts = facts(), logs: List<Pair<String, ByteArray>> = emptyList(), id: String = "r-9", s: RemoteScrub = scrub) =
        RemoteReport.send(dav, f, id, logs, s)

    @Test fun theServersShortNameIsMaskedInARequestsText() {
        val s = RemoteScrub(emptyList(), "marla", "mypc.example")
        val f = facts().let { RemoteFacts(it.device, it.nowMs, it.utcOffsetMin, it.appVersion, it.model, it.androidApi, it.stored, it.cloud, it.roms,
            listOf(RomRequestStatus("r-1", "done", "asked by MYPC: done"), RomRequestStatus("r-2", "done", "mypcs stays"))) }
        assertEquals(RomReportResult.Kind.SENT, send(f, listOf(log("from MyPc, ok\n")), s = s).kind)
        assertFalse(text("status.json"), Regex("\\bmypc\\b", RegexOption.IGNORE_CASE).containsMatchIn(text("status.json")))
        assertTrue(text("status.json").contains("mypcs stays"))
        assertFalse(text("slot-log.txt").contains("mypc", ignoreCase = true))
        // an address has no name in front
        assertEquals("192 files", RemoteScrub(emptyList(), "", "192.168.1.5").line("192 files"))
    }

    // --- upload ---------------------------------------------------------------------------------------------

    @Test fun theStatusGoesLastAndNamesTheRequestAndTheLogs() {
        val r = send(logs = listOf(log("one\n"), "slot-log.1.txt" to "older\n".toByteArray()))
        assertEquals(RomReportResult.Kind.SENT, r.kind)
        assertEquals(listOf(dir), fake.mkdirsCalls)
        assertEquals(listOf("$dir/slot-log.txt", "$dir/slot-log.1.txt", "$dir/status.json"), fake.puts.map { it.path })
        val s = status()
        assertEquals("r-9", s["request_id"])
        assertEquals(1L, s["version"])
        assertEquals("1970-01-01T00:00:00Z", s["generated"])
        assertEquals(listOf(mapOf("name" to "slot-log.txt", "bytes" to 4L), mapOf("name" to "slot-log.1.txt", "bytes" to 6L)), s.list("logs"))
        assertEquals("syncing", s.obj("cloud")["icon"])
        assertEquals("a sync is running", s.obj("cloud")["why"])
        assertEquals("unreachable", s.obj("cloud")["trouble"])
        assertEquals("wifi", s.obj("roms")["wait"])
        assertEquals(mapOf("psx" to "auto-sync", "gba" to "off"), s.obj("roms")["modes"])
    }

    @Test fun createsFirstThenReplacesWhatIsThere() {
        send(logs = listOf(log("one\n")))
        assertTrue(fake.puts.all { it.condition is PutCondition.CreateOnly })
        val tag = fake.etagOf("$dir/slot-log.txt")!!
        fake.puts.clear()
        assertEquals(RomReportResult.Kind.SENT, send(logs = listOf(log("two\n")), id = "r-10").kind)
        assertEquals(PutCondition.IfMatch(tag), fake.puts[0].condition)
        assertEquals("two\n", text("slot-log.txt"))
        assertEquals("r-10", status()["request_id"])
    }

    @Test fun aFileThatChangedInBetweenIsLookedAtOnceMore() {
        var other = 1
        beforePut = { path -> if (other-- > 0) fake.setFile(path, "other".toByteArray()) }
        assertEquals(RomReportResult.Kind.SENT, send().kind)
        assertEquals(2, fake.puts.size)

        fake.puts.clear()
        beforePut = { path -> fake.setFile(path, "other".toByteArray()) }
        assertEquals(RomReportResult.Kind.RETRY, send().kind)
        assertEquals(2, fake.puts.size)
    }

    @Test fun whatCanWorkLaterIsTriedAgainAndARefusalIsNot() {
        fun kind(f: DavFailure): RomReportResult.Kind {
            fake.failPut = f
            return send().kind
        }
        assertEquals(RomReportResult.Kind.RETRY, kind(DavFailure.Network("down")))
        assertEquals(RomReportResult.Kind.RETRY, kind(DavFailure.ServerError(503)))
        assertEquals(RomReportResult.Kind.RETRY, kind(DavFailure.NoSpace()))
        for (f in listOf(DavFailure.Unauthorized(), DavFailure.Forbidden(), DavFailure.TooLarge(413), DavFailure.TooLarge(0), DavFailure.Refused("x"))) {
            assertEquals(f.toString(), RomReportResult.Kind.FAILED, kind(f))
        }
        fake.failPut = null
        stats.add(DavFailure.Network("cannot reach pc.example"))
        val r = send()
        assertEquals(RomReportResult.Kind.RETRY, r.kind)
        assertFalse(r.error, r.error.contains("pc.example"))
        fake.failMkdirs = DavFailure.Forbidden()
        fake.puts.clear()
        assertEquals(RomReportResult.Kind.FAILED, send().kind)
        assertTrue(fake.puts.isEmpty())
    }

    @Test fun aLogThatFailsStopsTheAnswerBeforeItsStatus() {
        fake.failPut = DavFailure.Network("down")
        send(logs = listOf(log("one\n")))
        assertEquals(listOf("$dir/slot-log.txt"), fake.puts.map { it.path })
    }

    // --- masking --------------------------------------------------------------------------------------------

    private val secrets = listOf("p&ss w0rd", "p%26ss", "pc.example", "marla", "192.0.2.7", "fd7a:115c", "box.tail0123", "ts.net", "primary%3A", "bWFybGE6")

    private val dirty = "PUT https://PC.Example:8443/dav user marla failed: p&ss w0rd and p%26ss+w0rd, p%26ss%20w0rd; " +
        "Marla@pc.example/192.0.2.7:8443, box.tail0123.TS.net. fd7a:115c:a1e0::12 in content://com.android/tree/primary%3AROMs; " +
        "Authorization: Basic bWFybGE6cA== /marla/ marlatown stays"

    private fun assertClean(text: String) {
        for (s in secrets) assertFalse("$s in $text", text.contains(s, ignoreCase = true) && s != "marla")
        assertFalse(text, Regex("(?i)\\bmarla\\b").containsMatchIn(text))
    }

    @Test fun everyFileIsMaskedAgainBeforeItIsSent() {
        val f = facts(
            cloud = CloudReport(CloudIndicator.ERROR, "x", null, dirty, 0, 0, false, 0, listOf(CloudReportWait("Save", dirty, dirty))),
            lastStatus = dirty,
            queue = listOf(item(1, RomQState.FAILED, dirty)),
            needs = listOf(RomNeedsYou("psx/A.chd", dirty)),
        )
        send(f, listOf(log("2026-12-24 17:22:01.123 INFO tag first\n$dirty\n"), "slot-log.1.txt" to "$dirty\n".toByteArray()))
        for (name in listOf("slot-log.txt", "slot-log.1.txt", "status.json")) assertClean(text(name))
        assertTrue(text("slot-log.txt").startsWith("2026-12-24 17:22:01.123 INFO tag first\n"))
        assertTrue(text("slot-log.txt").contains("marlatown stays\n"))
        assertTrue(text("status.json").contains("marlatown stays"))
    }

    @Test fun theNameOfARequestIsGivenBackAsItCame() {
        send(id = "marla-1")
        assertEquals("marla-1", status()["request_id"])
    }

    @Test fun aLineThatIsStillBeingWrittenIsLeftOut() {
        assertEquals("one\n", String(scrub.log("one\nto pc.exam".toByteArray())))
        assertEquals(0, scrub.log("half".toByteArray()).size)
        assertEquals(0, scrub.log(ByteArray(0)).size)
    }

    @Test fun onlyTheEndOfAVeryLongLogIsSentFromAWholeLineOn() {
        val out = String(scrub.log(("0123456789abcde\n".repeat(100_000)).toByteArray()))
        assertTrue(out.length in 1_000_000..1024 * 1024)
        assertTrue(out.startsWith("0123456789abcde\n") && out.endsWith("0123456789abcde\n"))
    }

    @Test fun aLogThatCannotBeMaskedIsNotSent() {
        val broken = object : RemoteScrub(account.logSecrets(), account.user) {
            override fun line(text: String): String = if (text.contains("bad")) throw IllegalStateException("x") else super.line(text)
        }
        assertEquals(RomReportResult.Kind.SENT, send(logs = listOf(log("fine\n"), "slot-log.1.txt" to "bad\n".toByteArray()), s = broken).kind)
        assertEquals(setOf("$dir/status.json"), fake.files.keys)
        assertTrue(status().list("logs").isEmpty())

        fake.puts.clear()
        assertEquals(RomReportResult.Kind.FAILED, send(facts(lastStatus = "bad"), s = broken).kind)
        assertTrue(fake.puts.isEmpty())
    }

    // --- what is in it ----------------------------------------------------------------------------------------

    @Test fun longListsAreCut() {
        val queue = (1..60).map { item(it, RomQState.QUEUED) } + (61..90).map { item(it, RomQState.FAILED, "e") } + item(99, RomQState.DONE)
        val waiting = (1..130).map { CloudReportWait("Save", "G$it", "w") }
        send(facts(CloudReport(CloudIndicator.ATTENTION, "x", null, null, 0, 0, false, 0, waiting), queue = queue,
            needs = (1..130).map { RomNeedsYou("psx/$it", "r") }))
        val roms = status().obj("roms")
        assertEquals(mapOf("open" to 60L, "failed" to 30L), roms["queue"])
        assertEquals(70, roms.list("items").size)
        assertEquals("psx/Game 90.chd", (roms.list("items").last() as Map<*, *>)["path"])
        assertEquals(100, roms.list("needs_you").size)
        assertEquals(100, status().obj("cloud").list("waiting").size)
        assertFalse(text("status.json").contains("content:"))
    }

    @Test fun aColdProcessGivesTheStoredLinesOnly() {
        send(facts(cloud = null))
        val cloud = status().obj("cloud")
        assertEquals(false, cloud["known"])
        assertEquals("Synced 17:22", cloud["last_status"])
        assertEquals("automatic", cloud["mode"])
        assertTrue(cloud.containsKey("icon"))
        assertNull(cloud["icon"])
        assertTrue(cloud.list("waiting").isEmpty())
    }
}
