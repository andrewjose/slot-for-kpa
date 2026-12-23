package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudPrefsTest {
    private fun prefs(store: KeyValueStore = MemoryKeyValueStore()) = CloudPrefs(store, "Pixel 8")

    @Test fun defaults() {
        val p = prefs()
        assertEquals("", p.url); assertEquals("", p.user); assertEquals("", p.password)
        assertEquals("Pixel 8", p.deviceName)
        assertEquals(SyncMode.MANUAL, p.mode); assertTrue(p.enabled); assertFalse(p.automatic)
        assertTrue(p.waitBeforeLaunch); assertFalse(p.presetApplied)
        assertTrue(p.startTailscale); assertFalse(p.autoAsked); assertFalse(p.resetPending)
        assertEquals("", p.lastStatus)
        assertFalse(p.configured)
        assertTrue(p.secrets().isEmpty())
    }

    @Test fun roundTripThroughSharedStore() {
        val store = MemoryKeyValueStore()
        val a = prefs(store)
        a.url = "  https://nas.ts.net/slot/// "; a.user = " user "; a.password = " pa ss "
        a.deviceName = "Thor"; a.mode = SyncMode.AUTOMATIC; a.waitBeforeLaunch = true; a.lastStatus = "Synced"
        val b = prefs(store)
        assertEquals("https://nas.ts.net/slot", b.url)
        assertEquals("user", b.user)
        assertEquals(" pa ss ", b.password)
        assertEquals("Thor", b.deviceName)
        assertEquals(SyncMode.AUTOMATIC, b.mode); assertTrue(b.waitBeforeLaunch)
        assertEquals("Synced", b.lastStatus)
        assertTrue(b.configured)
        assertEquals(listOf(" pa ss "), b.secrets())
    }

    @Test fun theLogHidesTheServerToo() {
        val p = prefs()
        assertTrue(p.logSecrets().isEmpty())
        p.url = "https://pc.example.test:8443/dav/"
        p.password = "pw"
        assertEquals(listOf("pw", "pc.example.test"), p.logSecrets())
        assertEquals("Unable to resolve host \"***\"",
            Redact.apply("Unable to resolve host \"pc.example.test\"", p.logSecrets()))
        p.url = "https://pc/"
        assertEquals(listOf("pw"), p.logSecrets())
    }

    @Test fun theLastSyncNotesAreKeptNewestFirst() {
        val p = prefs()
        assertEquals("", p.syncNotes)
        p.addSyncNotes("T1", (1..5).map { "old $it" })
        p.addSyncNotes("T2", emptyList())
        p.addSyncNotes("T3", listOf("Zelda: a\nb", "Tetris"))
        assertEquals(listOf("T3 Zelda: a b", "T3 Tetris", "T1 old 1", "T1 old 2", "T1 old 3", "T1 old 4"), p.syncNotes.split('\n'))
        p.clearSyncNotes()
        assertEquals("", p.syncNotes)
    }

    @Test fun blankDeviceNameFallsBack() {
        val p = prefs()
        p.deviceName = "   "
        assertEquals("Pixel 8", p.deviceName)
    }

    @Test fun configuredNeedsAModeOtherThanOffUrlAndUser() {
        val p = prefs()
        assertFalse(p.configured) // MANUAL by default, but no server yet
        p.url = "https://x"; p.user = "u"
        assertTrue(p.configured) // MANUAL: SYNC NOW may run
        assertFalse(p.autoConfigured) // but nothing automatic
        p.mode = SyncMode.AUTOMATIC
        assertTrue(p.configured); assertTrue(p.autoConfigured)
        p.mode = SyncMode.OFF
        assertFalse(p.configured); assertFalse(p.autoConfigured)
        p.mode = SyncMode.MANUAL
        p.user = ""
        assertFalse(p.configured)
    }

    @Test fun modeCyclesOffManualAutomatic() {
        assertEquals(SyncMode.MANUAL, SyncMode.OFF.next())
        assertEquals(SyncMode.AUTOMATIC, SyncMode.MANUAL.next())
        assertEquals(SyncMode.OFF, SyncMode.AUTOMATIC.next())
        assertNull(SyncMode.parse("bogus"))
    }

    @Test fun oldInstallsKeepTheirSyncToggle() {
        // 3.0.17 stored a boolean "enabled" and no mode
        val on = MemoryKeyValueStore().apply { putBoolean(CloudPrefs.K_ENABLED, true) }
        assertEquals(SyncMode.AUTOMATIC, prefs(on).mode)
        val off = MemoryKeyValueStore().apply { putBoolean(CloudPrefs.K_ENABLED, false) }
        assertEquals(SyncMode.OFF, prefs(off).mode)
        // choosing a mode replaces the old key for good
        val p = prefs(on); p.mode = SyncMode.MANUAL
        assertEquals(SyncMode.MANUAL, prefs(on).mode)
        // nothing stored reads as MANUAL; the first account makes it AUTOMATIC (startAutomatic)
        assertEquals(SyncMode.MANUAL, prefs().mode)
    }

    @Test fun presetFillsOnlyOnceAndOnlyAnEmptyAddress() {
        val store = MemoryKeyValueStore()
        val preset = CloudPreset("https://pc.example.ts.net", "user", "Thor")
        assertFalse(prefs(store).applyPreset(null)); assertFalse(prefs(store).presetApplied)
        val p = prefs(store)
        assertTrue(p.applyPreset(preset))
        assertEquals("https://pc.example.ts.net", p.url); assertEquals("user", p.user)
        assertEquals("Thor", p.deviceName); assertEquals("", p.password)
        assertEquals(SyncMode.AUTOMATIC, p.mode); assertTrue(p.autoAsked) // T2: a new setup syncs by itself
        // a preset password (personal build only) is stored when present
        val w = prefs(); assertTrue(w.applyPreset(CloudPreset("https://pc.example.ts.net", "user", "", "pw1"))); assertEquals("pw1", w.password)
        // a deliberate clear is not re-filled
        p.clearCredentials()
        assertFalse(prefs(store).applyPreset(preset)); assertEquals("", prefs(store).url)
        // an address already typed is never overwritten (and the preset is spent)
        val q = prefs()
        q.url = "https://mine.example"; q.user = "me"
        assertFalse(q.applyPreset(preset)); assertEquals("https://mine.example", q.url); assertTrue(q.presetApplied)
    }

    @Test fun aNewSetupStoresAutomaticAndAnExplicitModeStays() {
        val fresh = MemoryKeyValueStore()
        prefs(fresh).startAutomatic()
        assertEquals(SyncMode.AUTOMATIC, prefs(fresh).mode)
        assertTrue(prefs(fresh).autoAsked)
        for (chosen in listOf(SyncMode.OFF, SyncMode.MANUAL)) {
            val p = prefs(); p.mode = chosen
            p.startAutomatic()
            assertEquals(chosen, p.mode)
            assertFalse(p.autoAsked)
        }
        val oldOff = MemoryKeyValueStore().apply { putBoolean(CloudPrefs.K_ENABLED, false) }
        prefs(oldOff).startAutomatic()
        assertEquals(SyncMode.OFF, prefs(oldOff).mode)
        val withMode = prefs(); withMode.mode = SyncMode.OFF
        withMode.applyPreset(CloudPreset("https://pc.example.ts.net", "user"))
        assertEquals(SyncMode.OFF, withMode.mode)
    }

    @Test fun onlyAManualSetupWithAServerIsAskedAndOnlyOnce() {
        val p = prefs()
        assertFalse(p.shouldAskAutomatic) // no server
        p.url = "https://x"; p.user = "u"
        assertTrue(p.shouldAskAutomatic) // an install from before: MANUAL by default
        p.mode = SyncMode.OFF
        assertFalse(p.shouldAskAutomatic)
        p.mode = SyncMode.MANUAL
        assertTrue(p.shouldAskAutomatic)
        p.autoAsked = true
        assertFalse(p.shouldAskAutomatic)
        p.autoAsked = false; p.mode = SyncMode.AUTOMATIC
        assertFalse(p.shouldAskAutomatic)
    }

    @Test fun aStoredWaitOffStays() {
        val store = MemoryKeyValueStore()
        prefs(store).waitBeforeLaunch = false
        assertFalse(prefs(store).waitBeforeLaunch)
    }

    @Test fun uncopiedGamesAreOnTheStorageAtOnce() {
        val disk = HashMap<String, String?>()
        val store = object : KeyValueStore by MemoryKeyValueStore() {
            override fun putStringNow(key: String, value: String?) {
                putString(key, value)
                disk[key] = value
            }
        }
        val p = prefs(store)
        assertTrue(p.setUncopied("mGBA", "Zelda", true))
        assertEquals("mGBA\tZelda", disk[CloudPrefs.K_UNCOPIED])
        p.setUncopied("mGBA", "Tetris", true)
        p.setUncopied("mGBA", "Zelda", false)
        assertEquals("mGBA\tTetris", disk[CloudPrefs.K_UNCOPIED])
        p.setUncopied("mGBA", "Tetris", false)
        assertTrue(CloudPrefs.K_UNCOPIED in disk && disk[CloudPrefs.K_UNCOPIED] == null)
        assertFalse(p.isUncopied("mGBA", "Tetris"))
        p.setPaused("mGBA", "Zelda", true) // chosen on a page: nothing is lost there
        assertFalse(CloudPrefs.K_PAUSED in disk)
    }

    @Test fun uncopiedGamesAreKeptApartFromPausedOnes() {
        val store = MemoryKeyValueStore()
        val p = prefs(store)
        assertTrue(p.setUncopied("mGBA", "Zelda", true))
        assertTrue(prefs(store).isUncopied("mGBA", "Zelda"))
        assertFalse(p.isPaused("mGBA", "Zelda")); assertEquals(0, p.pausedCount)
        p.setPaused("mGBA", "Tetris", true)
        p.setUncopied("mGBA", "Zelda", false)
        assertFalse(p.isUncopied("mGBA", "Zelda")); assertTrue(p.isPaused("mGBA", "Tetris"))
        p.resetPending = true
        assertTrue(prefs(store).resetPending)
        p.resetPending = false
        assertFalse(prefs(store).resetPending)
    }

    @Test fun exportableSettingsNeverHoldPassword() {
        val p = prefs()
        p.url = "https://x"; p.user = "u"; p.password = "topsecret"; p.mode = SyncMode.AUTOMATIC
        val m = p.exportableSettings()
        assertFalse(m.containsKey(CloudPrefs.K_PASSWORD))
        assertFalse(m.values.any { it.contains("topsecret") })
        assertEquals("https://x", m[CloudPrefs.K_URL])
    }

    @Test fun clearCredentialsKeepsToggles() {
        val p = prefs()
        p.url = "https://x"; p.user = "u"; p.password = "p"; p.mode = SyncMode.AUTOMATIC; p.deviceName = "Thor"
        p.clearCredentials()
        assertEquals("", p.url); assertEquals("", p.user); assertEquals("", p.password)
        assertEquals(SyncMode.AUTOMATIC, p.mode); assertEquals("Thor", p.deviceName)
    }

    @Test fun preconditionProbeResultIsKeptAndForgottenWithTheAccount() {
        val store = MemoryKeyValueStore()
        val p = prefs(store)
        assertNull(p.preconditions)
        p.preconditions = PreconditionProbe.IGNORED
        assertEquals(PreconditionProbe.IGNORED, prefs(store).preconditions)
        p.preconditions = PreconditionProbe.UNKNOWN // inconclusive: not kept
        assertNull(p.preconditions)
        p.preconditions = PreconditionProbe.HONOURED
        p.url = "https://x"
        p.clearCredentials()
        assertNull(p.preconditions)
    }

    @Test fun firstSyncFlagIsAbsentUntilStored() {
        val store = MemoryKeyValueStore()
        val prefs = CloudPrefs(store)
        assertNull(prefs.firstSyncDone)
        prefs.firstSyncDone = false
        assertEquals(false, CloudPrefs(store).firstSyncDone)
        prefs.firstSyncDone = true
        assertEquals(true, CloudPrefs(store).firstSyncDone)
        prefs.firstSyncDone = null
        assertNull(CloudPrefs(store).firstSyncDone)
    }
}
