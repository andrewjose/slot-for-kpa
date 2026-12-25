package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.AtomicText
import fyi.slot.konkr.saves.LibraryGame
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * G1: the games ROM Sync downloaded whose cloud save has not been looked for yet, kept in [file]
 * (`platform<TAB>lower-case file name<TAB>added ms`; null = memory only). The downloader only
 * calls [add] (it may run in a process without an Activity); the cloud side calls [match] once
 * the library holds the game and [remove] once the entry is settled.
 *
 * Nothing is cached: every call reads the file again under one process-wide lock, so two
 * instances on the same file never undo each other's writes. Thread-safe.
 */
internal class PullWanted(private val file: File?, private val clock: () -> Long = System::currentTimeMillis) {
    data class Entry(val platform: String, val fileName: String, val addedMs: Long)

    /** [entry] is on the shelf as [games] (several when the same file name is in two folders). */
    data class Match(val entry: Entry, val games: List<LibraryGame>)

    private var memory: List<Entry> = emptyList()

    /** [platform] is the shelf ("GBA", "psx", ...); [fileName] may carry a path, only its last part counts. */
    fun add(platform: String, fileName: String) {
        val name = fileName.substringAfterLast('/').lowercase(Locale.ROOT)
        val shelf = shelf(platform)
        if (shelf.isEmpty() || name.isEmpty() || (shelf + name).any { it == '\t' || it == '\n' || it == '\r' }) return
        synchronized(LOCK) {
            val rest = read().filterNot { it.platform == shelf && it.fileName == name }
            write(rest + Entry(shelf, name, clock()))
        }
    }

    fun entries(): List<Entry> = synchronized(LOCK) { read() }

    /**
     * The entries that are on the shelf now: same shelf (GB and GBC count as one) and the same
     * file name as the game's own or one of [namesOf] the game (a disc set's lead disc and
     * `disc_names`). Entries that match no game are kept for [KEEP_MS], then dropped here.
     */
    fun match(games: List<LibraryGame>, namesOf: (LibraryGame) -> Collection<String> = { emptyList() }): List<Match> {
        val byName = HashMap<Pair<String, String>, MutableList<LibraryGame>>()
        for (game in games) {
            val shelf = shelf(game.platform)
            val names = LinkedHashSet<String>()
            names.add(game.filename)
            names.addAll(namesOf(game))
            for (n in names) {
                val list = byName.getOrPut(shelf to n.substringAfterLast('/').lowercase(Locale.ROOT)) { ArrayList() }
                if (list.none { it.uri == game.uri }) list.add(game)
            }
        }
        synchronized(LOCK) {
            val now = clock()
            val all = read()
            val out = ArrayList<Match>()
            val keep = ArrayList<Entry>()
            for (entry in all) {
                val hits = byName[entry.platform to entry.fileName]
                if (hits != null) out.add(Match(entry, hits))
                if (hits != null || now - entry.addedMs < KEEP_MS) keep.add(entry)
            }
            if (keep.size != all.size) write(keep)
            return out
        }
    }

    /** Settled entries go. One added again since [match] (a newer time) stays. */
    fun remove(done: Collection<Entry>) {
        if (done.isEmpty()) return
        val gone = done.toHashSet()
        synchronized(LOCK) {
            val all = read()
            val keep = all.filterNot { it in gone }
            if (keep.size != all.size) write(keep)
        }
    }

    /**
     * After a [CloudSync.pullMissing] of the games in [matches]: every entry whose games are all
     * in [PullMissingReport.settled] goes. So does one that is [KEEP_MS] old and whose other games are all in
     * [PullMissingReport.open] as something slot can't finish by itself: the usual syncs and the launch look at those
     * games under the same rules. Returns the entries given up on in that second way.
     */
    fun settle(matches: List<Match>, report: PullMissingReport): List<Entry> {
        val now = clock()
        val done = ArrayList<Entry>()
        val given = ArrayList<Entry>()
        for (m in matches) {
            val rest = unsettled(m, report)
            if (rest.isEmpty()) done.add(m.entry)
            else if (now - m.entry.addedMs >= KEEP_MS && rest.all { report.open[StateId(it.core, it.saveStem)]?.soon == false }) {
                given.add(m.entry)
            }
        }
        remove(done + given)
        return given
    }

