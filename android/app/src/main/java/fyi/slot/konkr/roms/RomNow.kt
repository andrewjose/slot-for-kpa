package fyi.slot.konkr.roms

import fyi.slot.konkr.sync.SyncBoard
import fyi.slot.konkr.sync.SyncText
import fyi.slot.konkr.sync.SyncWork

/**
 * One run of the transfer queue on [board] (T6, T8): the ROM line of the `NOW` row and of the notification. Made by
 * whoever runs the queue, shown after every change of [RomLive], ended in a `finally`. Thread-safe.
 */
internal class RomBoardToken(private val board: SyncBoard) {
    private var token: SyncBoard.Token? = null
    private var shown: SyncWork? = null

    /** Running or held back: the transfer's line. IDLE: nothing to say, the token ends. */
    @Synchronized fun show(live: RomLive) {
        if (live.state == RomRunState.IDLE) {
            end()
            return
        }
        val work = SyncWork.rom(live)
        if (work == shown) return // progress comes far more often than the words or the bar change
        shown = work
        val t = token
        if (t == null) token = board.begin(work) else t.update(work)
    }

    /** Safe to call twice. */
    @Synchronized fun end() {
        token?.end()
        token = null
        shown = null
    }
}

/**
 * The NOW row of the ROM Sync page. The board holds only what runs; a queue that is held back, or one with failed
 * files, is still not "up to date", so those are read from the live state and the queue.
 */
internal object RomNow {
    const val WAITING = "Transfers are waiting"
    const val PAUSED = "Paused"
    const val CHECK_FAILED = "The last check failed"
    const val FAILED = "Some transfers failed: see Transfers"
    const val NOT_CHECKED = "Not checked yet"

    /**
     * [work]: the line of the ROM work on the board, null when there is none. [queue]: its counts and the last check.
     * [checked]: some check has succeeded before.
     */
    fun line(work: String?, live: RomLive, queue: RomWork, userPaused: Boolean, checked: Boolean): String = when {
        work != null -> work
        live.state == RomRunState.RUNNING || live.state == RomRunState.ERROR -> SyncText.line(SyncWork.rom(live))
        queue.open > 0 && userPaused -> PAUSED
        queue.open > 0 -> if (live.state == RomRunState.IDLE) WAITING else SyncText.line(SyncWork.rom(live))
        queue.checkFailed -> CHECK_FAILED
        queue.failed > 0 || live.failedSinceOpened -> FAILED
        !checked -> NOT_CHECKED
        else -> SyncText.UP_TO_DATE
    }
}
