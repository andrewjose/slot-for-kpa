package fyi.slot.konkr.roms

import java.util.Locale

/** One system card of the ROM Sync page (40-app.md 3 item 2). [known]: slot has a shelf for the folder. */
internal data class RomSystemRow(
    val dir: String,
    val mode: RomMode,
    val onServer: Int,
    val here: Int,
    val newHere: Int,
    val known: Boolean = true,
)

/**
 * Every sentence of the ROM Sync page and its system cards, pure so a JVM test can pin the wording
 * (40-app.md 3). No Android classes.
 */
internal object RomUiText {
    const val TITLE = "ROM SYNC"
    const val NOT_CONFIGURED = "Set up Cloud Saves and turn it on first; ROM Sync uses the same server."
    const val NO_SHELF = "slot has no shelf for this folder"
    private const val DOT = " \u00b7 "

    /** The label on a card: Auto-sync, On demand, Off. */
    fun modeLabel(m: RomMode): String = when (m) {
        RomMode.AUTO -> "Auto-sync"
        RomMode.ON_DEMAND -> "On demand"
        RomMode.OFF -> "Off"
    }

    /** What the prefs store and `roms-status.json` shows (`auto-sync`, `on-demand`, `off`). */
    fun modeWire(m: RomMode): String = when (m) {
        RomMode.AUTO -> "auto-sync"
        RomMode.ON_DEMAND -> "on-demand"
        RomMode.OFF -> "off"
    }

    fun parseMode(s: String?): RomMode? = when (s) {
        "auto-sync" -> RomMode.AUTO
        "on-demand" -> RomMode.ON_DEMAND
        "off" -> RomMode.OFF
        else -> null
    }

    /** Tapping a card: Off -> On demand -> Auto-sync -> Off. */
    fun nextMode(m: RomMode): RomMode = when (m) {
        RomMode.OFF -> RomMode.ON_DEMAND
        RomMode.ON_DEMAND -> RomMode.AUTO
        RomMode.AUTO -> RomMode.OFF
    }

    /** 3.3.0: every system starts Off until the player sets it. */
    fun defaultMode(@Suppress("UNUSED_PARAMETER") dir: String): RomMode = RomMode.OFF

    fun mib(bytes: Long): String = (bytes.coerceAtLeast(0L) / 1_048_576L).toString()

    /** `just now`, `5 min ago`, `2 h ago`, `1 day ago`, `3 days ago`. */
    fun ago(nowMs: Long, thenMs: Long): String {
        val s = ((nowMs - thenMs) / 1000L).coerceAtLeast(0L)
        val min = s / 60L
        if (min < 1L) return "just now"
        if (min < 60L) return "$min min ago"
        val h = min / 60L
        if (h < 24L) return "$h h ago"
        val d = h / 24L
        return if (d == 1L) "1 day ago" else "$d days ago"
    }

    private fun title(path: String): String = path.substringAfterLast('/').substringBeforeLast('.')

    /**
     * The status line (40-app.md 3 item 1): "Idle. Last check 5 min ago." / "Downloading Fear Effect (Disc 2),
     * 312 of 584 MiB" / "Waiting for Wi-Fi" / "Paused while you play". [lastCheckMs] is null before the first pass.
     */
    fun statusLine(
        live: RomLive, lastCheckMs: Long?, nowMs: Long, lastFailMs: Long? = null, cause: RomFailCause? = null,
    ): String = when (live.state) {
        RomRunState.RUNNING -> {
            val verb = if (live.op == "push") "Uploading" else "Downloading"
            val p = live.path
            if (p == null) verb else verb + " " + title(p) + ", " + mib(live.done) + " of " + mib(live.total) + " MiB"
        }
        RomRunState.PLAYING -> "Paused while you play"
        RomRunState.PAUSED -> "Paused"
        RomRunState.WAITING_WIFI -> "Waiting for Wi-Fi"
        RomRunState.WAITING_CHARGE -> "Waiting for the charger"
        RomRunState.OFFLINE -> "Server unreachable, trying again"
        RomRunState.WAITING_SERVER -> "Waiting for the server (busy with an earlier upload), trying again"
        RomRunState.ERROR -> live.reason ?: "Stopped"
        RomRunState.IDLE ->
            if (lastFailMs != null && cause != null) "Last check failed " + ago(nowMs, lastFailMs) + ": " + cause.text
            else if (lastCheckMs == null) "Idle. Not checked yet." else "Idle. Last check " + ago(nowMs, lastCheckMs) + "."
    }

