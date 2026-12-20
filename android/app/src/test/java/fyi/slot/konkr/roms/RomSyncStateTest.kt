package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RomSyncStateTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun entry(path: String, base: String?) = RomIndexEntry(path, "content://x/\"y\"", 612345678L, 1734541262000L,
        "samp1:abc", base, "downloaded", "2026-12-18T17:10:00Z")

    @Test fun serverAddressChangeClearsBases() {
        val store = RomSyncStore(tmp.newFolder("a"))
        val idx = RomSyncIndex("https://pc.tailnet.ts.net")
        idx.put(entry("psx/Fear Effect (USA) (Disc 1).chd", "samp1:abc"))
        idx.put(entry("psx/B.chd", "samp1:def"))
        store.saveIndex(idx)
        // same server: bases stay
        val same = store.loadIndex("https://pc.tailnet.ts.net").value
        assertEquals("samp1:abc", same.get("PSX/fear effect (usa) (disc 1).chd")!!.base)
        // another server: every base is cleared, the cached hash stays, and the change is saved
        val other = store.loadIndex("https://other.ts.net").value
        assertEquals("https://other.ts.net", other.server)
        assertTrue(other.entries.values.all { it.base == null })
        assertEquals("samp1:abc", other.get("psx/B.chd")!!.hash)
        assertTrue(store.loadIndex("https://other.ts.net").value.entries.values.all { it.base == null })
        // with no bases, a file the server lacks is NEW_HERE, not GONE_FROM_SERVER
        val plan = RomSyncPlan.plan(RomPlanInput(RomRun.SYNC, listOf("psx"), RomIndexData(true, "", emptyList(), emptyList()),
            local = listOf(RomLocalFile("psx/B.chd", 612345678L, 1734541262000L)), state = other, pushAnswered = setOf("psx")))
        assertEquals(RomClass.NEW_HERE, plan.classOf("psx/B.chd"))
    }

    @Test fun stateFilesRoundTrip() {
        val dir = tmp.newFolder("b")
        val store = RomSyncStore(dir)
        val idx = RomSyncIndex("https://pc")
        idx.put(entry("snes/Zelda \u00e9\u30de (USA).sfc", null))
        idx.put(RomIndexEntry("gba/x.gba", null, 5, 6, null, "sha256:q", "uploaded", null))
        store.saveIndex(idx)
        val back = store.loadIndex("https://pc").value
        assertEquals(idx.entries, back.entries)
        assertEquals("content://x/\"y\"", back.get("snes/zelda \u00e9\u30de (usa).sfc")!!.local)

        val removed = RomRemovedHere()
        removed.record(RomRemovedEntry("neogeo/mslug.neo", 12582912, "sha256:ab", "2026-12-18T17:20:00Z", "detected"))
        store.saveRemoved(removed)
        val r2 = store.loadRemoved().value
        assertTrue(r2.has("NEOGEO/MSLUG.NEO"))
        assertEquals(removed.paths, r2.paths)
        assertTrue(r2.forget("neogeo/mslug.neo"))
        assertFalse(r2.has("neogeo/mslug.neo"))

        val lo = RomLocalOnly()
        lo.add("psx/Only Here (Disc 1).chd")
        store.saveLocalOnly(lo)
        val l2 = store.loadLocalOnly().value
        assertTrue(l2.has("psx/only here (disc 1).chd"))
        assertEquals(lo.paths, l2.paths)

        val body = "{\"version\":1,\"complete\":true,\"server_rules\":{\"text\":\"*.sav\\n\"},\"files\":[{\"path\":\"psx/A.chd\",\"size\":10," +
            "\"hash\":null,\"mtime_ns\":1793614272000000000,\"unit\":\"abc\",\"ignored\":null}],\"units\":[]}"
        store.saveServerIndex(RomServerIndexCache.fromBody("\"etag-1\"", "2026-12-19T10:00:00Z", body))
        val c = store.loadServerIndex().value!!
        assertEquals("\"etag-1\"", c.etag)
        val data = c.data()
        assertTrue(data.complete)
        assertEquals("*.sav\n", data.serverRules)
        assertEquals("psx/A.chd", data.files.single().path)
        assertNull(data.files.single().hash)
        assertEquals(1, data.units.size)
        assertTrue(store.loadServerIndex().movedAside == null)
        // no temp file is left behind
        assertEquals(setOf("index.json", "removed-here.json", "local-only.json", "server-index.json"), dir.list()!!.toSet())
        // an absent file loads as empty
        assertNull(RomSyncStore(tmp.newFolder("c")).loadServerIndex().value)
    }

    @Test fun corruptStateFileIsMovedAsideAndRebuilt() {
        val dir = tmp.newFolder("d")
        File(dir, "index.json").writeText("{\"version\":1,\"server\":\"x\",\"entries\":{\"a\":", Charsets.UTF_8)
        File(dir, "removed-here.json").writeText("{\"version\":7,\"paths\":{}}", Charsets.UTF_8)
        File(dir, "local-only.json").writeText("[1,2]", Charsets.UTF_8)
        val store = RomSyncStore(dir)
        val i = store.loadIndex("https://pc")
        assertTrue(i.value.entries.isEmpty())
        assertNotNull(i.movedAside)
        assertEquals("index.json.corrupt-1", i.movedAside!!.name)
        assertTrue(i.movedAside!!.isFile)
        assertFalse(File(dir, "index.json").exists())
        assertNotNull(store.loadRemoved().movedAside)
        assertNotNull(store.loadLocalOnly().movedAside)
        // a second corrupt file gets the next free name; the rebuilt state saves and loads cleanly
        File(dir, "index.json").writeText("not json", Charsets.UTF_8)
        assertEquals("index.json.corrupt-2", store.loadIndex("https://pc").movedAside!!.name)
        val fresh = RomSyncIndex("https://pc")
        fresh.put(entry("gb/a.gb", "sha256:1"))
        store.saveIndex(fresh)
        val again = store.loadIndex("https://pc")
        assertNull(again.movedAside)
        assertEquals(1, again.value.entries.size)
    }
}
