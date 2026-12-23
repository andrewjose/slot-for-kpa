package fyi.slot.konkr

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * The same game in several folders. Copies with the same name, shelf and content show as one cart: the one in the
 * first ROM folder of the list. The others stay in the library's index as hidden entries, because their folders can
 * hold saves. Copies with the same name and other content (a revision) all show, each with its folder on the label.
 * No ROM file is ever touched.
 */
internal object RomCopies {
    /** On a hidden entry: the URI of the cart that is shown. */
    const val COPY_OF = "copy_of"
    /** On a shown entry: its hidden copies, and copies it had that are gone (favorites, recents, settings). */
    const val COPIES = "copies"
    /** On a shown entry: the folder that tells it from another cart with its name. */
    const val COPY_FOLDER = "copy_folder"
    /** On a shown entry: whether it and another one with its name are the same is not known (yet). */
    const val UNCOMPARED = "copy_uncompared"

    fun isHidden(game: JSONObject): Boolean = game.optString(COPY_OF).isNotEmpty()

    /**
     * Which copy comes first: by its ROM folder's place in [roots] (tree URIs), then the one less deep in it, then by
     * address. Never by when it was found.
     */
    fun order(roots: List<String>): Comparator<String> = compareBy<String>(
        { uri -> roots.indexOfFirst { uri.startsWith("$it/document/") }.let { if (it < 0) Int.MAX_VALUE else it } },
        { uri -> uri.substringAfter("/document/").split("%2F", ignoreCase = true).size },
    ).thenBy { it }

    private fun name(game: JSONObject) = game.optString("platform") + "\u0000" + game.optString("title").trim().lowercase()

    /**
     * Marks the entries of a scan. [same]: whether two have the same content; null when that can't be told (now): both
     * show. [before]: the marked entries of the last scan.
     */
    fun mark(games: JSONArray, before: JSONArray?, roots: List<String>, same: (JSONObject, JSONObject) -> Boolean?): JSONArray {
        val all = (0 until games.length()).mapNotNull { games.optJSONObject(it) }
        for (game in all) for (mark in listOf(COPY_OF, COPIES, COPY_FOLDER, UNCOMPARED)) game.remove(mark)
        val order = order(roots)
        val copies = HashMap<String, LinkedHashSet<String>>()
        for (group in all.groupBy(::name).values.filter { it.size > 1 }) {
            val shown = ArrayList<JSONObject>()
            for (game in group.sortedWith(compareBy(order) { it.optString("uri") })) {
                val unknown = ArrayList<JSONObject>()
                val first = shown.firstOrNull { other -> same(other, game).also { if (it == null) unknown.add(other) } == true }
                if (first == null) {
                    shown.add(game)
                    if (unknown.isNotEmpty()) for (one in unknown + game) one.put(UNCOMPARED, true)
                } else {
                    game.put(COPY_OF, first.optString("uri"))
                    copies.getOrPut(first.optString("uri")) { LinkedHashSet() }.add(game.optString("uri"))
                }
            }
            if (shown.size > 1) for ((game, folder) in shown.zip(folderNames(shown.map { it.optString("uri") }))) game.put(COPY_FOLDER, folder)
        }
        val shown = all.filterNot(::isHidden).associateBy { it.optString("uri") }
        // A cart that takes the place of a copy that is gone.
        for (i in 0 until (before?.length() ?: 0)) {
            val old = before!!.optJSONObject(i) ?: continue
            val names = old.optJSONArray(COPIES) ?: continue
            val group = listOf(old.optString("uri")) + (0 until names.length()).map { names.optString(it) }
            val now = group.firstOrNull { it in shown } ?: continue
            copies.getOrPut(now) { LinkedHashSet() }.addAll(group.filter { it !in shown })
        }
        // One cart for each address: a copy that is hidden under another now belongs to that one.
        val hidden = all.filter(::isHidden).associate { it.optString("uri") to it.optString(COPY_OF) }
        for ((uri, list) in copies) {
            val mine = list.filter { hidden[it] == null || hidden[it] == uri }.sorted()
            if (mine.isNotEmpty()) shown[uri]?.put(COPIES, JSONArray(mine))
        }
        return JSONArray(all)
    }

