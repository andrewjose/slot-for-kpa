package fyi.slot.konkr.sync

import fyi.slot.konkr.saves.cloud.CancelToken
import fyi.slot.konkr.saves.cloud.StateReport
import fyi.slot.konkr.saves.cloud.SyncReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SavesTallyTest {
    private fun states(set: StateReport.() -> Unit = {}) = StateReport().apply(set)
    private fun tally(states: StateReport?, saves: SyncReport = SyncReport(), enabled: Boolean = true, choose: Int = 0) =
        SavesTally.of(saves, enabled, states, choose)
    private fun words(p: SavesPart) = SyncNowText.saves(p)

    @Test fun bothLookedAtAndNothingLeft() {
        assertEquals("Saves up to date", words(tally(states())))
        assertEquals("Saves up to date", words(tally(null, enabled = false)))
    }

    @Test fun statesThatDidNotRunAreNeverUpToDate() {
        assertEquals(SavesPart.Failed, tally(null))
        assertEquals(SavesPart.AlreadySyncing, tally(states { busy = true; notRun = "a state sync is already running" }))
        assertEquals(SavesPart.GameStarted, tally(states { gameStarted = true; notRun = "a game is running" }))
        assertEquals(SavesPart.TimedOut(0), tally(states { stopped = CancelToken.Reason.TIMED_OUT; notRun = "time cap reached" }))
        assertEquals(SavesPart.Cancelled(0), tally(states { stopped = CancelToken.Reason.CANCELLED; notRun = "time cap reached" }))
        assertEquals(SavesPart.Failed, tally(states { notRun = "the first cloud sync is not confirmed yet" }))
        // the account changed under the run: games were left without a stop or an error
        assertEquals(SavesPart.Failed, tally(states { left = 3 }))
    }

    @Test fun whatGoesToDidntSyncIsCounted() {
        val report = states {
            skipped.add("Metroid: state over 64 MiB")
            skipped.add("Zelda: the server sent no ETag for the cloud state")
            skipped.add("Kirby: the cloud state was never finished by its device; this device's state is not uploaded")
        }
        val saves = SyncReport().apply { skipped.add("gba/Wario.srm: over 2 MiB") }
        assertEquals(SavesPart.Done(0, 0, 4), tally(report, saves))
        assertNotEquals("Saves up to date", words(tally(report)))
    }

    @Test fun whatIsQuietIsNotCounted() {
        val report = states { skipped.add("Metroid: state question waits: a game is running") }
        assertEquals(SavesPart.Done(0, 0, 0), tally(report))
    }

    @Test fun whatIsLookedAtAgainIsLeftForLaterNotUpToDate() {
        val report = states {
            skipped.add("Zelda: the cloud state changed during the sync")
            skipped.add("Kirby: the cloud state has no description yet; left for the next sync")
        }
        val saves = SyncReport().apply { skipped.add("gba/Wario.srm: changed during the sync") }
        val part = tally(report, saves)
        assertEquals(SavesPart.Done(0, 0, 0, later = 3), part)
        assertEquals("Saves: 3 left for later", words(part))
    }
}