    /** A system row's values, in the order left / right and A step through them ([nextMode]). */
    val MODES = listOf(RomMode.OFF, RomMode.ON_DEMAND, RomMode.AUTO)

    /** The note of a system row: `212 on server · 180 here · 3 new here` (the last part only when there are new files). */
    fun systemNote(r: RomSystemRow): String {
        if (!r.known) return NO_SHELF + DOT + r.onServer + " on server"
        val sb = StringBuilder()
        val shelf = RomSystems.platformOf(r.dir)
        if (shelf != null && !shelf.equals(r.dir, ignoreCase = true)) sb.append(shelfLabel(shelf)).append(" shelf").append(DOT)
        sb.append(r.onServer).append(" on server")
        sb.append(DOT).append(r.here).append(" here")
        if (r.newHere > 0) sb.append(DOT).append(r.newHere).append(" new here")
        return sb.toString()
    }

    private val SHELF_LABELS = mapOf(
        "gba" to "Game Boy Advance", "gbc" to "Game Boy Color", "gb" to "Game Boy", "nes" to "NES", "snes" to "Super Nintendo",
        "md" to "Mega Drive", "psx" to "PlayStation", "tgcd" to "TurboGrafx-CD", "psp" to "PSP", "n64" to "Nintendo 64",
        "ps2" to "PlayStation 2", "neogeo" to "Neo Geo", "fds" to "Famicom Disk System", "saturn" to "Sega Saturn",
        "dreamcast" to "Sega Dreamcast", "ngp" to "Neo Geo Pocket", "ws" to "WonderSwan")

    fun shelfLabel(shelf: String): String = SHELF_LABELS[shelf] ?: shelf.uppercase(Locale.ROOT)

    // ---- F2: what is missing. ----

    const val NO_FOLDER_TITLE = "NO ROM FOLDER"
    const val NO_FOLDER_BODY = "Auto-sync needs a folder on this device to download into. slot makes one folder per system inside it."
    const val UNREADABLE_TITLE = "ROM FOLDER NOT AVAILABLE"
    const val NO_FOLDER_LINE = "No ROM folder: choose one in Library > ROM Folder"

    fun unreadableBody(systems: List<String>): String =
        "slot can't read the ROM folder for " + systems.joinToString(", ") { it.uppercase(Locale.ROOT) } +
            ". The card may be out, or access was lost."

    /** What the Pause button shows: Pause while transfers may run, Resume once Andrew paused them. */
    fun pauseLabel(userPaused: Boolean): String = if (userPaused) "RESUME" else "PAUSE"

    // ---- Page texts (SPEC K3a). ----

    const val NO_SHELF_VALUE = "No shelf"
    const val HOME_HELP = "Systems follow the Cloud Saves server. Left and right change how a system syncs: " +
        "Auto-sync, On demand or Off. Automatic passes skip a system that is Off."
    const val REMOTE_REPORT = "Answer Debug Requests"
    const val REMOTE_REPORT_NOTE = "Your PC can ask for status and the Debug Log. They go to your own server only."
    const val READING = "Reading ROM folders"

    const val IGNORE_HELP = "Device rules add to the server's list (one rule per line, # for comments, ! to bring a file back)."
    const val TYPE_RULE = "Type a rule first."
    const val TYPE_PATH = "Type a path first."
    const val NO_SERVER_LIST = "No server list loaded yet, or the server's .slotignore is empty. It is edited on the PC only."

