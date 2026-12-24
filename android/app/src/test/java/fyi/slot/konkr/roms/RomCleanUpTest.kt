package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

class RomCleanUpTest {
    @get:Rule val tmp = TemporaryFolder()

    private val now = Instant.parse("2026-12-19T12:00:00Z").toEpochMilli()

    private fun entry(path: String, base: String? = "samp1:aa", local: String? = "/sd/$path", size: Long = 100L, synced: String? = "2026-12-01T10:00:00Z") =
        RomIndexEntry(path, local, size, 1L, "samp1:aa", base, "downloaded", synced)

    private fun listing(paths: List<String>, complete: Boolean = true, fetched: String = "2026-12-19T11:00:00Z"): RomServerIndexCache {
        val files = paths.joinToString(",") { """{"path":"$it","size":100,"hash":"samp1:aa","etag":"\"e\"","mtime_ns":1,"unit":null,"ignored":null}""" }
        return RomServerIndexCache.fromBody("\"x\"", fetched, """{"complete":$complete,"files":[$files]}""")
    }

    private fun index(vararg e: RomIndexEntry): RomSyncIndex {
        val i = RomSyncIndex("https://pc")
        for (x in e) i.put(x)
        return i
    }

    /** The page always asks the server: [l] is what the refresh returns. */
    private fun fixed(l: RomServerIndexCache): () -> RomServerIndexCache? = { l }

    @Test fun listBuiltOnlyFromCompleteListing() {
        val idx = index(entry("psx/Gone (USA).chd"), entry("psx/Kept (USA).chd"), entry("psx/Never Synced.chd", base = null))
        val ok = RomCleanUp.load(idx, null, now, fixed(listing(listOf("psx/Kept (USA).chd", "snes/x.sfc")))) as RomCleanUpResult.Ready
        assertEquals(listOf("Gone (USA)"), ok.items.map { it.title }.map { it.substringBefore(".") }.map { it.trim() })
        assertEquals(1, ok.items.size)
        assertTrue(ok.refreshed)
        // an incomplete listing offers nothing
        val partial = RomCleanUp.load(idx, null, now, fixed(listing(listOf("psx/Kept (USA).chd"), complete = false)))
        assertTrue(partial is RomCleanUpResult.Unavailable)
        // a complete but empty listing offers nothing either
        assertTrue(RomCleanUp.load(idx, null, now, fixed(listing(emptyList()))) is RomCleanUpResult.Unavailable)
        // a server-ignored file is still on the server
        val ign = RomCleanUp.load(idx, null, now, fixed(listing(listOf("snes/x.sfc"))), isIgnored = { it.contains("Kept") || it.contains("Gone") }) as RomCleanUpResult.Ready
        assertTrue(ign.items.isEmpty())
    }

    /** A rule of this device's list on the PC can skip one disc or one track of a game. */
    @Test fun aGameWithAFileThatARuleSkipsIsNotOfferedInPart() {
        val idx = index(entry("psx/Two (USA) (Disc 1).chd"), entry("psx/Two (USA) (Disc 2).chd"), entry("psx/Gone (USA).chd"))
        fun load(ignored: (String) -> Boolean) = RomCleanUp.load(idx, null, now, fixed(listing(listOf("snes/x.sfc"))), ignored) as RomCleanUpResult.Ready
        assertEquals(setOf("psx/Two (USA) (Disc 1).chd", "psx/Two (USA) (Disc 2).chd"),
            load { false }.items.single { it.files.size > 1 }.files.map { it.path }.toSet())
        val rest = load { it.contains("Disc 2") }
        assertEquals(listOf("psx/Gone (USA).chd"), rest.items.flatMap { it.files }.map { it.path })
        assertTrue(rest.kept.isEmpty())
    }

    @Test fun onlyAListingOfTheLastFiveMinutesIsUsedAsItIs() {
        val at = java.time.Instant.parse("2026-12-19T12:00:00Z").toEpochMilli()
        assertTrue(RomCleanUp.isRecent("2026-12-19T11:56:00Z", at))
        for (old in listOf("2026-12-19T11:54:00Z", "2026-12-18T13:00:00Z", "2026-12-20T00:00:00Z", "not a date")) {
            assertFalse(old, RomCleanUp.isRecent(old, at))
        }
    }

    @Test fun staleListingRefreshesFirstAndOfflineShowsNothing() {
        val idx = index(entry("psx/Gone.chd"), entry("psx/Kept.chd"))
        val stale = listing(listOf("psx/Gone.chd", "psx/Kept.chd"), fetched = "2026-12-18T08:00:00Z") // 28 h old
        assertTrue(RomCleanUp.isStale(stale.fetched, now))
        assertFalse(RomCleanUp.isStale("2026-12-18T13:00:00Z", now))
        assertTrue(RomCleanUp.isStale("not a date", now))
        var calls = 0
        val fresh = listing(listOf("psx/Kept.chd"))
        val r = RomCleanUp.load(idx, stale, now, { calls++; fresh }) as RomCleanUpResult.Ready
        assertEquals(1, calls)
        assertTrue(r.refreshed)
        assertEquals(1, r.items.size) // decided on the fresh listing, not the stale one
        // offline: the stale cache is NOT used, nothing to remove
        val off = RomCleanUp.load(idx, stale, now, { null })
        assertTrue(off is RomCleanUpResult.Unavailable)
        assertEquals(RomCleanUp.OFFLINE_TEXT, (off as RomCleanUpResult.Unavailable).reason)
        // no cache at all and offline: same
        assertTrue(RomCleanUp.load(idx, null, now, { null }) is RomCleanUpResult.Unavailable)
        // a refresh that throws counts as offline
        assertTrue(RomCleanUp.load(idx, null, now, { throw java.io.IOException("down") }) is RomCleanUpResult.Unavailable)
    }

