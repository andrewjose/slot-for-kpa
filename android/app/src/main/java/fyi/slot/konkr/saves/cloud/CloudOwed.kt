package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame

/*
 * T6 (docs/onboarding/SPEC.md): what the cloud sync still owes, worked out after every run, eject, answer and network
 * change. The status icon, the NOW row, WAITING FOR YOU and the background uploads all go by it, so they cannot
 * disagree. Pure: CloudUi collects the facts.
 */

/** One line of WAITING FOR YOU. */
internal sealed class WaitItem {
    abstract val game: LibraryGame

    /** Two copies of the save: CHOOSE SAVES. */
    data class SaveQuestion(override val game: LibraryGame) : WaitItem()

    /** Two eject states: CHOOSE SAVES. */
    data class StateQuestion(override val game: LibraryGame) : WaitItem()

    /** The cloud's save was not put here by itself ([SyncReport.held]): the launch asks. */
    data class Held(override val game: LibraryGame) : WaitItem()

    /** ST10: the save folder has not got the newest save. */
    data class Uncopied(override val game: LibraryGame) : WaitItem()

    /** A whole run went through and this is still not sent: too big, or something else that trying again won't change. */
    data class Stuck(override val game: LibraryGame, val state: Boolean) : WaitItem()

    /**
     * H5: not sent, and the library has no such game now: it was played with another core, or its ROM is gone. No run
     * looks at it. LEAVE IT: [CloudMarks.leaveGone].
     */
    data class Gone(val id: StateId, val state: Boolean) : WaitItem() {
        // The dot keeps "Dr. Mario" whole: a title is the file name without its extension.
        override val game: LibraryGame get() = LibraryGame("", "${id.stem}.", "", "", id.core, id.stem)
    }

    /** Something of the state sync ([StateNeed]). LEAVE IT: [CloudStates.leave]. */
    data class Need(val need: StateNeed) : WaitItem() {
        override val game: LibraryGame get() = need.game
    }
}

internal class OwedFacts(
    /** AUTOMATIC. In MANUAL slot sends nothing by itself. */
    val automatic: Boolean,
    /** The library's games whose cloud sync is not paused. Marks of any other game count for nothing but [goneSaves]. */
    val library: Map<StateId, LibraryGame>,
    /** [CloudSync.isUnsent]. */
    val unsentSaves: Set<StateId> = emptySet(),
    /** [CloudPrefs.isUncopied]. */
    val uncopied: Set<StateId> = emptySet(),
    val saveQuestions: Set<StateId> = emptySet(),
    val stateQuestions: Set<StateId> = emptySet(),
    /** [SyncReport.held] of the last look at each game. */
    val heldSaves: Set<StateId> = emptySet(),
    val states: StateOwed = StateOwed(emptySet(), emptySet(), emptySet(), emptyList()),
    val needs: List<StateNeed> = emptyList(),
    /** G1: games on the shelf whose cloud save has still to be looked for. */
    val wanted: Int = 0,
    /** Another run is scheduled. */
    val retry: Boolean = false,
    /** The newest thing that ran was a whole run that went through, and no other is scheduled. */
    val settled: Boolean = false,
    /** Now, by the server's clock. */
    val now: Long = 0L,
    /** H5 ([CloudOwed.gone]): unsent saves and eject states of games that are not in the library. */
    val goneSaves: Set<StateId> = emptySet(),
    val goneStates: Set<StateId> = emptySet(),
    /** CANCEL SYNC was pressed and nothing has started since: slot goes on with nothing by itself. */
    val cancelled: Boolean = false,
)

internal class Owed(
    /** Slot does these without anybody. */
    val byItself: Int = 0,
    val waiting: List<WaitItem> = emptyList(),
    /** MANUAL: something changed here since Sync Now. */
    val notSent: Boolean = false,
    /** States another device announced long ago and has not sent: a line on the page, not an icon. */
    val late: List<StateAnnounced> = emptyList(),
    /** One that was announced a moment ago: worth another look soon. */
    val expected: Boolean = false,
    /** Of [byItself]: saves and states of this device that are to be sent. */
    val unsent: Int = 0,
) {
    val nothing: Boolean get() = byItself == 0 && waiting.isEmpty() && !notSent
}

