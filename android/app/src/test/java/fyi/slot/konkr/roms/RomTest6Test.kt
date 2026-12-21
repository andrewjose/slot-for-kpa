package fyi.slot.konkr.roms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** test5 round 2 review fixes (Kotlin side). */
class RomTest6Test {
    @get:Rule val tmp = TemporaryFolder()

    // ------------------------------------------------------------ B1. a sampled (samp1) base is trusted only on size AND mtime

    private val cleanNow = java.time.Instant.parse("2026-12-19T12:00:00Z").toEpochMilli()

    private fun cleanListing(paths: List<String>): RomServerIndexCache {
        val files = paths.joinToString(",") { """{"path":"$it","size":100,"hash":"samp1:aa","etag":"\"e\"","mtime_ns":1,"unit":null,"ignored":null}""" }
        return RomServerIndexCache.fromBody("\"x\"", "2026-12-19T11:00:00Z", """{"complete":true,"files":[$files]}""")
    }

    private fun synced(path: String, size: Long = 100, mtime: Long = 5L, base: String = "sha256:base") =
        RomIndexEntry(path, "/sd/$path", size, mtime, base, base, "downloaded", "2026-12-01T10:00:00Z")

    private val big = 1_288_490_188L   // a 1.2 GB ISO: its content hash is the sampled samp1 one

    @Test fun aSameSizePatchOfABigFileIsNeverOfferedOrRemovedEvenWhenItsSampledHashMatches() {
        val idx = RomSyncIndex("https://pc")
        idx.put(synced("ps2/Game.iso", size = big, mtime = 5L, base = "samp1:base"))
        // xdelta patched in place: same size, new mtime, and the 16 sampled blocks happen to be untouched
        val patched = RomLocalNow(big, 9L) { "samp1:base" }
        val r = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, localNow = { patched }) as RomCleanUpResult.Ready
        assertTrue(r.items.isEmpty())
        assertEquals(listOf("ps2/Game.iso"), r.kept.flatMap { it.files }.map { it.path })
        // an unknown mtime counts as changed too
        val unknown = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, localNow = { RomLocalNow(big, 0L) { "samp1:base" } }) as RomCleanUpResult.Ready
        assertTrue(unknown.items.isEmpty())
        // untouched (size and mtime as recorded): offered
        val same = RomCleanUp.load(idx, null, cleanNow, { cleanListing(listOf("snes/x.sfc")) }, localNow = { RomLocalNow(big, 5L) { "samp1:base" } }) as RomCleanUpResult.Ready
        assertEquals(1, same.items.size)
        // patched between the list and REMOVE: nothing deleted, entry kept
        val deleted = ArrayList<String>()
        val rep = RomCleanUp.remove(same.items, idx, null, localNow = { patched }) { deleted.add(it.path); true }
        assertTrue(deleted.isEmpty())
        assertEquals(0, rep.removedFiles)
        assertNotNull(idx.get("ps2/Game.iso"))
        // a full sha256 base is still re-hashed on a new mtime (a touched but identical file may go)
        idx.put(synced("psx/Small.chd", mtime = 5L))
        val touched = RomCleanUp.remove(listOf(RomCleanUpItem("u", "psx", "Small", listOf(idx.get("psx/Small.chd")!!), 100, null)), idx, null,
            localNow = { RomLocalNow(100, 9L) { "sha256:base" } }) { deleted.add(it.path); true }
        assertEquals(1, touched.removedFiles)
        assertNull(idx.get("psx/Small.chd"))
    }
}
