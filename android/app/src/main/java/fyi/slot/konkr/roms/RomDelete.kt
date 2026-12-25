package fyi.slot.konkr.roms

import fyi.slot.konkr.RomCopies
import org.json.JSONArray
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/*
 * Deleting a game from the shelf (docs/test21-spec/SPEC.md 2): which files, is there another copy, what is recorded.
 * No Android and no deleting here; RomDeleteUi does both. The rule of this file: when in doubt, a file stays.
 */

/** One entry of the library's index: a cart, or a hidden identical copy of one ([copyOf]). */
internal data class RomDeleteCart(
    val uri: String,
    val title: String,
    val filename: String,
    val platform: String,
    val discs: List<String> = emptyList(),
    val copyOf: String = "",
    /** As of the last scan; not above 0 when unknown. */
    val size: Long = -1L,
    val modified: Long = -1L,
)

/** One entry of a ROM folder now. */
internal data class RomDoc(val uri: String, val name: String, val size: Long, val mtime: Long, val dir: Boolean = false)

/** The ROM folders, read only. */
internal interface RomDeleteSource {
    /** The folder the file at [uri] lies in, or null when that can't be told. */
    fun folderOf(uri: String): String?

    /** Everything in [folder] itself (sub-folders as entries, whose address is a [folder] too), or null when it can't be listed. */
    fun list(folder: String): List<RomDoc>?

    /** All of a sheet's bytes, or null when it can't be read. */
    fun read(file: RomDoc): ByteArray?
}

/** One file to delete. [copy]: the place of its game copy in the chosen ones. */
internal data class RomDeleteFile(val doc: RomDoc, val copy: Int) {
    val place: String get() = RomDelete.place(doc.uri)
}

internal sealed class RomDeleteWork {
    /** The files in the order they go. */
    class Ready(val files: List<RomDeleteFile>) : RomDeleteWork() {
        val bytes: Long get() = files.sumOf { it.doc.size.coerceAtLeast(0L) }
    }

    /** Nothing may be deleted, and why. */
    class Refused(val why: String) : RomDeleteWork()
}

internal object RomDelete {
    const val MAX_SHEET = 256 * 1024L
    const val GONE = "The game's file is not there any more. Refresh the library."
    const val NOT_LISTED = "The game's folder can't be read. Nothing was deleted."
    const val IS_FOLDER = "This is a folder, not a game file. Nothing was deleted."
    const val NOT_A_ROM = "This file looks like a save, not a game. Nothing was deleted."
    const val TRANSFERRING = "It is being transferred. Cancel that first."
    const val COPY_GONE = "The copy that was to stay is not complete any more. Nothing was deleted."
    const val CHANGED = "The files changed. Nothing was deleted."

    /** Sheets whose text names other files; a `.ccd` or `.mds` names them by its own name. */
    private val TEXT_SHEETS = setOf("m3u", "cue", "gdi")
    private val DISC_SHEETS = setOf("cue", "gdi", "ccd", "mds")

    /** Saves, states, memory cards, cheats and patches: never deleted, even when a sheet names one. */
    private val saves: IgnoreSet by lazy {
        IgnoreSet(IgnoreRules.parse(IgnoreRules.DEVICE_DEFAULTS, "device-default").rules)
    }

    fun unreadableSheet(name: String) = "\"$name\" can't be read, so slot. can't tell which files belong to which game. Nothing was deleted."

    // ------------------------------------------------------------------------------------------ the library

    fun library(games: JSONArray): List<RomDeleteCart> = (0 until games.length()).mapNotNull { games.optJSONObject(it) }.map { g ->
        val discs = g.optJSONArray("discs")
        RomDeleteCart(g.optString("uri"), g.optString("title"), g.optString("filename"), g.optString("platform"),
            (0 until (discs?.length() ?: 0)).map { discs!!.optString(it) }.filter { it.isNotEmpty() },
            g.optString(RomCopies.COPY_OF), g.optLong("size", -1L), g.optLong("modified", -1L))
    }

    /** The cart at [uri] first, then its identical copies in other folders. Empty when the library doesn't have it. */
    fun copies(library: List<RomDeleteCart>, uri: String): List<RomDeleteCart> {
        val cart = library.firstOrNull { it.uri == uri } ?: return emptyList()
        val shown = cart.copyOf.ifEmpty { cart.uri }
        return listOf(cart) + library.filter { it.uri != uri && (it.uri == shown || it.copyOf == shown) }
    }

