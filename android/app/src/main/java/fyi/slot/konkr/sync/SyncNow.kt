package fyi.slot.konkr.sync

import fyi.slot.konkr.roms.RomWait
import fyi.slot.konkr.saves.cloud.ReachCause
import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.PageKey
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage

/*
 * MENU > Sync Now (docs/test24-spec/SPEC.md 1): saves and states, then ROMs, then one line about both. Pure: the
 * work is behind [SyncNowParts], which sync/android/SyncNowUi.kt fills in.
 */

/** How the saves and states part ended. */
internal sealed class SavesPart {
    object FirstSync : SavesPart()
    object AlreadySyncing : SavesPart()
    object GameStarted : SavesPart()
    data class Cancelled(val left: Int) : SavesPart()
    data class TimedOut(val left: Int) : SavesPart()
    /** [later]: left alone this time and looked at again by itself. */
    data class Done(val synced: Int, val choose: Int, val failed: Int, val later: Int = 0) : SavesPart()
    /** The server could not be reached: nothing was synced, and ROMs are not tried (same server). */
    data class Unreachable(val cause: ReachCause?) : SavesPart()
    /** The run ended without saying how (it could not start, or it threw). */
    object Failed : SavesPart()
}

/** How the ROM part ended: the first of these that applies is said. */
internal data class RomPart(
    val notChecked: Boolean = false,
    val listRead: Boolean = true,
    val allOff: Boolean = false,
    /** Transfers not finished, and what holds them. */
    val open: Int = 0,
    val wait: RomWait? = null,
    val chooseFolder: Boolean = false,
    val unreadable: Boolean = false,
    val noSpace: Boolean = false,
    val needYou: Int = 0,
    val questions: Int = 0,
    val paused: Boolean = false,
    /** Transfers that failed and are still listed under Transfers (a cancelled one is not a failure). */
    val failed: Int = 0,
) {
    companion object {
        val NOT_CHECKED = RomPart(notChecked = true)
        val NOT_READ = RomPart(listRead = false)
    }
}

/** What the PC's requests came to. */
internal data class RequestPart(
    val notRead: Boolean = false,
    val reportSent: Boolean = false,
    val reportWaits: Boolean = false,
    val started: Int = 0,
) {
    companion object {
        val NONE = RequestPart()
    }
}

/** Why a run does not start: the first that applies. */
internal enum class SyncNowRefusal(val line: String) {
    PLAYING("Save and Eject first, then Sync Now."),
    NOT_SET_UP("Not set up yet: Library > Saves > Cloud Saves"),
    MODE_OFF("Sync Mode is Off: Cloud Saves > Options"),
    BAD_ADDRESS("The server address isn't accepted: see Cloud Saves"),
    NO_NETWORK("No network connection. Nothing was synced.");

    companion object {
        fun of(playing: Boolean, setUp: Boolean, modeOn: Boolean, addressOk: Boolean, network: Boolean): SyncNowRefusal? = when {
            playing -> PLAYING
            !setUp -> NOT_SET_UP
            !modeOn -> MODE_OFF
            !addressOk -> BAD_ADDRESS
            !network -> NO_NETWORK
            else -> null
        }
    }
}

internal sealed class SyncNowState {
    object Idle : SyncNowState()
    data class Refused(val why: SyncNowRefusal) : SyncNowState()
    /** [board]: the line of the work that runs now, null before the first. */
    data class Running(val board: String? = null, val cancelling: Boolean = false) : SyncNowState()
    data class Ended(val saves: SavesPart, val roms: RomPart, val requests: RequestPart) : SyncNowState()
}

/** The one status line: at most [MAX] characters, two lines of the page's note. */
internal object SyncNowText {
    const val MAX = 96
    const val TITLE = "Sync Now"
    const val STARTING = "Starting..."
    const val CANCELLING = "Cancelling..."

    fun line(state: SyncNowState): String = when (state) {
        SyncNowState.Idle -> ""
        is SyncNowState.Refused -> state.why.line
        is SyncNowState.Running -> if (state.cancelling) CANCELLING else state.board ?: STARTING
        is SyncNowState.Ended -> ended(state)
    }

    private fun ended(e: SyncNowState.Ended): String {
        val saves = e.saves
        if (saves is SavesPart.Unreachable) return unreachable(saves.cause)
        val both = saves(saves) + ". " + roms(e.roms) + "."
        val requests = requests(e.requests) ?: return both
        val all = "$both $requests."
        // the requests are the first to go: they are also on the PC
        return if (all.length <= MAX && PageContent.wrappedLines(all, PageContent.NOTE_CHARS) <= 2) all else both
    }

    fun unreachable(cause: ReachCause?): String = when (cause) {
        ReachCause.NO_NETWORK -> SyncNowRefusal.NO_NETWORK.line
        ReachCause.TAILSCALE_DOWN -> "Tailscale isn't connected. Nothing was synced."
        ReachCause.SERVER_SILENT -> "The server isn't answering. Nothing was synced."
        null -> "The server can't be reached. Nothing was synced."
    }

