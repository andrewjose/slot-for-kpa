package fyi.slot.konkr

import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.util.Locale

/**
 * Lets a label follow its game (label cache, 3.1.2). The shelf still reads only the file
 * named after the ROM's URI ([CartLabelPaths]), so a ROM that is moved, or whose folder is
 * removed and added again, has a new URI and no label. `Labels/index-v1.tsv` remembers
 * which game each label belongs to (identity: platform, file name, size), and [run] hands
 * an existing label and its sidecars to the game's new name before the passes look for one.
 *
 * Rules: a cart that has a label is never written over; a cart whose label was removed
 * while the index knew it gets nothing back; a label another cart of the library still
 * wears is copied, an orphaned one is renamed. Pure Kotlin + java.io: JVM-testable.
 * Label worker only.
 */
internal object LabelAdopt {
    const val INDEX = "index-v1.tsv"
    private const val COVERS = "disc-covers"
    private val SIDECARS = listOf("title", "kind", "picked")
    private val KEY = Regex("[0-9a-f]{16}")

    /** A cart of the library. */
    data class Cart(val uri: String, val platform: String, val filename: String,
                    val size: Long, val modified: Long = -1)

    /** One index line: whose label `Labels/<key>.png` is. */
    data class Entry(val identity: String, val key: String, val uri: String)

    /** A URI an older record still names, with the file's size when it says. */
    data class Orphan(val uri: String, val size: Long? = null)

    /** A label file: what decides between two candidates for one game. */
    data class Label(val picked: Boolean, val mtime: Long)

    data class Move(val fromKey: String, val toKey: String, val oldUri: String,
                    val newUri: String, val copy: Boolean, val modified: Long = -1)

    fun identity(platform: String, filename: String, size: Long): String? {
        if (platform.isBlank() || filename.isBlank() || size <= 0) return null
        val id = "$platform|${filename.lowercase(Locale.ROOT)}|$size"
        return id.takeIf { text -> text.none { it == '\t' || it == '\n' || it == '\r' } }
    }

    private fun identity(cart: Cart) = identity(cart.platform, cart.filename, cart.size)

    /** The index's lines; a torn or foreign one is skipped (a cut URI no longer
     *  matches its key). */
    fun parse(text: String): List<Entry> = text.split('\n').mapNotNull { line ->
        val f = line.split('\t')
        if (f.size != 3 || f[0].isEmpty() || !KEY.matches(f[1]) || CartLabelPaths.key(f[2]) != f[1]) null
        else Entry(f[0], f[1], f[2])
    }

    private fun format(entries: Collection<Entry>): String =
        entries.sortedBy { it.key }.joinToString("") { "${it.identity}\t${it.key}\t${it.uri}\n" }

    /** The file name in a SAF document URI ("…/primary%3ARoms%2FGame.sfc" -> "Game.sfc"). */
    fun fileNameOf(uri: String): String {
        val segment = uri.substringAfterLast('/')
        val decoded = try {
            URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) { segment }
        return decoded.substringAfterLast('/').substringAfterLast(':')
    }

    /**
     * Index lines for labels orphaned before there was an index: an old URI that still has a
     * label, when exactly one cart without one has its file name (and size, if known).
     */
    fun salvage(carts: List<Cart>, orphans: List<Orphan>, labels: Map<String, Label>): List<Entry> {
        val current = carts.mapTo(HashSet()) { CartLabelPaths.key(it.uri) }
        val bare = carts.filter { CartLabelPaths.key(it.uri) !in labels }
            .groupBy { it.filename.lowercase(Locale.ROOT) }
        val out = LinkedHashMap<String, Entry>()
        for (orphan in orphans) {
            val key = CartLabelPaths.key(orphan.uri)
            if (key in current || key !in labels) continue
            val match = bare[fileNameOf(orphan.uri).lowercase(Locale.ROOT)].orEmpty()
                .filter { orphan.size == null || orphan.size == it.size }
                .singleOrNull() ?: continue
            out[key] = Entry(identity(match) ?: continue, key, orphan.uri)
        }
        return out.values.toList()
    }

    /**
     * What to hand over: for each cart with no label that the index has never seen, the
     * label of the same identity under another key (his pick first, then the newest).
     * Copies come before the one rename of their source.
     */
    fun plan(index: List<Entry>, carts: List<Cart>, labels: Map<String, Label>): List<Move> {
        val current = carts.mapTo(HashSet()) { CartLabelPaths.key(it.uri) }
        val seen = index.mapTo(HashSet()) { it.key }
        val byIdentity = index.filter { it.key in labels }.groupBy { it.identity }
        val moves = carts.sortedBy { it.uri }.mapNotNull { cart ->
            val key = CartLabelPaths.key(cart.uri)
            if (key in labels || key in seen) return@mapNotNull null
            val from = byIdentity[identity(cart) ?: return@mapNotNull null].orEmpty()
                .filter { it.key != key }
                .sortedWith(compareByDescending<Entry> { labels.getValue(it.key).picked }
                    .thenByDescending { labels.getValue(it.key).mtime }
                    .thenBy { it.key })
                .firstOrNull() ?: return@mapNotNull null
            Move(from.key, key, from.uri, cart.uri, copy = true, modified = cart.modified)
        }
        return moves.groupBy { it.fromKey }.values.flatMap { group ->
            if (group.first().fromKey in current) group
            else group.dropLast(1) + group.last().copy(copy = false)
        }
    }

