package fyi.slot.konkr.saves.cloud.android

import fyi.slot.konkr.saves.cloud.StateLeftKind
import fyi.slot.konkr.saves.Candidate
import fyi.slot.konkr.saves.LaunchDecision
import fyi.slot.konkr.saves.LaunchRestoreEvents
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.RestoreResult
import fyi.slot.konkr.saves.SaveIndex
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.SaveLocator
import fyi.slot.konkr.saves.SaveRestore
import fyi.slot.konkr.saves.SaveSource
import fyi.slot.konkr.saves.cloud.CancelToken
import fyi.slot.konkr.saves.cloud.SyncTimeouts
import fyi.slot.konkr.saves.cloud.CloudConflict
import fyi.slot.konkr.saves.cloud.ConflictReason
import fyi.slot.konkr.saves.cloud.CloudLayout
import fyi.slot.konkr.saves.cloud.CloudSource
import fyi.slot.konkr.saves.cloud.CloudSync
import fyi.slot.konkr.saves.cloud.LaunchBudget
import fyi.slot.konkr.saves.cloud.NotCheckedWhy
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.LocalIo
import fyi.slot.konkr.saves.cloud.MiniHttp
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.PreconditionProbe
import fyi.slot.konkr.saves.cloud.Reach
import fyi.slot.konkr.saves.cloud.ReachCause
import fyi.slot.konkr.saves.cloud.Redact
import fyi.slot.konkr.saves.cloud.RemoteCheck
import fyi.slot.konkr.saves.cloud.SyncMode
import fyi.slot.konkr.saves.cloud.Resolution
import fyi.slot.konkr.saves.cloud.ResolveResult
import fyi.slot.konkr.saves.cloud.Side
import fyi.slot.konkr.saves.cloud.SyncOutcome
import fyi.slot.konkr.saves.cloud.SyncReport
import fyi.slot.konkr.saves.cloud.StateReport
import fyi.slot.konkr.ui.Notice
import fyi.slot.konkr.ui.NoticeKind
import fyi.slot.konkr.saves.cloud.WebDavApi
import fyi.slot.konkr.saves.cloud.WebDavClient
import fyi.slot.konkr.saves.sha256Hex
import java.io.IOException
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask

/*
 * The parts of the Cloud Saves glue (task G, WG5) that need no Android classes: texts, the
 * re-entrant game-loader LocalIo, and the "no save on this device, the cloud has one" restore
 * at launch. Unit-tested (CloudUiLogicTest); CloudUi.kt is the Android side.
 */

/** What a launch hook found: go on, or back to the shelf (the player chose BACK, B or nothing). */
internal enum class LaunchGo { START, BACK }

/**
 * S1: when a game that stayed loaded while slot was away is looked at. One look at a time, with its page; one that did not
 * reach the server is owed, and comes again when a network does. What the player kept playing on is not asked about again
 * until the cloud has something else. Thread-safe.
 */
internal class ResumeLook(private val clock: () -> Long) {
    private var busy = false
    private var owed = false
    private var endedAt = 0L
    private val kept = HashSet<String>()

    /** A look may start now ([ended] follows). */
    @Synchronized
    fun begin(): Boolean {
        if (busy) return false
        busy = true
        return true
    }

    /** [reached]: the server answered. */
    @Synchronized
    fun ended(reached: Boolean) {
        busy = false
        owed = !reached
        endedAt = clock()
    }

    /** A network appeared or changed, which Android says every few seconds: how long to wait for another look, null: none is owed. */
    @Synchronized
    fun again(): Long? = if (!owed || busy) null else (endedAt + AGAIN_MS - clock()).coerceIn(0L, AGAIN_MS)

    @Synchronized
    fun keep(id: String) {
        kept.add(id)
    }

    @Synchronized
    fun isKept(id: String): Boolean = id in kept

    /** The game is gone: nothing is owed any more. */
    @Synchronized
    fun over() {
        owed = false
    }

    companion object {
        const val AGAIN_MS = 5_000L
    }
}

/** M1: the launches that the cloud is not asked about. */
internal object LaunchLook {
    /**
     * True when this launch goes on with no question and no request: the save may be under the other core's name
     * ([sharedGba]), the game is [paused], or its save is [uncopied] to the save folder. Such a launch can still start
     * from an old save of another folder, which its eject makes slot.'s latest one: [note] is called first. Not when it is
     * [sharedGba]: that is noted after the import ([CloudSync.noteStartedFrom]).
     */
    fun noteOnly(sharedGba: Boolean, paused: Boolean, uncopied: Boolean, note: () -> Unit): Boolean {
        if (!sharedGba && !paused && !uncopied) return false
        if (!sharedGba) note()
        return true
    }
}

/**
 * The clearing of an old account's records. The account can be changed again while that is still going on, so an
 * account is only free of the old records once a clearing that began after it was stored went through: else the new
 * server's files would be compared with what was last synced with another one, and could replace saves unasked.
 */
internal class AccountReset(private val prefs: CloudPrefs) {
    private var change = 0
    private var stored = true

    /** No engine may be made while this is true. */
    @Volatile var pending = prefs.resetPending
        private set

    /** The account is about to change. Before the old engine is retired. */
    @Synchronized
    fun begin() {
        change++
        stored = false
        pending = true
    }

    /** After the old engine was retired, before the new address is stored: a restart from here on clears first and syncs after. */
    @Synchronized
    fun retired() {
        prefs.resetPending = true
        prefs.firstSyncDone = false // not absent: with a base left over that would read as "over"
    }

    /** The new account is stored completely. */
    @Synchronized
    fun stored() {
        stored = true
    }

    /** Runs [clear] when it is owed. True: the records are gone and engines may be made. It throws what [clear] throws, and is still owed then. */
    fun finish(clear: () -> Unit): Boolean {
        val mine = synchronized(this) {
            if (!pending || !stored) return false
            change
        }
        clear()
        synchronized(this) {
            if (change != mine || !pending) return false // changed again meanwhile: that change clears once more
            prefs.resetPending = false
            pending = false
            return true
        }
    }
}

/** The answers to a question about a save that is missing here. BACK: B and no answer too. */
internal enum class MissingAnswer { USE, WITHOUT, BACK }

/**
 * The cloud notices (docs/menu-unify/TOASTS.md), in SlotNotice's wire form. A failure, a refusal or a question
 * is a [problem], so it is never dropped as stale. Titles are cut to fit a line, reasons never are.
 * No credentials or hosts: free-text reasons go through [reason].
 */
internal object CloudNotices {
    const val LINE = 48
    const val EJECT_FIRST_TITLE = "Eject the game first"
    const val COMPARED_AT_EXIT = "Your save is compared when you exit"

    private fun wire(kind: NoticeKind, title: String, hint: String): String = wire(kind.code, title, hint)

    private fun wire(code: String, title: String, hint: String): String =
        listOf(code, "", clean(title), clean(hint)).joinToString(Notice.SEPARATOR.toString())

    private fun clean(text: String) = text.replace(Notice.SEPARATOR, ' ')

    /** A save state that is left as it is, said once at the launch. */
    fun stateLeft(kind: StateLeftKind): String = when (kind) {
        StateLeftKind.OTHER_SAVE -> news("Cloud save state not used", "It belongs to another save")
        StateLeftKind.NOT_KNOWN -> news("This save state isn't synced yet", "The next eject sends a new one")
        StateLeftKind.NO_DESCRIPTION -> news("Cloud save state not used", "It has no description")
    }

    fun flash(title: String): String = wire(NoticeKind.FLASH, title, "")

    /** Work somebody waits for: it shows until SlotNotice.clear([topic]). */
    fun progress(title: String, topic: String): String =
        listOf(NoticeKind.PROGRESS.code, topic, clean(title), "").joinToString(Notice.SEPARATOR.toString())

    /** News about saves: kept until its turn, so "Syncing..." on screen can't outlast it. */
    fun news(title: String, hint: String = ""): String = wire(Notice.KEPT, title, hint)

    fun problem(title: String, hint: String = ""): String = wire(NoticeKind.PROBLEM, title, hint)

    /** A save was replaced: it waits until it has been seen, and no other problem pushes it out. */
    private fun keptProblem(title: String, hint: String): String = wire(Notice.KEPT_PROBLEM, title, hint)

