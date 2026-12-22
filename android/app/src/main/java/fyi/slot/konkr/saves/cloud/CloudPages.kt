package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.cloud.android.CloudNotices
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import fyi.slot.konkr.ui.PageKey
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage

/**
 * The Cloud Saves pages (docs/menu-unify/SPEC.md, package K3c): rows, order, words and the row each starts on.
 * Pure, so CloudPagesTest reads them; CloudUi and CloudStatesUi supply the state and what the rows do.
 *
 * Save-critical: CHOOSE A SAVE, CHOOSE A SAVE STATE, KEEP BOTH, their confirmations and the launch questions have
 * the titles, texts, rows and order of the dialogs they replace; CloudPagesTest holds them as literals. The two card
 * pages open on this device's card (Andrew, 2026-12-21), the others on the row they always did.
 * The other confirmations start on the row that changes nothing.
 *
 * No row here closes or replaces its page by itself except the ones that only go back: what a row starts must first
 * put another page up (or close), so that a second A can't start it twice.
 */
internal object CloudPages {
    const val MAIN = "cloud-saves"

    // --- Cloud Saves ---------------------------------------------------------------------------------

    /** What the Cloud Saves page shows; made from memory at every build. */
    class MainView(
        /** The save index is still being read: nothing can be chosen yet. */
        val loading: Boolean,
        val note: String,
        val server: String,
        val lastSync: String,
        /** Short forms; Help has the sentences. */
        val warnings: List<String>,
        /** Everything there is to say about the state of the sync. */
        val details: String,
        val syncing: Boolean,
        val choices: Int,
        /** An answer is being applied: the list of questions is about to change. */
        val applying: Boolean,
    )

    interface MainActions {
        fun sync()
        fun cancel()
        fun test()
        fun account()
        fun options()
        fun choose()
    }

    fun main(view: () -> MainView, act: MainActions) = SlotPage.menu(MAIN, CloudUiText.TITLE) {
        val v = view()
        note(v.note)
        help(v.details)
        if (v.loading) {
            busy("READING YOUR SAVES")
            return@menu
        }
        info("SERVER", v.server)
        info("LAST SYNC", v.lastSync)
        if (v.warnings.size == 1) info("WARNING", v.warnings[0])
        else if (v.warnings.size > 1) info("WARNINGS", "${v.warnings.size}, see Help")
        // The row stays, so the cursor does too, and does nothing meanwhile. Cancel is on X, as on the progress pages:
        // a second A on SYNC NOW must not stop the sync the first one started.
        if (v.applying) {
            // Nothing to cancel here: it would stop the answer half-way (review finding 11).
            busy("APPLYING YOUR CHOICE")
            action("SYNC NOW", value = "Waiting", key = "sync", note = CloudUiText.APPLYING_NOTE) {}
        } else if (v.syncing) {
            busy("SYNCING CLOUD SAVES")
            action("SYNC NOW", value = "Running", key = "sync", note = CloudUiText.RUNNING_NOTE) {}
            legend(PageKey.X, "Cancel Sync") { act.cancel() }
        } else {
            action("SYNC NOW", key = "sync") { act.sync() }
        }
        nav("TEST CONNECTION") { act.test() }
        nav("SERVER AND LOGIN") { act.account() }
        nav("OPTIONS") { act.options() }
        if (v.choices > 0) nav("CHOOSE SAVES", count = v.choices, enabled = !v.applying) { act.choose() }
    }

    // --- Server and Login ----------------------------------------------------------------------------

    /** What is typed so far; nothing is stored before SAVE. The stored password is never in here. */
    class AccountForm(var url: String, var user: String, var device: String, val hadPassword: Boolean) {
        var password: String = ""
        var problem: String? = null

