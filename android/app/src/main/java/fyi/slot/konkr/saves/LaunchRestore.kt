package fyi.slot.konkr.saves

/**
 * The restore-on-launch decision. A save that is already local always wins (precedence
 * local -> mirror -> backup -> cloud); only a game with no local save is offered a copy from
 * the first [SaveSource] in [sources] that has one. A failing source is skipped.
 */
internal object LaunchRestore {
    /**
     * @param hasFolderSave a save file of the game ([SaveKinds.mainExts]) exists in its save location.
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

    /**
     * Restore-on-launch is not offered for a GBA game while Share GBA Saves is on: its save can be
     * under the other core's name or in the share journal, which [decide]'s local check does not
     * see, so an offer could put an old copy over a save that exists.
     */
    fun skipForSharedGba(romExt: String, shareGbaSaves: Boolean): Boolean =
        shareGbaSaves && romExt.equals("gba", ignoreCase = true)

    /** The source named by [candidate], to pass to [SaveRestore.restore]. */
    fun sourceOf(candidate: Candidate, sources: List<SaveSource>): SaveSource? =
        sources.firstOrNull { it.name == candidate.source }
}

/**
 * Whether a game is running or on its way: import and restore wait for both, since a launch that
 * is prepared (its save already copied in) but not yet PLAYING would run, and later save over,
 * the save they write.
 */
internal object LaunchWindow {
    /** A launch that has not reached PLAYING within this long is treated as failed or cancelled. */
    const val WINDOW_MS = 60_000L

    /** A frame that has run this long is no frame: the core is being started in it. */
    const val LONG_FRAME_MS = 2_000L

    /**
     * @param preparingAt `elapsedRealtime` of the last launch step (queued or prepared), 0 when none.
     * @param frameSince `elapsedRealtime` the GL thread entered the frame it is still in, 0 when it is in none. The
     *   engine starts the core inside a frame, and a slow one must not look like a launch that failed. Only a frame
     *   that began within the window counts: after a launch that never reached PLAYING, [preparingAt] stays set, and
     *   a slow frame much later (a stall on the shelf) is not that launch.
     */
    fun busy(playing: Boolean, preparingAt: Long, now: Long, windowMs: Long = WINDOW_MS, frameSince: Long = 0L): Boolean =
        playing || (preparingAt > 0L && now >= preparingAt &&
            (now - preparingAt <= windowMs ||
                (frameSince > 0L && frameSince - preparingAt <= windowMs && now - frameSince >= LONG_FRAME_MS)))

    /** The launch is over and its game runs: not while a check before a launch, or its question, is open ([checking]). */
    fun over(playing: Boolean, checking: Boolean): Boolean = playing && !checking
}
