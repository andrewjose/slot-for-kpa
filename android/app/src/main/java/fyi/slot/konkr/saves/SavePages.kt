package fyi.slot.konkr.saves

import fyi.slot.konkr.saves.android.SaveUiText
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage

/**
 * The save features' pages (SPEC package K3b): rows, their order and words. Pure, so SavePagesTest reads them;
 * SaveUi supplies what each row does (and runs it). Everything a page reads is already in memory.
 *
 * Rows that write, replace or delete save files leave the page to SaveUi, which makes it busy or replaces it
 * before any worker starts. The cursor never starts on a row that overwrites or deletes one.
 */
internal object SavePages {
    /** The keys of the rows a test or a preselection names. */
    const val KEY_SKIP = "skip"
    const val KEY_CANCEL = "cancel"
    const val KEY_BACK = "back"

    /** Work that writes or reads saves: nothing can be chosen while it shows. */
    fun progress(title: String, label: String) = SlotPage.question("save-progress", title) { busy(label) }

    /** A refusal or a result in words, with one row: OK, or BACK to the page under it. B does what the row does. */
    fun message(id: String, title: String, text: String, row: String = "OK", done: PageNav.() -> Unit = { close() }) =
        SlotPage.question(id, title) {
            body(text)
            action(row) { done() }
            onBack(done)
        }

    /** A result of counts (TOASTS kind PAGE). B and OK end the flow: what is under it is out of date. */
    fun result(id: String, title: String, note: String?, rows: List<Pair<String, String>>, text: String = "") =
        SlotPage.question(id, title) {
            note?.let { note(it) }
            body(text)
            rows.forEach { (label, value) -> info(label, value) }
            action("OK") { close() }
            onBack { close() }
        }

    // --- Export and Import ----------------------------------------------------------------------

    fun export(includeStates: () -> Boolean, setStates: (Boolean) -> Unit, choose: PageNav.() -> Unit) =
        SlotPage.question("save-export", "EXPORT SAVES") {
            body(SaveUiText.EXPORT_INTRO)
            action("CHOOSE WHERE TO SAVE") { choose() }
            toggle("INCLUDE STATES", includeStates, set = setStates)
            action("CANCEL", key = KEY_CANCEL) { back() }
        }

    fun importSources(zip: PageNav.() -> Unit, loose: PageNav.() -> Unit) =
        SlotPage.question("save-import", "IMPORT SAVES") {
            body(SaveUiText.IMPORT_SOURCES)
            action("FROM A ZIP FILE") { zip() }
            action("FOUND BESIDE YOUR GAMES") { loose() }
            action("CANCEL", key = KEY_CANCEL) { back() }
        }

    /**
     * What an import would do, and the policy. [writable]: some policy writes something. [replaces]: "older only"
     * would write over a save that is here, so the cursor starts on SKIP EXISTING instead.
     */
    fun importPlan(
        title: String,
        message: String,
        writable: Boolean,
        replaces: Boolean,
        apply: PageNav.(ConflictPolicy) -> Unit,
    ) = SlotPage.question("save-import-plan", title) {
        body(message)
        if (!writable) {
            action("CLOSE") { close() }
        } else {
            action("OVERWRITE OLDER ONLY") { apply(ConflictPolicy.OVERWRITE_OLDER) }
            action("SKIP EXISTING", key = KEY_SKIP) { apply(ConflictPolicy.SKIP) }
            danger("OVERWRITE ALL") { apply(ConflictPolicy.OVERWRITE_ALL) }
            action("CANCEL", key = KEY_CANCEL) { close() }
            if (replaces) start(KEY_SKIP)
        }
    }

    // --- Clean Up Save Names --------------------------------------------------------------------

