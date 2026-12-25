package fyi.slot.konkr.roms

import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage
import java.util.Locale

/** What the compact Server Library's menu shows: read again each time the page is built. */
internal data class LibMenuState(
    val selected: Int,
    /** The system shown; null is All. */
    val system: String?,
    val mode: RomMode?,
    /** Rows in the list, and whether every one of them is ticked. */
    val shown: Int,
    val allShownSelected: Boolean,
    val showHidden: Boolean,
    val checking: Boolean,
    /** Something is transferring or queued. */
    val transfers: Boolean,
    val paused: Boolean,
)

/** What the menu's rows do; the menu is already closed when one runs, except for [chooseSystem] and [toggleHidden]. */
internal interface LibMenuActions {
    fun get()
    fun ignore()
    fun fetchMissing()
    fun sync()
    fun chooseSystem(nav: PageNav)
    fun selectAll()
    fun search()
    fun toggleHidden()
    fun refresh()
    fun togglePause()
    fun cancelFile()
    fun cancelAll()
}

/**
 * The pages of the compact Server Library (docs/test21-spec/SPEC.md 3): the START menu, which stands for the large
 * screen's buttons, and the system list. Pure, so ServerLibraryCompactTest reads them.
 */
internal object ServerLibraryPages {
    const val TICK_FIRST = "Tick a game first."
    const val PICK_SYSTEM = "Fetch and Sync need one system, not All."
    const val CHECKING = "Checking this device..."

    /** Why Fetch Missing and Sync can't run, short enough for one line of a note; null when they can. */
    fun systemReason(system: String?, mode: RomMode?): String? = when {
        system == null -> PICK_SYSTEM
        mode == RomMode.OFF -> "ROM Sync is off for " + system.uppercase(Locale.ROOT).take(16) + "."
        else -> null
    }

    fun menu(state: () -> LibMenuState, act: LibMenuActions) = SlotPage.menu("library-menu", "SERVER LIBRARY") {
        val s = state()
        val can = ServerLibraryModel.buttons(s.selected, s.system, s.mode)
        val tick = if (can.get) null else TICK_FIRST
        val system = systemReason(s.system, s.mode)
        // A disabled row can't be selected, so its reason is also the page's note.
        note(listOfNotNull(tick, system).joinToString("\n"))
        action("GET (" + s.selected + ")", key = "get", note = tick, enabled = can.get) { close(); act.get() }
        action("IGNORE", note = tick, enabled = can.ignore) { close(); act.ignore() }
        action("FETCH MISSING", note = system, enabled = can.fetchMissing) { close(); act.fetchMissing() }
        action("SYNC THIS SYSTEM", note = system, enabled = can.sync) { close(); act.sync() }
        nav("CHOOSE SYSTEM", value = s.system?.uppercase(Locale.ROOT) ?: "ALL") { act.chooseSystem(this) }
        action(if (s.allShownSelected) "SELECT NONE" else "SELECT ALL", key = "all", enabled = s.shown > 0) {
            close(); act.selectAll()
        }
        action("SEARCH") { close(); act.search() }
        toggle("SHOW HIDDEN", { s.showHidden }) { act.toggleHidden() }
        action("REFRESH", note = if (s.checking) CHECKING else null, enabled = !s.checking) { close(); act.refresh() }
        if (s.transfers) {
            action(if (s.paused) "RESUME" else "PAUSE", key = "pause") { close(); act.togglePause() }
            action("CANCEL THIS FILE") { close(); act.cancelFile() }
            danger("CANCEL ALL") { close(); act.cancelAll() }
        }
    }

    /** All, then each system with its count; starts on the one shown. [choose] gets the place (0 is All). */
    fun systems(systems: () -> List<LibSystem>, current: () -> String?, choose: (Int) -> Unit) =
        SlotPage.question("library-systems", "CHOOSE SYSTEM") {
            val all = systems()
            action("ALL", value = all.sumOf { it.count }.toString(), key = "all") { close(); choose(0) }
            all.forEachIndexed { i, s ->
                val key = "system:" + s.name.lowercase(Locale.ROOT)
                action(s.name.uppercase(Locale.ROOT).take(28), value = s.count.toString(), key = key) { close(); choose(i + 1) }
            }
            current()?.let { start("system:" + it.lowercase(Locale.ROOT)) }
        }
}
