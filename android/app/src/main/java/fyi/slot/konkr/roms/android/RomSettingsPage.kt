package fyi.slot.konkr.roms.android

import android.app.Activity
import android.os.Handler
import android.os.Looper
import fyi.slot.konkr.sync.android.SyncNowUi
import fyi.slot.konkr.roms.RomWait
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.IgnoreRules
import fyi.slot.konkr.roms.RomHomeActions
import fyi.slot.konkr.roms.RomHomeState
import fyi.slot.konkr.roms.RomNow
import fyi.slot.konkr.sync.SyncActivity
import fyi.slot.konkr.sync.SyncSource
import fyi.slot.konkr.sync.SyncText
import fyi.slot.konkr.roms.RomIgnoreActions
import fyi.slot.konkr.roms.RomIgnoreState
import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.roms.RomPages
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.roms.RomTransferActions
import fyi.slot.konkr.roms.RomUiText
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageHost

/**
 * Library > ROM Sync > Sync Settings (UI action 61, 40-app.md 3): a slot page (rows in [RomPages]). The status card is
 * refreshed every 2 s while the page shows (every 30 s it also checks the request queue). Sub-pages in the same
 * window: Ignore Rules, Removed on This Device, Kept on This Device Only, Transfers.
 *
 * CI-unverified: this Android class is not compiled or run locally.
 */
