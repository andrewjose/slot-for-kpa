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
        assertFalse(p.enabled); assertFalse(p.waitBeforeLaunch)
        assertEquals("", p.lastStatus)
        assertFalse(p.configured)
        assertTrue(p.secrets().isEmpty())
    }

    @Test fun roundTripThroughSharedStore() {
        val store = MemoryKeyValueStore()
        val a = prefs(store)
        a.url = "  https://nas.ts.net/slot/// "; a.user = " andrew "; a.password = " pa ss "
        a.deviceName = "Thor"; a.enabled = true; a.waitBeforeLaunch = true; a.lastStatus = "Synced"
        val b = prefs(store)
        assertEquals("https://nas.ts.net/slot", b.url)
        assertEquals("andrew", b.user)
        assertEquals(" pa ss ", b.password)
        assertEquals("Thor", b.deviceName)
        assertTrue(b.enabled); assertTrue(b.waitBeforeLaunch)
        assertEquals("Synced", b.lastStatus)
        assertTrue(b.configured)
        assertEquals(listOf(" pa ss "), b.secrets())
    }

    @Test fun blankDeviceNameFallsBack() {
        val p = prefs()
        p.deviceName = "   "
        assertEquals("Pixel 8", p.deviceName)
    }

    @Test fun configuredNeedsEnabledUrlAndUser() {
        val p = prefs()
        p.url = "https://x"; p.user = "u"
        assertFalse(p.configured)
        p.enabled = true
        assertTrue(p.configured)
        p.user = ""
        assertFalse(p.configured)
    }

    @Test fun exportableSettingsNeverHoldPassword() {
        val p = prefs()
        p.url = "https://x"; p.user = "u"; p.password = "topsecret"; p.enabled = true
        val m = p.exportableSettings()
        assertFalse(m.containsKey(CloudPrefs.K_PASSWORD))
        assertFalse(m.values.any { it.contains("topsecret") })
        assertEquals("https://x", m[CloudPrefs.K_URL])
    }

    @Test fun clearCredentialsKeepsToggles() {
        val p = prefs()
        p.url = "https://x"; p.user = "u"; p.password = "p"; p.enabled = true; p.deviceName = "Thor"
        p.clearCredentials()
        assertEquals("", p.url); assertEquals("", p.user); assertEquals("", p.password)
        assertTrue(p.enabled); assertEquals("Thor", p.deviceName)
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
}
