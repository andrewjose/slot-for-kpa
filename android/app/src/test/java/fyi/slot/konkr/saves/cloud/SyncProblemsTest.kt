package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncProblemsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val day = ProblemLedger.DAY_MS

    private fun ledger() = ProblemLedger(java.io.File(tmp.root, "problems.tsv"))
    private fun big(item: String) = Problem(ProblemSource.STATE, item, "state over 16 MiB")

    @Test fun toldOnceAndNotAgainAfterARestart() {
        val a = ledger()
        a.update(ProblemSource.STATE, listOf(big("A"), big("B")), 1L) { false }
        assertEquals(2, a.take())
        assertEquals(0, a.take())
        val b = ledger()
        b.update(ProblemSource.STATE, listOf(big("A")), 2L) { false }
        assertEquals(0, b.take())
        assertEquals(2, b.visible().size)
    }

    @Test fun closedOnlyWhenResolved() {
        val a = ledger()
        a.update(ProblemSource.STATE, listOf(big("A")), 1L) { false }
        a.update(ProblemSource.SAVE, emptyList(), 2L) { true } // another source
        assertEquals(1, a.visible().size)
        a.update(ProblemSource.STATE, emptyList(), 3L) { true }
        assertEquals(emptyList<Problem>(), a.visible())
    }

    @Test fun retryingIsQuietUntilStillFailingAfterADay() {
        val a = ledger()
        val off = Problem(ProblemSource.SERVER, "Cloud server", "the server could not be reached", retrying = true)
        a.update(ProblemSource.SERVER, listOf(off), 0L) { false }
        assertEquals(0, a.take())
        assertTrue(a.visible().isEmpty())
        a.update(ProblemSource.SERVER, listOf(off), day) { false }
        assertEquals(1, a.take())
    }

    @Test fun whyAGameIsLeftOut() {
        assertNull(CloudLayout.whyLeftOut("FCEUmm", "Time Twist - Rekishi no Katasumi de... (English v1.1)"))
        assertNull(CloudLayout.whyLeftOut("", "An app"))
        assertTrue(CloudLayout.whyLeftOut("mGBA", "a/b")!!.contains("file name"))
        assertTrue(CloudLayout.whyLeftOut("mGBA", "x".repeat(300))!!.contains("too long"))
    }

    @Test fun reportLines() {
        val p = ProblemText.parse(ProblemSource.SAVE, "mGBA/Game.srm: Forbidden(403, no)", false)!!
        assertEquals("mGBA/Game.srm", p.item)
        assertEquals("the server refused it (403)", p.why)
        assertEquals("Zelda: Link's Awakening",
            ProblemText.parse(ProblemSource.STATE, "Zelda: Link's Awakening: neither state goes with this device's save", false)!!.item)
        assertNull(ProblemText.parse(ProblemSource.STATE, "G: the sleeping game's state is left for the eject (PUSH)", false))
        assertTrue(ProblemText.parse(ProblemSource.STATE, "G: the state changed during the sync", false)!!.retrying)
    }
}
