package fyi.slot.konkr.saves

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SaveHomesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val table get() = File(tmp.root, "Saves/SaveHomes.tsv")
    private val homes by lazy { SaveHomes(tmp.root) { it.substringAfter('#') } }
    private val a = "tree1#gba"
    private val b = "tree2#gba2"

    private fun find(own: String?, vararg others: String, holds: (String) -> Boolean = { false }) =
        homes.find("mGBA", "Game", own, others.toList(), holds)

    private fun print(core: String, name: String, root: String, at: Long) =
        File(tmp.root, "FolderSync/$core/$name.seen").apply { parentFile!!.mkdirs(); writeText("$root\nsha"); setLastModified(at) }

    @Test fun oneFolderIsTheHomeAndNothingIsLookedAt() {
        val boom: (String) -> Boolean = { throw AssertionError() }
        homes.keep("mGBA", "Game", b)
        assertEquals(a, homes.find("mGBA", "Game", a, listOf(a), boom))
        assertEquals(b, homes.find("mGBA", "Game", null, listOf(b), boom))
        assertNull(homes.find("mGBA", "Game", null, emptyList(), boom))
    }

    @Test fun theRowWinsForEveryCopyAndEveryCoreOfTheFamily() {
        homes.keep("gpSP", "Game", b)
        print("mGBA", "Game.srm", a, 1_000)
        assertEquals(b, find(a, b) { it == a })
        assertEquals(b, find(b, a))
        assertEquals(b, homes.find("Gambatte", "GAME", a, listOf(b)) { false })
        // Another name or family has its own.
        assertEquals(a, homes.find("mGBA", "Other", a, listOf(b)) { false })
        assertEquals(a, homes.find("FCEUmm", "Game", a, listOf(b)) { false })
        homes.keep("mGBA", "Game", a)
        assertEquals(1, table.readLines().size)
        assertEquals(a, find(b, a))
    }

    @Test fun withoutARowTheNewestPrintThenTheOnlyHolderThenTheOwnFolder() {
        assertEquals(b, find(b, a) { true })
        assertEquals(a, find(b, a) { it == a })
        assertEquals("a folder that can't be read says nothing", b, find(b, a) { throw IOException() })
        print("mGBA", "Game.state.auto", a, 9_000)
        assertEquals("the state's, for a game whose save leaves no print", a, find(b, a) { it == b })
        print("mGBA", "Game.srm", a, 1_000)
        print("gpSP", "Game.srm", b, 2_000)
        assertEquals(b, find(a, b) { it == a })
        assertFalse("looking writes nothing", table.exists())
    }

    @Test fun aHomeThatIsGoneIsSettledAnew() {
        homes.keep("mGBA", "Game", "tree3#sd")
        assertNull(homes.stored("mGBA", "Game", listOf(a, b)))
        assertEquals(b, find(a, b) { it == b })
        print("mGBA", "Game.srm", "tree3#sd", 1_000)
        assertEquals(a, find(a, b))
    }

    @Test fun twoAddressesOfOneFolderAreTheSameHome() {
        val again = "tree9#gba"
        homes.keep("mGBA", "Game", a)
        assertEquals(again, find(again, b))
        assertEquals(a, find(again, a))
    }

    @Test fun itIsAskedOnlyWhenAnotherFolderHasADifferentSave() {
        fun side(root: String, sha: String) = SaveHomes.Side(root, sha, 1L)
        val mine = SaveHomes.Side(a, "own", 2L, own = true)
        assertTrue(homes.choices(a, null, listOf(side(a, "x"), side(b, "x"))).size < 2)
        assertTrue(homes.choices(a, mine, listOf(side(a, "x"))).size < 2)
        assertEquals(listOf(side(a, "x"), side(b, "y")), homes.choices(a, mine, listOf(side(b, "y"), side(a, "x"))))
        // The home has none yet: slot.'s own copy stands for it.
        assertEquals(listOf(mine, side(b, "y")), homes.choices(a, mine, listOf(side(b, "y"))))
        assertTrue(homes.choices(a, mine, listOf(side(b, "own"))).size < 2)
        assertEquals(listOf(side(b, "y")), homes.choices(a, null, listOf(side(b, "y"))))
    }

    @Test fun aCleanedUpNameForgetsWhatWasSeen() {
        val gone = listOf(print("mGBA", "Game.srm", a, 1), print("gpSP", "Game.rtc", a, 1), print("mGBA", "Game.state.auto.slot", "", 1))
        val stays = print("mGBA", "Game [1a2b3c4d].srm", a, 1)
        homes.forgetSeen("mGBA", "Game")
        assertTrue(gone.none { it.exists() } && stays.exists())
    }
}
