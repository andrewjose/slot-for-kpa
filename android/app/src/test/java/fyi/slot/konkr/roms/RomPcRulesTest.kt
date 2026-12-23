package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavFile
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.DavResult
import fyi.slot.konkr.saves.cloud.WebDavApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

/** Per-device ignore lists kept on the PC (`_devices/<name>/.slotignore`). */
class RomPcRulesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val files = HashMap<String, ByteArray>()
    private var down = false
    private val asked = ArrayList<String>()
    private val api: WebDavApi = object : WebDavApi by FakeDav() {
        override fun get(path: String, maxBytes: Int): DavResult<DavFile> {
            asked.add(path)
            if (down) return DavFailure.Network("offline")
            val b = files[path] ?: return DavFailure.NotFound("none")
            return if (b.size > maxBytes) DavFailure.TooLarge(200) else DavOk(DavFile(b, "\"e\"", 0L))
        }
    }

    private fun rules() = RomPcRules(File(tmp.root, "rom-sync/pc-rules.json"))
    private val at = "slot-roms/_devices/KPA/.slotignore"

    @Test fun theFolderIsTheStatusFoldersName() {
        assertEquals("KPA", RomPcRules.folderOf("KPA"))
        assertEquals("AYN Thor", RomPcRules.folderOf("AYN Thor"))
        assertEquals("Odin", RomPcRules.folderOf("Odin. "))
        assertEquals("device", RomPcRules.folderOf(".."))
        assertEquals("_devices\\KPA\\.slotignore", RomPcRules.shownPath("KPA"))
    }

    @Test fun aListIsReadAndKeptAcrossRestarts() {
        files[at] = "# no PS2 here\n/ps2/\n".toByteArray()
        val r = rules().refresh(api, "KPA")
        assertTrue(r.known)
        assertNull(r.failure)
        assertEquals(listOf(at), asked)
        assertEquals("# no PS2 here\n/ps2/\n", rules().load()!!.text)
        assertEquals(".slotignore", rules().load()!!.file)
    }

    @Test fun notepadsTxtNameIsReadToo() {
        files["$at.txt"] = "/ps2/".toByteArray()
        assertEquals(".slotignore.txt", rules().refresh(api, "KPA").list!!.file)
    }

    @Test fun noFileMeansNoRulesAndADeletedFileEndsThem() {
        val none = rules().refresh(api, "KPA")
        assertTrue(none.known)
        assertNull(none.list!!.file)
        assertEquals("", none.list!!.text)
        files[at] = "/ps2/".toByteArray()
        rules().refresh(api, "KPA")
        files.clear()
        assertEquals("", rules().refresh(api, "KPA").list!!.text)
    }

    @Test fun anErrorKeepsTheLastGoodCopy() {
        files[at] = "/ps2/".toByteArray()
        rules().refresh(api, "KPA")
        down = true
        val r = rules().refresh(api, "KPA")
        assertTrue(r.known)
        assertTrue(r.failure is DavFailure.Network)
        assertEquals("/ps2/", r.list!!.text)
        // also under a new device name: the old list stays until the PC answers for the new one
        assertEquals("/ps2/", rules().refresh(api, "KPA 2").list!!.text)
        down = false
        assertEquals("", rules().refresh(api, "KPA 2").list!!.text)
    }

    @Test fun neverReadAndUnreadableIsUnknown() {
        down = true
        val r = rules().refresh(api, "KPA")
        assertFalse(r.known)
        assertTrue(r.failure is DavFailure.Network)
    }

    @Test fun anUnusableFileKeepsTheLastGoodRulesAndSaysWhy() {
        files[at] = "/ps2/".toByteArray()
        rules().refresh(api, "KPA")
        files[at] = byteArrayOf(0x50, 0x4b, 3, 4, 0, 0)
        var r = rules().refresh(api, "KPA")
        assertEquals("/ps2/", r.list!!.text)
        assertEquals(RomPcRules.NOT_TEXT, r.list!!.problem)
        files[at] = ByteArray(RomPcRules.MAX_BYTES + 1) { 'a'.code.toByte() }
        r = rules().refresh(api, "KPA")
        assertEquals("/ps2/", r.list!!.text)
        assertEquals(RomPcRules.TOO_BIG, r.list!!.problem)
        files[at] = "/n64/".toByteArray()
        assertNull(rules().refresh(api, "KPA").list!!.problem)
    }

    @Test fun badLinesAreSkippedAndTheRestApplies() {
        val set = IgnoreRules.deviceLayered("", "", "!\n/ps2/\n[\n")
        assertTrue(set.check("ps2/a.iso", false).ignored)
        assertFalse(set.check("gba/a.gba", false).ignored)
    }

    @Test fun whatNotepadSavesDecodes() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        assertEquals("/ps2/", RomPcRules.decode(bom + "/ps2/".toByteArray()))
        assertEquals("/ps2/", RomPcRules.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "/ps2/".toByteArray(Charsets.UTF_16LE)))
        assertEquals("/ps2/", RomPcRules.decode(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "/ps2/".toByteArray(Charsets.UTF_16BE)))
        assertNull(RomPcRules.decode(byteArrayOf(1, 0, 2)))
    }

    @Test fun thePcListComesAfterTheSharedOneAndBeforeTheDevices() {
        val set = IgnoreRules.deviceLayered("*.iso\n", "/psx/no.iso\n", "!/psx/*.iso\n/ps2/\n")
        assertFalse("the PC list brings it back", set.check("psx/yes.iso", false).ignored)
        assertTrue("the device's own list has the last word", set.check("psx/no.iso", false).ignored)
        assertTrue(set.check("gba/x.iso", false).ignored)
        assertEquals("ps2/a.chd: skipped because folder ps2 is skipped by PC device rule line 2 (/ps2/). A ! rule cannot " +
            "bring back a file inside a skipped folder; use ps2/* instead.", set.explain("ps2/a.chd"))
    }

    // ---- what a skipped game is safe from -------------------------------------------------------------------

    private val skipPs2 = IgnoreRules.deviceLayered("", "", "/ps2/\n")

    @Test fun skippedGamesAreNotFetchedPushedOrRenamed() {
        fun sf(path: String, hash: String) = RomServerFile(path, 5, hash, null, 0L, null, null)
        val server = RomIndexData(true, "", listOf(sf("ps2/new.iso", "sha256:a"), sf("ps2/both.iso", "sha256:b"),
            sf("gba/a.gba", "sha256:c")), emptyList())
        val local = listOf(RomLocalFile("ps2/both.iso", 9, 1L), RomLocalFile("ps2/mine.iso", 7, 1L))
        val plan = RomSyncPlan.plan(RomPlanInput(
            run = RomRun.SYNC, systems = listOf("ps2", "gba"), index = server, listingOk = true, local = local,
            localSheets = emptyMap(), state = RomSyncIndex("https://pc"), removedHere = RomRemovedHere(),
            localOnly = RomLocalOnly(), pushAnswered = setOf("ps2", "gba"), ignore = skipPs2, device = "KPA",
            freeBytes = -1L, localHash = { "sha256:other" }))
        assertEquals(listOf("gba/a.gba"), plan.actions.filter { it.op != RomOp.SKIP }.map { it.path })
    }

    @Test fun cleanUpNeverOffersASkippedGame() {
        val now = Instant.parse("2026-12-19T12:00:00Z").toEpochMilli()
        val idx = RomSyncIndex("https://pc")
        for (p in listOf("ps2/old.iso", "gba/old.gba")) {
            idx.put(RomIndexEntry(p, "/sd/$p", 100, 1L, "samp1:aa", "samp1:aa", "downloaded", "2026-12-01T10:00:00Z"))
        }
        val listing = RomServerIndexCache.fromBody("\"x\"", "2026-12-19T11:00:00Z",
            """{"complete":true,"files":[{"path":"gba/x.gba","size":1,"hash":"samp1:aa","etag":"\"e\"","mtime_ns":1,"unit":null,"ignored":null}]}""")
        val got = RomCleanUp.load(idx, null, now, { listing }, isIgnored = { skipPs2.check(it, false).ignored }) as RomCleanUpResult.Ready
        assertEquals(listOf("gba/old.gba"), got.items.flatMap { g -> g.files.map { it.path } })
    }

    // ---- downloads already queued ---------------------------------------------------------------------------

    private fun item(path: String, request: String? = null) =
        RomQueueItem("", "get", path, null, 100, "\"e\"", "sha256:aa", "/x/" + path.substringAfterLast('/'), requestId = request)

    @Test fun queuedFilesARuleNowSkipsLeaveTheQueue() {
        val q = RomQueue(File(tmp.root, "queue.json"))
        q.add(item("ps2/a.iso", "r-1"))
        q.add(item("gba/b.gba", "r-1"))
        q.add(item("ps2/c.iso", "r-2"))
        val failed = q.add(item("ps2/d.iso"))
        q.setState(failed, RomQState.FAILED, "offline")
        val running = q.add(item("ps2/e.iso"))
        q.setState(running, RomQState.RUNNING)
        val tracker = RomRequestTracker(File(tmp.root, "requests.json"))
        tracker.put(RomReqEntry("r-1", RomReqState.QUEUED, "get x: 2 files", expected = 2))
        tracker.put(RomReqEntry("r-2", RomReqState.QUEUED, "get y: 1 file", expected = 1))
        val gone = q.dropIgnored { skipPs2.check(it, false).ignored }
        tracker.skipped(gone)
        assertEquals(listOf("ps2/a.iso", "ps2/c.iso", "ps2/d.iso"), gone.map { it.path }.sorted())
        assertEquals("the running one is left to its cancel flag", listOf("gba/b.gba", "ps2/e.iso"), q.snapshot().map { it.path }.sorted())
        assertEquals(1, tracker.get("r-1")!!.expected)
        assertEquals(RomReqState.QUEUED, tracker.get("r-1")!!.state)
        assertEquals(RomReqState.DONE, tracker.get("r-2")!!.state)
        assertEquals("get y: skipped by an ignore rule", tracker.get("r-2")!!.summary)
        assertEquals(q.snapshot().size, RomQueue(File(tmp.root, "queue.json")).snapshot().size)
    }

    // ---- on screen ------------------------------------------------------------------------------------------

    @Test fun theCardAndItsPageSayWhereTheFileGoes() {
        assertEquals(listOf("PC list for KPA", "Not read from the PC yet"), RomUiText.pcCard("KPA", null))
        assertEquals(listOf("PC list for KPA", "No file on the PC"), RomUiText.pcCard("KPA", RomPcList("KPA", null, "")))
        val l = RomPcList("KPA", ".slotignore", "# x\n/ps2/\n!\n")
        assertEquals(listOf("PC list for KPA", "1 rule(s) in effect"), RomUiText.pcCard("KPA", l))
        val page = RomUiText.pcPage("KPA", l)
        assertTrue(page, page.contains("_devices\\KPA\\.slotignore"))
        assertTrue(page, page.contains("/ps2/") && page.contains("Skipped, line 3"))
        assertTrue(RomUiText.pcPage("KPA", RomPcList("KPA", ".slotignore", "", RomPcRules.NOT_TEXT)).contains("not a text file"))
        assertEquals("Not read from the PC yet", RomUiText.pcCard("Thor", l)[1])
    }
}
