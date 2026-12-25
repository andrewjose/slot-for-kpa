package fyi.slot.konkr.roms

import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage
import java.net.URLDecoder

/** One copy in the list. [problem]: why it can't be deleted, or null. */
internal class RomDeleteChoice(val cart: RomDeleteCart, val files: Int, val bytes: Long, val shown: Boolean, val problem: String? = null)

/** The copies of a game and which of them are ticked: none at the start. */
internal class RomDeleteTicks(val title: String, val items: List<RomDeleteChoice>) {
    private val ticked = BooleanArray(items.size)

    val count: Int get() = ticked.count { it }
    val chosen: List<RomDeleteCart> get() = items.filterIndexed { i, _ -> ticked[i] }.map { it.cart }
    val possible: Int get() = items.count { it.problem == null }

    fun isTicked(i: Int): Boolean = ticked[i]

    fun flip(i: Int) {
        if (items[i].problem == null) ticked[i] = !ticked[i]
    }

    fun flipAll() {
        val on = count < possible
        for (i in items.indices) ticked[i] = on && items[i].problem == null
    }
}

/** What the last question says. */
internal class RomDeleteAsk(
    val title: String,
    val files: Int,
    val bytes: Long,
    /** The folders of the chosen copies. */
    val folders: List<String>,
    /** How many copies this device has, the chosen ones included. */
    val copies: Int,
    /** The folder of a copy that stays, or null when none is known to. */
    val stays: String?,
    /** The chosen ones include the cart on the shelf. */
    val shown: Boolean,
    val server: RomServerCopy,
    val unsent: Boolean,
)

/** The pages of "delete a game from this device" (SPEC 2.4). Cancel is first on every one. */
internal object RomDeletePages {
    const val TITLE = "DELETE FROM THIS DEVICE?"
    const val LOOKING = "Looking for its files..."
    const val CHECKING = "Checking the server..."
    const val DELETING = "Deleting..."
    const val DONE = "Deleted. Saves are kept."
    const val FAILED = "Something went wrong. Nothing was deleted."
    const val NOT_IN_LIBRARY = "The library is being read. Try again in a moment."
    const val PLAYING = "A game is running. Close it first."
    const val READ_ONLY = "slot. may only read this ROM folder. Choose it again in Library > ROM Folder."
    const val TICK_FIRST = "Tick the copies to delete. DELETE is off until one is ticked."

    fun failed(left: Int, of: Int): String = "$left of $of files could not be deleted."

    /** "ROMs/nes" or "SD card, nes" for a file's address. */
    fun folderText(uri: String): String {
        val raw = uri.substringAfter("/document/", uri)
        val id = try { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") } catch (e: IllegalArgumentException) { raw }
        val volume = id.substringBefore(':', "primary")
        val path = id.substringAfter(':').substringBeforeLast('/', "")
        val card = volume != "primary"
        return when {
            path.isEmpty() -> if (card) "SD card" else "Internal storage"
            card -> "SD card, $path"
            else -> path
        }
    }

    /** Work that B ends ([stop]). */
    fun busy(label: String, stop: () -> Unit) = SlotPage.question("rom-delete-busy", TITLE) {
        busy(label)
        onBack { stop(); back() }
    }

    fun deleting() = SlotPage.question("rom-delete-run", "DELETE") { busy(DELETING) }

    fun message(text: String) = SlotPage.question("rom-delete-message", "NOT DELETED") {
        body(text)
        action("OK") { close() }
    }

    fun card(item: RomDeleteChoice, ticked: Boolean): List<String> = listOfNotNull(
        (if (ticked) "[x] " else "[ ] ") + folderText(item.cart.uri),
        item.cart.filename + (if (item.files > 0) " \u00b7 ${RomUiText.files(item.files)} \u00b7 ${RomSyncPlan.fmt(item.bytes)}" else ""),
        item.problem ?: if (item.shown) "On the shelf now" else null,
    )

    /** Which copies? Every key stays the same while ticks change, so the cursor stays where it is. */
    fun pick(state: RomDeleteTicks, delete: PageNav.(List<RomDeleteCart>) -> Unit) =
        SlotPage.question("rom-delete-pick", "DELETE WHICH COPIES?") {
            val n = state.count
            note(if (n == 0) TICK_FIRST else "$n of ${state.items.size} copies ticked")
            body("${state.title}\nThis device has the same game in ${state.items.size} folders.")
            action("CANCEL") { close() }
            action(if (state.possible > 0 && n == state.possible) "SELECT NONE" else "SELECT ALL", key = "all",
                enabled = state.possible > 0) { state.flipAll() }
            state.items.forEachIndexed { i, item ->
                card(card(item, state.isTicked(i)), key = "copy:$i", enabled = item.problem == null) { state.flip(i) }
            }
            danger("DELETE ($n)", key = "delete", enabled = n > 0) {
                val chosen = state.chosen
                if (chosen.isNotEmpty()) delete(chosen)
            }
        }

    fun serverLine(copy: RomServerCopy): String = when (copy) {
        RomServerCopy.SAFE -> "Your server keeps its copy. Get it back with Library > ROM Sync > Server Library."
        RomServerCopy.DIFFERENT -> "The server's copy is different. This version is only on this device."
        RomServerCopy.PARTIAL -> "Only part of it is on your server."
        RomServerCopy.ONLY -> "This is the only copy slot. knows of. It is not on your server."
        RomServerCopy.UNCHECKED -> "Your server could not be checked. This may be the only copy."
        RomServerCopy.NO_SERVER -> "No server is set up. This may be the only copy."
    }

    /** DELETE ANYWAY whenever this may be the last copy anywhere. */
    fun deleteLabel(ask: RomDeleteAsk): String = when {
        ask.stays != null -> "DELETE"
        ask.server != RomServerCopy.SAFE -> "DELETE ANYWAY"
        ask.folders.size > 1 -> "DELETE ALL COPIES"
        else -> "DELETE"
    }

    fun confirmText(ask: RomDeleteAsk): String {
        val out = ArrayList<String>()
        out.add(ask.title)
        out.add("${RomUiText.files(ask.files)}, ${RomSyncPlan.fmt(ask.bytes)}")
        if (ask.copies > 1) out.add((if (ask.folders.size == 1) "Folder: " else "Folders: ") + ask.folders.joinToString("; "))
        if (ask.stays != null) {
            out.add("Another copy stays on this device: ${ask.stays}." +
                if (ask.shown) " It takes this one's place on the shelf." else "")
        } else {
            if (ask.folders.size > 1 && ask.folders.size == ask.copies) out.add("All ${ask.copies} copies on this device are deleted.")
            out.add(serverLine(ask.server))
        }
        out.add("Saves and save states are kept.")
        if (ask.unsent) out.add("Its newest save is not in the cloud yet. It stays on this device.")
        return out.joinToString("\n")
    }

    fun confirm(ask: RomDeleteAsk, delete: PageNav.() -> Unit) = SlotPage.question("rom-delete", TITLE) {
        body(confirmText(ask))
        action("CANCEL") { back() }
        danger(deleteLabel(ask)) { delete() }
    }
}
