package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import java.io.File

/*
 * No silent sync errors: whatever failed or was left out and will not fix itself is listed (Cloud Saves >
 * Didn't Sync) and told once. This only records what the runs already say; it decides nothing about syncing.
 */

internal enum class ProblemSource { SAVE, STATE, WAIT, ROM, SERVER, CLOCK, NAME }

/** [retrying]: it may still fix itself; told only when it is still failing a day after it was first seen. */
internal data class Problem(val source: ProblemSource, val item: String, val why: String, val retrying: Boolean = false) {
    val key: String get() = "${source.name}|$item|${why.replace(DIGITS, "#")}"

    private companion object {
        val DIGITS = Regex("\\d+")
    }
}

internal object ProblemText {
    private val SPLIT = Regex("""^(.+?): (?=\p{Ll}|\d+ |\p{Lu}\w*(\(|Exception|Error))""")
    private val DAV = Regex("""\b(Unauthorized|Forbidden|NotFound|NotAllowed|Conflict|PreconditionFailed|TooLarge|PreconditionRequired|OffsetMismatch|HashMismatch|NoSpace|ServerError|Unexpected|Network|Tls|Refused|Protocol)\((\d+)[^)]*\)""")

    /** Not a problem at all: it is only about the moment the run happened in. */
    private val QUIET = listOf("a game is running", "a game started", "the server account changed",
        "left for the eject", "state question waits",
        // A state left alone on purpose: States Left Alone and the launch say it (the last one mends at the next eject).
        "the cloud state goes with another save", "not known which save", "neither state goes with", "may be older than its save")

    /** It is looked at again by itself. */
    private val RETRYING = listOf("changed during", "left for the next sync", "the save changed", "changed meanwhile",
        "being written", "state not uploaded:", "could not be stored", "could not be looked at")

    fun friendly(why: String): String = DAV.replace(why) {
        when (it.groupValues[1]) {
            "Unauthorized" -> "the server refused the user or password"
            "Forbidden" -> "the server refused it (403)"
            "Network" -> "the server could not be reached"
            "Tls" -> "the secure connection failed"
            "NoSpace" -> "no room on the server"
            "TooLarge" -> "too large for the server"
            "ServerError" -> "server error ${it.groupValues[2]}"
            else -> "the server rejected it (${it.groupValues[2]})"
        }
    }

    /** A line of a report ("Game: why", "core/name.srm: why") as a problem; null when there is nothing to tell. */
    fun parse(source: ProblemSource, line: String, retrying: Boolean): Problem? {
        if (QUIET.any { line.contains(it) }) return null
        val item: String
        val why: String
        val m = SPLIT.find(line)
        if (m != null) {
            item = m.groupValues[1]
            why = line.substring(m.value.length)
        } else {
            item = "Sync"
            why = line
        }
        return Problem(source, item, friendly(why), retrying || RETRYING.any { why.contains(it) })
    }
}

/** Which of what the app knows belongs in the list. Kept apart from the screen code so it can be tested. */
internal object ProblemRules {
    /** Said elsewhere, or chosen by the player: no failure. */
    private val CHOSEN = setOf("its sync is paused", "Share GBA Saves is on", "its save waits for your choice at the launch")

    /** The other device, or its upload, is not finished: it normally arrives by itself. */
    private val ON_ITS_WAY = setOf("another device has not sent its state yet", "the cloud state has no description yet")

    /** A downloaded game still waiting for its save or state. [soon]: slot looks again by itself shortly. */
    fun wanted(title: String, why: String, soon: Boolean): Problem? =
        if (why in CHOSEN) null else Problem(ProblemSource.WAIT, title, "Save: $why", soon || why in ON_ITS_WAY)

    /** A failed ROM Sync item. One the player cancelled is not reported. */
    fun romFailed(path: String, error: String?, retriesItself: Boolean): Problem? =
        if (error == "Cancelled") null
        else Problem(ProblemSource.ROM, path, "ROM transfer failed: ${error ?: "no reason given"}", retriesItself)

