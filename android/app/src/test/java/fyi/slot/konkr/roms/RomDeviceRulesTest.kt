package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.MemoryKeyValueStore
import fyi.slot.konkr.saves.cloud.ReachNetwork
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RomDeviceRulesTest {
    @After fun gate() {
        RomTransferGate.gameLoaded = false
    }

    private fun bind(server: List<String>, own: Map<String, String> = emptyMap(), all: List<String> = emptyList(),
                     trees: Map<String, List<String>?>, mains: Map<String, String> = emptyMap()) =
        RomBindings.bind(server, true, own, all, { trees[it] }, mains)

    @Test fun unreadableAllSystemsTreeIsNotAnEmptyOne() {
        val b = bind(listOf("md", "snes"), all = listOf("card"), trees = mapOf("card" to null))
        assertTrue(b.binding.folders.isEmpty())
        assertTrue("md" in b.unreadable && "snes" in b.unreadable)
    }

    @Test fun aShelfFoundBeforeTheUnreadableTreeStillSyncs() {
        val b = bind(listOf("md", "snes"), all = listOf("a", "card"), trees = mapOf("a" to listOf("md"), "card" to null))
        assertEquals("a", b.binding.folders.getValue("md").tree)
        assertFalse("md" in b.unreadable)
        assertNull(b.binding.folders["snes"])
        assertTrue("snes" in b.unreadable)
        // a folder only found after the unreadable tree could be shadowing one in it
        val later = bind(listOf("md"), all = listOf("card", "a"), trees = mapOf("a" to listOf("md"), "card" to null))
        assertTrue("md" in later.unreadable)
    }

    @Test fun anUnreadableOwnFolderLeavesItsShelfOutAndKeepsTheStoredMain() {
        val b = bind(listOf("md", "genesis"), own = mapOf("md" to "card"), all = listOf("a"),
            trees = mapOf("a" to listOf("md"), "card" to null), mains = mapOf("md" to "genesis"))
        assertNull(b.binding.folders["md"])
        assertNull(b.binding.folders["genesis"])
        assertEquals(setOf("md"), b.unreadable)
        assertEquals("genesis", b.binding.mainDirs["md"])
        assertNull(bind(listOf("md"), own = mapOf("md" to "card"), trees = mapOf("card" to null)).binding.mainDirs["md"])
    }

    @Test fun cleanUpFallsBackToTheShelfFolderAfterARename() {
        val b = bind(listOf("genesis"), all = listOf("a"), trees = mapOf("a" to listOf("md"))).binding
        assertEquals("md", RomBindings.cleanUpFolder("md", b.folders)?.prefix)
        assertEquals("genesis", RomBindings.cleanUpFolder("md", b.folders)?.dir)
        assertNull(RomBindings.cleanUpFolder("snesx", b.folders))
    }

    @Test fun deviceDirsNamesOnlyWhatDiffers() {
        val b = bind(listOf("genesis", "snes"), all = listOf("a"), trees = mapOf("a" to listOf("md", "SNES"))).binding
        assertEquals("md", RomBindings.deviceDirs(b.folders.values)["genesis"])
        assertNull(RomBindings.deviceDirs(b.folders.values)["snes"])
    }

    private fun server(vararg paths: String) = RomIndexData(true, "", paths.map { RomServerFile(it, 3L, "sha256:x", null, 0L, null, null) }, emptyList())

    private fun plan(index: RomIndexData, b: RomBinding, files: Map<String, List<RomLocalFile>?>, modes: Map<String, RomMode>): RomPlan {
        val got = RomGather.gather(b, b.folders.keys, { modes[it] != RomMode.OFF }) { files.getOrDefault(it.dir, emptyList()) }
        return RomSyncPlan.plan(RomPlanInput(run = RomRun.AUTO, systems = b.folders.keys.toList(), index = index,
            local = got.local, siblings = got.siblings, rootStatus = got.rootStatus, modes = modes, localHash = { "sha256:x" }))
    }

    @Test fun aLeftOutFolderIsASiblingSoNothingIsFetchedTwiceOrUploadedFromIt() {
        val b = bind(listOf("md"), all = listOf("a"), trees = mapOf("a" to listOf("md", "genesis"))).binding
        assertEquals(listOf("genesis"), b.unsynced.map { it.dir })
        val files = mapOf("genesis" to listOf(RomLocalFile("genesis/A.md", 3L, 1L), RomLocalFile("genesis/Own.md", 3L, 1L)))
        val p = plan(server("md/A.md"), b, files, mapOf("md" to RomMode.AUTO))
        assertEquals(RomClass.ELSEWHERE, p.classOf("md/A.md"))
        assertTrue(p.actions.none { it.op == RomOp.GET || it.op == RomOp.PUSH })
    }

    @Test fun anOffSiblingIsStillLookedAtAndAnUnreadableOneStopsTheShelf() {
        val b = bind(listOf("wonderswan", "wonderswancolor"), all = listOf("a"), trees = mapOf("a" to listOf("ws"))).binding
        val modes = mapOf("wonderswan" to RomMode.OFF, "wonderswancolor" to RomMode.AUTO)
        val here = mapOf("wonderswan" to listOf(RomLocalFile("wonderswan/C.wsc", 3L, 1L)))
        val p = plan(server("wonderswancolor/C.wsc"), b, here, modes)
        assertEquals(RomClass.ELSEWHERE, p.classOf("wonderswancolor/C.wsc"))
        val lost = plan(server("wonderswancolor/C.wsc"), b, mapOf("wonderswan" to null), modes)
        assertTrue(lost.actions.none { it.op == RomOp.GET })
    }

    @Test fun elsewhereShowsAsOnDevice() {
        val unit = RomUnit("u", "md", "A", "single", "md/A.md", listOf("md/A.md"), emptyList())
        assertEquals(RomMarker.ON_DEVICE, ServerLibraryModel.markerOf(unit) { RomClass.ELSEWHERE })
    }

    @Test fun modeFallsBackToSlotsOwnName() {
        val p = RomSyncPrefs(MemoryKeyValueStore())
        assertEquals(RomMode.ON_DEMAND, p.mode("genesis"))
        p.setMode("md", RomMode.AUTO)
        assertEquals(RomMode.AUTO, p.mode("Genesis"))
        p.setMode("genesis", RomMode.OFF)
        assertEquals(RomMode.OFF, p.mode("genesis"))
        assertEquals(RomMode.AUTO, p.mode("megadrive"))
        assertEquals(RomMode.OFF, p.mode("gamecube"))
    }

    @Test fun mainDirsAndTheLastFailureAreStored() {
        val p = RomSyncPrefs(MemoryKeyValueStore())
        p.setMainDirs(mapOf("md" to "genesis"))
        assertEquals(mapOf("md" to "genesis"), p.mainDirs())
        p.noteCheck(RomFailCause.TAILSCALE, 5_000L)
        assertEquals(5_000L, p.lastFailMs)
        assertEquals("Last check failed 5 min ago: Tailscale isn't connected",
            RomUiText.statusLine(RomLive(), 1L, 305_000L, p.lastFailMs, p.lastFailCause))
        p.noteCheck(null, 9_000L)
        assertNull(p.lastFailMs)
    }

    @Test fun causes() {
        val wifi = listOf(ReachNetwork(wifi = true))
        val url = "https://pc.tail.ts.net/"
        assertEquals(RomFailCause.TAILSCALE, RomFailCause.of(DavFailure.Network("x"), url, wifi))
        assertEquals(RomFailCause.NO_NETWORK, RomFailCause.of(DavFailure.Network("x"), url, emptyList()))
        assertEquals(RomFailCause.SIGN_IN, RomFailCause.of(DavFailure.Unauthorized("x"), url, wifi))
        assertEquals(RomFailCause.ERROR, RomFailCause.of(null, url, wifi))
        val stale = RomPassResult(0, true, false, cause = RomFailCause.SERVER)
        assertEquals(RomAutoPolicy.Result.UNREACHABLE, stale.policyResult())
    }

    @Test fun checkNowShowsTheFirstThingThatApplies() {
        fun shows(r: RomPassResult) = RomCheckShows.of(r)
        val ask = listOf(RomFirstPush("md", listOf("md/A.md"), 1L))
        assertEquals(RomCheckShows.UNREACHABLE, shows(RomPassResult(0, false, false)))
        assertEquals(RomCheckShows.NO_FOLDER_PAGE,
            shows(RomPassResult(3, true, true, ask, noFolder = listOf("md"), unreadable = listOf("nes"), blocked = "b")))
        assertEquals(RomCheckShows.UNREADABLE_PAGE, shows(RomPassResult(0, true, true, unreadable = listOf("nes"), blocked = "b")))
        assertEquals(RomCheckShows.UNREACHABLE, shows(RomPassResult(0, true, false)))
        assertEquals(RomCheckShows.NO_SPACE, shows(RomPassResult(0, true, true, ask, blocked = "b")))
        assertEquals(RomCheckShows.ASK_FIRST_PUSH, shows(RomPassResult(0, true, true, ask)))
        assertEquals(RomCheckShows.NO_FOLDER_NOTICE, shows(RomPassResult(0, true, true, anyFolder = false)))
        assertEquals(RomCheckShows.NOTHING, shows(RomPassResult(0, true, true)))
        assertEquals(RomCheckShows.QUIET, shows(RomPassResult(2, true, true)))
        assertEquals(RomCheckShows.NEEDS_YOU, shows(RomPassResult(2, true, true, needsYou = 1)))
        assertEquals(RomCheckShows.ASK_FIRST_PUSH, shows(RomPassResult(0, true, true, ask, needsYou = 1)))
    }

    @Test fun workState() {
        assertEquals(RomWorkState.NONE, RomWork.of(RomLive(), false, 0, 3, true).state)
        assertEquals(RomWorkState.WORKING, RomWork.of(RomLive(), true, 0, 0, false).state)
        assertEquals(RomWorkState.WORKING, RomWork.of(RomLive(state = RomRunState.RUNNING), false, 1, 0, false).state)
        assertEquals(RomWorkState.WAITING, RomWork.of(RomLive(state = RomRunState.OFFLINE), false, 1, 0, false).state)
        assertEquals(RomWorkState.FAILED, RomWork.of(RomLive(failedSinceOpened = true), false, 1, 1, false).state)
    }

    @Test fun hashCacheKeepsByPathSizeAndMtime() {
        val dir = Files.createTempDirectory("romhash").toFile()
        try {
            val file = File(dir, "hashes.json")
            var reads = 0
            val c = RomHashCache(file)
            val f = RomLocalFile("md/A.md", 3L, 10L, "content://t\nmd/A.md")
            val compute = { reads++; "sha256:x" }
            c.of(f, compute); c.of(f, compute); c.save()
            assertEquals(1, reads)
            val again = RomHashCache(file)
            assertEquals("sha256:x", again.get(f))
            assertNull(again.get(f.copy(mtime = 11L)))
            assertNull(again.get(f.copy(size = 4L)))
            again.put(f.copy(mtime = 0L), "sha256:y")
            assertNull(again.get(f.copy(mtime = 0L)))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------------------------------ queue (T4)

    private fun item(path: String, op: String = "get", size: Long = 100) =
        RomQueueItem("", op, path, null, size, null, null, "/x/$path")

    @Test fun onlyNetworkFailuresAreRetriedAtMostFiveTimes() {
        val q = RomQueue()
        val net = q.add(item("md/a"))
        val cancelled = q.add(item("md/b"))
        val hash = q.add(item("md/c"))
        q.setState(cancelled, RomQState.FAILED, "Cancelled")
        q.setState(hash, RomQState.FAILED, "The downloaded copy did not match the server")
        repeat(5) {
            q.setState(net, RomQState.FAILED, "Network problem: cannot reach the server")
            assertTrue(q.hasRetryable())
            assertEquals(1, q.requeueNetworkFailures())
        }
        q.setState(net, RomQState.FAILED, "Network problem: cannot reach the server")
        assertEquals(0, q.requeueNetworkFailures())
        // a plan queueing it again does not start the count over; finishing does
        val again = q.add(item("md/a"))
        assertEquals(5, q.get(again)!!.autoRetries)
        q.setState(again, RomQState.DONE)
        assertEquals(0, q.get(again)!!.autoRetries)
        assertEquals(RomQState.FAILED, q.get(cancelled)!!.state)
    }

    @Test fun spacePauseLiftsAndThePlayersPauseStays() {
        val q = RomQueue()
        val full = q.add(item("md/a", size = 1000))
        val mine = q.add(item("md/b"))
        q.setState(full, RomQState.PAUSED, "Not enough space for a (needs 1 KiB, 0 B free)")
        q.pauseItem(mine)
        assertEquals(0, q.resumeSpacePaused(10L) { 1009L })
        assertEquals(1, q.resumeSpacePaused(10L) { 1010L })
        assertEquals(RomQState.QUEUED, q.get(full)!!.state)
        assertEquals(RomQState.PAUSED, q.get(mine)!!.state)
    }

    @Test fun updatesAreHeldWhileAGameIsLoaded() {
        val q = RomQueue()
        q.add(item("md/a", "update"))
        RomTransferGate.gameLoaded = true
        assertNull(q.next())
        assertFalse(q.hasRunnable())
        assertEquals(1, q.pending())
        q.add(item("md/b"))
        assertEquals("md/b", q.next()!!.path)
        RomTransferGate.gameLoaded = false
        assertEquals("md/a", q.next()!!.path)
    }

    @Test fun aSheetWaitingForAPausedDataFileIsNotRunnable() {
        val q = RomQueue()
        val bin = q.add(item("psx/G.bin"))
        q.add(item("psx/G.cue"))
        q.pauseItem(bin)
        assertFalse(q.hasRunnable())
    }

    @Test fun oldQueueItemsLoadWithNoRetries() {
        val o = item("md/a").copy(id = "q-1").toJson()
        assertFalse(o.containsKey("auto_retries"))
        assertEquals(0, RomQueueItem.fromJson(o).autoRetries)
        assertEquals(3, RomQueueItem.fromJson(item("md/a").copy(id = "q-1", autoRetries = 3).toJson()).autoRetries)
    }
}