    /** What Clean Up would do: the games it can rename, then the ones that need a choice. */
    fun cleanUp(
        preview: SaveNameCleanup.Preview,
        choices: Int,
        run: PageNav.() -> Unit,
        choose: PageNav.(SaveNameCleanup.Item) -> Unit,
    ) = SlotPage.question("clean-up", "CLEAN UP SAVE NAMES") {
        if (preview.items.isEmpty()) {
            body(SaveNameCleanupText.NOTHING)
            action("OK") { close() }
        } else {
            body(SaveNameCleanupText.shortPreview(preview))
            if (preview.ready.isNotEmpty()) action("CLEAN UP", value = preview.ready.size.toString()) { run() }
            for (item in preview.needsChoice.take(choices)) {
                nav(item.game.title, value = if (item.unreadable) "CANNOT READ" else "CHOOSE",
                    key = "choose:" + item.game.uri) { choose(item) }
            }
            action("CANCEL", key = KEY_CANCEL) { close() }
        }
    }

    /**
     * One game with files under both names. The cursor starts on BACK: each answer changes which file the game
     * loads.
     */
    fun cleanUpChoice(
        item: SaveNameCleanup.Item,
        time: (Long) -> String,
        choose: PageNav.(SaveNameCleanup.Choice) -> Unit,
    ) = SlotPage.question("clean-up-choice", "NEEDS YOUR CHOICE") {
        body(SaveNameCleanupText.choiceText(item, time))
        if (!item.unreadable) {
            action("USE THE CODE-NAME COPY") { choose(SaveNameCleanup.Choice.USE_HASHED) }
            action("KEEP THE PLAIN COPY") { choose(SaveNameCleanup.Choice.KEEP_PLAIN) }
            action("KEEP BOTH") { choose(SaveNameCleanup.Choice.KEEP_BOTH) }
        }
        action("BACK", key = KEY_BACK) { back() }
        start(KEY_BACK)
    }

    // --- Save Backups ---------------------------------------------------------------------------

    /** What the Save Backups menu shows. [exitOnExit] and [pause] change in place. */
    class BackupsHome(
        val game: LibraryGame,
        val playing: Boolean,
        val backups: Int,
        val inSaveFolder: Boolean,
        val autosaves: Int,
        /** SYNC THIS GAME and CLOUD COPIES are offered. */
        val hand: Boolean,
        var backUpOnExit: Boolean,
        /** "CLOUD SYNC: ON" / "CLOUD SYNC: PAUSED"; null shows no row. */
        var pause: String?,
    )

    fun backups(
        state: BackupsHome,
        backUpNow: PageNav.() -> Unit,
        list: PageNav.() -> Unit,
        cloud: PageNav.() -> Unit,
        toggleExit: () -> Unit,
        togglePause: () -> Unit,
    ) = SlotPage.menu("save-backups", "SAVE BACKUPS") {
        body(SaveUiText.backupsIntro(state.game.title, state.game.core, state.backups, state.playing, state.inSaveFolder))
        action("BACK UP NOW") { backUpNow() }
        if (state.backups > 0) nav("BACKUPS", count = state.backups) { list() }
        if (state.autosaves > 0 || state.hand) nav("CLOUD AND AUTOSAVES...") { cloud() }
        toggle("BACK UP ON EXIT", { state.backUpOnExit }) { toggleExit() }
        state.pause?.let { pause ->
            val value = pause.substringAfter(": ", "")
            action(pause.substringBefore(": "), value = value, key = "cloud-sync",
                note = CloudUiText.pauseNote(paused = value == CloudUiText.PAUSED)) { togglePause() }
        }
        action("CLOSE") { back() }
    }

    fun cloudMenu(
        title: String,
        autosaves: Int,
        hand: Boolean,
        restoreAutosave: PageNav.() -> Unit,
        syncThisGame: PageNav.() -> Unit,
        cloudCopies: PageNav.() -> Unit,
    ) = SlotPage.menu("save-backups-cloud", "CLOUD AND AUTOSAVES") {
        body(SaveUiText.cloudIntro(title))
        if (autosaves > 0) nav("RESTORE AUTOSAVE", count = autosaves) { restoreAutosave() }
        if (hand) {
            action("SYNC THIS GAME") { syncThisGame() }
            nav("CLOUD COPIES") { cloudCopies() }
        }
        action("BACK") { back() }
    }