    /**
     * True for a save or state entry whose game is no longer in the library, or is paused: no run looks at it again,
     * so nothing else would close it. An empty library says nothing (it was not read).
     */
    fun gone(games: List<LibraryGame>, paused: (LibraryGame) -> Boolean): (Problem) -> Boolean {
        if (games.isEmpty()) return { false }
        val live = games.filterNot(paused)
        // An entry is named after the game, its save file ("core/stem.ext") or, for a failed listing, the core.
        val names = live.mapTo(HashSet()) { it.title }
        games.forEach { names.add(it.core) }
        val saves = live.mapTo(HashSet()) { "${it.core}/${it.saveStem}" }
        return { p -> p.item != "Sync" && p.item !in names && p.item.substringBeforeLast('.') !in saves }
    }
}

/** What did not sync, kept on disk. Thread-safe. */
internal class ProblemLedger(private val file: File) {
    private class Entry(var p: Problem, var first: Long, var last: Long, var told: Boolean, var open: Boolean)

    private val entries = LinkedHashMap<String, Entry>()

    init {
        load()
    }

    /**
     * The [found] problems of one look at [source]. A recorded one that is not among them is closed only when
     * [resolved] says so (a run that did not look at it says nothing about it). A closed one is remembered for a
     * month, so what comes back is not told again.
     */
    @Synchronized
    fun update(source: ProblemSource, found: List<Problem>, now: Long, resolved: (Problem) -> Boolean) {
        val keys = found.mapTo(HashSet()) { it.key }
        for ((key, e) in entries) if (e.open && e.p.source == source && key !in keys && resolved(e.p)) {
            e.open = false
            e.last = now
        }
        for (p in found) {
            val e = entries[p.key]
            if (e == null) {
                entries[p.key] = Entry(p, now, now, told = false, open = true)
                continue
            }
            if (!e.open && p.retrying) {
                e.first = now
                e.told = false
            }
            e.p = p
            e.open = true
            e.last = now
        }
        entries.values.removeAll { !it.open && now - it.last > KEEP_CLOSED_MS }
        save()
    }

    /** Closes the entries of [sources] that [gone] names ([ProblemRules.gone]). */
    @Synchronized
    fun close(sources: Set<ProblemSource>, now: Long, gone: (Problem) -> Boolean) {
        var changed = false
        for (e in entries.values) if (e.open && e.p.source in sources && gone(e.p)) {
            e.open = false
            e.last = now
            changed = true
        }
        if (changed) save()
    }

    /** Another server or account: none of this is about it. */
    @Synchronized
    fun clear() {
        entries.clear()
        save()
    }

    /** Listed in Cloud Saves. */
    @Synchronized
    fun visible(): List<Problem> = entries.values.filter { it.shows() }.map { it.p }

    /** How many are to be told now; each is told once. */
    @Synchronized
    fun take(): Int {
        val due = entries.values.filter { it.shows() && !it.told }
        due.forEach { it.told = true }
        if (due.isNotEmpty()) save()
        return due.size
    }

    private fun Entry.shows() = open && (!p.retrying || last - first >= DAY_MS)

    private fun load() {
        val lines = try { file.readLines() } catch (e: Exception) { return }
        for (line in lines) {
            val f = line.split('\t')
            if (f.size != 8) continue
            val source = ProblemSource.values().firstOrNull { it.name == f[0] } ?: continue
            val p = Problem(source, f[1], f[2], f[3] == "1")
            entries[p.key] = Entry(p, f[4].toLongOrNull() ?: continue, f[5].toLongOrNull() ?: continue, f[6] == "1", f[7] == "1")
        }
    }

    private fun save() {
        fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
        fun bit(b: Boolean) = if (b) "1" else "0"
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".part")
            tmp.writeText(entries.values.joinToString("") {
                listOf(it.p.source.name, clean(it.p.item), clean(it.p.why), bit(it.p.retrying), it.first.toString(),
                    it.last.toString(), bit(it.told), bit(it.open)).joinToString("\t") + "\n"
            })
            if (!tmp.renameTo(file)) tmp.delete()
        } catch (e: Exception) {
            // Unwritable: kept in memory for this run of slot.
        }
    }

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        private const val KEEP_CLOSED_MS = 30 * DAY_MS
    }
}