    /**
     * The index after this look: every current cart that has a label, carts it already knew
     * whose label is gone (so a removed label is not copied back from a twin), and carts no
     * longer listed whose label is still on disk.
     */
    fun record(previous: List<Entry>, carts: List<Cart>, labels: Map<String, Label>): List<Entry> {
        val known = previous.mapTo(HashSet()) { it.key }
        val out = LinkedHashMap<String, Entry>()
        for (entry in previous) if (entry.key in labels) out[entry.key] = entry
        for (cart in carts) {
            val key = CartLabelPaths.key(cart.uri)
            val id = identity(cart)
            out.remove(key) // the file at this URI is this cart now
            if (id != null && (key in labels || key in known)) out[key] = Entry(id, key, cart.uri)
        }
        return out.values.toList()
    }

    // --------------------------------------------------------------- files ---

    private fun labelsDir(filesDir: File) = File(filesDir, "Labels")

    private fun png(filesDir: File, key: String) = File(labelsDir(filesDir), "$key.png")

    private fun side(filesDir: File, key: String, ext: String) = File(labelsDir(filesDir), "$key.$ext")

    fun labels(filesDir: File): Map<String, Label> =
        labelsDir(filesDir).listFiles().orEmpty()
            .filter { it.extension == "png" && KEY.matches(it.nameWithoutExtension) }
            .associate {
                val key = it.nameWithoutExtension
                key to Label(side(filesDir, key, "picked").exists(), it.lastModified())
            }

    private fun read(filesDir: File): String? = try {
        File(labelsDir(filesDir), INDEX).takeIf { it.isFile }?.readText(Charsets.UTF_8)
    } catch (_: IOException) { null }

    private fun write(filesDir: File, entries: Collection<Entry>) {
        val text = format(entries)
        if (text == read(filesDir)) return
        val dir = labelsDir(filesDir)
        dir.mkdirs()
        val tmp = File(dir, "$INDEX.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(File(dir, INDEX))) tmp.delete()
    }

    /** Redo All Labels that keeps his picks: the index keeps their lines only. */
    fun retain(filesDir: File, text: String?, keys: Set<String>) {
        val kept = parse(text.orEmpty()).filter { it.key in keys }
        if (kept.isNotEmpty()) write(filesDir, kept)
    }

    /** The index file's text, to hand back to [retain] after the labels are cleared. */
    fun snapshot(filesDir: File): String? = read(filesDir)

    private fun copy(from: File, to: File) {
        val tmp = File(to.parentFile, to.name + ".tmp")
        from.copyTo(tmp, overwrite = true)
        tmp.setLastModified(from.lastModified())
        if (!tmp.renameTo(to)) {
            tmp.delete()
            throw IOException("Could not write ${to.name}")
        }
    }

    /**
     * One hand-over. The sidecars are copied first and the picture moves last but one, so a
     * cut-off run leaves the source whole and is simply done again. False when skipped.
     */
    private fun apply(filesDir: File, move: Move): Boolean {
        val source = png(filesDir, move.fromKey)
        val target = png(filesDir, move.toKey)
        if (!source.isFile || target.exists()) return false
        for (ext in SIDECARS) {
            val to = side(filesDir, move.toKey, ext)
            to.delete()
            val from = side(filesDir, move.fromKey, ext)
            if (from.exists()) from.copyTo(to)
        }
        // Again: a label picked for this cart meanwhile is never written over.
        if (target.exists()) return false
        if (move.copy) copy(source, target)
        else if (!source.renameTo(target)) return false
        if (!move.copy) for (ext in SIDECARS) side(filesDir, move.fromKey, ext).delete()
        val cover = File(File(filesDir, COVERS), "${move.fromKey}.png")
        val newCover = File(File(filesDir, COVERS), "${move.toKey}.png")
        if (cover.isFile && !newCover.exists()) {
            if (move.copy) copy(cover, newCover) else cover.renameTo(newCover)
        }
        return true
    }

    /**
     * The whole look: hand labels to the carts that moved, let the passes carry their records
     * over ([carry]) and write the index. `orphans` is only asked before the first index.
     * Returns the hand-overs done.
     */
    fun run(filesDir: File, carts: List<Cart>, orphans: () -> List<Orphan>,
            carry: (List<Move>) -> Unit): List<Move> {
        // A library that isn't there yet says nothing about which labels are orphaned.
        if (carts.isEmpty()) return emptyList()
        // A label set aside by a cut-off rescrape is back before anything is judged missing.
        LabelRescrape.recoverAll(filesDir)
        val before = labels(filesDir)
        val previous = read(filesDir)?.let(::parse) ?: salvage(carts, orphans(), before)
        val done = plan(previous, carts, before).filter {
            try { apply(filesDir, it) } catch (_: IOException) { false }
        }
        if (done.isNotEmpty()) carry(done)
        write(filesDir, record(previous, carts, labels(filesDir)))
        return done
    }
}
