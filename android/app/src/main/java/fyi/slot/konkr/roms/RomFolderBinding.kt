package fyi.slot.konkr.roms

import java.util.Locale

/**
 * Where one server folder lives on this device. [dir] (lower case) is the folder's name in server paths and in the
 * local file list, [tree] the granted document tree, [prefix] the sub-folder of it ("" for the tree itself).
 * [exclude] holds the lower-case sub-folder names a scan of this folder leaves out: they belong to other server
 * folders of the same shelf.
 */
internal data class RomBoundFolder(
    val dir: String,
    val shelf: String,
    val tree: String,
    val prefix: String,
    val exclude: Set<String> = emptySet(),
) {
    /** The folder's name on the device, or null when it is the chosen tree itself (a system's own folder). */
    val deviceName: String? get() = prefix.ifEmpty { null }

    /** False when [rest], a path below this folder, lies in another server folder's sub-folder. */
    fun keeps(rest: String): Boolean =
        !rest.contains('/') || rest.substringBefore('/').lowercase(Locale.ROOT) !in exclude
}

internal class RomBinding(
    /** By lower-case folder name ([RomBoundFolder.dir]). */
    val folders: Map<String, RomBoundFolder>,
    /** By shelf: the server folder that uses a system's own folder itself. Store it (`own_dir_<shelf>`). */
    val mainDirs: Map<String, String>,
    /** Folders on this device that are not synced, one sentence each. */
    val notes: List<String>,
    /**
     * The folders behind [notes], under their own names. Never planned, uploaded or downloaded into; scan them only for
     * [RomPlanInput.siblings], so a game in one of them is not downloaded a second time.
     */
    val unsynced: List<RomBoundFolder> = emptyList(),
)

/**
 * Which device folder is which server folder (turnkey spec F1). Pure; it never renames, moves or creates anything.
 */
internal object RomFolderBinding {
    /**
     * [serverDirs]: the folders of the server listing ([serverShelfDirs]; unknown names are ignored). [listingComplete]:
     * the listing is fresh and complete; only then is a system's main folder chosen for good or chosen anew.
     * [own]: a system's own tree by shelf. [all]: the All Systems trees in Library order. [subDirs]: a tree's
     * sub-folder names. [mainDirs]: the stored `own_dir_<shelf>` values. [ownNames]: the display name of a system's own
     * folder, by shelf, when known.
     */
    fun bind(
        serverDirs: Collection<String>,
        listingComplete: Boolean,
        own: Map<String, String>,
        all: List<String>,
        subDirs: (String) -> List<String>,
        mainDirs: Map<String, String> = emptyMap(),
        ownNames: Map<String, String> = emptyMap(),
    ): RomBinding {
        val folders = LinkedHashMap<String, RomBoundFolder>()
        val mains = LinkedHashMap<String, String>(mainDirs)
        val notes = ArrayList<String>()
        val unsynced = ArrayList<RomBoundFolder>()
        val serverByShelf = HashMap<String, LinkedHashMap<String, String>>()
        for (d in serverDirs) {
            val shelf = RomSystems.platformOf(d) ?: continue
            serverByShelf.getOrPut(shelf) { LinkedHashMap() }.putIfAbsent(d.lowercase(Locale.ROOT), d)
        }
        for (shelf in RomSystems.SHELVES) {
            val server = serverByShelf[shelf].orEmpty()
            val dirs = server.keys.sortedBy { RomSystems.rank(it) }
            val ownTree = own[shelf]
            if (ownTree != null) bindOwn(shelf, ownTree, dirs, server, listingComplete, subDirs, mains, ownNames[shelf], folders)
            else if (all.isNotEmpty()) bindAll(shelf, dirs, server, all, subDirs, folders, notes, unsynced)
        }
        return RomBinding(folders, mains, notes, unsynced)
    }

    private fun bindOwn(
        shelf: String, tree: String, dirs: List<String>, server: Map<String, String>, listingComplete: Boolean,
        subDirs: (String) -> List<String>, mains: MutableMap<String, String>, ownName: String?,
        folders: MutableMap<String, RomBoundFolder>,
    ) {
        val kept = mains[shelf]?.lowercase(Locale.ROOT)?.takeIf { RomSystems.platformOf(it) == shelf }
        val main: String
        if (dirs.isEmpty()) {
            // Nothing of this shelf on the server: the folder uploads under the remembered or its own name.
            main = kept ?: ownName?.lowercase(Locale.ROOT)?.takeIf { RomSystems.platformOf(it) == shelf } ?: shelf
        } else {
            main = if (kept != null && (kept in dirs || !listingComplete)) kept else dirs.first()
            if (listingComplete || main == kept) mains[shelf] = main
        }
        val others = dirs.filter { it != main }
        val here = if (others.isEmpty()) emptyList() else subDirs(tree)
        val prefixes = others.map { d -> d to (here.firstOrNull { it.equals(d, ignoreCase = true) } ?: server.getValue(d)) }
        folders[main] = RomBoundFolder(main, shelf, tree, "", prefixes.map { it.second.lowercase(Locale.ROOT) }.toSet())
        for ((d, prefix) in prefixes) folders[d] = RomBoundFolder(d, shelf, tree, prefix)
    }

    private fun bindAll(
        shelf: String, dirs: List<String>, server: Map<String, String>, all: List<String>,
        subDirs: (String) -> List<String>, folders: MutableMap<String, RomBoundFolder>, notes: MutableList<String>,
        unsynced: MutableList<RomBoundFolder>,
    ) {
        /** The first (tree, sub-folder) called [name] in any case. */
        fun find(name: String): Pair<String, String>? {
            for (t in all) {
                val hit = subDirs(t).firstOrNull { it.equals(name, ignoreCase = true) }
                if (hit != null) return t to hit
            }
            return null
        }
        fun put(dir: String, tree: String, prefix: String) { folders[dir] = RomBoundFolder(dir, shelf, tree, prefix) }

        if (dirs.isEmpty()) {
            // Nothing of this shelf on the server: every device folder of it uploads under its own name.
            var any = false
            for (name in RomSystems.names(shelf)) {
                val (t, hit) = find(name) ?: continue
                put(name, t, hit)
                any = true
            }
            if (!any) put(shelf, all.first(), shelf)
            return
        }
        // Device folder names (lower case) already used by a server folder.
        val taken = HashSet<String>()
        // 1. A device folder of the same name.
        for (d in dirs) {
            val (t, hit) = find(d) ?: continue
            put(d, t, hit)
            taken.add(d)
        }
        // 2. Else one with another name of the shelf that no server folder has; 3. else a new one with the server's name.
        for (d in dirs) {
            if (d in folders) continue
            var found: Pair<String, String>? = null
            for (t in all) {
                val here = subDirs(t)
                for (name in RomSystems.names(shelf)) {
                    if (name in server || name in taken) continue
                    val hit = here.firstOrNull { it.equals(name, ignoreCase = true) } ?: continue
                    found = t to hit
                    taken.add(name)
                    break
                }
                if (found != null) break
            }
            if (found != null) put(d, found.first, found.second) else put(d, all.first(), server.getValue(d))
        }
        for (name in RomSystems.names(shelf)) {
            if (name in server || name in taken) continue
            val (t, hit) = find(name) ?: continue
            unsynced.add(RomBoundFolder(name, shelf, t, hit))
            notes.add("$hit on this device is not synced; the server uses ${server.getValue(dirs.first())}")
        }
    }
}
