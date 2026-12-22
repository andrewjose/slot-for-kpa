package fyi.slot.konkr.saves.cloud.android

import fyi.slot.konkr.saves.BackupId
import fyi.slot.konkr.saves.BackupInfo
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.cloud.CancelToken
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.NotCheckedWhy
import fyi.slot.konkr.saves.cloud.PreviousSave
import fyi.slot.konkr.saves.cloud.ResolveResult
import fyi.slot.konkr.saves.cloud.CloudStates
import fyi.slot.konkr.saves.cloud.StateReport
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
                CloudNotices.cleanUpRunning(), CloudNotices.pullFailed("the copy is empty"),
                CloudNotices.restoreFailed("download failed"), CloudUiText.needsChoiceToast(),
                CloudUiText.resolved(ResolveResult.Stale, longTitle),
                CloudUiText.resolved(ResolveResult.Failed("a game is running"), longTitle),
                CloudUiText.stateResolved(CloudStates.StateResolve.Stale, longTitle),
                CloudUiText.stateResolved(CloudStates.StateResolve.Failed("a game is running"), longTitle),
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
            CloudUiText.resolved(ResolveResult.Done, longTitle),
            CloudUiText.stateResolved(CloudStates.StateResolve.Done, longTitle),
            CloudUiText.restorePreviousResult(PreviousSave.Result.NoPrevious, longTitle),
        )
        for (wire in wires) {
            val n = parse(wire)
            assertEquals(wire, NoticeKind.NOTICE, n.kind)
            assertTrue("news about a save is kept: $wire", n.kept)
            fits(n)
        }
        assertEquals("Zelda's save state", parse(CloudUiText.stateResolved(CloudStates.StateResolve.Done, "Zelda")).hint)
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
}
