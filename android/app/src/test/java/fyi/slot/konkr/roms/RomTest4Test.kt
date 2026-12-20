package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** test4 items without a better home: device default ignore rules, the busy state, the mode-change undo text. */
class RomTest4Test {
    @Test fun deviceDefaultsSkipSavesStatesAndBackupsOnlyOnTheDevice() {
        val dev = IgnoreRules.deviceLayered("", "")
        for (p in listOf("gba/Game.srm", "snes/Game.SRM", "psx/Game.state", "psx/Game.state1", "psx/Game.state.auto", "nes/Game.nes.before-slot", "psx/sub/x.State9")) {
            assertTrue(p, dev.check(p, false).ignored)
        }
        for (p in listOf("gba/Game.gba", "psx/Game.chd", "psx/States Of Mind.cue", "nes/statement.nes")) {
            assertFalse(p, dev.check(p, false).ignored)
        }
        assertEquals("device-default", dev.check("gba/Game.srm", false).rule!!.source)
        // the server, the CLI and the shared vectors use layered(): no device defaults there
        assertFalse(IgnoreRules.layered("", "").check("gba/Game.srm", false).ignored)
        // built-in still first, and a device '!' rule brings a file back
        assertTrue(dev.check("gba/Thumbs.db", false).ignored)
        assertFalse(IgnoreRules.deviceLayered("", "!/gba/Keep.srm").check("gba/Keep.srm", false).ignored)
        assertTrue(IgnoreRules.deviceLayered("", "!/gba/Keep.srm").check("gba/Other.srm", false).ignored)
        assertTrue(dev.explain("gba/Game.srm").contains("device default rule"))
        assertTrue(IgnoreRules.parse(IgnoreRules.DEVICE_DEFAULTS, "x").errors.isEmpty())
    }

    @Test fun aBusyRetryShowsANeutralWaitingStateNotTheFailedCross() {
        val busy = RomLive(state = RomRunState.WAITING_SERVER, reason = RomTransferEngine.BUSY_TEXT, path = "gba/A.gba", op = "push")
        assertEquals(RomIndicator.PAUSED, RomStatusHub.indicatorOf(busy))
        assertEquals("Server busy, trying again · A", RomLiveText.notification(busy))
        assertTrue(RomUiText.statusLine(busy, null, 0L).startsWith("Waiting for the server"))
        assertEquals("waiting-server", RomRunState.WAITING_SERVER.wire)
        assertEquals(RomIndicator.FAILED, RomStatusHub.indicatorOf(RomLive(state = RomRunState.ERROR)))
    }

    @Test fun modeChangeToastAndUndoPutTheOldModeBack() {
        val prefs = RomSyncPrefs(fyi.slot.konkr.saves.cloud.MemoryKeyValueStore())
        val before = prefs.mode("psx")
        val next = prefs.cycle("psx")
        assertEquals(RomMode.ON_DEMAND, before)
        assertEquals(RomMode.OFF, next)
        val t = RomUiText.modeChanged("psx", before, next)
        assertEquals("PSX: On demand -> Off. Automatic passes skip it. Tap UNDO below the systems to change it back.", t)
        assertEquals("UNDO: PSX BACK TO ON DEMAND", RomUiText.undoLabel("psx", before))
        prefs.setMode("psx", before)                                   // what UNDO does
        assertEquals(RomMode.ON_DEMAND, prefs.mode("psx"))
        assertEquals("PSX is On demand again.", RomUiText.modeRestored("psx", before))
        assertFalse(RomUiText.modeChanged("gba", RomMode.OFF, RomMode.AUTO).contains("skip"))
    }
}