    /** The Ignore Rules card for this device's list on the PC ([RomPcRules]); [list] null: not read yet. */
    fun pcCard(deviceName: String, list: RomPcList?): List<String> {
        val dev = RomPcRules.folderOf(deviceName)
        val mine = list?.takeIf { it.device == dev }
        val n = mine?.let { IgnoreRules.parse(it.text, RomPcRules.SOURCE).rules.size } ?: 0
        val line = when {
            mine == null -> "Not read from the PC yet"
            mine.problem != null -> "The file on the PC can't be used"
            mine.file == null -> "No file on the PC"
            else -> "$n rule(s) in effect"
        }
        return listOf("PC list for $dev", line)
    }

    /** The page behind the card: the path to create, what is in effect and what is wrong with it. */
    fun pcPage(deviceName: String, list: RomPcList?): String {
        val dev = RomPcRules.folderOf(deviceName)
        val out = StringBuilder("This device is \"$dev\". On the PC, in your ROM folder:\n" +
            RomPcRules.shownPath(dev) + "\n")
        if (list == null) return out.append("Not read from the PC yet. Tap Check Now on the ROM Sync page.").toString()
        if (list.device != dev) out.append("\nThe copy below is from the old name \"${list.device}\".")
        if (list.problem != null) out.append("\n${list.file}: not used, ${list.problem}. The last good rules stay.")
        else if (list.file == null) out.append("\nNo file there now, so nothing extra is skipped.")
        else out.append("\nIn effect (${list.file}):")
        if (list.text.isNotBlank()) out.append("\n").append(list.text.trimEnd())
        for (e in IgnoreRules.parse(list.text, RomPcRules.SOURCE).errors) out.append("\nSkipped, ").append(e)
        return out.toString()
    }

    fun ignoreNote(rules: Int, invalid: Int): String =
        "$rules rule(s)" + (if (invalid == 0) "." else ", $invalid invalid and ignored.") + " Tap a rule to remove it."

    fun removedBody(empty: Boolean): String =
        if (empty) "Nothing was removed here. Files you delete on this device are not downloaded again."
        else "These were removed on this device, so they are not downloaded again. Tap one to forget it (the next pass may fetch it)."

    fun localOnlyBody(empty: Boolean): String =
        if (empty) "Nothing is kept back. Files you chose to keep here would be listed here."
        else "These are never uploaded. Tap one to allow upload (it goes up on the next pass)."

    /** The page behind Needs You. */
    fun needsYouBody(empty: Boolean): String =
        if (empty) "Nothing is waiting for you."
        else "ROM Sync left these games alone, here and on the server. Each one says why.\n\n" +
            "New date on the PC: a big game that was copied or patched there; slot. can't tell which. If you patched it: " +
            "Server Library, pick the game, Get. It is downloaded again and keeps its name and save. If not, leave it.\n\n" +
            "Different here and on the server: Get keeps both. The server's copy takes the name and its save; this device's " +
            "copy gets a new name and starts without a save. To use this device's copy everywhere, put it in the PC's ROM folder."

    fun transfersNote(count: Int): String =
        if (count == 0) "No transfers." else "$count transfer(s). Tap one for its actions."

    const val CLEAN_UP_TITLE = "CLEAN UP ROMS"
    const val CHECKING_SERVER = "Checking the server"
    const val REMOVING = "Removing files"
    const val TICK_FIRST = "Tick at least one game first."
    const val CLEAN_UP_LIST = "These games came from the server and it no longer has them. Tick what to remove from this device."
    const val NOTHING_TO_REMOVE = "Nothing to remove right now."

    /** test5: games the server no longer has but that changed here; never offered for removal. */
    fun keptNote(kept: List<RomCleanUpItem>): String =
        if (kept.isEmpty()) "" else "\n\nKept (" + RomCleanUp.KEPT_TEXT.lowercase() + "): " +
            kept.take(5).joinToString(", ") { it.title } + (if (kept.size > 5) " and ${kept.size - 5} more" else "") + "."

    /** test5 round 2: systems whose ROM folder here is missing or unreadable; their games are not checked. */
    fun unreadableNote(systems: List<String>): String =
        if (systems.isEmpty()) "" else "\n\nNot checked: the ROM folder for " +
            systems.joinToString(", ") { it.uppercase(Locale.ROOT) } +
            " can't be read right now (card removed or folder access lost), so nothing there is listed."

