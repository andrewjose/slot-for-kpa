package fyi.slot.konkr.saves

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Library > Clean Up Save Names.
 *
 * SaveNames.tsv never forgets a ROM, so a game whose plain save name was once taken by a ROM that
 * has since been moved or deleted keeps a "Name [1a2b3c4d]" save name forever (and then does not
 * match the same game on another device). The Rust side ([plan]) finds the games that only have
 * the hashed name because of such absent ROMs; this class does the file part:
 *
 *  - [preview] asks for the plan and checks, per game, whether anything already exists under the
 *    plain name in ANY folder that can hold it: saves in the save folder or slot.'s private
 *    Saves/, states (and their .png pictures) in slot.'s private States/ or the states folder, for
 *    the game's core AND every other core of its save family (mGBA/gpSP/Gambatte, FCEUmm/Nestopia,
 *    Snes9x/bsnes, Genesis Plus GX/PicoDrive: the cores that move saves between each other). A
 *    folder that cannot be listed counts as "exists". Those games are "needs your choice" and are
 *    left alone. A plain-name file that is a byte-for-byte copy of its hashed twin is our own copy
 *    from an earlier unfinished run and does not block.
 *  - [execute] COPIES the hashed-name files to the plain name, create-only. Nothing is ever
 *    overwritten and nothing is deleted (the hashed files stay where they are). Only when every
 *    copy of a game succeeded is that game handed to [apply], which edits SaveNames.tsv. Copies
 *    already made stay when a later step fails; the next preview recognises them as ours, so the
 *    game is never stuck behind its own leftovers.
 *
 * Calls are blocking; run them on the game loader.
 */