internal object CloudOwed {
    /** How long a state that another device announced is waited for. */
    const val ANNOUNCED_MS = 10L * 60 * 1000

    /**
     * H5: of [marks], those no game of the library answers to: [library] is every game, the paused ones too (a pause is
     * the player's own word, and so is [left]). Null: the library is not known yet, so nothing is.
     */
    fun gone(marks: Set<StateId>, library: Set<StateId>?, left: Set<StateId>, paused: (StateId) -> Boolean): Set<StateId> =
        if (library == null) emptySet() else marks.filterTo(LinkedHashSet()) { it !in library && it !in left && !paused(it) }

    fun of(f: OwedFacts): Owed {
        fun here(ids: Set<StateId>) = ids.filterTo(LinkedHashSet()) { it in f.library }
        val waiting = ArrayList<WaitItem>()
        fun wait(ids: Set<StateId>, item: (LibraryGame) -> WaitItem) = ids.mapNotNullTo(waiting) { id -> f.library[id]?.let(item) }

        val saveQuestions = here(f.saveQuestions)
        val stateQuestions = here(f.stateQuestions)
        val uncopied = here(f.uncopied)
        val held = here(f.heldSaves) - saveQuestions
        wait(saveQuestions) { WaitItem.SaveQuestion(it) }
        wait(stateQuestions) { WaitItem.StateQuestion(it) }
        wait(held) { WaitItem.Held(it) }
        wait(uncopied) { WaitItem.Uncopied(it) }
        f.goneSaves.mapTo(waiting) { WaitItem.Gone(it, state = false) }
        (f.goneStates - f.goneSaves).mapTo(waiting) { WaitItem.Gone(it, state = true) }

        val needs = f.needs.filter { StateId(it.game.core, it.game.saveStem) in f.library }
        needs.filter { it.kind != StateNeedKind.HELD && it.kind != StateNeedKind.CLOCK_OFF }.mapTo(waiting) { WaitItem.Need(it) }
        // One clock, one line.
        needs.firstOrNull { it.kind == StateNeedKind.CLOCK_OFF }?.let { waiting.add(WaitItem.Need(it)) }

        // Not sent, and nothing above says why.
        val asked = saveQuestions + held + uncopied
        val saves = here(f.unsentSaves) - asked
        val states = here(f.states.unsent) - asked - stateQuestions
        // MANUAL has no retry timer: downloaded games are only dots while a run is queued for them.
        var own = if (f.automatic || f.retry) f.wanted else 0
        val unsent = if (f.automatic && !f.settled) saves.size + states.size else 0
        if (f.automatic) {
            if (f.settled) {
                wait(saves) { WaitItem.Stuck(it, state = false) }
                val reasons = needs.filter { it.kind == StateNeedKind.HELD }.associateBy { StateId(it.game.core, it.game.saveStem) }
                for (id in states - saves) {
                    val reason = reasons[id]
                    waiting.add(if (reason != null) WaitItem.Need(reason) else WaitItem.Stuck(f.library.getValue(id), state = true))
                }
            } else {
                own += unsent
                own += (here(f.states.newer) + here(f.states.downloaded) - asked - stateQuestions).size
            }
        }
        val announced = f.states.announced.filter { it.id in f.library }
        val (late, expected) = announced.partition { f.now - it.serverMs >= ANNOUNCED_MS }
        if (f.automatic) own += expected.size
        if (own == 0 && f.retry) own = 1
        // Cancelled: no dots for what only waits, but what is unsent is said, and still counts when slot is left.
        val halted = f.cancelled && !f.retry
        return Owed(if (halted) 0 else own, waiting,
            notSent = (!f.automatic || halted) && (saves.isNotEmpty() || states.isNotEmpty()), late = late,
            expected = !halted && f.automatic && expected.isNotEmpty(), unsent = unsent)
    }
}

