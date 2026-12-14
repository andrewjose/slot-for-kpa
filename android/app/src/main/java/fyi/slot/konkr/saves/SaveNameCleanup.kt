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
     * The plain-name files this tool created and has not yet committed with a rename. A file in it is ours
     * whatever it holds now (a failed run may leave a short or stale copy, and the hashed file moves on when the
     * game is played), so it never blocks the game and is refreshed from the hashed file instead.
     */
    private val journal: CleanupJournal = MemoryCleanupJournal(),
) {
    /**
     * A folder that can hold a game's files. [states] picks the state-file naming rule; [core] is
     * the save folder name of the core whose files live there (its extras, such as Geolith's .nv,
     * decide which save files count); null means the game's own core.
     */
    class Place(val store: SaveStore, val dir: String, val states: Boolean, val core: String? = null, val label: String = "") {
        /** The journal key of file [name] in this place. */
        fun key(name: String) = "$label|$dir/$name"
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

    class Item(val game: LibraryGame, val fix: Fix, val copies: List<Copy>, val blocked: Boolean)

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
                val twin = fix.hashed + name.substring(fix.plain.length)
                if (twin in hashedNames && sameBytes(place, name, twin)) ourCopies.add(name.lowercase())
                else if (place.key(name) in mine) leftovers.add(name.lowercase())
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
                    else -> copies.add(Copy(place, name, target))
                }
            }
        }
        return Item(game, fix, copies, blocked)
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
            } else if (copyAll(item)) {
                fixes.add(item.fix)
                fixed.add(item)
            } else {
                failed.add(item.game)
            }
        }
        if (fixes.isNotEmpty()) {
            val done = parseUris(apply(fixesJson(fixes)))
            for (item in fixed) {
                if (item.game.uri in done) {
                    renamed.add(item.game)
                    journal.remove(item.copies.map { it.place.key(it.to) })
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
            try {
                val store = copy.place.store
                val from = SaveStorePaths.join(copy.place.dir, copy.from)
                val to = SaveStorePaths.join(copy.place.dir, copy.to)
                val limit = if (copy.place.states) SaveArchiveReader.MAX_STATE else SaveKinds.MAX_SAVE
                val bytes = store.read(from, limit) ?: return false
                if (copy.overwrite) {
                    // A leftover of an earlier unfinished run (journal): provably ours, refreshed from the hashed file.
                    if (!store.write(to, bytes, createOnly = false)) return false
                } else {
                    // Write the intent down first: a crash or a short SAF write after this still counts as ours.
                    journal.add(copy.place.key(copy.to))
                    if (!store.write(to, bytes, createOnly = true)) {
                        // Someone else made the target meanwhile: not ours unless it is the same content.
                        if (store.read(to, limit)?.contentEquals(bytes) != true) {
                            journal.remove(listOf(copy.place.key(copy.to)))
                            return false
                        }
                    }
                }
                val mtime = store.stat(from)?.mtime ?: 0L
                if (mtime > 0) store.setMtime(to, mtime)
            } catch (e: Exception) {
                return false
            }
        }
        return true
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

/** The dialog texts of Clean Up Save Names (pure, so a test can read them). */
/** The plain-name files a cleanup created and has not committed yet (see [SaveNameCleanup]). */
internal interface CleanupJournal {
    fun load(): Set<String>
    fun add(key: String)
    fun remove(keys: Collection<String>)
}

internal class MemoryCleanupJournal : CleanupJournal {
    private val keys = LinkedHashSet<String>()
    override fun load(): Set<String> = synchronized(keys) { keys.toSet() }
    override fun add(key: String) { synchronized(keys) { keys.add(key) } }
    override fun remove(keys: Collection<String>) { synchronized(this.keys) { this.keys.removeAll(keys.toSet()) } }
}

/** One key per line in [file]; written whole through a temp file and a rename. Keys with a newline are not stored. */
internal class FileCleanupJournal(private val file: File) : CleanupJournal {
    private val keys = LinkedHashSet<String>()
    private var loaded = false

    private fun ensure() {
        if (loaded) return
        loaded = true
        try {
            if (file.isFile) file.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }.forEach { keys.add(it) }
        } catch (e: IOException) {
            // an unreadable journal only means leftovers block until the player decides
        }
    }

    @Synchronized override fun load(): Set<String> { ensure(); return keys.toSet() }

    @Synchronized override fun add(key: String) {
        ensure()
        if (key.any { it == '\n' || it == '\r' }) return
        if (keys.add(key)) persist()
    }

    @Synchronized override fun remove(keys: Collection<String>) {
        ensure()
        if (this.keys.removeAll(keys.toSet())) persist()
    }

    private fun persist() {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(keys.joinToString("\n", postfix = if (keys.isEmpty()) "" else "\n"), Charsets.UTF_8)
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