internal class SaveNameCleanup(
    private val places: (LibraryGame) -> List<Place>,
    private val plan: (libraryJson: String) -> String,
    private val apply: (fixesJson: String) -> String,
    private val isPlaying: () -> Boolean = { false },
    /** Called on the loader thread with each game that really got its plain name (cloud bookkeeping). */
    private val onRenamed: (LibraryGame, Fix) -> Unit = { _, _ -> },
    /**
     * The plain-name files this tool created and has not yet committed with a rename, with the size and sha-256 of
     * the bytes it wrote. A file in it is our leftover ONLY while it still holds exactly those bytes (or a strict
     * prefix of them: a short write), so a file the game has written to since never counts as ours.
     */
    private val journal: CleanupJournal = MemoryCleanupJournal(),
) {
    /**
     * A folder that can hold a game's files. [states] picks the state-file naming rule; [core] is
     * the save folder name of the core whose files live there (its extras, such as Geolith's .nv,
     * decide which save files count); null means the game's own core.
     */
    class Place(val store: SaveStore, val dir: String, val states: Boolean, val core: String? = null, val label: String = "") {
        /** The journal key of file [name]: the store's REAL identity (path or tree URI), never a label that survives a folder change. */
        fun key(name: String) = "${store.identity.ifEmpty { label }}|$dir/$name"
    }

    /** What the native planner returns for one game. */
    data class Fix(
        val family: String,
        val uri: String,
        val stem: String,
        val hashed: String,
        val plain: String,
        val stale: List<String>,
    )

    /** [overwrite]: [to] is a leftover of ours from an earlier run (journal): replaced by a fresh copy. */
    class Copy(val place: Place, val from: String, val to: String, val overwrite: Boolean = false)

    /** [plainKeys]: the journal keys of every plain-name file of the game found or planned in any place. */
    class Item(val game: LibraryGame, val fix: Fix, val copies: List<Copy>, val blocked: Boolean, val plainKeys: List<String> = emptyList())

    class Preview(val items: List<Item>) {
        val ready: List<Item> get() = items.filter { !it.blocked }
        val needsChoice: List<Item> get() = items.filter { it.blocked }

        /** How many forgotten ROMs the ready games would drop. */
        val forgotten: Int get() = ready.flatMap { it.fix.stale }.toSet().size
    }

    class Result(
        val renamed: List<LibraryGame>,
        val needsChoice: List<LibraryGame>,
        val failed: List<LibraryGame>,
        /** A game was running: nothing was copied or changed. */
        val gameRunning: Boolean = false,
    )

    fun preview(games: List<LibraryGame>): Preview {
        val fixes = parseFixes(plan(libraryJson(games)))
        val items = ArrayList<Item>()
        for (fix in fixes) {
            val game = games.firstOrNull { it.uri == fix.uri } ?: continue
            if (game.saveStem != fix.hashed) continue
            items.add(classify(game, fix))
        }
        return Preview(items)
    }

    private fun classify(game: LibraryGame, fix: Fix): Item {
        val copies = ArrayList<Copy>()
        val plainKeys = ArrayList<String>()
        var blocked = false
        val mine = journal.load()
        for (place in places(game)) {
            val entries = try {
                place.store.list(place.dir).filter { !it.isDir }
            } catch (e: Exception) {
                // Cannot see the folder (no permission, card not mounted): cannot prove the plain name is free.
                blocked = true
                continue
            }
            val plainNames = entries.map { it.name }.filter { owns(place, game, fix.plain, it) }
            val hashedNames = entries.map { it.name }.filter { owns(place, game, fix.hashed, it) }
            val ourCopies = HashSet<String>()
            val leftovers = HashSet<String>()
            for (name in plainNames) {
                plainKeys.add(place.key(name))
                val twin = fix.hashed + name.substring(fix.plain.length)
                if (twin in hashedNames && sameBytes(place, name, twin)) ourCopies.add(name.lowercase())
                else if (isLeftover(place, name, twin.takeIf { it in hashedNames }, mine[place.key(name)])) leftovers.add(name.lowercase())
                else blocked = true
            }
            for (name in hashedNames) {
                val target = fix.plain + name.substring(fix.hashed.length)
                when {
                    target.lowercase() in ourCopies -> {}
                    target.lowercase() in leftovers -> {
                        val actual = plainNames.first { it.lowercase() == target.lowercase() }
                        copies.add(Copy(place, name, actual, overwrite = true))
                    }
                    else -> {
                        copies.add(Copy(place, name, target))
                        plainKeys.add(place.key(target))
                    }
                }
            }
        }
        return Item(game, fix, copies, blocked, plainKeys.distinct())
    }

    /** What a preview item would do, to see whether it changed: every copy (place, from, to, overwrite) and the verdict. */
    private fun signature(item: Item): List<String> =
        item.copies.map { "${it.place.key(it.from)}>${it.to}:${it.overwrite}" }.sorted() + "blocked=${item.blocked}"

    private fun limitOf(place: Place) = if (place.states) SaveArchiveReader.MAX_STATE else SaveKinds.MAX_SAVE

    /**
     * Whether the plain-name file [name] is a leftover of ours: the journal has an entry for it and it still holds
     * exactly the bytes we wrote, or a strict prefix of them (a short write; proven against the hashed twin while
     * the twin still holds those bytes). Anything else, a game's own progress included, is not ours.
     */
    private fun isLeftover(place: Place, name: String, twin: String?, entry: JournalEntry?): Boolean {
        if (entry == null) return false
        return try {
            val cur = place.store.read(SaveStorePaths.join(place.dir, name), limitOf(place)) ?: return false
            // The entry we were about to write, or (an overwrite that may not have happened) the one it replaces.
            if (cur.size.toLong() == entry.size && sha256Hex(cur) == entry.sha) return true
            entry.old?.let { o -> if (cur.size.toLong() == o.size && sha256Hex(cur) == o.sha) return true }
            if (cur.size.toLong() >= entry.size || twin == null) return false
            val t = place.store.read(SaveStorePaths.join(place.dir, twin), limitOf(place)) ?: return false
            t.size.toLong() == entry.size && sha256Hex(t) == entry.sha && t.copyOfRange(0, cur.size).contentEquals(cur)
        } catch (e: Exception) {
            false
        }
    }

    /** Whether the two files of [place] hold the same bytes (an unreadable or oversized file is "different"). */
    private fun sameBytes(place: Place, a: String, b: String): Boolean = try {
        val limit = if (place.states) SaveArchiveReader.MAX_STATE else SaveKinds.MAX_SAVE
        val x = place.store.read(SaveStorePaths.join(place.dir, a), limit)
        val y = place.store.read(SaveStorePaths.join(place.dir, b), limit)
        x != null && y != null && x.contentEquals(y)
    } catch (e: Exception) {
        false
    }

    /** Whether [name] is one of the files a game with save stem [stem] has in [place] (stem compared without case). */
    private fun owns(place: Place, game: LibraryGame, stem: String, name: String): Boolean {
        if (place.states) {
            if (name.length < stem.length) return false
            return stateMatches(name.substring(0, stem.length), name) &&
                name.substring(0, stem.length).equals(stem, ignoreCase = true)
        }
        return SaveKinds.extsFor(place.core ?: game.core).any { ext -> name.equals("$stem.$ext", ignoreCase = true) }
    }

    fun execute(preview: Preview): Result {
        // A running game keeps writing under the hashed name: copying now would hand the next launch a stale copy.
        if (isPlaying()) return Result(emptyList(), preview.needsChoice.map { it.game }, preview.ready.map { it.game }, gameRunning = true)
        val renamed = ArrayList<LibraryGame>()
        val failed = ArrayList<LibraryGame>()
        val fixes = ArrayList<Fix>()
        val fixed = ArrayList<Item>()
        var running = false
        for (item in preview.ready) {
            if (running || isPlaying()) {
                running = true
                failed.add(item.game)
            } else {
                // The preview may be stale (a state was pulled, a save written, a folder changed since): look again
                // now, and only go on when nothing differs from what the player saw.
                val fresh = try { classify(item.game, item.fix) } catch (e: Exception) { null }
                if (fresh == null || fresh.blocked || signature(fresh) != signature(item)) {
                    failed.add(item.game)
                } else if (copyAll(fresh)) {
                    fixes.add(fresh.fix)
                    fixed.add(fresh)
                } else {
                    failed.add(item.game)
                }
            }
        }
        if (fixes.isNotEmpty()) {
            val done = try {
                parseUris(apply(fixesJson(fixes)))
            } catch (e: Exception) {
                // SaveNames.tsv may or may not have been written: the games count as failed, but each one may have
                // been renamed, so the cloud bookkeeping runs for all of them (it only makes the next sync ask).
                for (item in fixed) try { onRenamed(item.game, item.fix) } catch (x: Exception) { /* bookkeeping only */ }
                emptySet()
            }
            for (item in fixed) {
                if (item.game.uri in done) {
                    renamed.add(item.game)
                    // The game owns its plain names now: no journal key of any of them may survive (a later ROM
                    // change must not make a file the game wrote look like our leftover).
                    journal.remove(item.plainKeys + item.copies.map { it.place.key(it.to) })
                    try { onRenamed(item.game, item.fix) } catch (e: Exception) { /* bookkeeping only */ }
                } else failed.add(item.game)
            }
        }
        return Result(renamed, preview.needsChoice.map { it.game }, failed, gameRunning = running)
    }

    /**
     * Copies every file of [item]; false when any copy could not be made. Copies already made stay: they are
     * byte-for-byte twins of the hashed files, which the next preview recognises as ours (they do not block).
     */
    private fun copyAll(item: Item): Boolean {
        for (copy in item.copies) {
            val key = copy.place.key(copy.to)
            var bytes: ByteArray? = null
            var oldEntry: JournalEntry? = null
            try {
                val store = copy.place.store
                val from = SaveStorePaths.join(copy.place.dir, copy.from)
                val to = SaveStorePaths.join(copy.place.dir, copy.to)
                val limit = limitOf(copy.place)
                bytes = store.read(from, limit) ?: return false
                val entry = JournalEntry(bytes.size.toLong(), sha256Hex(bytes))
                if (copy.overwrite) {
                    // A leftover of ours: replaced only while it STILL holds what we wrote (the game may have used it).
                    val twin = copy.from
                    oldEntry = journal.load()[key]
                    val old = oldEntry
                    if (!isLeftover(copy.place, copy.to, twin, old)) {
                        journal.remove(listOf(key))
                        return false
                    }
                    // Both entries stay accepted until the write is confirmed: a crash in between leaves either file.
                    journal.put(key, entry.copy(old = oldEntry?.copy(old = null)))
                    if (!store.write(to, bytes, createOnly = false)) {
                        cleanKey(copy.place, to, key, bytes, oldEntry, copy.from, allowPrefix = true)
                        return false
                    }
                    journal.put(key, entry) // confirmed: collapse to the new entry
                } else {
                    // Write the intent down first: a crash or a short SAF write after this still counts as ours.
                    journal.put(key, entry)
                    if (!store.write(to, bytes, createOnly = true)) {
                        // Someone else made the target meanwhile: not ours unless it is the same content.
                        if (store.read(to, limit)?.contentEquals(bytes) != true) {
                            journal.remove(listOf(key))
                            return false
                        }
                    }
                }
                val mtime = store.stat(from)?.mtime ?: 0L
                if (mtime > 0) store.setMtime(to, mtime)
            } catch (e: Exception) {
                cleanKey(copy.place, SaveStorePaths.join(copy.place.dir, copy.to), key, bytes, oldEntry, copy.from, allowPrefix = copy.overwrite)
                return false
            }
        }
        return true
    }

    /**
     * After a failed or thrown write, the journal keeps what is still true of the file: the OLD entry when it still
     * holds the old bytes (an overwrite that failed before touching it), the NEW entry when it holds the new bytes
     * or a strict prefix of them that the hashed twin ([from]) can still prove; otherwise no key.
     */
    private fun cleanKey(place: Place, path: String, key: String, bytes: ByteArray?, old: JournalEntry?, from: String, allowPrefix: Boolean) {
        try {
            val cur = place.store.read(path, limitOf(place))
            if (cur != null) {
                if (old != null && cur.size.toLong() == old.size && sha256Hex(cur) == old.sha) { journal.put(key, old); return }
                if (bytes != null) {
                    val fresh = JournalEntry(bytes.size.toLong(), sha256Hex(bytes))
                    if (cur.contentEquals(bytes)) { journal.put(key, fresh); return }
                    if (allowPrefix && cur.size < bytes.size) {
                        val twin = place.store.read(SaveStorePaths.join(place.dir, from), limitOf(place))
                        if (twin != null && twin.contentEquals(bytes) && bytes.copyOfRange(0, cur.size).contentEquals(cur)) { journal.put(key, fresh); return }
                    }
                }
            }
        } catch (e: Exception) {
            // unreadable: not provably ours
        }
        journal.remove(listOf(key))
    }

    companion object {
        // Copies of LibraryCache.baseStem / validStem / StateNames.matches (saves/android/AndroidSaves.kt,
        // which needs a Context to compile): this file stays testable on the JVM.
        private fun baseStem(filename: String): String = filename.substringBeforeLast('.', filename).trim().take(200)

        private fun validStem(stem: String): Boolean =
            stem.isNotEmpty() && stem != "." && stem != ".." &&
                stem.none { it == '/' || it == '\\' || it.code < 32 }

        /** A state file of [stem] or its picture (Game.state1.png): same rule as StateNames.matches plus ".png". */
        private fun stateMatches(stem: String, name: String): Boolean {
            val body = if (name.endsWith(".png", ignoreCase = true)) name.dropLast(4) else name
            if (body == "$stem.state" || body == "$stem.state.auto") return true
            if (!body.startsWith("$stem.state")) return false
            val rest = body.substring(stem.length + ".state".length)
            return rest.length == 1 && rest[0] in '1'..'9'
        }

        /**
         * The cores whose saves meet (they share a folder or move saves between each other); the save
         * folder names. Mirrors save_names.rs `family`. A game's plain name must be free in all of them.
         */
        fun familyFolders(core: String): List<String> = when (core.lowercase()) {
            "mgba", "gpsp", "gambatte" -> listOf("mGBA", "gpSP", "Gambatte")
            "fceumm", "nestopia" -> listOf("FCEUmm", "Nestopia")
            "snes9x", "bsnes" -> listOf("Snes9x", "bsnes")
            "genesis plus gx", "picodrive" -> listOf("Genesis Plus GX", "PicoDrive")
            else -> listOf(core)
        }

        fun libraryJson(games: List<LibraryGame>): String {
            val array = JSONArray()
            for (game in games) {
                array.put(
                    JSONObject().put("core", game.core).put("uri", game.uri)
                        .put("stem", baseStem(game.filename)),
                )
            }
            return array.toString()
        }

        fun parseFixes(json: String): List<Fix> {
            val array = try { JSONArray(json) } catch (e: Exception) { return emptyList() }
            val out = ArrayList<Fix>()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val stale = o.optJSONArray("stale") ?: JSONArray()
                val fix = Fix(
                    o.optString("family"), o.optString("uri"), o.optString("stem"),
                    o.optString("hashed"), o.optString("plain"),
                    (0 until stale.length()).map { stale.optString(it) },
                )
                if (fix.uri.isEmpty() || fix.hashed.isEmpty() || fix.plain.isEmpty() || fix.hashed == fix.plain) continue
                if (!validStem(fix.plain)) continue
                out.add(fix)
            }
            return out
        }

        fun fixesJson(fixes: List<Fix>): String {
            val array = JSONArray()
            for (f in fixes) {
                array.put(
                    JSONObject().put("family", f.family).put("uri", f.uri).put("stem", f.stem)
                        .put("hashed", f.hashed).put("plain", f.plain).put("stale", JSONArray().also { a -> f.stale.forEach { a.put(it) } }),
                )
            }
            return array.toString()
        }

        fun parseUris(json: String): Set<String> {
            val array = try { JSONArray(json) } catch (e: Exception) { return emptySet() }
            return (0 until array.length()).map { array.optString(it) }.toSet()
        }
    }
}

