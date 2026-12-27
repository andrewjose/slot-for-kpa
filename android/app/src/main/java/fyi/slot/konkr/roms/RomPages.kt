package fyi.slot.konkr.roms

import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage
import java.util.Locale

/**
 * ROM Sync's three questions as slot pages (SPEC package K2, the pilot): the rows, their order and their words are
 * those of the dialogs they replace. Pure, so RomUiPagesTest reads them; RomUi supplies what each row does.
 * All three are questions: no answer preselects the next.
 */
internal object RomPages {
    fun notConfigured(openCloudSaves: () -> Unit) = SlotPage.question("rom-not-configured", RomUiText.TITLE) {
        note(RomUiText.NOT_CONFIGURED)
        action("OPEN CLOUD SAVES") { close(); openCloudSaves() }
        action("CLOSE") { close() }
    }

    fun firstPush(system: String, files: Int, size: String, answer: (RomSyncPlan.FirstPushAnswer) -> Unit) =
        SlotPage.question("rom-first-push", "UPLOAD NEW ROMS?") {
            body(system.uppercase(Locale.ROOT) + ": " + files + " file(s) on this device are not on the server (" +
                size + "). Upload them so your other devices can get them?")
            action("NOT NOW") { close(); answer(RomSyncPlan.FirstPushAnswer.NOT_NOW) }
            action("UPLOAD THEM") { close(); answer(RomSyncPlan.FirstPushAnswer.UPLOAD) }
            action("KEEP THEM ON THIS DEVICE ONLY") { close(); answer(RomSyncPlan.FirstPushAnswer.KEEP_LOCAL) }
        }

    fun request(summary: String, doIt: () -> Unit, dismiss: () -> Unit) =
        SlotPage.question("rom-request", "REQUEST FROM ANOTHER MACHINE") {
            body(summary)
            action("DO IT") { close(); doIt() }
            action("DISMISS") { close(); dismiss() }
        }

    // ------------------------------------------------------------------------------------------ ROM Sync

    /**
     * The ROM Sync page: the live status, waiting requests, one row per system (left / right change how it syncs),
     * then the switches and the sub-pages. Its block reads memory only, so the ticker can update() it.
     */
    fun home(state: RomHomeState, act: RomHomeActions) = SlotPage.menu("rom-sync", RomUiText.TITLE) {
        note(state.serverLine)
        help(RomUiText.HOME_HELP)
        val now = act.now()
        if (now.isNotEmpty()) info("NOW", now)
        card(listOf(act.status()), key = "status") { act.refreshRequests() }
        val cause = act.checkFailure()
        if (cause != null) {
            action("TRY AGAIN", key = "retry") { act.checkNow() }
            if (cause == RomFailCause.TAILSCALE) action("OPEN TAILSCALE", key = "tailscale") { act.openTailscale() }
        }
        state.folderNotes.forEachIndexed { i, line -> card(listOf("Not synced", line), key = "folder-note:$i") {} }
        for (p in state.pending) {
            card(listOf("Request: " + p.summary, "Tap to answer"), key = "request:" + p.id) { act.answerRequest() }
        }
        if (state.needsYou.isNotEmpty()) nav("Needs You", count = state.needsYou.size) { act.openNeedsYou(this) }
        for (r in state.rows) {
            val name = r.dir.uppercase(Locale.ROOT)
            if (!r.known) {
                action(name, value = RomUiText.NO_SHELF_VALUE, key = "system:" + r.dir, note = RomUiText.systemNote(r)) {
                    act.noShelf()
                }
            } else {
                choice(name, RomUiText.MODES.map { RomUiText.modeLabel(it) },
                    { RomUiText.MODES.indexOf(act.mode(r.dir)) }, key = "system:" + r.dir, note = RomUiText.systemNote(r)) {
                    act.setMode(r.dir, RomUiText.MODES[it])
                }
            }
        }
        action(RomUiText.pauseLabel(act.userPaused()), key = "pause") { act.togglePause() }
        // The row stays while the check runs (the cursor stays on it); pressing it then does nothing.
        action(if (act.checking()) "SYNCING..." else "SYNC NOW", key = "check") { act.checkNow() }
        nav("Ignore Rules") { act.openIgnore(this) }
        toggle("Wi-Fi Only", { act.wifiOnly() }) { act.setWifiOnly(it) }
        toggle("Only While Charging", { act.chargingOnly() }) { act.setChargingOnly(it) }
        toggle(RomUiText.REMOTE_REPORT, { act.remoteReport() }, note = RomUiText.REMOTE_REPORT_NOTE) { act.setRemoteReport(it) }
        nav("Removed on This Device", count = state.removedCount) { act.openRemoved(this) }
        nav("Kept on This Device Only", count = state.localOnlyCount) { act.openLocalOnly(this) }
        nav("Transfers") { act.openTransfers(this) }
    }

