package fyi.slot.konkr.saves.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.widget.TextView
import fyi.slot.konkr.RetroArchStorage
import fyi.slot.konkr.SaveFolders
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.SlotModalDialog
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
import fyi.slot.konkr.saves.SiblingAction
import fyi.slot.konkr.saves.SiblingPlan
import fyi.slot.konkr.saves.SiblingProposal
import fyi.slot.konkr.saves.SiblingSavesFolder
import fyi.slot.konkr.saves.SiblingSource
import fyi.slot.konkr.saves.SyncRecords
import fyi.slot.konkr.saves.cloud.CloudRuns
import fyi.slot.konkr.saves.cloud.android.CloudNotices
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import fyi.slot.konkr.ui.Notice
import fyi.slot.konkr.ui.NoticeKind
import fyi.slot.konkr.ui.SlotNotice

/** Texts and paging that need no Android classes (unit-tested). */
internal object SaveUiText {
    const val BLOCKED_RESTORE = "Save and Eject first, then restore from the shelf (Select, then Y)."
    const val BLOCKED_IMPORT = "Save and Eject first, then import saves."
    const val IMPORT_SOURCES = "Import from a slot. saves zip, or from RetroArch saves found beside your games " +
        "(named after the ROM, like Tetris.srm). You see what would change before anything is written."
    const val LOOSE_TITLE = "FOUND BESIDE YOUR GAMES"

    /** A notice in the banner's wire form (TOASTS.md 4.5): kind, no topic, title, hint. */
    fun notice(kind: NoticeKind, title: String, hint: String = ""): String =
        listOf(kind.code, "", title, hint).joinToString(Notice.SEPARATOR.toString())

    /** Refused while a game runs (TOASTS.md section 6, kind E). */
    val EJECT_FIRST: String = notice(NoticeKind.PROBLEM, "Eject the game first")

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

