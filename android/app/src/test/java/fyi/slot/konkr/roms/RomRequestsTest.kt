package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.PutCondition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RomRequestsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dav = FakeDav()
    private val qpath = "slot-roms/_requests/odin3.json"

    private class Host(val units: List<RomUnit>) : RomRequestHost {
        val gets = ArrayList<Triple<Set<String>, String, Boolean>>()
        val bulks = ArrayList<List<Any?>>()
        var items = 2
        var error: String? = null
        /** What a report ends with; null: this host has none, like one with Answer Debug Requests off. */
        var report: RomReportResult? = null
        val reports = ArrayList<Pair<String, Boolean>>()
        override fun report(requestId: String, logs: Boolean): RomReportResult {
            val r = report ?: return super.report(requestId, logs)
            reports.add(requestId to logs)
            return r
        }
        override fun units(): List<RomUnit> = units
        override fun getUnits(unitIds: Set<String>, requestId: String, dryRun: Boolean): RomHostResult {
            gets.add(Triple(unitIds, requestId, dryRun))
            return RomHostResult(items, items * 1000L, error)
        }
        override fun bulk(op: String, system: String?, requestId: String, dryRun: Boolean): RomHostResult {
            bulks.add(listOf(op, system, requestId, dryRun))
            return RomHostResult(14, 7_900_000_000L, error)
        }
    }

    private fun unit(system: String, title: String, vararg files: String) =
        RomUnit(RomUnits.unitId(system, files[0]), system, title, "single", files[0], files.toList(), emptyList())

    private val units = listOf(
        unit("psx", "Fear Effect (USA)", "psx/Fear Effect (USA) (Disc 1).chd", "psx/Fear Effect (USA) (Disc 2).chd"),
        unit("neogeo", "Metal Slug 3", "neogeo/mslug3.neo"),
        unit("snes", "Super Mario World (USA)", "snes/Super Mario World (USA).sfc"),
        unit("snes", "Super Mario World 2 - Yoshi's Island (USA)", "snes/Super Mario World 2 - Yoshi's Island (USA).sfc"),
    )

    private fun req(id: String, op: String, args: String, yes: Boolean = false, dry: Boolean = false) =
        "{\"id\":\"$id\",\"op\":\"$op\",\"args\":$args,\"yes\":$yes,\"dry_run\":$dry,\"from\":\"pc-cli\",\"at\":\"2026-12-18T17:01:02Z\",\"note\":\"\"}"

    private fun serverFile(vararg reqs: String) {
        dav.setFile(qpath, ("{\"version\":1,\"device\":\"odin3\",\"requests\":[" + reqs.joinToString(",") + "]}").toByteArray())
    }

    private fun proc(host: RomRequestHost, gate: () -> RomWait? = { null }, tracker: RomRequestTracker = RomRequestTracker(File(tmp.root, "requests.json"))) =
        RomRequestProcessor(dav, "odin3", tracker, host, gate)

    @Test fun aQueuedGetIsMatchedAndEnqueuedExactlyOnce() {
        serverFile(req("r-1", "get", "{\"query\":\"fear effect\",\"all\":false}"))
        val host = Host(units)
        val p = proc(host)
        assertEquals(1, p.refresh().started)
        assertEquals(1, host.gets.size)
        assertEquals(setOf(units[0].id), host.gets[0].first)
        assertEquals("r-1", host.gets[0].second)
        assertFalse(host.gets[0].third)
        // polled again (304, then a changed file that still holds it): nothing is matched twice
        p.refresh()
        serverFile(req("r-1", "get", "{\"query\":\"fear effect\",\"all\":false}"))
        p.refresh()
        // and not after an app restart either (the tracker is on disk)
        val p2 = proc(host)
        p2.refresh()
        assertEquals(1, host.gets.size)
        assertEquals("get fear effect: 2 files", p.pendingConfirmations().let { RomRequestTracker(File(tmp.root, "requests.json")).get("r-1")!!.summary })
    }

    @Test fun anAmbiguousRequestFailsWithTheCandidatesInItsSummary() {
        serverFile(req("r-2", "get", "{\"query\":\"mario world\"}"))
        val host = Host(units)
        val tracker = RomRequestTracker()
        val p = proc(host, tracker = tracker)
        assertEquals(0, p.refresh().started)
        assertTrue(host.gets.isEmpty())
        val e = tracker.get("r-2")!!
        assertEquals(RomReqState.FAILED, e.state)
        assertTrue(e.summary, e.summary.contains("ambiguous"))
        assertTrue(e.summary, e.summary.contains("snes/Super Mario World (USA)"))
        assertTrue(e.summary, e.summary.contains("snes/Super Mario World 2 - Yoshi's Island (USA)"))
    }

    @Test fun noMatchFails() {
        serverFile(req("r-3", "get", "{\"query\":\"zzzz qqqq\"}"))
        val tracker = RomRequestTracker()
        proc(Host(units), tracker = tracker).refresh()
        assertEquals(RomReqState.FAILED, tracker.get("r-3")!!.state)
        assertTrue(tracker.get("r-3")!!.summary.contains("no match"))
    }

    @Test fun allTakesEveryMatchOfTheBestTier() {
        serverFile(req("r-4", "get", "{\"query\":\"mario world\",\"all\":true}"))
        val host = Host(units)
        proc(host).refresh()
        assertEquals(2, host.gets[0].first.size)
    }

    @Test fun missingWithoutYesWaitsForConfirmationAndRunsOnlyAfterDoIt() {
        serverFile(req("r-5", "missing", "{\"system\":\"PSX\"}"))
        val host = Host(units)
        val tracker = RomRequestTracker()
        val p = proc(host, tracker = tracker)
        p.refresh()
        // only a dry-run plan was made, to show the numbers
        assertEquals(1, host.bulks.size)
        assertEquals(true, host.bulks[0][3])
        val e = tracker.get("r-5")!!
        assertEquals(RomReqState.WAITING, e.state)
        assertTrue(e.needsConfirm)
        assertEquals("pc-cli asked: fetch missing PSX games (14, 7.4 GiB)", e.summary)
        p.refresh(); p.refresh()                                                              // still waiting, nothing started
        assertEquals(1, host.bulks.size)
        assertEquals(1, p.pendingConfirmations().size)
        assertTrue(p.confirm("r-5"))
        assertEquals(2, host.bulks.size)
        assertEquals(false, host.bulks[1][3])
        assertEquals(RomReqState.QUEUED, tracker.get("r-5")!!.state)
        assertEquals(0, p.pendingConfirmations().size)
    }

    @Test fun missingWithYesRunsAtOnceAndDismissEndsAWaitingOne() {
        serverFile(req("r-6", "missing", "{\"system\":\"psx\"}", yes = true), req("r-7", "sync", "{\"system\":\"snes\"}"))
        val host = Host(units)
        val tracker = RomRequestTracker()
        val p = proc(host, tracker = tracker)
        p.refresh()
        assertEquals(RomReqState.QUEUED, tracker.get("r-6")!!.state)
        assertEquals(false, host.bulks.first { it[2] == "r-6" }[3])
        assertEquals(RomReqState.WAITING, tracker.get("r-7")!!.state)
        p.dismiss("r-7")
        assertEquals(RomReqState.DONE, tracker.get("r-7")!!.state)
        assertFalse(tracker.get("r-7")!!.needsConfirm)
    }

    @Test fun wifiGateKeepsARequestWaitingWithoutMatchingIt() {
        serverFile(req("r-8", "get", "{\"query\":\"metal slug 3\"}"))
        val host = Host(units)
        var gate: RomWait? = RomWait.WIFI
        val tracker = RomRequestTracker()
        val p = proc(host, { gate }, tracker)
        p.refresh()
        assertTrue(host.gets.isEmpty())
        assertEquals(RomReqState.WAITING, tracker.get("r-8")!!.state)
        assertTrue(tracker.get("r-8")!!.summary.contains("waiting for Wi-Fi"))
        gate = null
        p.refresh()
        assertEquals(1, host.gets.size)
        p.refresh()
        assertEquals(1, host.gets.size)
    }

    @Test fun finishedRequestsAreRemovedWithAConditionalPutThatOnlyDropsEntries() {
        serverFile(req("r-1", "get", "{\"query\":\"fear effect\"}"), req("r-2", "get", "{\"query\":\"metal slug 3\"}"), req("r-3", "sync", "{\"system\":\"snes\"}"))
        val host = Host(units)
        val tracker = RomRequestTracker()
        val p = proc(host, tracker = tracker)
        p.refresh()
        // r-1 finished its queue items; r-2 is still running; r-3 waits for confirmation
        val done = RomQueueItem("q1", "get", "psx/Fear Effect (USA) (Disc 1).chd", null, 1, null, null, "/x", requestId = "r-1", state = RomQState.DONE)
        val done2 = done.copy(id = "q2", path = "psx/Fear Effect (USA) (Disc 2).chd")
        val run = RomQueueItem("q3", "get", "neogeo/mslug3.neo", null, 1, null, null, "/x", requestId = "r-2", state = RomQState.RUNNING)
        p.onQueue(listOf(done, done2, run))
        assertEquals(RomReqState.DONE, tracker.get("r-1")!!.state)
        assertEquals(RomReqState.RUNNING, tracker.get("r-2")!!.state)
        val before = dav.etagOf(qpath)
        assertEquals(1, p.clearFinished())
        val put = dav.puts.last()
        assertEquals(qpath, put.path)
        assertEquals(PutCondition.IfMatch(before!!), put.condition)
        @Suppress("UNCHECKED_CAST") val body = RomJson.parse(String(put.bytes, Charsets.UTF_8)) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST") val rest = body["requests"] as List<Map<String, Any?>>
        assertEquals(listOf("r-2", "r-3"), rest.map { it["id"] })                              // same order, the others unchanged
        assertEquals("metal slug 3", (rest[0]["args"] as Map<*, *>)["query"])
        assertEquals("odin3", body["device"])
        assertTrue(tracker.get("r-1")!!.cleared)
        assertEquals(0, p.clearFinished())                                                     // nothing more to remove
    }

    @Test fun aStaleEtagRereadsAndRetriesTheRemoval() {
        serverFile(req("r-1", "get", "{\"query\":\"fear effect\"}"))
        val host = Host(units)
        val tracker = RomRequestTracker()
        val p = proc(host, tracker = tracker)
        p.refresh()
        p.onQueue(listOf(RomQueueItem("q1", "get", "psx/a", null, 1, null, null, "/x", requestId = "r-1", state = RomQState.DONE),
            RomQueueItem("q2", "get", "psx/b", null, 1, null, null, "/x", requestId = "r-1", state = RomQState.DONE)))
        // the PC appends another request after our read: the server's ETag moves on
        serverFile(req("r-1", "get", "{\"query\":\"fear effect\"}"), req("r-9", "get", "{\"query\":\"metal slug 3\"}"))
        assertEquals(1, p.clearFinished())
        assertEquals(2, dav.puts.size)                                                         // first PUT 412, second accepted
        @Suppress("UNCHECKED_CAST") val body = RomJson.parse(String(dav.files[qpath]!!.bytes, Charsets.UTF_8)) as Map<String, Any?>
        assertEquals(listOf("r-9"), (body["requests"] as List<*>).map { (it as Map<*, *>)["id"] })   // the new request survived
    }

    @Test fun requestsThatLostFilesToA404FinishAsFailed() {
        serverFile(req("r-1", "get", "{\"query\":\"fear effect\"}"))
        val tracker = RomRequestTracker()
        val p = proc(Host(units), tracker = tracker)
        p.refresh()
        p.onQueue(listOf(RomQueueItem("q1", "get", "psx/Fear Effect (USA) (Disc 1).chd", null, 1, null, null, "/x", requestId = "r-1", state = RomQState.DONE)))
        assertEquals(RomReqState.FAILED, tracker.get("r-1")!!.state)
        assertTrue(tracker.get("r-1")!!.summary.contains("no longer on the server"))
        assertNotNull(tracker.statusRows().firstOrNull { it.id == "r-1" && it.state == "failed" })
    }

    // --- debug reports --------------------------------------------------------------------------------------

    @Test fun aReportIsRefusedWhileDebugRequestsAreOff() {
        serverFile(req("r-1", "report", "{\"logs\":true}"), req("r-2", "report", "{}"))
        val host = Host(units)
        val tracker = RomRequestTracker()
        val r = proc(host, tracker = tracker).refresh()
        assertEquals(0, r.started)
        assertFalse(r.reportWaits)
        assertTrue(host.reports.isEmpty())
        for (id in listOf("r-1", "r-2")) {
            assertEquals(RomReqState.FAILED, tracker.get(id)!!.state)
            assertEquals("debug requests are off on this device", tracker.get(id)!!.summary)
        }
        assertTrue(dav.puts.isEmpty())
    }

    @Test fun aReportIsSentOnceWhateverWifiAndChargingSay() {
        serverFile(req("r-1", "report", "{\"logs\":false}"), req("r-2", "get", "{\"query\":\"metal slug 3\"}"))
        val host = Host(units).also { it.report = RomReportResult.SENT }
        val tracker = RomRequestTracker()
        val p = proc(host, { RomWait.WIFI }, tracker)
        assertEquals(0, p.refresh().started)
        p.refresh()
        assertEquals(listOf("r-1" to false), host.reports)
        assertEquals(RomReqState.DONE, tracker.get("r-1")!!.state)
        assertEquals(RomReqState.WAITING, tracker.get("r-2")!!.state)
        val before = dav.etagOf(qpath)!!
        assertEquals(1, p.clearFinished())
        assertEquals(PutCondition.IfMatch(before), dav.puts.last().condition)
        assertFalse(String(dav.files[qpath]!!.bytes, Charsets.UTF_8).contains("r-1"))
    }

    @Test fun logsAreAskedForWhenTheRequestDoesNotSay() {
        serverFile(req("r-1", "report", "{}"))
        val host = Host(units).also { it.report = RomReportResult.SENT }
        proc(host).refresh()
        assertEquals(listOf("r-1" to true), host.reports)
    }

    @Test fun aReportThatCouldNotBeSentWaitsAndGoesTheNextTime() {
        serverFile(req("r-1", "report", "{}"))
        val host = Host(units).also { it.report = RomReportResult.retry("the server isn't answering") }
        val tracker = RomRequestTracker()
        val p = proc(host, tracker = tracker)
        assertTrue(p.refresh().reportWaits)
        assertEquals(RomReqState.WAITING, tracker.get("r-1")!!.state)
        assertTrue(p.pendingConfirmations().isEmpty())
        assertEquals(0, p.clearFinished())
        host.report = RomReportResult.SENT
        assertFalse(p.refresh().reportWaits) // the file itself has not changed (304)
        assertEquals(RomReqState.DONE, tracker.get("r-1")!!.state)
        assertEquals(2, host.reports.size)
    }

    @Test fun aRefusedReportFailsAndIsNotTriedAgain() {
        serverFile(req("r-1", "report", "{}"))
        val host = Host(units).also { it.report = RomReportResult.failed("the server refused it (403)") }
        val tracker = RomRequestTracker()
        val p = proc(host, tracker = tracker)
        p.refresh()
        p.refresh()
        assertEquals(1, host.reports.size)
        assertEquals(RomReqState.FAILED, tracker.get("r-1")!!.state)
        assertEquals("debug report: the server refused it (403)", tracker.get("r-1")!!.summary)
    }

    @Test fun theNewestOfSeveralReportsAnswersForAll() {
        serverFile(req("r-1", "report", "{}"), req("r-2", "report", "{}"))
        val host = Host(units).also { it.report = RomReportResult.retry("down") }
        val tracker = RomRequestTracker()
        val p = proc(host, tracker = tracker)
        p.refresh()
        assertEquals(null, tracker.get("r-1"))
        host.report = RomReportResult.SENT
        p.refresh()
        assertEquals(listOf("r-2" to true, "r-2" to true), host.reports)
        assertEquals("answered by a newer request", tracker.get("r-1")!!.summary)
        assertEquals(RomReqState.DONE, tracker.get("r-1")!!.state)
        assertEquals("debug report sent", tracker.get("r-2")!!.summary)
        assertEquals(2, p.clearFinished())
    }

    @Test fun withNoQueueFileOneReadIsEnough() {
        val p = proc(Host(units))
        p.refresh()
        p.clearFinished()
        assertEquals(listOf("getIfChanged $qpath"), dav.calls)
        serverFile(req("r-1", "report", "{}"))
        p.refresh()
        assertEquals(1, p.clearFinished())
    }

    // ------------------------------------------------------------------------------------ cancel and orphans

    private class QueueHost(val queue: RomQueue, val paths: Map<String, List<String>>) : RomRequestHost {
        override fun units(): List<RomUnit> = emptyList()
        override fun getUnits(unitIds: Set<String>, requestId: String, dryRun: Boolean) = RomHostResult(0, 0)
        override fun bulk(op: String, system: String?, requestId: String, dryRun: Boolean): RomHostResult {
            var n = 0
            for (p in paths[system].orEmpty()) if (queue.addFor(RomQueueItem("", "get", p, null, 1, null, null, "/x"), requestId)) n++
            return RomHostResult(n, n.toLong())
        }
        override fun queueItems(): List<RomQueueItem> = queue.snapshot()
    }

    private val three = mapOf("snes" to listOf("snes/a.sfc", "snes/b.sfc", "snes/c.sfc"), "gba" to listOf("gba/d.gba"))

    private fun bulkReq(id: String, system: String) = req(id, "sync", "{\"system\":\"$system\"}", yes = true)

    private fun cancel(q: RomQueue, t: RomRequestTracker, path: String) {
        val item = q.snapshot().first { it.path == path }
        assertTrue(q.remove(item.id))
        t.cancelled(listOf(item))
    }

    @Test fun cancellingTheOnlyWaitingFileFailsTheRequest() {
        serverFile(bulkReq("r-1", "gba"))
        val q = RomQueue(); val tracker = RomRequestTracker()
        val p = proc(QueueHost(q, three), tracker = tracker)
        p.refresh()
        assertEquals(RomReqState.QUEUED, tracker.get("r-1")!!.state)
        cancel(q, tracker, "gba/d.gba")
        val before = dav.etagOf(qpath)
        p.refresh()
        assertEquals(RomReqState.FAILED, tracker.get("r-1")!!.state)
        assertEquals("sync gba: cancelled on the device", tracker.get("r-1")!!.summary)
        assertEquals(1, p.clearFinished())
        assertEquals(PutCondition.IfMatch(before!!), dav.puts.last().condition)
    }

    @Test fun cancelAllFailsBothRequests() {
        serverFile(bulkReq("r-1", "snes"), bulkReq("r-2", "gba"))
        val q = RomQueue(); val tracker = RomRequestTracker()
        val p = proc(QueueHost(q, three), tracker = tracker)
        p.refresh()
        tracker.cancelled(q.clearUnfinished())
        p.onQueue(q.snapshot())                                   // nothing is left in the queue
        assertEquals("sync snes: cancelled on the device", tracker.get("r-1")!!.summary)
        assertEquals("sync gba: cancelled on the device", tracker.get("r-2")!!.summary)
    }

    @Test fun cancellingOneOfThreeFailsOnceTheOthersFinish() {
        serverFile(bulkReq("r-1", "snes"))
        val q = RomQueue(); val tracker = RomRequestTracker(File(tmp.root, "requests.json"))
        val p = proc(QueueHost(q, three), tracker = tracker)
        p.refresh()
        cancel(q, tracker, "snes/b.sfc")
        p.onQueue(q.snapshot())
        assertEquals(RomReqState.QUEUED, tracker.get("r-1")!!.state)
        assertEquals(1, RomRequestTracker(File(tmp.root, "requests.json")).get("r-1")!!.cancelled)
        q.snapshot().forEach { q.setState(it.id, RomQState.DONE) }
        p.onQueue(q.snapshot())
        assertEquals(RomReqState.FAILED, tracker.get("r-1")!!.state)
        assertEquals("sync snes: cancelled on the device, 2 of 3 files done", tracker.get("r-1")!!.summary)
    }

    @Test fun aRestoredRequestWithNoItemsClosesAtTheNextRefresh() {
        serverFile(bulkReq("r-1", "gba"))
        val tracker = RomRequestTracker()
        tracker.put(RomReqEntry("r-1", RomReqState.QUEUED, "sync gba: 1 file", expected = 1))
        proc(QueueHost(RomQueue(), three), tracker = tracker).refresh()
        assertEquals("sync gba: its transfers are no longer queued on this device", tracker.get("r-1")!!.summary)
        assertEquals(RomReqState.FAILED, tracker.get("r-1")!!.state)
    }

    @Test fun aRequestHandledInThisRefreshIsNotAnOrphan() {
        serverFile(bulkReq("r-1", "gba"))
        val tracker = RomRequestTracker()
        // a host whose queue already lost the item again: the request still is judged only from the next refresh on
        val host = object : RomRequestHost {
            override fun units(): List<RomUnit> = emptyList()
            override fun getUnits(unitIds: Set<String>, requestId: String, dryRun: Boolean) = RomHostResult(0, 0)
            override fun bulk(op: String, system: String?, requestId: String, dryRun: Boolean) = RomHostResult(1, 1)
            override fun queueItems(): List<RomQueueItem> = emptyList()
        }
        val p = proc(host, tracker = tracker)
        p.refresh()
        assertEquals(RomReqState.QUEUED, tracker.get("r-1")!!.state)
        p.refresh()
        assertEquals(RomReqState.FAILED, tracker.get("r-1")!!.state)
    }

    @Test fun anAlreadyQueuedFileTakesTheRequestAndEndsIt() {
        serverFile(bulkReq("r-1", "gba"))
        val q = RomQueue(); val tracker = RomRequestTracker()
        q.add(RomQueueItem("", "get", "gba/d.gba", null, 1, null, null, "/x"))
        val p = proc(QueueHost(q, three), tracker = tracker)
        p.refresh()
        assertEquals("r-1", q.snapshot().single().requestId)
        assertEquals(RomReqState.QUEUED, tracker.get("r-1")!!.state)
        q.setState(q.snapshot().single().id, RomQState.DONE)
        p.onQueue(q.snapshot())
        assertEquals(RomReqState.DONE, tracker.get("r-1")!!.state)
    }

    @Test fun aFileAnotherRequestQueuedOrAlreadyDoneIsNotCounted() {
        val q = RomQueue()
        val item = RomQueueItem("", "get", "gba/d.gba", null, 1, null, null, "/x")
        assertTrue(q.addFor(item, "r-1"))
        assertFalse(q.addFor(item, "r-2"))
        assertTrue(q.addFor(item, null))
        assertEquals("r-1", q.snapshot().single().requestId)
        q.setState(q.snapshot().single().id, RomQState.DONE)
        assertFalse(q.addFor(item, "r-3", planStarted = "2000-01-01T00:00:00Z"))
        // so that request ends as "nothing to fetch"
        serverFile(bulkReq("r-4", "gba"))
        val tracker = RomRequestTracker()
        val host = object : RomRequestHost {
            override fun units(): List<RomUnit> = emptyList()
            override fun getUnits(unitIds: Set<String>, requestId: String, dryRun: Boolean) = RomHostResult(0, 0)
            override fun bulk(op: String, system: String?, requestId: String, dryRun: Boolean) =
                RomHostResult(if (q.addFor(item, requestId, "2000-01-01T00:00:00Z")) 1 else 0, 1)
        }
        proc(host, tracker = tracker).refresh()
        assertEquals("sync gba: nothing to fetch, already on this device", tracker.get("r-4")!!.summary)
    }
}
