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
}