    /** [redact] on the two shown fields only: a very short secret must not break the kind or the separators. */
    fun redacted(wire: String, redact: (String) -> String): String = wire.split(Notice.SEPARATOR)
        .mapIndexed { i, field -> if (i < 2) field else redact(field) }
        .joinToString(Notice.SEPARATOR.toString())

    /** [prefix] + [title] + [suffix] on one line: the title is cut, never the words around it. */
    fun fit(title: String, prefix: String = "", suffix: String = "", line: Int = LINE): String {
        val room = maxOf(line - prefix.length - suffix.length, 8)
        val cut = if (title.length <= room) title else title.take(room - 1).trimEnd() + "\u2026"
        return prefix + cut + suffix
    }

    private val WEB_ADDRESS = Regex("(?i)\\b(https?|davs?)://[^\\s,;)\"']+")
    private val QUOTED_HOST = Regex("(?i)\\bhost \"[^\"]*\"")
    private val TAILNET_NAME = Regex("(?i)\\b([a-z0-9-]+\\.)+(ts\\.net|local|lan)\\b")

    /** A free-text failure reason without server addresses; [host] is the configured server's. */
    fun reason(raw: String?, host: String = ""): String {
        var text = raw.orEmpty()
        text = WEB_ADDRESS.replace(text, "the server")
        text = QUOTED_HOST.replace(text, "host")
        if (host.length > 2) text = text.replace(Regex("(?i)(?<![A-Za-z0-9.-])" + Regex.escape(host) + "(?![A-Za-z0-9-])"), "the server")
        text = TAILNET_NAME.replace(text, "the server")
        return Redact.IP_ADDRESS.replace(text, "the server")
    }

    fun gameReason(title: String, why: String?): String = fit(title, line = 30) + ": " + reason(why)

    fun ejectFirst(): String = problem(EJECT_FIRST_TITLE)

    /** One notice for everything newly listed under Didn't Sync. */
    fun didNotSync(n: Int): String =
        problem(if (n == 1) "1 item didn't sync" else "$n items didn't sync", "See Cloud Saves")

    /** A failed request in one line: never the failure's detail (the page's status line and the log keep it). */
    fun cause(failure: DavFailure): String = when (failure) {
        is DavFailure.Unauthorized -> "Server refused the user or password"
        is DavFailure.Forbidden -> "Server refused access (403)"
        is DavFailure.NotFound -> "Server address not found (404)"
        is DavFailure.Network -> "The server could not be reached"
        is DavFailure.Tls -> "Secure connection failed (certificate)"
        is DavFailure.Refused -> if (failure.detail.contains("http", ignoreCase = true)) "Use the https:// address (Server and Login)"
        else "The request was refused on this device"
        is DavFailure.ServerError -> "Server error ${failure.status}"
        is DavFailure.Protocol -> "The server's answer couldn't be read"
        else -> "Unexpected answer ${failure.status}"
    }

    fun syncFailed(failure: DavFailure): String = problem("Couldn't sync", cause(failure))

    fun copiesUnreadable(failure: DavFailure): String = problem("Couldn't read the cloud copies", cause(failure))

    fun syncStopped(reason: CancelToken.Reason, timeoutMs: Long): String = problem(
        if (reason == CancelToken.Reason.TIMED_OUT) "Sync timed out after ${SyncTimeouts.text(timeoutMs)}" else "Sync cancelled",
        "Nothing was changed",
    )

    /** X on a page of another run: it would stop the answer being applied too. */
    fun cancelLater(): String = problem("Your choice is still being applied", "Cancel again when it has finished")

    /** A refusal: a flash would be dropped behind the "Syncing..." line and the player would think it ran. */
    fun alreadyRunning(): String = problem("A sync is already running")

    fun firstSyncFirst(): String = problem("Do the first sync first", "Cloud Saves > Sync Now")

    fun cleanUpRunning(): String = problem("Clean Up Save Names is running", "Answer again when it has finished")

    fun stateInSlot(slot: String, title: String): String = news("State is in slot $slot", fit(title))

    fun pullFailed(why: String?): String = problem("Couldn't pull it", reason(why))

    fun restored(title: String): String = news("Cloud save restored", fit(title))

    /** G1: downloaded games got their saves ([titles], not empty). */
    fun savesRestored(titles: List<String>): String =
        if (titles.size == 1) restored(titles[0]) else news("Cloud saves restored", "${titles.size} games")

    /** G1, a game with a save state in the cloud and no save. */
    fun statesRestored(titles: List<String>): String =
        if (titles.size == 1) news("Save state restored", fit(titles[0])) else news("Save states restored", "${titles.size} games")

    /** T3. [starting]: slot has just asked Tailscale to connect; else it does not claim to. */
    fun reach(cause: ReachCause, starting: Boolean): String {
        val n = Reach.notice(cause)
        return problem(n.line1, if (cause == ReachCause.TAILSCALE_DOWN && !starting) "slot syncs once it's connected" else n.line2)
    }

    /** T2: the first sync of an Automatic setup went through. */
    fun setUp(report: SyncReport, choices: Int): String {
        val moved = "${report.pulled.size} down, ${report.pushed.size} up"
        return if (choices == 0) news("Cloud Saves is set up", moved)
        else problem("Cloud Saves is set up", "$moved, $choices need${if (choices == 1) "s" else ""} your choice")
    }

    /** T6: the first good run after the server was away. */
    fun backAgain(waiting: Int): String =
        if (waiting == 0) news("Saves are up to date") else problem("$waiting need${if (waiting == 1) "s" else ""} your choice", CHOOSE_AT)

    fun resuming(device: String, time: String): String =
        news(fit(device.ifBlank { "another device" }, prefix = "Resuming from "), time)

    /** S1: after EJECT AND USE THAT ONE. */
    fun tookTheirs(title: String): String = news("Other device's save is here", fit(title, prefix = "Start ", suffix = " again"))

    /** S1: it could not be put in place; both are kept. */
    fun theirsWaits(): String = problem("Couldn't use the other one yet", "Library > Saves > Cloud Saves")

    /** ST5: another device made a newer moment while this one plays. */
    fun playedOn(device: String): String =
        problem(fit(device.ifBlank { "Another device" }, suffix = " played on since"), "Eject to choose")

    /** E20: the cloud's moment of this game belongs to the shelf's other core. */
    fun otherCore(theirs: String, mine: String): String =
        problem(fit(theirs, prefix = "Save state is for "), fit(mine, prefix = "This device uses "))

    fun restoreFailed(why: String?): String = problem("Couldn't restore the cloud save", reason(why))

    fun using(title: String): String = news("Using the cloud save", fit(title))

    private const val CHOOSE_AT = "Library > Saves > Cloud Saves"

    /** "3 up, 1 down". */
    fun moved(up: Int, down: Int): String = "$up up, $down down"

    /** The notice for the new save-state questions of a run, eject states and manual slots; null: there are none. */
    fun newStateQuestions(report: StateReport): String? =
        (report.asked + report.slotAsked).distinct().size.takeIf { it > 0 }?.let { stateChoices(it) }

    fun needChoice(count: Int): String = problem("$count save${if (count == 1) " needs" else "s need"} your choice", CHOOSE_AT)

    /** A run in the background found new save-state questions: one notice for all of them. */
    fun stateChoices(games: Int): String = problem("$games game${if (games == 1) " needs" else "s need"} your choice", CHOOSE_AT)

    private fun stopped(report: SyncReport, reason: CancelToken.Reason): String = problem(
        if (reason == CancelToken.Reason.TIMED_OUT) "Sync timed out after ${SyncTimeouts.text(report.timeoutMs)}" else "Sync cancelled",
        "${report.pushed.size + report.pulled.size + report.recorded.size} synced, ${report.left} left: Sync Now goes on",
    )

    /** Where a run's long sentences ([SyncReport.notices]) can be read: the Cloud Saves page's Help. */
    const val DETAILS_AT = "Details: Library > Saves > Cloud Saves, Y"

    /** A sync downloaded over the save of [games] (titles, not empty). */
    fun saveReplaced(games: List<String>): String =
        if (games.size == 1) keptProblem("Cloud save replaced this device's", fit(games[0], suffix = ". Undo in Save Backups"))
        else keptProblem("Cloud saves replaced ${games.size} of this device's", "Undo in each game's Save Backups")

