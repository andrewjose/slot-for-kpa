package fyi.slot.konkr

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The APPS shelf's list: which marked apps, in what order, and the file apps.rs reads. */
class AppShelfTest {
    private fun app(label: String, component: String) = AppShelf.Launchable(component, label)

    private val installed = listOf(app("zeta", "z/z.Main"), app("Alpha", "a/a.Main"), app("beta", "b/b.Main"))

    @Test fun onlyMarkedInstalledAppsAreChosenSortedByName() {
        val chosen = AppShelf.choose(setOf("z/z.Main", "a/a.Main", "gone/gone.Main"), installed)
        assertEquals(listOf("Alpha", "zeta"), chosen.map { it.label })
        assertTrue(AppShelf.choose(emptySet(), installed).isEmpty())
    }

    @Test fun anIconNameIsAPlainFileNamePerComponent() {
        val one = AppShelf.iconName("a.b/a.b.Main")
        assertTrue(one, one.matches(Regex("[0-9a-f]{40}\\.png")))
        assertEquals(one, AppShelf.iconName("a.b/a.b.Main"))
        assertNotEquals(one, AppShelf.iconName("a.b/a.b.Other"))
    }

    @Test fun theListIsTheShapeTheRendererReads() {
        val text = AppShelf.json(listOf(AppShelf.Row("a/a.Main", "A \"quoted\" name", "/icons/a.png")))
        val row = JSONArray(text).getJSONObject(0)
        assertEquals("a/a.Main", row.getString("component"))
        assertEquals("A \"quoted\" name", row.getString("label"))
        assertEquals("/icons/a.png", row.getString("icon"))
        assertEquals("[]", AppShelf.json(emptyList()))
    }

    @Test fun aFileIsRewrittenOnlyWhenItsBytesDiffer() {
        val dir = Files.createTempDirectory("app-shelf").toFile()
        try {
            val file = File(dir, AppShelf.FILE)
            assertTrue(AppShelf.writeIfChanged(file, "[]".toByteArray()))
            assertFalse(AppShelf.writeIfChanged(file, "[]".toByteArray()))
            assertTrue(AppShelf.writeIfChanged(file, "[ ]".toByteArray()))
            assertEquals("[ ]", file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun theFooterClosesUpThenDropsTheArrowsThenShrinks() {
        val widths = listOf(100, 80, 80, 80, 90)
        assertEquals(AppShelf.LegendFit(false, 30, 1f), AppShelf.fitLegend(widths, 30, 10, 600))
        assertEquals(AppShelf.LegendFit(false, 10, 1f), AppShelf.fitLegend(widths, 30, 10, 500))
        assertEquals(AppShelf.LegendFit(true, 30, 1f), AppShelf.fitLegend(widths, 30, 10, 420))
        assertEquals(AppShelf.LegendFit(true, 10, 1f), AppShelf.fitLegend(widths, 30, 10, 370))
        val shrunk = AppShelf.fitLegend(widths, 30, 10, 300)
        assertTrue(shrunk.dropFirst)
        assertEquals(270f / 330f, shrunk.scale, 0.0001f)
    }
}