internal class RomSettingsPage(
    private val activity: Activity,
    private val romUi: RomUi,
) {
    private val main = Handler(Looper.getMainLooper())

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    /** Shows the busy page, reads the data off the UI thread, then shows the page in its place. */
    fun show() {
        if (!alive()) return
        Flow().start()
    }

    private companion object {
        /** The NOW row moves with the transfer (T6: twice a second). */
        const val TICK_MS = 500L
        /** The request queue is read again every 30 s. */
        const val REQUEST_TICKS = 60
    }

    /** One window, from opening to closing. */
    private inner class Flow : RomHomeActions {
        private var ticks = 0
        private val ticker = object : Runnable {
            override fun run() {
                if (!host.isShowing || !alive()) return
                val page = home
                if (page != null && host.isCurrent(page)) {
                    host.update()
                    ticks++
                    if (ticks % REQUEST_TICKS == 0) refreshRequests()
                }
                main.postDelayed(this, TICK_MS)
            }
        }
        private val host: SlotPageHost = SlotPageHost(activity, onClosed = { main.removeCallbacks(ticker) })
        private lateinit var state: RomHomeState
        private var home: SlotPage? = null
        private var checking = false

        fun start() {
            val reading = RomPages.reading()
            host.open(reading)
            romUi.runNet {
                val data = try {
                    romUi.pageData()
                } catch (e: Exception) {
                    Log.w("SlotRomSync", "ROM Sync page data failed: " + e.javaClass.simpleName)
                    romUi.ui { if (host.isCurrent(reading)) host.close() }
                    return@runNet
                }
                romUi.ui {
                    if (!alive() || !host.isCurrent(reading)) return@ui
                    state = RomHomeState(data.rows, data.pending, data.serverLine, data.removedCount, data.localOnlyCount,
                        data.folderNotes, data.needsYou)
                    val page = RomPages.home(state, this)
                    home = page
                    host.replace(page)
                    main.postDelayed(ticker, TICK_MS)
                }
            }
        }

        /** Reads the page's data again: what a sub-page did may have changed the counts. */
        private fun reload() {
            romUi.runNet {
                val data = romUi.pageData()
                romUi.ui {
                    state.rows = data.rows
                    state.pending = data.pending
                    state.serverLine = data.serverLine
                    state.removedCount = data.removedCount
                    state.localOnlyCount = data.localOnlyCount
                    state.folderNotes = data.folderNotes
                    state.needsYou = data.needsYou
                    refreshHome()
                }
            }
        }

        private fun refreshHome() {
            val page = home
            if (page != null && host.isCurrent(page)) host.update()
        }

        /** Back from a sub-page to the main one. */
        private fun leave(nav: PageNav) {
            nav.back()
            reload()
        }

        override fun status(): String = RomUiText.statusLine(RomRuntime.live.get(), romUi.prefs.lastCheckMs,
            System.currentTimeMillis(), romUi.prefs.lastFailMs, romUi.prefs.lastFailCause)
        override fun now(): String = RomNow.line(
            SyncActivity.current(SyncSource.ROM)?.let { SyncText.line(it) }, RomRuntime.live.get(),
            RomRuntime.work(activity.applicationContext), RomRuntime.userPaused, romUi.prefs.lastCheckMs != null,
            wait = RomRuntime.waitReason(activity.applicationContext)?.takeIf { it != RomWait.PLAYING },
            checkedRecently = RomNow.recent(romUi.prefs.lastCheckMs, System.currentTimeMillis()))
        override fun checkFailure() = romUi.prefs.lastFailCause
        override fun openTailscale() = romUi.openTailscale()
        override fun refreshRequests() = romUi.runNet { romUi.refreshRequests() }
        override fun answerRequest() = romUi.askPendingRequest()
        override fun mode(dir: String): RomMode = romUi.prefs.mode(dir)
        override fun setMode(dir: String, mode: RomMode) = romUi.prefs.setMode(dir, mode)
        override fun noShelf() = romUi.toast(RomUiText.noShelf())
        override fun userPaused(): Boolean = RomRuntime.userPaused

        override fun togglePause() {
            val target = !RomRuntime.userPaused
            RomTransferService.send(activity.applicationContext,
                if (target) RomTransferService.ACTION_PAUSE else RomTransferService.ACTION_RESUME)
            RomRuntime.userPaused = target
        }

        override fun checking(): Boolean = checking || SyncNowUi.running

        override fun checkNow() {
            if (checking()) return
            checking = true
            romUi.checkNow { checking = false; reload() }
        }

        override fun wifiOnly(): Boolean = romUi.prefs.wifiOnly

        override fun setWifiOnly(on: Boolean) {
            romUi.prefs.wifiOnly = on
            RomSyncJobs.schedule(activity.applicationContext)
        }

        override fun chargingOnly(): Boolean = romUi.prefs.chargingOnly

        override fun setChargingOnly(on: Boolean) {
            romUi.prefs.chargingOnly = on
            RomSyncJobs.schedule(activity.applicationContext)
        }

        override fun remoteReport(): Boolean = romUi.prefs.remoteReport

        override fun setRemoteReport(on: Boolean) { romUi.prefs.remoteReport = on }

        // -------------------------------------------------------------------------------------- ignore rules

        override fun openIgnore(nav: PageNav) {
            fun deviceRules() = romUi.prefs.deviceRules.split('\n').map { it.trimEnd('\r') }.filter { it.isNotBlank() }
            fun invalid() = IgnoreRules.parse(romUi.prefs.deviceRules, "device").errors
            val rules = RomIgnoreState(deviceRules(), invalid())
            fun deviceName() = RomRuntime.cloudPrefs(activity.applicationContext).deviceName
            fun pcCard() = RomUiText.pcCard(deviceName(), romUi.core.pcList())
            rules.pc = pcCard()
            // read the PC's file again now, so a file just made there shows without waiting for a check
            romUi.runNet {
                val api = RomRuntime.api(activity.applicationContext) ?: return@runNet
                if (!romUi.configured()) return@runNet
                romUi.core.refreshPcRules(api)
                romUi.core.dropIgnoredFromQueue()
                romUi.ui { if (alive() && host.isShowing) { rules.pc = pcCard(); host.update() } }
            }
            fun save(lines: List<String>) {
                romUi.prefs.deviceRules = lines.joinToString("\n")
                rules.rules = deviceRules()
                rules.invalid = invalid()
                rules.message = null
            }
            nav.open(RomPages.ignore(rules, object : RomIgnoreActions {
                override fun pcList(nav: PageNav) {
                    nav.open(RomPages.rulesText("rom-rules-pc", "PC LIST FOR THIS DEVICE",
                        RomUiText.pcPage(deviceName(), romUi.core.pcList())))
                }

                override fun add() {
                    val t = rules.newRule.trim()
                    if (t.isEmpty()) { rules.message = RomUiText.TYPE_RULE; return }
                    save(rules.rules + t)
                    val errs = IgnoreRules.parse(t, "device").errors
                    if (errs.isNotEmpty()) {
                        Log.i("SlotRomSync", "Ignore rule matches nothing: " + errs[0])
                        romUi.toast(RomUiText.ruleSavedNoMatch())
                    }
                    rules.newRule = ""
                    rules.testPath = ""
                }

                override fun test(nav: PageNav) {
                    val t = rules.testPath.trim()
                    if (t.isEmpty()) rules.message = RomUiText.TYPE_PATH
                    else RomPages.showTest(nav, rules, romUi.ignoreSet().explain(t))
                }

                override fun askRemove(nav: PageNav, rule: String) {
                    nav.open(RomPages.removeRule(rule) {
                        save(rules.rules.filter { it != rule })
                        back()
                    })
                }

                override fun serverList(nav: PageNav) {
                    val s = romUi.serverRules()
                    nav.open(RomPages.rulesText("rom-rules-server", "SERVER IGNORE LIST",
                        if (s.isBlank()) RomUiText.NO_SERVER_LIST else s))
                }

                override fun builtInList(nav: PageNav) {
                    nav.open(RomPages.rulesText("rom-rules-built-in", "BUILT-IN RULES",
                        IgnoreRules.BUILT_IN + IgnoreRules.DEVICE_DEFAULTS))
                }

                override fun leave(nav: PageNav) = this@Flow.leave(nav)
            }))
        }

        // -------------------------------------------------------------------------------------- removed / local only

        override fun openRemoved(nav: PageNav) {
            val removed = romUi.store.loadRemoved().value
            nav.open(RomPages.removed({ removed.paths.values.toList() }, { e ->
                removed.forget(e.path)
                romUi.store.editRemoved { it.forget(e.path) }
                state.removedCount = removed.paths.size
                romUi.toast(RomUiText.forgot(e.path.substringAfterLast('/')))
            }, { leave(this) }))
        }

        override fun openLocalOnly(nav: PageNav) {
            val lo = romUi.store.loadLocalOnly().value
            nav.open(RomPages.localOnly({ lo.paths.values.toList() }, { p ->
                lo.remove(p)
                romUi.store.editLocalOnly { it.remove(p) }
                state.localOnlyCount = lo.paths.size
            }, { leave(this) }))
        }

        override fun openNeedsYou(nav: PageNav) =
            nav.open(RomPages.needsYou(romUi.prefs.needsYou, { romUi.showServerLibrary() }, { leave(this) }))

        // -------------------------------------------------------------------------------------- transfers

        override fun openTransfers(nav: PageNav) {
            val c = activity.applicationContext
            val queue = RomRuntime.queue(c)
            var items: List<RomQueueItem> = emptyList()
            fun read() {
                // Reading the Transfers page clears the status icon's cross.
                RomRuntime.live.update { it.copy(failedSinceOpened = false) }
                items = queue.snapshot()
            }
            read()
            nav.open(RomPages.transfers({ items }, open = { qi ->
                open(RomPages.transfer(qi, object : RomTransferActions {
                    private fun done(nav: PageNav) { read(); nav.back() }
                    override fun pause(nav: PageNav) { queue.pauseItem(qi.id); done(nav) }
                    override fun resume(nav: PageNav) {
                        queue.resumeItem(qi.id)
                        RomRuntime.own.addGame(queue.snapshot(), qi) // a choice about this game
                        romUi.startTransfers()
                        done(nav)
                    }
                    override fun retry(nav: PageNav) {
                        queue.retry(qi.id)
                        RomRuntime.own.addGame(queue.snapshot(), qi) // a choice about this game
                        romUi.startTransfers()
                        done(nav)
                    }
                    override fun cancel(nav: PageNav) { RomRuntime.cancelItem(c, qi.id); done(nav) }
                }))
            }, clearFinished = { queue.clearFinished(); read() }, cancelAll = { RomRuntime.cancelAll(c); read() }))
        }
    }
}