    /** The same in whole sentences, with what else the run has to say: for the Cloud Saves page's Help. */
    fun syncNotes(report: SyncReport): List<String> = report.replaced.map {
        "${it.title}: the cloud save replaced this device's. The one it had is in this game's Save Backups > Backups."
    } + report.notices

    /**
     * A sync nobody asked for: nothing when nothing needs the player. A replaced save is told beside a time-out or
     * a choice, never instead of it.
     */
    fun backgroundSync(report: SyncReport, choices: Int): List<String> {
        val out = ArrayList<String>()
        if (report.replaced.isNotEmpty()) out.add(saveReplaced(report.replaced.map { it.title }))
        val reason = report.stopped
        when {
            reason != null -> out.add(stopped(report, reason))
            choices > 0 -> out.add(needChoice(choices))
            report.notices.isNotEmpty() -> out.add(news("Cloud saves: " + moved(report.pushed.size, report.pulled.size), DETAILS_AT))
        }
        return out
    }

    /** A sync the player started, when its report page is not shown: the same facts, a replaced save first. */
    fun syncDone(report: SyncReport, states: StateReport?, choices: Int): List<String> =
        listOfNotNull(
            if (report.replaced.isEmpty()) null else saveReplaced(report.replaced.map { it.title }),
            syncSummary(report, states, choices),
        )

    private fun syncSummary(report: SyncReport, states: StateReport?, choices: Int): String {
        report.stopped?.let { return stopped(report, it) }
        val title = "Cloud saves: " + moved(report.pushed.size, report.pulled.size)
        val trouble = ArrayList<String>()
        if (choices > 0) trouble.add("$choices to choose")
        val failed = report.errors.size + (states?.errors?.size ?: 0) + (states?.problems ?: 0)
        if (failed > 0) trouble.add("$failed failed")
        states?.stopped?.let { trouble.add("states " + if (it == CancelToken.Reason.TIMED_OUT) "timed out" else "cancelled") }
        val rest = ArrayList<String>()
        if (states != null) {
            val up = states.pushed.size + states.manualPushed.size
            val down = states.pulled.size + states.manualPulled.size
            if (up + down > 0) rest.add("states " + moved(up, down))
        }
        val hint = (trouble + rest).joinToString(", ").ifEmpty { if (report.notices.isEmpty()) "" else DETAILS_AT }
        return if (trouble.isEmpty()) news(title, hint) else problem(title, hint)
    }

    /** The counts of a states-only run. Anything beyond up and down is a problem notice, so it is not dropped. */
    fun statesSummary(report: StateReport): String {
        val up = report.pushed.size + report.manualPushed.size
        val down = report.pulled.size + report.manualPulled.size
        val moved = listOfNotNull(if (up > 0) "$up up" else null, if (down > 0) "$down down" else null)
        val title = when {
            moved.isNotEmpty() -> "States: " + moved.joinToString(", ")
            else -> "No save states moved"
        }
        val other = ArrayList<String>()
        if (report.errors.isNotEmpty()) other.add("${report.errors.size} failed")
        val asked = report.asked.size + report.slotAsked.size
        if (asked > 0) other.add("$asked to choose")
        report.stopped?.let {
            other.add((if (it == CancelToken.Reason.TIMED_OUT) "timed out" else "cancelled") + ", ${report.left} left")
        }
        if (report.problems > 0) other.add("${report.problems} not finished")
        if (report.waiting.isNotEmpty()) other.add("${report.waiting.size} waiting")
        if (report.skipped.isNotEmpty()) other.add("${report.skipped.size} left alone")
        if (report.paused.isNotEmpty()) other.add("${report.paused.size} paused")
        return if (other.isEmpty()) news(title) else problem(title, other.joinToString(", "))
    }
}

/** Texts of the Cloud Saves page and its toasts. */
internal object CloudUiText {
    /**
     * Do the save states follow the saves part of a SYNC NOW? Not after a cancel or a time cap (the toast says
     * "press SYNC NOW to continue"), and not when the cap is used up; the states get what is left of one cap.
     */
    fun statesFollow(savesStopped: CancelToken.Reason?, remainingMs: Long?): Boolean =
        savesStopped == null && (remainingMs == null || remainingMs >= 1_000L)

    const val TITLE = "CLOUD SAVES"

    /** The launch check (or USE CLOUD SAVE) found a choice to make: the cloud save was not used. */
    fun needsChoiceToast(): String =
        CloudNotices.problem("Cloud save not used: needs your choice", "Library > Saves > Cloud Saves")
    const val BLOCKED = "Save and Eject first, then sync."
    const val HTTPS_HELP = "Use the https:// address that 'tailscale serve' gives your PC " +
        "(https://<pc>.<tailnet>.ts.net/, see tools/save-server/README.md)."

    /** The message for a plain http:// address that is not this device. */
    const val HTTP_REFUSED = "Plain http:// is not allowed: slot. only talks to a save server over https. " +
        HTTPS_HELP

    /**
     * Why [url] cannot be saved as the server address, or null when it is fine. An http://
     * address to anything but this device gets [HTTP_REFUSED] (cleartext stays off until
     * Andrew decides otherwise); other problems come from [WebDavClient.checkUrl].
     */
    fun urlProblem(url: String): String? {
        val text = url.trim()
        if (text.isEmpty()) return "Enter the server address. $HTTPS_HELP"
        if (text.regionMatches(0, "http://", 0, 7, ignoreCase = true)) {
            val host = try {
                URI(text).host
            } catch (e: Exception) {
                null
            }
            if (host == null || !MiniHttp.isLoopbackHost(host)) return HTTP_REFUSED
        }
        val problem = WebDavClient.checkUrl(text) ?: return null
        return problem.replaceFirstChar { it.uppercaseChar() } + "."
    }

    /** "pc.tail1234.ts.net" for the page, or the address itself when it has no host. */
    fun hostOf(url: String): String = try {
        URI(url.trim()).host ?: url.trim()
    } catch (e: Exception) {
        url.trim()
    }

    /** A failure as the player reads it (never contains credentials: DavFailure details do not). */
    fun describe(failure: DavFailure): String = when (failure) {
        is DavFailure.Unauthorized -> "the server refused the user or password"
        is DavFailure.Forbidden -> "the server refused access (403)"
        is DavFailure.NotFound -> "the server address was not found (404)"
        is DavFailure.Network -> "the server could not be reached"
        is DavFailure.Tls -> "the secure connection failed (certificate). $HTTPS_HELP"
        is DavFailure.Refused -> if (failure.detail.contains("http", ignoreCase = true)) HTTP_REFUSED
        else "the request was refused on this device (${failure.detail})"
        is DavFailure.ServerError -> "server error ${failure.status}"
        is DavFailure.Protocol -> "the server's answer could not be read"
        else -> "unexpected answer ${failure.status}"
    }

    /** [urlProblem] in one note (two lines of 48); the long form is in the page's Help. */
    fun urlProblemShort(url: String): String? {
        val problem = urlProblem(url) ?: return null
        return when {
            url.isBlank() -> "Enter the server address."
            problem == HTTP_REFUSED -> "Plain http:// is refused: use the https:// address from 'tailscale serve'."
            else -> problem
        }
    }

    // The options page: what the selected row's value means.

    fun modeNote(mode: SyncMode): String = when (mode) {
        SyncMode.OFF -> "Off: nothing talks to the server, not even Sync Now."
        SyncMode.MANUAL -> "Manual: only Sync Now talks to the server."
        SyncMode.AUTOMATIC -> "Automatic: syncs when slot starts or comes back, and after an eject."
    }

    fun waitNote(on: Boolean): String =
        if (on) "On: a launch waits for the cloud, up to Launch Check Wait (Automatic only)."
        else "Off: a launch doesn't wait; the cloud is checked in the background."

    fun tailscaleNote(on: Boolean): String =
        if (on) "On: slot asks Tailscale to connect when the server needs it."
        else "Off: slot never starts Tailscale."

    const val RUNNING_NOTE = "A sync is running. X cancels it."

    const val APPLYING_NOTE = "Your choice is being applied. Sync again after it."

    const val BUDGET_NOTE = "How long a launch waits for the cloud with Wait for Cloud Check on."

    fun timeoutNote(ms: Long): String =
        if (ms <= 0) "A sync may run as long as it needs."
        else "A sync run stops after ${SyncTimeouts.text(ms)} and carries on at the next Sync Now."

