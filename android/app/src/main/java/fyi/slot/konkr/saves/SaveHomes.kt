package fyi.slot.konkr.saves

import java.io.File
import java.io.IOException

/**
 * One save name, one save folder. With saves "with the ROMs", two copies of a game in two system folders would have a
 * folder each, and slot. could not tell its own older copy from a changed one. So a name has one home: the folder that
 * "with the ROMs" means for every copy, for saves and for states.
 *
 * `Saves/SaveHomes.tsv` (`family<TAB>save stem<TAB>folder`) remembers it, only for a game with copies in more than one
 * folder. The folder that is not the home keeps its save, untouched and unread.
 *
 * @param folderOf which real folder a root URI names: two URIs can name the same one.
 */
internal class SaveHomes(private val files: File, private val folderOf: (String) -> String) {
    private val table = File(files, "Saves/SaveHomes.tsv")

    /** A folder of a copy that has a save of the name; [mtime] 0 when unknown. [own]: it is slot.'s own copy of the save. */
    data class Side(val root: String, val sha: String, val mtime: Long, val own: Boolean = false)

    private fun rows(): List<List<String>> = try {
        if (table.isFile) table.readLines().map { it.split('\t') }.filter { it.size == 3 } else emptyList()
    } catch (_: IOException) {
        emptyList()
    }

    private fun isName(row: List<String>, core: String, stem: String) =
        row[0] == familyOf(core) && row[1].equals(stem, ignoreCase = true)

    fun keep(core: String, stem: String, root: String) {
        val rows = rows().filterNot { isName(it, core, stem) } + listOf(listOf(familyOf(core), stem, root))
        AtomicText.write(table, rows.joinToString("") { it.joinToString("\t", postfix = "\n") })
    }

    private fun List<String>.naming(root: String?): String? =
        if (root == null) null else firstOrNull { it == root } ?: firstOrNull { folderOf(it) == folderOf(root) }

    /** The remembered home, while it is one of [roots]. */
    fun stored(core: String, stem: String, roots: List<String>): String? =
        roots.naming(rows().firstOrNull { isName(it, core, stem) }?.get(2))

    /** Where slot. last saw the save, else the state, of this name: the folder in the newest print. */
    fun lastSeen(core: String, stem: String): String? {
        for (kind in listOf(".srm.seen", ".state.auto.seen")) {
            val print = SaveNameCleanup.familyFolders(core).map { File(files, "FolderSync/$it/$stem$kind") }
                .filter { it.isFile }.maxByOrNull { it.lastModified() } ?: continue
            try {
                print.useLines { it.firstOrNull() }?.takeIf { it.isNotEmpty() }?.let { return it }
            } catch (_: IOException) {
            }
        }
        return null
    }

    /**
     * The home of a name whose copies have the folders [roots], [own] being that of the copy asked for (null: slot. may
     * not write there). [holds]: a folder has a save of the name. Never writes.
     */
    fun find(core: String, stem: String, own: String?, roots: List<String>, holds: (String) -> Boolean): String? {
        val all = (listOfNotNull(own) + roots).distinct()
        if (all.size < 2) return all.firstOrNull()
        return stored(core, stem, all) ?: all.naming(lastSeen(core, stem))
            ?: (try { all.filter(holds).distinctBy(folderOf).singleOrNull() } catch (_: Exception) { null })
            ?: own ?: all.first()
    }

    /**
     * The saves to choose from when a launch settles the home for the first time: [home]'s, or slot.'s [own] when it has
     * none, then each different one in another folder. Fewer than two: nothing to ask.
     */
    fun choices(home: String, own: Side?, sides: List<Side>): List<Side> {
        val here = sides.firstOrNull { folderOf(it.root) == folderOf(home) } ?: own
        val others = sides.filter { folderOf(it.root) != folderOf(home) && it.sha != here?.sha }
        return (listOfNotNull(here) + others).distinctBy { it.sha }
    }

    /** Clean Up put another save under this name: what slot. saw there before says nothing about it. */
    fun forgetSeen(core: String, stem: String) {
        for (folder in SaveNameCleanup.familyFolders(core)) {
            for (kind in listOf("srm", "rtc", "state.auto")) for (end in listOf("", ".slot", ".chosen")) {
                File(files, "FolderSync/$folder/$stem.$kind$end.seen").delete()
            }
        }
    }

    private fun familyOf(core: String) = SaveNameCleanup.familyFolders(core).first()
}