        /** Why it can't be saved over the account in use, in one note; null when it can. */
        fun check(oldUrl: String, oldUser: String): String? {
            val url = url.trim()
            val user = user.trim()
            return CloudUiText.urlProblemShort(url) ?: when {
                user.isEmpty() -> "Enter the user."
                // A new server or user never inherits the saved password.
                password.isEmpty() && CloudUiText.mustRetypePassword(oldUrl, oldUser, url, user) -> CloudUiText.RETYPE_PASSWORD
                else -> null
            }
        }
    }

    /** A question, not a menu: a form starts at its first field every time, never on SAVE. */
    fun account(form: AccountForm, defaultDevice: String, save: () -> Unit) =
        SlotPage.question("cloud-account", "SERVER AND LOGIN") {
            fun set(change: () -> Unit) { form.problem = null; change() }
            note("Use https:// only. Nothing changes before Save.")
            problem(form.problem)
            help("Use https:// only. ${CloudUiText.HTTPS_HELP}")
            text("SERVER ADDRESS", { form.url }, hint = "https://pc.tailnet.ts.net/") { set { form.url = it.trim() } }
            text("USER", { form.user }, hint = "User name on the save server") { set { form.user = it.trim() } }
            val keep = "Leave empty to keep the saved one"
            text("PASSWORD", { form.password }, secret = true, hint = if (form.hadPassword) keep else "Password",
                note = if (form.hadPassword && form.password.isEmpty()) "$keep." else null) { set { form.password = it } }
            text("DEVICE NAME", { form.device }, hint = defaultDevice.ifBlank { "This device" }) { set { form.device = it.trim() } }
            action("SAVE") { save() }
            action("CANCEL") { back() }
        }

    // --- Options -------------------------------------------------------------------------------------

    /** [undo]: the game whose last cloud state can be undone, or null. */
    fun options(prefs: CloudPrefs, states: () -> Boolean, setStates: (Boolean) -> Unit, undo: () -> String?,
                undoLast: () -> Unit) = SlotPage.menu("cloud-options", "CLOUD SAVE OPTIONS") {
        help(CloudUiText.OPTIONS_HELP)
        val modes = SyncMode.values()
        choice("SYNC MODE", modes.map { it.name }, { prefs.mode.ordinal }, note = CloudUiText.modeNote(prefs.mode)) {
            prefs.mode = modes[it]
        }
        toggle("WAIT FOR CLOUD CHECK", { prefs.waitBeforeLaunch }, note = CloudUiText.waitNote(prefs.waitBeforeLaunch)) {
            prefs.waitBeforeLaunch = it
        }
        choice("LAUNCH CHECK WAIT", LaunchBudget.CHOICES.map { LaunchBudget.text(it) },
            { LaunchBudget.CHOICES.indexOf(prefs.launchBudgetMs) }, note = CloudUiText.BUDGET_NOTE) {
            prefs.launchBudgetMs = LaunchBudget.CHOICES[it]
        }
        choice("SYNC TIMEOUT", SyncTimeouts.CHOICES.map { SyncTimeouts.text(it) },
            { SyncTimeouts.CHOICES.indexOf(prefs.syncTimeoutMs) }, note = CloudUiText.timeoutNote(prefs.syncTimeoutMs)) {
            prefs.syncTimeoutMs = SyncTimeouts.CHOICES[it]
        }
        toggle("SYNC SAVE STATES", states, note = CloudUiText.statesNote(states()), set = setStates)
        undo()?.let { game ->
            action("UNDO CLOUD STATE", value = game, note = CloudUiText.UNDO_NOTE) { undoLast() }
        }
    }

    // --- shared small pages --------------------------------------------------------------------------

    /**
     * Work somebody waits for: a pulsing line. B leaves (the work goes on), X cancels where [cancel] is given: not a
     * row, so that the press that started the work can't also stop it. [cancelWord] is its word in the legend.
     */
    fun progress(title: String, label: String, id: String = "cloud-progress", cancel: (() -> Unit)? = null, note: String = "",
                 cancelWord: String = "Cancel Sync") =
        SlotPage.question(id, title) {
            note(note)
            busy(label)
            if (cancel != null) legend(PageKey.X, cancelWord) { cancel() }
        }

