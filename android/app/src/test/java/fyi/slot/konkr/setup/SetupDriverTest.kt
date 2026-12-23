package fyi.slot.konkr.setup

import fyi.slot.konkr.roms.RomQState
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.saves.cloud.DavEntry
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.DavResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupDriverTest {
    private val offer = SetupOffer(SetupSet(setOf("a"), 10), SetupSet(setOf("a", "b"), 20), emptyList(), 0)

    private class Env : SetupEnv {
        var server = SetupServer("https://name.example.ts.net", "me", true, "odin3")
        var folder = SetupFolder(false, false)
        override var choice: SetupChoice? = null
        override var done = false
        var transfers = SetupTransfers()
        val probes = ArrayList<Pair<Boolean, (SetupProbe) -> Unit>>()
        val names = ArrayList<(SetupName) -> Unit>()
        val listings = ArrayList<(SetupListing, Long) -> Unit>()
        val queues = ArrayList<Pair<SetupChoice, (String?) -> Unit>>()
        val syncs = ArrayList<(Boolean) -> Unit>()
        val finishes = ArrayList<Pair<Int, Int>>()
        override fun server() = server
        override fun folder() = folder
        override fun metered() = false
        override fun probe(wake: Boolean, then: (SetupProbe) -> Unit) { probes.add(wake to then) }
        override fun lookUpName(then: (SetupName) -> Unit) { names.add(then) }
        override fun listing(then: (SetupListing, Long) -> Unit) { listings.add(then) }
        override fun queue(choice: SetupChoice, then: (String?) -> Unit) { queues.add(choice to then) }
        override fun sync(then: (Boolean) -> Unit) { syncs.add(then) }
        override fun transfers() = transfers
        override fun finished(games: Int, saves: Int) { finishes.add(games to saves) }
    }

    private val env = Env()
    private val driver = SetupDriver(env) {}
    private var now = 0L

    private fun go() { now += 1_000; driver.advance(now) }

    private fun item(id: String, state: RomQState, unit: String? = null) = RomQueueItem(id = id, op = "get",
        path = "gba/$id.gba", unit = unit, size = 1, etag = null, hash = null, target = "/t/$id", state = state)

    private fun toWhatToGet() {
        go(); env.probes.last().second(SetupProbe.Passed)
        go(); env.names.last()(SetupName(neverSynced = true, taken = false, suggested = ""))
        env.folder = SetupFolder(true, true)
        driver.folderChanged()
        go()
    }

    private fun toQueued() {
        toWhatToGet()
        env.listings.last()(SetupListing.Ready(offer), 1_000L)
        driver.choose(SetupChoice.WITH_SAVES)
        go()
        env.queues.last().second(null)
    }

    @Test fun eachStepStartsItsWorkOnce() {
        go(); go()
        assertEquals(1, env.probes.size)
        env.probes.last().second(SetupProbe.Passed)
        go(); go()
        assertEquals(1, env.names.size)
        env.names.last()(SetupName(true, false, ""))
        assertEquals(SetupStep.ROM_FOLDER, driver.shown())
        env.folder = SetupFolder(true, true)
        go(); go()
        assertEquals(1, env.listings.size)
        assertEquals(SetupStep.WHAT_TO_GET, driver.shown())
    }

    @Test fun theWholeRunEndsAfterTheQueueAndTheSavesAndSaysSoOnce() {
        env.transfers = SetupTransfers(items = listOf(item("old", RomQState.DONE)), savesRestored = 4)
        toQueued()
        assertEquals(SetupChoice.WITH_SAVES, env.choice)
        env.transfers = SetupTransfers(listOf(item("old", RomQState.DONE), item("a", RomQState.RUNNING),
            item("b", RomQState.QUEUED)), busy = true, savesRestored = 4)
        go()
        assertEquals(SetupStep.GO, driver.shown())
        assertEquals(2, driver.facts().romTotal)
        assertEquals(0, driver.facts().romDone)
        assertTrue(env.syncs.isEmpty())
        env.transfers = SetupTransfers(listOf(item("a", RomQState.DONE), item("b", RomQState.FAILED)), savesRestored = 5)
        go()
        assertTrue("one quiet look is not enough", env.syncs.isEmpty())
        go()
        assertEquals(1, env.syncs.size)
        go()
        assertEquals("not asked twice", 1, env.syncs.size)
        env.transfers = env.transfers.copy(savesRestored = 7)
        env.syncs.last()(true)
        go(); go()
        assertEquals(SetupStep.DONE, driver.shown())
        assertEquals(listOf(1 to 3), env.finishes)
        assertEquals(1, driver.facts().romFailed)
        assertTrue(env.done)
        assertFalse(driver.working)
    }

    @Test fun aBusyLibraryHoldsTheSavesBackAndAnUnreachedServerIsAskedAgainLater() {
        toQueued()
        env.transfers = SetupTransfers(busy = true)
        go(); go(); go()
        assertTrue(env.syncs.isEmpty())
        env.transfers = SetupTransfers()
        go(); go()
        env.syncs.last()(false)
        go()
        assertEquals(1, env.syncs.size)
        now += 15_000
        go()
        assertEquals(2, env.syncs.size)
        assertEquals(SetupStep.GO, driver.shown())
    }

    @Test fun aQueueThatFailsGoesBackToTheListWithTheReason() {
        toWhatToGet()
        env.listings.last()(SetupListing.Ready(offer), 1_000L)
        driver.choose(SetupChoice.EVERYTHING)
        go()
        env.queues.last().second("Tailscale isn't connected.")
        assertNull(env.choice)
        assertEquals(SetupStep.WHAT_TO_GET, driver.shown())
        assertEquals(SetupListing.Failed("Tailscale isn't connected."), driver.facts().listing)
        driver.retry(); go()
        assertEquals(2, env.listings.size)
    }

    @Test fun retryAfterTailscaleAsksForTheWake() {
        go()
        env.probes.last().second(SetupProbe.Failed(SetupCheckFail.TAILSCALE, "Tailscale isn't connected."))
        go()
        assertEquals(1, env.probes.size)
        driver.retry(); go()
        assertEquals(true, env.probes.last().first)
    }

    @Test fun aNameLookUpThatFailsIsAFailedCheck() {
        go(); env.probes.last().second(SetupProbe.Passed)
        go()
        env.names.last()(SetupName(true, false, "", SetupProbe.Failed(SetupCheckFail.OTHER, "No.")))
        assertEquals(SetupStep.CHECK, driver.shown())
        go()
        assertEquals(1, env.names.size)
    }

    @Test fun answersAboutAnotherAccountOrAnEarlierRunAreDropped() {
        go()
        val old = env.probes.last().second
        env.server = env.server.copy(user = "other")
        driver.serverSaved()
        old(SetupProbe.Passed)
        assertEquals(SetupProbe.NotRun, driver.facts().probe)
        go()
        val first = env.probes.last().second
        driver.reopen()
        first(SetupProbe.Passed)
        assertEquals(SetupProbe.NotRun, driver.facts().probe)
    }

    @Test fun backShowsTheStepBeforeAndStartsNothingThere() {
        toWhatToGet()
        assertTrue(driver.back(SetupStep.WHAT_TO_GET))
        assertEquals(SetupStep.ROM_FOLDER, driver.shown())
        assertTrue(driver.back(SetupStep.ROM_FOLDER))
        assertEquals(SetupStep.SERVER, driver.shown())
        go()
        assertEquals(1, env.probes.size)
        assertFalse(driver.back(SetupStep.SERVER))
        assertFalse(driver.back(SetupStep.GO))
    }

    @Test fun reopeningCarriesAWorkingRunOnAndStartsAFinishedSetupWithoutItsOldChoice() {
        toQueued()
        driver.reopen()
        assertEquals(SetupStep.GO, driver.shown())
        go(); go()
        env.syncs.last()(true)
        go()
        assertTrue(env.done)
        driver.reopen()
        assertNull("EVERYTHING is never applied again", driver.facts().choice)
        assertEquals(SetupProbe.NotRun, driver.facts().probe)
    }

    @Test fun aChoiceKeptFromAClosedAppIsQueuedAgain() {
        env.choice = SetupChoice.EVERYTHING
        env.folder = SetupFolder(true, true)
        go(); env.probes.last().second(SetupProbe.Passed)
        go(); env.names.last()(SetupName(false, false, ""))
        go()
        assertTrue("the list comes first", env.queues.isEmpty())
        env.listings.single()(SetupListing.Ready(offer), 1_000L)
        go()
        assertEquals(SetupChoice.EVERYTHING, env.queues.single().first)
    }

    @Test fun theCounterCountsGamesAndForgetsCancelledOnes() {
        val counter = SetupCounter()
        counter.start(listOf(item("old", RomQState.FAILED)))
        counter.update(listOf(item("old", RomQState.FAILED), item("d1", RomQState.DONE, "set"),
            item("d2", RomQState.QUEUED, "set"), item("x", RomQState.PAUSED)))
        assertEquals(listOf(2, 2, 0, 0), listOf(counter.total, counter.open, counter.done, counter.failed))
        // x cancelled, the finished file cleared from the queue
        counter.update(listOf(item("d2", RomQState.DONE, "set")))
        assertEquals(listOf(1, 0, 1, 0), listOf(counter.total, counter.open, counter.done, counter.failed))
    }

    private fun entry(path: String, dir: Boolean = false) = DavEntry(path, dir, 1, null, 0)

    @Test fun theSavesListingSkipsSlotsOwnFoldersAndFailsAsAWhole() {
        val tree = mapOf(
            "slot-saves" to listOf(entry("slot-saves", true), entry("slot-saves/mGBA", true),
                entry("slot-saves/_devices", true), entry("slot-saves/readme.txt")),
            "slot-saves/mGBA" to listOf(entry("slot-saves/mGBA", true), entry("slot-saves/mGBA/Game.srm")),
        )
        val list: (String) -> DavResult<List<DavEntry>> = { p -> tree[p]?.let { DavOk(it) } ?: DavFailure.NotFound() }
        assertEquals(mapOf("mGBA" to listOf("Game.srm")), SetupServerFiles.saves(list))
        assertEquals(emptyMap<String, List<String>>(), SetupServerFiles.saves { DavFailure.NotFound() })
        assertNull(SetupServerFiles.saves { p -> if (p == "slot-saves") DavOk(tree[p]!!) else DavFailure.Unauthorized() })
    }

    @Test fun theDevicesListing() {
        val list = listOf(entry("slot-saves/_devices", true), entry("slot-saves/_devices/odin3.json"),
            entry("slot-saves/_devices/.probe"))
        assertEquals(listOf("odin3"), SetupServerFiles.devices { DavOk(list) })
        assertEquals(emptyList<String>(), SetupServerFiles.devices { DavFailure.NotFound() })
        assertNull(SetupServerFiles.devices { DavFailure.Unauthorized() })
    }

    @Test fun whatTheNameLookMeansAfterThisInstallHasSynced() {
        assertTrue(SetupNameSeen.neverSynced(anyBase = false, firstSyncDone = null, seen = null))
        assertTrue("an empty first sync after the look", SetupNameSeen.neverSynced(false, true, false))
        assertFalse("synced before this version looked", SetupNameSeen.neverSynced(false, true, null))
        assertFalse(SetupNameSeen.neverSynced(true, null, true))
        val key = SetupNameSeen.key("https://name.example.ts.net", "Odin3")
        assertEquals(true, SetupNameSeen.decode(SetupNameSeen.encode(key, true), key))
        assertEquals(false, SetupNameSeen.decode(SetupNameSeen.encode(key, false), key))
        assertNull(SetupNameSeen.decode(SetupNameSeen.encode(key, true), SetupNameSeen.key("https://name.example.ts.net", "odin3-2")))
        assertNull(SetupNameSeen.decode(null, key))
    }
}
