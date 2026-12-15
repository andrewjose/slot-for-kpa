package fyi.slot.konkr.saves.cloud.android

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
import fyi.slot.konkr.saves.cloud.PreconditionProbe
import fyi.slot.konkr.saves.cloud.RemoteCheck
import fyi.slot.konkr.saves.cloud.SyncMode
import fyi.slot.konkr.saves.cloud.ResolveResult
import fyi.slot.konkr.saves.cloud.SyncOutcome
import fyi.slot.konkr.saves.cloud.SyncReport
import fyi.slot.konkr.saves.cloud.WebDavApi
import fyi.slot.konkr.saves.cloud.WebDavClient
import fyi.slot.konkr.saves.sha256Hex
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

/** Texts of the Cloud Saves page and its toasts. */
internal object CloudUiText {
    /** The saves part used up the time cap: the save states wait for the next run. */
    const val STATES_SKIPPED = "Save states not synced: the time cap is used up. Press SYNC NOW to continue."

    /**
     * Do the save states follow the saves part of a SYNC NOW? Not after a cancel or a time cap (the toast says
     * "press SYNC NOW to continue"), and not when the cap is used up; the states get what is left of one cap.
     */
    fun statesFollow(savesStopped: CancelToken.Reason?, remainingMs: Long?): Boolean =
        savesStopped == null && (remainingMs == null || remainingMs >= 1_000L)

    const val TITLE = "CLOUD SAVES"
    const val NOT_CHECKED = "Cloud saves not checked"

    /** The launch check (or USE CLOUD SAVE) found a choice to make: the cloud save was not used. */
    fun needsChoiceToast(title: String): String =
        "The cloud save for $title was not used: it needs your choice " +
            "(Settings > Library > Cloud Saves > CHOOSE SAVES)."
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

    fun toggle(name: String, on: Boolean): String = "$name: ${if (on) "ON" else "OFF"}"

    /** The 3-way Sync Mode row of the options page. */
    fun modeRow(mode: SyncMode): String = "SYNC MODE: ${mode.name}"

    /** What the toast says after the row changes the mode. */
    fun modeToast(mode: SyncMode): String = when (mode) {
        SyncMode.OFF -> "Sync OFF: nothing talks to the server, not even SYNC NOW."
        SyncMode.MANUAL -> "Sync MANUAL: only SYNC NOW talks to the server."
        SyncMode.AUTOMATIC -> "Sync AUTOMATIC: also checks before a launch and uploads after an eject. Use SYNC NOW for the first sync."
    }

    const val OPTIONS_HELP = "Sync mode: OFF does nothing. MANUAL syncs only when you press SYNC NOW. " +
        "AUTOMATIC also checks the cloud before a launch and uploads when you eject. " +
        "Wait for cloud check (AUTOMATIC only) makes a launch wait for the cloud, up to the LAUNCH CHECK BUDGET (10 s by default). " +
        "Sync save states also sends the state slot. makes when you eject (AUTOMATIC) or on SYNC NOW, " +
        "so another device can resume from that moment (with the save it goes with)."

    /** The status line kept after a sync. Null leaves the previous one. */
    fun statusAfter(outcome: SyncOutcome, time: String): String? = when (outcome) {
        is SyncOutcome.Done -> statusAfter(outcome.report, time)
        is SyncOutcome.NeedsFirstSyncConfirmation -> "First sync waiting for your OK (SYNC NOW)."
        is SyncOutcome.Unreachable -> "Last try $time: ${describe(outcome.failure)}."
        SyncOutcome.GameRunning, SyncOutcome.AlreadyRunning, SyncOutcome.NotStarted -> null
    }

    fun timeoutRow(ms: Long) = "SYNC TIMEOUT: ${SyncTimeouts.text(ms)}"

    fun timeoutToast(ms: Long) =
        if (ms <= 0) "A sync may now run as long as it needs." else "A sync run stops after ${SyncTimeouts.text(ms)} and carries on at the next SYNC NOW."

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

    /** The page text: at most five lines, most important first (the dialog shows five). */
    private val HASHED_NAME = Regex(" \\[[0-9a-f]{8}]$")

    /** A save name with the " [1a2b3c4d]" code slot. adds when two ROMs share a file name. */
    fun hasHashedSaveName(saveStem: String): Boolean = HASHED_NAME.containsMatchIn(saveStem)

