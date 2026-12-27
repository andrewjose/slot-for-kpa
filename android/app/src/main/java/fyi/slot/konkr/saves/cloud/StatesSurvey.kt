package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.FolderSurvey
import fyi.slot.konkr.saves.LibraryGame

/** What a [StatesSurvey] knows about a state file. */
internal sealed class Surveyed {
    object Absent : Surveyed()
    data class File(val stat: LocalStateStat) : Surveyed()
}

/** One look at the state folders, for games with nothing to do. */
internal interface StatesSurvey {
    /** The eject state file of [game]; null: not known from this look. */
    fun eject(game: LibraryGame): Surveyed?

    /** The game's slot folder ([SlotsHere.place]) when this look saw it and none of its ten slot files; else null. */
    fun noSlotsAt(game: LibraryGame): String?
}

/** [StatesSurvey] over folder listings. */
internal class ListedStates(
    /** Null: private storage, another provider, or not listed. */
    private val folder: (LibraryGame) -> FolderSurvey?,
    private val place: (LibraryGame) -> String,
    /** A state replacement that was cut off: the fresh path ends it. */
    private val replaceOpen: (LibraryGame) -> Boolean,
    /** A slot change that was cut off: the fresh path ends it. */
    private val changeOpen: (LibraryGame) -> Boolean,
) : StatesSurvey {
    override fun eject(game: LibraryGame): Surveyed? {
        if (replaceOpen(game)) return null
        return when (val seen = folder(game)?.file(game.core, StateLayout.fileName(game.saveStem))) {
            null, FolderSurvey.Seen.Unknown -> null
            FolderSurvey.Seen.Absent -> Surveyed.Absent
            is FolderSurvey.Seen.File -> Surveyed.File(LocalStateStat(seen.size, seen.mtime))
        }
    }

    override fun noSlotsAt(game: LibraryGame): String? {
        if (changeOpen(game)) return null
        val listed = folder(game) ?: return null
        val none = ManualSlotPick.SUFFIXES.all { listed.file(game.core, game.saveStem + it) == FolderSurvey.Seen.Absent }
        return if (none) place(game) else null
    }
}