    /**
     * While an answer to a save question ([id]: that question's) is applied. No X: cancelling would stop it between
     * the server and this device. B leaves and it goes on; the Sync Timeout still ends one that hangs.
     */
    fun applying(title: String, id: String) =
        progress(title, "APPLYING YOUR CHOICE", id = id, note = "It goes on if you leave this page.")

    /** Something to read; B goes back. */
    fun message(title: String, text: String) = SlotPage.question("cloud-message", title) { body(text) }

    fun firstSync(plan: String, sync: () -> Unit) = SlotPage.question("cloud-first-sync", "FIRST CLOUD SYNC") {
        body(plan)
        action("SYNC") { sync() }
        action("NOT NOW") { back() }
        start("NOT NOW")
    }

    // --- the report of a sync the player started --------------------------------------------------------

    /**
     * [text]: what the counts don't say. [replaced]: games whose save here was downloaded over, one RESTORE PREVIOUS
     * each. OK and B both run [next].
     */
    fun report(rows: List<Pair<String, String>>, text: String, replaced: List<LibraryGame>,
               restore: (LibraryGame) -> Unit, next: PageNav.() -> Unit) = SlotPage.question("cloud-report", "SYNC REPORT") {
        body(text)
        for ((label, value) in rows) info(label, value)
        for (game in replaced) action(CloudUiText.RESTORE_PREVIOUS, value = game.title, key = "restore:" + gameId(game)) { restore(game) }
        action("OK") { next() }
        start("OK")
        onBack { next() }
    }

    /** RESTORE PREVIOUS: one shape with the other restores, the safe row first. */
    fun restorePrevious(question: String, restore: () -> Unit) =
        SlotPage.question("cloud-restore-previous", CloudUiText.RESTORE_PREVIOUS) {
            body(question)
            action("CANCEL") { back() }
            danger("RESTORE") { restore() }
        }

    // --- CHOOSE A SAVE (no wording or order change; opens on this device's card) ----------------------------------------------

    /** What arrives after the page is up. */
    class Cards {
        var device: Any? = null
        var cloud: Any? = null
        /** Who uploaded the cloud copy. */
        var cloudDevice: String? = null
    }

    fun conflictId(c: CloudConflict) = "cloud-conflict:" + c.key.path

    interface ConflictActions {
        /** A card was chosen: ask once more. */
        fun card(cloud: Boolean)
        fun resolve(resolution: Resolution)
        fun keepBoth()
        fun restorePrevious()
    }

    fun conflict(c: CloudConflict, deviceName: String, cards: Cards, time: (Long) -> String, act: ConflictActions) =
        SlotPage.question(conflictId(c), "CHOOSE A SAVE") {
            val (device, cloud) = CloudUiText.conflictCards(c, deviceName, cards.cloudDevice, time)
            body(CloudUiText.conflictHeadline(c))
            card(device, cards.device, key = "card-device") { act.card(cloud = false) }
            card(cloud, cards.cloud, key = "card-cloud", enabled = !c.remoteMissing) { act.card(cloud = true) }
            if (!c.remoteMissing) action("KEEP CLOUD") { act.resolve(Resolution.KeepCloud) }
            action("KEEP THIS DEVICE") { act.resolve(Resolution.KeepDevice) }
            if (!c.remoteMissing) action("KEEP BOTH") { act.keepBoth() }
            action(CloudUiText.RESTORE_PREVIOUS) { act.restorePrevious() }
            action("LATER") { back() }
            // U10: with no cloud copy the safe first choice is LATER, not an upload. Else this device's card, which
            // asks once more (Andrew, 2026-12-21; the dialog opened on KEEP CLOUD, which answers at once).
            start(if (c.remoteMissing) "LATER" else "card-device")
        }