/** Size and sha-256 of the bytes a cleanup wrote to a plain-name file. */
internal data class JournalEntry(val size: Long, val sha: String, val old: JournalEntry? = null)

/** The plain-name files a cleanup created and has not committed yet, by real store identity (see [SaveNameCleanup]). */
internal interface CleanupJournal {
    fun load(): Map<String, JournalEntry>
    fun put(key: String, entry: JournalEntry)
    fun remove(keys: Collection<String>)
}

internal class MemoryCleanupJournal : CleanupJournal {
    private val map = LinkedHashMap<String, JournalEntry>()
    override fun load(): Map<String, JournalEntry> = synchronized(map) { LinkedHashMap(map) }
    override fun put(key: String, entry: JournalEntry) { synchronized(map) { map[key] = entry } }
    override fun remove(keys: Collection<String>) { synchronized(map) { keys.forEach { map.remove(it) } } }
}

/** One `key<TAB>size<TAB>sha` line per file in [file]; written whole through a temp file and a rename. */
internal class FileCleanupJournal(private val file: File) : CleanupJournal {
    private val map = LinkedHashMap<String, JournalEntry>()
    private var loaded = false

    private fun ensure() {
        if (loaded) return
        loaded = true
        try {
            if (!file.isFile) return
            for (line in file.readLines(Charsets.UTF_8)) {
                val p = line.split('\t')
                val size = p.getOrNull(1)?.toLongOrNull()
                val oldSize = p.getOrNull(3)?.toLongOrNull()
                if ((p.size == 3 || (p.size == 5 && oldSize != null)) && p[0].isNotEmpty() && size != null) {
                    map[p[0]] = JournalEntry(size, p[2], if (p.size == 5) JournalEntry(oldSize!!, p[4]) else null)
                }
            }
        } catch (e: IOException) {
            // an unreadable journal only means leftovers block until the player decides
        }
    }

