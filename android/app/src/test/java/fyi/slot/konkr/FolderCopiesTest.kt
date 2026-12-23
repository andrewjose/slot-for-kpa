package fyi.slot.konkr

import fyi.slot.konkr.FolderCopies.StateUse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** An auto-state whose copy to the states folder failed, or never ran, is not rolled back by the folder's older one. */
class FolderCopiesTest {
    @Test fun theOlderFolderStateDoesNotWin() {
        assertEquals(StateUse.OWN, FolderCopies.stateUse(same = false, unchanged = true, readable = true))
    }

    @Test fun halfAStateIsNoState() {
        assertEquals(StateUse.OWN, FolderCopies.stateUse(same = false, unchanged = false, readable = false))
    }

    @Test fun twoNewStatesAsk() {
        assertEquals(StateUse.ASK, FolderCopies.stateUse(same = false, unchanged = false, readable = true))
    }

    @Test fun aStateThatArrivedIsTheFolders() {
        for (unchanged in listOf(true, false)) {
            assertEquals(StateUse.FOLDER, FolderCopies.stateUse(same = true, unchanged = unchanged, readable = true))
        }
    }

    @Test fun theFoldersSaveIsAskedAboutWhenSlotsStateMayResume() {
        assertTrue(FolderCopies.bringsItsSave(StateUse.FOLDER) { true })
        assertFalse(FolderCopies.bringsItsSave(StateUse.FOLDER) { false })
        // RESUME WHERE YOU LEFT OFF, or a folder state that is only half there: the folder's save must be kept beside.
        assertFalse(FolderCopies.bringsItsSave(StateUse.ASK) { true })
        assertFalse(FolderCopies.bringsItsSave(StateUse.OWN) { true })
    }

    @Test fun onlyAFileWrittenAfterThePrintIsNotCopied() {
        val dir = Files.createTempDirectory("slot-copies").toFile()
        try {
            val own = File(dir, "own")
            val print = File(dir, "print")
            assertFalse(FolderCopies.writtenSince(own, print))
            own.writeText("a"); own.setLastModified(5_000L)
            assertFalse("never seen: the old rules apply", FolderCopies.writtenSince(own, print))
            print.writeText("b"); print.setLastModified(5_000L)
            assertFalse(FolderCopies.writtenSince(own, print))
            print.setLastModified(4_000L)
            assertTrue(FolderCopies.writtenSince(own, print))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun withPrint(name: String = "Game.srm", test: (own: File, print: File, seen: (String?) -> Unit) -> Unit) {
        val dir = Files.createTempDirectory("slot-copies").toFile()
        try {
            val own = File(dir, name).apply { writeText("first"); setLastModified(9_000_000L) }
            val print = File(dir, "Game.seen")
            test(own, print) { mark -> print.writeText(FolderCopies.print("tree", "00", mark)) }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aClockThatWasSetBackHidesNothing() = withPrint { own, print, seen ->
        seen(FolderCopies.mark(own))
        assertFalse(FolderCopies.writtenSince(own, print))
        own.writeText("later"); own.setLastModified(1_000_000L)
        assertTrue(FolderCopies.writtenSince(own, print))
        // Copied, still with the old clock.
        seen(FolderCopies.mark(own))
        assertFalse(FolderCopies.writtenSince(own, print))
    }

    @Test fun aFileWrittenDuringTheCopyOfTheOneBeforeIsNotCopied() = withPrint { own, print, seen ->
        val copied = FolderCopies.mark(own)
        own.writeText("second"); own.setLastModified(9_000_500L)
        seen(copied) // the print itself is newer than both
        assertTrue(print.lastModified() > own.lastModified())
        assertTrue(FolderCopies.writtenSince(own, print))
    }

    @Test fun slotsOwnThatThePlayerKeptWaitsForItsCopy() = withPrint { own, print, seen ->
        seen(FolderCopies.KEPT)
        assertTrue(FolderCopies.kept(print))
        assertTrue(FolderCopies.writtenSince(own, print))
        seen(FolderCopies.mark(own))
        assertFalse(FolderCopies.kept(print))
        assertFalse(FolderCopies.writtenSince(own, print))
    }

    @Test fun aSaveThatWasCutOffIsOnlyTheBeginningOfSlots() {
        val own = ByteArray(8192) { (it % 251).toByte() }
        assertTrue(FolderCopies.cutOff(ByteArray(0), null))
        assertTrue(FolderCopies.cutOff(own.copyOf(4096), null, own))
        assertFalse(FolderCopies.cutOff(own.copyOf(), own))
        assertFalse(FolderCopies.cutOff(own.copyOf(4096).also { it[7] = 0 }, own))
        assertFalse("a longer one is another save", FolderCopies.cutOff(own, own.copyOf(4096)))
        assertFalse(FolderCopies.cutOff(own.copyOf(4096), null))
    }

    @Test fun aNewStateGenerationIsNewer() = withPrint("id.mgba.gen-5.retroarch-export.state.auto") { own, print, seen ->
        seen(FolderCopies.mark(File(own.parentFile, "id.mgba.retroarch-export.state.auto")))
        assertTrue(FolderCopies.writtenSince(own, print))
    }

    @Test fun goingBackToThePlainStateIsNot() = withPrint("id.mgba.retroarch-export.state.auto") { own, print, seen ->
        seen(FolderCopies.mark(File(own.parentFile, "id.mgba.gen-5.retroarch-export.state.auto")))
        assertFalse(FolderCopies.writtenSince(own, print))
    }

    @Test fun aPrintWithoutTheMarkGoesByTheTime() = withPrint { own, print, seen ->
        seen(null)
        assertFalse(FolderCopies.writtenSince(own, print))
        print.setLastModified(8_000_000L)
        assertTrue(FolderCopies.writtenSince(own, print))
    }
}