    fun confirmCard(c: CloudConflict, cloud: Boolean, resolve: (Resolution) -> Unit) =
        SlotPage.question("cloud-conflict-confirm", "CHOOSE A SAVE") {
            body(CloudUiText.cardConfirm(c, cloud))
            if (cloud) action("USE THE CLOUD COPY") { resolve(Resolution.KeepCloud) }
            else action("KEEP THIS DEVICE'S COPY") { resolve(Resolution.KeepDevice) }
            action("BACK") { back() }
        }

    fun keepBoth(c: CloudConflict, resolve: (Resolution) -> Unit) = SlotPage.question("cloud-keep-both", "KEEP BOTH") {
        body(CloudUiText.keepBothQuestion(c.game.title))
        action("USE THE CLOUD COPY") { resolve(Resolution.KeepBoth(Side.CLOUD)) }
        action("USE THIS DEVICE'S COPY") { resolve(Resolution.KeepBoth(Side.DEVICE)) }
        action("BACK") { back() }
    }

    // --- CHOOSE A SAVE STATE (no wording or order change; opens on this device's card) ------------------------------------------

    fun stateId(q: StateIndex.Question) = "cloud-state:${q.core}/${q.stem}"

    fun stateQuestion(title: String, q: StateIndex.Question, deviceName: String, cards: Cards, time: (Long) -> String,
                      choose: (keepCloud: Boolean) -> Unit, resolve: (keepCloud: Boolean) -> Unit, later: () -> Unit) =
        SlotPage.question(stateId(q), "CHOOSE A SAVE STATE") {
            val (device, cloud) = CloudUiText.stateQuestionCards(q, deviceName, time)
            body(CloudUiText.stateQuestionHeadline(title))
            card(device, cards.device, key = "card-device") { choose(false) }
            card(cloud, cards.cloud, key = "card-cloud") { choose(true) }
            action("KEEP CLOUD") { resolve(true) }
            action("KEEP THIS DEVICE") { resolve(false) }
            action("LATER") { later() }
            start("card-device")
        }

    fun confirmState(title: String, keepCloud: Boolean, resolve: () -> Unit) =
        SlotPage.question("cloud-state-confirm", "CHOOSE A SAVE STATE") {
            body(CloudUiText.stateCardConfirm(title, keepCloud))
            action(if (keepCloud) "USE THE CLOUD STATE" else "KEEP THIS DEVICE'S STATE") { resolve() }
            action("BACK") { back() }
        }

    // --- questions a launch waits for (SlotAsk; no wording, order or default change) ---------------------------

    /** [yes] is the first row; B and no answer are the caller's `none`. */
    fun launch(id: String, title: String, text: String, yes: String, no: String, answer: (Boolean) -> Unit) =
        SlotPage.question(id, title) {
            body(text)
            action(yes) { answer(true) }
            action(no) { answer(false) }
        }

    fun yourSyncedSave(game: String, copy: String, answer: (Boolean) -> Unit) = launch(
        "cloud-launch-synced", "YOUR SYNCED SAVE",
        "No save for $game on this device. The cloud has the save you synced ($copy): " +
            "use it? (slot.'s own older copy is offered next if you say no.)",
        "USE CLOUD SAVE", "NOT THIS ONE", answer,
    )

    fun noSaveFound(game: String, copy: String, answer: (Boolean) -> Unit) = launch(
        "cloud-launch-missing", "NO SAVE FOUND", "No save for $game on this device. Use the $copy?",
        "USE IT", "START WITHOUT", answer,
    )

    fun cloudSaveChanged(game: String, copy: String, answer: (Boolean) -> Unit) = launch(
        "cloud-launch-changed", "CLOUD SAVE CHANGED",
        "The cloud save for $game changed on another device ($copy); this device's did not. " +
            "Use the cloud one? This device's save is backed up first.",
        "USE CLOUD SAVE", "KEEP THIS DEVICE'S", answer,
    )

