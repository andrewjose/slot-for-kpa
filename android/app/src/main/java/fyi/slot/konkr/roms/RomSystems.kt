package fyi.slot.konkr.roms

import java.util.Locale

/**
 * The folder names of each shelf (turnkey spec F1). The first name of a shelf is slot's own. The server's folder
 * name stays the identity of a file (`genesis/Sonic.md`); this table only says which folders belong to one shelf.
 * `docs/rom-sync-spec/vectors/systems.json` binds it to the Python table.
 */
internal object RomSystems {
    /** Shelf (slot's own folder name) to every folder name of it, in table order. */
    val TABLE: Map<String, List<String>> = linkedMapOf(
        "gba" to listOf("gba"),
        "gb" to listOf("gb", "sgb"),
        "gbc" to listOf("gbc"),
        "nes" to listOf("nes", "famicom"),
        "snes" to listOf("snes", "sfc", "snesna"),
        "md" to listOf("md", "genesis", "megadrive", "megadrivejp"),
        "psx" to listOf("psx", "ps1", "playstation"),
        "tgcd" to listOf("tgcd", "tg-cd", "pcenginecd", "pcengine-cd", "pce-cd", "pcecd", "turbografx-cd", "turbografxcd"),
        "psp" to listOf("psp"),
        "n64" to listOf("n64"),
        "ps2" to listOf("ps2"),
        "neogeo" to listOf("neogeo"),
        "fds" to listOf("fds"),
        "saturn" to listOf("saturn", "saturnjp", "segasaturn"),
        "dreamcast" to listOf("dreamcast", "segadreamcast", "dc"),
        "ngp" to listOf("ngp", "ngpc"),
        "ws" to listOf("ws", "wonderswan", "wonderswancolor", "wsc"),
    )

    /** slot's own name of every shelf. */
    val SHELVES: Set<String> = TABLE.keys

    private val SHELF_OF: Map<String, String> =
        TABLE.entries.flatMap { (shelf, names) -> names.map { it to shelf } }.toMap()

    /** Track, sheet and audio files: their names repeat from game to game, so only the whole relative path counts. */
    private val PART_EXT = setOf("bin", "raw", "img", "sub", "cue", "gdi", "ccd", "mds", "m3u", "wav", "ogg", "mp3", "flac", "ecm",
        "iso") // tgcd rips have "Track 02.iso"; a game that is one ISO is still found by its relative path

    /** The shelf of the folder [dir] (any case), or null when slot has no shelf for it. */
    fun platformOf(dir: String): String? = SHELF_OF[dir.lowercase(Locale.ROOT)]

    /** Every folder name of [shelf], slot's own first; empty for an unknown shelf. */
    fun names(shelf: String): List<String> = TABLE[shelf].orEmpty()

    /** The other names of [dir]'s shelf that no folder of [present] (lower case) has. */
    fun formerDirs(dir: String, present: Set<String>): List<String> {
        val d = dir.lowercase(Locale.ROOT)
        val shelf = SHELF_OF[d] ?: return emptyList()
        return names(shelf).filter { it != d && it !in present }
    }

    /**
     * The other paths [path] may have been synced or listed under: the same file in each of [former] ([formerDirs]), and,
     * for a file in a sub-folder named after a folder of the shelf (see [Twins]), its path without that nesting.
     * [realNested] holds the `<dir>/<sub>` folders (lower case) that are real server folders, not such a leftover.
     */
    fun formerPaths(path: String, former: List<String>, realNested: Set<String> = emptySet()): List<String> {
        if (!path.contains('/')) return emptyList()
        val dir = path.substringBefore('/')
        val rest = path.substringAfter('/')
        val out = ArrayList<String>()
        for (d in former) out.add("$d/$rest")
        val nested = nestedDir(path)
        if (nested != null && nested !in realNested) {
            val inner = rest.substringAfter('/')
            for (d in listOf(rest.substringBefore('/'), dir) + former) out.add("$d/$inner")
        }
        return out.distinctBy { romKey(it) }.filter { romKey(it) != romKey(path) }
    }

    /** The [nestedDir] folders among the server's [paths]. */
    fun realNested(paths: Collection<String>): Set<String> = paths.mapNotNullTo(HashSet()) { nestedDir(it) }

    /** `<dir>/<sub>` (lower case) when [path] is in a first sub-folder named after a folder of its own shelf, else null. */
    fun nestedDir(path: String): String? {
        val seg = romKey(path).split('/', limit = 3)
        if (seg.size < 3) return null
        val shelf = platformOf(seg[0]) ?: return null
        return if (platformOf(seg[1]) == shelf) seg[0] + "/" + seg[1] else null
    }

    /** The place of [dir] in its shelf's names (0 is slot's own). */
    fun rank(dir: String): Int {
        val d = dir.lowercase(Locale.ROOT)
        val shelf = SHELF_OF[d] ?: return Int.MAX_VALUE
        return names(shelf).indexOf(d)
    }

    /**
     * The files of one side (server or device) by the names another folder of the same shelf would use for them: the
     * path below the system folder, and, for a file that is a game by itself (not a track or sheet), its bare file
     * name. [find] returns those in another folder of the shelf of the asked path. A first sub-folder named after a
     * folder of the shelf (`genesis/genesis/X`: what was a sub-folder of a system's own folder before its server
     * folder became the main one) counts as that other folder, unless it is in [realNested]: a sub-folder the server
     * really has (`nes/Famicom/X` next to `nes/X`) holds files of its own.
     */
    class Twins<T>(
        items: Collection<T>,
        private val realNested: Set<String> = emptySet(),
        private val pathOf: (T) -> String,
    ) {
        private val byRest = HashMap<String, ArrayList<T>>()
        private val byName = HashMap<String, ArrayList<T>>()

        init {
            val seen = HashSet<String>()
            for (i in items) {
                val p = romKey(pathOf(i))
                if (!p.contains('/') || !seen.add(p)) continue
                val shelf = platformOf(p.substringBefore('/')) ?: continue
                byRest.getOrPut(restKey(shelf, p)) { ArrayList() }.add(i)
                if (!isPart(p)) byName.getOrPut(shelf + "/" + p.substringAfterLast('/')) { ArrayList() }.add(i)
            }
        }

        /** Same-named files in the other folders of [path]'s shelf, same relative path first, then by table order. */
        fun find(path: String): List<T> {
            val p = romKey(path)
            if (!p.contains('/')) return emptyList()
            val dir = p.substringBefore('/')
            val shelf = platformOf(dir) ?: return emptyList()
            val exact = byRest[restKey(shelf, p)].orEmpty()
            val named = (if (isPart(p)) emptyList() else byName[shelf + "/" + p.substringAfterLast('/')].orEmpty())
                .filter { romKey(pathOf(it)).substringBefore('/') != dir }
            val byRank = compareBy<T> { rank(pathOf(it).substringBefore('/')) }
            val real = nestedDir(p) in realNested
            return (exact.sortedWith(byRank) + named.sortedWith(byRank))
                .filter {
                    val q = romKey(pathOf(it))
                    q != p && (q.substringBefore('/') != dir || (!real && nestedDir(q) !in realNested))
                }
                .distinctBy { romKey(pathOf(it)) }
        }

        private fun restKey(shelf: String, key: String): String {
            val rest = key.substringAfter('/')
            val nested = rest.contains('/') && platformOf(rest.substringBefore('/')) == shelf
            return shelf + "/" + if (nested) rest.substringAfter('/') else rest
        }

        private fun isPart(key: String): Boolean = key.substringAfterLast('/').substringAfterLast('.', "") in PART_EXT
    }
}
