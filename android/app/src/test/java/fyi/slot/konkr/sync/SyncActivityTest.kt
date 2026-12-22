package fyi.slot.konkr.sync

import fyi.slot.konkr.roms.RomLive
import fyi.slot.konkr.roms.RomRunState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncActivityTest {
    private val long = "The Legend of Zelda - A Link to the Past & Four Swords (USA) (Rev 1)"

    @Test fun words() {
        assertEquals("Sending Metroid (save)", SyncText.line(SyncWork.Upload("Metroid", SyncItem.SAVE)))
        assertEquals("Getting Metroid (save state)", SyncText.line(SyncWork.Download("Metroid", SyncItem.STATE)))
        assertEquals("Sending a save", SyncText.line(SyncWork.Upload("", SyncItem.SAVE)))
        assertEquals("Checking for newer saves", SyncText.line(SyncWork.Listing))
        assertEquals("Checking ROMs", SyncText.line(SyncWork.RomCheck))
        assertEquals("Waiting for a connection", SyncText.line(SyncWork.WaitingForConnection))
        assertEquals("Waiting until you eject", SyncText.line(SyncWork.WaitingForEject))
        assertEquals("Everything is up to date", SyncText.idle(false))
        assertEquals("Not sent yet: press Sync Now", SyncText.idle(true))
    }

    @Test fun romLineKeepsTheHeadAndTheBar() {
        val live = RomLive(RomRunState.RUNNING, path = "psx/Fear Effect.chd", op = "get", done = 54, total = 100, index = 3, count = 12)
        val work = SyncWork.rom(live)
        assertEquals("Downloading 3 of 12 · Fear Effect", SyncText.line(work))
        assertEquals(540, work.permille)
        val paused = SyncWork.rom(live.copy(state = RomRunState.PAUSED, path = null))
        assertEquals("Paused", SyncText.line(paused))
        assertNull(paused.permille)
    }

    @Test fun everyLineFitsAndTheNameIsCutFirst() {
        val rom = RomLive(RomRunState.RUNNING, path = "gba/$long.gba", op = "push", total = 10, index = 100, count = 200)
        val works = listOf(
            SyncWork.Upload(long, SyncItem.SAVE),
            SyncWork.Upload(long, SyncItem.STATE),
            SyncWork.Download(long, SyncItem.STATE),
            SyncWork.rom(rom),
            SyncWork.rom(RomLive(RomRunState.ERROR, reason = long, path = "gba/$long.gba")),
        )
        for (work in works) assertTrue(SyncText.line(work), SyncText.line(work).length <= SyncText.MAX)
        assertTrue(SyncText.line(works[1]).startsWith("Sending The Legend"))
        assertTrue(SyncText.line(works[1]).endsWith("… (save state)"))
        assertTrue(SyncText.line(works[3]).startsWith("Uploading 100 of 200 · The Legend"))
    }

    @Test fun cutNeverSplitsASurrogatePair() {
        val name = "\uD83C\uDFAE".repeat(40)
        for (pad in listOf("", "a")) {
            val line = SyncText.line(SyncWork.Upload(pad + name, SyncItem.SAVE))
            assertTrue(line.length <= SyncText.MAX)
            val beforeDots = line.substringBefore('…')
            assertTrue(!Character.isHighSurrogate(beforeDots.last()))
        }
    }

    @Test fun precedence() {
        val board = SyncBoard()
        val works = listOf(
            SyncWork.WaitingForEject,
            SyncWork.WaitingForConnection,
            SyncWork.RomCheck,
            SyncWork.rom(RomLive(RomRunState.RUNNING)),
            SyncWork.Listing,
            SyncWork.Download("c", SyncItem.STATE),
            SyncWork.Download("b", SyncItem.SAVE),
            SyncWork.Upload("a", SyncItem.STATE),
        )
        val tokens = works.map { work ->
            val token = board.begin(work)
            assertEquals(work, board.current())
            token
        }
        // Ending the winner brings back the next one down.
        for (i in tokens.indices.reversed()) {
            assertEquals(works[i], board.current())
            tokens[i].end()
        }
        assertNull(board.current())
    }

    @Test fun sourcesHaveTheirOwnLineAndTheNewestOfARankWins() {
        val board = SyncBoard()
        var changes = 0
        board.onChange = { changes++ }
        val rom = board.begin(SyncWork.RomCheck)
        assertEquals("Everything is up to date", board.line(SyncSource.CLOUD))
        assertEquals("Checking ROMs", board.line(SyncSource.ROM))
        val first = board.begin(SyncWork.Upload("one", SyncItem.SAVE))
        val second = board.begin(SyncWork.Upload("two", SyncItem.SAVE))
        assertEquals("Sending two (save)", board.line(SyncSource.CLOUD))
        second.end()
        first.update(SyncWork.Upload("one", SyncItem.STATE))
        assertEquals("Sending one (save state)", board.line(SyncSource.CLOUD))
        first.end()
        first.end()
        first.update(SyncWork.Listing)
        assertEquals("Not sent yet: press Sync Now", board.line(SyncSource.CLOUD, manualUnsent = true))
        rom.end()
        assertEquals(7, changes)
    }
}
