package fyi.slot.konkr.roms

import fyi.slot.konkr.sync.SyncBoard
import fyi.slot.konkr.sync.SyncSource
import fyi.slot.konkr.sync.SyncText
import fyi.slot.konkr.sync.SyncWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RomNowTest {
    private val running = RomLive(state = RomRunState.RUNNING, path = "psx/Fear Effect.chd", op = "get", done = 54,
        total = 100, index = 3, count = 12)

    private fun row(live: RomLive = RomLive(), queue: RomWork = RomWork(RomWorkState.NONE), paused: Boolean = false,
                    checked: Boolean = true, work: String? = null) = RomNow.line(work, live, queue, paused, checked)

    @Test fun theTokenFollowsTheRunAndEnds() {
        val board = SyncBoard()
        val token = RomBoardToken(board)
        assertNull(board.current(SyncSource.ROM))
        token.show(RomLive())
        assertNull(board.current(SyncSource.ROM))
        token.show(running)
        assertEquals("Downloading 3 of 12 · Fear Effect", board.line(SyncSource.ROM))
        token.show(running.copy(state = RomRunState.OFFLINE))
        assertEquals("Server unreachable, trying again · Fear Effect", board.line(SyncSource.ROM))
        token.show(running.copy(state = RomRunState.IDLE))
        assertNull(board.current(SyncSource.ROM))
        token.show(running) // the next engine run of the same runner
        assertEquals("Downloading 3 of 12 · Fear Effect", board.line(SyncSource.ROM))
        token.end()
        token.end()
        assertNull(board.current(SyncSource.ROM))
    }

    @Test fun progressThatChangesNothingIsNotAnnounced() {
        val board = SyncBoard()
        var changes = 0
        board.onChange = { changes++ }
        val token = RomBoardToken(board)
        token.show(running.copy(done = 540_000, total = 1_000_000))
        token.show(running.copy(done = 540_001, total = 1_000_000))
        assertEquals(1, changes)
        token.show(running.copy(done = 550_000, total = 1_000_000))
        assertEquals(2, changes)
    }

    @Test fun aCheckLeavesWithItsTokenAndTheTransferStays() {
        val board = SyncBoard()
        val token = RomBoardToken(board)
        val check = board.begin(SyncWork.RomCheck)
        assertEquals("Checking ROMs", board.line(SyncSource.ROM))
        token.show(running)
        assertEquals("Downloading 3 of 12 · Fear Effect", board.line(SyncSource.ROM))
        check.end()
        token.end()
        assertEquals(SyncText.UP_TO_DATE, board.line(SyncSource.ROM))
    }

    @Test fun theRowSaysWhatRunsElseWhatIsHeldBack() {
        assertEquals("Checking ROMs", row(work = "Checking ROMs"))
        assertEquals(SyncText.UP_TO_DATE, row())
        assertEquals(RomNow.NOT_CHECKED, row(checked = false))
        val open = RomWork(RomWorkState.WAITING, open = 2)
        assertEquals(RomNow.WAITING, row(queue = open))
        assertEquals(RomNow.PAUSED, row(queue = open, paused = true))
        assertEquals("Waiting for Wi-Fi", row(RomLive(state = RomRunState.WAITING_WIFI), open))
        assertEquals("Paused while you play", row(RomLive(state = RomRunState.PLAYING), open))
        // a stale waiting state with nothing left in the queue (Cancel All) says nothing
        assertEquals(SyncText.UP_TO_DATE, row(RomLive(state = RomRunState.WAITING_WIFI)))
        assertEquals("no server set up", row(RomLive(state = RomRunState.ERROR, reason = "no server set up")))
        assertEquals(RomNow.CHECK_FAILED, row(queue = RomWork(RomWorkState.NONE, checkFailed = true)))
        assertEquals(RomNow.FAILED, row(queue = RomWork(RomWorkState.NONE, failed = 1)))
        assertEquals(RomNow.FAILED, row(RomLive(failedSinceOpened = true)))
    }

    @Test fun everyRowFits() {
        for (s in listOf(RomNow.WAITING, RomNow.PAUSED, RomNow.CHECK_FAILED, RomNow.FAILED, RomNow.NOT_CHECKED)) {
            assert(s.length <= SyncText.MAX) { s }
        }
    }

    @Test fun anEmptyQueueThatCouldNotBeCheckedIsNotUpToDate() {
        fun now(paused: Boolean = false, wait: RomWait? = null, recent: Boolean = false) =
            RomNow.line(null, RomLive(), RomWork(RomWorkState.NONE), paused, true, wait, recent)
        assertEquals("ROM Sync is paused", now(paused = true, recent = true))
        assertEquals("Waiting for Wi-Fi", now(wait = RomWait.WIFI))
        assertEquals("Waiting for the charger", now(wait = RomWait.CHARGING))
        // checked a moment ago on the same mobile data: what it says still holds
        assertEquals(SyncText.UP_TO_DATE, now(wait = RomWait.WIFI, recent = true))
    }

    @Test fun recentIsUnderTenMinutes() {
        assertEquals(false, RomNow.recent(null, 1_000_000L))
        assertEquals(true, RomNow.recent(1_000_000L, 1_000_000L + 599_999L))
        assertEquals(false, RomNow.recent(1_000_000L, 1_000_000L + 600_000L))
    }
}
