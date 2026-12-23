package fyi.slot.konkr.saves.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import fyi.slot.konkr.RetroArchStorage
import fyi.slot.konkr.SaveFolders
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.saves.ArchiveException
import fyi.slot.konkr.saves.BackupInfo
import fyi.slot.konkr.saves.BackupOutcome
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.BackupSource
import fyi.slot.konkr.saves.Candidate
import fyi.slot.konkr.saves.ConflictPolicy
import fyi.slot.konkr.saves.ExportOptions
import fyi.slot.konkr.saves.FileSaveStore
import fyi.slot.konkr.saves.ImportClass
import fyi.slot.konkr.saves.ImportPlan
import fyi.slot.konkr.saves.LaunchDecision
import fyi.slot.konkr.saves.LaunchRestore
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LooseSaves
import fyi.slot.konkr.saves.RestoreResult
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.SaveNameCleanup
import fyi.slot.konkr.saves.SaveNameCleanupText
import fyi.slot.konkr.saves.SavePages
import fyi.slot.konkr.saves.SiblingAction
import fyi.slot.konkr.saves.SiblingPlan
import fyi.slot.konkr.saves.SiblingProposal
import fyi.slot.konkr.saves.SiblingReport
import fyi.slot.konkr.saves.SiblingSavesFolder
import fyi.slot.konkr.saves.SiblingSource
import fyi.slot.konkr.saves.SyncRecords
import fyi.slot.konkr.saves.cloud.CloudRuns
import fyi.slot.konkr.saves.cloud.android.CloudNotices
import fyi.slot.konkr.saves.cloud.android.LaunchGo
import fyi.slot.konkr.saves.cloud.android.MissingAnswer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import fyi.slot.konkr.ui.Notice
import fyi.slot.konkr.ui.NoticeKind
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotAsk
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageHost

/** Texts and paging that need no Android classes (unit-tested). */
internal object SaveUiText {
    const val BLOCKED_IMPORT = "Save and Eject first, then import saves."
    const val IMPORT_SOURCES = "Import from a slot. saves zip, or from RetroArch saves found beside your games " +
        "(named after the ROM, like Tetris.srm). You see what would change before anything is written."
    const val LOOSE_TITLE = "FOUND BESIDE YOUR GAMES"

    /** A notice in the banner's wire form (TOASTS.md 4.5): kind, no topic, title, hint. */
    fun notice(kind: NoticeKind, title: String, hint: String = ""): String =
        listOf(kind.code, "", title, hint).joinToString(Notice.SEPARATOR.toString())

    /** Refused while a game runs (TOASTS.md section 6, kind E). */
    val EJECT_FIRST: String = notice(NoticeKind.PROBLEM, "Eject the game first")

    // Save Backups and the restore at launch (TOASTS.md section 6). News about a save is kept until its turn.

    val BLOCKED_RESTORE: String = notice(NoticeKind.PROBLEM, "Eject the game first", "Then Select, Y on the shelf")
    val NO_SAVES_KEPT: String = notice(NoticeKind.PROBLEM, "No saves kept for this game")
    val BACKUP_EMPTY: String = notice(NoticeKind.PROBLEM, "This backup has no save file")
    val RENAME_FAILED: String = notice(NoticeKind.PROBLEM, "Couldn't rename that backup")
    val DELETE_FAILED: String = notice(NoticeKind.PROBLEM, "Couldn't delete that backup")

    /** A reason on one line, without addresses; the whole one is in the Debug Log. */
    private fun why(reason: String): String = CloudNotices.fit(CloudNotices.reason(reason))

    fun backedUp(outcome: BackupOutcome, playing: Boolean): String = when (outcome) {
        is BackupOutcome.Created -> CloudNotices.news("Backup saved", if (playing) "From the last in-game save" else "")
        BackupOutcome.NothingToBackUp -> notice(NoticeKind.NOTICE, "No save to back up yet")
        is BackupOutcome.Failed -> notice(NoticeKind.PROBLEM, "Couldn't back up", why(outcome.message))
    }

    fun restored(result: RestoreResult): String = when (result) {
        is RestoreResult.Done -> result.warning.let { warning ->
            if (warning == null) CloudNotices.news("Backup restored", "The game uses it from the next start")
            else notice(NoticeKind.PROBLEM, "Backup restored", why(warning))
        }
        is RestoreResult.Failed ->
            if (result.partial) notice(NoticeKind.PROBLEM, "Only part of it was restored", "The earlier save is in the backups")
            else notice(NoticeKind.PROBLEM, "Couldn't restore", why(result.message))
    }

    fun restoredAtLaunch(title: String): String = CloudNotices.news(CloudNotices.fit(title, prefix = "Save restored for "))

    fun launchRestoreFailed(reason: String): String = notice(NoticeKind.PROBLEM, "Couldn't restore a save", why(reason))

    /**
     * The toast when the ROM folders hold no usable loose saves. With no name that fits several games or
     * another folder it is a notice; with reasons it stays the text of [looseNoneFound] (a page, not yet).
     */
    fun looseNoneNotice(ambiguous: Int, otherFolder: Int = 0): String =
        if (ambiguous == 0 && otherFolder == 0) notice(NoticeKind.NOTICE, "No saves found beside your games")
        else looseNoneFound(ambiguous, otherFolder)

    /** The toast when the ROM folders hold no usable loose saves. */
    fun looseNoneFound(ambiguous: Int, otherFolder: Int = 0): String {
        val why = ArrayList<String>()
        if (ambiguous > 0) why.add("$ambiguous name${if (ambiguous == 1) " fits" else "s fit"} several games")
        if (otherFolder > 0) why.add("$otherFolder name${if (otherFolder == 1) " fits a game" else "s fit games"} in another folder")
        return if (why.isEmpty()) "No saves were found beside your games."
        else "No saves beside your games could be matched: ${why.joinToString("; ")}."
    }

    /** What the plan dialog says first for saves found beside the games. */
    fun loosePrefix(found: Int, ambiguous: Int, otherFolder: Int = 0): String {
        val files = "$found save file${if (found == 1) "" else "s"} found beside your games"
        val notes = ArrayList<String>()
        if (ambiguous > 0) notes.add("$ambiguous more fit several games")
        if (otherFolder > 0) notes.add("$otherFolder more fit only games in another folder")
        val left = if (notes.isEmpty()) "" else " (${notes.joinToString(", ")} and are left out)"
        return "$files$left: "
    }
    const val BACKUP_ROWS_PER_PAGE = 3

    const val EXPORT_INTRO = "Every save in your library goes into one zip file. Save states are large, so they " +
        "stay out unless you turn them on."

    /** What the Save Backups menu says above its rows. */
    fun backupsIntro(title: String, core: String, backups: Int, playing: Boolean, inSaveFolder: Boolean): String {
        val message = StringBuilder("Saves for $title ($core). ")
        message.append("$backups backup${if (backups == 1) "" else "s"}.")
        if (playing) message.append(" Backups are of the save as last saved.")
        if (!inSaveFolder) {
            message.append(" Kept in slot.'s own storage; lost if slot. is uninstalled without keeping data.")
        }
        return message.toString()
    }

    fun cloudIntro(title: String): String = "$title: per-game cloud actions (any Sync Mode once a server is set) " +
        "and the autosave backups on this device."

    fun backupsPage(title: String, page: Int, pages: Int): String = "$title: page ${page + 1} of $pages. Newest first."

    /** The right-hand column of a backup's row: why it was made, and its name if it has one. */
    fun backupValue(info: BackupInfo): String =
        if (info.label.isEmpty()) info.reason.tag else info.reason.tag + " - " + info.label

