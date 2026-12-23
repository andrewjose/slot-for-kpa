package fyi.slot.konkr

import java.io.File

/**
 * Whether what slot. wrote for a game ever reached the save or states folder. A copy can fail (a full or removed
 * card, a lost permission), and it never runs when Android ends slot. right after an eject. The folder then holds
 * an older file, and the next launch must not take that for the newest one.
 *
 * No extra record is kept: each copy, and each launch that uses the folder's file, touches the folder's print
 * ([RetroArchStorage.syncPrint]), so a private file written after its print has not been copied.
 */
internal object FolderCopies {
    fun writtenSince(own: File, print: File): Boolean =
        own.isFile && print.isFile && own.lastModified() > print.lastModified()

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
     * Whether the folder's changed save needs no question of its own, because the folder's changed auto-state resumes
     * with it. Not when slot.'s own state resumes, or may: its memory would then replace that save.
     */
    fun bringsItsSave(use: StateUse, stateChanged: () -> Boolean): Boolean = use == StateUse.FOLDER && stateChanged()
}
