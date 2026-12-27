package fyi.slot.konkr.saves

import java.io.IOException

/**
 * What one listing of some folders of one store showed. Only good for proving that there is nothing to do: whatever is
 * acted on is read again, file by file.
 */
internal class FolderSurvey(private val dirs: Map<String, List<SaveStore.Entry>>) {
    sealed class Seen {
        /** Not to be told from the listing: the file is asked for itself. */
        object Unknown : Seen()
        object Absent : Seen()
        data class File(val size: Long, val mtime: Long) : Seen()
    }

    fun file(dir: String, name: String): Seen {
        val entries = dirs[dir] ?: return Seen.Unknown
        val like = entries.filter { it.name.equals(name, ignoreCase = true) }
        if (like.isEmpty()) return Seen.Absent
        // Doubles, or a name that differs only by case (an SD card does not tell those apart): not known.
        val only = like.singleOrNull()?.takeIf { it.name == name } ?: return Seen.Unknown
        return if (only.isDir || only.size <= 0L) Seen.Unknown else Seen.File(only.size, only.mtime)
    }

    companion object {
        /**
         * Null: the root was not there before or after, or a folder could not be listed. Both checks matter: an SD card
         * that is out answers "no such file" for everything, and that must never read as "no states".
         */
        fun take(store: SaveStore, dirs: Set<String>, rootThere: () -> Boolean): FolderSurvey? = try {
            if (!rootThere()) {
                null
            } else {
                val listed = dirs.associateWith { store.list(it) }
                if (rootThere()) FolderSurvey(listed) else null
            }
        } catch (e: IOException) {
            null
        }
    }
}