    @Synchronized override fun load(): Map<String, JournalEntry> { ensure(); return LinkedHashMap(map) }

    @Synchronized override fun put(key: String, entry: JournalEntry) {
        ensure()
        if (key.any { it == '\n' || it == '\r' || it == '\t' }) return
        if (map.put(key, entry) != entry) persist()
    }

    @Synchronized override fun remove(keys: Collection<String>) {
        ensure()
        var changed = false
        for (k in keys) if (map.remove(k) != null) changed = true
        if (changed) persist()
    }

    private fun persist() {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(map.entries.joinToString("") { (k, v) -> "$k\t${v.size}\t${v.sha}" + (v.old?.let { "\t${it.size}\t${it.sha}" } ?: "") + "\n" }, Charsets.UTF_8)
            if (!tmp.renameTo(file)) { file.writeText(tmp.readText()); tmp.delete() }
        } catch (e: IOException) {
            // best effort
        }
    }
}

internal object SaveNameCleanupText {
    const val CLOUD_BUSY = "A cloud sync is running. Cancel it (Cloud Saves page) or wait for it to finish, then clean up save names."

    /** Why Clean Up must not start now (a cloud run would read the names it renames), or null. */
    fun refusal(cloudRunning: Boolean): String? = if (cloudRunning) CLOUD_BUSY else null