    // ------------------------------------------------------------------------------------------ which files

    /** The same file through any ROM folder: its document id, without the tree it was found in. */
    fun place(uri: String): String {
        val id = uri.substringAfter("/document/", "")
        if (id.isEmpty()) return romKey(uri)
        return romKey(try { URLDecoder.decode(id.replace("+", "%2B"), "UTF-8") } catch (e: IllegalArgumentException) { id })
    }

    /** [place] of a [RomLocalFile.ref] ([RomTargets]); [internal] is the folder of the device's own storage. */
    fun placeOfRef(ref: String, internal: String): String {
        if (ref.startsWith("content://")) {
            val rel = ref.substringAfter('\n', "")
            val tree = ref.substringBefore('\n').substringAfter("/tree/", "")
            val id = try { URLDecoder.decode(tree.replace("+", "%2B"), "UTF-8") } catch (e: IllegalArgumentException) { tree }
            return romKey(if (id.endsWith(":") || id.isEmpty()) id + rel else "$id/$rel")
        }
        val own = internal.trimEnd('/') + "/"
        if (ref.startsWith(own)) return romKey("primary:" + ref.substring(own.length))
        val card = ref.removePrefix("/storage/")
        return if (card != ref && card.contains('/')) romKey(card.substringBefore('/') + ":" + card.substringAfter('/')) else romKey(ref)
    }

    private fun ext(name: String): String = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    private fun stem(name: String): String = romKey(name.substringBeforeLast('.', name))

    /** A folder with what its sheets say. [units] are without the playlists ([pick] has their rule). Names stand as `f/<name>`: [RomUnits] wants a folder in front. */
    private class Folder(val byKey: Map<String, RomDoc>, val units: List<RomUnit>, val members: Map<String, List<String>>, val odd: Map<String, String>)

    private class Refuse(val why: String) : Exception(why)

    /** Text of a sheet, and whether it was UTF-8; null for what is no text at all. */
    private fun text(bytes: ByteArray): Pair<String, Boolean>? {
        val t = try {
            Pair(Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(), true)
        } catch (e: CharacterCodingException) {
            Pair(String(bytes, Charsets.ISO_8859_1), false)
        }
        return if (t.first.contains('\u0000')) null else Pair(t.first.removePrefix("\uFEFF"), t.second)
    }

    private fun folder(entries: List<RomDoc>, source: RomDeleteSource): Folder {
        val files = entries.filter { !it.dir }
        val byKey = files.associateBy { romKey("f/" + it.name) }
        val texts = HashMap<String, String>()
        val members = HashMap<String, List<String>>()
        val odd = HashMap<String, String>()
        for (f in files) {
            val e = ext(f.name)
            if (e !in TEXT_SHEETS && e !in DISC_SHEETS) continue
            val path = "f/" + f.name
            var utf8 = true
            if (e in TEXT_SHEETS) {
                if (f.size > MAX_SHEET) throw Refuse(unreadableSheet(f.name))
                val bytes = source.read(f) ?: throw Refuse(unreadableSheet(f.name))
                val t = text(bytes) ?: throw Refuse(unreadableSheet(f.name))
                texts[path] = t.first
                utf8 = t.second
            }
            val named = RomUnits.sheetMembers(path, texts[path] ?: "").map { romKey(it) }
            members[romKey(path)] = named
            // A name in an unknown encoding that matches no file here: it may be any of them.
            if (!utf8 && named.any { it !in byKey }) odd[romKey(path)] = f.name
        }
        return Folder(byKey, RomUnits.group(files.filter { ext(it.name) != "m3u" }.map { "f/" + it.name }, texts), members, odd)
    }

    /**
     * The files of [chosen] (copies of one game, the shelf's first) in the order they go: one copy after the other,
     * the shown cart's last; in each the tracks, then the discs, the sheets, and the copy's own file at the end, so
     * that after a failure the cart is still there. Everything else in [library] stays, with every file it needs.
     */
    fun work(chosen: List<RomDeleteCart>, library: List<RomDeleteCart>, source: RomDeleteSource): RomDeleteWork = try {
        RomDeleteWork.Ready(files(chosen, library, source))
    } catch (e: Refuse) {
        RomDeleteWork.Refused(e.why)
    }

