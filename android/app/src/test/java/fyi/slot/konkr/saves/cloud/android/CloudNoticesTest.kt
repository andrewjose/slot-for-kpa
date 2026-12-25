package fyi.slot.konkr.saves.cloud.android

import fyi.slot.konkr.saves.cloud.StateLeftKind
import fyi.slot.konkr.saves.BackupId
import fyi.slot.konkr.saves.BackupInfo
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.cloud.CancelToken
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.NotCheckedWhy
import fyi.slot.konkr.saves.cloud.PreviousSave
import fyi.slot.konkr.saves.cloud.Resolution
import fyi.slot.konkr.saves.cloud.ResolveResult
import fyi.slot.konkr.saves.cloud.Side
import fyi.slot.konkr.saves.cloud.CloudStates
import fyi.slot.konkr.saves.cloud.StateReport
import fyi.slot.konkr.saves.cloud.SyncMode
import fyi.slot.konkr.saves.cloud.SyncReport
import fyi.slot.konkr.saves.testutil.testGame
import fyi.slot.konkr.ui.Notice
import fyi.slot.konkr.ui.NoticeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudNoticesTest {
    private val longTitle = "The Legend of Zelda - A Link to the Past & Four Swords (USA, Australia)"
    private val secretDetail = "failed to connect to pc.tail1234.ts.net/100.101.102.103 (port 443) user:hunter2"

    private val failures = listOf(
        DavFailure.Unauthorized(secretDetail), DavFailure.Forbidden(secretDetail), DavFailure.NotFound(secretDetail),
        DavFailure.Network(secretDetail), DavFailure.Tls(secretDetail), DavFailure.Refused(secretDetail),
        DavFailure.Refused("plain http"), DavFailure.ServerError(503, secretDetail),
        DavFailure.Protocol(200, secretDetail), DavFailure.Unexpected(302, secretDetail),
    )

    private fun parse(wire: String): Notice {
        assertEquals(wire, 4, wire.split(Notice.SEPARATOR).size)
        val n = Notice.parse(wire)
        assertTrue(wire, n.title.isNotBlank())
        return n
    }

    private fun fits(n: Notice) {
        assertTrue(n.title, n.title.length <= CloudNotices.LINE)
        assertTrue(n.hint, n.hint.length <= CloudNotices.LINE)
    }

    @Test fun failuresRefusalsAndQuestionsAreProblems() {
        val wires = failures.flatMap { listOf(CloudNotices.syncFailed(it), CloudNotices.copiesUnreadable(it)) } +
            NotCheckedWhy.values().map { CloudUiText.notCheckedToast(it, 10_000L) } +
            CancelToken.Reason.values().map { CloudNotices.syncStopped(it, 120_000L) } +
            listOf(
                CloudNotices.ejectFirst(), CloudNotices.alreadyRunning(), CloudNotices.firstSyncFirst(),
                CloudNotices.cleanUpRunning(), CloudNotices.cancelLater(), CloudNotices.pullFailed("the copy is empty"),
                CloudNotices.restoreFailed("download failed"), CloudUiText.needsChoiceToast(),
                CloudUiText.resolved(ResolveResult.Stale, longTitle, Resolution.KeepCloud),
                CloudUiText.resolved(ResolveResult.Failed("a game is running"), longTitle, Resolution.KeepCloud),
                CloudUiText.stateResolved(CloudStates.StateResolve.Stale, longTitle, true),
                CloudUiText.stateResolved(CloudStates.StateResolve.Failed("a game is running"), longTitle, true),
                CloudUiText.restorePreviousResult(PreviousSave.Result.Failed("a game is running"), longTitle),
            )
        for (wire in wires) {
            val n = parse(wire)
            assertEquals(wire, NoticeKind.PROBLEM, n.kind)
            fits(n)
            assertFalse(wire, listOf("ts.net", "100.101", "hunter2").any { it in wire })
        }
    }

    @Test fun confirmationsKeepTheTitleWithinALine() {
        val wires = listOf(
            CloudNotices.restored(longTitle), CloudNotices.using(longTitle), CloudNotices.stateInSlot("9", longTitle),
            CloudUiText.resolved(ResolveResult.Done, longTitle, Resolution.KeepCloud),
            CloudUiText.stateResolved(CloudStates.StateResolve.Done, longTitle, true),
            CloudUiText.restorePreviousResult(PreviousSave.Result.NoPrevious, longTitle),
        )
        for (wire in wires) {
            val n = parse(wire)
            assertEquals(wire, NoticeKind.NOTICE, n.kind)
            assertTrue("news about a save is kept: $wire", n.kept)
            fits(n)
        }
    }

    @Test fun anAppliedAnswerSaysWhichCopyWasKept() {
        for ((choice, title) in listOf(
            Resolution.KeepCloud to "Kept the cloud save", Resolution.KeepDevice to "Kept this device's save",
            Resolution.KeepBoth(Side.CLOUD) to "Kept both, using the cloud save",
            Resolution.KeepBoth(Side.DEVICE) to "Kept both, using this device's save",
        )) assertEquals(Notice(NoticeKind.NOTICE, title, "Zelda", kept = true), parse(CloudUiText.resolved(ResolveResult.Done, "Zelda", choice)))
        for ((cloud, title) in listOf(true to "Kept the cloud's save state", false to "Kept this device's save state"))
            assertEquals(Notice(NoticeKind.NOTICE, title, "Zelda", kept = true),
                parse(CloudUiText.stateResolved(CloudStates.StateResolve.Done, "Zelda", cloud)))
    }

    private fun replacedReport(vararg titles: String) = SyncReport().apply {
        for (t in titles) replaced.add(testGame("$t.gba", "mGBA"))
    }

    /** Review finding 1: short, a problem that waits until seen, and beside whatever else the sync has to say. */
    @Test fun aReplacedSaveIsToldBesideAChoiceOrATimeOut() {
        val report = replacedReport("Zelda")
        fun told(wires: List<String>) = wires.map { parse(it).also(::fits) }
        val alone = told(CloudNotices.backgroundSync(report, choices = 0)).single()
        assertEquals(Notice(NoticeKind.PROBLEM, "Cloud save replaced this device's", "Zelda. Undo in Save Backups", kept = true), alone)
        assertEquals(listOf(alone.title, "1 save needs your choice"), told(CloudNotices.backgroundSync(report, choices = 1)).map { it.title })
        assertEquals(listOf(alone.title, "Cloud saves: 0 up, 0 down"), told(CloudNotices.syncDone(report, null, choices = 0)).map { it.title })
        report.stopped = CancelToken.Reason.TIMED_OUT
        report.timeoutMs = 120_000L
        assertEquals(listOf(alone.title, "Sync timed out after 2 min"), told(CloudNotices.backgroundSync(report, choices = 1)).map { it.title })
        val long = told(CloudNotices.backgroundSync(replacedReport(longTitle), choices = 0)).single()
        assertTrue(long.hint, long.hint.endsWith("\u2026. Undo in Save Backups"))
        val three = told(CloudNotices.backgroundSync(replacedReport("A", "B", "C"), choices = 0)).single()
        assertEquals("Cloud saves replaced 3 of this device's", three.title)
        assertEquals("Undo in each game's Save Backups", three.hint)
    }

    @Test fun theLongSentencesAreInTheHelpNotOnTheNotice() {
        val report = replacedReport("Zelda")
        report.notices.add("Zelda (srm): uploaded, and the cloud copy changed: its size changed from 8192 to 32768 bytes.")
        for (wire in CloudNotices.backgroundSync(report, choices = 0) + CloudNotices.syncDone(report, null, choices = 0)) fits(parse(wire))
        assertEquals(CloudNotices.DETAILS_AT, parse(CloudNotices.backgroundSync(report, choices = 0).last()).hint)
        val notes = CloudNotices.syncNotes(report)
        assertEquals("Zelda: the cloud save replaced this device's. The one it had is in this game's Save Backups > Backups.", notes[0])
        assertEquals(report.notices, notes.drop(1))
        fun help(notes: String) = CloudUiText.page("https://pc.ts.net", "a", "P", SyncMode.AUTOMATIC, false, "", false, 0, notes = notes)
        assertTrue(help("T " + notes[0]).endsWith("Notes of the last syncs:\nT " + notes[0]))
        assertFalse(help("").contains("Notes"))
    }

    @Test fun aRestoreWithAWarningIsAProblem() {
        val info = BackupInfo(BackupId("mGBA", "Zelda", "b"), BackupReason.CLOUD, "", 1L, emptyList())
        val clean = parse(CloudUiText.restorePreviousResult(PreviousSave.Result.Done(info, null), longTitle))
        assertEquals(NoticeKind.NOTICE, clean.kind)
        fits(clean)
        val warned = parse(CloudUiText.restorePreviousResult(PreviousSave.Result.Done(info, "no clock file"), "Zelda"))
        assertEquals(NoticeKind.PROBLEM, warned.kind)
        assertEquals("Zelda: no clock file", warned.hint)
    }

    @Test fun aFailureKeepsItsWholeReasonButNoAddress() {
        val why = "could not back up the current save first: connect to https://u:pw@nas.lan:8443/dav and /10.0.0.2:80 failed"
        val n = parse(CloudNotices.restoreFailed(why))
        assertEquals("could not back up the current save first: connect to the server and the server failed", n.hint)
        assertEquals("download failed (the server)", CloudNotices.reason("download failed (myserver)", "myserver"))
        assertEquals("no Zelda.srm to go with the download", CloudNotices.reason("no Zelda.srm to go with the download", "pc"))
    }

    @Test fun workInProgressCarriesItsTopic() {
        assertEquals(Notice(NoticeKind.PROGRESS, "Downloading the save state", "", "state"),
            parse(CloudNotices.progress("Downloading the save state", "state")))
    }

    @Test fun redactionLeavesTheWireFormAlone() {
        val wire = CloudNotices.redacted(CloudNotices.problem("Couldn't pull it", "E is the password")) { it.replace("E", "***") }
        val n = parse(wire)
        assertEquals(NoticeKind.PROBLEM, n.kind)
        assertEquals("*** is the password", n.hint)
    }

    @Test fun aStatesSummaryWithAnythingLeftOverIsAProblem() {
        val clean = StateReport()
        clean.pushed.add("a")
        clean.manualPulled.add("b")
        val ok = parse(CloudNotices.statesSummary(clean))
        assertEquals(NoticeKind.NOTICE, ok.kind)
        assertEquals("States: 1 up, 1 down", ok.title)
        assertEquals("", ok.hint)
        val bad = StateReport()
        bad.errors.add("x")
        bad.asked.add("Zelda")
        val n = parse(CloudNotices.statesSummary(bad))
        assertEquals(NoticeKind.PROBLEM, n.kind)
        assertEquals("1 failed, 1 to choose", n.hint)
        assertEquals("No save states moved", n.title)
    }

    @Test fun aStateLeftAloneFitsOnItsTwoLines() {
        for (kind in StateLeftKind.values()) {
            val fields = CloudNotices.stateLeft(kind).split(Notice.SEPARATOR)
            assertTrue(fields[2], fields[2].isNotEmpty() && fields[2].length <= CloudNotices.LINE)
            assertTrue(fields[3], fields[3].isNotEmpty() && fields[3].length <= CloudNotices.LINE)
        }
    }
}
