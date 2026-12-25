package fyi.slot.konkr.roms

import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.RowKind
import fyi.slot.konkr.ui.SlotPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Server Library on a square screen (docs/test21-spec/SPEC.md 3): the layout rule, the menu and the system list. */
class ServerLibraryCompactTest {
    private val done = ArrayList<String>()

    private val nav = object : PageNav {
        override fun open(page: SlotPage) { done.add("open " + page.id) }
        override fun replace(page: SlotPage) {}
        override fun back() { done.add("back") }
        override fun close() { done.add("close") }
        override fun update() {}
        override var busy = false
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {}
        override fun isCurrent(page: SlotPage) = true
    }

    private val actions = object : LibMenuActions {
        override fun get() { done.add("get") }
        override fun ignore() { done.add("ignore") }
        override fun fetchMissing() { done.add("fetch") }
        override fun sync() { done.add("sync") }
        override fun chooseSystem(nav: PageNav) { done.add("choose") }
        override fun selectAll() { done.add("all") }
        override fun search() { done.add("search") }
        override fun toggleHidden() { done.add("hidden") }
        override fun refresh() { done.add("refresh") }
        override fun togglePause() { done.add("pause") }
        override fun cancelFile() { done.add("cancel file") }
        override fun cancelAll() { done.add("cancel all") }
    }

    private fun state(
        selected: Int = 0, system: String? = "gba", mode: RomMode? = RomMode.ON_DEMAND, shown: Int = 3,
        allShownSelected: Boolean = false, checking: Boolean = false, transfers: Boolean = false, paused: Boolean = false,
    ) = LibMenuState(selected, system, mode, shown, allShownSelected, false, checking, transfers, paused)

    private fun menu(s: LibMenuState) = ServerLibraryPages.menu({ s }, actions).content()
    private fun PageContent.row(key: String) = rows.first { it.key == key }

    @Test
    fun squareAndTallerScreensAreCompact() {
        assertTrue(ServerLibraryLayout.compact(720, 720))
        assertTrue(ServerLibraryLayout.compact(640, 960))
        assertFalse(ServerLibraryLayout.compact(960, 640))
        assertFalse(ServerLibraryLayout.compact(1240, 1080))
        assertFalse(ServerLibraryLayout.compact(1920, 1080))
    }

    @Test
    fun steppingSystemsWrapsPastAll() {
        val names = listOf("gba", "snes")
        assertEquals(1, ServerLibraryLayout.step(names, null, 1))
        assertEquals(2, ServerLibraryLayout.step(names, null, -1))
        assertEquals(0, ServerLibraryLayout.step(names, "snes", 1))
        assertEquals(0, ServerLibraryLayout.step(names, "GBA", -1))
        // a system that is gone counts as All
        assertEquals(1, ServerLibraryLayout.step(names, "nes", 1))
        assertEquals(0, ServerLibraryLayout.step(emptyList(), null, 1))
        assertEquals("< ALL (5) >", ServerLibraryLayout.systemBar(null, 5))
        assertEquals("< GBA (123) >", ServerLibraryLayout.systemBar("gba", 123))
    }

    @Test
    fun nothingTicked() {
        val page = menu(state())
        assertEquals("GET (0)", page.row("get").label)
        assertFalse(page.row("get").selectable)
        assertEquals(ServerLibraryPages.TICK_FIRST, page.row("get").note)
        assertFalse(page.row("IGNORE").selectable)
        assertTrue(page.row("FETCH MISSING").selectable)
        assertTrue(page.row("SYNC THIS SYSTEM").selectable)
        assertEquals(ServerLibraryPages.TICK_FIRST, page.note)
    }

    @Test
    fun allSelected() {
        val page = menu(state(selected = 2, system = null, mode = null, allShownSelected = true))
        assertEquals("GET (2)", page.row("get").label)
        assertTrue(page.row("get").selectable)
        assertFalse(page.row("FETCH MISSING").selectable)
        assertFalse(page.row("SYNC THIS SYSTEM").selectable)
        assertEquals(ServerLibraryPages.PICK_SYSTEM, page.row("SYNC THIS SYSTEM").note)
        assertEquals("ALL", page.row("CHOOSE SYSTEM").value)
        assertEquals("SELECT NONE", page.row("all").label)
    }

    @Test
    fun systemOff() {
        val page = menu(state(selected = 1, mode = RomMode.OFF))
        assertTrue(page.row("get").selectable)
        assertFalse(page.row("FETCH MISSING").selectable)
        assertEquals("ROM Sync is off for GBA.", page.row("FETCH MISSING").note)
        assertEquals("ROM Sync is off for GBA.", page.note)
    }

    @Test
    fun transferRowsOnlyWhileActiveAndCancelAllIsDanger() {
        assertNull(menu(state()).rows.firstOrNull { it.key == "pause" })
        val page = menu(state(transfers = true, paused = true))
        assertEquals("RESUME", page.row("pause").label)
        assertEquals(RowKind.DANGER, page.row("CANCEL ALL").kind)
        page.row("CANCEL THIS FILE").press(nav)
        assertEquals(listOf("close", "cancel file"), done)
    }

    @Test
    fun rowsCloseTheMenuThenAct() {
        val page = menu(state(selected = 1))
        page.row("get").press(nav)
        page.row("SYNC THIS SYSTEM").press(nav)
        assertEquals(listOf("close", "get", "close", "sync"), done)
        done.clear()
        page.row("CHOOSE SYSTEM").press(nav)
        page.row("SHOW HIDDEN").press(nav)
        assertEquals(listOf("choose", "hidden"), done)
    }

    @Test
    fun everyStateKeepsTheHouseRules() {
        for (selected in listOf(0, 4)) for (system in listOf(null, "gba", "a-very-long-system-folder-name"))
            for (mode in listOf(RomMode.OFF, RomMode.AUTO)) for (busy in listOf(false, true)) {
                val s = state(selected = selected, system = system, mode = mode, checking = busy, transfers = busy)
                assertEquals(emptyList<String>(), menu(s).faults())
            }
    }

    @Test
    fun systemListStartsOnTheShownSystem() {
        var chosen = -1
        val systems = listOf(LibSystem("gba", 2), LibSystem("snes", 3))
        val page = ServerLibraryPages.systems({ systems }, { "SNES" }) { chosen = it }.content()
        assertEquals(listOf("ALL", "GBA", "SNES"), page.rows.map { it.label })
        assertEquals("5", page.row("all").value)
        assertEquals("system:snes", page.start)
        assertEquals(emptyList<String>(), page.faults())
        page.row("system:snes").press(nav)
        assertEquals(2, chosen)
    }
}