    fun noFolder(choose: () -> Unit) = SlotPage.question("rom-no-folder", RomUiText.NO_FOLDER_TITLE) {
        body(RomUiText.NO_FOLDER_BODY)
        action("CHOOSE ROM FOLDER") { close(); choose() }
        action("CLOSE") { close() }
    }

    fun folderUnavailable(systems: List<String>, choose: () -> Unit) =
        SlotPage.question("rom-folder-unavailable", RomUiText.UNREADABLE_TITLE) {
            body(RomUiText.unreadableBody(systems))
            action("CHOOSE ROM FOLDER") { close(); choose() }
            action("CLOSE") { close() }
        }

    /** What shows while the ROM folders are read; B gives up on the page. */
    fun reading() = SlotPage.question("rom-sync-reading", RomUiText.TITLE) { busy(RomUiText.READING) }

    // ------------------------------------------------------------------------------------------ ignore rules

    fun ignore(state: RomIgnoreState, act: RomIgnoreActions) = SlotPage.menu("rom-ignore", "IGNORE RULES") {
        note(RomUiText.ignoreNote(state.rules.size, state.invalid.size))
        problem(state.message)
        help(RomUiText.IGNORE_HELP)
        onBack { act.leave(this) }
        state.pc?.let { card(it, key = "pc-rules") { act.pcList(this) } }
        text("New Rule", { state.newRule }, hint = "for example *.sav or /Hacks/") {
            state.newRule = it
            state.message = null
        }
        action("ADD RULE") { act.add() }
        text("Test a Path", { state.testPath }, hint = "psx/Game/disc.sav") {
            state.testPath = it
            state.message = null
        }
        action("TEST THE PATH") { act.test(this) }
        state.rules.forEachIndexed { i, line ->
            val error = state.invalid.firstOrNull { line.trim() in it }
            card(listOf(line, error ?: "Tap to remove"), key = "rule:$i") { act.askRemove(this, line) }
        }
        action("SERVER LIST") { act.serverList(this) }
        action("BUILT-IN LIST") { act.builtInList(this) }
        action("BACK") { act.leave(this) }
    }

    fun removeRule(rule: String, remove: PageNav.() -> Unit) =
        SlotPage.question("rom-rule-remove", "REMOVE RULE") {
            body(rule)
            action("CANCEL") { back() }
            danger("REMOVE") { remove() }
        }

    /** What a test of a path found: in the note's two lines when it fits, else on a page of its own. */
    fun showTest(nav: PageNav, state: RomIgnoreState, result: String) {
        if (PageContent.wrappedLines(result, PageContent.NOTE_CHARS) <= 2) state.message = result
        else {
            state.message = null
            nav.open(rulesText("rom-rules-test", "TEST A PATH", result))
        }
    }

    /** A list to read, of any length: no rows, so it opens at its top; B goes back. */
    fun rulesText(id: String, title: String, text: String) = SlotPage.question(id, title) { body(text) }

    // ------------------------------------------------------------------------------------------ removed / local only

    /** [entries] as read when the page was opened; [forget] drops one from it. */
    fun removed(entries: () -> List<RomRemovedEntry>, forget: (RomRemovedEntry) -> Unit, leave: PageNav.() -> Unit) =
        SlotPage.menu("rom-removed", "REMOVED ON THIS DEVICE") {
            val list = entries()
            body(RomUiText.removedBody(list.isEmpty()))
            onBack(leave)
            for (e in list) {
                card(listOf(e.path, RomSyncPlan.fmt(e.size) + " \u00b7 removed " + e.removed.substringBefore('T'))) {
                    forget(e)
                }
            }
            action("BACK") { leave() }
        }

    fun localOnly(paths: () -> List<String>, allow: (String) -> Unit, leave: PageNav.() -> Unit) =
        SlotPage.menu("rom-local-only", "KEPT ON THIS DEVICE ONLY") {
            val list = paths()
            body(RomUiText.localOnlyBody(list.isEmpty()))
            onBack(leave)
            for (p in list) {
                card(listOf(p, "Tap to allow upload")) { allow(p) }
            }
            action("BACK") { leave() }
        }

