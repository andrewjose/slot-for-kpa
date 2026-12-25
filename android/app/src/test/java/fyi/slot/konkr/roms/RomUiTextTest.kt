package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.MemoryKeyValueStore
import fyi.slot.konkr.ui.Notice
import fyi.slot.konkr.ui.NoticeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RomUiTextTest {
    private val now = 1_766_000_000_000L

    @Test fun statusLineTexts() {
        val live = RomLive(RomRunState.RUNNING, null, "psx/Fear Effect (Disc 2).chd", "get", 312L * 1048576L, 584L * 1048576L, 1, 3)
        assertEquals("Downloading Fear Effect (Disc 2), 312 of 584 MiB", RomUiText.statusLine(live, null, now))
        assertEquals("Uploading Mine, 0 of 1 MiB",
            RomUiText.statusLine(RomLive(RomRunState.RUNNING, null, "gba/Mine.gba", "push", 10L, 1048576L), null, now))
        assertEquals("Waiting for Wi-Fi", RomUiText.statusLine(RomLive(RomRunState.WAITING_WIFI), null, now))
        assertEquals("Waiting for the charger", RomUiText.statusLine(RomLive(RomRunState.WAITING_CHARGE), null, now))
        assertEquals("Paused while you play", RomUiText.statusLine(RomLive(RomRunState.PLAYING), null, now))
        assertEquals("Paused", RomUiText.statusLine(RomLive(RomRunState.PAUSED), null, now))
        assertEquals("Sign-in failed", RomUiText.statusLine(RomLive(RomRunState.ERROR, "Sign-in failed"), null, now))
        assertEquals("Idle. Not checked yet.", RomUiText.statusLine(RomLive(), null, now))
        assertEquals("Idle. Last check 5 min ago.", RomUiText.statusLine(RomLive(), now - 5 * 60_000L, now))
        assertEquals("Idle. Last check just now.", RomUiText.statusLine(RomLive(), now - 20_000L, now))
        assertEquals("Idle. Last check 3 h ago.", RomUiText.statusLine(RomLive(), now - 3 * 3_600_000L, now))
        assertEquals("Idle. Last check 1 day ago.", RomUiText.statusLine(RomLive(), now - 30 * 3_600_000L, now))
        assertEquals("Idle. Last check 4 days ago.", RomUiText.statusLine(RomLive(), now - 4 * 86_400_000L, now))
    }

    @Test fun systemNoteText() {
        assertEquals("212 on server \u00b7 180 here \u00b7 3 new here",
            RomUiText.systemNote(RomSystemRow("psx", RomMode.ON_DEMAND, 212, 180, 3)))
        assertEquals("10 on server \u00b7 10 here", RomUiText.systemNote(RomSystemRow("gba", RomMode.AUTO, 10, 10, 0)))
        assertEquals("slot has no shelf for this folder \u00b7 7 on server",
            RomUiText.systemNote(RomSystemRow("gamecube", RomMode.OFF, 7, 0, 0, known = false)))
    }

    @Test fun modeCycleOrderAndDefaults() {
        assertEquals(RomMode.ON_DEMAND, RomUiText.nextMode(RomMode.OFF))
        assertEquals(RomMode.AUTO, RomUiText.nextMode(RomMode.ON_DEMAND))
        assertEquals(RomMode.OFF, RomUiText.nextMode(RomMode.AUTO))
        // Every system starts Off.
        assertEquals(RomMode.OFF, RomUiText.defaultMode("PSX"))
        assertEquals(RomMode.OFF, RomUiText.defaultMode("gamecube"))
        // A system row steps in the order a tap cycles.
        assertEquals(RomUiText.MODES.map { RomUiText.nextMode(it) }, RomUiText.MODES.drop(1) + RomUiText.MODES.take(1))
        for (m in RomMode.values()) assertEquals(m, RomUiText.parseMode(RomUiText.modeWire(m)))
        val prefs = RomSyncPrefs(MemoryKeyValueStore())
        assertEquals(RomMode.OFF, prefs.mode("PSX"))
        assertEquals(RomMode.ON_DEMAND, prefs.cycle("psx"))
        assertEquals(RomMode.AUTO, prefs.cycle("PSX"))
        assertEquals(RomMode.AUTO, prefs.mode("psx"))
        assertEquals(RomMode.OFF, prefs.cycle("psx"))
    }

    @Test fun prefKeysMatchTheServerLibrary() {
        val kv = MemoryKeyValueStore()
        val prefs = RomSyncPrefs(kv)
        prefs.setMode("PSX", RomMode.AUTO)
        assertEquals("auto", kv.getString("mode_psx"))
        prefs.setMode("gba", RomMode.ON_DEMAND)
        assertEquals("on-demand", kv.getString("mode_gba"))
        prefs.setMode("gba", RomMode.OFF)
        assertEquals("off", kv.getString("mode_gba"))
        prefs.deviceRules = "*.sav"
        assertEquals("*.sav", kv.getString("device_rules"))
        prefs.wifiOnly = false
        assertFalse(kv.getBoolean("wifi_only", true))
    }

    @Test fun notConfiguredMessageAndPrefDefaults() {
        assertEquals("Set up Cloud Saves and turn it on first; ROM Sync uses the same server.", RomUiText.NOT_CONFIGURED)
        val prefs = RomSyncPrefs(MemoryKeyValueStore())
        assertTrue(prefs.wifiOnly)
        assertFalse(prefs.chargingOnly)
        assertEquals("", prefs.deviceRules)
        assertEquals("PAUSE", RomUiText.pauseLabel(false))
        assertEquals("RESUME", RomUiText.pauseLabel(true))
        prefs.setPushAnswered(setOf("PSX", "gba"))
        assertEquals(setOf("psx", "gba"), prefs.pushAnswered())
    }

    @Test fun statusIconStates() {
        assertEquals(RomIndicator.HIDDEN, RomStatusHub.indicatorOf(RomLive()))
        assertEquals(RomIndicator.DOWNLOADING, RomStatusHub.indicatorOf(RomLive(RomRunState.RUNNING, op = "get")))
        assertEquals(RomIndicator.UPLOADING, RomStatusHub.indicatorOf(RomLive(RomRunState.RUNNING, op = "push")))
        assertEquals(RomIndicator.PAUSED, RomStatusHub.indicatorOf(RomLive(RomRunState.PLAYING)))
        assertEquals(RomIndicator.PAUSED, RomStatusHub.indicatorOf(RomLive(RomRunState.WAITING_WIFI)))
        assertEquals(RomIndicator.FAILED, RomStatusHub.indicatorOf(RomLive(failedSinceOpened = true)))
        // T6: arrow > checking > cross > pause bar > hidden
        val failedCheck = RomWork(RomWorkState.WAITING, open = 2, checkFailed = true)
        assertEquals(RomIndicator.DOWNLOADING, RomStatusHub.indicatorOf(RomLive(RomRunState.RUNNING, op = "get"), checking = true, work = failedCheck))
        assertEquals(RomIndicator.CHECKING, RomStatusHub.indicatorOf(RomLive(failedSinceOpened = true), checking = true, work = failedCheck))
        assertEquals(RomIndicator.FAILED, RomStatusHub.indicatorOf(RomLive(RomRunState.PAUSED), work = failedCheck))
        assertEquals(RomIndicator.PAUSED, RomStatusHub.indicatorOf(RomLive(), work = RomWork(RomWorkState.WAITING, open = 2)))
        assertEquals(RomIndicator.HIDDEN, RomStatusHub.indicatorOf(RomLive(), work = RomWork(RomWorkState.NONE)))
        assertEquals(RomIndicator.DOWNLOADING, RomStatusHub.indicatorOf(RomLive(RomRunState.RUNNING, op = "get", failedSinceOpened = true)))
        assertEquals(0, RomStatusHub.barLevel(RomLive(RomRunState.RUNNING, done = 0, total = 100)))
        assertEquals(1, RomStatusHub.barLevel(RomLive(RomRunState.RUNNING, done = 10, total = 100)))
        assertEquals(2, RomStatusHub.barLevel(RomLive(RomRunState.RUNNING, done = 50, total = 100)))
        assertEquals(4, RomStatusHub.barLevel(RomLive(RomRunState.RUNNING, done = 100, total = 100)))
        RomStatusHub.source = null
        assertEquals(RomIndicator.HIDDEN, RomStatusHub.indicator())
        RomStatusHub.source = { RomLive(RomRunState.RUNNING, op = "get") }
        RomStatusHub.enabled = { false }
        assertEquals(RomIndicator.HIDDEN, RomStatusHub.indicator())
        RomStatusHub.enabled = { true }
        assertEquals(RomIndicator.DOWNLOADING, RomStatusHub.indicator())
        RomStatusHub.source = null
        RomStatusHub.enabled = { false }
    }

    /** TOASTS.md 6 and 7, ROM Sync rows: each notice's kind and text, read back through the wire parser. */
    @Test fun romNoticesKindsAndTexts() {
        fun check(wire: String, kind: NoticeKind, title: String, hint: String = "") {
            val n = Notice.parse(wire)
            assertEquals(kind, n.kind)
            assertEquals(title, n.title)
            assertEquals(hint, n.hint)
            assertTrue("line over 48 characters: $title / $hint", title.length <= 48 && hint.length <= 48)
        }
        check(RomUiText.cleanUpCheckFailed(), NoticeKind.PROBLEM, "Couldn't check the server", "Nothing was removed")
        check(RomUiText.cleanUpRemoveFailed(), NoticeKind.PROBLEM, "Something went wrong", "Some files may not have been removed")
        check(RomUiText.noShelf(), NoticeKind.PROBLEM, "slot has no shelf for this folder")
        check(RomUiText.ruleSavedNoMatch(), NoticeKind.NOTICE, "Rule saved", "It matches no file yet")
        check(RomUiText.forgot("Fear Effect.chd"), NoticeKind.NOTICE, "Forgot Fear Effect.chd", "It can download again")
        check(RomUiText.serverLibraryMissing(), NoticeKind.PROBLEM, "Server Library is not in this build")
        check(RomUiText.serverLibraryOpenFailed(), NoticeKind.PROBLEM, "Couldn't open the Server Library")
        check(RomUiText.serverUnreachable(), NoticeKind.PROBLEM, "Server can't be reached")
        check(RomUiText.automaticNothing(true), NoticeKind.NOTICE, "Nothing to transfer")
        check(RomUiText.automaticNothing(false), NoticeKind.NOTICE,
            "Server list is out of date", "Only safe downloads were planned")
        check(RomUiText.needsYou(1), NoticeKind.NOTICE, "1 game may differ on the server", "See Needs You in ROM Sync > Sync Settings")
        check(RomUiText.needsYou(3), NoticeKind.NOTICE, "3 games may differ on the server", "See Needs You in ROM Sync > Sync Settings")
        check(RomUiText.listTooOld(), NoticeKind.PROBLEM, "Sync needs a new server list", "The server can't be read now. Get still works")
        check(RomUiText.cancelledFile(), NoticeKind.NOTICE, "File cancelled", "Its part is kept 7 days and resumes")
        check(RomUiText.removedFromQueue("a.chd"), NoticeKind.NOTICE, "a.chd removed from the queue")
        check(RomUiText.nothingTransferring(), NoticeKind.FLASH, "Nothing is transferring")
        check(RomUiText.queueCleared(), NoticeKind.FLASH, "Transfer queue cleared")
        check(RomUiText.alreadyIgnored(), NoticeKind.FLASH, "Already ignored on this device")
        check(RomUiText.ignoredCount(3), NoticeKind.NOTICE, "3 games ignored on this device")
        check(RomUiText.ignoredCount(1), NoticeKind.NOTICE, "1 game ignored on this device")
        check(RomUiText.nothingMissing("PSX"), NoticeKind.FLASH, "Nothing is missing for PSX")
        assertEquals(Notice(NoticeKind.PROGRESS, "Planning", "", RomUiText.PLANNING_TOPIC), Notice.parse(RomUiText.planning()))
        check(RomUiText.noRomFolder("PSX"), NoticeKind.PROBLEM, "No ROM folder for PSX", "Library > ROM Folder")
        check(RomUiText.getNothing(null), NoticeKind.NOTICE, "Already on this device")
        check(RomUiText.getNothing("Already synced"), NoticeKind.NOTICE, "Already synced")
        check(RomUiText.planFailed(), NoticeKind.PROBLEM, "Couldn't plan that", "Nothing was changed")
        check(RomUiText.matchesServer("PSX"), NoticeKind.FLASH, "PSX matches the server")
        check(RomUiText.renameFailed(2), NoticeKind.PROBLEM, "2 files could not be renamed", "They were left alone")
        check(RomUiText.renameFailed(1), NoticeKind.PROBLEM, "1 file could not be renamed", "It was left alone")
        check(RomUiText.nothingToTransfer(), NoticeKind.FLASH, "Nothing to transfer")
        check(RomUiText.filesQueued(4), NoticeKind.NOTICE, "4 files added to the queue")
        check(RomUiText.filesQueued(1), NoticeKind.NOTICE, "1 file added to the queue")
        check(RomUiText.reportSent(), NoticeKind.NOTICE, "Debug report sent to your server")
        check(RomUiText.startFailed(), NoticeKind.PROBLEM, "Couldn't start the transfers")
    }
}
