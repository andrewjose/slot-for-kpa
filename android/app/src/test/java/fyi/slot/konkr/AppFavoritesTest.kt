package fyi.slot.konkr

import org.junit.Assert.*
import org.junit.Test

/** Apps drawer: starred apps sort first, both groups A-Z. */
class AppFavoritesTest {
    private data class App(val label: String, val key: String)

    private fun order(apps: List<App>, stars: Set<String>) =
        AppFavorites.order(apps, stars, { it.key }, { it.label }).map { it.label }

    private val apps = listOf(
        App("Zebra", "z/.Main"), App("apple", "a/.Main"),
        App("Mango", "m/.Main"), App("Banana", "b/.Main"))

    @Test fun noStarsKeepsThePlainCaseInsensitiveOrder() {
        assertEquals(listOf("apple", "Banana", "Mango", "Zebra"), order(apps, emptySet()))
    }

    @Test fun starredAppsComeFirstAndEachGroupStaysAlphabetical() {
        assertEquals(listOf("Mango", "Zebra", "apple", "Banana"), order(apps, setOf("z/.Main", "m/.Main")))
    }

    @Test fun anUnknownStarIsIgnored() {
        assertEquals(listOf("apple", "Banana", "Mango", "Zebra"), order(apps, setOf("gone/.Main")))
    }

    @Test fun orderingIsIdempotentSoReorderingAfterAToggleIsSafe() {
        val stars = setOf("b/.Main")
        val once = AppFavorites.order(apps, stars, { it.key }, { it.label })
        val twice = AppFavorites.order(once, stars, { it.key }, { it.label })
        assertEquals(once, twice)
    }

    @Test fun twoLaunchersOfOnePackageStarOnlyTheChosenOne() {
        val two = listOf(App("Files", "f/.Main"), App("Files (docs)", "f/.Docs"))
        assertEquals(listOf("Files (docs)", "Files"), order(two, setOf("f/.Docs")))
    }

    @Test fun toggledAddsThenRemovesAndNeverMutatesItsInput() {
        val empty = emptySet<String>()
        val one = AppFavorites.toggled(empty, "a/.Main")
        assertEquals(setOf("a/.Main"), one)
        assertTrue(empty.isEmpty())
        assertEquals(empty, AppFavorites.toggled(one, "a/.Main"))
        assertEquals(setOf("a/.Main"), one)
    }
}
