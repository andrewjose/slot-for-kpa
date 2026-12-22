package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.AtomicText
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Which games (core folder + save stem) slot. knows to have a save on the server, kept in
 * [file] (tab-separated `core<TAB>stem`; null = memory only) so that the knowledge survives a
 * restart and works without a network. Stems are compared without case.
 *
 * A core's set is replaced by each successful listing of its folder; a push, a pull or a
 * successful stat adds a game; a stat answering 404 removes it. A failed request changes
 * nothing. Cleared when the account changes. Thread-safe. The engine never writes here once it
 * is retired.
 */
internal class CloudKnown(private val file: File?) {
    private val lock = Any()
    private val cores = LinkedHashMap<String, LinkedHashSet<String>>()

    init {
        load()
    }

    fun contains(core: String, stem: String): Boolean =
        synchronized(lock) { cores[core]?.contains(key(stem)) == true }

    /** The server's listing of [core]'s folder: [stems] are exactly the games with a save there. */
    fun replaceCore(core: String, stems: Collection<String>) {
        synchronized(lock) {
            val next = LinkedHashSet<String>()
            for (stem in stems) if (storable(core, stem)) next.add(key(stem))
            if (cores[core].orEmpty() == next) return
            if (next.isEmpty()) cores.remove(core) else cores[core] = next
            persist()
        }
    }

    fun add(core: String, stem: String) {
        synchronized(lock) {
            if (storable(core, stem) && cores.getOrPut(core) { LinkedHashSet() }.add(key(stem))) persist()
        }
    }

    fun remove(core: String, stem: String) {
        synchronized(lock) {
            val set = cores[core] ?: return
            if (!set.remove(key(stem))) return
            if (set.isEmpty()) cores.remove(core)
            persist()
        }
    }

    /** The account changed: all of it described the old server. */
    fun clearAll() {
        synchronized(lock) {
            if (cores.isEmpty()) return
            cores.clear()
            persist()
        }
    }

    private fun key(stem: String) = stem.lowercase(Locale.ROOT)

    private fun storable(core: String, stem: String) =
        core.isNotEmpty() && stem.isNotEmpty() && (core + stem).none { it == '\t' || it == '\n' || it == '\r' }

    private fun load() {
        val f = file ?: return
        val text = try {
            if (f.isFile) f.readText(Charsets.UTF_8) else return
        } catch (e: IOException) {
            return
        }
        AtomicText.noteEmpty(f, text)
        for (raw in text.lineSequence()) {
            val line = raw.removeSuffix("\r")
            if (line.startsWith("#")) continue
            val p = line.split('\t')
            if (p.size != 2 || p[0].isEmpty() || p[1].isEmpty()) continue
            cores.getOrPut(p[0]) { LinkedHashSet() }.add(key(p[1]))
        }
    }

    private fun persist() {
        val f = file ?: return
        try {
            val sb = StringBuilder("#slot-cloud-known 1\n")
            for ((core, stems) in cores) for (stem in stems) sb.append(core).append('\t').append(stem).append('\n')
            AtomicText.write(f, sb.toString())
        } catch (e: IOException) {
            // memory still holds it; the file is best effort
        }
    }
}