    fun statesNote(on: Boolean): String =
        if (on) "On: the state made when you eject syncs too, with the save it goes with."
        else "Off: saves sync, save states don't."

    const val UNDO_NOTE = "Puts this device's previous save state back. The cloud one is kept as a backup."

    const val OPTIONS_HELP = "Sync mode: OFF does nothing. MANUAL syncs only when you press SYNC NOW; slot still gets the save " +
        "of a game it just downloaded, and asks the cloud when you start a game with no save here. " +
        "AUTOMATIC gets the newest saves when slot starts or comes back, checks the cloud before a launch and uploads when you eject. " +
        "Wait for cloud check (AUTOMATIC only) makes a launch wait for the cloud, up to the LAUNCH CHECK WAIT (10 s by default). " +
        "Sync save states also sends the state slot. makes when you eject (AUTOMATIC) or on SYNC NOW, " +
        "so another device can resume from that moment (with the save it goes with). " +
        "Start Tailscale lets slot ask the Tailscale app to connect when your server is on your tailnet and can't be reached; " +
        "slot can't sign in for you."

    /** The status line kept after a sync. Null leaves the previous one. */
    fun statusAfter(outcome: SyncOutcome, time: String): String? = when (outcome) {
        is SyncOutcome.Done -> statusAfter(outcome.report, time)
        is SyncOutcome.NeedsFirstSyncConfirmation -> "First sync waiting for your OK (SYNC NOW)."
        is SyncOutcome.Unreachable -> "Last try $time: ${describe(outcome.failure)}."
        SyncOutcome.GameRunning, SyncOutcome.AlreadyRunning, SyncOutcome.NotStarted -> null
    }

    fun statusAfter(report: SyncReport, time: String): String {
        report.stopped?.let { reason ->
            val done = report.pushed.size + report.pulled.size + report.recorded.size
            return SyncTimeouts.stoppedText(reason, report.timeoutMs, done, report.left)
        }
        val sb = StringBuilder("Synced $time: ").append(report.summary()).append('.')
        report.errors.lastOrNull()?.let { sb.append(" Last error: ").append(it).append('.') }
        return sb.toString()
    }

    /** The page's short form of [HTTP_REFUSED]. */
    const val HTTP_SHORT = "Plain http:// is refused: use the https:// address from 'tailscale serve' " +
        "(SERVER AND LOGIN)."

    private val HASHED_NAME = Regex(" \\[[0-9a-f]{8}]$")

    /** A save name with the " [1a2b3c4d]" code slot. adds when two ROMs share a file name. */
    fun hasHashedSaveName(saveStem: String): Boolean = HASHED_NAME.containsMatchIn(saveStem)

    /** The page note for games whose save name carries a code: it will not match the same game on another device. */
    fun hashedNamesNote(count: Int): String =
        if (count <= 0) ""
        else " $count game${if (count == 1) " has" else "s have"} a code in its save name (like Game [1a2b3c4d]), so " +
            "${if (count == 1) "its" else "their"} saves do not match the same game on another device. " +
            "Library > Saves > Clean Up Save Names fixes this when the other ROM with that file name is gone."

    /** The one line under the page's heading: what the player should do or know first. */
    fun pageNote(url: String, user: String, mode: SyncMode, firstSyncPending: Boolean?, conflicts: Int): String = when {
        url.isEmpty() -> "No server set: choose Server and Login."
        urlProblem(url) != null -> urlProblemShort(url).orEmpty()
        user.isEmpty() -> "No user set: choose Server and Login."
        conflicts > 0 -> "$conflicts save${if (conflicts == 1) " needs" else "s need"} your choice: Choose Saves."
        firstSyncPending == true && mode == SyncMode.MANUAL -> "First sync pending: Sync Now shows its plan."
        else -> modeNote(mode)
    }

    /** [CloudPrefs.lastStatus] as a value: when, or how it ended. The whole line is in Help. */
    fun lastSync(status: String): String = when {
        status.isEmpty() || status.startsWith("New server or user") -> "Not synced yet"
        status.startsWith("Synced ") -> status.removePrefix("Synced ").substringBefore(": ") +
            if (status.contains("Last error") || Regex("\\d+ (failed|not finished)").containsMatchIn(status)) ", errors" else ""
        status.startsWith("Last try ") -> "Failed " + status.removePrefix("Last try ").substringBefore(": ")
        status.startsWith("Timed out") -> "Timed out"
        status.startsWith("Cancelled") -> "Cancelled"
        status.startsWith("First sync waiting") -> "Waiting for your OK"
        else -> CloudNotices.fit(status, line = 24)
    }

    /** The page's warnings as values; the sentences are in Help. */
    fun shortWarnings(preconditionsIgnored: Boolean, clock: Boolean, storage: Boolean, pausedGames: Int, hashedNames: Int): List<String> =
        listOfNotNull(
            if (preconditionsIgnored) "Only new saves upload" else null,
            if (clock) "This device's clock is off" else null,
            if (storage) "Save server is filling up" else null,
            if (pausedGames > 0) "$pausedGames game${if (pausedGames == 1) "" else "s"} paused" else null,
            if (hashedNames > 0) "$hashedNames coded save name${if (hashedNames == 1) "" else "s"}" else null,
        )

    /** Everything about the state of the sync, most important first: the page's Help. */
    fun page(
        url: String,
        user: String,
        device: String,
        mode: SyncMode,
        wait: Boolean,
        status: String,
        firstSyncPending: Boolean?,
        conflicts: Int,
        preconditionsIgnored: Boolean = false,
        warnings: String = "",
        /** 3.0.20 (G): "Last launch check ..." ("" = none yet). */
        launchCheck: String = "",
        /** [CloudPrefs.syncNotes]: what the last syncs replaced or changed, whole. */
        notes: String = "",
    ): String {
        val lines = ArrayList<String>()
        if (url.isEmpty()) {
            lines.add("No server set: choose SERVER AND LOGIN.")
        } else {
            val who = if (user.isEmpty()) "no user" else user
            lines.add("${hostOf(url)} as $who, this device: $device")
            urlProblem(url)?.let { lines.add(if (it == HTTP_REFUSED) HTTP_SHORT else it) }
        }
        if (preconditionsIgnored && url.isNotEmpty()) lines.add(PRECONDITIONS_WARNING)
        val state = StringBuilder(
            when (mode) {
                SyncMode.OFF -> "Sync OFF."
                SyncMode.MANUAL -> "Sync MANUAL (only SYNC NOW)."
                SyncMode.AUTOMATIC -> "Sync AUTOMATIC, wait for cloud check ${if (wait) "ON" else "OFF"}."
            },
        )
        if (firstSyncPending == true && url.isNotEmpty() && mode != SyncMode.AUTOMATIC) state.append(" First sync pending: SYNC NOW shows its plan.")
        if (launchCheck.isNotEmpty() && url.isNotEmpty()) state.append(' ').append(launchCheck).append('.')
        lines.add(state.toString())
        if (conflicts > 0) lines.add("$conflicts save${if (conflicts == 1) "" else "s"} need your choice.")
        if (warnings.isNotEmpty() && url.isNotEmpty()) lines.add(warnings)
        when {
            status.isNotEmpty() -> lines.add(status)
            url.isNotEmpty() -> lines.add("Not synced yet.")
        }
        if (notes.isNotEmpty() && url.isNotEmpty()) lines.add("Notes of the last syncs:\n$notes")
        return lines.joinToString("\n")
    }

