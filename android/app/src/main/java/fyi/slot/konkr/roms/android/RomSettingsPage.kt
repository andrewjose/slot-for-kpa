package fyi.slot.konkr.roms.android

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import fyi.slot.konkr.SlotModalDialog
import fyi.slot.konkr.roms.IgnoreRules
import fyi.slot.konkr.roms.RomLive
import fyi.slot.konkr.roms.RomQState
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomUiText

/**
 * Settings > Library > ROM Sync (UI action 61, 40-app.md 3): a SlotModalDialog page like Cloud Saves. The first card
 * is the live status line (refreshed every 2 s while the page is open; every 30 s it also checks the request queue),
 * then one card per system (tap cycles Auto-sync, On demand, Off), then the buttons. Sub-pages: Ignore Rules,
 * Removed on This Device, Kept on This Device Only, Transfers.
 *
 * CI-unverified: this Android class is not compiled or run locally.
 */
internal class RomSettingsPage(
    private val activity: Activity,
    private val romUi: RomUi,
) {
    private val main = Handler(Looper.getMainLooper())

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    /** Reads the page's data off the UI thread, then shows it. */
    fun show() {
        romUi.toast("Reading ROM folders...")
        romUi.runNet {
            val data = romUi.pageData()
            romUi.ui { if (alive()) page(data) }
        }
    }

    private fun message(title: String, text: String, lines: Int = 5) {
        val d = SlotModalDialog(activity, title, text, messageLines = lines, scrollButtons = true)
        d.addButton("OK") { d.dismiss() }
        d.show()
    }

    private fun page(data: RomPageData) {
        var open = true
        var ticks = 0
        lateinit var ticker: Runnable
        val d = SlotModalDialog(activity, RomUiText.TITLE,
            "Systems follow the Cloud Saves server. Tap a system to change how it syncs. " + data.serverLine,
            messageLines = 3, scrollButtons = true, onDismiss = { open = false; main.removeCallbacks(ticker) })
        val status = d.addCard(listOf(statusText())) { romUi.runNet { romUi.refreshRequests() } }
        for (p in data.pending) {
            d.addCard(listOf("Request: " + p.summary, "Tap to answer")) { romUi.askPendingRequest() }
        }
        // test4: a tap on a system card changes its mode at once; the toast says so and UNDO (just below the systems)
        // puts back the mode from before the last tap until the page closes.
        lateinit var undo: TextView
        var undoFn: (() -> Unit)? = null
        for (row in data.rows) {
            var cur = row
            lateinit var card: SlotModalDialog.Card
            card = d.addCard(listOf(RomUiText.systemCard(cur), if (cur.known) "Tap to change" else RomUiText.NO_SHELF)) {
                if (!cur.known) {
                    romUi.toast(RomUiText.NO_SHELF + ".")
                } else {
                    val dir = cur.dir
                    val before = romUi.prefs.mode(dir)
                    val next = romUi.prefs.cycle(dir)
                    cur = cur.copy(mode = next)
                    card.setLine(0, RomUiText.systemCard(cur))
                    undoFn = {
                        romUi.prefs.setMode(dir, before)
                        cur = cur.copy(mode = before)
                        card.setLine(0, RomUiText.systemCard(cur))
                        romUi.toast(RomUiText.modeRestored(dir, before))
                    }
                    undo.text = RomUiText.undoLabel(dir, before)
                    undo.visibility = View.VISIBLE
                    romUi.toast(RomUiText.modeChanged(dir, before, next))
                }
            }
        }
        undo = d.addButton("UNDO") {}
        undo.visibility = View.GONE
        undo.setOnClickListener {
            val f = undoFn
            undoFn = null
            undo.visibility = View.GONE
            f?.invoke()
        }
        val pause = d.addButton(RomUiText.pauseLabel(RomRuntime.userPaused)) {}
        pause.setOnClickListener {
            val c = activity.applicationContext
            val target = !RomRuntime.userPaused
            RomTransferService.send(c, if (target) RomTransferService.ACTION_PAUSE else RomTransferService.ACTION_RESUME)
            RomRuntime.userPaused = target
            pause.text = RomUiText.pauseLabel(RomRuntime.userPaused)
            status.setLine(0, statusText())
        }
        val check = d.addButton("CHECK NOW") {}
        check.setOnClickListener {
            check.text = "CHECKING..."
            romUi.checkNow { if (alive()) { check.text = "CHECK NOW"; status.setLine(0, statusText()) } }
        }
        d.addButton("IGNORE RULES") { d.dismiss(); ignorePage() }
        val wifi = d.addButton(RomUiText.onOff("WI-FI ONLY", romUi.prefs.wifiOnly)) {}
        wifi.setOnClickListener {
            romUi.prefs.wifiOnly = !romUi.prefs.wifiOnly
            wifi.text = RomUiText.onOff("WI-FI ONLY", romUi.prefs.wifiOnly)
            RomSyncJobs.schedule(activity.applicationContext)
        }
        val charge = d.addButton(RomUiText.onOff("ONLY WHILE CHARGING", romUi.prefs.chargingOnly)) {}
        charge.setOnClickListener {
            romUi.prefs.chargingOnly = !romUi.prefs.chargingOnly
            charge.text = RomUiText.onOff("ONLY WHILE CHARGING", romUi.prefs.chargingOnly)
            RomSyncJobs.schedule(activity.applicationContext)
        }
        d.addButton("REMOVED ON THIS DEVICE (" + data.removedCount + ")") { d.dismiss(); removedPage() }
        d.addButton("KEPT ON THIS DEVICE ONLY (" + data.localOnlyCount + ")") { d.dismiss(); localOnlyPage() }
        d.addButton("TRANSFERS") { d.dismiss(); transfersPage() }
        ticker = Runnable {
            if (open && alive()) {
                status.setLine(0, statusText())
                ticks++
                if (ticks % 15 == 0) romUi.runNet { romUi.refreshRequests() }
                main.postDelayed(ticker, 2000L)
            }
        }
        d.show()
        main.postDelayed(ticker, 2000L)
    }

    private fun statusText(): String {
        val live: RomLive = RomRuntime.live.get()
        return RomUiText.statusLine(live, romUi.prefs.lastCheckMs, System.currentTimeMillis())
    }

    // ------------------------------------------------------------------------------------------ ignore rules

    private fun ignorePage() {
        val lines = romUi.prefs.deviceRules.split('\n').map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        val bad = IgnoreRules.parse(romUi.prefs.deviceRules, "device").errors
        val d = SlotModalDialog(activity, "IGNORE RULES",
            "Device rules add to the server's list (one rule per line, # for comments, ! to bring a file back). " +
                lines.size + " rule(s)" + (if (bad.isEmpty()) "." else ", " + bad.size + " invalid and ignored.") + " Tap a rule to remove it.",
            messageLines = 5, scrollButtons = true, onDismiss = {})
        val rule = d.addInput("NEW RULE", "for example *.sav or /Hacks/")
        d.addButton("ADD RULE") {
            val t = rule.text.toString().trim()
            if (t.isEmpty()) d.setError("Type a rule first.") else {
                romUi.prefs.deviceRules = (lines + t).joinToString("\n")
                val errs = IgnoreRules.parse(t, "device").errors
                if (errs.isNotEmpty()) romUi.toast("Saved, but it matches nothing: " + errs[0])
                d.dismiss(); ignorePage()
            }
        }
        val test = d.addInput("TEST A PATH", "psx/Game/disc.sav")
        d.addButton("TEST THE PATH") {
            val t = test.text.toString().trim()
            if (t.isEmpty()) d.setError("Type a path first.") else d.setError(romUi.ignoreSet().explain(t))
        }
        for (l in lines) {
            val err = bad.firstOrNull { l.trim() in it }
            d.addCard(listOf(l, if (err != null) err else "Tap to remove")) {
                val c = SlotModalDialog(activity, "REMOVE RULE", l)
                c.addButton("CANCEL") { c.dismiss() }
                c.addButton("REMOVE") {
                    romUi.prefs.deviceRules = lines.filter { it != l }.joinToString("\n")
                    c.dismiss(); d.dismiss(); ignorePage()
                }
                c.show()
            }
        }
        d.addButton("SERVER LIST") {
            val s = romUi.serverRules()
            message("SERVER IGNORE LIST", if (s.isBlank()) "No server list loaded yet, or the server's .slotignore is empty. It is edited on the PC only." else s, 8)
        }
        d.addButton("BUILT-IN LIST") { message("BUILT-IN RULES", IgnoreRules.BUILT_IN + IgnoreRules.DEVICE_DEFAULTS, 8) }
        d.addButton("BACK") { d.dismiss(); show() }
        d.show()
    }

    // ------------------------------------------------------------------------------------------ removed / local only

    private fun removedPage() {
        val removed = romUi.store.loadRemoved().value
        val d = SlotModalDialog(activity, "REMOVED ON THIS DEVICE",
            if (removed.paths.isEmpty()) "Nothing was removed here. Files you delete on this device are not downloaded again."
            else "These were removed on this device, so they are not downloaded again. Tap one to forget it (the next pass may fetch it).",
            messageLines = 3, scrollButtons = true)
        for (e in removed.paths.values.toList()) {
            d.addCard(listOf(e.path, RomSyncPlan.fmt(e.size) + " \u00b7 removed " + e.removed.substringBefore('T'))) {
                removed.forget(e.path)
                romUi.store.editRemoved { it.forget(e.path) }
                romUi.toast("Forgot " + e.path.substringAfterLast('/') + ".")
                d.dismiss(); removedPage()
            }
        }
        d.addButton("BACK") { d.dismiss(); show() }
        d.show()
    }

    private fun localOnlyPage() {
        val lo = romUi.store.loadLocalOnly().value
        val d = SlotModalDialog(activity, "KEPT ON THIS DEVICE ONLY",
            if (lo.paths.isEmpty()) "Nothing is kept back. Files you chose to keep here would be listed here."
            else "These are never uploaded. Tap one to allow upload (it goes up on the next pass).",
            messageLines = 3, scrollButtons = true)
        for (p in lo.paths.values.toList()) {
            d.addCard(listOf(p, "Tap to allow upload")) {
                lo.remove(p)
                romUi.store.editLocalOnly { it.remove(p) }
                d.dismiss(); localOnlyPage()
            }
        }
        d.addButton("BACK") { d.dismiss(); show() }
        d.show()
    }

    // ------------------------------------------------------------------------------------------ transfers

    private fun transfersPage() {
        // Opening the Transfers page clears the status icon's cross.
        RomRuntime.live.update { it.copy(failedSinceOpened = false) }
        val c = activity.applicationContext
        val queue = RomRuntime.queue(c)
        val items = queue.snapshot()
        val d = SlotModalDialog(activity, "TRANSFERS",
            if (items.isEmpty()) "No transfers." else items.size.toString() + " transfer(s). Tap one for its actions.",
            messageLines = 3, scrollButtons = true)
        for (qi in items.reversed().take(60)) {
            d.addCard(listOf(qi.path.substringAfterLast('/'), itemLine(qi))) { itemActions(qi, d) }
        }
        d.addButton("CLEAR FINISHED") { queue.clearFinished(); d.dismiss(); transfersPage() }
        d.addButton("CANCEL ALL") {
            queue.clearUnfinished()
            RomTransferService.send(c, RomTransferService.ACTION_CANCEL_ALL)
            d.dismiss(); transfersPage()
        }
        d.addButton("BACK") { d.dismiss(); show() }
        d.show()
    }

    private fun itemLine(i: RomQueueItem): String {
        val what = if (i.op == "push") "upload" else "download"
        val st = i.state.wire + (if (i.error != null) ": " + i.error else "")
        return what + " \u00b7 " + RomSyncPlan.fmt(i.size) + " \u00b7 " + st
    }

    private fun itemActions(i: RomQueueItem, parent: SlotModalDialog) {
        val c = activity.applicationContext
        val queue = RomRuntime.queue(c)
        val d = SlotModalDialog(activity, i.path.substringAfterLast('/').uppercase(), itemLine(i))
        fun again() { d.dismiss(); parent.dismiss(); transfersPage() }
        when (i.state) {
            RomQState.QUEUED -> d.addButton("PAUSE") { queue.pauseItem(i.id); again() }
            RomQState.PAUSED -> d.addButton("RESUME") { queue.resumeItem(i.id); romUi.startTransfers(true); again() }
            RomQState.FAILED -> d.addButton("RETRY") { queue.retry(i.id); romUi.startTransfers(true); again() }
            else -> {}
        }
        if (i.state == RomQState.QUEUED || i.state == RomQState.PAUSED || i.state == RomQState.RUNNING) {
            d.addButton("CANCEL") {
                if (i.state == RomQState.RUNNING) RomTransferService.send(c, RomTransferService.ACTION_CANCEL)
                else queue.remove(i.id)
                again()
            }
        }
        d.addButton("CLOSE") { d.dismiss() }
        d.show()
    }
}