    /** The games ROM Sync left alone; a tap on one opens the Server Library, where Get keeps both. */
    fun needsYou(list: List<RomNeedsYou>, openLibrary: () -> Unit, leave: PageNav.() -> Unit) =
        SlotPage.menu("rom-needs-you", "NEEDS YOU") {
            body(RomUiText.needsYouBody(list.isEmpty()))
            onBack(leave)
            for (e in list) {
                card(listOf(e.path, e.reason), key = "needs:" + e.path) { openLibrary() }
            }
            action("OPEN SERVER LIBRARY") { openLibrary() }
            action("BACK") { leave() }
        }

    // ------------------------------------------------------------------------------------------ transfers

    fun itemLine(i: RomQueueItem): String {
        val what = if (i.op == "push") "upload" else "download"
        val st = i.state.wire + (if (i.error != null) ": " + i.error else "")
        return what + " \u00b7 " + RomSyncPlan.fmt(i.size) + " \u00b7 " + st
    }

    /** [items] is the queue as read when the page was opened or last acted on. */
    fun transfers(items: () -> List<RomQueueItem>, open: PageNav.(RomQueueItem) -> Unit,
                  clearFinished: () -> Unit, cancelAll: () -> Unit) = SlotPage.menu("rom-transfers", "TRANSFERS") {
        val list = items()
        note(RomUiText.transfersNote(list.size))
        for (qi in list.reversed().take(60)) {
            card(listOf(qi.path.substringAfterLast('/'), itemLine(qi)), key = qi.id) { open(qi) }
        }
        action("CLEAR FINISHED") { clearFinished() }
        danger("CANCEL ALL") { cancelAll() }
        action("BACK") { back() }
    }

    fun transfer(i: RomQueueItem, act: RomTransferActions) =
        SlotPage.question("rom-transfer", i.path.substringAfterLast('/').uppercase(Locale.ROOT)) {
            body(itemLine(i))
            when (i.state) {
                RomQState.QUEUED -> action("PAUSE") { act.pause(this) }
                RomQState.PAUSED -> action("RESUME") { act.resume(this) }
                RomQState.FAILED -> action("RETRY") { act.retry(this) }
                else -> {}
            }
            if (i.state == RomQState.QUEUED || i.state == RomQState.PAUSED || i.state == RomQState.RUNNING) {
                action("CANCEL") { act.cancel(this) }
            }
            action("CLOSE") { back() }
            // A running file's first row would be CANCEL.
            if (i.state == RomQState.RUNNING) start("CLOSE")
        }

    // ------------------------------------------------------------------------------------------ Clean Up ROMs

    fun cleanUpBusy(label: String) =
        SlotPage.question("rom-cleanup-busy", RomUiText.CLEAN_UP_TITLE) { busy(label) }

    fun cleanUpMessage(text: String) = SlotPage.question("rom-cleanup-message", RomUiText.CLEAN_UP_TITLE) {
        body(text)
        action("OK") { close() }
    }

    fun cleanUpWarning(systems: List<String>, showAnyway: PageNav.() -> Unit) =
        SlotPage.question("rom-cleanup-suspect", "CHECK THE SERVER") {
            body(RomCleanUp.suspectText(systems))
            action("BACK") { close() }
            action("SHOW ANYWAY") { showAnyway() }
        }

    fun cleanUpCard(item: RomCleanUpItem, ticked: Boolean): List<String> {
        val synced = item.lastSynced?.substringBefore('T') ?: "unknown"
        return listOf(
            (if (ticked) "[x] " else "[ ] ") + item.title,
            "${item.system.uppercase(Locale.ROOT)} \u00b7 ${RomSyncPlan.fmt(item.bytes)} \u00b7 ${item.files.size} file(s) \u00b7 last synced $synced")
    }

    /** The tick list. Cards, not tick rows: a title may be long and its second line must stay. */
    fun cleanUpList(state: RomTicks, kept: List<RomCleanUpItem>, unreadable: List<String>,
                    confirm: PageNav.(List<RomCleanUpItem>) -> Unit) =
        SlotPage.question("rom-cleanup-list", "NO LONGER ON THE SERVER") {
            body(RomUiText.CLEAN_UP_LIST + RomUiText.unreadableNote(unreadable) + RomUiText.keptNote(kept))
            problem(state.message)
            // Ticks every listed game, or clears them all; kept (changed here) and unchecked games are not listed.
            val all = state.ticked.isNotEmpty() && state.ticked.all { it }
            card(listOf((if (all) "[x] " else "[ ] ") + "Select all"), key = "all") {
                state.ticked.fill(!all)
                state.message = null
            }
            state.items.forEachIndexed { i, item ->
                card(cleanUpCard(item, state.ticked[i]), key = "item:$i") {
                    state.ticked[i] = !state.ticked[i]
                    state.message = null
                }
            }
            action("REMOVE SELECTED") {
                val chosen = state.chosen()
                if (chosen.isEmpty()) state.message = RomUiText.TICK_FIRST else {
                    state.message = null
                    confirm(chosen)
                }
            }
            action("KEEP ALL") { close() }
        }

