package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RomLiveTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun notificationTextFollowsTheSpecExample() {
        val l = RomLive(RomRunState.RUNNING, null, "psx/Fear Effect (USA) (Disc 2).chd", "get", 312L, 584L, 3, 12)
        assertEquals("Downloading 3 of 12 · Fear Effect (USA) (Disc 2) · 53%", RomLiveText.notification(l))
        assertEquals("Uploading 1 of 2 · Mine · 0%", RomLiveText.notification(RomLive(RomRunState.RUNNING, null, "gba/Mine.gba", "push", 0, 10, 1, 2)))
        assertEquals("Paused while you play · Mine", RomLiveText.notification(RomLive(RomRunState.PLAYING, null, "gba/Mine.gba")))
        assertEquals("Waiting for Wi-Fi", RomLiveText.notification(RomLive(RomRunState.WAITING_WIFI)))
    }

    @Test fun recorderSetsTheBaseAndForgetsARemovalOnAnExplicitGet() {
        val store = RomSyncStore(tmp.newFolder("s"))
        val removed = RomRemovedHere()
        removed.record(RomRemovedEntry("neogeo/mslug.neo", 5, null, "2026-12-01T00:00:00Z", "detected"))
        store.saveRemoved(removed)
        val rec = RomIndexRecorder(store, "https://pc.ts.net") { 1_766_000_000_000L }
        val item = RomQueueItem("q1", "get", "neogeo/mslug.neo", null, 5, null, "sha256:abc", "/r/mslug.neo", state = RomQState.DONE)
        rec.record(item, 1234L)
        val e = store.loadIndex("https://pc.ts.net").value.get("neogeo/mslug.neo")!!
        assertEquals("sha256:abc", e.base)
        assertEquals("downloaded", e.origin)
        assertEquals(1234L, e.mtime)
        assertFalse(store.loadRemoved().value.has("neogeo/mslug.neo"))
        rec.record(item.copy(path = "gba/Mine.gba", op = "push"), 5L)
        assertEquals("uploaded", store.loadIndex("https://pc.ts.net").value.get("gba/Mine.gba")!!.origin)
    }

    @Test fun recorderNeverRecordsAnUnfinishedItemOrAPushWithoutAHash() {
        val store = RomSyncStore(tmp.newFolder("s2"))
        val rec = RomIndexRecorder(store, "https://pc.ts.net") { 1_766_000_000_000L }
        val push = RomQueueItem("q1", "push", "gba/A.gba", null, 5, null, null, "/r/A.gba", state = RomQState.DONE)
        rec.record(push, 1L)                                                   // no hash: no base, nothing recorded
        rec.record(push.copy(path = "gba/B.gba", hash = "sha256:b", state = RomQState.FAILED), 1L)
        val idx = store.loadIndex("https://pc.ts.net").value
        assertNull(idx.get("gba/A.gba"))
        assertNull(idx.get("gba/B.gba"))
    }

    @Test fun liveStateHolderUpdates() {
        val s = RomLiveState()
        s.update { it.copy(state = RomRunState.RUNNING, path = "a/b") }
        assertEquals("a/b", s.get().path)
        assertNotNull(s.get())
        assertTrue(s.get().state == RomRunState.RUNNING)
    }
}
