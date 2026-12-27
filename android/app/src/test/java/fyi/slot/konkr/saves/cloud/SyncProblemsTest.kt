package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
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

    @Test fun aCancelledRomTransferIsNoFailure() {
        assertNull(ProblemRules.romFailed("gba/A.gba", "Cancelled", false))
        assertEquals("ROM transfer failed: disk full", ProblemRules.romFailed("gba/A.gba", "disk full", false)!!.why)
    }

    @Test fun entriesOfADeletedOrPausedGameAreClosed() {
        fun game(name: String) = LibraryGame("content://roms/$name.gba", "$name.gba", "gba", "GBA", "mGBA", name)
        val a = ledger()
        val found = listOf(
            big("Kept"), big("Deleted"), big("Paused"), big("Sync"), big("mGBA"),
            big("mGBA/Kept.srm"), big("mGBA/Deleted.srm"),
        )
        a.update(ProblemSource.STATE, found, 1L) { false }
        a.close(setOf(ProblemSource.STATE), 2L, ProblemRules.gone(emptyList()) { false }) // library not read
        assertEquals(found.size, a.visible().size)
        a.close(setOf(ProblemSource.STATE), 3L, ProblemRules.gone(listOf(game("Kept"), game("Paused"))) { it.title == "Paused" })
        assertEquals(listOf("Kept", "Sync", "mGBA", "mGBA/Kept.srm"), a.visible().map { it.item })
        assertEquals(4, ledger().visible().size)
    }

    @Test fun anotherAccountStartsWithAnEmptyList() {
        val a = ledger()
        a.update(ProblemSource.STATE, listOf(big("A")), 1L) { false }
        a.clear()
        assertTrue(a.visible().isEmpty())
        assertTrue(ledger().visible().isEmpty())
    }

    @Test fun downloadedGamesThatAreNotFailing() {
        for (why in listOf("its sync is paused", "Share GBA Saves is on", "its save waits for your choice at the launch"))
            assertNull(ProblemRules.wanted("G", why, false))
        for (why in listOf("another device has not sent its state yet", "the cloud state has no description yet"))
            assertTrue(ProblemRules.wanted("G", why, false)!!.retrying)
        assertTrue(!ProblemRules.wanted("G", "its save folder can't be opened", false)!!.retrying)
    }

    @Test fun statesLeftAloneOnPurposeAreNotListed() {
        for (why in listOf(
            "the cloud state goes with another save",
            "it is not known which save this device's state goes with; the next eject sends a new one",
            "neither state goes with this device's save",
            "this device's state may be older than its save",
        )) assertNull(why, ProblemText.parse(ProblemSource.STATE, "G: $why", false))
    }

    @Test fun aStateBehindAnUnfinishedOneIsListedAtOnce() {
        val p = ProblemText.parse(ProblemSource.STATE,
            "G: the cloud state was never finished by its device; this device's state is not uploaded", false)!!
        assertEquals("G", p.item)
        assertTrue(!p.retrying)
        val a = ledger()
        a.update(ProblemSource.STATE, listOf(p), 1L) { false }
        assertEquals(1, a.visible().size)
        assertEquals(1, a.take())
        for (why in listOf("the cloud state is being written or has no description",
            "the cloud state changed during the sync (its description arrived)"))
            assertTrue(why, ProblemText.parse(ProblemSource.STATE, "G: $why", false)!!.retrying)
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
            ProblemText.parse(ProblemSource.STATE, "Zelda: Link's Awakening: state over 16 MiB", false)!!.item)
        assertNull(ProblemText.parse(ProblemSource.STATE, "G: the sleeping game's state is left for the eject (PUSH)", false))
        assertTrue(ProblemText.parse(ProblemSource.STATE, "G: the state changed during the sync", false)!!.retrying)
    }
}
