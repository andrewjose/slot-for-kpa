package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.SaveKey
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/*
 * 3.0.20 CLOUD COPIES (stage 3, droppable on its own): what the server holds for one game, read
 * only. The current save, the older copies in `_versions/`, the eject state and the manual states.
 * Pure parsing here; the engines ([CloudSync.listCopies], [CloudStates.listStateCopies]) only use
 * stat / PROPFIND / GET, never a write.
 */

/** One save copy on the server. [device] from the `_versions` file name, null for the current file. */
internal data class SaveCopy(
    val path: String,
    val current: Boolean,
    val size: Long,
    /** Saved time: the `_versions` stamp (UTC) when the name has one, else the server's mtime. */
    val savedMs: Long,
    val device: String?,
    val etag: String?,
) {
    /** Which of the game's save files it is a copy of. */
    val ext: String get() = path.substringAfterLast('.').lowercase()
}

/** One save state on the server. [manual] false = the eject state. [meta] null = no usable sidecar. */
internal data class StateCopy(
    val path: String,
    val manual: Boolean,
    val size: Long,
    val meta: StateMeta?,
    val picturePath: String?,
)

/** One state card of Cloud Copies. [slot] 0..9 as the slot table has it, null: none ([StateCopy.manual]: "Other states"). */
internal data class GroupedState(val copy: StateCopy, val slot: Int?, val head: Boolean)

/** Round B: the open questions about manual slots as the pages list them (the engine keeps them in memory only). */
internal object SlotQuestionList {
    /** Each with the game as the library has it now; one of a game that is gone or paused is not shown. */
    fun filter(questions: List<SlotQuestion>, games: List<LibraryGame>, paused: (LibraryGame) -> Boolean): List<SlotQuestion> =
        questions.mapNotNull { q ->
            games.firstOrNull { it.core == q.game.core && it.saveStem == q.game.saveStem }
                ?.takeUnless(paused)?.let { q.copy(game = it) }
        }.sortedWith(compareBy<SlotQuestion> { it.game.title }.thenBy { it.slot })

    private fun samePlace(a: SlotQuestion, b: SlotQuestion) =
        a.game.core == b.game.core && a.game.saveStem == b.game.saveStem && a.slot == b.slot

    /**
     * After the answer to `list[index]` came back Stale: that place again if [fresh] has a question for it, then what
     * was still to come, as it is now. One the player left for later does not come back.
     */
    fun afterStale(list: List<SlotQuestion>, index: Int, fresh: List<SlotQuestion>): List<SlotQuestion> =
        list.drop(index).mapNotNull { old -> fresh.firstOrNull { samePlace(it, old) } }
}

internal object CloudCopies {
    /**
     * The order of the state cards: the eject state, then slot by slot what [table] names (the head, then its history),
     * then the manual states it names nowhere. [table] null (none, or none that can be read): all of those are "other".
     * A state the table names but [states] does not list is left out; one named by two slots shows in both.
     */
    fun bySlot(stem: String, states: List<StateCopy>, table: SlotTable?): List<GroupedState> {
        val (manual, eject) = states.partition { it.manual }
        fun sha(c: StateCopy) = ManualLayout.shaPrefixOf(stem, c.path.substringAfterLast('/'))
        val bySha = HashMap<String, StateCopy>()
        for (c in manual) sha(c)?.let { bySha[it] = c }
        val named = table?.named().orEmpty()
        val out = ArrayList<GroupedState>()
        eject.forEach { out.add(GroupedState(it, null, false)) }
        if (table != null) for (slot in SlotTable.SLOTS) table.entries(slot).forEachIndexed { i, e ->
            bySha[e.sha24]?.let { out.add(GroupedState(it, slot, head = i == 0)) }
        }
        manual.filter { sha(it) !in named }.forEach { out.add(GroupedState(it, null, false)) }
        return out
    }

    /**
     * Which of [found] ([states], newest first) are listed: every manual state [table] names (the heads, then the
     * history), and of the others the first [cap].
     */
    fun cut(stem: String, found: List<Pair<DavEntry, Boolean>>, table: SlotTable?, cap: Int): List<Pair<DavEntry, Boolean>> {
        val bySha = found.filter { it.second }.associateBy { ManualLayout.shaPrefixOf(stem, it.first.name) }
        val lines = table?.let { t -> SlotTable.SLOTS.map { t.entries(it) } }.orEmpty()
        val wanted = lines.mapNotNull { it.firstOrNull() } + lines.flatMap { it.drop(1) }
        val named = wanted.mapNotNull { bySha[it.sha24] }.distinct()
        return named + found.filter { it !in named }.take(cap)
    }

    /** The first words of a card: which slot it belongs to. Null: the eject state keeps its own. */
    fun heading(s: GroupedState): String? = when {
        !s.copy.manual -> null
        s.slot == null -> "OTHER STATE"
        s.head -> "SLOT ${s.slot + 1}"
        else -> "SLOT ${s.slot + 1}, EARLIER"
    }

    private val VERSION = Regex("^(\\d{8}-\\d{6})-(.+)\\.([A-Za-z0-9]+)$")
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** Parses a `_versions/<Core>/<stem>/` name "<yyyyMMdd-HHmmss>-<device>.<ext>" (stamp ms, device), or null. */
    fun parseVersionName(name: String, ext: String): Pair<Long, String>? {
        val m = VERSION.matchEntire(name) ?: return null
        if (!m.groupValues[3].equals(ext, ignoreCase = true)) return null
        val ms = try {
            LocalDateTime.parse(m.groupValues[1], STAMP).toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (e: Exception) {
            return null
        }
        return ms to m.groupValues[2]
    }

    /** The `_versions` listing of [key] as copies, newest first (other extensions, folders and odd names left out). */
    fun versions(key: SaveKey, entries: List<DavEntry>): List<SaveCopy> {
        val dir = CloudLayout.versionsDir(key)
        return entries.filter { !it.isDir && it.path != dir && it.size != 0L }.mapNotNull { e ->
            parseVersionName(e.name, key.ext)?.let { (ms, device) -> SaveCopy(e.path, false, e.size, ms, device, e.etag) }
        }.sortedByDescending { it.savedMs }
    }

    /**
     * The game's states in a `_states/<Core>/` listing: the eject state "<stem>.state.auto" and the manual
     * "<stem>.m-<sha24>.state" objects (kept `.a-` copies, sidecars and pictures are not states).
     */
    fun states(stem: String, core: String, entries: List<DavEntry>): List<Pair<DavEntry, Boolean>> {
        val names = entries.filter { !it.isDir && it.size != 0L }
        val eject = names.filter { it.name == StateLayout.fileName(stem) }.map { it to false }
        val manual = names.filter { ManualLayout.shaPrefixOf(stem, it.name) != null }.map { it to true }
        return eject + manual
    }
}