    /** The page note for games whose save name carries a code: it will not match the same game on another device. */
    fun hashedNamesNote(count: Int): String =
        if (count <= 0) ""
        else " $count game${if (count == 1) " has" else "s have"} a code in its save name (like Game [1a2b3c4d]), so " +
            "${if (count == 1) "its" else "their"} saves do not match the same game on another device. " +
            "Library > Clean Up Save Names fixes this when the other ROM with that file name is gone."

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
        if (firstSyncPending == true && url.isNotEmpty()) state.append(" First sync pending: SYNC NOW shows its plan.")
        if (launchCheck.isNotEmpty() && url.isNotEmpty()) state.append(' ').append(launchCheck).append('.')
        lines.add(state.toString())
        if (conflicts > 0) lines.add("$conflicts save${if (conflicts == 1) "" else "s"} need your choice.")
        if (warnings.isNotEmpty() && url.isNotEmpty()) lines.add(warnings)
        when {
            status.isNotEmpty() -> lines.add(status)
            url.isNotEmpty() -> lines.add("Not synced yet.")
        }
        return lines.take(5).joinToString("\n")
    }

    /** What a finished sync tells the player in a toast (null: nothing worth a toast). */
    /** [states]: the save states' summary of the same SYNC NOW, or null when states did not run. */
    fun syncToast(report: SyncReport, interactive: Boolean, pendingConflicts: Int, states: String? = null): String? {
        val parts = ArrayList<String>()
        report.stopped?.let { reason ->
            // A stop is always worth a message, in the background too.
            val done = report.pushed.size + report.pulled.size + report.recorded.size
            parts.add(SyncTimeouts.stoppedText(reason, report.timeoutMs, done, report.left))
        }
        if (interactive && report.stopped == null) parts.add("Cloud saves: ${report.summary()}.")
        if (interactive && states != null) parts.add(states.replaceFirstChar { it.uppercase() } + ".")
        report.notices.firstOrNull()?.let {
            parts.add(it + if (report.notices.size > 1) " (+${report.notices.size - 1} more)" else "")
        }
        if (pendingConflicts > 0 && !interactive) {
            parts.add("$pendingConflicts cloud save${if (pendingConflicts == 1) "" else "s"} need your choice: " +
                "Settings > Library > Cloud Saves.")
        }
        return if (parts.isEmpty()) null else parts.joinToString(" ")
    }

    fun conflict(c: CloudConflict, time: (Long) -> String): String {
        fun side(mtime: Long, size: Long, blank: Boolean?) =
            (if (mtime > 0) time(mtime) else "time unknown") + ", " + sizeText(size) + (if (blank == true) ", looks blank" else "")
        if (c.remoteMissing) {
            return "${c.game.title} (${c.key.ext}): ${reasonText(c.reason)} This device's copy " +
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
    }

    private fun notesText(c: CloudConflict): String =
        CloudSync.REASON_ORDER.filter { it in c.notes && it != c.reason }.joinToString("") { " Also: " + reasonText(it) }

    /**
     * 3.0.20 (G): the one-line toast when the launch check ended NotChecked. [budgetMs] is the
     * LAUNCH CHECK BUDGET in use.
     */
    fun notCheckedToast(why: NotCheckedWhy, budgetMs: Long): String {
        val cause = when (why) {
            NotCheckedWhy.UNREACHABLE -> "server did not answer in ${LaunchBudget.text(budgetMs)}"
            NotCheckedWhy.BUSY -> "another sync was running"
            NotCheckedWhy.ERROR -> "the check failed"
            NotCheckedWhy.MANUAL -> "sync mode is Manual"
            NotCheckedWhy.WAIT_OFF -> "Wait for cloud check is off"
        }
        return "Cloud check skipped ($cause); your save is compared when you exit."
    }

    /** 3.0.20 (G): the Cloud Saves page's "last launch check" line (stored as [CloudPrefs.lastLaunchCheck]). */
    fun launchCheckLine(time: String, title: String, result: String): String = "Last launch check $time, $title: $result"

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
        "${c.game.title}: ${reasonText(c.reason)}${notesText(c)}"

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

    fun stateResolved(r: fyi.slot.konkr.saves.cloud.CloudStates.StateResolve, title: String): String = when (r) {
        fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Done -> "Done: $title's save state."
        fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Stale -> "$title's save state changed meanwhile; the next sync looks again."
        is fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Failed -> "Couldn't apply the choice for $title's save state: ${r.message}"
    }

    /** L2: the confirmation after a state card was tapped. */
    fun stateCardConfirm(title: String, keepCloud: Boolean): String = if (keepCloud) {
        "Use the cloud's save state of $title on this device? This device's state is kept in the autosave backups (RESTORE AUTOSAVE)."
    } else {
        "Keep this device's save state of $title and upload it? The cloud's state is kept on the server as a copy that is never overwritten."
    }

    fun stateAskedToast(title: String): String =
        "The save state of $title changed here and in the cloud: choose one (Settings > Library > Cloud Saves > CHOOSE SAVES)."

    /** 3.0.20 (H/I): the confirmation after a card was tapped. */
    fun cardConfirm(c: CloudConflict, cloud: Boolean): String = if (cloud) {
        "Use the cloud copy of ${c.game.title}? This device's copy is backed up first (Save Backups, RESTORE PREVIOUS)."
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
        if (c.current) "CLOUD (current)" else "OLDER CLOUD COPY" + (c.device?.let { " (from $it)" } ?: ""),
        (if (c.savedMs > 0) "Saved ${time(c.savedMs)}" else "Saved: time unknown") + " · ${sizeText(c.size)}",
    )

    fun stateCard(c: fyi.slot.konkr.saves.cloud.StateCopy, time: (Long) -> String): List<String> {
        val m = c.meta
        val head = if (c.manual) "CLOUD SAVE STATE" else "CLOUD AUTOSAVE (resume state)"
        val from = m?.device?.takeIf { it.isNotBlank() }?.let { " (from $it)" } ?: ""
        val made = if (m != null && m.madeMs > 0) "Made ${time(m.madeMs)}" else "Made: time unknown"
        return listOf(head + from, "$made · ${sizeText(c.size)}" + if (m == null) " · no description yet" else "")
    }

    fun pullCopyQuestion(title: String, c: fyi.slot.konkr.saves.cloud.SaveCopy, time: (Long) -> String): String =
        "Put this cloud copy of $title (${copyCard(c, time).joinToString(", ")}) on this device? " +
            "Your current save is backed up first; RESTORE PREVIOUS in Save Backups puts it back." +
            if (c.current) "" else " The next sync uploads it as the newest (the cloud's copy is kept in _versions)."

    /** The guards that apply to a pulled copy, as the question's first sentence. */
    fun pullGuardText(reasons: List<ConflictReason>): String = "Careful: " + reasons.joinToString(" ") { reasonText(it) }

    fun pullStateQuestion(title: String, c: fyi.slot.konkr.saves.cloud.StateCopy): String =
        "Put this cloud save state of $title in a free state slot (or one whose state is already on the server)? " +
            "No slot with a state that is only on this device is used. Load it from the slot in game; it goes with the save it was made with."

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

    /** 3.0.20 (J): one row: "2026-12-13 20:15 · LOCAL · launch · 512 KiB". */
    fun autosaveRow(time: String, origin: String, why: String, size: Long, picture: Boolean): String =
        "$time · ${origin.uppercase()} · $why · ${sizeText(size)}${if (picture) " · picture" else ""}"

    /** 3.0.20 (G): the OPTIONS row. */
    fun budgetRow(ms: Long) = "LAUNCH CHECK BUDGET: ${LaunchBudget.text(ms)}"

    fun budgetToast(ms: Long) =
        "With Wait for cloud check on, a launch now waits up to ${LaunchBudget.text(ms)} for the cloud."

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

    fun resolved(result: ResolveResult, title: String): String = when (result) {
        ResolveResult.Done -> "Done: $title."
        ResolveResult.Stale -> "$title changed meanwhile; the next sync asks again."
        is ResolveResult.Failed -> "Couldn't apply the choice for $title: ${result.message}"
    }

    /** G2: the conflict dialog's / report's button. */
    const val RESTORE_PREVIOUS = "RESTORE PREVIOUS"

    /** G2: the confirmation for RESTORE PREVIOUS. */
    fun restorePreviousQuestion(title: String, backupTime: String, size: Long): String =
        "Put back the save $title had before the last cloud download (backup of $backupTime, ${sizeText(size)})? " +
            "The save it has now is backed up first, so this can be undone in Save Backups. " +
            "With cloud sync on for this game, the next sync uploads the restored save (the cloud copy is kept in _versions)."

    /** G2: what RESTORE PREVIOUS did. */
    fun restorePreviousResult(result: fyi.slot.konkr.saves.cloud.PreviousSave.Result, title: String): String = when (result) {
        fyi.slot.konkr.saves.cloud.PreviousSave.Result.NoPrevious ->
            "$title has no save from before a cloud download to put back."
        is fyi.slot.konkr.saves.cloud.PreviousSave.Result.Done ->
            "Restored the previous save of $title." + (result.warning?.let { " ($it)" } ?: "")
        is fyi.slot.konkr.saves.cloud.PreviousSave.Result.Failed -> "Couldn't restore the previous save of $title: ${result.message}"
    }

    /** G5: the per-game row in Save Backups. */
    fun pauseRow(paused: Boolean): String = "CLOUD SYNC: ${if (paused) "PAUSED" else "ON"}"

    /** G5: the toast after the row changed. */
    fun pauseToast(paused: Boolean, title: String): String = if (paused) {
        "Cloud sync PAUSED for $title: nothing is uploaded or downloaded for it (saves and states) until you turn it back on."
    } else {
        "Cloud sync ON for $title again: the next sync compares it as usual."
    }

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
            val primary = key.withExt(SaveKinds.PRIMARY_EXT)
            val r = check.check(primary)
            lastCheck = r
            val entry = (r as? RemoteCheck.Found)?.entry ?: return null
            if (entry.size == 0L || entry.size > SaveKinds.MAX_SAVE) return null
            return CloudSource.candidateOf(primary, entry)
        }

        override fun fetch(candidate: Candidate): Map<String, ByteArray> {
            if (candidate.source != CloudSource.NAME) return emptyMap()
            val out = LinkedHashMap<String, ByteArray>()
            for (ext in SaveKinds.extsFor(candidate.key.core)) {
                val r = client.get(CloudLayout.file(candidate.key.withExt(ext)), SaveKinds.MAX_SAVE)
                if (r is DavOk) {
                    val bytes = r.value.bytes
                    // 3.0.20 (F): a "sha256-" ETag must match the bytes; a file that does not is not used.
                    val want = CloudLayout.shaFromEtag(r.value.etag)
                    if (want != null && want != sha256Hex(bytes)) continue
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
     * @param askNetwork false skips the cloud (wait OFF and no "has cloud save" flag).
     * @param recordBase false while the first sync is not confirmed (recording a base would
     *   end "first sync" without the player ever seeing the plan).
     * @param ask the blocking question; true = use the cloud copy.
     */
    fun run(
        game: LibraryGame,
        locator: SaveLocator,
        localSources: List<SaveSource>,
        restore: SaveRestore,
        askNetwork: Boolean,
        recordBase: Boolean,
        ask: (Candidate) -> Boolean,
    ): Result {
        val sources = if (askNetwork) localSources + source else localSources
        val decision = LaunchRestoreEvents(locator, sources).beforeLaunch(game)
        if (decision !is LaunchDecision.Offer) {
            val c = lastCheck
            return if (c is RemoteCheck.Unreachable) Result.Unreachable(c.failure) else Result.NotNeeded
        }
        val candidate = decision.candidate
        if (candidate.source != CloudSource.NAME) return Result.NotNeeded
        if (!ask(candidate)) return Result.Declined
        return when (val r = restore.restore(game, candidate, source)) {
            is RestoreResult.Failed -> Result.Failed(r.message)
            is RestoreResult.Done -> {
                var recorded = false
                if (recordBase) {
                    val now = clock()
                    for (key in r.keys) {
                        val f = fetched[key.ext] ?: continue
                        val sha = sha256Hex(f.bytes)
                        index.update(key) { it.copy(cloudBaseSha = sha, cloudEtag = f.etag, cloudSyncedAt = now) }
                        recorded = true
                    }
                }
                Result.Restored(r.keys, recorded, r.warning)
            }
        }
    }
}