    /** A stored index that no scan compared again: what an earlier one did not hide is not known. */
    fun unread(games: JSONArray): JSONArray {
        val shown = (0 until games.length()).mapNotNull { games.optJSONObject(it) }.filterNot(::isHidden)
        for (group in shown.groupBy(::name).values.filter { it.size > 1 }) for (game in group) game.put(UNCOMPARED, true)
        return games
    }

    /** The (shown, copy) pairs of [after] that [before] did not have: the cart takes over the copy's settings once. */
    fun newPairs(before: JSONArray?, after: JSONArray): List<Pair<String, String>> {
        fun pairs(games: JSONArray?) = (0 until (games?.length() ?: 0)).flatMap { i ->
            val game = games!!.optJSONObject(i)
            val copies = game?.optJSONArray(COPIES)
            (0 until (copies?.length() ?: 0)).map { game!!.optString("uri") to copies!!.optString(it) }
        }
        val known = pairs(before).toHashSet()
        return pairs(after).filter { it !in known }
    }

    /** The shown entries of [all], or the hidden ones. */
    fun part(all: JSONArray, hidden: Boolean): JSONArray {
        val out = JSONArray()
        for (i in 0 until all.length()) all.optJSONObject(i)?.takeIf { isHidden(it) == hidden }?.let { out.put(it) }
        return out
    }

    /** For each address, the folder nearest to the file whose name is not the same in all of them. */
    fun folderNames(uris: List<String>): List<String> {
        val paths = uris.map { uri ->
            val id = try {
                URLDecoder.decode(uri.substringAfter("/document/").replace("+", "%2B"), "UTF-8")
            } catch (_: IllegalArgumentException) {
                uri
            }
            val volume = when (val name = id.substringBefore(':', "")) {
                "" -> ""
                "primary" -> "Internal storage"
                else -> if (name.length == 9 && name[4] == '-') "SD card" else name
            }
            listOf(volume) + id.substringAfter(':').split('/').filter { it.isNotEmpty() }.dropLast(1)
        }
        return paths.map { path ->
            (1..path.size).map { path[path.size - it] to it }.firstOrNull { (folder, up) ->
                folder.isNotEmpty() && paths.any { it.getOrNull(it.size - up) != folder }
            }?.first ?: path.last().ifEmpty { "copy" }
        }
    }
}

/**
 * Whether two entries of a scan are the same game, byte for byte: every file of the set, not only the cue sheet or the
 * playlist. Sizes first; what has the same size is hashed, a big image by samples. The hashes are kept in [cache].
 * Runs on the library scanner; [budgetMs] of reading at most, the rest is for the next scan ([unfinished]).
 */
