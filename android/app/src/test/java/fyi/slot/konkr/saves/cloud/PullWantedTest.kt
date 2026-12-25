package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.testutil.testGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PullWantedTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = 1_800_000_000_000L
    private fun file() = File(tmp.newFolder(), "pull-wanted.tsv")
    private fun wanted(f: File?) = PullWanted(f) { now }

    @Test fun roundTripLowerCaseAndOneEntryPerFile() {
        val f = file()
        wanted(f).add("gba", "gba/sub/Game.GBA")
        now += 5
        wanted(f).add("GBA", "game.gba")
        assertEquals(listOf(PullWanted.Entry("GBA", "game.gba", now)), wanted(f).entries())
    }

    @Test fun twoInstancesDoNotUndoEachOther() {
        val f = file()
        val a = wanted(f)
        val b = wanted(f)
        a.add("GBA", "one.gba")
        b.add("GBA", "two.gba")
        a.add("GBA", "three.gba")
        assertEquals(3, b.entries().size)
    }

    @Test fun damagedLinesAndBadNames() {
        val f = file()
        f.writeText("#slot-pull-wanted 1\nnope\nGBA\tx.gba\tlater\n\ty\t1\nGBA\tgood.gba\t7\r\n")
        assertEquals(listOf(PullWanted.Entry("GBA", "good.gba", 7)), wanted(f).entries())
        wanted(f).add("GBA", "bad\tname")
        wanted(f).add("", "x.gba")
        assertEquals(1, wanted(f).entries().size)
    }

    @Test fun matchesByShelfAndNameWithGbAndGbcAsOne() {
        val w = wanted(null)
        w.add("gb", "Cart.gb")
        w.add("GBA", "Other.gba")
        val gbc = testGame("cart.gb", "Gambatte", platform = "GBC")
        val wrongShelf = testGame("Other.gba", "mGBA", platform = "GB")
        val m = w.match(listOf(gbc, wrongShelf))
        assertEquals(listOf(listOf(gbc)), m.map { it.games })
    }

    @Test fun aDiscSetMatchesAnyOfItsDiscs() {
        val w = wanted(null)
        w.add("psx", "Game (Disc 2).chd")
        val set = testGame("Game.m3u", "PCSX-ReARMed", platform = "PSX")
        assertTrue(w.match(listOf(set)).isEmpty())
        val m = w.match(listOf(set)) { listOf("Game (Disc 1).chd", "Game (Disc 2).chd") }
        assertEquals(listOf(listOf(set)), m.map { it.games })
    }

    @Test fun unmatchedEntriesExpireAfterSevenDaysMatchedOnesStay() {
        val f = file()
        val w = wanted(f)
        w.add("GBA", "here.gba")
        w.add("GBA", "gone.gba")
        val here = testGame("here.gba", "mGBA")
        now += PullWanted.KEEP_MS - 1
        w.match(listOf(here))
        assertEquals(2, w.entries().size)
        now += 1
        assertEquals(1, w.match(listOf(here)).size)
        assertEquals(listOf("here.gba"), w.entries().map { it.fileName })
    }

    @Test fun anEntrySlotCanNotFinishIsNotCountedAndGivenUpAfterSevenDays() {
        val w = wanted(null)
        w.add("GBA", "parked.gba")
        w.add("GBA", "soon.gba")
        w.add("GBA", "unknown.gba")
        val games = listOf("parked", "soon", "unknown").map { testGame("$it.gba", "mGBA") }
        val report = PullMissingReport()
        report.open[StateId("mGBA", "parked")] = WantedOpen("parked", "its sync is paused", soon = false)
        report.open[StateId("mGBA", "soon")] = WantedOpen("soon", "a game is running", soon = true)
        now += PullWanted.KEEP_MS - 1
        var matches = w.match(games)
        assertTrue(w.settle(matches, report).isEmpty())
        assertEquals(2, w.openSoon(matches, w.entries().toSet(), report)) // "unknown" counts
        now += 1
        matches = w.match(games)
        assertEquals(listOf("parked.gba"), w.settle(matches, report).map { it.fileName })
        assertEquals(listOf("soon.gba", "unknown.gba"), w.entries().map { it.fileName }.sorted())
    }

    @Test fun settleDropsOnlyEntriesWhoseGamesAreAllSettled() {
        val w = wanted(null)
        w.add("GBA", "a.gba")
        w.add("GBA", "b.gba")
        val a = testGame("a.gba", "mGBA")
        val b = testGame("b.gba", "mGBA")
        val matches = w.match(listOf(a, b))
        val report = PullMissingReport()
        report.settled.add(a)
        w.settle(matches, report)
        assertEquals(listOf("b.gba"), w.entries().map { it.fileName })
    }

    @Test fun anEntryAddedAgainAfterTheMatchSurvivesRemove() {
        val w = wanted(null)
        w.add("GBA", "a.gba")
        val old = w.entries()
        now += 10
        w.add("GBA", "a.gba")
        w.remove(old)
        assertEquals(1, w.entries().size)
    }
}