    fun conflict(c: CloudConflict, time: (Long) -> String): String {
        fun side(mtime: Long, size: Long, blank: Boolean?) =
            (if (mtime > 0) time(mtime) else "time unknown") + ", " + sizeText(size) + (if (blank == true) ", looks blank" else "")
        if (c.remoteMissing) {
            return "${c.game.title} (${c.key.ext}): ${reasonText(c)} This device's copy " +
                "(${side(c.localMtime, c.localSize, c.localBlank)}) would be uploaded; the cloud has no copy of it now." +
                notesText(c) + " Upload it?"
        }
        val copies = "this device's copy (${side(c.localMtime, c.localSize, c.localBlank)}) and the " +
            "cloud's (${side(c.remoteMtime, c.remoteSize, c.remoteBlank)})"
        val why = when (c.reason) {
            ConflictReason.NEVER_SYNCED -> "differ and were never synced."
            ConflictReason.CHANGED_BOTH ->
                "both changed since the last sync, and the times cannot say which is newer."
            ConflictReason.UNCHECKED ->
                "differ: this game was played without the cloud being checked first, so nothing is picked for you."
            ConflictReason.SHRINKS ->
                "differ, and the newer one is much smaller than the other (it may be cut short or blank), " +
                    "so nothing is replaced without you."
            ConflictReason.CLOCK_SKEW ->
                "both changed since the last sync, and this device's clock is too far off the server's to tell which is newer."
            ConflictReason.MANUAL_MODE ->
                "both changed since the last sync. Sync mode is Manual: choose which to keep."
            ConflictReason.FRESH_START ->
                "differ. This device started without its synced save, so its copy may be a fresh start."
            ConflictReason.BLANK ->
                "differ, and the copy that would replace the other looks blank, so nothing is replaced without you."
            ConflictReason.SIZE_CHANGED ->
                "differ in size (another core, game version or a damaged file?), so nothing is replaced without you."
            ConflictReason.CONCURRENT ->
                "both changed: the cloud copy was replaced by another device while you played here. Both hold new progress."
            ConflictReason.STATE_AHEAD ->
                "differ. ${reasonText(c)} Your choice counts for the save state too."
            ConflictReason.OLD_COPY ->
                "differ. The synced save is missing from this game's save folder, and this device's copy may be older."
        }
        // MANUAL_MODE's wording already asks for the choice.
        val question = if (c.reason == ConflictReason.MANUAL_MODE) "" else " Which one should be kept?"
        return "${c.game.title} (${c.key.ext}): $copies $why${notesText(c)}$question"
    }

    /** 3.0.20: one short sentence per reason (the card's reason line and the notes). */
    fun reasonText(reason: ConflictReason): String = when (reason) {
        ConflictReason.NEVER_SYNCED -> "Never synced, and the copies differ."
        ConflictReason.CHANGED_BOTH -> "Both changed since the last sync."
        ConflictReason.UNCHECKED -> "Played without the cloud being checked first."
        ConflictReason.SHRINKS -> "The new copy is much smaller."
        ConflictReason.CLOCK_SKEW -> "This device's clock is off, so times cannot be compared."
        ConflictReason.MANUAL_MODE -> "Both changed (Sync mode Manual)."
        ConflictReason.FRESH_START -> "This device started without its synced save."
        ConflictReason.BLANK -> "The new copy looks blank."
        ConflictReason.SIZE_CHANGED -> "The save changed size."
        ConflictReason.CONCURRENT -> "Another device changed the cloud copy while you played here."
        ConflictReason.STATE_AHEAD -> "One device played on from a save state since the last sync."
        ConflictReason.OLD_COPY -> "The synced save is missing here; this device's copy may be older."
    }

    /** ST4: [reasonText] of the question's own reason, which for STATE_AHEAD says who played on. */
    private fun reasonText(c: CloudConflict): String = when {
        c.reason != ConflictReason.STATE_AHEAD || c.stateAhead == null -> reasonText(c.reason)
        c.stateAhead == Side.DEVICE -> "You played on here from a save state since the last sync."
        else -> "Another device played on from a save state since."
    }

    private fun notesText(c: CloudConflict): String =
        CloudSync.REASON_ORDER.filter { it in c.notes && it != c.reason }.joinToString("") { " Also: " + reasonText(it) }

    /**
     * 3.0.20 (G): the notice when the launch check ended NotChecked. [budgetMs] is the
     * LAUNCH CHECK BUDGET in use. A problem, as before: the game starts unchecked.
     */
    fun notCheckedToast(why: NotCheckedWhy, budgetMs: Long): String {
        val cause = when (why) {
            NotCheckedWhy.UNREACHABLE -> "no answer in ${LaunchBudget.text(budgetMs)}"
            NotCheckedWhy.BUSY -> "another sync was running"
            NotCheckedWhy.ERROR -> "the check failed"
            NotCheckedWhy.MANUAL -> "sync mode is Manual"
            NotCheckedWhy.WAIT_OFF -> "Wait for cloud check is off"
        }
        return CloudNotices.problem("Cloud check skipped: $cause", CloudNotices.COMPARED_AT_EXIT)
    }

    /** 3.0.20 (G): the Cloud Saves page's "last launch check" line (stored as [CloudPrefs.lastLaunchCheck]). */
    fun launchCheckLine(time: String, title: String, result: String): String = "Last launch check $time, $title: $result"

    /** T6: a state another device announced over ten minutes ago: a line in Help. */
    fun lateState(device: String, game: String): String =
        "${device.ifBlank { "Another device" }} has not sent its save state of $game yet."

    /** 3.0.20 (G): the result part of [launchCheckLine]. */
    fun launchResult(why: NotCheckedWhy?, budgetMs: Long): String = when (why) {
        null -> "checked"
        NotCheckedWhy.UNREACHABLE -> "skipped, server unreachable within ${LaunchBudget.text(budgetMs)}"
        NotCheckedWhy.BUSY -> "skipped, busy (another sync was running)"
        NotCheckedWhy.ERROR -> "skipped, error"
        NotCheckedWhy.MANUAL -> "not run (MANUAL)"
        NotCheckedWhy.WAIT_OFF -> "in the background (wait off)"
    }

    /** 3.0.20 (H): the short CHOOSE A SAVE message above the two cards. */
    fun conflictHeadline(c: CloudConflict): String =
        "${c.game.title}: ${reasonText(c)}${notesText(c)}"

    /**
     * 3.0.20 (H): the two cards' lines (first line bright): this device's and the cloud's copy, with size, saved
     * time, device name where known and what is special about that copy.
     */
    fun conflictCards(c: CloudConflict, deviceName: String, cloudDevice: String?, time: (Long) -> String): Pair<List<String>, List<String>> {
        fun saved(mtime: Long) = if (mtime > 0) "Saved ${time(mtime)}" else "Saved: time unknown"
        val device = ArrayList<String>()
        device.add("THIS DEVICE" + if (deviceName.isNotBlank()) " ($deviceName)" else "")
        device.add("${saved(c.localMtime)} · ${sizeText(c.localSize)}")
        val dNotes = ArrayList<String>()
        if (c.localBlank) dNotes.add("looks blank")
        if (c.reason == ConflictReason.FRESH_START || ConflictReason.FRESH_START in c.notes) dNotes.add("started without the synced save")
        if (c.reason == ConflictReason.OLD_COPY || ConflictReason.OLD_COPY in c.notes) dNotes.add("may be an older copy")
        if (c.stateAhead == Side.DEVICE) dNotes.add("played on from a save state")
        if (dNotes.isNotEmpty()) device.add(dNotes.joinToString(", ").replaceFirstChar { it.uppercase() })
        val cloud = ArrayList<String>()
        if (c.remoteMissing) {
            cloud.add("CLOUD")
            cloud.add("No copy in the cloud")
        } else {
            cloud.add("CLOUD" + (cloudDevice?.takeIf { it.isNotBlank() }?.let { " (from $it)" } ?: ""))
            cloud.add("${saved(c.remoteMtime)} · ${sizeText(c.remoteSize)}")
            val cNotes = ArrayList<String>()
            if (c.remoteBlank == true) cNotes.add("looks blank")
            if (c.reason == ConflictReason.CONCURRENT || ConflictReason.CONCURRENT in c.notes) cNotes.add("changed by another device while you played")
            if (c.stateAhead == Side.CLOUD) cNotes.add("played on from a save state")
            if (cNotes.isNotEmpty()) cloud.add(cNotes.joinToString(", ").replaceFirstChar { it.uppercase() })
        }
        return device to cloud
    }

    // --- 3.0.20 (S-ASK) eject-state questions ---------------------------------------------------

    fun stateQuestionHeadline(title: String): String =
        "$title: both this device's resume state and the cloud's changed. Which moment should both devices resume from?"

    fun stateQuestionCards(q: fyi.slot.konkr.saves.cloud.StateIndex.Question, deviceName: String, time: (Long) -> String): Pair<List<String>, List<String>> {
        fun made(ms: Long) = if (ms > 0) "Made ${time(ms)}" else "Made: time unknown"
        val device = listOf("THIS DEVICE'S STATE" + if (deviceName.isNotBlank()) " ($deviceName)" else "", "${made(q.localMadeMs)} · ${sizeText(q.localSize)}")
        val cloud = listOf("CLOUD STATE" + if (q.remoteDevice.isNotBlank()) " (from ${q.remoteDevice})" else "", "${made(q.remoteMadeMs)} · ${sizeText(q.remoteSize)}")
        return device to cloud
    }