    fun backupDetail(info: BackupInfo, time: String): String = "${backupRow(info, time)}\n" +
        "${info.files.size} file${if (info.files.size == 1) "" else "s"}, ${sizeText(info.totalSize)}."

    fun restoreQuestion(title: String): String = "Put this backup back as the save of $title? " +
        "The save it has now is backed up first, so you can undo this."

    fun deleteQuestion(title: String): String = "Delete this backup of $title? Your current save is not touched."

    fun noSaveFound(title: String, from: String): String = "No save found for $title. Use the copy from $from?"

    /** The import result as rows (TOASTS kind PAGE); empty when nothing happened. */
    fun importRows(filesWritten: Int, gamesImported: Int, skipped: Int, failed: Int, changed: Int): List<Pair<String, String>> {
        if (filesWritten == 0 && skipped == 0 && failed == 0 && changed == 0) return emptyList()
        fun games(n: Int) = "$n game${if (n == 1) "" else "s"}"
        val rows = ArrayList<Pair<String, String>>()
        rows.add("Imported" to "$filesWritten file${if (filesWritten == 1) "" else "s"}, ${games(gamesImported)}")
        if (skipped > 0) rows.add("Skipped" to games(skipped))
        if (failed > 0) rows.add("Failed part-way" to games(failed))
        if (changed > 0) rows.add("Changed, left alone" to games(changed))
        return rows
    }

    /** Why the games of [importRows] that were not imported were not. */
    fun importWhy(skipped: Int, failed: Int, changed: Int): String {
        val why = ArrayList<String>()
        if (skipped > 0) why.add("Skipped: no backup or no save folder.")
        if (failed > 0) why.add("Failed part-way: slot. kept a backup first.")
        if (changed > 0) why.add("Changed since the list was shown: import again to see them.")
        return why.joinToString(" ")
    }

    /** Why no save beside the games could be used, as rows. */
    fun looseRows(ambiguous: Int, otherFolder: Int): List<Pair<String, String>> {
        fun names(n: Int) = "$n name${if (n == 1) "" else "s"}"
        val rows = ArrayList<Pair<String, String>>()
        if (ambiguous > 0) rows.add("Fit several games" to names(ambiguous))
        if (otherFolder > 0) rows.add("Fit another folder" to names(otherFolder))
        return rows
    }

    const val LOOSE_NONE_MATCHED = "No saves beside your games could be matched."

    /** The saves-folder copy result as rows. */
    fun siblingRows(report: SiblingReport): List<Pair<String, String>> {
        if (siblingNothing(report)) return emptyList()
        val rows = ArrayList<Pair<String, String>>()
        rows.add("Copied" to report.copied.toString())
        listOf(
            "Replaced after a backup" to report.replacedAfterBackup,
            "Already there" to report.alreadyThere,
            "Kept (newer in folder)" to report.keptExistingNewer,
            "Left (no backup possible)" to report.leftConflicting,
            "Same name in two folders" to report.duplicateSources,
            "Left beside the ROMs" to report.slotCopyWon,
            "Changed outside, copied" to report.outsideCopied,
            "Changed outside, backed up" to report.outsideBackedUp,
            "Unreadable" to report.unreadable,
            "Failed" to report.failed,
        ).forEach { (label, n) -> if (n > 0) rows.add(label to n.toString()) }
        return rows
    }

    private fun siblingNothing(r: SiblingReport): Boolean = r.copied + r.alreadyThere + r.replacedAfterBackup +
        r.keptExistingNewer + r.leftConflicting + r.duplicateSources + r.unreadable + r.failed + r.slotCopyWon +
        r.outsideCopied + r.outsideBackedUp == 0

    fun siblingNote(report: SiblingReport): String =
        if (siblingNothing(report)) "No saves found next to the ROMs to copy." else "Originals were not touched."

    /** What the rows about slot.'s own save differing mean. */
    fun siblingWhy(report: SiblingReport): String {
        val why = ArrayList<String>()
        if (report.slotCopyWon > 0) why.add("Left beside the ROMs: slot.'s own save was used.")
        if (report.outsideCopied > 0) why.add("Changed outside slot. and copied: slot.'s own copy differs.")
        if (report.outsideBackedUp > 0) why.add("Changed outside slot. and backed up: slot.'s own save is used.")
        return why.joinToString(" ")
    }

    /** The export result, a notice (kind N); the notes count goes on line 2. */
    fun exportNotice(saves: Int, states: Int, notes: Int): String {
        if (saves == 0 && states == 0) return notice(NoticeKind.NOTICE, "No saves were found to export")
        val parts = ArrayList<String>()
        parts.add("$saves save${if (saves == 1) "" else "s"}")
        if (states > 0) parts.add("$states state${if (states == 1) "" else "s"}")
        val title = "Exported " + parts.joinToString(" and ")
        val hint = if (notes > 0) "See the Debug Log for $notes note${if (notes == 1) "" else "s"}" else ""
        return CloudNotices.news(title, hint)
    }

    fun importDone(filesWritten: Int, gamesImported: Int, skipped: Int, failed: Int, changed: Int = 0): String {
        if (filesWritten == 0 && skipped == 0 && failed == 0 && changed == 0) return "Nothing was imported."
        val sb = StringBuilder()
        sb.append("Imported $filesWritten save file${if (filesWritten == 1) "" else "s"}")
        sb.append(" for $gamesImported game${if (gamesImported == 1) "" else "s"}.")
        if (skipped > 0) sb.append(" $skipped game${if (skipped == 1) "" else "s"} skipped (no backup or no save folder).")
        if (failed > 0) sb.append(" $failed failed part-way; slot. kept a backup first.")
        if (changed == 1) sb.append(" 1 game changed since the list was shown and was left alone. Import again to see it.")
        if (changed > 1) sb.append(" $changed games changed since the list was shown and were left alone. Import again to see them.")
        return sb.toString()
    }

    fun pageCount(total: Int, size: Int): Int = if (total <= 0) 1 else (total + size - 1) / size

    fun <T> page(items: List<T>, page: Int, size: Int): List<T> {
        val from = (page * size).coerceAtLeast(0)
        if (from >= items.size) return emptyList()
        return items.subList(from, minOf(items.size, from + size))
    }

    /** "2026-12-13 10:42 - manual - before the boss". */
    fun backupRow(info: BackupInfo, time: String): String {
        val parts = ArrayList<String>()
        parts.add(time)
        parts.add(info.reason.tag)
        if (info.label.isNotEmpty()) parts.add(info.label)
        return parts.joinToString(" - ")
    }

    fun sizeText(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${bytes / 1024} KiB"
        else -> "%.1f MiB".format(Locale.US, bytes / 1048576.0)
    }

    /** The sibling-folder plan as one short line. */
    fun siblingSummary(toWrite: Int, same: Int, keptNewer: Int, other: Int, empty: Boolean, slotWins: Int = 0,
                       changedOutside: Int = 0): String {
        if (empty) return "No saves were found beside your games yet. The folder will be used for new saves."
        val parts = ArrayList<String>()
        parts.add("$toWrite to copy")
        if (same > 0) parts.add("$same already there")
        if (keptNewer > 0) parts.add("$keptNewer kept (newer in the folder)")
        if (slotWins > 0) parts.add("$slotWins beside the ROMs left alone (slot.'s own save differs and is used)")
        if (changedOutside > 0) parts.add("$changedOutside beside the ROMs changed outside slot. (both kept: slot.'s own save is used, the other is copied in or kept as a backup)")
        if (other > 0) parts.add("$other left alone")
        return parts.joinToString(", ") + ". Nothing is moved or deleted."
    }
}