    @Test fun removalDeletesFilesAndIndexEntries() {
        val dir = tmp.newFolder("rom")
        val d1 = File(dir, "Fear Effect (USA) (Disc 1).chd").apply { writeText("a") }
        val d2 = File(dir, "Fear Effect (USA) (Disc 2).chd").apply { writeText("b") }
        val other = File(dir, "Other.chd").apply { writeText("c") }
        val idx = index(
            entry("psx/Fear Effect (USA) (Disc 1).chd", local = d1.path, size = 10L),
            entry("psx/Fear Effect (USA) (Disc 2).chd", local = d2.path, size = 20L),
            entry("psx/Other.chd", local = other.path, size = 5L))
        val r = RomCleanUp.load(idx, null, now, fixed(listing(listOf("snes/x.sfc")))) as RomCleanUpResult.Ready
        assertEquals(2, r.items.size)
        val fear = r.items.first { it.title.contains("Fear") }
        assertEquals(2, fear.files.size)
        assertEquals(30L, fear.bytes)
        assertEquals("2026-12-01T10:00:00Z", fear.lastSynced)
        val store = RomSyncStore(tmp.newFolder("state"))
        store.saveIndex(idx)                         // the page loads the index from the store (test4: only removed entries are written back)
        val rep = RomCleanUp.remove(listOf(fear), idx, store) { File(it.local!!).delete() }
        assertEquals(1, rep.removedUnits)
        assertEquals(2, rep.removedFiles)
        assertEquals(30L, rep.freedBytes)
        assertFalse(d1.exists())
        assertFalse(d2.exists())
        assertTrue(other.exists()) // untouched: not selected
        val back = store.loadIndex("https://pc").value
        assertEquals(listOf("psx/Other.chd"), back.entries.values.map { it.path })
        // a delete that fails keeps its index entry and is reported
        val rep2 = RomCleanUp.remove(r.items.filter { it.title.contains("Other") }, idx, store) { false }
        assertEquals(0, rep2.removedUnits)
        assertEquals(listOf("psx/Other.chd"), rep2.failedPaths)
        assertTrue(idx.get("psx/Other.chd") != null)
        assertEquals("Remove 1 game (30.0 B) from this device? The server no longer has them.".replace("30.0 B", "30 B"),
            RomCleanUp.confirmText(listOf(fear)))
    }

    @Test fun removalAddsNothingToRemovedHere() {
        val dir = tmp.newFolder("rom2")
        val f = File(dir, "Gone.chd").apply { writeText("a") }
        val state = tmp.newFolder("state2")
        val store = RomSyncStore(state)
        val removed = RomRemovedHere()
        removed.record(RomRemovedEntry("psx/Earlier.chd", 5, null, "2026-12-10T10:00:00Z", "app"))
        store.saveRemoved(removed)
        val before = File(state, RomSyncStore.REMOVED).readText()
        val idx = index(entry("psx/Gone.chd", local = f.path))
        store.saveIndex(idx)
        val r = RomCleanUp.load(idx, null, now, fixed(listing(listOf("snes/x.sfc")))) as RomCleanUpResult.Ready
        RomCleanUp.remove(r.items, idx, store) { File(it.local!!).delete() }
        assertEquals(before, File(state, RomSyncStore.REMOVED).readText())
        val after = store.loadRemoved().value
        assertFalse(after.has("psx/Gone.chd"))
        assertTrue(after.has("psx/Earlier.chd"))
        assertEquals(1, after.paths.size)
    }

    @Test fun alwaysRefreshesAndNeverOffersAFileSyncedAfterTheListing() {
        // a recent stored listing is still not trusted: the page asks the server every time
        val idx = index(
            entry("psx/Gone.chd"),
            entry("psx/Pushed.chd", synced = "2026-12-19T11:30:00Z"))                 // pushed after the listing below
        val stored = listing(listOf("psx/Gone.chd", "psx/Pushed.chd"), fetched = "2026-12-19T11:59:00Z")
        var calls = 0
        val fresh = listing(listOf("snes/x.sfc"), fetched = "2026-12-19T11:00:00Z")
        val r = RomCleanUp.load(idx, stored, now, { calls++; fresh }) as RomCleanUpResult.Ready
        assertEquals(1, calls)
        assertEquals(listOf("psx/Gone.chd"), r.items.flatMap { it.files }.map { it.path })
        // offline with a recent stored listing: still nothing
        assertTrue(RomCleanUp.load(idx, stored, now, { null }) is RomCleanUpResult.Unavailable)
    }

    /** Turnkey F1: md was renamed to genesis on the server, or a game moved between the folders of a shelf. */
    @Test fun aGameWithItsNameInAnotherFolderOfTheShelfIsNotOffered() {
        val idx = index(entry("md/Sonic.md"), entry("md/Gone.md"), entry("saturn/A (Disc 1).chd"),
            entry("saturn/A (Disc 2).chd"), entry("psx/Other.chd"))
        val r = RomCleanUp.load(idx, null, now,
            fixed(listing(listOf("genesis/Sonic.md", "saturnjp/A (Disc 2).chd", "saturn/Other.chd")))) as RomCleanUpResult.Ready
        // one disc elsewhere keeps the whole game; a name in another shelf does not count
        assertEquals(listOf("md/Gone.md", "psx/Other.chd"), r.items.flatMap { g -> g.files.map { it.path } }.sorted())
        assertTrue(r.kept.isEmpty())
    }
}