    fun stateResolved(r: fyi.slot.konkr.saves.cloud.CloudStates.StateResolve, title: String, keepCloud: Boolean): String = when (r) {
        fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Done ->
            CloudNotices.news(if (keepCloud) "Kept the cloud's save state" else "Kept this device's save state", CloudNotices.fit(title))
        fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Stale ->
            CloudNotices.problem(CloudNotices.fit(title, suffix = " changed meanwhile"), "The next sync looks again")
        is fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Failed ->
            CloudNotices.problem("Couldn't apply the choice", CloudNotices.gameReason(title, r.message))
    }

    /** L2: the confirmation after a state card was tapped. [sent]: this device's state goes up ([CloudStates.sendable]). */
    fun stateCardConfirm(title: String, keepCloud: Boolean, sent: Boolean = true): String = if (keepCloud) {
        "Use the cloud's save state of $title on this device? This device's state is kept in the autosave backups (RESTORE AUTOSAVE)."
    } else if (!sent) {
        "Keep this device's save state of $title? It stays on this device and isn't uploaded: slot can't tell which save it goes with. " +
            "The cloud's state stays there. Your next eject here sends a new one."
    } else {
        "Keep this device's save state of $title and upload it? The cloud's state is kept on the server as a copy that is never overwritten."
    }

    fun keepBothQuestion(title: String): String =
        "Which copy should $title use now? The other one is kept in the cloud's " +
            "_versions folder and in _replaced on this device."

    /** 3.0.20 (H/I): the confirmation after a card was tapped. */
    fun cardConfirm(c: CloudConflict, cloud: Boolean): String = if (cloud) {
        "Use the cloud copy of ${c.game.title}? This device's copy is backed up first (Save Backups > Backups)."
    } else {
        "Keep this device's copy of ${c.game.title}? " +
            if (c.remoteMissing) "It is uploaded to the cloud." else "The cloud's copy is kept in the server's _versions folder."
    }

    // --- 3.0.20: SYNC THIS GAME and CLOUD COPIES ---------------------------------------------------

    /** E2: the second confirmation when a state's game version cannot be checked. */
    const val UNKNOWN_ROM_QUESTION = "slot. cannot check which version of the game this save state was made with " +
        "(this game's ROM, or the state's description, has no ROM identity to compare). A state from another version " +
        "may not load or may behave wrongly. Pull it anyway?"

    const val FIRST_SYNC_FIRST = "Do the first cloud sync first: SYNC NOW on the Cloud Saves page shows its plan."

    fun syncPausedQuestion(title: String): String =
        "Cloud sync is PAUSED for $title. Sync it this once anyway? It stays paused afterwards."

    fun copiesHeadline(title: String, versions: Int, states: Int): String =
        "$title: this device's save, the cloud's, $versions older cloud cop${if (versions == 1) "y" else "ies"} and $states save state${if (states == 1) "" else "s"}. " +
            "Tap or choose one to put it on this device; nothing on the server changes."

    fun copyCardHere(device: String, here: Pair<Long, Long>?, time: (Long) -> String): List<String> =
        listOf("THIS DEVICE" + if (device.isNotBlank()) " ($device)" else "",
            if (here == null) "No save here" else (if (here.second > 0) "Saved ${time(here.second)}" else "Saved: time unknown") + " · ${sizeText(here.first)}")

    fun copyCard(c: fyi.slot.konkr.saves.cloud.SaveCopy, time: (Long) -> String): List<String> = listOf(
        (if (c.current) "CLOUD (current)" else "OLDER CLOUD COPY" + (c.device?.let { " (from $it)" } ?: "")) +
            if (c.ext in SaveKinds.SAVE_EXTS - SaveKinds.PRIMARY_EXT) " .${c.ext}" else "",
        (if (c.savedMs > 0) "Saved ${time(c.savedMs)}" else "Saved: time unknown") + " · ${sizeText(c.size)}",
    )

    /** [heading]: what a manual state is called (its slot). */
    fun stateCard(c: fyi.slot.konkr.saves.cloud.StateCopy, time: (Long) -> String, heading: String? = null): List<String> {
        val m = c.meta
        val head = if (c.manual) heading ?: "CLOUD SAVE STATE" else "CLOUD AUTOSAVE (resume state)"
        val from = m?.device?.takeIf { it.isNotBlank() }?.let { " (from $it)" } ?: ""
        val made = if (m != null && m.madeMs > 0) "Made ${time(m.madeMs)}" else "Made: time unknown"
        return listOf(head + from, "$made · ${sizeText(c.size)}" + if (m == null) " · no description yet" else "")
    }

    fun pullCopyQuestion(title: String, c: fyi.slot.konkr.saves.cloud.SaveCopy, time: (Long) -> String): String =
        "Put this cloud copy of $title (${copyCard(c, time).joinToString(", ")}) on this device? " +
            "Your current save is backed up first; Save Backups > Backups puts it back." +
            if (c.current) "" else " The next sync uploads it as the newest (the cloud's copy is kept in _versions)."

    /** The guards that apply to a pulled copy, as the question's first sentence. */
    fun pullGuardText(reasons: List<ConflictReason>): String = "Careful: " + reasons.joinToString(" ") { reasonText(it) }

    // --- round B: manual slots ---------------------------------------------------------------------

    const val PICK_SLOT = "Choose the slot on this device. A state that is not on the server is never replaced."

    /** The value of one slot in the picker: what is in it, or why it can't be chosen. */
    fun targetValue(t: fyi.slot.konkr.saves.cloud.SlotTarget, time: (Long) -> String): String = when (t.why) {
        null -> if (t.empty) "Empty" else if (t.madeMs > 0) time(t.madeMs) else "In use"
        fyi.slot.konkr.saves.cloud.SlotWait.NOT_SENT -> "Not sent yet"
        fyi.slot.konkr.saves.cloud.SlotWait.NOT_IMPORTED -> "Start the game once"
        fyi.slot.konkr.saves.cloud.SlotWait.OVER_CAP -> "Server full"
        fyi.slot.konkr.saves.cloud.SlotWait.UNREADABLE -> "Can't be read"
        fyi.slot.konkr.saves.cloud.SlotWait.TOO_BIG -> "Too big to send"
        else -> "Not now"
    }

    fun pullStateQuestion(title: String, c: fyi.slot.konkr.saves.cloud.StateCopy, t: fyi.slot.konkr.saves.cloud.SlotTarget): String =
        "Put this cloud save state of $title in slot ${t.slot + 1} on this device? " +
            (if (t.empty) "The slot is empty here." else "What the slot holds now is on the server already.") +
            " A later sync passes it on; another device may keep its own state or ask. " +
            "It goes with the save it was made with."

    fun slotQuestionHeadline(title: String): String =
        "$title: the same Polaroid changed on this device and on another one. Which state should it be?"

    fun slotQuestionCards(q: fyi.slot.konkr.saves.cloud.SlotQuestion, deviceName: String, time: (Long) -> String): Pair<List<String>, List<String>> {
        fun made(ms: Long) = if (ms > 0) "Made ${time(ms)}" else "Made: time unknown"
        val device = listOf("THIS DEVICE'S STATE" + if (deviceName.isNotBlank()) " ($deviceName)" else "", "${made(q.localMadeMs)} · ${sizeText(q.localSize)}")
        val from = q.head?.device?.takeIf { it.isNotBlank() }
        val cloud = listOf("CLOUD STATE" + if (from != null) " (from $from)" else "",
            made(q.head?.madeMs ?: 0L) + (q.head?.let { " · ${sizeText(it.size)}" } ?: ""))
        return device to cloud
    }

    const val KEEP_BOTH_STATES = "This device's moves to a free Polaroid."

    fun slotCardConfirm(title: String, keepCloud: Boolean): String = if (keepCloud) {
        "Use the cloud's save state of $title here? This device's state stays on the server, under Other states in Cloud Copies."
    } else {
        "Keep this device's save state of $title and send it? The cloud's stays on the server as an earlier state."
    }

