package fyi.slot.konkr.saves

/**
 * The restore-on-launch decision. A save that is already local always wins (precedence
 * local -> mirror -> backup -> cloud); only a game with no local save is offered a copy from
 * the first [SaveSource] in [sources] that has one. A failing source is skipped.
 */
internal object LaunchRestore {
    /**
     * @param hasFolderSave the game's save file exists in its save location.
     * @param hasPrivateCopy the private working copy (or, for shared GBA, the shared one) exists.
     * @param sources in precedence order: mirror, backup, later cloud.
     */
    fun decide(
        game: LibraryGame,
        hasFolderSave: Boolean,
        hasPrivateCopy: Boolean,
        sources: List<SaveSource>,
    ): LaunchDecision {
        if (hasFolderSave || hasPrivateCopy) return LaunchDecision.Proceed
        val candidate = SaveSources.firstCandidate(sources, game.primaryKey)
            ?: return LaunchDecision.Proceed
        if (candidate.size <= 0L) return LaunchDecision.Proceed
        return LaunchDecision.Offer(candidate)
    }

    /** The source named by [candidate], to pass to [SaveRestore.restore]. */
    fun sourceOf(candidate: Candidate, sources: List<SaveSource>): SaveSource? =
        sources.firstOrNull { it.name == candidate.source }
}