    /** The export result, a notice (kind N); the notes count goes on line 2. */
    fun exportNotice(saves: Int, states: Int, notes: Int): String {
        if (saves == 0 && states == 0) return notice(NoticeKind.NOTICE, "No saves were found to export")
        val parts = ArrayList<String>()
        parts.add("$saves save${if (saves == 1) "" else "s"}")
        if (states > 0) parts.add("$states state${if (states == 1) "" else "s"}")
        val title = "Exported " + parts.joinToString(" and ")
        val hint = if (notes > 0) "See the Debug Log for $notes note${if (notes == 1) "" else "s"}" else ""
        return notice(NoticeKind.NOTICE, title, hint)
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

    fun statesLabel(on: Boolean): String = "INCLUDE STATES: ${if (on) "ON" else "OFF"}"

    fun exitLabel(on: Boolean): String = "BACK UP ON EXIT: ${if (on) "ON" else "OFF"}"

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

    /**
     * 3.0.20 (A): called at launch BEFORE the mirror/backup copy is offered for a game with no
     * save here. When the game was synced before, the cloud copy is offered first; true when it
     * was restored (the mirror/backup question is then skipped). Blocks like any launch question.
     */
    fun cloudFirstAtLaunch(game: LibraryGame): Boolean = false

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
 * Every dialog of the save features, over [SaveStore]-level logic from the saves package.
 *
 * Wiring (MainActivity, WP8): one instance, and route
 *  - UI actions 55 / 56 / 58 to [exportSaves] / [importSaves] / [showSaveBackups] (58: pass
 *    `nativePollSaveMenu()`);
 *  - `onActivityResult` first to [onActivityResult] (true means it was handled);
 *  - `drainPendingSaveFlush` with `"exited": true` to [onGameExited];
 *  - `loadGameFromSaf`, on the game loader, before the normal import, to [restoreOnLaunch];
 *  - Reset to Fresh Install to [exportSaves] (with `then`) and [backUpAllBeforeReset];
 *  - Library > Save Folder > NEXT TO MY GAMES to [startSiblingFlow].
 *
 * Disk and SAF work runs on [gameLoader] (single thread, as launches and exports), dialogs on the
 * UI thread. Nothing here deletes a save; a failure shows a toast and is logged.
 */
internal class SaveUi(
    private val activity: Activity,
    private val gameLoader: Executor,
    private val uiHandler: Handler,
    private val isPlaying: () -> Boolean,
    coreForUri: (String) -> String,
    saveStem: (filesDir: String, core: String, uri: String, stem: String) -> String?,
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

    /** Runs [block] on the game loader; an exception is logged and toasted, then [onFail] runs on the UI thread. */
    private fun work(what: String, onFail: () -> Unit = {}, block: () -> Unit) {
        gameLoader.execute {
            try {
                block()
            } catch (e: Exception) {
                Log.e(TAG, "$what failed", e)
                toast(SaveUiText.notice(NoticeKind.PROBLEM, "Something went wrong", "No save was deleted. See the Debug Log"))
                ui { onFail() }
            }
        }
    }

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private fun timeText(ms: Long): String = synchronized(timeFormat) { timeFormat.format(Date(ms)) }

    /** One dialog. B (or any dismissal that is not a [go]) runs [onExit]. */
    private inner class Screen(title: String, message: String, private val onExit: () -> Unit, lines: Int = 5) {
        private var moving = false
        val dialog = SlotModalDialog(activity, title, message, messageLines = lines) { if (!moving) onExit() }

        /** A button that closes this dialog, then runs [action] (usually opening the next one). */
        fun go(label: String, action: () -> Unit): TextView = dialog.addButton(label) {
            moving = true
            dialog.dismiss()
            action()
        }

        /** A button that keeps the dialog open. */
        fun stay(label: String, action: () -> Unit): TextView = dialog.addButton(label) { action() }

        fun show() {
            try {
                dialog.show()
            } catch (e: Exception) {
                Log.e(TAG, "Cannot open a save dialog", e)
                onExit()
            }
        }
    }

    private fun screen(title: String, message: String, onExit: () -> Unit = {}, lines: Int = 5, build: Screen.() -> Unit) = ui {
        if (!alive()) {
            onExit()
        } else {
            val s = Screen(title, message, onExit, lines)
            s.build()
            s.show()
        }
    }

    private fun openStream(uri: Uri): InputStream =
        activity.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open the file")

    // --- Export Saves (action 55) -------------------------------------------------------------

    private class PendingExport(val includeStates: Boolean, val then: () -> Unit)

    private var pendingExport: PendingExport? = null

    /** Library > Export Saves. [then] runs on the UI thread when it is over (done, failed or cancelled). */
    fun exportSaves(then: () -> Unit = {}) {
        var includeStates = false
        screen(
            "EXPORT SAVES",
            "Every save in your library goes into one zip file. Save states are large, so they stay out unless you turn them on.",
            onExit = then,
        ) {
            go("CHOOSE WHERE TO SAVE") { chooseExportFile(includeStates, then) }
            var toggle: TextView? = null
            toggle = stay(SaveUiText.statesLabel(false)) {
                includeStates = !includeStates
                toggle?.text = SaveUiText.statesLabel(includeStates)
            }
            go("CANCEL") { then() }
        }
    }

    private fun chooseExportFile(includeStates: Boolean, then: () -> Unit) {
        pendingExport = PendingExport(includeStates, then)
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
            then()
        }
    }

    private fun runExport(uri: Uri, pending: PendingExport) {
        work("the export", onFail = pending.then) {
            val result = try {
                val out = activity.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("Cannot open the file")
                out.buffered().use { saves.exporter().export(it, ExportOptions(includeStates = pending.includeStates)) }
            } catch (e: IOException) {
                Log.w(TAG, "Export failed", e)
                toast(NoticeKind.PROBLEM, "Couldn't write the zip", e.message ?: "error")
                ui { pending.then() }
                return@work
            }
            for (note in result.warnings) Log.i(TAG, "Export note: $note")
            for (name in result.ambiguousLoose) Log.i(TAG, "Export skipped (fits several games): $name")
            toast(SaveUiText.exportNotice(result.saves, result.states, result.warnings.size + result.ambiguousLoose.size))
            ui { pending.then() }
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
        screen("IMPORT SAVES", SaveUiText.IMPORT_SOURCES) {
            go("FROM A ZIP FILE") { pickImportZip() }
            go("FOUND BESIDE YOUR GAMES") { planLooseImport() }
            go("CANCEL") {}
        }
    }

    // --- Clean Up Save Names (action 59) ---------------------------------------------------------

    /**
     * Library > Clean Up Save Names: shows what it would do, then copies and edits SaveNames.tsv on confirm.
     * 3.0.20 (K): every refusal is a screen with its reason (not only a toast), a game that "needs your choice"
     * is a button with USE THE CODE-NAME COPY / KEEP THE PLAIN COPY / KEEP BOTH, and the screen says why there is
     * no CLEAN UP button when there is none.
     */
    fun cleanUpSaveNames() {
        if (isPlaying()) {
            Log.i(TAG, "Clean up save names refused: a game is running")
            screen("CLEAN UP SAVE NAMES", SaveUiText.BLOCKED_IMPORT) { go("OK") {} }
            return
        }
        SaveNameCleanupText.refusal(CloudRuns.control.running)?.let {
            Log.i(TAG, "Clean up save names refused: a cloud sync is running")
            screen("CLEAN UP SAVE NAMES", it) { go("OK") {} }
            return
        }
        work("looking for old save names") {
            val cleanup = saves.nameCleanup(namesPlan, namesApply, isPlaying) { game, fix ->
                val hook = cloud
                if (hook != null) hook.nameCleaned(game, fix.plain) else renameAutosavesLocally(game, fix.plain)
            }
            val preview = cleanup.preview(saves.library().games)
            cleanupHome(cleanup, preview)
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

    private fun cleanupHome(cleanup: SaveNameCleanup, preview: SaveNameCleanup.Preview) {
        if (preview.items.isEmpty()) {
            screen("CLEAN UP SAVE NAMES", SaveNameCleanupText.NOTHING) { go("OK") {} }
            return
        }
        screen("CLEAN UP SAVE NAMES", SaveNameCleanupText.shortPreview(preview), lines = 8) {
            if (preview.ready.isNotEmpty()) {
                go("CLEAN UP (${preview.ready.size})") { runCleanup(cleanup, preview) }
            }
            for (item in preview.needsChoice.take(MAX_CHOICE_ROWS)) {
                go((if (item.unreadable) "CANNOT READ: " else "CHOOSE: ") + item.game.title) { cleanupChoice(cleanup, preview, item) }
            }
            go("CANCEL") {}
        }
    }

    private fun gateRefusal(): String? = when {
        isPlaying() -> SaveUiText.BLOCKED_IMPORT
        else -> SaveNameCleanupText.refusal(CloudRuns.control.running)
    }

    private fun runCleanup(cleanup: SaveNameCleanup, preview: SaveNameCleanup.Preview) {
        gateRefusal()?.let { why ->
            Log.i(TAG, "Clean up save names refused: $why")
            screen("CLEAN UP SAVE NAMES", why) { go("BACK") { cleanupHome(cleanup, preview) } }
            return
        }
        work("cleaning up save names") {
            // No cloud run may be in progress or start while the names are renamed (they wait).
            val result = CloudRuns.control.exclusive { cleanup.execute(preview) }
            if (result == null) {
                screen("CLEAN UP SAVE NAMES", SaveNameCleanupText.CLOUD_BUSY) { go("OK") {} }
                return@work
            }
            screen("CLEAN UP SAVE NAMES", SaveNameCleanupText.result(result), lines = 8) { go("OK") {} }
        }
    }

    private fun cleanupChoice(cleanup: SaveNameCleanup, preview: SaveNameCleanup.Preview, item: SaveNameCleanup.Item) {
        screen("NEEDS YOUR CHOICE", SaveNameCleanupText.choiceText(item) { timeText(it) }, onExit = { cleanupHome(cleanup, preview) }, lines = 8) {
            if (!item.unreadable) {
                go("USE THE CODE-NAME COPY") { applyChoice(cleanup, preview, item, SaveNameCleanup.Choice.USE_HASHED) }
                go("KEEP THE PLAIN COPY") { applyChoice(cleanup, preview, item, SaveNameCleanup.Choice.KEEP_PLAIN) }
                go("KEEP BOTH") { applyChoice(cleanup, preview, item, SaveNameCleanup.Choice.KEEP_BOTH) }
            }
            go("BACK") { cleanupHome(cleanup, preview) }
        }
    }

    private fun applyChoice(cleanup: SaveNameCleanup, preview: SaveNameCleanup.Preview, item: SaveNameCleanup.Item, choice: SaveNameCleanup.Choice) {
        gateRefusal()?.let { why ->
            Log.i(TAG, "Clean up choice refused: $why")
            screen("NEEDS YOUR CHOICE", why) { go("BACK") { cleanupChoice(cleanup, preview, item) } }
            return
        }
        work("the save name choice") {
            val r = CloudRuns.control.exclusive { cleanup.choose(item, choice) }
            val text = if (r == null) SaveNameCleanupText.CLOUD_BUSY else SaveNameCleanupText.choiceResult(r)
            Log.i(TAG, "Clean up choice ${item.game.title} $choice: $text")
            screen("CLEAN UP SAVE NAMES", text, lines = 8) {
                go("OK") {
                    // Look again: the game left the list, or still needs a choice.
                    work("looking for old save names") { cleanupHome(cleanup, cleanup.preview(saves.library().games)) }
                }
            }
        }
    }

    private fun pickImportZip() {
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
            toast(NoticeKind.PROBLEM, "Couldn't open the file picker")
        }
    }

    /** Plain RetroArch saves beside the ROMs, as an in-memory archive through the same plan. */
    private fun planLooseImport() {
        work("looking for saves beside your games") {
            val library = saves.library()
            val scan = LooseSaves.scan(library, saves.looseFolders())
            for (w in scan.warnings) Log.i(TAG, "Saves beside the games: $w")
            for (p in scan.otherFolder) Log.i(TAG, "Saves beside the games: $p fits only a game in another folder")
            if (scan.found == 0) {
                toast(SaveUiText.looseNoneNotice(scan.ambiguous.size, scan.otherFolder.size))
                return@work
            }
            val opener = scan.opener
            val plan = saves.importer.plan(opener, library, saves.knownCores)
            ui { showImportPlan(opener, plan, SaveUiText.LOOSE_TITLE, SaveUiText.loosePrefix(scan.found, scan.ambiguous.size, scan.otherFolder.size)) }
        }
    }

    private fun planImport(uri: Uri) {
        work("reading the zip") {
            val opener: () -> InputStream = { openStream(uri) }
            val plan = try {
                saves.importer.plan(opener, saves.library(), saves.knownCores)
            } catch (e: ArchiveException) {
                logReason("Import: not a slot saves zip", e)
                toast(NoticeKind.PROBLEM, "Not a slot saves zip")
                return@work
            } catch (e: IOException) {
                logReason("Import: couldn't read the file", e)
                toast(NoticeKind.PROBLEM, "Couldn't read that file")
                return@work
            }
            if (plan.items.isEmpty()) {
                toast(NoticeKind.PROBLEM, "No saves in that file")
                return@work
            }
            ui { showImportPlan(opener, plan, "IMPORT SAVES", "") }
        }
    }

    private fun showImportPlan(opener: () -> InputStream, plan: ImportPlan, title: String, prefix: String) {
        val writable = plan.itemsToWrite(ConflictPolicy.OVERWRITE_ALL).size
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
        screen(title, message.toString(), lines = if (different.isEmpty()) 5 else 16) {
            if (writable == 0) {
                go("CLOSE") {}
            } else {
                go("OVERWRITE OLDER ONLY") { applyImport(opener, plan, ConflictPolicy.OVERWRITE_OLDER) }
                go("SKIP EXISTING") { applyImport(opener, plan, ConflictPolicy.SKIP) }
                go("OVERWRITE ALL") { applyImport(opener, plan, ConflictPolicy.OVERWRITE_ALL) }
                go("CANCEL") {}
            }
        }
    }

    private fun applyImport(opener: () -> InputStream, plan: ImportPlan, policy: ConflictPolicy) {
        work("the import") {
            if (isPlaying()) {
                toast(SaveUiText.EJECT_FIRST)
                return@work
            }
            val result = try {
                saves.importer.apply(opener, plan, policy)
            } catch (e: ArchiveException) {
                logReason("Import: couldn't read the zip again", e)
                toast(NoticeKind.PROBLEM, "Couldn't read the zip again", "Nothing was changed")
                return@work
            }
            for (game in result.games) {
                if (game.message.isNotEmpty()) Log.i(TAG, "Import ${game.game.title}: ${game.status} ${game.message}")
            }
            toast(
                SaveUiText.importDone(
                    result.filesWritten, result.gamesImported, result.skipped.size, result.failed.size,
                    result.changed.size,
                ),
            )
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
                toast("slot. keeps no saves for this game.")
                ui { onClosed() }
                return@work
            }
            val view = BackupsView(game, request.playing || isPlaying(), saves.backups.list(game), saves.backupsInSaveFolder(),
                autosaves = autosaveCount(game))
            ui { backupsHome(view, onClosed) }
        }
    }

    private fun reloadHome(view: BackupsView, onClosed: () -> Unit) {
        work("Save Backups", onFail = onClosed) {
            val fresh = view.copy(
                playing = view.playing || isPlaying(),
                list = saves.backups.list(view.game),
                inSaveFolder = saves.backupsInSaveFolder(),
                autosaves = autosaveCount(view.game),
            )
            ui { backupsHome(fresh, onClosed) }
        }
    }

    private fun backupsHome(view: BackupsView, onClosed: () -> Unit) {
        val message = StringBuilder("Saves for ${view.game.title} (${view.game.core}). ")
        message.append("${view.list.size} backup${if (view.list.size == 1) "" else "s"}.")
        if (view.playing) message.append(" Backups are of the save as last saved.")
        if (!view.inSaveFolder) {
            message.append(" Kept in slot.'s own storage; lost if slot. is uninstalled without keeping data.")
        }
        screen("SAVE BACKUPS", message.toString(), onExit = onClosed) {
            go("BACK UP NOW") { backUpNow(view, onClosed) }
            if (view.list.isNotEmpty()) go("BACKUPS (${view.list.size})") { backupsList(view, 0, onClosed) }
            // 3.0.20 (U5): RESTORE AUTOSAVE, SYNC THIS GAME and CLOUD COPIES live in one submenu so CLOSE always fits.
            val hand = try {
                cloud?.handActions(view.game) == true
            } catch (e: Exception) {
                false
            }
            if (view.autosaves > 0 || hand) go("CLOUD AND AUTOSAVES...") { cloudMenu(view, hand, onClosed) }
            var exitButton: TextView? = null
            exitButton = stay(SaveUiText.exitLabel(saves.exitSnapshotEnabled())) {
                saves.setExitSnapshot(!saves.exitSnapshotEnabled())
                exitButton?.text = SaveUiText.exitLabel(saves.exitSnapshotEnabled())
            }
            // G5: pause or resume this game's cloud sync (saves and states). Pausing only skips.
            val hook = cloud
            val pauseLabel = try {
                hook?.pauseLabel(view.game)
            } catch (e: Exception) {
                Log.w(TAG, "Cloud sync row unavailable", e)
                null
            }
            if (hook != null && pauseLabel != null) {
                var pauseButton: TextView? = null
                pauseButton = stay(pauseLabel) {
                    try {
                        pauseButton?.text = hook.togglePause(view.game)
                    } catch (e: Exception) {
                        Log.w(TAG, "Cloud sync pause failed", e)
                    }
                }
            }
            go("CLOSE") { onClosed() }
        }
    }

    /** 3.0.20 (U5): the per-game cloud actions and the autosave backups. */
    private fun cloudMenu(view: BackupsView, hand: Boolean, onClosed: () -> Unit) {
        val hook = cloud
        val back = { reloadHome(view, onClosed) }
        screen("CLOUD AND AUTOSAVES", "${view.game.title}: per-game cloud actions (any Sync Mode once a server is set) and the autosave backups on this device.",
            onExit = back) {
            if (view.autosaves > 0) {
                go("RESTORE AUTOSAVE (${view.autosaves})") {
                    try {
                        hook?.openAutosaves(view.game, view.playing, back) ?: back()
                    } catch (e: Exception) {
                        Log.w(TAG, "Restore autosave unavailable", e)
                        back()
                    }
                }
            }
            if (hook != null && hand) {
                go("SYNC THIS GAME") { hook.syncThisGame(view.game, view.playing, back) }
                go("CLOUD COPIES") { hook.cloudCopies(view.game, view.playing, back) }
            }
            go("BACK") { back() }
        }
    }

    private fun backUpNow(view: BackupsView, onClosed: () -> Unit) {
        work("the backup", onFail = onClosed) {
            val outcome = saves.backups.before(view.game, BackupReason.MANUAL)
            toast(
                when (outcome) {
                    is BackupOutcome.Created ->
                        if (view.playing) "Backed up the save as last saved." else "Backup saved."
                    BackupOutcome.NothingToBackUp -> "There is no save to back up yet."
                    is BackupOutcome.Failed -> "Couldn't back up: ${outcome.message}"
                },
            )
            reloadHome(view, onClosed)
        }
    }

    private fun backupsList(view: BackupsView, page: Int, onClosed: () -> Unit) {
        val pages = SaveUiText.pageCount(view.list.size, SaveUiText.BACKUP_ROWS_PER_PAGE)
        val shown = SaveUiText.page(view.list, page, SaveUiText.BACKUP_ROWS_PER_PAGE)
        screen(
            "BACKUPS",
            "${view.game.title}: page ${page + 1} of $pages. Newest first.",
            onExit = { backupsHome(view, onClosed) },
        ) {
            for (info in shown) {
                go(SaveUiText.backupRow(info, timeText(info.createdMs))) { backupEntry(view, info, page, onClosed) }
            }
            if (page + 1 < pages) go("NEXT PAGE") { backupsList(view, page + 1, onClosed) }
            go("BACK") { backupsHome(view, onClosed) }
        }
    }

    private fun backupEntry(view: BackupsView, info: BackupInfo, page: Int, onClosed: () -> Unit) {
        val back = { backupsList(view, page, onClosed) }
        val detail = "${SaveUiText.backupRow(info, timeText(info.createdMs))}\n" +
            "${info.files.size} file${if (info.files.size == 1) "" else "s"}, ${SaveUiText.sizeText(info.totalSize)}."
        screen("BACKUP", detail, onExit = back) {
            go("RESTORE") {
                if (view.playing || isPlaying()) {
                    toast(SaveUiText.BLOCKED_RESTORE)
                    backupEntry(view, info, page, onClosed)
                } else {
                    confirmRestore(view, info, page, onClosed)
                }
            }
            go("RENAME") { renameBackup(view, info, page, onClosed) }
            go("DELETE") { confirmDelete(view, info, page, onClosed) }
            go("BACK") { back() }
        }
    }

    private fun confirmRestore(view: BackupsView, info: BackupInfo, page: Int, onClosed: () -> Unit) {
        screen(
            "RESTORE BACKUP",
            "Put this backup back as the save of ${view.game.title}? The save it has now is backed up first, so you can undo this.",
            onExit = { backupEntry(view, info, page, onClosed) },
        ) {
            go("RESTORE") { doRestore(view, info, onClosed) }
            go("CANCEL") { backupEntry(view, info, page, onClosed) }
        }
    }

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

    private fun doRestore(view: BackupsView, info: BackupInfo, onClosed: () -> Unit) {
        work("the restore", onFail = onClosed) {
            if (isPlaying()) {
                toast(SaveUiText.BLOCKED_RESTORE)
                reloadHome(view, onClosed)
                return@work
            }
            val candidate = candidateOf(view.game, info)
            if (candidate == null) {
                toast("This backup has no main save file to restore.")
                reloadHome(view, onClosed)
                return@work
            }
            toast(describeRestore(saves.restore.restore(view.game, candidate, saves.backupSource)))
            reloadHome(view, onClosed)
        }
    }

    private fun describeRestore(result: RestoreResult): String = when (result) {
        is RestoreResult.Done -> "Restored. The next time you start the game it uses this save." +
            (result.warning?.let { " ($it)" } ?: "")
        is RestoreResult.Failed -> "Couldn't restore: ${result.message}" +
            if (result.partial) " Some files were written; the earlier save is in the backups." else ""
    }

    private fun renameBackup(view: BackupsView, info: BackupInfo, page: Int, onClosed: () -> Unit) {
        screen("RENAME BACKUP", "", onExit = { backupEntry(view, info, page, onClosed) }) {
            val field = dialog.addInput("NAME", "Backup name")
            field.setText(info.label)
            go("SAVE NAME") {
                val name = field.text.toString().trim()
                work("the rename", onFail = onClosed) {
                    if (!saves.backups.rename(info.id, name)) toast("Couldn't rename that backup.")
                    reloadHome(view, onClosed)
                }
            }
            go("CANCEL") { backupEntry(view, info, page, onClosed) }
        }
    }

    private fun confirmDelete(view: BackupsView, info: BackupInfo, page: Int, onClosed: () -> Unit) {
        screen(
            "DELETE BACKUP",
            "Delete this backup of ${view.game.title}? Your current save is not touched.",
            onExit = { backupEntry(view, info, page, onClosed) },
        ) {
            go("CANCEL") { backupEntry(view, info, page, onClosed) }
            go("DELETE") {
                work("the delete", onFail = onClosed) {
                    if (!saves.backups.delete(info.id)) toast("Couldn't delete that backup.")
                    reloadHome(view, onClosed)
                }
            }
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
    ) {
        try {
            if (LaunchRestore.skipForSharedGba(romExt, shareGbaSaves)) return
            val game = saves.gameForLaunch(rawUri, romName, romExt, coreFolder, saveStem) ?: return
            val decision = saves.events.beforeLaunch(game)
            if (decision !is LaunchDecision.Offer) return
            val candidate = decision.candidate
            val source = LaunchRestore.sourceOf(candidate, saves.sources) ?: return
            // 3.0.20 (A): a game synced before gets its cloud copy offered first.
            val cloudFirst = try {
                cloud?.cloudFirstAtLaunch(game) == true
            } catch (e: Exception) {
                Log.w(TAG, "Cloud-first offer skipped", e)
                false
            }
            if (cloudFirst) return
            if (!askUseCopy(game, candidate)) return
            when (val result = saves.restore.restore(game, candidate, source)) {
                is RestoreResult.Done -> {
                    try {
                        cloud?.restoredLocalCopyAtLaunch(game)
                    } catch (e: Exception) {
                        Log.w(TAG, "Cloud launch note skipped", e)
                    }
                    Log.i(TAG, "Restored ${game.title} from ${candidate.label} at launch: ${result.keys.size} files")
                    toast("Restored your save for ${game.title}.")
                }
                is RestoreResult.Failed -> {
                    Log.w(TAG, "Restore at launch failed: ${result.message}")
                    toast("Couldn't restore a save: ${result.message}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Restore on launch skipped", e)
        }
    }

    private fun askUseCopy(game: LibraryGame, candidate: Candidate): Boolean {
        val ready = CountDownLatch(1)
        val use = AtomicBoolean(false)
        val shown = AtomicReference<Screen?>(null)
        ui {
            if (!alive()) {
                ready.countDown()
            } else {
                try {
                    val s = Screen(
                        "NO SAVE FOUND",
                        "No save found for ${game.title}. Use the copy from ${candidate.label}?",
                        onExit = { ready.countDown() },
                    )
                    s.go("USE IT") {
                        use.set(true)
                        ready.countDown()
                    }
                    s.go("START WITHOUT") { ready.countDown() }
                    shown.set(s)
                    s.show()
                } catch (e: Exception) {
                    Log.e(TAG, "Cannot open the restore question", e)
                    ready.countDown()
                }
            }
        }
        // No answer starts the game without restoring: nothing is lost either way.
        val answered = ready.await(120L, TimeUnit.SECONDS)
        if (!answered) {
            // The question goes away with the timeout, so it is not left over the game.
            ui {
                try {
                    shown.getAndSet(null)?.dialog?.dismiss()
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot close the restore question", e)
                }
            }
        }
        return answered && use.get()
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

    private class PendingSibling(val proposal: SiblingProposal, val setSaveFolder: (Uri) -> Unit)

    private var pendingSibling: PendingSibling? = null

    /**
     * Library > Save Folder > NEXT TO MY GAMES. Explains the one extra tap, opens the folder picker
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
            for (game in saves.library().games) {
                val id = saves.treeIdOf(game.uri) ?: continue
                if (id in rootUri) counts[id] = (counts[id] ?: 0) + 1
            }
            val proposals = SiblingSavesFolder.propose(rootUri.keys.toList(), counts)
            val best = proposals.best
            if (best == null) {
                val why = proposals.refused.firstOrNull()?.message
                    ?: "Choose your ROM folder first (Library > Choose ROM Folder)."
                screen("SAVES FOLDER", why) { go("CLOSE") {} }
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
        screen("SAVES NEXT TO MY GAMES", message.toString()) {
            go("CHOOSE FOLDER") { chooseParentTree(best, setSaveFolder) }
            go("CANCEL") {}
        }
    }

    private fun chooseParentTree(best: SiblingProposal, setSaveFolder: (Uri) -> Unit) {
        pendingSibling = PendingSibling(best, setSaveFolder)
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
            toast(NoticeKind.PROBLEM, "Couldn't open the folder picker")
        }
    }

    private fun planSibling(pending: PendingSibling, tree: Uri) {
        work("the saves folder") {
            if (isPlaying()) {
                toast(SaveUiText.EJECT_FIRST)
                return@work
            }
            val resolver = activity.contentResolver
            val parent = SafSaveStore(resolver, tree)
            val name = pending.proposal.name
            if (!parent.mkdirs(name)) {
                toast(NoticeKind.PROBLEM, "Couldn't create the \"$name\" folder")
                return@work
            }
            val destUri = parent.documentUri(name)
            if (destUri == null) {
                toast(NoticeKind.PROBLEM, "Couldn't open the \"$name\" folder")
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
            ui { siblingConfirm(pending, destUri, plan) }
        }
    }

    private fun siblingConfirm(pending: PendingSibling, destUri: Uri, plan: SiblingPlan) {
        val other = plan.count(SiblingAction.CONFLICT_NO_GAME) + plan.count(SiblingAction.DUPLICATE_SOURCE) +
            plan.count(SiblingAction.UNREADABLE)
        val message = SaveUiText.siblingSummary(
            plan.toWrite, plan.count(SiblingAction.SAME), plan.count(SiblingAction.KEEP_EXISTING_NEWER),
            other, plan.isEmpty, plan.count(SiblingAction.SLOT_COPY_WINS), plan.count(SiblingAction.CHANGED_OUTSIDE),
        )
        screen("SAVES NEXT TO MY GAMES", message) {
            go(if (plan.isEmpty) "USE THIS FOLDER" else "USE IT AND COPY") { applySibling(pending, destUri, plan) }
            go("CANCEL") {}
        }
    }

    private fun applySibling(pending: PendingSibling, destUri: Uri, plan: SiblingPlan) {
        work("the saves folder") {
            // A running game rewrites its private copy (a source here) and exports to the old
            // folder on eject: switching folders under it is never done.
            if (isPlaying()) {
                toast(SaveUiText.EJECT_FIRST)
                return@work
            }
            // The setting must point at the new folder before the copy: replaced saves are backed
            // up from the game's CURRENT location.
            pending.setSaveFolder(destUri)
            val dest = saves.locator.store(destUri.toString())
            val report = SiblingSavesFolder.apply(plan, dest, saves.backups)
            Log.i(TAG, "Saves folder next to the games: ${report.summary()}")
            toast(report.summary())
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
                    if (ok && uri != null) runExport(uri, pending) else pending.then()
                }
                return true
            }
            IMPORT_REQUEST -> {
                if (ok && uri != null) planImport(uri)
                return true
            }
            PARENT_TREE_REQUEST -> {
                val pending = pendingSibling
                pendingSibling = null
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
                    }
                }
                return true
            }
            else -> return false
        }
    }

    companion object {
        /** Different saves named in the import dialog; the rest are counted. */
        private const val MAX_DIFFERENT_LINES = 4
        private const val TAG = "SlotSaves"

        /** 3.0.20 (K): "needs your choice" games listed as buttons on the Clean Up screen (the rest next time). */
        private const val MAX_CHOICE_ROWS = 6
        const val EXPORT_REQUEST = 4760
        const val IMPORT_REQUEST = 4761
        const val PARENT_TREE_REQUEST = 4762
    }
}
