package fyi.slot.konkr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ST10: a state is only paired with a save when both reached their folders. */
class RetroArchExportResultTest {
    @Test fun bothCopiesAreNeeded() {
        assertTrue(RetroArchStorage.ExportResult().stateWritten(true))
        assertFalse(RetroArchStorage.ExportResult().stateWritten(false))
        assertFalse(RetroArchStorage.ExportResult(saveCopied = false).stateWritten(true))
        assertFalse(RetroArchStorage.ExportResult(stateCopied = false).stateWritten(true))
    }
}