/** Which games stay held for the launch question ([SyncReport.held]) after a run. */
internal object HeldGames {
    /**
     * A run that went over everything says it all. One that was stopped, met a game or lost the server never looked at
     * some games: what was held [before] stays, except what this run copied or found the same.
     */
    fun after(before: Set<StateId>, report: SyncReport): Set<StateId> {
        val now = report.held.mapTo(HashSet()) { StateId(it.core, it.saveStem) }
        if (report.stopped == null && !report.gameStarted && report.failure == null) return now
        val settled = (report.pushed + report.pulled + report.recorded).mapTo(HashSet()) { StateId(it.core, it.stem) }
        return now + (before - settled)
    }
}

/** What an automatic run tells [AutoSyncPolicy]. */
internal object AutoResults {
    /** A run the player cancelled. */
    private val CANCELLED = AutoSyncPolicy.Result.CANCELLED

    /** H4, M9: what a run that was cut short, or had no time for its save states, is. */
    fun stopped(why: CancelToken.Reason): AutoSyncPolicy.Result =
        if (why == CancelToken.Reason.CANCELLED) CANCELLED else AutoSyncPolicy.Result.PARTIAL

    /** [stopped]: [CancelScope.stopped] at the end of the run (a cut-off request also fails as a network failure). */
    fun of(outcome: SyncOutcome?, hasNetwork: Boolean, stopped: CancelToken.Reason? = null): AutoSyncPolicy.Result = when {
        stopped == CancelToken.Reason.CANCELLED -> CANCELLED
        outcome == null -> AutoSyncPolicy.Result.BUSY
        outcome is SyncOutcome.Done -> of(outcome.report, hasNetwork)
        outcome is SyncOutcome.Unreachable -> if (stopped != null) AutoSyncPolicy.Result.FAILED else of(outcome.failure, hasNetwork)
        // A game or another run was in the way, or the first sync is open: the next try finds out.
        else -> AutoSyncPolicy.Result.BUSY
    }

    /** Questions and games held for the launch are not failures: trying again changes nothing. */
    private fun of(r: SyncReport, hasNetwork: Boolean): AutoSyncPolicy.Result {
        val failure = r.failure
        return when {
            r.gameStarted -> AutoSyncPolicy.Result.BUSY
            r.stopped == CancelToken.Reason.CANCELLED -> CANCELLED
            r.stopped != null -> AutoSyncPolicy.Result.PARTIAL
            failure is DavFailure.Network -> of(failure, hasNetwork)
            failure != null || r.errors.isNotEmpty() -> AutoSyncPolicy.Result.FAILED
            else -> AutoSyncPolicy.Result.OK
        }
    }

    fun of(failure: DavFailure, hasNetwork: Boolean): AutoSyncPolicy.Result = when {
        failure !is DavFailure.Network -> AutoSyncPolicy.Result.FAILED
        hasNetwork -> AutoSyncPolicy.Result.UNREACHABLE
        else -> AutoSyncPolicy.Result.UNREACHABLE_NO_NET
    }

    /** Null: the states had nothing to do (off, or no state at this eject). */
    fun of(r: StateReport?, hasNetwork: Boolean): AutoSyncPolicy.Result = when {
        r == null -> AutoSyncPolicy.Result.OK
        r.stopped == CancelToken.Reason.CANCELLED -> CANCELLED
        else -> r.result(hasNetwork)
    }

    private val ORDER = listOf(
        AutoSyncPolicy.Result.OK, AutoSyncPolicy.Result.PARTIAL, AutoSyncPolicy.Result.BUSY, AutoSyncPolicy.Result.FAILED,
        AutoSyncPolicy.Result.UNREACHABLE, AutoSyncPolicy.Result.UNREACHABLE_NO_NET, AutoSyncPolicy.Result.CANCELLED,
    )

    fun worse(a: AutoSyncPolicy.Result, b: AutoSyncPolicy.Result): AutoSyncPolicy.Result =
        if (ORDER.indexOf(a) >= ORDER.indexOf(b)) a else b
}