    /** One page of backups, newest first. */
    fun backupList(
        title: String,
        list: List<BackupInfo>,
        page: Int,
        time: (Long) -> String,
        entry: PageNav.(BackupInfo) -> Unit,
        next: PageNav.() -> Unit,
    ) = SlotPage.question("save-backup-list", "BACKUPS") {
        val pages = SaveUiText.pageCount(list.size, SaveUiText.BACKUP_ROWS_PER_PAGE)
        note(SaveUiText.backupsPage(title, page, pages))
        for (info in SaveUiText.page(list, page, SaveUiText.BACKUP_ROWS_PER_PAGE)) {
            nav(time(info.createdMs), value = SaveUiText.backupValue(info), key = info.id.path) { entry(info) }
        }
        if (page + 1 < pages) action("NEXT PAGE") { next() }
        action("BACK") { back() }
    }

    fun backup(
        info: BackupInfo,
        time: String,
        restore: PageNav.() -> Unit,
        rename: PageNav.() -> Unit,
        delete: PageNav.() -> Unit,
    ) = SlotPage.question("save-backup", "BACKUP") {
        body(SaveUiText.backupDetail(info, time))
        nav("RESTORE") { restore() }
        nav("RENAME") { rename() }
        danger("DELETE") { delete() }
        action("BACK") { back() }
    }

    fun confirmRestore(title: String, restore: PageNav.() -> Unit) =
        SlotPage.question("save-backup-restore", "RESTORE BACKUP") {
            body(SaveUiText.restoreQuestion(title))
            action("CANCEL", key = KEY_CANCEL) { back() }
            danger("RESTORE") { restore() }
        }

    fun confirmDelete(title: String, delete: PageNav.() -> Unit) =
        SlotPage.question("save-backup-delete", "DELETE BACKUP") {
            body(SaveUiText.deleteQuestion(title))
            action("CANCEL", key = KEY_CANCEL) { back() }
            danger("DELETE") { delete() }
        }

    fun rename(name: () -> String, setName: (String) -> Unit, save: PageNav.() -> Unit) =
        SlotPage.question("save-backup-rename", "RENAME BACKUP") {
            text("NAME", name, hint = "Backup name", set = setName)
            action("SAVE NAME") { save() }
            action("CANCEL", key = KEY_CANCEL) { back() }
        }

    // --- Launch and the saves folder ------------------------------------------------------------

    /** Asked before a game with no save starts; USE IT first, as it always was: there is nothing to overwrite. */
    fun noSaveFound(title: String, from: String, use: () -> Unit, without: () -> Unit) =
        SlotPage.question("save-launch-restore", "NO SAVE FOUND") {
            body(SaveUiText.noSaveFound(title, from))
            action("USE IT") { use() }
            action("START WITHOUT") { without() }
        }

    fun siblingIntro(message: String, choose: PageNav.() -> Unit) =
        SlotPage.question("save-sibling", "SAVES NEXT TO MY GAMES") {
            body(message)
            action("CHOOSE FOLDER") { choose() }
            action("CANCEL", key = KEY_CANCEL) { close() }
        }

    /** [replaces]: some file in the folder would be replaced (after a backup), so the cursor starts on CANCEL. */
    fun siblingConfirm(message: String, empty: Boolean, replaces: Boolean, use: PageNav.() -> Unit) =
        SlotPage.question("save-sibling-plan", "SAVES NEXT TO MY GAMES") {
            body(message)
            action(if (empty) "USE THIS FOLDER" else "USE IT AND COPY", key = "use") { use() }
            action("CANCEL", key = KEY_CANCEL) { close() }
            if (replaces) start(KEY_CANCEL)
        }
}
