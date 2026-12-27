package fyi.slot.konkr.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncNowRunTest {
    private class Parts : SyncNowParts {
        val calls = ArrayList<String>()
        var no: SyncNowRefusal? = null
        var cancelAllowed = true
        var over: ((SavesPart) -> Unit)? = null
        var then: ((RomPart, RequestPart) -> Unit)? = null
        var cancelled: (() -> Boolean)? = null
        override fun refusal(): SyncNowRefusal? = no
        override fun saves(over: (SavesPart) -> Unit) { calls.add("saves"); this.over = over }
        override fun roms(cancelled: () -> Boolean, then: (RomPart, RequestPart) -> Unit) {
            calls.add("roms"); this.cancelled = cancelled; this.then = then
        }
        override fun cancelSaves(): Boolean { calls.add("cancel saves"); return cancelAllowed }
        override fun recount() { calls.add("recount") }
        override fun ended(state: SyncNowState) { calls.add("ended") }
    }

    private val parts = Parts()
    private val run = SyncNowRun(parts)
    private val done = SavesPart.Done(1, 0, 0)

    @Test fun savesThenRomsThenTheLine() {
        assertTrue(run.start())
        assertEquals(listOf("saves"), parts.calls)
        parts.over!!(done)
        assertTrue(run.running)
        parts.then!!(RomPart(), RequestPart.NONE)
        assertEquals(listOf("saves", "roms", "recount", "ended"), parts.calls)
        assertFalse(run.running)
        assertEquals("Saves: 1 synced. ROMs up to date.", SyncNowText.line(run.shown(null)))
    }

    @Test fun aSecondStartWhileRunningStartsNothing() {
        run.start()
        assertFalse(run.start())
        parts.over!!(done)
        assertFalse(run.start())
        assertEquals(listOf("saves", "roms"), parts.calls)
        parts.then!!(RomPart(), RequestPart.NONE)
        assertTrue(run.start())
    }

    @Test fun anUnreachableServerSkipsTheRoms() {
        run.start()
        parts.over!!(SavesPart.Unreachable(null))
        assertEquals(listOf("saves", "recount", "ended"), parts.calls)
    }

    @Test fun cancelBeforeTheRomPartStartsNothingMore() {
        run.start()
        run.cancel()
        assertEquals("Cancelling...", SyncNowText.line(run.shown("Checking ROMs")))
        parts.over!!(SavesPart.Cancelled(2))
        assertEquals(listOf("saves", "cancel saves", "recount", "ended"), parts.calls)
        assertEquals("Saves cancelled, 2 left. ROMs not checked.", SyncNowText.line(run.shown(null)))
    }

    @Test fun cancelDuringTheRomPartOnlyRaisesTheFlag() {
        run.start()
        parts.over!!(done)
        assertFalse(parts.cancelled!!())
        run.cancel()
        assertTrue(parts.cancelled!!())
        assertEquals(listOf("saves", "roms"), parts.calls)
    }

    @Test fun aRefusedCancelCancelsNothing() {
        run.start()
        parts.cancelAllowed = false
        run.cancel()
        parts.over!!(done)
        assertEquals(listOf("saves", "cancel saves", "roms"), parts.calls)
        assertFalse(parts.cancelled!!())
    }

    @Test fun aRefusalStartsNothing() {
        parts.no = SyncNowRefusal.PLAYING
        run.start()
        assertFalse(run.running)
        assertEquals(listOf("ended"), parts.calls)
        assertEquals(SyncNowRefusal.PLAYING.line, SyncNowText.line(run.shown(null)))
    }
}
