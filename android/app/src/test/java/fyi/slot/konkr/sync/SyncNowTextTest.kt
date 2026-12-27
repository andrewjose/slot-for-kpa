package fyi.slot.konkr.sync

import fyi.slot.konkr.roms.RomWait
import fyi.slot.konkr.saves.cloud.ReachCause
import fyi.slot.konkr.ui.PageContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncNowTextTest {
    private val none = RequestPart.NONE
    private fun line(saves: SavesPart = SavesPart.Done(0, 0, 0), roms: RomPart = RomPart(), requests: RequestPart = none) =
        SyncNowText.line(SyncNowState.Ended(saves, roms, requests))

    private fun fits(text: String) = text.length <= SyncNowText.MAX && PageContent.wrappedLines(text, PageContent.NOTE_CHARS) <= 2

    @Test fun theRefusalsInTheirOrder() {
        fun of(playing: Boolean = false, setUp: Boolean = true, on: Boolean = true, address: Boolean = true, net: Boolean = true) =
            SyncNowRefusal.of(playing, setUp, on, address, net)?.let { SyncNowText.line(SyncNowState.Refused(it)) }
        assertEquals(null, of())
        assertEquals("Save and Eject first, then Sync Now.", of(playing = true, setUp = false, on = false, address = false, net = false))
        assertEquals("Not set up yet: Library > Saves > Cloud Saves", of(setUp = false, on = false))
        assertEquals("Sync Mode is Off: Cloud Saves > Options", of(on = false, address = false))
        assertEquals("The server address isn't accepted: see Cloud Saves", of(address = false, net = false))
        assertEquals("No network connection. Nothing was synced.", of(net = false))
        SyncNowRefusal.values().forEach { assertTrue(it.line, fits(it.line)) }
    }

    @Test fun anUnreachableServerIsTheWholeLine() {
        assertEquals("No network connection. Nothing was synced.", line(SavesPart.Unreachable(ReachCause.NO_NETWORK)))
        assertEquals("Tailscale isn't connected. Nothing was synced.", line(SavesPart.Unreachable(ReachCause.TAILSCALE_DOWN)))
        assertEquals("The server isn't answering. Nothing was synced.", line(SavesPart.Unreachable(ReachCause.SERVER_SILENT)))
        assertEquals("The server can't be reached. Nothing was synced.", line(SavesPart.Unreachable(null)))
    }

    @Test fun running() {
        assertEquals("Starting...", SyncNowText.line(SyncNowState.Running()))
        assertEquals("Checking ROMs", SyncNowText.line(SyncNowState.Running("Checking ROMs")))
        assertEquals("Cancelling...", SyncNowText.line(SyncNowState.Running("Checking ROMs", cancelling = true)))
    }

    @Test fun everySavesPhrase() {
        val saves = linkedMapOf(
            SavesPart.FirstSync to "First sync: answer its plan first",
            SavesPart.AlreadySyncing to "Saves were already syncing",
            SavesPart.GameStarted to "Saves stopped: a game started",
            SavesPart.Cancelled(3) to "Saves cancelled, 3 left",
            SavesPart.Cancelled(0) to "Saves cancelled",
            SavesPart.TimedOut(2) to "Saves timed out, 2 left",
            SavesPart.Done(0, 0, 0) to "Saves up to date",
            SavesPart.Done(0, 0, 0, later = 2) to "Saves: 2 left for later",
            SavesPart.Done(4, 0, 0, later = 2) to "Saves: 4 synced",
            SavesPart.Done(4, 0, 0) to "Saves: 4 synced",
            SavesPart.Done(4, 1, 0) to "Saves: 4 synced, 1 need your choice",
            SavesPart.Done(0, 0, 2) to "Saves: 0 synced, 2 didn't sync",
            SavesPart.Done(4, 1, 2) to "Saves: 4 synced, 1 need your choice, 2 didn't sync",
            SavesPart.Failed to "Saves didn't sync",
        )
        for ((part, words) in saves) assertEquals(words, SyncNowText.saves(part))
    }

    @Test fun everyRomPhraseTheFirstThatApplies() {
        val all = RomPart(allOff = true, open = 2, chooseFolder = true, unreadable = true, noSpace = true, needYou = 3, questions = 4, paused = true)
        assertEquals("ROMs not checked", SyncNowText.roms(all.copy(notChecked = true, listRead = false)))
        assertEquals("ROM list not read", SyncNowText.roms(all.copy(listRead = false)))
        assertEquals("ROM Sync is Off", SyncNowText.roms(all))
        // failed transfers are said before anything that could read as fine, also while others wait
        for (p in listOf(RomPart(failed = 2), RomPart(failed = 2, paused = true), RomPart(failed = 2, open = 3, wait = RomWait.WIFI)))
            assertEquals("ROMs: 2 failed, see Transfers", SyncNowText.roms(p))
        val on = all.copy(allOff = false)
        assertEquals("ROMs: 2 paused", SyncNowText.roms(on.copy(wait = RomWait.PAUSED)))
        assertEquals("ROMs: 2 wait for Wi-Fi", SyncNowText.roms(on.copy(wait = RomWait.WIFI)))
        assertEquals("ROMs: 2 wait for the charger", SyncNowText.roms(on.copy(wait = RomWait.CHARGING)))
        assertEquals("ROMs: 2 queued", SyncNowText.roms(on))
        val none = on.copy(open = 0)
        assertEquals("ROMs: choose a ROM folder", SyncNowText.roms(none))
        assertEquals("ROMs: a folder can't be read", SyncNowText.roms(none.copy(chooseFolder = false)))
        val read = none.copy(chooseFolder = false, unreadable = false)
        assertEquals("ROMs: not enough space", SyncNowText.roms(read))
        assertEquals("ROMs: 3 need you", SyncNowText.roms(read.copy(noSpace = false)))
        assertEquals("ROMs: 4 questions in ROM Sync", SyncNowText.roms(read.copy(noSpace = false, needYou = 0)))
        assertEquals("ROM Sync is paused", SyncNowText.roms(RomPart(paused = true)))
        assertEquals("ROMs up to date", SyncNowText.roms(RomPart()))
    }

    @Test fun leftForLaterIsSaidOnlyInsteadOfUpToDate() {
        assertEquals("Saves: 1 left for later. ROMs up to date.", line(SavesPart.Done(0, 0, 0, later = 1)))
        assertEquals("Saves: 0 synced, 1 didn't sync", SyncNowText.saves(SavesPart.Done(0, 0, 1, later = 2)))
        assertEquals("Saves: 0 synced, 1 need your choice", SyncNowText.saves(SavesPart.Done(0, 1, 0, later = 2)))
    }

    @Test fun theRequestPhrases() {
        assertEquals("Saves up to date. ROMs up to date.", line())
        assertEquals("Saves up to date. ROMs up to date. Debug report sent.", line(requests = RequestPart(reportSent = true)))
        assertEquals("Debug report waits", SyncNowText.requests(RequestPart(reportWaits = true)))
        assertEquals("1 PC request started", SyncNowText.requests(RequestPart(started = 1)))
        assertEquals("2 PC requests started", SyncNowText.requests(RequestPart(started = 2)))
        assertEquals("PC requests not read", SyncNowText.requests(RequestPart(notRead = true)))
    }

    @Test fun theLongestLinesFitAndTheRequestsAreDroppedFirst() {
        val saves = listOf(SavesPart.FirstSync, SavesPart.AlreadySyncing, SavesPart.GameStarted, SavesPart.Cancelled(9999),
            SavesPart.TimedOut(9999), SavesPart.Done(9999, 9999, 9999), SavesPart.Done(0, 0, 0, later = 9999), SavesPart.Failed)
        val roms = listOf(RomPart.NOT_CHECKED, RomPart.NOT_READ, RomPart(open = 9999, wait = RomWait.CHARGING),
            RomPart(unreadable = true), RomPart(chooseFolder = true), RomPart(failed = 9999), RomPart(questions = 9999), RomPart(paused = true))
        val requests = listOf(none, RequestPart(notRead = true), RequestPart(started = 9999), RequestPart(reportWaits = true))
        for (s in saves) for (r in roms) for (q in requests) {
            val text = line(s, r, q)
            assertTrue(text, fits(text))
            assertTrue(text, text.startsWith(SyncNowText.saves(s) + ". " + SyncNowText.roms(r) + "."))
        }
        assertEquals("Saves: 9999 synced, 9999 need your choice, 9999 didn't sync. ROMs: 9999 questions in ROM Sync.",
            line(SavesPart.Done(9999, 9999, 9999), RomPart(questions = 9999), RequestPart(notRead = true)))
    }
}