    private fun files(chosen: List<RomDeleteCart>, library: List<RomDeleteCart>, source: RomDeleteSource): List<RomDeleteFile> {
        val own = chosen.mapTo(HashSet()) { place(it.uri) }
        // The files of every other game on the shelf, and of the copies that were not chosen.
        val others = library.filter { place(it.uri) !in own }.flatMapTo(HashSet()) { g -> (g.discs + g.uri).map { place(it) } }
        val listings = HashMap<String, List<RomDoc>>()
        val folders = HashMap<String, Folder>()
        val out = LinkedHashMap<String, Pair<RomDeleteFile, Int>>()
        for ((copy, cart) in chosen.withIndex()) {
            val mine = place(cart.uri)
            val discs = cart.discs.mapTo(HashSet()) { place(it) }
            val seeds = HashMap<String, MutableSet<String>>()
            for (uri in (listOf(cart.uri) + cart.discs).distinct()) {
                val at = source.folderOf(uri) ?: throw Refuse(NOT_LISTED)
                val entries = listings.getOrPut(at) { source.list(at) ?: throw Refuse(NOT_LISTED) }
                val seed = entries.firstOrNull { place(it.uri) == place(uri) }
                if (seed == null) {
                    // A disc may be gone already (a delete that stopped half way); the cart itself may not.
                    if (place(uri) == mine) throw Refuse(GONE)
                    continue
                }
                if (seed.dir) throw Refuse(IS_FOLDER)
                seeds.getOrPut(at) { HashSet() }.add(romKey("f/" + seed.name))
            }
            for ((at, names) in seeds) {
                val folder = folders.getOrPut(at) { folder(listings.getValue(at), source) }
                for (key in pick(folder, names, mine, others)) {
                    val doc = folder.byKey.getValue(key)
                    val p = place(doc.uri)
                    val rank = when {
                        p == mine -> 4
                        ext(doc.name) == "m3u" -> 3
                        ext(doc.name) in DISC_SHEETS -> 2
                        p in discs -> 1
                        else -> 0
                    }
                    if (p !in out) out[p] = Pair(RomDeleteFile(doc, copy), rank)
                }
            }
            if (mine !in out) throw Refuse(NOT_A_ROM)
        }
        return out.values.sortedWith(compareByDescending<Pair<RomDeleteFile, Int>> { it.first.copy }.thenBy { it.second }
            .thenBy { it.first.place }).map { it.first }
    }

    /** The files of [folder] (by key) that go with the [seeds] in it; [mine] is the place of the copy's own file. */
    private fun pick(folder: Folder, seeds: Set<String>, mine: String, others: Set<String>): Set<String> {
        val take = HashSet<String>()
        // "Game.ccd" beside "Game.cue" is another sheet of the same image, not another game.
        val stems = seeds.filter { ext(it) in DISC_SHEETS }.mapTo(HashSet()) { stem(it) }
        for (u in folder.units) {
            val keys = u.files.map { romKey(it) }
            if (keys.any { it in seeds }) {
                // Only the names look alike there ("Game (Disc 1).png" too): the library knows the discs.
                take.addAll(if (u.kind == "discs") keys.filter { it in seeds } else keys)
            } else if (u.kind in DISC_SHEETS && stem(romKey(u.primary)) in stems) take.addAll(keys)
        }
        take.addAll(seeds)
        fun placeOf(key: String) = place(folder.byKey.getValue(key).uri)
        take.removeAll { key -> placeOf(key).let { it != mine && it in others } || saves.check(key.substringAfter('/'), false).ignored }
        // A playlist brings no file along: it may name other games. One that names nothing but this game's files goes too.
        val lists = folder.members.filterKeys { ext(it) == "m3u" && it !in seeds && placeOf(it) !in others }
        fun ours(list: String) = lists.getValue(list).let { named -> named.isNotEmpty() && named.all { it in take } }
        take.addAll(lists.keys.filter { ours(it) })
        // What a sheet that stays names, stays: until nothing more is held back.
        while (true) {
            val held = folder.members.filterKeys { it !in take }.values.flatten().toHashSet()
            val back = take.filter { (it in held && placeOf(it) != mine) || (it in lists && !ours(it)) }
            if (back.isEmpty()) break
            take.removeAll(back.toSet())
        }
        val alone = take.all { placeOf(it) == mine }
        folder.odd.entries.firstOrNull { it.key in take || !alone }?.let { throw Refuse(unreadableSheet(it.value)) }
        return take
    }

