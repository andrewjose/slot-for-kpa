package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.cloud.android.CloudNotices
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import fyi.slot.konkr.saves.cloud.android.MissingAnswer
import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.PageKey
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageBuilder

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
        /** What happens now, one line ([CloudNow]); "" while no server is set. */
        val now: String = "",
        /** Everything that waits for the player, [choices] included. */
        val waiting: Int = 0,
        /** Why the server can't be reached, while it can't. */
        val unreachable: ReachCause? = null,
        /** Save states left as they are; Help names them. */
        val statesLeft: Int = 0,
        /** What did not sync and will not by itself ([ProblemLedger.visible]). */
        val problems: Int = 0,
    )

    interface MainActions {
        fun sync()
        fun cancel()
        fun test()
        fun account()
        fun options()
        fun choose()
        fun waiting()
        fun problems() {}
        /** T3: another try now. */
        fun retry()
        fun openTailscale()
    }

    fun main(view: () -> MainView, act: MainActions) = SlotPage.menu(MAIN, CloudUiText.TITLE) {
        val v = view()
        note(v.note)
        help(v.details + "\nSync Now in the menu also checks ROMs.")
        if (v.loading) {
            busy("READING YOUR SAVES")
            return@menu
        }
        if (v.now.isNotEmpty()) info("NOW", v.now)
        info("SERVER", v.server)
        info("LAST SYNC", v.lastSync)
        if (v.warnings.size == 1) info("WARNING", v.warnings[0])
        else if (v.warnings.size > 1) info("WARNINGS", "${v.warnings.size}, see Help")
        if (v.statesLeft > 0) info("STATES LEFT ALONE", "${v.statesLeft}, see Help")
        // The row stays, so the cursor does too, and does nothing meanwhile. Cancel is on X, as on the progress pages:
        // a second A on SYNC NOW must not stop the sync the first one started.
        if (v.unreachable != null && !v.applying && !v.syncing) {
            action("TRY AGAIN", key = "retry", note = Reach.sentence(v.unreachable)) { act.retry() }
            if (v.unreachable == ReachCause.TAILSCALE_DOWN) action("OPEN TAILSCALE", key = "tailscale", note = Reach.sentence(v.unreachable)) { act.openTailscale() }
        }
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
        if (v.waiting > 0) nav("WAITING FOR YOU", count = v.waiting, enabled = !v.applying) { act.waiting() }
        if (v.problems > 0) nav("DIDN'T SYNC", count = v.problems) { act.problems() }
    }

    fun problems(items: () -> List<Problem>, open: (Problem) -> Unit) = SlotPage.menu("cloud-problems", "DIDN'T SYNC") {
        val list = items()
        if (list.isEmpty()) note("Nothing is left unsynced.")
        for (p in list) nav(CloudNotices.fit(p.item, line = PageContent.LABEL_CHARS), key = p.key, note = p.why) { open(p) }
    }

    fun problem(p: Problem, text: (String) -> String) = SlotPage.question("cloud-problem", "DIDN'T SYNC") {
        body(text("${p.item}: ${p.why}"))
        action("BACK") { back() }
    }

    // --- WAITING FOR YOU (T6) ------------------------------------------------------------------------

    enum class WaitAction(val row: String) {
        CHOOSE("CHOOSE A SAVE"), COPIES("CLOUD COPIES"), GET_ANYWAY("GET IT ANYWAY"), SYNC("SYNC THIS GAME")
    }

    /** What an entry is about, why it waits, and what can be done about it (null: nothing in slot). */
    class WaitText(val kind: String, val why: String, val action: WaitAction?)

    fun waitText(item: WaitItem): WaitText = when (item) {
        is WaitItem.SaveQuestion -> WaitText("Save", "The save has two versions: choose which one to keep.", WaitAction.CHOOSE)
        is WaitItem.StateQuestion -> WaitText("Save state", "Two devices played on: choose the moment to keep.", WaitAction.CHOOSE)
        is WaitItem.Held -> WaitText("Save", "A save is in the cloud and none is here. slot asks when you start the game.", WaitAction.COPIES)
        is WaitItem.Uncopied -> WaitText("Save", "The newest save isn't in your save folder yet. Play and eject once more.", null)
        is WaitItem.Stuck -> WaitText(if (item.state) "Save state" else "Save", "It could not be sent. Sync This Game says why.", WaitAction.SYNC)
        is WaitItem.Gone -> WaitText(if (item.state) "Save state" else "Save", "Not sent: no game on the shelf uses it now (${item.id.core}).", null)
        is WaitItem.Need -> when (item.need.kind) {
            StateNeedKind.HELD -> WaitText("Save state", "It is not sent before its save is in sync.", WaitAction.SYNC)
            StateNeedKind.TOO_BIG -> WaitText("Save state", "The state made at the eject is too big to sync.", null)
            StateNeedKind.TINY -> WaitText("Save state", "One of the two states is unusually small, so neither replaced the other.", WaitAction.COPIES)
            StateNeedKind.OTHER_ROM -> WaitText("Save state", "The cloud's was made with another version of this ROM.", WaitAction.COPIES)
            StateNeedKind.MANUAL_GAME_CAP -> WaitText("Polaroids", "This game's room on the server is full: new ones aren't sent.", null)
            StateNeedKind.MANUAL_TOO_BIG -> WaitText("Polaroid", "It is too big to sync.", null)
            StateNeedKind.MANUAL_NO_SLOT -> WaitText("Polaroid", "One from another device finds no free slot here.", null)
            StateNeedKind.MANUAL_ROM -> WaitText("Polaroid", "One from another device may belong to another version of this ROM.", WaitAction.GET_ANYWAY)
            StateNeedKind.CLOCK_OFF -> WaitText("Clock", "This device's clock is off, so states aren't taken. Set the time in Android.", null)
        }
    }

    fun waitKey(item: WaitItem): String = when (item) {
        is WaitItem.Need -> "need:${item.need.kind.code}:${gameId(item.game)}:${item.need.sha}"
        is WaitItem.Stuck -> "stuck:${item.state}:${gameId(item.game)}"
        is WaitItem.Gone -> "gone:${item.state}:${item.id.core}/${item.id.stem}"
        else -> "${item.javaClass.simpleName}:${gameId(item.game)}"
    }

    /** [items] is read at every build: what was settled is gone when the player comes back to the list. */
    fun waiting(items: () -> List<WaitItem>, open: (WaitItem) -> Unit) = SlotPage.menu("cloud-waiting", "WAITING FOR YOU") {
        val list = items()
        if (list.isEmpty()) note("Nothing is waiting any more.")
        for (item in list) {
            val t = waitText(item)
            nav(CloudNotices.fit(item.game.title, line = PageContent.LABEL_CHARS), value = t.kind, key = waitKey(item), note = t.why) { open(item) }
        }
    }

    /** One entry: the whole reason, its one action, and LEAVE IT where there is no question to answer. */
    fun waitItem(item: WaitItem, act: (WaitAction) -> Unit, leave: (StateNeed) -> Unit, leaveGone: (WaitItem.Gone) -> Unit = {}) =
        SlotPage.question("cloud-waiting-item", "WAITING FOR YOU") {
            val t = waitText(item)
            val detail = (item as? WaitItem.Need)?.need?.detail.orEmpty()
            body("${item.game.title}: ${t.why}" + (if (detail.isEmpty()) "" else " ($detail)") + if (item is WaitItem.Gone)
                " It is safe on this device. Choose that core again, or put the ROM back, and slot sends it." else "")
            t.action?.let { action(it.row) { act(it) } }
            (item as? WaitItem.Need)?.let {
                action("LEAVE IT", note = "It stops waiting for you. A newer one counts again.") { leave(it.need) }
            }
            (item as? WaitItem.Gone)?.let {
                action("LEAVE IT", note = "It stays on this device. Playing it again counts again.") { leaveGone(it) }
            }
            action("BACK") { back() }
        }

    // --- KEEP SAVES IN SYNC? (T2) ----------------------------------------------------------------------

    /** Either row is final; B asks again at the next start. */
    fun keepInSync(answer: (automatic: Boolean) -> Unit) = SlotPage.question("cloud-keep-in-sync", "KEEP SAVES IN SYNC?") {
        body("slot can get your newest saves whenever it starts or comes back, and upload them when you eject. " +
            "A save that changed on two devices still asks you first. Now it syncs only when you press Sync Now.")
        action("SYNC AUTOMATICALLY") { answer(true) }
        action("KEEP MANUAL") { answer(false) }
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
                modeChanged: () -> Unit = {}, undoLast: () -> Unit) = SlotPage.menu("cloud-options", "CLOUD SAVE OPTIONS") {
        help(CloudUiText.OPTIONS_HELP)
        val modes = SyncMode.values()
        choice("SYNC MODE", modes.map { it.name }, { prefs.mode.ordinal }, note = CloudUiText.modeNote(prefs.mode)) {
            prefs.mode = modes[it]
            prefs.autoAsked = true // chosen by hand: KEEP SAVES IN SYNC? has its answer
            modeChanged()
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
        toggle("START TAILSCALE", { prefs.startTailscale }, note = CloudUiText.tailscaleNote(prefs.startTailscale)) {
            prefs.startTailscale = it
        }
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

    /**
     * [list] without the questions after [index] that are closed by now ([open]: the ones still waiting): an answer about
     * a save can count for its clock too.
     */
    fun stillOpen(list: List<CloudConflict>, index: Int, open: List<CloudConflict>): List<CloudConflict> {
        val ids = open.mapTo(HashSet()) { conflictId(it) }
        return list.filterIndexed { i, c -> i <= index || conflictId(c) in ids }
    }

    /** H6: the question of [c] as long as the cloud's copy stays the same. */
    fun twoSavesId(c: CloudConflict) = c.key.path + "|" + (c.remoteSha ?: c.remoteEtag.orEmpty())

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

    fun confirmState(title: String, keepCloud: Boolean, sent: Boolean = true, resolve: () -> Unit) =
        SlotPage.question("cloud-state-confirm", "CHOOSE A SAVE STATE") {
            body(CloudUiText.stateCardConfirm(title, keepCloud, sent))
            action(if (keepCloud) "USE THE CLOUD STATE" else "KEEP THIS DEVICE'S STATE") { resolve() }
            action("BACK") { back() }
        }

    // --- round B: one manual slot, changed here and on another device (the same title and cards) ------------------

    fun slotId(q: SlotQuestion) = "cloud-slot:" + gameId(q.game) + ":" + q.slot

    /** KEEP BOTH only with a place free on both sides. B and LATER change nothing. */
    fun slotQuestion(q: SlotQuestion, deviceName: String, cards: Cards, time: (Long) -> String,
                     choose: (keepCloud: Boolean) -> Unit, resolve: (SlotChoice) -> Unit) =
        SlotPage.question(slotId(q), "CHOOSE A SAVE STATE") {
            val (device, cloud) = CloudUiText.slotQuestionCards(q, deviceName, time)
            body(CloudUiText.slotQuestionHeadline(q.game.title))
            card(device, cards.device, key = "card-device") { choose(false) }
            card(cloud, cards.cloud, key = "card-cloud") { choose(true) }
            action("KEEP CLOUD") { resolve(SlotChoice.KEEP_CLOUD) }
            action("KEEP THIS DEVICE") { resolve(SlotChoice.KEEP_DEVICE) }
            if (q.freeSlot != null) action("KEEP BOTH", note = CloudUiText.KEEP_BOTH_STATES) { resolve(SlotChoice.KEEP_BOTH) }
            action("LATER") { resolve(SlotChoice.LATER) }
            start("card-device")
        }

    fun confirmSlot(title: String, keepCloud: Boolean, resolve: () -> Unit) =
        SlotPage.question("cloud-slot-confirm", "CHOOSE A SAVE STATE") {
            body(CloudUiText.slotCardConfirm(title, keepCloud))
            action(if (keepCloud) "USE THE CLOUD STATE" else "KEEP THIS DEVICE'S STATE") { resolve() }
            action("BACK") { back() }
        }

    // --- questions a launch waits for (SlotAsk; no wording, order or default change) ---------------------------

    /** [yes] is the first row; B and no answer are the caller's `none`. */
    private fun <T> either(id: String, title: String, text: String, yes: String, ifYes: T, no: String, ifNo: T, answer: (T) -> Unit) =
        SlotPage.question(id, title) {
            body(text)
            action(yes) { answer(ifYes) }
            action(no) { answer(ifNo) }
        }

    fun launch(id: String, title: String, text: String, yes: String, no: String, answer: (Boolean) -> Unit) =
        either(id, title, text, yes, true, no, false, answer)

    /** For a game without a save here: B and no answer are [MissingAnswer.BACK], back to the shelf. */
    private fun missing(id: String, title: String, text: String, yes: String, no: String, answer: (MissingAnswer) -> Unit) =
        either(id, title, text, yes, MissingAnswer.USE, no, MissingAnswer.WITHOUT, answer)

    fun yourSyncedSave(game: String, copy: String, answer: (MissingAnswer) -> Unit) = missing(
        "cloud-launch-synced", "YOUR SYNCED SAVE",
        "No save for $game on this device. The cloud has the save you synced ($copy): " +
            "use it? (slot.'s own older copy is offered next if you say no.)",
        "USE CLOUD SAVE", "NOT THIS ONE", answer,
    )

    /** [playedOn]: this device has a save state made since; the cloud's save (and its state) take its place. */
    fun noSaveFound(game: String, copy: String, playedOn: Boolean = false, answer: (MissingAnswer) -> Unit) = missing(
        "cloud-launch-missing", "NO SAVE FOUND", "No save for $game on this device. Use the $copy?" +
            if (playedOn) " Your place here is kept in the autosave backups." else "",
        "USE IT", "START WITHOUT", answer,
    )

    /** The answers of the T3 and ST5 pages. */
    enum class LaunchAnswer { RETRY, START, USE, BACK, TAILSCALE }

    private fun SlotPageBuilder.tailscaleRow(show: Boolean, answer: (LaunchAnswer) -> Unit) {
        if (show) action("OPEN TAILSCALE") { answer(LaunchAnswer.TAILSCALE) }
    }

    /** T3: no save here, one in the cloud that can't be had now. [sentence] says why. */
    fun saveNotReached(game: String, sentence: String, tailscale: Boolean, answer: (LaunchAnswer) -> Unit) =
        SlotPage.question("cloud-launch-not-reached", "CLOUD SAVE NOT REACHED") {
            body("$sentence $game has a save in the cloud and none on this device. Starting now begins a new game. " +
                "Your cloud save stays, and slot asks before anything replaces it.")
            action("TRY AGAIN") { answer(LaunchAnswer.RETRY) }
            action("BACK") { answer(LaunchAnswer.BACK) }
            action("START NEW ANYWAY") { answer(LaunchAnswer.START) }
            tailscaleRow(tailscale, answer)
        }

    /** T3: a synced game whose save or state could not be compared with the cloud's. */
    fun notChecked(game: String, sentence: String, tailscale: Boolean, answer: (LaunchAnswer) -> Unit) =
        SlotPage.question("cloud-launch-not-checked", "CLOUD NOT CHECKED") {
            body("$sentence slot can't tell whether another device has a newer save or save state for $game. " +
                "If both changed, slot asks which to keep.")
            action("TRY AGAIN") { answer(LaunchAnswer.RETRY) }
            action("START ANYWAY") { answer(LaunchAnswer.START) }
            action("BACK") { answer(LaunchAnswer.BACK) }
            tailscaleRow(tailscale, answer)
        }

    /**
     * H6: the save has two versions and nobody chose yet. B and BACK go to the shelf, where CHOOSE SAVES has the
     * question; START plays this device's and leaves the question open. [oldCopy]: this device's may be an older one.
     */
    fun twoSaves(game: String, oldCopy: Boolean, answer: (LaunchAnswer) -> Unit) =
        SlotPage.question("cloud-launch-two-saves", "TWO VERSIONS OF THIS SAVE") {
            body((if (oldCopy) "The synced save of $game is missing on this device. Starting now plays this device's copy, which may be older. "
                else "The save of $game on this device and the one in the cloud are different. Starting now plays this device's. ") +
                "Both are kept until you choose. To choose first, go back: Library > Saves > Cloud Saves.")
            action("BACK") { answer(LaunchAnswer.BACK) }
            action("START WITH THIS DEVICE'S") { answer(LaunchAnswer.START) }
        }

    enum class ResumeAnswer { EJECT, KEEP }

    /**
     * S1: slot came back with [game] loaded, and another device played it on since. [time]: when, "" when that is not
     * known. The game is paused under it. Nothing is replaced before the player has chosen, here or after the eject.
     */
    fun movedOn(game: String, device: String?, time: String, answer: (ResumeAnswer) -> Unit) =
        SlotPage.question("cloud-resume-moved-on", "PLAYED ON ANOTHER DEVICE") {
            body("${device?.ifBlank { null } ?: "Another device"} played $game on since you left it here" +
                (if (time.isEmpty()) "" else " ($time)") + ". The game that is loaded is the older one. " +
                "If you eject, start it again to go on from the other one; this device's save goes to Save Backups. " +
                "If you keep playing, nothing is replaced, and slot. asks which one to keep after you eject.")
            action("EJECT AND USE THAT ONE") { answer(ResumeAnswer.EJECT) }
            action("KEEP PLAYING HERE") { answer(ResumeAnswer.KEEP) }
        }

    /** The sentence of [notChecked] when only the lock was held. */
    const val BUSY_SENTENCE = "slot is still syncing another game."

    /** Why the cloud was not checked. M8: a certificate problem by its own name. */
    fun uncheckedSentence(cause: ReachCause?, failure: DavFailure?): String = when {
        failure is DavFailure.Tls -> "The server's secure connection failed. Its certificate may have expired, or this device's date is wrong."
        cause != null -> Reach.sentence(cause)
        else -> BUSY_SENTENCE
    }

    private fun moment(device: String?, game: String, madeMs: Long, time: (Long) -> String): String =
        "${device?.ifBlank { null } ?: "Another device"} has a newer moment of $game" + if (madeMs > 0L) " (${time(madeMs)})" else ""

    /** ST5. [cause]: why it couldn't be downloaded, "" when that isn't known. */
    fun stateNotHere(page: StateLaunch.NotHere, cause: String, time: (Long) -> String, answer: (LaunchAnswer) -> Unit) =
        SlotPage.question("cloud-launch-state-missing", "SAVE STATE NOT HERE YET") {
            body(moment(page.device, page.game.title, page.madeMs, time) + ". " +
                if (page.why == StateLaunch.Missing.NOT_DOWNLOADED) "It couldn't be downloaded." + (if (cause.isEmpty()) "" else " $cause")
                else "It hasn't arrived on the server yet.")
            action("TRY AGAIN") { answer(LaunchAnswer.RETRY) }
            action("START WITHOUT IT") { answer(LaunchAnswer.START) }
            action("BACK") { answer(LaunchAnswer.BACK) }
        }

    /** ST5: USE is the other device's moment, START resumes this one's; the question then stays in Choose Saves. */
    fun twoStates(both: StateLaunch.Both, time: (Long) -> String, answer: (LaunchAnswer) -> Unit) =
        SlotPage.question("cloud-launch-two-states", "TWO SAVE STATES") {
            val m = both.offer.meta
            val device = m.device.ifBlank { "Another device" }
            fun at(ms: Long) = if (ms > 0L) time(ms) else "time unknown"
            body("You played ${both.offer.game.title} on this device and on ${m.device.ifBlank { "another one" }} since the last sync. " +
                "Which moment do you want to resume? The other one is kept." +
                (if (both.otherRom) " $device used another version of this ROM: its state may not load." else "") +
                if (both.tiny) " One of the two is unusually small." else "")
            action(CloudNotices.fit(device, prefix = "USE ", suffix = "'S", line = PageContent.LABEL_CHARS), value = at(m.madeMs), key = "use") { answer(LaunchAnswer.USE) }
            action("RESUME THIS ONE", value = at(both.localMadeMs)) { answer(LaunchAnswer.START) }
            action("BACK") { answer(LaunchAnswer.BACK) }
        }

    /** ST8: START is START FROM THE SAVE. */
    fun stateOfOtherRom(offer: StateOffer, time: (Long) -> String, answer: (LaunchAnswer) -> Unit) =
        SlotPage.question("cloud-launch-other-rom", "SAVE STATE FROM ANOTHER ROM VERSION") {
            body(moment(offer.meta.device, offer.game.title, offer.meta.madeMs, time) +
                ", made with another version of this ROM. It may not load, or behave oddly.")
            action("START FROM THE SAVE") { answer(LaunchAnswer.START) }
            action("TRY THE STATE") { answer(LaunchAnswer.USE) }
            action("BACK") { answer(LaunchAnswer.BACK) }
        }

    fun cloudSaveChanged(game: String, copy: String, answer: (Boolean) -> Unit) = launch(
        "cloud-launch-changed", "CLOUD SAVE CHANGED",
        "The cloud save for $game changed on another device ($copy); this device's did not. " +
            "Use the cloud one? This device's save is backed up first.",
        "USE CLOUD SAVE", "KEEP THIS DEVICE'S", answer,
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
        class Lists(val current: List<SaveCopy>, val versions: List<SaveCopy>, /** Those not listed too. */ val versionCount: Int, val states: List<StateCopy>,
                    /** Size and time of the save on this device. */
                    val here: Pair<Long, Long>?,
                    /** Round B: which slot holds what; null = [states] are all shown as other states. */
                    val table: SlotTable? = null)

        var lists: Lists? = null
        /** By the copy's path. */
        val pictures = HashMap<String, Any>()
    }

    fun copiesId(game: LibraryGame) = "cloud-copies:" + gameId(game)

    /** [pulling]: a copy is being pulled; none can be chosen until it is done. */
    fun copies(state: Copies, deviceName: String, time: (Long) -> String, pulling: () -> Boolean, cancel: () -> Unit,
               pull: (SaveCopy) -> Unit, pullState: (StateCopy, Int?) -> Unit) =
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
            for (c in lists.current + lists.versions)
                card(CloudUiText.copyCard(c, time), state.pictures[c.path], key = c.path, enabled = free) { pull(c) }
            for (s in CloudCopies.bySlot(state.game.saveStem, lists.states, lists.table))
                card(CloudUiText.stateCard(s.copy, time, CloudCopies.heading(s)), state.pictures[s.copy.path],
                    key = (s.slot?.let { "slot$it:" } ?: "") + s.copy.path, enabled = free) { pullState(s.copy, s.slot) }
        }

    /** [reasons]: what the guards found; empty the first time it is asked. */
    fun pullSave(title: String, copy: SaveCopy, reasons: List<ConflictReason>, time: (Long) -> String, pull: () -> Unit) =
        SlotPage.question("cloud-pull-save", "PULL THIS SAVE") {
            body((if (reasons.isEmpty()) "" else CloudUiText.pullGuardText(reasons) + " ") + CloudUiText.pullCopyQuestion(title, copy, time))
            action(if (reasons.isEmpty()) "PULL" else "PULL ANYWAY") { pull() }
            action("BACK") { back() }
            start("BACK")
        }

    /**
     * Round B: where a restored state goes. It starts on [own], the slot the table names it in; without one (or when
     * that one can't be chosen) on the first empty slot, else on BACK.
     */
    fun pickSlot(targets: List<SlotTarget>, own: Int?, time: (Long) -> String, pick: (SlotTarget) -> Unit) =
        SlotPage.question("cloud-pick-slot", "PULL THIS STATE") {
            body(CloudUiText.PICK_SLOT)
            for (t in targets) action("SLOT ${t.slot + 1}", value = CloudUiText.targetValue(t, time), key = "slot${t.slot}",
                enabled = t.why == null) { pick(t) }
            action("BACK") { back() }
            val open = targets.filter { it.why == null }
            val first = open.firstOrNull { it.slot == own } ?: open.firstOrNull { it.empty }
            start(first?.let { "slot${it.slot}" } ?: "BACK")
        }

    fun pullState(title: String, copy: StateCopy, target: SlotTarget, unknownRom: Boolean, pull: () -> Unit) =
        SlotPage.question("cloud-pull-state", "PULL THIS STATE") {
            body(if (unknownRom) CloudUiText.UNKNOWN_ROM_QUESTION else CloudUiText.pullStateQuestion(title, copy, target))
            action(if (unknownRom) "PULL ANYWAY" else "PUT IN SLOT ${target.slot + 1}") { pull() }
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
        fun some(lines: List<String>, max: Int = REPORT_LINES) {
            parts.addAll(lines.take(max))
            if (lines.size > max) parts.add("... and ${lines.size - max} more.")
        }
        some(report.notices)
        some((report.errors + states?.errors.orEmpty()).map { "Failed: $it" })
        // One line for each of the LEFT ALONE row's count: equal lines are not merged.
        val left = report.skipped + states?.skipped.orEmpty()
        if (left.isNotEmpty()) {
            parts.add("Left alone, nothing was changed:")
            some(left.map { leftAlone(it) }, LEFT_ALONE_LINES)
        }
        if (clock.isNotEmpty()) parts.add(clock)
        return parts.joinToString("\n")
    }

    private const val REPORT_LINES = 5
    private const val LEFT_ALONE_LINES = 10

    /**
     * One `skipped` line of CloudSync, CloudStates or CloudStateSlotSync ("who: why") in the report's words. A path
     * becomes its file name. A reason that isn't in [LEFT_ALONE_WHY] is shown as it is.
     */
    fun leftAlone(line: String): String {
        // The first ": " that starts a reason: they begin in lower case or with a count, so a colon inside a game's
        // title ("Castlevania: Aria of Sorrow") is passed over.
        val at = (REASON_START.find(line)?.range?.first ?: line.indexOf(": "))
        if (at < 0) return line
        val who = line.substring(0, at)
        val why = line.substring(at + 2)
        // A title may hold a slash ("Fate/stay night"); only a save's path also ends in an extension.
        val name = if (SAVE_PATH.matches(who)) who.substringAfterLast('/') else who
        return "$name: " + (LEFT_ALONE_WHY.firstOrNull { it.first.containsMatchIn(why) }?.second ?: why)
    }

    /** The Cloud Saves page's lines for the states left alone, at most five, in the report's words. */
    fun statesLeftHelp(left: List<StateLeft>): String {
        if (left.isEmpty()) return ""
        val lines = left.take(STATES_LEFT_LINES).map {
            leftAlone(
                it.game.title + ": " + when (it.kind) {
                    StateLeftKind.OTHER_SAVE -> "the cloud state goes with another save"
                    StateLeftKind.NOT_KNOWN -> "it is not known which save this device's state goes with"
                    StateLeftKind.NO_DESCRIPTION -> "the cloud state is being written or has no description"
                },
            )
        }
        val more = if (left.size > STATES_LEFT_LINES) "\n... and ${left.size - STATES_LEFT_LINES} more." else ""
        return "Save states left alone, nothing was changed:\n" + lines.joinToString("\n") + more
    }

    private const val STATES_LEFT_LINES = 5

    private val REASON_START = Regex(""": (?=\p{Ll}|\d+ (cloud )?manual save state)""")
    private val SAVE_PATH = Regex(""".*/[^/]*\.[A-Za-z0-9]{1,5}""")

    /** What the source line contains, and what is shown. The first match counts: specific rows stand first. */
    private val LEFT_ALONE_WHY: List<Pair<Regex, String>> = listOf(
        "larger than 2 MiB on this device" to "too big to sync (over 2 MB) here",
        "larger than 2 MiB on the server" to "too big to sync (over 2 MB) on the server",
        "is a folder on the server" to "the server has a folder with this name",
        "changed on the server during the sync" to "another device changed it just now; the next sync takes it",
        "not the one this game started from; left for the eject" to "you are playing it; slot. asks when you eject",
        "kept for the launch question" to "slot. asks when you start the game",
        "the server account changed" to "the server account changed, so the sync stopped",
        "manual save state \\S+ over \\d+ MiB" to "a Polaroid is too big to sync",
        "state over \\d+ MiB" to "its save state is too big to sync",
        "made with another version of this ROM|taken with another ROM" to "a cloud state is from another version of this ROM",
        "the cloud state goes with another save|neither state goes with" to "the save state belongs to another save",
        "changed during the (sync|download)|the save changed" to "it changed during the sync; the next one takes it",
        "not known which save" to "this device's state isn't sent; the next eject sends a new one",
        "may be older than its save" to "this device's state is older than its save",
        "needs your choice first" to "choose its save first (Choose Saves)",
        "being written or has no description" to "another device hasn't finished sending its state",
        "can't be compared" to "its save here is too big or can't be read",
        "no free slot" to "no free Polaroid slot here; see Cloud Copies",
        "the server already holds \\d+ MiB" to "this game's space on the server is full",
        "device's clock is off" to "this device's clock is off",
    ).map { Regex(it.first) to it.second }
}