    fun newerState(game: String, device: String, size: String, answer: (Boolean) -> Unit) = launch(
        "cloud-launch-state", "NEWER SAVE STATE",
        "The cloud has a newer save state${if (device.isNotEmpty()) " from $device" else ""} for $game ($size), " +
            "taken with the save this device has. Resume from it? This device's state is kept and can be put back.",
        "USE CLOUD STATE", "KEEP THIS DEVICE'S", answer,
    )

    /** After an eject, on its own: it can come up under a press meant for the shelf, so it starts on NOT NOW. */
    fun putBackState(game: String, putBack: () -> Unit) = SlotPage.question("cloud-put-back-state", "PUT BACK THE PREVIOUS STATE?") {
        body("The cloud save state for $game didn't load on this device, so the game started " +
            "from its save. Put this device's previous save state back? The next launch then " +
            "resumes from that older moment; the state you just made is kept as a backup.")
        action("PUT IT BACK") { close(); putBack() }
        action("NOT NOW") { close() }
        start("NOT NOW")
    }

    // --- Save Backups: SYNC THIS GAME, CLOUD COPIES, RESTORE AUTOSAVE ------------------------------------------

    fun gameId(game: LibraryGame) = "${game.core}/${game.saveStem}"

    fun syncPaused(title: String, sync: () -> Unit) = SlotPage.question("cloud-sync-paused", "SYNC THIS GAME") {
        body(CloudUiText.syncPausedQuestion(title))
        action("SYNC ONCE") { sync() }
        action("CANCEL") { back() }
        start("CANCEL")
    }

    /** [lists] is null until the server answered. */
    class Copies(val game: LibraryGame) {
        class Lists(val current: SaveCopy?, val versions: List<SaveCopy>, /** Those not listed too. */ val versionCount: Int, val states: List<StateCopy>,
                    /** Size and time of the save on this device. */
                    val here: Pair<Long, Long>?)

        var lists: Lists? = null
        /** By the copy's path. */
        val pictures = HashMap<String, Any>()
    }

    fun copiesId(game: LibraryGame) = "cloud-copies:" + gameId(game)

    /** [pulling]: a copy is being pulled; none can be chosen until it is done. */
    fun copies(state: Copies, deviceName: String, time: (Long) -> String, pulling: () -> Boolean, cancel: () -> Unit,
               pull: (SaveCopy) -> Unit, pullState: (StateCopy) -> Unit) =
        SlotPage.menu(copiesId(state.game), "CLOUD COPIES") {
            val lists = state.lists
            if (lists == null) {
                busy("LOOKING AT THE CLOUD COPIES")
                legend(PageKey.X, "Cancel") { cancel() }
                return@menu
            }
            val free = !pulling()
            body(CloudUiText.copiesHeadline(state.game.title, lists.versionCount, lists.states.size))
            card(CloudUiText.copyCardHere(deviceName, lists.here, time), key = "here")
            for (c in listOfNotNull(lists.current) + lists.versions)
                card(CloudUiText.copyCard(c, time), state.pictures[c.path], key = c.path, enabled = free) { pull(c) }
            for (s in lists.states)
                card(CloudUiText.stateCard(s, time), state.pictures[s.path], key = s.path, enabled = free) { pullState(s) }
        }

    /** [reasons]: what the guards found; empty the first time it is asked. */
    fun pullSave(title: String, copy: SaveCopy, reasons: List<ConflictReason>, time: (Long) -> String, pull: () -> Unit) =
        SlotPage.question("cloud-pull-save", "PULL THIS SAVE") {
            body((if (reasons.isEmpty()) "" else CloudUiText.pullGuardText(reasons) + " ") + CloudUiText.pullCopyQuestion(title, copy, time))
            action(if (reasons.isEmpty()) "PULL" else "PULL ANYWAY") { pull() }
            action("BACK") { back() }
            start("BACK")
        }

