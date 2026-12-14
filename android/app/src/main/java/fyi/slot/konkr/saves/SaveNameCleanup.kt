package fyi.slot.konkr.saves

import org.json.JSONArray
import org.json.JSONObject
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
 *    plain name (saves in the save folder or slot.'s private Saves/, states in slot.'s private
 *    States/ or the states folder). Those games are "needs your choice" and are left alone.
 *  - [execute] COPIES the hashed-name files to the plain name, create-only. Nothing is ever
 *    overwritten and nothing is deleted (the hashed files stay where they are). Only when every
 *    copy of a game succeeded is that game handed to [apply], which edits SaveNames.tsv.
 *
 * Calls are blocking; run them on the game loader.
 */
internal class SaveNameCleanup(
    private val places: (LibraryGame) -> List<Place>,
    private val plan: (libraryJson: String) -> String,
    private val apply: (fixesJson: String) -> String,
) {
    /** A folder that can hold a game's files. [states] picks the state-file naming rule. */
    class Place(val store: SaveStore, val dir: String, val states: Boolean)

    /** What the native planner returns for one game. */
    data class Fix(
        val family: String,
        val uri: String,
        val stem: String,
        val hashed: String,
        val plain: String,
        val stale: List<String>,
    )

    class Copy(val place: Place, val from: String, val to: String)

    class Item(val game: LibraryGame, val fix: Fix, val copies: List<Copy>, val blocked: Boolean)

    class Preview(val items: List<Item>) {
        val ready: List<Item> get() = items.filter { !it.blocked }
        val needsChoice: List<Item> get() = items.filter { it.blocked }

        /** How many forgotten ROMs the ready games would drop. */
        val forgotten: Int get() = ready.flatMap { it.fix.stale }.toSet().size
    }

    class Result(val renamed: List<LibraryGame>, val needsChoice: List<LibraryGame>, val failed: List<LibraryGame>)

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
        for (place in places(game)) {
            val entries = try {
                place.store.list(place.dir).filter { !it.isDir }
            } catch (e: IOException) {
                // Cannot see the folder: cannot prove the plain name is free.
                blocked = true
                continue
            }
            for (entry in entries) {
                if (owns(place, game, fix.plain, entry.name)) blocked = true
            }
            for (entry in entries) {
                if (owns(place, game, fix.hashed, entry.name)) {
                    copies.add(Copy(place, entry.name, fix.plain + entry.name.substring(fix.hashed.length)))
                }
            }
        }
        // A copy whose target differs only by case from another file is also a collision.
        return Item(game, fix, copies, blocked)
    }

    /** Whether [name] is one of the files a game with save stem [stem] has in [place] (stem compared without case). */
    private fun owns(place: Place, game: LibraryGame, stem: String, name: String): Boolean {
        if (place.states) {
            if (name.length < stem.length) return false
            return stateMatches(name.substring(0, stem.length), name) &&
                name.substring(0, stem.length).equals(stem, ignoreCase = true)
        }
        return SaveKinds.extsFor(game.core).any { ext -> name.equals("$stem.$ext", ignoreCase = true) }
    }

    fun execute(preview: Preview): Result {
        val renamed = ArrayList<LibraryGame>()
        val failed = ArrayList<LibraryGame>()
        val fixes = ArrayList<Fix>()
        val fixed = ArrayList<LibraryGame>()
        for (item in preview.ready) {
            if (copyAll(item)) {
                fixes.add(item.fix)
                fixed.add(item.game)
            } else {
                failed.add(item.game)
            }
        }
        if (fixes.isNotEmpty()) {
            val done = parseUris(apply(fixesJson(fixes)))
            for (game in fixed) if (game.uri in done) renamed.add(game) else failed.add(game)
        }
        return Result(renamed, preview.needsChoice.map { it.game }, failed)
    }

    /** Copies every file of [item]; false when any copy could not be made (already copied ones stay: they are harmless). */
    private fun copyAll(item: Item): Boolean {
        for (copy in item.copies) {
            try {
                val from = SaveStorePaths.join(copy.place.dir, copy.from)
                val to = SaveStorePaths.join(copy.place.dir, copy.to)
                val limit = if (copy.place.states) SaveArchiveReader.MAX_STATE else SaveKinds.MAX_SAVE
                val bytes = copy.place.store.read(from, limit) ?: return false
                if (!copy.place.store.write(to, bytes, createOnly = true)) return false
                val mtime = copy.place.store.stat(from)?.mtime ?: 0L
                if (mtime > 0) copy.place.store.setMtime(to, mtime)
            } catch (e: IOException) {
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

        private fun stateMatches(stem: String, name: String): Boolean {
            if (name == "$stem.state" || name == "$stem.state.auto") return true
            if (!name.startsWith("$stem.state")) return false
            val rest = name.substring(stem.length + ".state".length)
            return rest.length == 1 && rest[0] in '1'..'9'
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
internal object SaveNameCleanupText {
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
        if (n > 0) text.append(" Cloud Saves asks once per game before it syncs the new name; your old files stay as they are.")
        if (result.failed.isNotEmpty()) {
            text.append("\n\nCould not finish (nothing was lost, try again):\n").append(titles(result.failed))
        }
        if (result.needsChoice.isNotEmpty()) {
            text.append("\n\nLeft alone, files exist under the plain name:\n").append(titles(result.needsChoice))
        }
        return text.toString()
    }
}