/**
 * What Save Backups (action 58) shows for cloud sync (3.0.18, G5): CloudUi installs it in
 * [SaveUi.cloud]. Called on the UI thread; both read and write the private cloud preferences.
 */
internal interface SaveBackupsCloud {
    /** "CLOUD SYNC: ON" / "CLOUD SYNC: PAUSED" for [game], or null when no server is set up. */
    fun pauseLabel(game: LibraryGame): String?

    /** Pauses or resumes [game]'s cloud sync; returns the row's new label. */
    fun togglePause(game: LibraryGame): String

    /**
     * Clean Up Save Names gave [game] the plain save name [plain] (copied from its hashed name): forget what cloud
     * sync knew about that key in the game's save family, so the next sync asks before it replaces anything.
     */
    fun nameCleaned(game: LibraryGame, plain: String) {}

    /** Another copy's resume state has this save name now: the next sync asks about it. */
    fun forgetState(core: String, name: String) {}

    /**
     * 3.0.20 (A): called at launch BEFORE the mirror/backup copy is offered for a game with no
     * save here. When the game was synced before, the cloud copy is offered first. USE: it was restored (the
     * mirror/backup question is then skipped). WITHOUT: not there, or turned down. BACK: to the shelf. Blocks like
     * any launch question.
     */
    fun cloudFirstAtLaunch(game: LibraryGame): MissingAnswer = MissingAnswer.WITHOUT

    /** The save of each of [games] was replaced outside a launch (a backup restored, an import): sync looks at them again. */
    fun savesReplaced(games: List<LibraryGame>) {}

    /** 3.0.20 (A): the launch restored a mirror/backup copy (not the cloud's) for [game]. */
    fun restoredLocalCopyAtLaunch(game: LibraryGame) {}

    /** 3.0.20: SYNC THIS GAME and CLOUD COPIES are offered (a server is set; any Sync Mode). */
    fun handActions(game: LibraryGame): Boolean = false

    /** 3.0.20: SYNC THIS GAME for [game]; [back] reopens Save Backups. UI thread. */
    fun syncThisGame(game: LibraryGame, playing: Boolean, back: () -> Unit) {}

    /** 3.0.20: CLOUD COPIES for [game]; [back] reopens Save Backups. UI thread. */
    fun cloudCopies(game: LibraryGame, playing: Boolean, back: () -> Unit) {}

    /** 3.0.20 (J): how many autosave backups [game] has (0 hides RESTORE AUTOSAVE). Game loader. */
    fun autosaveCount(game: LibraryGame): Int = 0

    /** 3.0.20 (J): opens RESTORE AUTOSAVE for [game]; [back] reopens the Save Backups menu. UI thread. */
    fun openAutosaves(game: LibraryGame, playing: Boolean, back: () -> Unit) {}
}

/**
 * Every page of the save features, over [SaveStore]-level logic from the saves package.
 *
 * Wiring (MainActivity, WP8): one instance, and route
 *  - UI actions 55 / 56 / 58 to [exportSaves] / [importSaves] / [showSaveBackups] (58: pass
 *    `nativePollSaveMenu()`);
 *  - `onActivityResult` first to [onActivityResult] (true means it was handled);
 *  - `drainPendingSaveFlush` with `"exited": true` to [onGameExited];
 *  - `loadGameFromSaf`, on the game loader, before the normal import, to [restoreOnLaunch];
 *  - Reset to Fresh Install to [exportSaves] (with `then`) and [backUpAllBeforeReset];
 *  - Library > Saves > Save Folder > NEXT TO MY GAMES to [startSiblingFlow].
 *
 * Disk and SAF work runs on [gameLoader] (single thread, as launches and exports), pages (SavePages)
 * on the UI thread; a page is busy or replaced before work for it starts. Nothing here deletes a save; a failure shows a toast and is logged.
 */
