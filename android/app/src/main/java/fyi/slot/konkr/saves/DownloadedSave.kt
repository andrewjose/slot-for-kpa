package fyi.slot.konkr.saves

/**
 * A sync, a restore or an import put a save in the folder that a game saves in, and noted it for the next launch
 * (`<id>.<core>.adopt-folder.once`). With saves "with the ROMs" the game can save in another folder by then: its ROM was
 * moved, or the copy of it that came first was removed. The save comes along; else the launch would go on from the older
 * one that slot. has, and the next eject would send that one up.
 */
internal object DownloadedSave {
    /**
     * Copies what is noted from the first of [sources] that has it to the [home] folder, by extension ([exts]). Never over a
     * file that is there. [marked]: whether this is the .srm that was noted (null: none was, only the files [extras]).
     */
    fun bring(
        exts: List<String>,
        extras: Set<String>,
        marked: (srm: ByteArray?) -> Boolean,
        home: (ext: String) -> ByteArray?,
        sources: List<(ext: String) -> ByteArray?>,
        write: (ext: String, bytes: ByteArray) -> Boolean,
    ): Boolean {
        fun has(at: (String) -> ByteArray?, ext: String) = at(ext)?.takeIf { it.isNotEmpty() }
        val main = SaveKinds.PRIMARY_EXT
        if (has(home, main) != null) return false
        val source = sources.firstOrNull { at ->
            val srm = has(at, main)
            marked(srm) && (srm != null || (extras.isNotEmpty() && extras.all { has(at, it) != null && has(home, it) == null }))
        } ?: return false
        for (ext in exts - main + main) { // last: with it there the note counts
            val bytes = has(source, ext) ?: continue
            if (has(home, ext) == null && !write(ext, bytes)) return false
        }
        return true
    }
}