    /** True when nothing changed since [confirmed]: the same files, sizes and dates. */
    fun same(confirmed: List<RomDeleteFile>, now: List<RomDeleteFile>): Boolean {
        fun facts(l: List<RomDeleteFile>) = l.map { Triple(it.place, it.doc.size, it.doc.mtime) }.toSet()
        return facts(confirmed) == facts(now)
    }

    /**
     * Whether a copy that was not chosen is really there and still what the library compared: its own file has the
     * size and date of the last scan, and every disc and every file that its sheets name is found, not empty, and not
     * one of the files that go ([going], by place).
     */
    fun stays(cart: RomDeleteCart, library: List<RomDeleteCart>, source: RomDeleteSource, going: Set<String> = emptySet()): Boolean {
        val own = (work(listOf(cart), library, source) as? RomDeleteWork.Ready)?.files?.map { it.doc } ?: return false
        val file = own.firstOrNull { place(it.uri) == place(cart.uri) } ?: return false
        if (file.size <= 0L || file.size != cart.size || (cart.modified > 0L && file.mtime != cart.modified)) return false
        if (own.any { it.size == 0L || place(it.uri) in going }) return false
        val here = own.mapTo(HashSet()) { place(it.uri) }
        return cart.discs.all { place(it) in here } && own.all { complete(it, source, going) }
    }

    /** Every file that [sheet] names is there. True for a file that is no sheet. */
    private fun complete(sheet: RomDoc, source: RomDeleteSource, going: Set<String>): Boolean {
        val e = ext(sheet.name)
        if (e !in TEXT_SHEETS && e !in DISC_SHEETS) return true
        val text = if (e in TEXT_SHEETS) source.read(sheet)?.let { text(it) }?.first ?: return false else ""
        if (text.contains("../") || text.contains("..\\")) return false // outside its folder: can't be told
        val named = RomUnits.sheetMembers("f/" + sheet.name, text)
        if (named.isEmpty()) return false
        val at = source.folderOf(sheet.uri) ?: return false
        return named.all { path ->
            var entries: List<RomDoc> = source.list(at) ?: return false
            val steps = path.split('/').drop(1)
            for (dir in steps.dropLast(1)) {
                val next = entries.firstOrNull { it.dir && it.name.equals(dir, ignoreCase = true) } ?: return false
                entries = source.list(next.uri) ?: return false
            }
            entries.any { !it.dir && it.name.equals(steps.last(), ignoreCase = true) && it.size != 0L && place(it.uri) !in going }
        }
    }

    /** [stays], asked again right before the delete: null, or why not. [uri] null: no copy was said to stay. */
    fun stayedAway(uri: String?, library: List<RomDeleteCart>, source: RomDeleteSource, going: Set<String>): String? {
        if (uri == null) return null
        val cart = library.firstOrNull { it.uri == uri }
        return if (cart != null && stays(cart, library, source, going)) null else COPY_GONE
    }

    /** Deletes in order; a copy stops at its first failure, the other copies go on. Returns the files that are gone. */
    fun run(files: List<RomDeleteFile>, delete: (RomDeleteFile) -> Boolean): List<RomDeleteFile> {
        val gone = ArrayList<RomDeleteFile>()
        val stopped = HashSet<Int>()
        for (f in files) {
            if (f.copy in stopped) continue
            if (try { delete(f) } catch (e: Exception) { false }) gone.add(f) else stopped.add(f.copy)
        }
        return gone
    }
}

/** A file to delete with its server path, or null when it lies in no folder that ROM Sync knows. */
internal class RomDeleteMapped(val file: RomDeleteFile, val local: RomLocalFile?, val path: String? = local?.path)

/** What the server says about the files to delete. Only [SAFE] is good news. */
internal enum class RomServerCopy { SAFE, DIFFERENT, PARTIAL, ONLY, UNCHECKED, NO_SERVER }

internal object ServerCopy {
    private enum class One { EQUAL, DIFFERENT, MISSING, UNKNOWN }