    fun saves(p: SavesPart): String = when (p) {
        SavesPart.FirstSync -> "First sync: answer its plan first"
        SavesPart.AlreadySyncing -> "Saves were already syncing"
        SavesPart.GameStarted -> "Saves stopped: a game started"
        is SavesPart.Cancelled -> "Saves cancelled" + left(p.left)
        is SavesPart.TimedOut -> "Saves timed out" + left(p.left)
        is SavesPart.Done -> if (p.synced == 0 && p.choose == 0 && p.failed == 0) {
            if (p.later > 0) "Saves: ${p.later} left for later" else "Saves up to date"
        } else
            "Saves: ${p.synced} synced" +
                (if (p.choose > 0) ", ${p.choose} need your choice" else "") +
                (if (p.failed > 0) ", ${p.failed} didn't sync" else "")
        is SavesPart.Unreachable -> "Saves not synced"
        SavesPart.Failed -> "Saves didn't sync"
    }

    /** A run cut off before it counted the games has no number to give. */
    private fun left(n: Int): String = if (n > 0) ", $n left" else ""

    fun roms(p: RomPart): String = when {
        p.notChecked -> "ROMs not checked"
        !p.listRead -> "ROM list not read"
        p.allOff -> "ROM Sync is Off"
        // before everything that could read as fine: the Transfers page also shows what still waits
        p.failed > 0 -> "ROMs: ${p.failed} failed, see Transfers"
        p.open > 0 -> when (p.wait) {
            RomWait.PAUSED -> "ROMs: ${p.open} paused"
            RomWait.WIFI -> "ROMs: ${p.open} wait for Wi-Fi"
            RomWait.CHARGING -> "ROMs: ${p.open} wait for the charger"
            RomWait.PLAYING, null -> "ROMs: ${p.open} queued"
        }
        p.chooseFolder -> "ROMs: choose a ROM folder"
        p.unreadable -> "ROMs: a folder can't be read"
        p.noSpace -> "ROMs: not enough space"
        p.needYou > 0 -> "ROMs: ${p.needYou} need you"
        p.questions > 0 -> "ROMs: ${p.questions} " + (if (p.questions == 1) "question" else "questions") + " in ROM Sync"
        p.paused -> "ROM Sync is paused"
        else -> "ROMs up to date"
    }

    fun requests(p: RequestPart): String? = when {
        p.notRead -> "PC requests not read"
        p.reportSent -> "Debug report sent"
        p.reportWaits -> "Debug report waits"
        p.started > 0 -> "${p.started} PC " + (if (p.started == 1) "request" else "requests") + " started"
        else -> null
    }
}

/** What a run needs from the app. Every call and callback is on the UI thread. */
internal interface SyncNowParts {
    fun refusal(): SyncNowRefusal?
    fun saves(over: (SavesPart) -> Unit)
    fun roms(cancelled: () -> Boolean, then: (RomPart, RequestPart) -> Unit)
    /** False: the saves part cannot be cancelled now (an answer is being applied; that was said). */
    fun cancelSaves(): Boolean
    /** So that Didn't Sync is current. */
    fun recount()
    fun ended(state: SyncNowState)
}

/** One run at a time. UI thread. */
internal class SyncNowRun(private val parts: SyncNowParts) {
    var state: SyncNowState = SyncNowState.Idle
        private set

    @Volatile var running = false
        private set

    @Volatile private var cancelled = false
    private var inSaves = false

    /** False: a run is going on, and nothing new was started. */
    fun start(): Boolean {
        if (running) return false
        running = true
        cancelled = false
        val no = parts.refusal()
        if (no != null) {
            end(SyncNowState.Refused(no), recount = false)
            return true
        }
        state = SyncNowState.Running()
        inSaves = true
        parts.saves { saves ->
            inSaves = false
            if (saves is SavesPart.Unreachable || cancelled) end(SyncNowState.Ended(saves, RomPart.NOT_CHECKED, RequestPart.NONE))
            else parts.roms({ cancelled }) { roms, requests -> end(SyncNowState.Ended(saves, roms, requests)) }
        }
        return true
    }

    fun cancel() {
        if (!running || cancelled) return
        if (inSaves && !parts.cancelSaves()) return
        cancelled = true
    }

    /** What the page shows: [board] is the line of the work that runs now. */
    fun shown(board: String?): SyncNowState = if (running) SyncNowState.Running(board, cancelled) else state

    private fun end(with: SyncNowState, recount: Boolean = true) {
        state = with
        running = false
        if (recount) parts.recount()
        parts.ended(with)
    }
}

/** The SYNC NOW page: at most four rows, so it fits the smallest screen. */
internal object SyncNowPages {
    const val ID = "sync-now"

    data class View(val line: String, val running: Boolean, val didntSync: Int)

    interface Actions {
        fun sync()
        fun cancel()
        fun problems()
        fun details(nav: PageNav)
    }

    fun page(view: () -> View, act: Actions) = SlotPage.question(ID, "SYNC NOW") {
        val v = view()
        // no row has a note of its own, so this one stays under the title
        note(v.line)
        action("SYNC AGAIN", value = if (v.running) "Running" else null, key = "sync") { if (!v.running) act.sync() }
        if (v.didntSync > 0) nav("DIDN'T SYNC", count = v.didntSync) { close(); act.problems() }
        nav("DETAILS") { act.details(this) }
        action("CLOSE") { close() }
        start("sync")
        if (v.running) legend(PageKey.X, "Cancel Sync") { act.cancel() }
    }
}
