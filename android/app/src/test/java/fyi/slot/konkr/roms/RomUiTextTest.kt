package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.MemoryKeyValueStore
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

    @Test fun systemCardText() {
        assertEquals("PSX: On demand \u00b7 212 on server \u00b7 180 here \u00b7 3 new here",
            RomUiText.systemCard(RomSystemRow("psx", RomMode.ON_DEMAND, 212, 180, 3)))
        assertEquals("GBA: Auto-sync \u00b7 10 on server \u00b7 10 here",
            RomUiText.systemCard(RomSystemRow("gba", RomMode.AUTO, 10, 10, 0)))
        assertEquals("GAMECUBE: slot has no shelf for this folder \u00b7 7 on server",
            RomUiText.systemCard(RomSystemRow("gamecube", RomMode.OFF, 7, 0, 0, known = false)))
    }

    @Test fun modeCycleOrderAndDefaults() {
        assertEquals(RomMode.ON_DEMAND, RomUiText.nextMode(RomMode.AUTO))
        assertEquals(RomMode.OFF, RomUiText.nextMode(RomMode.ON_DEMAND))
        assertEquals(RomMode.AUTO, RomUiText.nextMode(RomMode.OFF))
        assertEquals(RomMode.ON_DEMAND, RomUiText.defaultMode("PSX"))
        assertEquals(RomMode.OFF, RomUiText.defaultMode("gamecube"))
        for (m in RomMode.values()) assertEquals(m, RomUiText.parseMode(RomUiText.modeWire(m)))
        val prefs = RomSyncPrefs(MemoryKeyValueStore())
        assertEquals(RomMode.ON_DEMAND, prefs.mode("PSX"))
        assertEquals(RomMode.OFF, prefs.cycle("psx")) // on demand -> off
        assertEquals(RomMode.AUTO, prefs.cycle("PSX"))
        assertEquals(RomMode.AUTO, prefs.mode("psx"))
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
        assertEquals("WI-FI ONLY: ON", RomUiText.onOff("WI-FI ONLY", true))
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
}