    /**
     * [data] null: no list. [fresh]: it was fetched just now. [hash]: the content hash of the file here, null when
     * it can't be read. [moved]: the file's date is another one than at its last sync; a sampled hash (big files)
     * does not see every change, so it proves nothing then.
     */
    fun of(server: Boolean, data: RomIndexData?, fresh: Boolean, files: List<RomDeleteMapped>,
           hash: (RomDeleteMapped) -> String?, moved: (RomDeleteMapped) -> Boolean = { false }): RomServerCopy {
        if (!server) return RomServerCopy.NO_SERVER
        if (data == null || !fresh || !data.complete || files.isEmpty()) return RomServerCopy.UNCHECKED
        val byKey = data.files.associateBy { romKey(it.path) }
        val twins = twins(data)
        fun look(f: RomDeleteMapped): One {
            val path = f.path ?: return One.MISSING
            val there = listOfNotNull(byKey[romKey(path)]) + twins.find(path)
            if (there.isEmpty()) return One.MISSING
            val sized = there.filter { it.size == f.file.doc.size }
            if (sized.isEmpty()) return One.DIFFERENT
            if (sized.all { it.hash == null }) return One.UNKNOWN
            val mine = hash(f) ?: return One.UNKNOWN
            if (sized.any { it.hash != null && it.hash.equals(mine, ignoreCase = true) }) {
                return if (mine.startsWith("samp1:", ignoreCase = true) && moved(f)) One.UNKNOWN else One.EQUAL
            }
            return if (sized.any { it.hash == null }) One.UNKNOWN else One.DIFFERENT
        }
        val found = files.map { it to look(it) }
        // Two chosen copies are the same game: a file of one that the server has stands for the other's.
        val equal = found.filter { it.second == One.EQUAL }.map { it.first.file }
        val all = found.map { (f, one) ->
            val twin = one == One.MISSING && equal.any { it.copy != f.file.copy && it.doc.size == f.file.doc.size &&
                it.doc.name.equals(f.file.doc.name, ignoreCase = true) }
            if (twin) One.EQUAL else one
        }
        return when {
            all.all { it == One.MISSING } -> RomServerCopy.ONLY
            One.MISSING in all -> RomServerCopy.PARTIAL
            One.DIFFERENT in all -> RomServerCopy.DIFFERENT
            One.UNKNOWN in all -> RomServerCopy.UNCHECKED
            else -> RomServerCopy.SAFE
        }
    }

    fun twins(data: RomIndexData?): RomSystems.Twins<RomServerFile> {
        val files = data?.files.orEmpty()
        return RomSystems.Twins(files, RomSystems.realNested(files.map { it.path })) { it.path }
    }
}

/**
 * What ROM Sync remembers of a delete. [before] runs before the first file goes, so that no pass fetches the game
 * again; [after] takes back what was recorded for files that are still there.
 *
 * [staying]: server paths that another file on this device has (the same folder in a second ROM folder): theirs, not
 * ours to record.
 */
internal class RomDeleteRecords(files: List<RomDeleteMapped>, data: RomIndexData?, staying: Set<String>) {
    /** By file: its server path, then the same file under other folder names of its shelf on the server. */
    private val paths: Map<RomDeleteFile, List<String>> = ServerCopy.twins(data).let { twins ->
        val held = staying.mapTo(HashSet()) { romKey(it) }
        files.associate { m ->
            val p = m.path
            m.file to (if (p == null || romKey(p) in held) emptyList() else (listOf(p) + twins.find(p).map { it.path }).distinctBy { romKey(it) })
        }
    }
    private val added = HashSet<String>()

    /** Every path that is recorded. */
    val all: Set<String> = paths.values.flatten().mapTo(HashSet()) { romKey(it) }

    fun before(store: RomSyncStore, stamp: String) {
        store.editRemoved { removed ->
            for ((f, list) in paths) for (p in list) if (!removed.has(p)) {
                removed.record(RomRemovedEntry(p, f.doc.size, null, stamp, "app"))
                added.add(romKey(p))
            }
            added.isNotEmpty()
        }
    }

    /** [gone]: the files that were deleted. Returns their paths, for the Needs You list. */
    fun after(store: RomSyncStore, gone: Collection<RomDeleteFile>): List<String> {
        val done = gone.toHashSet()
        val left = paths.filterKeys { it in done }.values.flatten()
        val keys = left.mapTo(HashSet()) { romKey(it) }
        val back = added.filter { it !in keys }
        if (back.isNotEmpty()) store.editRemoved { removed -> back.count { removed.forget(it) } > 0 }
        // The recorded server stays as it is (null): no base of another file is touched.
        val own = paths.filterKeys { it in done }.values.mapNotNull { it.firstOrNull() }
        if (own.isNotEmpty()) store.editIndex(null) { index -> own.count { index.remove(it) != null } > 0 }
        return left
    }
}