    /** The notice after an answer. A failure's words are a page ([slotFailed]): they can be long. */
    fun slotResolved(r: fyi.slot.konkr.saves.cloud.CloudStates.StateResolve, title: String, choice: fyi.slot.konkr.saves.cloud.SlotChoice): String = when (r) {
        fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Done -> CloudNotices.news(
            when (choice) {
                fyi.slot.konkr.saves.cloud.SlotChoice.KEEP_CLOUD -> "Kept the cloud's save state"
                fyi.slot.konkr.saves.cloud.SlotChoice.KEEP_DEVICE -> "Kept this device's save state"
                else -> "Kept both save states"
            },
            CloudNotices.fit(title),
        )
        fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Stale ->
            CloudNotices.problem(CloudNotices.fit(title, suffix = " changed meanwhile"), "The next sync looks again")
        is fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Failed ->
            CloudNotices.problem("Couldn't apply the choice", CloudNotices.gameReason(title, r.message))
    }

    fun slotFailed(title: String, why: String): String =
        "Couldn't apply the choice for $title: $why. If it is still open after a sync, you can choose again."

    /** ".state" -> 1, ".state3" -> 4: the number the pages call a slot by. */
    fun slotNumber(suffix: String): Int = fyi.slot.konkr.saves.cloud.ManualSlotPick.SUFFIXES.indexOf(suffix) + 1

    /** ".state" -> "0", ".state3" -> "3". */
    fun slotName(suffix: String): String = suffix.removePrefix(".state").ifEmpty { "0" }

    /** 3.0.20 (J): the RESTORE AUTOSAVE page text. */
    fun autosaveHelp(title: String, count: Int, playing: Boolean): String =
        "$count backup${if (count == 1) "" else "s"} of $title's automatic resume state, newest first (kept on this device only)." +
            if (playing) " Save and Eject first to restore one." else " Choose one to put it back."

    /** C4/C6: what RESTORE AUTOSAVE warns about before it puts a backup back ("" = nothing). */
    fun autosaveWarning(core: String, rom: String, gameCore: String, gameRom: String, suspect: Boolean): String {
        val w = ArrayList<String>()
        if (core.isNotEmpty() && !core.equals(gameCore, ignoreCase = true)) w.add("it was made by another core ($core)")
        // D10: [rom] / [gameRom] are sha-256 of the ROM file names; old backups have none (no warning then).
        if (rom.isNotEmpty() && rom != gameRom) w.add("it was made with another ROM file")
        if (suspect) w.add("it was kept while the game had trouble loading its state")
        return if (w.isEmpty()) "" else "Careful: ${w.joinToString("; ")}. "
    }

    /** 3.0.20 (J): a backup's value, beside its time: "LOCAL · 512 KiB". */
    fun autosaveValue(origin: String, size: Long): String = "${origin.uppercase()} · ${sizeText(size)}"

    /** Why it was kept, and whether it has a picture. */
    fun autosaveNote(why: String, picture: Boolean): String = "Kept: $why${if (picture) " · picture" else ""}"

    fun restoreAutosaveQuestion(warning: String, origin: String, time: String, title: String): String =
        warning + "Put back the $origin autosave of $time as $title's resume state? The current one is kept as a backup first."

    /** The shown name of a server for the "retype the password" rule: lower-case host and port. */
    fun serverOf(url: String): String = try {
        val u = URI(url.trim())
        (u.host ?: url.trim()).lowercase() + ":" + u.port
    } catch (e: Exception) {
        url.trim().lowercase()
    }

    const val RETYPE_PASSWORD = "Enter the password for the new server."

    /**
     * True when saving the account must also take a freshly typed password: the server (host
     * or port) or the user changed from a configured account, so the stored password must not
     * be sent to the new place.
     */
    fun mustRetypePassword(oldUrl: String, oldUser: String, newUrl: String, newUser: String): Boolean {
        if (oldUrl.isEmpty() && oldUser.isEmpty()) return false
        return serverOf(oldUrl) != serverOf(newUrl) || oldUser != newUser
    }

    /** What TEST CONNECTION adds about conditional uploads. */
    fun probeText(probe: PreconditionProbe): String = when (probe) {
        PreconditionProbe.HONOURED -> "Conditional uploads: supported."
        PreconditionProbe.IGNORED ->
            "WARNING: this server ignores conditional uploads (If-None-Match). slot. will only add NEW saves " +
                "and never replace a cloud copy. Use tools/save-server/save_server.py for full sync."
        PreconditionProbe.UNKNOWN -> "Conditional uploads: could not be checked."
    }

    /** The page's warning line for a server that ignores conditional uploads. */
    const val PRECONDITIONS_WARNING =
        "WARNING: this server ignores conditional uploads: only new saves are added, nothing is replaced " +
            "(use save_server.py)."

    fun resolved(result: ResolveResult, title: String, choice: Resolution): String = when (result) {
        ResolveResult.Done -> CloudNotices.news(kept(choice), CloudNotices.fit(title))
        ResolveResult.Stale ->
            CloudNotices.problem(CloudNotices.fit(title, suffix = " changed meanwhile"), "The next sync asks again")
        is ResolveResult.Failed ->
            CloudNotices.problem("Couldn't apply the choice", CloudNotices.gameReason(title, result.message))
    }

    /** Which copy is in use now. */
    private fun kept(choice: Resolution): String = when (choice) {
        Resolution.KeepCloud -> "Kept the cloud save"
        Resolution.KeepDevice -> "Kept this device's save"
        is Resolution.KeepBoth ->
            if (choice.winner == Side.CLOUD) "Kept both, using the cloud save" else "Kept both, using this device's save"
    }

    /** G2: the conflict dialog's / report's button. */
    const val RESTORE_PREVIOUS = "RESTORE PREVIOUS"

    /** G2: the confirmation for RESTORE PREVIOUS. */
    fun restorePreviousQuestion(title: String, backupTime: String, size: Long): String =
        "Put back the save $title had before the last cloud download (backup of $backupTime, ${sizeText(size)})? " +
            "The save it has now is backed up first, so this can be undone in Save Backups. " +
            "With cloud sync on for this game, the next sync uploads the restored save (the cloud copy is kept in _versions)."

    /** G2: what RESTORE PREVIOUS did. A warning with the restore makes it a problem notice. */
    fun restorePreviousResult(result: fyi.slot.konkr.saves.cloud.PreviousSave.Result, title: String): String = when (result) {
        fyi.slot.konkr.saves.cloud.PreviousSave.Result.NoPrevious ->
            CloudNotices.news("No earlier save to put back", CloudNotices.fit(title))
        is fyi.slot.konkr.saves.cloud.PreviousSave.Result.Done -> result.warning.let { warning ->
            if (warning == null) CloudNotices.news("Previous save restored", CloudNotices.fit(title))
            else CloudNotices.problem("Previous save restored", CloudNotices.gameReason(title, warning))
        }
        is fyi.slot.konkr.saves.cloud.PreviousSave.Result.Failed ->
            CloudNotices.problem("Couldn't restore the previous save", CloudNotices.gameReason(title, result.message))
    }

    /** G5: the per-game row in Save Backups. */
    fun pauseRow(paused: Boolean): String = "CLOUD SYNC: ${if (paused) PAUSED else "ON"}"

    const val PAUSED = "PAUSED"

    /** G5: what the row's value means (its note in Save Backups). */
    fun pauseNote(paused: Boolean): String =
        if (paused) "Paused: this game's saves and states are not uploaded or downloaded."
        else "On: the next sync compares this game as usual."

    /** G4/G6: the warning line of the page ("" when nothing to warn about). */
    fun warningsLine(clockWarning: String, storageWarning: String): String =
        listOf(clockWarning, storageWarning).filter { it.isNotEmpty() }.joinToString(" ")

    /** The TEST CONNECTION line about the clock (G4). */
    fun clockText(skewMs: Long?): String = when {
        skewMs == null -> "Clock: the server sent no time."
        fyi.slot.konkr.saves.cloud.ClockCheck.skewed(skewMs) -> "WARNING: " + fyi.slot.konkr.saves.cloud.ClockCheck.warning(skewMs)
        else -> "Clock: matches the server."
    }

