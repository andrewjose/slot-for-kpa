package fyi.slot.konkr.sync

import fyi.slot.konkr.saves.cloud.CancelToken
import fyi.slot.konkr.saves.cloud.ProblemSource
import fyi.slot.konkr.saves.cloud.ProblemText
import fyi.slot.konkr.saves.cloud.StateReport
import fyi.slot.konkr.saves.cloud.SyncReport

/**
 * The saves and states of one Sync Now run in one [SavesPart]. "Up to date" means that both were looked at and nothing
 * is left, so anything that was not looked at, or that goes to Didn't Sync, must show up here.
 */
internal object SavesTally {
    /** [states]: null when states are off or their run could not be made; [choose]: questions that are open. */
    fun of(saves: SyncReport, statesEnabled: Boolean, states: StateReport?, choose: Int): SavesPart {
        val left = saves.left + (states?.left ?: 0)
        val stopped = saves.stopped ?: states?.stopped
        if (saves.gameStarted || states?.gameStarted == true) return SavesPart.GameStarted
        if (stopped == CancelToken.Reason.CANCELLED) return SavesPart.Cancelled(left)
        if (stopped != null) return SavesPart.TimedOut(left)
        if (statesEnabled) {
            if (states == null) return SavesPart.Failed
            if (states.busy) return SavesPart.AlreadySyncing
            if (states.notRun != null) return SavesPart.Failed
        }
        val failed = saves.errors.size + listed(ProblemSource.SAVE, saves.skipped) +
            (states?.let { it.errors.size + it.problems + listed(ProblemSource.STATE, it.skipped) } ?: 0)
        // games left unlooked at without a stop or an error (the account changed under the run)
        if (left > 0 && failed == 0) return SavesPart.Failed
        val synced = saves.pushed.size + saves.pulled.size +
            (states?.let { it.pushed.size + it.pulled.size + it.manualPushed.size + it.manualPulled.size } ?: 0)
        val later = retrying(ProblemSource.SAVE, saves.skipped) +
            (states?.let { retrying(ProblemSource.STATE, it.skipped) } ?: 0)
        return SavesPart.Done(synced, choose, failed, later)
    }

    /** The left-alone lines that Didn't Sync lists at once (not the ones that are looked at again by themselves). */
    private fun listed(source: ProblemSource, lines: List<String>): Int =
        lines.count { ProblemText.parse(source, it, false)?.retrying == false }

    /** The ones that are looked at again by themselves: not a failure yet, but not "up to date" either. */
    private fun retrying(source: ProblemSource, lines: List<String>): Int =
        lines.count { ProblemText.parse(source, it, false)?.retrying == true }
}
