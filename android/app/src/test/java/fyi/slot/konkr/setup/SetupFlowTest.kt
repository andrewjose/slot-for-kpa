package fyi.slot.konkr.setup

import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.ReachNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupFlowTest {
    private val url = "https://name.example.ts.net"
    private val offer = SetupOffer(SetupSet(setOf("a"), 10), SetupSet(setOf("a", "b"), 20),
        listOf(SetupSystem("gba", 1, 10), SetupSystem("snes", 1, 10)), 0)
    private val server = SetupFacts(url = url, user = "me")
    private val checked = server.copy(probe = SetupProbe.Passed, nameTaken = false)
    private val folder = checked.copy(folderChosen = true, folderReadable = true)
    private val listed = folder.copy(listing = SetupListing.Ready(offer))
    private val chosen = listed.copy(choice = SetupChoice.WITH_SAVES)
    private val going = chosen.copy(queued = true, romOpen = 2, romTotal = 3, romDone = 1)
    private val done = chosen.copy(queued = true, syncEnded = true)

    private fun at(f: SetupFacts, step: SetupStep, work: SetupWork?) {
        assertEquals(step, SetupFlow.step(f))
        assertEquals(work, SetupFlow.work(f))
    }

    @Test fun everyStepFromTheRealState() {
        at(SetupFacts(), SetupStep.SERVER, null)
        at(server, SetupStep.CHECK, SetupWork.PROBE)
        at(server.copy(probe = SetupProbe.Running), SetupStep.CHECK, null)
        at(server.copy(probe = SetupProbe.Passed), SetupStep.CHECK, SetupWork.LOOK_UP_NAME)
        at(checked, SetupStep.ROM_FOLDER, null)
        at(folder, SetupStep.WHAT_TO_GET, SetupWork.FETCH_LISTING)
        at(listed, SetupStep.WHAT_TO_GET, null)
        at(chosen, SetupStep.GO, SetupWork.QUEUE)
        at(going, SetupStep.GO, null)
        at(chosen.copy(queued = true), SetupStep.GO, null) // queue empty, sync not ended
        at(done, SetupStep.DONE, null)
    }

    @Test fun reopeningChecksAgainAndThenSkipsWhatIsThere() {
        // A closed app keeps the account, the folder and the choice; the probe and the queue hand-over are per run.
        val reopened = SetupFacts(url = url, user = "me", folderChosen = true, folderReadable = true, neverSynced = false)
        at(reopened, SetupStep.CHECK, SetupWork.PROBE)
        at(reopened.copy(probe = SetupProbe.Passed), SetupStep.WHAT_TO_GET, SetupWork.FETCH_LISTING)
        at(reopened.copy(probe = SetupProbe.Passed, choice = SetupChoice.NOTHING), SetupStep.GO, SetupWork.QUEUE)
    }

    @Test fun aStoredChoiceReadsTheListBeforeItQueues() {
        for (choice in listOf(SetupChoice.WITH_SAVES, SetupChoice.EVERYTHING)) {
            val again = folder.copy(choice = choice)
            at(again, SetupStep.GO, SetupWork.FETCH_LISTING)
            at(again.copy(listing = SetupListing.Loading), SetupStep.GO, null)
            at(again.copy(listing = SetupListing.Failed("x")), SetupStep.WHAT_TO_GET, null)
            at(again.copy(listing = SetupListing.Ready(offer)), SetupStep.GO, SetupWork.QUEUE)
        }
        at(folder.copy(choice = SetupChoice.CHOOSE), SetupStep.GO, SetupWork.QUEUE)
        // Once handed over, a list that fails later changes nothing.
        at(going.copy(listing = SetupListing.Failed("x")), SetupStep.GO, null)
    }

    @Test fun serverNeedsAUserAndAnAllowedAddress() {
        for (bad in listOf("", "http://name.example.ts.net", "name.example.ts.net", "https://u:p@name.example.ts.net")) {
            assertEquals(bad, SetupStep.SERVER, SetupFlow.step(server.copy(url = bad)))
        }
        assertEquals(SetupStep.SERVER, SetupFlow.step(server.copy(user = " ")))
        assertEquals(SetupStep.CHECK, SetupFlow.step(server.copy(hasPassword = false)))
        assertEquals(SetupStep.CHECK, SetupFlow.step(server.copy(hasPassword = true)))
    }

    @Test fun nameClashOnlyOnAnInstallThatNeverSynced() {
        val clash = checked.copy(nameTaken = true)
        at(clash, SetupStep.DEVICE_NAME, null)
        assertEquals(SetupStep.ROM_FOLDER, SetupFlow.step(clash.copy(nameAnswered = true)))
        assertEquals(SetupStep.ROM_FOLDER, SetupFlow.step(clash.copy(neverSynced = false)))
        assertEquals("odin3-2", SetupFlow.nextName("odin3", listOf("odin3")))
        assertEquals("odin3-4", SetupFlow.nextName("odin3", listOf("odin3", "ODIN3-2", "odin3-3")))
        val long = SetupFlow.nextName("x".repeat(60), emptyList())
        assertEquals(40, long.length)
        assertTrue(long.endsWith("-2"))
    }

    @Test fun aLostFolderComesBack() {
        at(done.copy(folderReadable = false), SetupStep.ROM_FOLDER, null)
    }

    @Test fun aFailedDownloadStillEnds() {
        at(done.copy(romFailed = 2), SetupStep.DONE, null)
    }

    @Test fun backGoesOneStep() {
        assertEquals(SetupStep.ROM_FOLDER, SetupFlow.back(SetupStep.WHAT_TO_GET))
        assertEquals(SetupStep.SERVER, SetupFlow.back(SetupStep.ROM_FOLDER))
        assertEquals(SetupStep.SERVER, SetupFlow.back(SetupStep.CHECK))
        assertNull(SetupFlow.back(SetupStep.SERVER))
        assertNull(SetupFlow.back(SetupStep.GO))
    }

    @Test fun offeredOnlyWithAPresetOnAFreshDevice() {
        assertTrue(SetupFlow.shouldOffer(true, false, false, false))
        assertFalse(SetupFlow.shouldOffer(false, false, false, false))
        assertFalse(SetupFlow.shouldOffer(true, true, false, false))
        assertFalse(SetupFlow.shouldOffer(true, false, true, false))
        assertFalse(SetupFlow.shouldOffer(true, false, false, true))
    }

    @Test fun eachProbeFailureHasItsCause() {
        val host = "name.example.ts.net"
        val wifi = listOf(ReachNetwork(wifi = true))
        val vpn = wifi + ReachNetwork(vpn = true)
        fun cause(f: DavFailure, n: List<ReachNetwork> = vpn) = SetupFlow.probeFailed(f, host, n).cause
        assertEquals(SetupCheckFail.NO_NETWORK, cause(DavFailure.Network("x"), emptyList()))
        assertEquals(SetupCheckFail.TAILSCALE, cause(DavFailure.Network("x"), wifi))
        assertEquals(SetupCheckFail.SERVER_SILENT, cause(DavFailure.Network("x")))
        assertEquals(SetupCheckFail.WRONG_LOGIN, cause(DavFailure.Unauthorized()))
        assertEquals(SetupCheckFail.WRONG_LOGIN, cause(DavFailure.Forbidden()))
        assertEquals(SetupCheckFail.CERTIFICATE, cause(DavFailure.Tls("x")))
        assertEquals(SetupCheckFail.PLAIN_HTTP, cause(DavFailure.Refused("use https:// (plain http only works to this device)")))
        assertEquals(SetupCheckFail.OTHER, cause(DavFailure.ServerError(503)))
        assertEquals("Server error 503.", SetupFlow.probeFailed(DavFailure.ServerError(503), host, vpn).sentence)
    }

    @Test fun roomNeedsTheMarginAndUnknownRefusesNothing() {
        val margin = 256L * 1024 * 1024
        assertTrue(SetupFlow.fits(100, 100 + margin))
        assertFalse(SetupFlow.fits(101, 100 + margin))
        assertTrue(SetupFlow.fits(Long.MAX_VALUE / 2, -1))
        assertTrue(SetupFlow.fits(0, 0))
    }

    @Test fun onlyEverythingSetsSystems() {
        assertEquals(mapOf("gba" to RomMode.AUTO, "snes" to RomMode.AUTO), SetupFlow.modes(SetupChoice.EVERYTHING, offer))
        for (c in listOf(SetupChoice.WITH_SAVES, SetupChoice.CHOOSE, SetupChoice.NOTHING)) {
            assertTrue(SetupFlow.modes(c, offer).isEmpty())
        }
        for (c in SetupChoice.values()) assertEquals(c, SetupChoice.parse(c.name))
        assertNull(SetupChoice.parse(null))
    }
}