    /** The TEST CONNECTION line about the server's size (G6). */
    fun storageText(use: fyi.slot.konkr.saves.cloud.StorageUse?): String {
        if (use == null) return "Server size: unknown."
        fyi.slot.konkr.saves.cloud.StorageCheck.warning(use)?.let { return "WARNING: $it" }
        val used = use.usedBytes?.let { fyi.slot.konkr.saves.cloud.StorageCheck.sizeText(it) } ?: "unknown"
        val free = use.availableBytes?.let { ", ${fyi.slot.konkr.saves.cloud.StorageCheck.sizeText(it)} free" } ?: ""
        return "Server size: $used used$free${if (use.fromListing) " (counted from the listing)" else ""}."
    }

    fun sizeText(bytes: Long): String = when {
        bytes < 0L -> "size unknown"
        bytes < 1024L -> "$bytes B"
        else -> "${bytes / 1024} KiB"
    }
}

/**
 * [LocalIo] over the game loader (a single-thread executor): a call from the loader thread
 * itself runs at once (re-entrant: the launch check runs there and must not queue behind
 * itself); any other thread queues the block and waits for it. The loader thread is learned
 * from [markCurrentThread] (call it from code known to run on the loader) and from every block
 * it runs, so a replaced worker thread is picked up again.
 */
internal class ExecutorLocalIo(private val executor: Executor) : LocalIo {
    @Volatile private var owner: Thread? = null

    fun markCurrentThread() {
        owner = Thread.currentThread()
    }

    fun onOwnerThread(): Boolean = Thread.currentThread() === owner

    override fun <T> call(block: () -> T): T {
        if (onOwnerThread()) return block()
        val task = FutureTask(Callable {
            owner = Thread.currentThread()
            block()
        })
        executor.execute(task)
        try {
            return task.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }
}

/**
 * The cloud as the last restore source at launch, for a game with NO save on this device and
 * none in slot.'s mirror or backups (those are SaveUi.restoreOnLaunch's, asked first).
 *
 * It remembers what it downloaded, so that after a restore the three-way base can be recorded
 * (as a PULL_NEW sync would): otherwise the first save made on top of the restored copy would
 * look like a never-synced change on both sides and be ASKed about.
 */
internal class CloudMissingSave(
    dav: WebDavApi,
    private val index: SaveIndex,
    /** 3.0.20 (G): limits of the one stat (the launch check budget). */
    launchTimeouts: fyi.slot.konkr.saves.cloud.DavTimeouts = fyi.slot.konkr.saves.cloud.DavTimeouts.LAUNCH_CHECK,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    sealed class Result {
        /** A local save exists, the mirror/backups have a copy (SaveUi's business), nothing is
         *  in the cloud, or the cloud was not asked: go on with the normal launch check. */
        object NotNeeded : Result()

        /** The cloud could not be asked within the launch budget. */
        data class Unreachable(val failure: DavFailure) : Result()

        object Declined : Result()

        /** The player went back to the shelf. */
        object Cancelled : Result()

        /** There is no save here and none in slot.'s own copies, and the cloud was not asked ([run]'s askNetwork). */
        object NotAsked : Result()

        data class Restored(val keys: List<SaveKey>, val baseRecorded: Boolean, val warning: String?) : Result()

        data class Failed(val message: String) : Result()
    }

    private class Fetched(val bytes: ByteArray, val etag: String?)

    private val client = dav
    private val check = CloudSource(dav, launchTimeouts = launchTimeouts)
    private val fetched = LinkedHashMap<String, Fetched>()
    private var lastCheck: RemoteCheck? = null

    /** The cloud as a [SaveSource]; [latest] is one stat within the launch budget. */
    val source: SaveSource = object : SaveSource {
        override val name: String = CloudSource.NAME

        override fun latest(key: SaveKey): Candidate? {
            val (main, r) = check.checkSave(key)
            lastCheck = r
            val entry = (r as? RemoteCheck.Found)?.entry ?: return null
            if (entry.size == 0L || entry.size > SaveKinds.MAX_SAVE) return null
            return CloudSource.candidateOf(main, entry)
        }

        override fun fetch(candidate: Candidate): Map<String, ByteArray> {
            if (candidate.source != CloudSource.NAME) return emptyMap()
            val out = LinkedHashMap<String, ByteArray>()
            for (ext in SaveKinds.extsFor(candidate.key.core)) {
                val r = client.get(CloudLayout.file(candidate.key.withExt(ext)), SaveKinds.MAX_SAVE)
                // E1: a file that could not be had is not "no such file": the game would start with a part of its save.
                if (r is DavFailure && r !is DavFailure.NotFound && r !is DavFailure.TooLarge) throw IOException("the .$ext could not be downloaded")
                if (r is DavOk) {
                    val bytes = r.value.bytes
                    // 3.0.20 (F): a "sha256-" ETag must match the bytes; a file that does not is not used.
                    val want = CloudLayout.shaFromEtag(r.value.etag)
                    if (want != null && want != sha256Hex(bytes)) throw IOException("the .$ext does not match the server's checksum")
                    if (bytes.isNotEmpty() && bytes.size <= SaveKinds.MAX_SAVE) {
                        out[ext] = bytes
                        fetched[ext] = Fetched(bytes, r.value.etag)
                    }
                }
            }
            return out
        }
    }

    /**
     * @param localSources the F sources (mirror, backup), asked before the cloud.
     * @param askNetwork false skips the cloud (no network, or it was just found silent).
     * @param recordBase true: what is restored is the sync base. The caller has [CloudSync.holdFirstSyncOpen] called
     *   before, so that this does not end a first sync the player never saw the plan of.
     * @param seen what the server said about the save: true it has one, false it answered that there is none.
     * @param ask the blocking question.
     */
    fun run(
        game: LibraryGame,
        locator: SaveLocator,
        localSources: List<SaveSource>,
        restore: SaveRestore,
        askNetwork: Boolean,
        recordBase: Boolean,
        seen: (Boolean) -> Unit = {},
        ask: (Candidate) -> MissingAnswer,
    ): Result {
        val sources = if (askNetwork) localSources + source else localSources
        val decision = LaunchRestoreEvents(locator, sources).beforeLaunch(game)
        if (decision !is LaunchDecision.Offer) {
            return when (val c = lastCheck) {
                is RemoteCheck.Unreachable -> Result.Unreachable(c.failure)
                is RemoteCheck.Found -> Result.NotNeeded // empty or over the size limit: never offered
                RemoteCheck.Absent -> Result.NotNeeded.also { seen(false) }
                null -> if (!askNetwork && noSaveHere(game, locator, localSources)) Result.NotAsked else Result.NotNeeded
            }
        }
        val candidate = decision.candidate
        if (candidate.source != CloudSource.NAME) return Result.NotNeeded
        seen(true)
        when (ask(candidate)) {
            MissingAnswer.USE -> {}
            MissingAnswer.WITHOUT -> return Result.Declined
            MissingAnswer.BACK -> return Result.Cancelled
        }
        // The question may have been up for two minutes: a save that came meanwhile is not replaced.
        val still = try { noSaveHere(game, locator, emptyList()) } catch (e: java.io.IOException) { true } // the restore says what is wrong
        if (!still) return Result.NotNeeded
        return when (val r = restore.restore(game, candidate, source)) {
            is RestoreResult.Failed -> Result.Failed(r.message)
            is RestoreResult.Done -> {
                var recorded = false
                if (recordBase) {
                    val now = clock()
                    val root = locator.location(game)?.root?.ifEmpty { null }
                    for (key in r.keys) {
                        val f = fetched[key.ext] ?: continue
                        val sha = sha256Hex(f.bytes)
                        index.update(key) { it.copy(cloudBaseSha = sha, cloudEtag = f.etag, cloudSyncedAt = now, cloudRoot = root) }
                        recorded = true
                    }
                }
                Result.Restored(r.keys, recorded, r.warning)
            }
        }
    }

    /** Neither a save here nor one in [localSources]. */
    private fun noSaveHere(game: LibraryGame, locator: SaveLocator, localSources: List<SaveSource>): Boolean {
        val probe = object : SaveSource {
            override val name = "probe"
            override fun latest(key: SaveKey) = Candidate(source = name, key = key, sha256 = "", mtime = 0L, size = 1L, ref = "", label = "")
            override fun fetch(candidate: Candidate): Map<String, ByteArray> = emptyMap()
        }
        val offer = LaunchRestoreEvents(locator, localSources + probe).beforeLaunch(game) as? LaunchDecision.Offer
        return offer?.candidate?.source == probe.name
    }
}