internal class RomContent(private val cache: File, private val files: Files, private val budgetMs: Long = 8_000L,
                          private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    class Stat(val size: Long, val modified: Long)

    interface Files {
        fun stat(uri: String): Stat?
        fun open(uri: String): InputStream
        /** [length] bytes from [offset], or fewer at the end. */
        fun read(uri: String, offset: Long, length: Int): ByteArray
        /** The address of [path] beside the file [uri], or null when it can't be told. */
        fun beside(uri: String, path: String): String?
    }

    private class FilePart(val uri: String, val size: Long, val modified: Long)

    /** Some copies were not compared for lack of time; [compared]: others were, and are kept, so another scan gets further. */
    var unfinished = false; private set
    var compared = 0; private set

    private var spent = 0L
    private val known: Map<String, List<String>> = try {
        if (cache.isFile) cache.readLines().map { it.split('\t') }.filter { it.size == 4 }.associateBy { it[0] } else emptyMap()
    } catch (_: IOException) {
        emptyMap()
    }
    private val used = LinkedHashMap<String, List<String>>()

    fun same(a: JSONObject, b: JSONObject): Boolean? = try {
        val left = parts(a)
        val right = parts(b)
        when {
            left == null || right == null -> null
            left.map { it.size } != right.map { it.size } -> false
            // Everything, so that the next scan has it.
            else -> {
                val hashes = left.zip(right).map { (x, y) -> hash(x) to hash(y) }
                if (hashes.any { it.first == null || it.second == null }) null else hashes.all { it.first == it.second }
            }
        }
    } catch (_: Exception) {
        null // unreadable: both show
    }

    /** Keeps the hashes that this scan needed. */
    fun save() {
        val lines = used.values.map { it.joinToString("\t") }
        if (lines.isEmpty() && !cache.exists() || lines == known.values.map { it.joinToString("\t") }) return
        try {
            fyi.slot.konkr.saves.AtomicText.write(cache, lines.joinToString("") { "$it\n" })
        } catch (_: IOException) {
        }
    }

    private fun parts(game: JSONObject): List<FilePart>? {
        val discs = game.optJSONArray("discs")
        if (discs != null && discs.length() > 0) {
            val names = game.optJSONArray("disc_names")
            return (0 until discs.length()).flatMap { i ->
                file(discs.optString(i), names?.optString(i).orEmpty().ifEmpty { discs.optString(i) }, null) ?: return null
            }
        }
        val seen = Stat(game.optLong("size", -1), game.optLong("modified", -1))
        return file(game.optString("uri"), game.optString("filename"), seen.takeIf { it.size > 0 })
    }

    /** A file and, for a sheet, the files it names; null when they can't all be told. */
    private fun file(uri: String, name: String, seen: Stat?): List<FilePart>? {
        val stat = seen ?: files.stat(uri) ?: return null
        if (stat.size <= 0) return null
        val own = FilePart(uri, stat.size, stat.modified)
        val inside = when (name.substringAfterLast('.', "").lowercase()) {
            "cue" -> DiscSource.cueFiles(text(own) ?: return null)
            "gdi" -> gdiFiles(text(own) ?: return null)
            "m3u", "ccd", "mds" -> return null // files with rules of their own
            else -> return listOf(own)
        }
        if (inside.isEmpty()) return null
        return listOf(own) + inside.distinct().map { path ->
            val track = files.beside(uri, path) ?: return null
            val size = files.stat(track)?.takeIf { it.size > 0 } ?: return null
            FilePart(track, size.size, size.modified)
        }
    }

    private fun text(part: FilePart): String? =
        if (part.size > MAX_SHEET) null else files.read(part.uri, 0, part.size.toInt()).toString(Charsets.UTF_8)

    private fun hash(part: FilePart): String? {
        val stamp = listOf(part.uri, part.size.toString(), part.modified.toString())
        (used[part.uri] ?: known[part.uri])?.takeIf { part.modified > 0 && it.take(3) == stamp }?.let {
            used[part.uri] = it
            return it[3]
        }
        if (spent >= budgetMs || Thread.currentThread().isInterrupted) {
            unfinished = true
            return null
        }
        val started = clock()
        val md = MessageDigest.getInstance("SHA-256")
        try {
            if (part.size <= FULL_LIMIT) {
                var total = 0L
                files.open(part.uri).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        md.update(buffer, 0, n)
                        total += n
                    }
                }
                if (total != part.size) return null // changed while it was read
            } else {
                // A CHD has checksums of its content in its header; of another image more places are read.
                val chunks = if (part.uri.endsWith(".chd", ignoreCase = true)) 16 else 256
                for (i in 0..chunks) md.update(files.read(part.uri, (part.size - CHUNK) * i / chunks, CHUNK))
            }
        } finally {
            spent += clock() - started
        }
        if (part.modified > 0) compared++ // without a date it is not kept
        val hash = md.digest().joinToString("") { "%02x".format(it) }
        used[part.uri] = stamp + hash
        return hash
    }

    companion object {
        private const val FULL_LIMIT = 64L * 1024 * 1024
        private const val CHUNK = 64 * 1024
        private const val MAX_SHEET = 256 * 1024L

        /** The track files of a GDI: "1 0 4 2352 track01.bin 0", the name quoted when it has spaces. */
        fun gdiFiles(sheet: String): List<String> = sheet.lines().drop(1).mapNotNull { line ->
            Regex("""^\s*\d+\s+\d+\s+\d+\s+\d+\s+(?:"([^"]+)"|(\S+))\s+\d+\s*$""").find(line)
                ?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
        }
    }
}
