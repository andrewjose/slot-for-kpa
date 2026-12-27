package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.FolderSurvey
import fyi.slot.konkr.saves.SaveStore
import fyi.slot.konkr.saves.testutil.MemorySaveStore
import fyi.slot.konkr.saves.testutil.testGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StatesSurveyTest {
    private val game = testGame("Zelda.gba", "mGBA")

    private fun listed(vararg entries: SaveStore.Entry, replace: Boolean = false, change: Boolean = false): ListedStates {
        val store = object : SaveStore by MemorySaveStore() {
            override fun list(dir: String) = entries.toList()
        }
        val folder = FolderSurvey.take(store, setOf(game.core)) { true }
        return ListedStates({ folder }, { "place" }, { replace }, { change })
    }

    private fun entry(name: String, size: Long = 5) = SaveStore.Entry(name, false, size, 7)

    @Test fun theEjectStateAsTheListingShowsIt() {
        val name = StateLayout.fileName(game.saveStem)
        assertEquals(Surveyed.Absent, listed().eject(game))
        assertEquals(Surveyed.File(LocalStateStat(5, 7)), listed(entry(name)).eject(game))
        assertNull(listed(entry(name, size = 0)).eject(game))
        assertNull(listed(entry(name), replace = true).eject(game))
        assertNull(ListedStates({ null }, { "place" }, { false }, { false }).eject(game))
    }

    @Test fun noSlotsOnlyWhenAllTenAreSurelyNotThere() {
        assertEquals("place", listed().noSlotsAt(game))
        assertEquals("place", listed(entry(StateLayout.fileName(game.saveStem))).noSlotsAt(game))
        assertNull(listed(entry(game.saveStem + ".state3")).noSlotsAt(game))
        assertNull(listed(entry(game.saveStem + ".state9", size = 0)).noSlotsAt(game)) // nine absent, one unknown
        assertNull(listed(change = true).noSlotsAt(game))
        assertNull(ListedStates({ null }, { "place" }, { false }, { false }).noSlotsAt(game))
    }
}
