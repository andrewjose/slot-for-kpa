package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CloudKnownTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = File(tmp.newFolder(), "known.tsv")

    @Test fun roundTripAndNoCase() {
        val f = file()
        val known = CloudKnown(f)
        known.add("mGBA", "Game [1a2b]")
        known.add("Snes9x", "Other")
        val again = CloudKnown(f)
        assertTrue(again.contains("mGBA", "game [1A2B]"))
        assertTrue(again.contains("Snes9x", "Other"))
        assertFalse(again.contains("mGBA", "Other"))
    }

    @Test fun damagedLinesAreSkipped() {
        val f = file()
        f.writeText("#slot-cloud-known 1\ngarbage\nmGBA\ta\tb\n\tx\nmGBA\t\nmGBA\tgood\r\n")
        val known = CloudKnown(f)
        assertTrue(known.contains("mGBA", "good"))
        assertFalse(known.contains("mGBA", "a"))
    }

    @Test fun aListingReplacesOneCoreOnly() {
        val f = file()
        val known = CloudKnown(f)
        known.add("mGBA", "old")
        known.add("Snes9x", "kept")
        known.replaceCore("mGBA", listOf("New"))
        val again = CloudKnown(f)
        assertFalse(again.contains("mGBA", "old"))
        assertTrue(again.contains("mGBA", "new"))
        assertTrue(again.contains("Snes9x", "kept"))
        again.replaceCore("mGBA", emptyList())
        assertFalse(CloudKnown(f).contains("mGBA", "new"))
    }

    @Test fun removeAndClearAll() {
        val f = file()
        val known = CloudKnown(f)
        known.add("mGBA", "a")
        known.add("mGBA", "b")
        known.remove("mGBA", "A")
        known.remove("mGBA", "never")
        assertFalse(CloudKnown(f).contains("mGBA", "a"))
        assertTrue(CloudKnown(f).contains("mGBA", "b"))
        known.clearAll()
        assertFalse(CloudKnown(f).contains("mGBA", "b"))
    }

    @Test fun namesThatCannotBeStoredAreLeftOut() {
        val known = CloudKnown(null)
        known.add("mGBA", "a\tb")
        known.add("", "x")
        assertEquals(false, known.contains("mGBA", "a\tb") || known.contains("", "x"))
    }
}