    /**
     * How many of [matches] that are still [left] slot can finish by itself: what the cloud icon counts. A game with
     * no reason recorded (the run was cut off or could not start) counts.
     */
    fun openSoon(matches: List<Match>, left: Set<Entry>, report: PullMissingReport): Int = matches.count { m ->
        m.entry in left && unsettled(m, report).any { report.open[StateId(it.core, it.saveStem)]?.soon != false }
    }

    private fun unsettled(match: Match, report: PullMissingReport): List<LibraryGame> {
        val settled = report.settled.mapTo(HashSet()) { it.uri }
        // pullMissing looks at one game per (core, save stem): its twins are settled with it.
        val settledSaves = report.settled.mapTo(HashSet()) { it.core to it.saveStem }
        return match.games.filterNot { it.uri in settled || (it.core to it.saveStem) in settledSaves }
    }

    private fun shelf(platform: String): String {
        val p = platform.trim().uppercase(Locale.ROOT)
        return if (p == "GBC") "GB" else p
    }

    private fun read(): List<Entry> {
        val f = file ?: return memory
        val text = try {
            if (f.isFile) f.readText(Charsets.UTF_8) else return emptyList()
        } catch (e: IOException) {
            return emptyList()
        }
        AtomicText.noteEmpty(f, text)
        val out = ArrayList<Entry>()
        for (raw in text.lineSequence()) {
            val line = raw.removeSuffix("\r")
            if (line.startsWith("#")) continue
            val p = line.split('\t')
            if (p.size != 3 || p[0].isEmpty() || p[1].isEmpty()) continue
            val added = p[2].toLongOrNull() ?: continue
            out.add(Entry(p[0], p[1], added))
        }
        return out
    }

    private fun write(entries: List<Entry>) {
        val f = file
        if (f == null) {
            memory = entries
            return
        }
        try {
            val sb = StringBuilder("#slot-pull-wanted 1\n")
            for (e in entries) sb.append(e.platform).append('\t').append(e.fileName).append('\t').append(e.addedMs).append('\n')
            AtomicText.write(f, sb.toString())
        } catch (e: IOException) {
            // best effort: the next scan's sync still finds the save
        }
    }

    companion object {
        /** An entry with no matching game is forgotten after 7 days. */
        const val KEEP_MS = 7L * 24 * 60 * 60 * 1000

        private val LOCK = Any()
    }
}

/** Why a downloaded game is still open. [soon]: slot can finish it by itself now, so it counts for the icon. */
internal data class WantedOpen(val title: String, val why: String, val soon: Boolean)

/** What [CloudSync.pullMissing] did. A game not in [settled] is to be tried again. */
internal class PullMissingReport {
    enum class Blocked { PLAYING, BUSY, ACCOUNT_CHANGED }

    /** Nothing was looked at, or the run stopped here. Null: not blocked. */
    var blocked: Blocked? = null

    /** The server did not answer; nothing more was tried. */
    var unreachable: DavFailure? = null

    /** Games whose cloud save is on this device now. */
    val restored = ArrayList<LibraryGame>()

    /** Nothing is left to do for these: restored, a save is here already, or the server has none. */
    val settled = ArrayList<LibraryGame>()

    /** Not pulled because slot.'s private mirror differs: the launch asks. */
    val held = ArrayList<LibraryGame>()

    /** Why games that are not in [settled] are still open. */
    val open = LinkedHashMap<StateId, WantedOpen>()

    val errors = ArrayList<String>()
}
