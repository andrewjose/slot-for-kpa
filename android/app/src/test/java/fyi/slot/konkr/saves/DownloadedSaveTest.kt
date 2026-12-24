package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadedSaveTest {
    private val home = HashMap<String, String>()
    private fun source(vararg files: Pair<String, String>): (String) -> ByteArray? = { ext -> files.toMap()[ext]?.toByteArray() }

    private fun bring(marked: String?, vararg sources: (String) -> ByteArray?, extras: Set<String> = emptySet(), fails: String? = null) =
        DownloadedSave.bring(listOf("srm", "rtc", "nv"), extras, { it?.decodeToString() == marked },
            home = { home[it]?.toByteArray() }, sources = sources.toList(),
            write = { ext, bytes -> (ext != fails).also { if (it) home[ext] = bytes.decodeToString() } })

    @Test fun theDownloadedSaveFollowsItsGameToTheOtherFolder() {
        assertTrue(bring("new", source("srm" to "older"), source("srm" to "new", "rtc" to "clock")))
        assertEquals(mapOf("srm" to "new", "rtc" to "clock"), home)
    }

    @Test fun whatIsInTheFolderStays() {
        home["srm"] = "played elsewhere"
        assertFalse(bring("new", source("srm" to "new")))
        assertEquals(mapOf("srm" to "played elsewhere"), home)
    }

    @Test fun onlyTheVerySaveThatWasDownloaded() {
        assertFalse(bring("new", source("srm" to "older"), source()))
        assertTrue(home.isEmpty())
    }

    @Test fun aGameThatOnlyHasAnExtraFile() {
        assertFalse(bring(null, source("srm" to "x", "nv" to "card"), extras = setOf("nv")))
        assertTrue(bring(null, source("nv" to "card"), extras = setOf("nv")))
        assertEquals(mapOf("nv" to "card"), home)
        home["nv"] = "another"
        assertFalse(bring(null, source("nv" to "card"), extras = setOf("nv")))
    }

    @Test fun theSaveIsWrittenLastSoAHalfDoneOneIsDoneAgain() {
        assertFalse(bring("new", source("srm" to "new", "nv" to "card"), fails = "nv"))
        assertFalse("srm" in home)
        assertTrue(bring("new", source("srm" to "new", "nv" to "card")))
    }
}
