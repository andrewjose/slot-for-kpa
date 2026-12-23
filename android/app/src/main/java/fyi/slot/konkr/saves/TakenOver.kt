package fyi.slot.konkr.saves

import java.io.File
import java.io.IOException

/**
 * What is left to do for the games that 3.2.0 saved as "Game (folder)" (save_names/takeover.rs, which gave the latest
 * save the name "Game"). `Saves/TakenOver/<n>.tsv`, one file for each game:
 *
 *  - `save<TAB>core<TAB>name<TAB>was<TAB>ext<TAB>path`: another save of the game [name], under the name [was] before.
 *    Goes to Save Backups. The file at `path` stays.
 *  - `name<TAB>core<TAB>name<TAB>save|all`: the save that has this name now is not the one that was synced under it: the
 *    next sync asks when the server has another one ("all": its resume state too).
 *  - `states<TAB>core<TAB>from<TAB>to`: states in RetroArch's format that have an older name (a disc set) are copied to
 *    the new one. Never over a state that is there.
 *
 * A file is gone when all of it was done; what could not be done stays for the next time.
 */
internal class TakenOver(
    private val filesDir: File,
    /** Puts these files of (core, name) in Save Backups under a label. */
    private val keep: (core: String, name: String, files: Map<String, ByteArray>, label: String) -> Boolean,
    /** The folders that can hold the states of (core, name); null when the game is not in the library (yet). */
    private val stateStores: (core: String, name: String) -> List<SaveStore>?,
    /** Forgets what cloud sync knew about (core, name); [all]: about its resume state too. */
    private val forgetSynced: (core: String, name: String, all: Boolean) -> Unit = { _, _, _ -> },
    private val log: (String) -> Unit = {},
) {
    /** How many saves are in Save Backups now. */
    fun settle(): Int {
        var kept = 0
        for (note in File(filesDir, "Saves/TakenOver").listFiles().orEmpty().filter { it.name.endsWith(".tsv") }.sorted()) {
            try {
                val lines = note.readLines().filter { it.isNotEmpty() }.distinct()
                val left = ArrayList<String>()
                // First: a sync that comes before the rest must ask.
                for (part in lines.filter { it.startsWith("name\t") }.map { it.split('\t') }) {
                    if (part.size == 4) forgetSynced(part[1], part[2], part[3] == "all")
                }
                for ((set, files) in lines.filter { it.startsWith("save\t") }.groupBy { it.split('\t').take(4) }) {
                    if (set.size == 4 && keepSave(set[1], set[2], set[3], files.map { it.split('\t') })) kept++ else left.addAll(files)
                }
                for (line in lines.filter { it.startsWith("states\t") }) {
                    val part = line.split('\t')
                    if (part.size == 4 && !copyStates(part[1], part[2], part[3])) left.add(line)
                }
                if (left.isEmpty()) note.delete()
                else if (left != lines) AtomicText.write(note, left.joinToString("") { "$it\n" })
            } catch (e: Exception) {
                log("taken over: ${note.name} left for the next time (${e.javaClass.simpleName})")
            }
        }
        return kept
    }

    private fun keepSave(core: String, name: String, was: String, lines: List<List<String>>): Boolean {
        val saves = File(filesDir, "Saves").canonicalPath + File.separator
        val files = HashMap<String, ByteArray>()
        for (line in lines) {
            val file = File(filesDir, line.getOrNull(5) ?: return false)
            if (!file.canonicalPath.startsWith(saves)) return false
            file.takeIf { it.isFile }?.readBytes()?.takeIf { it.isNotEmpty() }?.let { files[line[4]] = it }
        }
        return files.isNotEmpty() && keep(core, name, files, if (was == name) "from before the update" else "was \"$was\"")
    }

    private fun copyStates(core: String, from: String, to: String): Boolean {
        val stores = try { stateStores(core, to) } catch (e: Exception) { null } // the folder can't be opened now
        for (store in stores ?: return false) {
            val names = try {
                store.list(core).filter { !it.isDir }.map { it.name }
            } catch (e: IOException) {
                return false
            }
            for (name in names.filter { SaveNameCleanup.stateMatches(from, it) }) {
                val target = to + name.substring(from.length)
                if (names.any { it.equals(target, ignoreCase = true) }) continue
                try {
                    val bytes = store.read(SaveStorePaths.join(core, name), SaveArchiveReader.MAX_STATE)?.takeIf { it.isNotEmpty() } ?: continue
                    if (!store.write(SaveStorePaths.join(core, target), bytes, createOnly = true)) return false
                } catch (e: IOException) {
                    return false
                }
            }
        }
        return true
    }
}