    fun files(n: Int): String = "$n ${if (n == 1) "file" else "files"}"

    fun games(n: Int): String = "$n ${if (n == 1) "game" else "games"}"

    /** Files a removal tried to delete and could not; those of kept games were left on purpose. */
    fun notDeleted(report: RomRemoveReport): Int = (report.failedPaths.size - report.keptFiles).coerceAtLeast(0)

    /** The note of the removal's result page. */
    fun removalNote(report: RomRemoveReport): String = listOfNotNull(
        "What could not be deleted stays listed.".takeIf { notDeleted(report) > 0 },
        "Kept games changed since the list.".takeIf { report.kept.isNotEmpty() },
    ).joinToString(" ")

    /** The removal's result in one sentence or two: the notice when its page can no longer be shown. */
    fun removalText(report: RomRemoveReport): String {
        val kept = if (report.kept.isEmpty()) "" else
            " Kept ${games(report.kept.size)} changed on this device since the list; their files were not deleted."
        val left = notDeleted(report)
        return (if (left == 0) "Removed ${report.removedFiles} file(s), freed ${RomSyncPlan.fmt(report.freedBytes)}."
        else "Removed ${report.removedFiles} file(s); $left could not be deleted and stay listed.") + kept
    }

    // ---- Notices (docs/menu-unify/TOASTS.md 6 and 7, "Proposed" column; kinds F, N, E only). ----
    // Wire form read by SlotNotice.parse: kind, topic (empty here), title (line 1), hint (line 2).
    // P, PAGE, ROW and DROP texts are not here: they change with their page (SPEC K3a).

    private fun wire(kind: String, title: String, hint: String = ""): String = kind + "\u001f\u001f" + title + "\u001f" + hint

    /** ROM Sync: Clean Up ROMs could not reach the server (RomCleanUpPage). */
    fun cleanUpCheckFailed(): String = wire("E", "Couldn't check the server", "Nothing was removed")

    /** ROM Sync: removing files from Clean Up ROMs threw (RomCleanUpPage). */
    fun cleanUpRemoveFailed(): String = wire("E", "Something went wrong", "Some files may not have been removed")

    /** A tap on a server folder slot that has no shelf (RomSettingsPage). */
    fun noShelf(): String = wire("E", NO_SHELF)

    /** An ignore rule was saved but matches no file (RomSettingsPage). The parser's cause is not shown. */
    fun ruleSavedNoMatch(): String = wire("N", "Rule saved", "It matches no file yet")

    /** Removed On This Device: a file was forgotten (RomSettingsPage). */
    fun forgot(file: String): String = wire("N", "Forgot $file", "It can download again")

    /** Server Library is missing from this build (RomUi). */
    fun serverLibraryMissing(): String = wire("E", "Server Library is not in this build")

    /** Server Library failed to open (RomUi). */
    fun serverLibraryOpenFailed(): String = wire("E", "Couldn't open the Server Library")

    /** Check Now / automatic pass: the server did not answer (RomUi). */
    fun serverUnreachable(): String = wire("E", "Server can't be reached")

    /** Check Now could not get a fresh list: the cause is named. */
    fun checkFailed(cause: RomFailCause?): String =
        if (cause == null) serverUnreachable() else wire("E", "Server can't be reached", cause.text)

    /** Check Now: the smallest download does not fit. */
    fun noSpace(needed: Long, free: Long): String =
        wire("E", "Not enough space", RomSyncPlan.fmt(needed) + " needed, " + RomSyncPlan.fmt(free.coerceAtLeast(0L)) + " free")

    /** A check or the setup left games alone (different, or a new date on the PC); Needs You lists them. */
    fun needsYou(games: Int): String =
        wire("N", "$games ${if (games == 1) "game may differ" else "games may differ"} on the server", "See Needs You in ROM Sync > Sync Settings")