    const val NOTHING = "Nothing to clean up. Every game keeps the name its ROM file has, or shares it with a ROM that is still in your library."

    private const val MAX_LISTED = 8

    private fun titles(games: List<LibraryGame>): String {
        val names = games.map { it.title }.sorted()
        val shown = names.take(MAX_LISTED).joinToString("\n") { "  $it" }
        return if (names.size > MAX_LISTED) "$shown\n  and ${names.size - MAX_LISTED} more" else shown
    }

    fun preview(preview: SaveNameCleanup.Preview): String {
        val ready = preview.ready
        val blocked = preview.needsChoice
        val text = StringBuilder()
        if (ready.isNotEmpty()) {
            text.append("${ready.size} game${if (ready.size == 1) "" else "s"} ")
            text.append("save under a name with a code in it (like Game [1a2b3c4d]) only because ")
            text.append("${preview.forgotten} ROM${if (preview.forgotten == 1) "" else "s"} ")
            text.append("you no longer have used the plain name. Clean up gives them the plain name back, ")
            text.append("so they match the same game on your other devices.\n\n")
            text.append(titles(ready.map { it.game }))
            text.append("\n\nYour saves and states are copied to the plain name. Nothing is overwritten or deleted; ")
            text.append("the old files stay where they are.")
        }
        if (blocked.isNotEmpty()) {
            if (text.isNotEmpty()) text.append("\n\n")
            text.append("Needs your choice (files already exist under the plain name, so they are left alone):\n")
            text.append(titles(blocked.map { it.game }))
        }
        return text.toString()
    }

    fun result(result: SaveNameCleanup.Result): String {
        val text = StringBuilder()
        val n = result.renamed.size
        text.append(if (n == 0) "No game was changed." else "$n game${if (n == 1) "" else "s"} got the plain name back.")
        if (n > 0) text.append(" Cloud Saves treats the plain name as new on this device: the first SYNC NOW asks before it replaces anything. Your old files stay as they are.")
        if (result.gameRunning) text.insert(0, "A game is running, so nothing was changed. Close it and run Clean Up again.\n\n")
        if (result.failed.isNotEmpty() && !result.gameRunning) {
            text.append("\n\nCould not finish (nothing was lost; copies already made are recognised, so running Clean Up again continues):\n").append(titles(result.failed))
        }
        if (result.needsChoice.isNotEmpty()) {
            text.append("\n\nLeft alone, files exist under the plain name:\n").append(titles(result.needsChoice))
        }
        return text.toString()
    }
}
