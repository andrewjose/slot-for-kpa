package fyi.slot.konkr.saves

import fyi.slot.konkr.RomFolders
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A SaveNames.tsv row that should follow its ROM from [oldUri] to [newUri] (Rust `save_names::Move`). */
internal data class SaveNameMove(val core: String, val stem: String, val oldUri: String, val newUri: String)

/**
 * A moved ROM keeps its save name. Rust picks the rows (`save_names::moves`); here it is decided
 * whether the old ROM is really gone. When in doubt nothing moves: the ROM then gets the name it
 * would get today, and Clean Up Save Names still offers the repair.
 */
internal object SaveNameMoves {
    /** What is known about the ROM at the old URI and the one at the new. */
    interface Roms {
        /** The old document can still be opened in a folder that is still chosen. */
        fun stillThere(oldUri: String): Boolean
        /** The storage the old ROM was on is not mounted. */
        fun storageMissing(oldUri: String): Boolean
        /** The old ROM's content identity, when it was ever cached. */
        fun cachedIdentity(oldUri: String): String?
        /** The new ROM's content identity; asked only when the old one is known. */
        fun identity(newUri: String): String?
    }

    /** [library]: every entry of a complete scan of all the ROM folders, as URI to file name. */
    fun accept(moves: List<SaveNameMove>, library: Map<String, String>, roms: Roms): List<SaveNameMove> {
        val documents = library.keys.groupBy { RomFolders.document(it) }
        return moves.filter { move ->
            val newName = library[move.newUri]
            if (newName == null || move.oldUri in library) return@filter false
            // The same file seen through another chosen folder: it can only be that entry.
            documents[RomFolders.document(move.oldUri)]?.let { return@filter move.newUri in it }
            // A different file name is a different save.
            val oldName = fileName(move.oldUri)
            if (oldName != null && !oldName.equals(newName, ignoreCase = true)) return@filter false
            if (roms.storageMissing(move.oldUri) || roms.stillThere(move.oldUri)) return@filter false
            val old = roms.cachedIdentity(move.oldUri)
            // Without the old file name or its content only the title speaks for it: not enough.
            if (old == null) oldName != null else old == roms.identity(move.newUri)
        }
    }

    /** The file name in a document URI, or null when its id does not end in one (opaque ids). */
    fun fileName(uri: String): String? {
        val id = uri.substringAfter("/document/", "")
        val decoded = try {
            java.net.URLDecoder.decode(id.replace("+", "%2B"), "UTF-8")
        } catch (e: IllegalArgumentException) {
            return null
        }
        val name = decoded.substringAfterLast('/').substringAfterLast(':')
        return name.takeIf { it.substringAfterLast('.', "").length in 1..5 }
    }

    /** True for a document on a removable volume ([volume] from its tree id) that is not mounted. */
    fun volumeMissing(authority: String?, treeId: String, mounted: Set<String>): Boolean {
        if (authority != "com.android.externalstorage.documents") return false
        val volume = treeId.substringBefore(':')
        if (volume == "primary" || volume == "home") return false
        return mounted.none { it.equals(volume, ignoreCase = true) }
    }

    fun parse(json: String): List<SaveNameMove> = try {
        val array = JSONArray(json)
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            SaveNameMove(o.getString("core"), o.getString("stem"), o.getString("old_uri"), o.getString("new_uri"))
        }
    } catch (e: JSONException) {
        emptyList()
    }

    /** What [parse] reads. */
    fun json(moves: List<SaveNameMove>): String {
        val array = JSONArray()
        for (move in moves) {
            array.put(JSONObject().put("core", move.core).put("stem", move.stem)
                .put("old_uri", move.oldUri).put("new_uri", move.newUri))
        }
        return array.toString()
    }

    /** `[{"core","uri","stem"}]` with each game's plain stem (given as its save stem here). */
    fun libraryJson(games: List<LibraryGame>): String {
        val array = JSONArray()
        for (game in games) {
            array.put(JSONObject().put("core", game.core).put("uri", game.uri).put("stem", game.saveStem))
        }
        return array.toString()
    }
}