    /** Server Library: Sync needs a list the server gave just now. */
    fun listTooOld(): String = wire("E", "Sync needs a new server list", "The server can't be read now. Get still works")

    /** Check Now with no ROM folder at all. */
    fun noFolderYet(): String = wire("E", "No ROM folder yet", "Library > ROM Folder")

    /** Server Library: the ROM folder of a system can't be read; [sys] is the upper-case system name. */
    fun folderUnreadable(sys: String): String = wire("E", "Can't read the ROM folder for $sys", "Library > ROM Folder")

    /** ROM Sync page: OPEN TAILSCALE could not start the app. */
    fun tailscaleOpenFailed(): String = wire("E", "Couldn't open Tailscale")

    /** Automatic pass that queued nothing (RomUi). [listingOk] false: the server list is stale. */
    fun automaticNothing(listingOk: Boolean): String =
        if (listingOk) wire("N", "Nothing to transfer")
        else wire("N", "Server list is out of date", "Only safe downloads were planned")

    /** Check Now with no system turned on. */
    fun allOff(): String = wire("N", "Every system is Off", "Turn one on in Sync Settings")

    /** Server Library: Cancel on the running file (ServerLibraryActivity). */
    fun cancelledFile(): String = wire("N", "File cancelled", "Its part is kept 7 days and resumes")

    /** Server Library: Cancel on a waiting file (ServerLibraryActivity). */
    fun removedFromQueue(file: String): String = wire("N", "$file removed from the queue")

    /** Server Library: Cancel with nothing running (ServerLibraryActivity). */
    fun nothingTransferring(): String = wire("F", "Nothing is transferring")

    /** Server Library: Clear queue (ServerLibraryActivity). */
    fun queueCleared(): String = wire("F", "Transfer queue cleared")

    /** Server Library: Ignore with nothing new to add (ServerLibraryActivity). */
    fun alreadyIgnored(): String = wire("F", "Already ignored on this device")

    /** Server Library: Ignore applied (ServerLibraryActivity). */
    fun ignoredCount(games: Int): String =
        wire("N", "$games ${if (games == 1) "game" else "games"} ignored on this device")

    /** Server Library: Fetch Missing with nothing missing; [sys] is the upper-case system name. */
    fun nothingMissing(sys: String): String = wire("F", "Nothing is missing for $sys")

    /** Server Library: no ROM folder for a system; [sys] is the upper-case system name. */
    fun noRomFolder(sys: String): String = wire("E", "No ROM folder for $sys", "Library > ROM Folder")

    /** Server Library: Get planned nothing; the plan's first note, or the default line. */
    fun getNothing(planNote: String?): String = wire("N", planNote ?: "Already on this device")

    /** The PC asked for this device's status and Debug Log and they were sent (RomUi). */
    fun reportSent(): String = wire("N", "Debug report sent to your server")

    /** The topic of [planning]. */
    const val PLANNING_TOPIC = "rom-plan"

    /** Server Library: the plan of a Get or a Sync is being made; shows until its topic is cleared. */
    fun planning(): String = "P\u001f" + PLANNING_TOPIC + "\u001fPlanning\u001f"

    /** Server Library: planning threw (Get or Sync folder). */
    fun planFailed(): String = wire("E", "Couldn't plan that", "Nothing was changed")

    /** Server Library: Sync folder found the system already matches the server; [sys] is upper case. */
    fun matchesServer(sys: String): String = wire("F", "$sys matches the server")

    /** Server Library: conflict copies could not be renamed (run plan). */
    fun renameFailed(count: Int): String =
        if (count == 1) wire("E", "1 file could not be renamed", "It was left alone")
        else wire("E", "$count files could not be renamed", "They were left alone")

    /** Server Library: run plan with nothing to transfer. */
    fun nothingToTransfer(): String = wire("F", "Nothing to transfer")

    /** Server Library: run plan queued files. */
    fun filesQueued(count: Int): String =
        wire("N", "$count ${if (count == 1) "file" else "files"} added to the queue")

    /** Server Library: run plan could not start the transfers. */
    fun startFailed(): String = wire("E", "Couldn't start the transfers")
}