    fun cleanUpConfirm(chosen: List<RomCleanUpItem>, remove: PageNav.() -> Unit) =
        SlotPage.question("rom-cleanup-confirm", "REMOVE FROM THIS DEVICE") {
            body(RomCleanUp.confirmText(chosen))
            action("CANCEL") { back() }
            danger("REMOVE") { remove() }
        }

    /** What a removal did; OK and B end the flow (the list behind it is out of date). */
    fun cleanUpResult(report: RomRemoveReport) = SlotPage.question("rom-cleanup-result", RomUiText.CLEAN_UP_TITLE) {
        val note = RomUiText.removalNote(report)
        note(note)
        onBack { close() }
        info("Removed", RomUiText.files(report.removedFiles))
        info("Freed", RomSyncPlan.fmt(report.freedBytes))
        val left = RomUiText.notDeleted(report)
        if (left > 0) info("Could not delete", RomUiText.files(left))
        if (report.kept.isNotEmpty()) info("Kept (changed here)", RomUiText.games(report.kept.size))
        action("OK") { close() }
    }
}

/** What the ROM Sync page was read from; replaced when it is read again. */
internal class RomHomeState(
    var rows: List<RomSystemRow>,
    var pending: List<RomReqEntry>,
    var serverLine: String,
    var removedCount: Int,
    var localOnlyCount: Int,
    /** Folders on this device that are left out of sync, one sentence each. */
    var folderNotes: List<String> = emptyList(),
    /** Games that differ here and on the server. */
    var needsYou: List<RomNeedsYou> = emptyList(),
)

/** What the ROM Sync page's rows do and read. The reads are from memory. */
internal interface RomHomeActions {
    fun status(): String
    /** The NOW row ([RomNow]); empty: no row. */
    fun now(): String = ""
    fun refreshRequests()
    fun answerRequest()
    fun mode(dir: String): RomMode
    fun setMode(dir: String, mode: RomMode)
    fun noShelf()
    fun userPaused(): Boolean
    fun togglePause()
    fun checking(): Boolean
    fun checkNow()
    fun wifiOnly(): Boolean
    fun setWifiOnly(on: Boolean)
    fun chargingOnly(): Boolean
    fun setChargingOnly(on: Boolean)
    /** Answer Debug Requests. */
    fun remoteReport(): Boolean = false
    fun setRemoteReport(on: Boolean) {}
    fun openIgnore(nav: PageNav)
    fun openRemoved(nav: PageNav)
    fun openLocalOnly(nav: PageNav)
    fun openTransfers(nav: PageNav)
    fun openNeedsYou(nav: PageNav) {}

    /** Why the last check got no fresh list, or null. */
    fun checkFailure(): RomFailCause? = null
    fun openTailscale() {}
}

/** The device rules, their parse errors, what is typed and what is wrong with it (or what a test said). */
internal class RomIgnoreState(var rules: List<String>, var invalid: List<String>) {
    var newRule = ""
    var testPath = ""
    var message: String? = null
    /** The card of this device's list on the PC ([RomUiText.pcCard]), or null. */
    var pc: List<String>? = null
}

internal interface RomIgnoreActions {
    fun pcList(nav: PageNav) {}
    fun add()
    fun test(nav: PageNav)
    fun askRemove(nav: PageNav, rule: String)
    fun serverList(nav: PageNav)
    fun builtInList(nav: PageNav)
    fun leave(nav: PageNav)
}

internal interface RomTransferActions {
    fun pause(nav: PageNav)
    fun resume(nav: PageNav)
    fun retry(nav: PageNav)
    fun cancel(nav: PageNav)
}

/** The Clean Up list and which of its games are ticked. */
internal class RomTicks(val items: List<RomCleanUpItem>) {
    val ticked = BooleanArray(items.size)
    var message: String? = null
    fun chosen(): List<RomCleanUpItem> = items.filterIndexed { i, _ -> ticked[i] }
}
