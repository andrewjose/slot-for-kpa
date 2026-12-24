package fyi.slot.konkr

import java.io.File

/**
 * Whether what slot. wrote for a game ever reached the save or states folder. A copy can fail (a full or removed
 * card, a lost permission), and it never runs when Android ends slot. right after an eject. The folder then holds
 * an older file, and the next launch must not take that for the newest one.
 *
 * Each copy, and each launch that uses the folder's file, writes into the folder's print ([RetroArchStorage.syncPrint])
 * which private file that was: its name, time and size ([mark]). A private file that is another one now was written
 * since, whatever the device's clock said then: it can be set back, and a copy can end after the next eject began.
 */
internal object FolderCopies {
    private const val OWN = "own="

    /** What a print holds: the folder, the hash of the file there, and the [mark] of slot.'s own, if known. */
    fun print(tree: String, digest: String, own: String?): String =
        "$tree\n$digest" + (if (own == null) "" else "\n$OWN$own")

    /** For a print: slot.'s own file is to stay the newer one, whatever its time ("Resume where you left off"). */
    const val KEPT = "kept"

    /** Which file [own] is now. Taken before it is read: one that is written during the copy is not the copied one. */
    fun mark(own: File): String = "${own.lastModified()} ${own.length()} ${own.name}"

    private fun marked(print: File): String? = try {
        if (print.length() > MAX_PRINT) null
        else print.readLines().drop(2).firstOrNull { it.startsWith(OWN) }?.removePrefix(OWN)
    } catch (_: java.io.IOException) {
        null
    }

    /** The player chose slot.'s file over the folder's, and it has not been copied there yet. */
    fun kept(print: File): Boolean = print.isFile && marked(print) == KEPT

    fun writtenSince(own: File, print: File): Boolean {
        if (!own.isFile || !print.isFile) return false
        val seen = marked(print)
        return when {
            seen == null -> own.lastModified() > print.lastModified() // a print from an earlier version, or another file in its place
            seen == KEPT -> true
            seen.substringAfter(' ').substringAfter(' ') == own.name -> seen != mark(own)
            // A new state generation (game.rs) is always the newest one; going back to the plain file is not.
            else -> GENERATION in own.name || own.lastModified() > print.lastModified()
        }
    }

    /**
     * Whether slot.'s own save file [own] has something that never reached the folder [tree]: it was written after slot.
     * last saw the folder's ([print]) and is not what was there. So it is after a copy that failed, and after a crash or
     * an empty battery in the middle of a game (the core writes it every half minute, the folder's only at the eject).
     * A look at slot.'s own files alone; the folder may still have the same by now.
     */
    fun ownNewer(own: File, print: File, tree: String): Boolean = try {
        own.length() in 1..MAX_SAVE && writtenSince(own, print) && print.length() <= MAX_PRINT &&
            print.readLines().let { it.size >= 2 && it[0] == tree && it[1].trim() != fyi.slot.konkr.saves.sha256Hex(own.readBytes()) }
    } catch (_: java.io.IOException) {
        false
    }

    private const val MAX_SAVE = 2L * 1024 * 1024
    private const val GENERATION = ".gen-"
    private const val MAX_PRINT = 65_536L

    enum class StateUse {
        /** The folder's auto-state is the one to resume, as always. */
        FOLDER,
        /** slot.'s own is newer: the folder still has what it had before. */
        OWN,
        /** slot.'s own never reached the folder, and the folder's was changed by something else since. */
        ASK,
    }

    /**
     * For an auto-state slot. wrote after it last saw the folder's.
     * @param same the folder has that very state. [unchanged]: it has what slot. last saw there. [readable]: it is
     *   a whole state, not half of one.
     */
    fun stateUse(same: Boolean, unchanged: Boolean, readable: Boolean): StateUse = when {
        same -> StateUse.FOLDER
        unchanged || !readable -> StateUse.OWN
        else -> StateUse.ASK
    }

    /**
     * For an auto-state in a folder slot. has not seen this game's state in yet: the folder was just chosen. Which of
     * the two is newer is only known when something says so; otherwise it is asked, once.
     * @param same the folder has slot.'s very state. [putThere]: the player or a cloud download put this one there.
     * @param neverCopied slot.'s own was written after its last copy anywhere.
     * @param ownSince the folder's is a copy of one slot. knows (its own older one, or what it saw in the folder before
     *   this one): whether slot.'s own was written since. Null: it is no such copy. [readable]: as for [stateUse].
     */
    fun unseenStateUse(same: Boolean, putThere: Boolean, neverCopied: Boolean, ownSince: Boolean?, readable: Boolean): StateUse = when {
        same || (putThere && !neverCopied) || ownSince == false -> StateUse.FOLDER
        ownSince == true || !readable -> StateUse.OWN
        else -> StateUse.ASK
    }

    /**
     * Whether [folder], a save file in the folder, is a copy that was cut off (slot. was ended, or the power went, while
     * it was written): empty, or only the beginning of one of slot.'s own files. Nothing is in it that slot. lacks.
     */
    fun cutOff(folder: ByteArray, vararg own: ByteArray?): Boolean = folder.isEmpty() || own.any { whole ->
        whole != null && whole.size > folder.size && folder.indices.all { folder[it] == whole[it] }
    }

    /**
     * Whether the folder's changed save needs no question of its own, because the folder's changed auto-state resumes
     * with it. Not when slot.'s own state resumes, or may: its memory would then replace that save.
     */
    fun bringsItsSave(use: StateUse, stateChanged: () -> Boolean): Boolean = use == StateUse.FOLDER && stateChanged()
}