    fun pullState(title: String, copy: StateCopy, unknownRom: Boolean, pull: () -> Unit) =
        SlotPage.question("cloud-pull-state", "PULL THIS STATE") {
            body(if (unknownRom) CloudUiText.UNKNOWN_ROM_QUESTION else CloudUiText.pullStateQuestion(title, copy))
            action(if (unknownRom) "PULL ANYWAY" else "PUT IN A STATE SLOT") { pull() }
            action("BACK") { back() }
            start("BACK")
        }

    class Autosaves(val game: LibraryGame, val playing: Boolean) {
        /** Newest first; null until they are read. */
        var list: List<AutosaveBackups.Entry>? = null
    }

    fun autosaves(state: Autosaves, time: (Long) -> String, choose: (AutosaveBackups.Entry) -> Unit) =
        SlotPage.menu("cloud-autosaves:" + gameId(state.game), "RESTORE AUTOSAVE") {
            val list = state.list
            if (list == null) {
                busy("READING THE BACKUPS")
                return@menu
            }
            body(CloudUiText.autosaveHelp(state.game.title, list.size, state.playing))
            for (e in list) action(time(e.madeMs), value = CloudUiText.autosaveValue(e.origin, e.size), key = e.file.name,
                note = CloudUiText.autosaveNote(e.why, e.picture != null)) { choose(e) }
        }

    fun confirmAutosave(question: String, restore: () -> Unit) =
        SlotPage.question("cloud-restore-autosave", "RESTORE AUTOSAVE") {
            body(question)
            action("CANCEL") { back() }
            danger("RESTORE") { restore() }
        }

    // --- the report's rows and text (pure) ---------------------------------------------------------------------

    /** Counts of a sync the player started. [choices]: save and state questions open now. */
    fun reportRows(report: SyncReport, states: StateReport?, choices: Int): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>()
        rows.add("SAVES" to CloudNotices.moved(report.pushed.size, report.pulled.size))
        if (states != null) {
            rows.add("SAVE STATES" to CloudNotices.moved(states.pushed.size + states.manualPushed.size,
                states.pulled.size + states.manualPulled.size))
        }
        fun count(label: String, n: Int) { if (n > 0) rows.add(label to n.toString()) }
        count("TO CHOOSE", choices)
        count("FAILED", report.errors.size + (states?.errors?.size ?: 0) + (states?.problems ?: 0))
        count("LEFT ALONE", report.skipped.size + (states?.skipped?.size ?: 0))
        count("WAITING", states?.waiting?.size ?: 0)
        count("PAUSED GAMES", (report.paused + states?.paused.orEmpty()).distinct().size)
        return rows
    }

    /** What the counts don't say, whole; "" when there is nothing. [clock] is the clock warning. */
    fun reportText(report: SyncReport, states: StateReport?, replaced: List<LibraryGame>, shown: Int, clock: String): String {
        val parts = ArrayList<String>()
        report.stopped?.let {
            parts.add(SyncTimeouts.stoppedText(it, report.timeoutMs, report.pushed.size + report.pulled.size + report.recorded.size, report.left))
        }
        if (report.stopped == null) states?.stopped?.let {
            parts.add("Save states ${if (it == CancelToken.Reason.TIMED_OUT) "timed out" else "cancelled"}, ${states.left} left: press SYNC NOW to continue.")
        }
        if (replaced.isNotEmpty()) {
            val more = replaced.size - shown
            parts.add("Downloaded over the save on this device: " + replaced.take(shown).joinToString(", ") { it.title } +
                (if (more > 0) " and $more more" else "") +
                ". Each one's previous save is in its Save Backups; RESTORE PREVIOUS puts it back.")
        }
        fun some(lines: List<String>) {
            parts.addAll(lines.take(REPORT_LINES))
            if (lines.size > REPORT_LINES) parts.add("... and ${lines.size - REPORT_LINES} more.")
        }
        some(report.notices)
        some((report.errors + states?.errors.orEmpty()).map { "Failed: $it" })
        if (clock.isNotEmpty()) parts.add(clock)
        return parts.joinToString("\n")
    }

    private const val REPORT_LINES = 5
}