internal class SaveUi(
    private val activity: Activity,
    private val gameLoader: Executor,
    private val uiHandler: Handler,
    private val isPlaying: () -> Boolean,
    coreForUri: (String) -> String,
    saveStem: (filesDir: String, core: String, system: String, uri: String, stem: String) -> String?,
    private val namesPlan: (String) -> String = { "[]" },
    private val namesApply: (String) -> String = { "[]" },
) {
    val saves = AndroidSaves(activity, coreForUri, saveStem)

    /** The cloud sync row of Save Backups (G5), set by CloudUi; null shows no row. */
    @Volatile var cloud: SaveBackupsCloud? = null

    // --- plumbing -----------------------------------------------------------------------------

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) block() else uiHandler.post { block() }
    }

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    private fun toast(text: String) = ui {
        if (alive()) SlotNotice.show(text)
    }

    /** A notice of [kind] in the banner's wire form: a title, and a hint on line 2 when there is one. */
    private fun toast(kind: NoticeKind, title: String, hint: String = "") = toast(SaveUiText.notice(kind, title, hint))

    /** The reason a notice has no room for, to the Debug Log; no addresses or credentials. */
    private fun logReason(what: String, e: Exception) {
        Log.w(TAG, "$what: " + CloudNotices.reason(e.message ?: e.javaClass.simpleName))
    }

    /**
     * Runs [block] on the game loader; an exception is logged and toasted, then [onFail] runs on the UI thread. So it
     * does, without a word, when the loader takes no more work: slot is closing.
     */
    private fun work(what: String, onFail: () -> Unit = {}, block: () -> Unit) {
        try {
            gameLoader.execute {
                try {
                    block()
                } catch (e: Exception) {
                    Log.e(TAG, "$what failed", e)
                    toast(SaveUiText.notice(NoticeKind.PROBLEM, "Something went wrong", "No save was deleted. See the Debug Log"))
                    ui { onFail() }
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "$what not started", e)
            ui { onFail() }
        }
    }

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private fun timeText(ms: Long): String = synchronized(timeFormat) { timeFormat.format(Date(ms)) }

    /** A window of save pages; [onClosed] runs once however it goes away. */
    private fun pages(onClosed: () -> Unit = {}) = SlotPageHost(activity, onClosed = onClosed)

    /**
     * Work for a page that stays up: nothing on it can be pressed until the work is done. A failure closes the
     * window (after the notice), as when the dialog was already gone, then runs [onFail].
     */
    private fun busyWork(host: SlotPageHost, what: String, onFail: () -> Unit = {}, block: () -> Unit) {
        host.busy = true
        work(what, onFail = { host.close(); onFail() }) {
            try {
                block()
            } finally {
                ui { host.busy = false }
            }
        }
    }

    /** Puts "working" in the window, not to be left. UI thread. */
    private fun progress(host: SlotPageHost, title: String, label: String): SlotPage {
        val page = SavePages.progress(title, label)
        host.replace(page)
        host.busy = true
        return page
    }

    /** UI thread: shows [next] where [from] still is; else [otherwise] says what happened. */
    private fun after(host: SlotPageHost, from: SlotPage, next: SlotPage, otherwise: () -> Unit) {
        if (host.isCurrent(from)) host.replace(next) else otherwise()
    }

    private fun openStream(uri: Uri): InputStream =
        activity.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open the file")

    // --- Export Saves (action 55) -------------------------------------------------------------

    private class PendingExport(val includeStates: Boolean, val host: SlotPageHost, val then: () -> Unit)

    private var pendingExport: PendingExport? = null

    /**
     * Library > Saves > Export Saves. [then] runs on the UI thread when it is over (done, failed or left). Cancelling the
     * file picker returns to the page.
     */
    fun exportSaves(then: () -> Unit = {}) {
        var includeStates = false
        val host = pages(onClosed = { if (alive()) then() })
        host.open(SavePages.export({ includeStates }, { includeStates = it }) {
            chooseExportFile(includeStates, host, then)
        })
    }

    private fun chooseExportFile(includeStates: Boolean, host: SlotPageHost, then: () -> Unit) {
        // Until the picker answers: a second press would open it twice.
        host.busy = true
        pendingExport = PendingExport(includeStates, host, then)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "slot-saves-$stamp.zip")
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, EXPORT_REQUEST)
        } catch (e: ActivityNotFoundException) {
            pendingExport = null
            toast(NoticeKind.PROBLEM, "Couldn't open the file picker")
            host.close()
        }
    }

    private fun runExport(uri: Uri, pending: PendingExport) {
        val host = pending.host
        progress(host, "EXPORT SAVES", "Exporting saves...")
        // Closing the window runs `then`; if the window went with its screen it already has.
        work("the export", onFail = { host.close() }) {
            val result = try {
                val out = activity.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("Cannot open the file")
                out.buffered().use { saves.exporter().export(it, ExportOptions(includeStates = pending.includeStates)) }
            } catch (e: IOException) {
                Log.w(TAG, "Export failed", e)
                toast(NoticeKind.PROBLEM, "Couldn't write the zip", e.message ?: "error")
                ui { host.close() }
                return@work
            }
            for (note in result.warnings) Log.i(TAG, "Export note: $note")
            for (name in result.ambiguousLoose) Log.i(TAG, "Export skipped (fits several games): $name")
            toast(SaveUiText.exportNotice(result.saves, result.states, result.warnings.size + result.ambiguousLoose.size))
            ui { host.close() }
        }
    }

    // --- Import Saves (action 56) -------------------------------------------------------------

    /**
     * Library > Import Saves: from a slot. saves zip, or from plain RetroArch saves found beside
     * the ROMs (matched to library games by file name). Either way the plan is shown first and
     * the player picks the policy.
     */
    fun importSaves() {
        if (isPlaying()) {
            toast(SaveUiText.EJECT_FIRST)
            return
        }
        val host = pages()
        host.open(SavePages.importSources({ pickImportZip(host) }, { planLooseImport(host) }))
    }

    /** The window that waits for the zip picker. */
    private var pendingImport: SlotPageHost? = null

    // --- Clean Up Save Names (action 59) ---------------------------------------------------------

    /**
     * Library > Saves > Clean Up Save Names: shows what it would do, then copies and edits SaveNames.tsv on confirm.
     * 3.0.20 (K): every refusal is a screen with its reason (not only a toast), a game that "needs your choice"
     * is a button with USE THE CODE-NAME COPY / KEEP THE PLAIN COPY / KEEP BOTH, and the screen says why there is
     * no CLEAN UP button when there is none.
     */
    fun cleanUpSaveNames() {
        if (isPlaying()) {
            Log.i(TAG, "Clean up save names refused: a game is running")
            pages().open(SavePages.message("clean-up-refused", "CLEAN UP SAVE NAMES", SaveUiText.BLOCKED_IMPORT))
            return
        }
        SaveNameCleanupText.refusal(CloudRuns.control.running, CloudRuns.control.namesPending)?.let {
            Log.i(TAG, "Clean up save names refused: $it")
            pages().open(SavePages.message("clean-up-refused", "CLEAN UP SAVE NAMES", it))
            return
        }
        work("looking for old save names") {
            val cleanup = saves.nameCleanup(namesPlan, namesApply, isPlaying) { game, fix ->
                val hook = cloud
                if (hook != null) hook.nameCleaned(game, fix.plain) else renameAutosavesLocally(game, fix.plain)
            }
            val preview = cleanup.preview(saves.library().copies)
            ui { pages().let { host -> host.open(cleanupHome(host, cleanup, preview)) } }
        }
    }

    /** D4: with no cloud hook, the autosave backups still follow a Clean Up rename (private storage only). */
    private fun renameAutosavesLocally(game: LibraryGame, plain: String) {
        try {
            val backups = fyi.slot.konkr.saves.cloud.AutosaveBackups(java.io.File(activity.filesDir, "States/_autosave-backups"))
            for (core in SaveNameCleanup.familyFolders(game.core).let { if (game.core in it) it else it + game.core }) {
                backups.rename(core, game.saveStem, plain)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Autosave backups not renamed", e)
        }
    }

    private fun cleanupHome(host: SlotPageHost, cleanup: SaveNameCleanup, preview: SaveNameCleanup.Preview): SlotPage =
        SavePages.cleanUp(
            preview, MAX_CHOICE_ROWS,
            run = { runCleanup(host, cleanup, preview) },
            choose = { item -> open(cleanupChoice(host, cleanup, preview, item)) },
        )

    private fun gateRefusal(): String? = when {
        isPlaying() -> SaveUiText.BLOCKED_IMPORT
        else -> SaveNameCleanupText.refusal(CloudRuns.control.running, CloudRuns.control.namesPending)
    }

    /** A refusal over the page it came from; BACK returns there. */
    private fun PageNav.refused(title: String, why: String) =
        open(SavePages.message("clean-up-refused", title, why, row = "BACK") { back() })

    private fun runCleanup(host: SlotPageHost, cleanup: SaveNameCleanup, preview: SaveNameCleanup.Preview) {
        gateRefusal()?.let { why ->
            Log.i(TAG, "Clean up save names refused: $why")
            host.refused("CLEAN UP SAVE NAMES", why)
            return
        }
        val working = progress(host, "CLEAN UP SAVE NAMES", "Cleaning up save names...")
        work("cleaning up save names", onFail = { host.close() }) {
            // No cloud run may be in progress or start while the names are renamed (they wait).
            val result = CloudRuns.control.exclusive { cleanup.execute(preview) }
            val text = if (result == null) SaveNameCleanupText.CLOUD_BUSY else SaveNameCleanupText.result(result)
            ui {
                after(host, working, SavePages.message("clean-up-result", "CLEAN UP SAVE NAMES", text)) {
                    Log.i(TAG, "Clean up save names: $text")
                }
            }
        }
    }

    private fun cleanupChoice(
        host: SlotPageHost,
        cleanup: SaveNameCleanup,
        preview: SaveNameCleanup.Preview,
        item: SaveNameCleanup.Item,
    ): SlotPage = SavePages.cleanUpChoice(item, { timeText(it) }) { choice ->
        applyChoice(host, cleanup, item, choice)
    }

    private fun applyChoice(host: SlotPageHost, cleanup: SaveNameCleanup, item: SaveNameCleanup.Item, choice: SaveNameCleanup.Choice) {
        gateRefusal()?.let { why ->
            Log.i(TAG, "Clean up choice refused: $why")
            host.refused("NEEDS YOUR CHOICE", why)
            return
        }
        val working = progress(host, "NEEDS YOUR CHOICE", "Renaming the save...")
        work("the save name choice", onFail = { host.close() }) {
            val r = CloudRuns.control.exclusive { cleanup.choose(item, choice) }
            val text = if (r == null) SaveNameCleanupText.CLOUD_BUSY else SaveNameCleanupText.choiceResult(r)
            Log.i(TAG, "Clean up choice ${item.game.title} $choice: $text")
            ui {
                val done = SavePages.message("clean-up-result", "CLEAN UP SAVE NAMES", text) {
                    // Look again: the game left the list, or still needs a choice.
                    busyWork(host, "looking for old save names") {
                        val next = cleanup.preview(saves.library().copies)
                        ui { if (host.isShowing) host.replace(cleanupHome(host, cleanup, next)) }
                    }
                }
                after(host, working, done) {}
            }
        }
    }

    private fun pickImportZip(host: SlotPageHost) {
        host.busy = true
        pendingImport = host
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
            )
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, IMPORT_REQUEST)
        } catch (e: ActivityNotFoundException) {
            pendingImport = null
            host.busy = false
            toast(NoticeKind.PROBLEM, "Couldn't open the file picker")
        }
    }

    /** Plain RetroArch saves beside the ROMs, as an in-memory archive through the same plan. */
    private fun planLooseImport(host: SlotPageHost) {
        val working = progress(host, "IMPORT SAVES", "Looking beside your games...")
        work("looking for saves beside your games", onFail = { host.close() }) {
            val library = saves.library()
            val scan = LooseSaves.scan(library, saves.looseFolders())
            for (w in scan.warnings) Log.i(TAG, "Saves beside the games: $w")
            for (p in scan.otherFolder) Log.i(TAG, "Saves beside the games: $p fits only a game in another folder")
            if (scan.found == 0) {
                val rows = SaveUiText.looseRows(scan.ambiguous.size, scan.otherFolder.size)
                val notice = SaveUiText.looseNoneNotice(scan.ambiguous.size, scan.otherFolder.size)
                ui {
                    if (rows.isEmpty()) {
                        toast(notice)
                        host.close()
                    } else {
                        val page = SavePages.result("save-import-none", "IMPORT SAVES", SaveUiText.LOOSE_NONE_MATCHED, rows)
                        after(host, working, page) { toast(notice) }
                    }
                }
                return@work
            }
            val opener = scan.opener
            val plan = saves.importer.plan(opener, library, saves.knownCores)
            ui {
                showImportPlan(host, working, opener, plan, SaveUiText.LOOSE_TITLE,
                    SaveUiText.loosePrefix(scan.found, scan.ambiguous.size, scan.otherFolder.size))
            }
        }
    }

    private fun planImport(host: SlotPageHost, uri: Uri) {
        val working = progress(host, "IMPORT SAVES", "Reading the zip...")
        work("reading the zip", onFail = { host.close() }) {
            val opener: () -> InputStream = { openStream(uri) }
            fun stop(title: String) {
                toast(NoticeKind.PROBLEM, title)
                ui { host.close() }
            }
            val plan = try {
                saves.importer.plan(opener, saves.library(), saves.knownCores)
            } catch (e: ArchiveException) {
                logReason("Import: not a slot saves zip", e)
                stop("Not a slot saves zip")
                return@work
            } catch (e: IOException) {
                logReason("Import: couldn't read the file", e)
                stop("Couldn't read that file")
                return@work
            }
            if (plan.items.isEmpty()) {
                stop("No saves in that file")
                return@work
            }
            ui { showImportPlan(host, working, opener, plan, "IMPORT SAVES", "") }
        }
    }

    /** UI thread. */
    private fun showImportPlan(
        host: SlotPageHost,
        working: SlotPage,
        opener: () -> InputStream,
        plan: ImportPlan,
        title: String,
        prefix: String,
    ) {
        val writable = plan.itemsToWrite(ConflictPolicy.OVERWRITE_ALL).size
        val replaces = plan.itemsToWrite(ConflictPolicy.OVERWRITE_OLDER).size > plan.itemsToWrite(ConflictPolicy.SKIP).size
        val message = StringBuilder(prefix).append(plan.summary()).append('.')
        if (plan.statesIgnored > 0) message.append(" ${plan.statesIgnored} save states in the file are not imported.")
        if (plan.rejected.isNotEmpty()) message.append(" ${plan.rejected.size} unsafe entries were ignored.")
        if (plan.ambiguousItems.isNotEmpty()) message.append(" ${plan.ambiguousItems.size} names fit several games and are skipped.")
        val different = plan.differentLines()
        different.forEach { Log.i(TAG, "Import keeps $it") }
        different.take(MAX_DIFFERENT_LINES).forEach { message.append("\n").append(it) }
        if (different.size > MAX_DIFFERENT_LINES) {
            message.append("\nand ${different.size - MAX_DIFFERENT_LINES} more (all in the Debug Log).")
        }
        val page = SavePages.importPlan(title, message.toString(), writable > 0, replaces) { policy ->
            applyImport(host, title, opener, plan, policy)
        }
        after(host, working, page) {}
    }

    private fun applyImport(host: SlotPageHost, title: String, opener: () -> InputStream, plan: ImportPlan, policy: ConflictPolicy) {
        val working = progress(host, title, "Importing saves...")
        work("the import", onFail = { host.close() }) {
            if (isPlaying()) {
                toast(SaveUiText.EJECT_FIRST)
                ui { host.close() }
                return@work
            }
            val result = try {
                saves.importer.apply(opener, plan, policy)
            } catch (e: ArchiveException) {
                logReason("Import: couldn't read the zip again", e)
                toast(NoticeKind.PROBLEM, "Couldn't read the zip again", "Nothing was changed")
                ui { host.close() }
                return@work
            }
            for (game in result.games) {
                if (game.message.isNotEmpty()) Log.i(TAG, "Import ${game.game.title}: ${game.status} ${game.message}")
            }
            savesReplaced(result.games.filter { it.written.isNotEmpty() }.map { it.game })
            val summary = SaveUiText.importDone(
                result.filesWritten, result.gamesImported, result.skipped.size, result.failed.size, result.changed.size,
            )
            Log.i(TAG, summary)
            val rows = SaveUiText.importRows(
                result.filesWritten, result.gamesImported, result.skipped.size, result.failed.size, result.changed.size,
            )
            val page = SavePages.result(
                "save-import-done", "IMPORT DONE", if (rows.isEmpty()) summary else null, rows,
                SaveUiText.importWhy(result.skipped.size, result.failed.size, result.changed.size),
            )
            ui { after(host, working, page) { toast(summary) } }
        }
    }

    // --- Save Backups (action 58) -------------------------------------------------------------

    private data class BackupsView(
        val game: LibraryGame,
        val playing: Boolean,
        val list: List<BackupInfo>,
        val inSaveFolder: Boolean,
        /** 3.0.20 (J): autosave backups of this game. */
        val autosaves: Int = 0,
    )

    /** One opening of Save Backups: its window, and returning control exactly once. */
    private inner class BackupsFlow(private val onClosed: () -> Unit) {
        private var ended = false
        val host: SlotPageHost = pages(onClosed = { end() })

        fun end() {
            if (ended) return
            ended = true
            if (alive()) onClosed()
        }

        /**
         * [action] opens CloudUi's window over this one, which stays, deaf to keys, until [SaveBackupsCloud]'s `back`
         * has read the menu again: with no window up meanwhile, a press would reach the paused game or the shelf.
         */
        fun handOver(action: () -> Unit) {
            host.busy = true
            try {
                action()
            } catch (e: Exception) {
                host.busy = false
                throw e
            }
        }

        /** The work failed: the menu is over. */
        fun failed() {
            host.close()
            end()
        }
    }

    /** 3.0.20 (J): through the cloud hook (CloudUi owns the states side); 0 when unavailable. */
    private fun autosaveCount(game: LibraryGame): Int = try {
        cloud?.autosaveCount(game) ?: 0
    } catch (e: Exception) {
        0
    }

    /**
     * The per-game Save Backups menu. [payload] is `nativePollSaveMenu()`. [onClosed] runs on the UI
     * thread when the menu is left for good (also when it could not be opened), so the pause menu
     * can take control back.
     */
    fun showSaveBackups(payload: String?, onClosed: () -> Unit = {}) {
        val request = SaveMenuPayload.parse(payload)
        if (request == null) {
            Log.w(TAG, "Save Backups opened without a usable request")
            onClosed()
            return
        }
        work("Save Backups", onFail = onClosed) {
            val game = saves.gameFromMenu(request)
            if (game == null) {
                toast(SaveUiText.NO_SAVES_KEPT)
                ui { onClosed() }
                return@work
            }
            val view = BackupsView(game, request.playing || isPlaying(), saves.backups.list(game), saves.backupsInSaveFolder(),
                autosaves = autosaveCount(game))
            ui { BackupsFlow(onClosed).let { flow -> flow.host.open(backupsHome(flow, view)) } }
        }
    }

    /** Reads the backups again (game loader), then [show] on the UI thread. */
    private fun freshView(view: BackupsView) = view.copy(
        playing = view.playing || isPlaying(),
        list = saves.backups.list(view.game),
        inSaveFolder = saves.backupsInSaveFolder(),
        autosaves = autosaveCount(view.game),
    )

    /** CloudUi is done: the menu again in its window, which waited under CloudUi's. */
    private fun reloadHome(flow: BackupsFlow, view: BackupsView) {
        work("Save Backups", onFail = { flow.failed() }) {
            val fresh = freshView(view)
            ui { if (flow.host.isShowing) flow.host.open(backupsHome(flow, fresh)) }
        }
    }

    /**
     * A change to the backups from [page]: [change] on the game loader, then the menu, read again. The notices are
     * [change]'s own, so they show whether or not the page is still up.
     */
    private fun changeBackups(flow: BackupsFlow, view: BackupsView, page: SlotPage?, what: String, change: () -> Unit) {
        val host = flow.host
        // Asked before the work: a destroyed screen takes the window, and no new one is opened.
        busyWork(host, what, onFail = { flow.end() }) {
            change()
            val fresh = freshView(view)
            ui {
                if (host.isShowing && (page == null || host.isCurrent(page))) host.open(backupsHome(flow, fresh))
            }
        }
    }

    private fun backupsHome(flow: BackupsFlow, view: BackupsView): SlotPage {
        val hook = cloud
        val hand = try {
            hook?.handActions(view.game) == true
        } catch (e: Exception) {
            false
        }
        // G5: pause or resume this game's cloud sync (saves and states). Pausing only skips.
        val pause = try {
            hook?.pauseLabel(view.game)
        } catch (e: Exception) {
            Log.w(TAG, "Cloud sync row unavailable", e)
            null
        }
        val state = SavePages.BackupsHome(view.game, view.playing, view.list.size, view.inSaveFolder, view.autosaves,
            hand, saves.exitSnapshotEnabled(), pause)
        lateinit var page: SlotPage
        page = SavePages.backups(
            state,
            backUpNow = { backUpNow(flow, view, page) },
            list = { open(backupsList(flow, view, 0)) },
            // 3.0.20 (U5): RESTORE AUTOSAVE, SYNC THIS GAME and CLOUD COPIES live in one submenu.
            cloud = { open(cloudMenu(flow, view, hand)) },
            toggleExit = {
                saves.setExitSnapshot(!saves.exitSnapshotEnabled())
                state.backUpOnExit = saves.exitSnapshotEnabled()
            },
            togglePause = {
                try {
                    hook?.let { state.pause = it.togglePause(view.game) }
                } catch (e: Exception) {
                    Log.w(TAG, "Cloud sync pause failed", e)
                }
            },
        )
        return page
    }

    /** 3.0.20 (U5): the per-game cloud actions and the autosave backups. */
    private fun cloudMenu(flow: BackupsFlow, view: BackupsView, hand: Boolean): SlotPage {
        val hook = cloud
        val back = { reloadHome(flow, view) }
        return SavePages.cloudMenu(
            view.game.title, view.autosaves, hook != null && hand,
            restoreAutosave = {
                flow.handOver {
                    try {
                        hook?.openAutosaves(view.game, view.playing, back) ?: back()
                    } catch (e: Exception) {
                        Log.w(TAG, "Restore autosave unavailable", e)
                        back()
                    }
                }
            },
            syncThisGame = { flow.handOver { hook?.syncThisGame(view.game, view.playing, back) } },
            cloudCopies = { flow.handOver { hook?.cloudCopies(view.game, view.playing, back) } },
        )
    }

    private fun backUpNow(flow: BackupsFlow, view: BackupsView, page: SlotPage) {
        changeBackups(flow, view, page, "the backup") {
            val outcome = saves.backups.before(view.game, BackupReason.MANUAL)
            if (outcome is BackupOutcome.Failed) Log.w(TAG, "Couldn't back up ${view.game.title}: ${outcome.message}")
            toast(SaveUiText.backedUp(outcome, view.playing))
        }
    }

    private fun backupsList(flow: BackupsFlow, view: BackupsView, page: Int): SlotPage = SavePages.backupList(
        view.game.title, view.list, page, { timeText(it) },
        entry = { info -> open(backupEntry(flow, view, info)) },
        next = { replace(backupsList(flow, view, page + 1)) },
    )

    private fun backupEntry(flow: BackupsFlow, view: BackupsView, info: BackupInfo): SlotPage = SavePages.backup(
        info, timeText(info.createdMs),
        restore = {
            if (view.playing || isPlaying()) toast(SaveUiText.BLOCKED_RESTORE)
            else open(confirmRestore(flow, view, info))
        },
        rename = { open(renameBackup(flow, view, info)) },
        delete = { open(confirmDelete(flow, view, info)) },
    )

    private fun confirmRestore(flow: BackupsFlow, view: BackupsView, info: BackupInfo): SlotPage =
        SavePages.confirmRestore(view.game.title) { doRestore(flow, view, info) }

    private fun candidateOf(game: LibraryGame, info: BackupInfo): Candidate? {
        val srm = info.files.firstOrNull { it.ext == SaveKinds.PRIMARY_EXT } ?: return null
        return Candidate(
            source = BackupSource.NAME,
            key = game.primaryKey,
            sha256 = srm.sha256,
            mtime = info.createdMs,
            size = srm.size,
            ref = info.id.path,
            label = "backup of ${timeText(info.createdMs)}",
        )
    }

    private fun doRestore(flow: BackupsFlow, view: BackupsView, info: BackupInfo) {
        changeBackups(flow, view, null, "the restore") {
            if (isPlaying()) {
                toast(SaveUiText.BLOCKED_RESTORE)
                return@changeBackups
            }
            val candidate = candidateOf(view.game, info)
            if (candidate == null) {
                toast(SaveUiText.BACKUP_EMPTY)
                return@changeBackups
            }
            val result = saves.restore.restore(view.game, candidate, saves.backupSource)
            val why = (result as? RestoreResult.Done)?.warning ?: (result as? RestoreResult.Failed)?.message
            if (why != null) Log.w(TAG, "Restore of a backup of ${view.game.title}: $why")
            toast(SaveUiText.restored(result))
            if (result is RestoreResult.Done) savesReplaced(listOf(view.game))
        }
    }

    private fun renameBackup(flow: BackupsFlow, view: BackupsView, info: BackupInfo): SlotPage {
        var typed = info.label
        return SavePages.rename({ typed }, { typed = it }) {
            val name = typed.trim()
            changeBackups(flow, view, null, "the rename") {
                if (!saves.backups.rename(info.id, name)) toast(SaveUiText.RENAME_FAILED)
            }
        }
    }

    private fun confirmDelete(flow: BackupsFlow, view: BackupsView, info: BackupInfo): SlotPage =
        SavePages.confirmDelete(view.game.title) {
            changeBackups(flow, view, null, "the delete") {
                if (!saves.backups.delete(info.id)) toast(SaveUiText.DELETE_FAILED)
            }
        }

    private fun savesReplaced(games: List<LibraryGame>) {
        if (games.isEmpty()) return
        try {
            cloud?.savesReplaced(games)
        } catch (e: Exception) {
            Log.w(TAG, "Cloud sync not told about replaced saves", e)
        }
    }

    // --- Restore on launch ---------------------------------------------------------------------

    /**
     * Call from `loadGameFromSaf` on the game loader, before the normal save import. When the game
     * has no save anywhere local but slot.'s mirror or a backup has one, asks the player (this call
     * BLOCKS until they answer, up to two minutes, and must not run on the UI thread) and on yes
     * restores it into the game's location (with the launch marker). Never throws; a failure is
     * logged and the launch goes on normally.
     *
     * @param romExt the cart's own extension (the embedded one for a zip), [coreFolder] its save folder name.
     * @param saveStem the stem this launch's saves use (`RetroArchStorage.target(...).stem`), taken as is.
     * @param shareGbaSaves Share GBA Saves is on for this launch: a GBA game is then never offered a
     *   copy (its save may live under the other core or in the share journal, which this check
     *   does not see).
     */
    fun restoreOnLaunch(
        rawUri: String,
        romName: String,
        romExt: String,
        coreFolder: String,
        saveStem: String,
        shareGbaSaves: Boolean,
    ): LaunchGo {
        val go = LaunchGo.START
        try {
            if (LaunchRestore.skipForSharedGba(romExt, shareGbaSaves)) return go
            val game = saves.gameForLaunch(rawUri, romName, romExt, coreFolder, saveStem) ?: return go
            val decision = saves.events.beforeLaunch(game)
            if (decision !is LaunchDecision.Offer) return go
            val candidate = decision.candidate
            val source = LaunchRestore.sourceOf(candidate, saves.sources) ?: return go
            // 3.0.20 (A): a game synced before gets its cloud copy offered first.
            val cloudFirst = try {
                cloud?.cloudFirstAtLaunch(game) ?: MissingAnswer.WITHOUT
            } catch (e: Exception) {
                Log.w(TAG, "Cloud-first offer skipped", e)
                MissingAnswer.WITHOUT
            }
            when (cloudFirst) {
                MissingAnswer.USE -> return go
                MissingAnswer.BACK -> return LaunchGo.BACK
                MissingAnswer.WITHOUT -> {}
            }
            when (askUseCopy(game, candidate)) {
                MissingAnswer.USE -> {}
                MissingAnswer.BACK -> return LaunchGo.BACK
                MissingAnswer.WITHOUT -> return go
            }
            when (val result = saves.restore.restore(game, candidate, source)) {
                is RestoreResult.Done -> {
                    try {
                        cloud?.restoredLocalCopyAtLaunch(game)
                    } catch (e: Exception) {
                        Log.w(TAG, "Cloud launch note skipped", e)
                    }
                    Log.i(TAG, "Restored ${game.title} from ${candidate.label} at launch: ${result.keys.size} files")
                    toast(SaveUiText.restoredAtLaunch(game.title))
                }
                is RestoreResult.Failed -> {
                    Log.w(TAG, "Restore at launch failed: ${result.message}")
                    toast(SaveUiText.launchRestoreFailed(result.message))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Restore on launch skipped", e)
        }
        return go
    }

    /** BLOCKS (game loader). B and no answer go back to the shelf: a new game never starts because a page went away (C8). */
    private fun askUseCopy(game: LibraryGame, candidate: Candidate): MissingAnswer =
        SlotAsk.blocking(activity, none = MissingAnswer.BACK) { answer ->
            SavePages.noSaveFound(game.title, candidate.label, use = { answer(MissingAnswer.USE) }, without = { answer(MissingAnswer.WITHOUT) })
        }

    // --- Exit and Reset hooks ------------------------------------------------------------------

    /**
     * The game was ejected and its save flushed (`"exited": true` in the save-flush payload). Call on
     * the game loader, after the export. Updates the mirror and takes the optional exit backup.
     * [coreKey] is the payload's libretro core key.
     */
    fun onGameExited(rawUri: String, coreKey: String) {
        try {
            saves.gameForExit(rawUri, coreKey)?.let { saves.events.gameExited(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Exit hook failed", e)
        }
    }

    /**
     * An automatic "reset" backup of every library game that has a save, before Reset to Fresh
     * Install. Call on the game loader. Stops after [budgetMs]; returns how many backups were made.
     */
    fun backUpAllBeforeReset(budgetMs: Long = 30_000L): Int {
        val start = SystemClock.elapsedRealtime()
        var made = 0
        var failed = 0
        for (game in saves.library().games) {
            if (SystemClock.elapsedRealtime() - start > budgetMs) break
            try {
                when (saves.backups.before(game, BackupReason.RESET)) {
                    is BackupOutcome.Created -> made++
                    is BackupOutcome.Failed -> failed++
                    BackupOutcome.NothingToBackUp -> {}
                }
            } catch (e: Exception) {
                failed++
            }
        }
        Log.i(TAG, "Reset backups: $made made, $failed failed")
        return made
    }

    // --- Use a saves folder next to my games ---------------------------------------------------

    private class PendingSibling(
        val proposal: SiblingProposal,
        val setSaveFolder: (Uri) -> Unit,
        val host: SlotPageHost,
    )

    private var pendingSibling: PendingSibling? = null

    /**
     * Library > Saves > Save Folder > NEXT TO MY GAMES. Explains the one extra tap, opens the folder picker
     * at the folder next to the ROMs, creates/uses `saves/` there, shows the copy plan and on yes
     * calls [setSaveFolder] with the new folder's document URI and then copies. [setSaveFolder]
     * runs on the game loader and must make the save-folder setting point at the URI before it
     * returns (SharedPreferences `apply()` is enough: in-process reads see it at once); it must not
     * start the old whole-folder transfer, because the copy plan here replaces it.
     */
    fun startSiblingFlow(setSaveFolder: (Uri) -> Unit) {
        if (isPlaying()) {
            toast(SaveUiText.EJECT_FIRST)
            return
        }
        work("the saves folder") {
            val rootUri = LinkedHashMap<String, String>() // tree document id -> tree uri
            for (uri in saves.romRootUris()) saves.treeIdOf(uri)?.let { rootUri.putIfAbsent(it, uri) }
            val counts = HashMap<String, Int>()
            for (game in saves.library().copies) {
                val id = saves.treeIdOf(game.uri) ?: continue
                if (id in rootUri) counts[id] = (counts[id] ?: 0) + 1
            }
            val proposals = SiblingSavesFolder.propose(rootUri.keys.toList(), counts)
            val best = proposals.best
            if (best == null) {
                val why = proposals.refused.firstOrNull()?.message
                    ?: "Choose your ROM folder first (Library > ROM Folder)."
                ui { pages().open(SavePages.message("save-sibling-none", "SAVES FOLDER", why, row = "CLOSE")) }
                return@work
            }
            ui { siblingIntro(best, setSaveFolder) }
        }
    }

    private fun siblingIntro(best: SiblingProposal, setSaveFolder: (Uri) -> Unit) {
        val message = StringBuilder()
        message.append("On the next screen pick \"${SaveFolders.shortName(best.parentDocId)}\" and tap USE THIS FOLDER. ")
        message.append("slot. then keeps saves in \"${best.name}\" beside your ROM folder and copies its own current saves and the saves already next to your games there, never moving them.")
        best.warning?.let { message.append(' ').append(it) }
        val host = pages()
        host.open(SavePages.siblingIntro(message.toString()) { chooseParentTree(best, setSaveFolder, host) })
    }

    private fun chooseParentTree(best: SiblingProposal, setSaveFolder: (Uri) -> Unit, host: SlotPageHost) {
        host.busy = true
        pendingSibling = PendingSibling(best, setSaveFolder, host)
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
            // The picker can only be pointed at a folder it knows by path: internal storage and SD cards.
            val volume = best.parentDocId.substringBefore(':', "")
            if (volume == "primary" || volume.matches(Regex("[0-9a-fA-F]{4}-[0-9a-fA-F]{4}"))) {
                putExtra(
                    DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(SafIds.EXTERNAL_STORAGE, best.parentDocId),
                )
            }
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, PARENT_TREE_REQUEST)
        } catch (e: ActivityNotFoundException) {
            pendingSibling = null
            host.busy = false
            toast(NoticeKind.PROBLEM, "Couldn't open the folder picker")
        }
    }

    private fun planSibling(pending: PendingSibling, tree: Uri) {
        val host = pending.host
        val working = progress(host, "SAVES NEXT TO MY GAMES", "Looking for saves...")
        work("the saves folder", onFail = { host.close() }) {
            fun stop(title: String) {
                toast(title)
                ui { host.close() }
            }
            if (isPlaying()) {
                stop(SaveUiText.EJECT_FIRST)
                return@work
            }
            val resolver = activity.contentResolver
            val parent = SafSaveStore(resolver, tree)
            val name = pending.proposal.name
            if (!parent.mkdirs(name)) {
                stop(SaveUiText.notice(NoticeKind.PROBLEM, "Couldn't create the \"$name\" folder"))
                return@work
            }
            val destUri = parent.documentUri(name)
            if (destUri == null) {
                stop(SaveUiText.notice(NoticeKind.PROBLEM, "Couldn't open the \"$name\" folder"))
                return@work
            }
            val dest = saves.locator.store(destUri.toString())
            val sources = ArrayList<SiblingSource>()
            // slot.'s own current saves first: they win over an older copy beside the ROMs.
            sources.addAll(
                SiblingSavesFolder.privateSources(FileSaveStore(File(activity.filesDir, "Saves")), saves.knownCores),
            )
            for (root in saves.romRootUris()) {
                try {
                    sources.addAll(SiblingSavesFolder.discoverSources(saves.locator.store(root), saves.knownCores))
                } catch (e: IOException) {
                    Log.w(TAG, "Couldn't look for saves in a ROM folder", e)
                }
            }
            // What slot. last synced into each game's CURRENT save location (the setting is
            // switched only when the plan is applied): a ROM-folder copy that no longer matches
            // changed outside slot. and is kept too (review N3).
            val records = SyncRecords { game, key, fileName ->
                val root = game?.let { saves.locator.saveRootOf(it) }
                if (root == null) null else RetroArchStorage.lastSynced(activity.filesDir, root, key.core, fileName)
            }
            val plan = SiblingSavesFolder.buildPlan(sources, dest, saves.library(), records)
            ui { siblingConfirm(pending, working, destUri, plan) }
        }
    }

    /** UI thread. */
    private fun siblingConfirm(pending: PendingSibling, working: SlotPage, destUri: Uri, plan: SiblingPlan) {
        val other = plan.count(SiblingAction.CONFLICT_NO_GAME) + plan.count(SiblingAction.DUPLICATE_SOURCE) +
            plan.count(SiblingAction.UNREADABLE)
        val message = SaveUiText.siblingSummary(
            plan.toWrite, plan.count(SiblingAction.SAME), plan.count(SiblingAction.KEEP_EXISTING_NEWER),
            other, plan.isEmpty, plan.count(SiblingAction.SLOT_COPY_WINS), plan.count(SiblingAction.CHANGED_OUTSIDE),
        )
        val replaces = plan.count(SiblingAction.REPLACE_AFTER_BACKUP) > 0
        val page = SavePages.siblingConfirm(message, plan.isEmpty, replaces) { applySibling(pending, destUri, plan) }
        after(pending.host, working, page) {}
    }

    private fun applySibling(pending: PendingSibling, destUri: Uri, plan: SiblingPlan) {
        val host = pending.host
        val working = progress(host, "SAVES NEXT TO MY GAMES", "Copying saves...")
        work("the saves folder", onFail = { host.close() }) {
            // A running game rewrites its private copy (a source here) and exports to the old
            // folder on eject: switching folders under it is never done.
            if (isPlaying()) {
                toast(SaveUiText.EJECT_FIRST)
                ui { host.close() }
                return@work
            }
            // The setting must point at the new folder before the copy: replaced saves are backed
            // up from the game's CURRENT location.
            pending.setSaveFolder(destUri)
            val dest = saves.locator.store(destUri.toString())
            val report = SiblingSavesFolder.apply(plan, dest, saves.backups)
            Log.i(TAG, "Saves folder next to the games: ${report.summary()}")
            val page = SavePages.result("save-sibling-done", "SAVES COPIED", SaveUiText.siblingNote(report),
                SaveUiText.siblingRows(report), SaveUiText.siblingWhy(report))
            ui { after(host, working, page) { toast(report.summary()) } }
        }
    }

    // --- Activity results ----------------------------------------------------------------------

    /** Route MainActivity.onActivityResult here first; true means the request was one of ours. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        val uri = data?.data
        val ok = resultCode == Activity.RESULT_OK && uri != null
        when (requestCode) {
            EXPORT_REQUEST -> {
                val pending = pendingExport
                pendingExport = null
                if (pending != null) {
                    // Cancelled: the page is still up, on the row that opened the picker.
                    if (ok && uri != null) runExport(uri, pending) else pending.host.busy = false
                }
                return true
            }
            IMPORT_REQUEST -> {
                val waiting = pendingImport
                pendingImport = null
                // A zip picked after slot. was restarted still gets its plan, in a new window.
                if (ok && uri != null) planImport(waiting ?: pages(), uri) else waiting?.busy = false
                return true
            }
            PARENT_TREE_REQUEST -> {
                val pending = pendingSibling
                pendingSibling = null
                if (pending != null && !(ok && uri != null)) pending.host.busy = false
                if (pending != null && ok && uri != null) {
                    try {
                        activity.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                        )
                        planSibling(pending, uri)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "No permission for the chosen folder", e)
                        toast(NoticeKind.PROBLEM, "Couldn't use that folder", "Choose it again")
                        pending.host.close()
                    }
                }
                return true
            }
            else -> return false
        }
    }

    companion object {
        /** Different saves named in the import plan; the rest are counted. */
        private const val MAX_DIFFERENT_LINES = 4
        private const val TAG = "SlotSaves"

        /** 3.0.20 (K): "needs your choice" games listed as rows on the Clean Up page (the rest next time). */
        private const val MAX_CHOICE_ROWS = 6
        const val EXPORT_REQUEST = 4760
        const val IMPORT_REQUEST = 4761
        const val PARENT_TREE_REQUEST = 4762
    }
}
