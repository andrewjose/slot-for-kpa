package fyi.slot.konkr.roms.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import fyi.slot.konkr.sync.RequestPart
import fyi.slot.konkr.sync.RomPart
import fyi.slot.konkr.roms.RomQState
import fyi.slot.konkr.roms.RomWait
import fyi.slot.konkr.RomFolders
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.SlotTransitions
import fyi.slot.konkr.roms.RomAction
import fyi.slot.konkr.roms.RomAutoPolicy
import fyi.slot.konkr.roms.RomCheckShows
import fyi.slot.konkr.roms.RomPassResult
import fyi.slot.konkr.saves.cloud.Reach
import fyi.slot.konkr.roms.RomFailCause
import fyi.slot.konkr.roms.RomFirstPush
import fyi.slot.konkr.roms.RomNow
import fyi.slot.konkr.roms.romKey
import fyi.slot.konkr.roms.serverShelfDirs
import fyi.slot.konkr.roms.RomPages
import fyi.slot.konkr.roms.RomRequestProcessor
import fyi.slot.konkr.roms.RomRun
import fyi.slot.konkr.roms.RomServerIndexCache
import fyi.slot.konkr.roms.RomStatusHub
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomSyncPrefs
import fyi.slot.konkr.roms.RomSyncStore
import fyi.slot.konkr.roms.RomUiText
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.setup.SetupChoice
import fyi.slot.konkr.setup.SetupFlow
import fyi.slot.konkr.setup.SetupListing
import fyi.slot.konkr.setup.SetupPick
import fyi.slot.konkr.setup.SetupServerFiles
import fyi.slot.konkr.setup.SetupTransfers
import java.lang.ref.WeakReference
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotPageHost

/**
 * ROM Sync's UI wiring (40-app.md 2, WP-12): the three Library pages, the dialogs and the toasts. Planning, listing,
 * enqueueing and the request host live in [RomSyncCore] ([core], application context only, shared with the job and
 * the service, FIX-KOTLIN E); this class only adds what needs the Activity. Hooks that outlive the Activity hold it
 * through a [WeakReference]. It reuses the Cloud Saves account ([cloudPrefs]) and has no account of its own. Every
 * failure is logged and swallowed like CloudUi; credentials are never logged.
 *
 * Threads: the UI thread only builds dialogs. Network, scanning and planning run on a single thread
 * ("slot-rom-ui"); the transfers run in RomTransferService.
 *
 * CI-unverified: this Android class is not compiled or run locally.
 */
internal class RomUi(
    private val activity: Activity,
    /** Not used by ROM Sync any more (test4, 7f: Clean Up runs on "slot-rom-ui"); kept so MainActivity's call stays. */
    @Suppress("unused") private val gameLoader: Executor,
    private val uiHandler: Handler,
    private val isPlaying: () -> Boolean,
    private val cloudPrefs: CloudPrefs,
    /** Every ROM folder the library scans (MainActivity.romRoots); the core reads the same preferences itself. */
    @Suppress("unused") private val romRoots: () -> List<RomFolders.Root>,
    /** Asks the library to rescan (a quiet scan on its own thread). */
    private val rescan: () -> Unit,
    /** Opens the Cloud Saves page (UI action 57). */
    private val openCloudSaves: () -> Unit,
    /** Opens the ROM folder picker (Library > ROM Folder), or null when the caller has none. */
    private val chooseRomFolder: (() -> Unit)? = null,
) {
    private val ctx: Context = activity.applicationContext

    /** The planning side (one per process). */
    val core: RomSyncCore = RomRuntime.core(ctx)
    val prefs: RomSyncPrefs get() = core.prefs
    val store: RomSyncStore get() = core.store

    private val net: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-rom-ui").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
    }

    private val cleanUp: RomCleanUpPage by lazy {
        // Its server fetch and deletes run on ROM Sync's own thread, never on the game loader (test4, 7f).
        RomCleanUpPage(
            activity, net, uiHandler, store,
            { cloudPrefs.url },
            { core.fetchListing() },
            { path -> ignoreSet().check(path, false).ignored },
            { rescan() },
        )
    }

    private val settings: RomSettingsPage by lazy { RomSettingsPage(activity, this) }

    /** True when a Cloud Saves server is set up and Cloud Saves is not Off (one rule: [RomSyncCore.configured]). */
    fun configured(): Boolean = core.configured()

    // ------------------------------------------------------------------------------------------ app start

    /** Called once from MainActivity: sets the hooks, schedules the job, checks the server. Never throws. */
    fun start() {
        try {
            val core = core
            RomStatusHub.source = { RomRuntime.live.get() }
            RomStatusHub.enabled = { core.configured() }
            val me = WeakReference(this)
            RomSyncHooks.batchFinished = { touched -> me.get()?.onBatchFinished(touched) }
            ServerLibraryHooks.onOpened = { _ -> try { core.refreshRequests() } catch (e: Exception) { Log.w(TAG, "request check failed: " + e.javaClass.simpleName) } }
            core.reportSent = { me.get()?.onReportSent() }
            RomSyncJobs.schedule(ctx)
            front = true
            armReports(REPORT_MS)
            kick(RomAutoPolicy.Trigger.START)
        } catch (e: Exception) {
            Log.w(TAG, "ROM Sync start failed: " + e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------------------------------ triggers (T4)

    private val policy = RomAutoPolicy(SystemClock::elapsedRealtime)
    private val timer = Runnable { kick(RomAutoPolicy.Trigger.TIMER) }

    /** slot came to the front. All triggers return at once; any thread. */
    fun onForeground() {
        front = true
        armReports(REPORT_MS)
        kick(RomAutoPolicy.Trigger.RESUME)
    }

    /** onPause: no retry timer while slot is not in front. */
    fun onBackground() {
        front = false
        ui {
            policy.background()
            uiHandler.removeCallbacks(timer)
            uiHandler.removeCallbacks(reportTimer)
        }
    }

    // ------------------------------------------------------------------------------------------ debug requests

    /** slot is in front: from [start] or [onForeground] to [onBackground]. */
    @Volatile private var front = false
    private val reportTimer = Runnable { lookForRequests() }

    private fun armReports(ms: Long) = ui {
        uiHandler.removeCallbacks(reportTimer)
        if (front && alive()) uiHandler.postDelayed(reportTimer, ms)
    }

    /**
     * Answer Debug Requests: while slot is in front and no game runs, one conditional read of the request queue a
     * minute, so that the PC does not wait for the next start. Off, or Cloud Saves Off: no request at all.
     */
    private fun lookForRequests() {
        if (!prefs.remoteReport || !configured()) { armReports(REPORT_MS); return }
        runNet {
            var ok = false
            try {
                ok = !front || isPlaying() || !hasNetwork() || refreshRequests()
            } finally {
                armReports(if (ok) REPORT_MS else REPORT_RETRY_MS)
            }
        }
    }

    private fun onReportSent() {
        if (front) toast(RomUiText.reportSent())
    }

    /** A network (or the VPN) came back. */
    fun onNetwork() = kick(RomAutoPolicy.Trigger.NETWORK)

    /** A game was ejected: what waited for it runs now. */
    fun onGameEnded() = kick(RomAutoPolicy.Trigger.GAME_ENDED)

    /** Set when the folder picker was opened from Sync Now's page (elapsed ms). */
    @Volatile private var recheckAsked: Long? = null

    /** The ROM folders changed. */
    fun onFoldersChanged() {
        val asked = recheckAsked
        recheckAsked = null
        if (asked != null && SystemClock.elapsedRealtime() - asked < RECHECK_MS) checkNow {}
        else kick(RomAutoPolicy.Trigger.FOLDERS_CHANGED)
    }

    private fun hasNetwork(): Boolean = Reach.hasNetwork(RomRuntime.networks(ctx))

    /** The queue first (whether a check is due or not), then requests, then the check when the policy says so. */
    private fun kick(trigger: RomAutoPolicy.Trigger) {
        runNet {
            if (!configured()) return@runNet
            val queue = RomRuntime.queue(ctx)
            val playing = isPlaying()
            val network = hasNetwork()
            val (open, _) = queue.counts()
            if (!playing) {
                core.resumeSpacePaused()
                if (queue.hasRunnable() && RomRuntime.waitReason(ctx) == null) startTransfers()
                if (network) {
                    try { refreshRequests() } catch (e: Exception) { Log.w(TAG, "request check failed: " + e.javaClass.simpleName) }
                }
            }
            // files that failed on the network count as work: the network's return is what they wait for
            follow(policy.on(trigger, playing, network, open > 0 || queue.hasRetryable()), trigger == RomAutoPolicy.Trigger.START)
        }
    }

    /** On "slot-rom-ui". */
    private fun follow(next: RomAutoPolicy.Next, atStart: Boolean) {
        when (next) {
            RomAutoPolicy.Next.Now -> runPass(atStart)
            is RomAutoPolicy.Next.In -> ui {
                uiHandler.removeCallbacks(timer)
                if (alive()) uiHandler.postDelayed(timer, next.ms)
            }
            RomAutoPolicy.Next.None -> {}
        }
    }

    private fun runPass(atStart: Boolean) {
        if (isPlaying()) {
            follow(policy.on(RomAutoPolicy.Trigger.TIMER, true, hasNetwork()), false)
            return
        }
        // Wi-Fi Only, Only While Charging and Pause apply as before.
        if (RomRuntime.waitReason(ctx) != null) {
            policy.skipped()
            return
        }
        var result = RomAutoPolicy.Result.FAILED
        try {
            result = core.pass(manual = false, start = true).policyResult()
        } catch (e: Exception) {
            Log.w(TAG, "check failed: " + e.javaClass.simpleName)
        }
        follow(policy.ended(result), false)
        // Automatic passes never open a page; a waiting request is still asked about at the start.
        if (atStart) ui { askPendingRequest() }
    }

    fun openTailscale() = ui {
        val intent = activity.packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
        try {
            if (intent == null) toast(RomUiText.tailscaleOpenFailed()) else activity.startActivity(intent)
        } catch (e: Exception) {
            toast(RomUiText.tailscaleOpenFailed())
        }
    }

    /** The request check for the Server Library (also wired as `ServerLibraryHooks.onOpened`). */
    fun onServerLibraryOpened() {
        try { core.refreshRequests() } catch (e: Exception) { Log.w(TAG, "request check failed: " + e.javaClass.simpleName) }
    }

    private fun onBatchFinished(touched: Set<String>) {
        Log.i(TAG, "batch finished: " + touched.joinToString(","))
        ui { if (alive()) rescan() }
    }

    // ------------------------------------------------------------------------------------------ guided setup

    /** Step 4's list: the server's games, the saves there and the free space. [then] on the UI thread. */
    fun setupListing(then: (SetupListing, Long) -> Unit) = runNet {
        var result: Pair<SetupListing, Long> = Pair(SetupListing.Failed(SETUP_NO_LIST), -1L)
        try {
            result = readOffer().let { Pair(it.listing, it.freeBytes) }
        } finally {
            ui { then(result.first, result.second) }
        }
    }

    /**
     * Sets the system modes of [choice] and queues its games (LET ME CHOOSE stored its modes as they were picked).
     * [then] on the UI thread: null, or why nothing could be queued.
     */
    fun setupQueue(choice: SetupChoice, then: (String?) -> Unit) = runNet {
        var failure: String? = "The downloads couldn't be queued."
        try {
            failure = queueChoice(choice)
        } finally {
            ui { then(failure) }
        }
    }

    private fun queueChoice(choice: SetupChoice): String? {
        if (choice == SetupChoice.NOTHING) return null
        if (!configured()) return SETUP_OFF
        if (choice == SetupChoice.CHOOSE) {
            val r = core.pass(manual = false, start = true)
            return r.cause?.let { it.text + "." }
        }
        val read = readOffer()
        val offer = (read.listing as? SetupListing.Ready)?.offer ?: return (read.listing as SetupListing.Failed).sentence
        for ((dir, mode) in SetupFlow.modes(choice, offer)) prefs.setMode(dir, mode)
        val ids = if (choice == SetupChoice.EVERYTHING) offer.everything.unitIds else offer.withSaves.unitIds
        if (ids.isNotEmpty()) {
            val p = core.plan(RomRun.SYNC, null, ids, read.cache, true)
            core.enqueue(p, null)
            core.startTransfers()
            // A ROM here that differs from the server's is never renamed by the setup.
            val left = p.plan.needsYou
            prefs.addNeedsYou(left)
            if (left.isNotEmpty()) toast(RomUiText.needsYou(left.size))
        }
        return null
    }

    private class SetupRead(val listing: SetupListing, val freeBytes: Long = -1L, val cache: RomServerIndexCache? = null)

    private fun readOffer(): SetupRead {
        if (!configured()) return SetupRead(SetupListing.Failed(SETUP_OFF))
        val (cache, fresh) = core.listing()
        if (cache == null || !fresh) {
            val cause = prefs.lastFailCause
            return SetupRead(SetupListing.Failed(cause?.let { it.text + "." } ?: SETUP_NO_LIST,
                tailscale = cause == RomFailCause.TAILSCALE))
        }
        val api = RomRuntime.api(ctx) ?: return SetupRead(SetupListing.Failed(SETUP_OFF))
        val saves = SetupServerFiles.saves { api.propfind(it, 1) }
            ?: return SetupRead(SetupListing.Failed("The server's saves can't be listed."))
        val data = cache.data()
        val device = core.deviceFolders(data, true)
        val here = device.gather(ctx, serverShelfDirs(data.files)) { true }.local.mapTo(HashSet()) { romKey(it.path) }
        var free = -1L
        for (folder in device.folders.values) {
            val bytes = try { RomRuntime.files(ctx).sinkFor(folder.target("x")).freeBytes() } catch (e: Exception) { -1L }
            if (bytes >= 0 && (free < 0 || bytes < free)) free = bytes
        }
        return SetupRead(SetupListing.Ready(SetupPick.offer(data, saves, here)), free, cache)
    }

    /** The queue for the setup's progress page: cheap, the UI thread asks every second. */
    fun setupTransfers(): SetupTransfers {
        val queue = RomRuntime.queue(ctx)
        val items = queue.snapshot()
        val open = queue.counts().first
        val line = if (open > 0) RomNow.line(null, RomRuntime.live.get(), RomRuntime.work(ctx), false, true, wait = null, checkedRecently = true) else ""
        return SetupTransfers(items = items, busy = RomRuntime.queueGate.get(), romNow = line)
    }

    // ------------------------------------------------------------------------------------------ small helpers

    fun ui(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) block() else uiHandler.post { block() }
    }

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    fun toast(text: String) = ui {
        if (alive()) SlotNotice.show(text)
    }

    fun runNet(block: () -> Unit) {
        net.execute {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "background step failed: " + e.javaClass.simpleName)
            }
        }
    }

    fun ignoreSet() = core.ignoreSet()

    fun serverRules(): String = core.serverRules()

    // ------------------------------------------------------------------------------------------ the three pages

    /** UI action 61: Library > ROM Sync > Sync Settings. */
    fun showSettings() {
        if (!configured()) { notConfigured(); return }
        settings.show()
    }

    /** UI action 62: the Server Library (WP-13's activity, found by name so both branches merge cleanly). */
    fun showServerLibrary() {
        if (!configured()) { notConfigured(); return }
        try {
            val cls = Class.forName("fyi.slot.konkr.roms.android.ServerLibraryActivity")
            activity.startActivity(Intent(activity, cls))
            SlotTransitions.open(activity)
        } catch (e: ClassNotFoundException) {
            toast(RomUiText.serverLibraryMissing())
        } catch (e: Exception) {
            Log.w(TAG, "Cannot open the Server Library: " + e.javaClass.simpleName)
            toast(RomUiText.serverLibraryOpenFailed())
        }
    }

    /** UI action 63: Library > ROM Sync > Clean Up ROMs (WP-14's page; it always asks the server first). */
    fun showCleanUp() {
        if (!configured()) { notConfigured(); return }
        cleanUp.show()
    }

    /** The shared "Set up Cloud Saves and turn it on first" message with a button to the Cloud Saves page (action 57). */
    fun notConfigured() = ui {
        if (alive()) SlotPageHost(activity).open(RomPages.notConfigured(openCloudSaves))
    }

    // ------------------------------------------------------------------------------------------ planning (the core)

    fun fetchListing(): RomServerIndexCache? = core.fetchListing()

    fun plan(run: RomRun, systems: List<String>?, unitIds: Set<String>?, cache: RomServerIndexCache?, listingOk: Boolean): RomPlanned =
        core.plan(run, systems, unitIds, cache, listingOk)

    fun enqueue(p: RomPlanned, requestId: String?, filter: (RomAction) -> Boolean = { true }): Int = core.enqueue(p, requestId, filter = filter)

    /** Starts the transfer service for what was queued. */
    fun startTransfers() = core.startTransfers()

    // ------------------------------------------------------------------------------------------ passes

    /**
     * Sync Now (and the pass after a first-push answer): Andrew's own run (Wi-Fi-only and charging-only do not apply
     * once), which says what is missing (F2) and asks the first-push question. Call it on "slot-rom-ui".
     */
    private fun manualPass(): Int {
        if (!configured()) return 0
        var result = RomAutoPolicy.Result.FAILED
        try {
            val r = core.pass(manual = true, start = true)
            result = r.policyResult()
            show(r)
            return r.queued
        } finally {
            follow(policy.ended(result), false)
        }
    }

    private fun show(r: RomPassResult) {
        when (RomCheckShows.of(r)) {
            RomCheckShows.UNREACHABLE -> toast(RomUiText.checkFailed(r.cause))
            RomCheckShows.NO_FOLDER_PAGE -> page(RomPages.noFolder(::openFolderPicker))
            RomCheckShows.UNREADABLE_PAGE -> page(RomPages.folderUnavailable(r.unreadable, ::openFolderPicker))
            RomCheckShows.NO_SPACE -> toast(RomUiText.noSpace(r.neededBytes, r.freeBytes))
            RomCheckShows.ASK_FIRST_PUSH -> ui { askFirstPush(r.askFirstPush, 0) }
            RomCheckShows.NEEDS_YOU -> toast(RomUiText.needsYou(r.needsYou))
            RomCheckShows.NO_FOLDER_NOTICE -> toast(RomUiText.noFolderYet())
            RomCheckShows.NOTHING -> toast(if (r.allOff) RomUiText.allOff() else RomUiText.automaticNothing(true))
            RomCheckShows.QUIET -> {}
        }
    }

    private fun page(p: fyi.slot.konkr.ui.SlotPage) = ui {
        if (alive()) SlotPageHost(activity).open(p)
    }

    private fun openFolderPicker() {
        val choose = chooseRomFolder
        if (choose == null) { toast(RomUiText.noFolderYet()); return }
        recheckAsked = SystemClock.elapsedRealtime()
        choose()
    }

    /** Sync Now (ROM Sync page): a pass on the net thread, then a refresh of the request queue. */
    fun checkNow(then: () -> Unit) {
        runNet {
            try {
                refreshRequests()
                manualPass()
            } finally {
                ui { then() }
            }
        }
    }

    /**
     * The ROM half of MENU > Sync Now: the request queue, one pass, then the transfers. Nothing is opened or asked,
     * and Wi-Fi Only, Only While Charging and Pause apply, unlike ROM Sync's own SYNC NOW. [cancelled]: what has not
     * started is skipped. [then] on the UI thread, always.
     */
    fun syncNowPart(cancelled: () -> Boolean, then: (RomPart, RequestPart) -> Unit) {
        runNet {
            var roms = RomPart.NOT_CHECKED
            var requests = RequestPart.NONE
            try {
                if (!cancelled()) {
                    requests = try {
                        val r = core.refreshRequestsReport(start = false)
                        RequestPart(r.error != null, r.reportSent, r.reportWaits, r.started - r.asked)
                    } catch (e: Exception) {
                        Log.w(TAG, "request check failed: " + e.javaClass.simpleName)
                        RequestPart(notRead = true)
                    }
                }
                if (!cancelled()) {
                    roms = RomPart.NOT_READ
                    val r = core.pass(manual = false, start = false)
                    follow(policy.ended(r.policyResult()), false)
                    if (!cancelled()) startTransfers()
                    roms = romPart(r)
                }
            } finally {
                ui { then(roms, requests) }
            }
        }
    }

    private fun romPart(r: RomPassResult): RomPart {
        val open = RomRuntime.queue(ctx).snapshot().filter { it.state != RomQState.DONE && it.state != RomQState.FAILED }
        // Wi-Fi Only and the charger don't hold back what the player asked for on the ROM Sync page
        val wait = RomRuntime.waitReason(ctx)?.takeUnless { w ->
            (w == RomWait.WIFI || w == RomWait.CHARGING) && open.isNotEmpty() && open.all(RomRuntime.own::covers)
        }
        return RomPart(
            listRead = r.listingOk,
            allOff = r.allOff,
            open = open.size,
            wait = if (wait == null && open.all { it.state == RomQState.PAUSED }) RomWait.PAUSED else wait,
            chooseFolder = r.noFolder.isNotEmpty() || !r.anyFolder,
            unreadable = r.unreadable.isNotEmpty(),
            noSpace = r.blocked != null,
            needYou = r.needsYou,
            questions = r.askFirstPush.size,
            paused = RomRuntime.userPaused,
            failed = RomRuntime.queue(ctx).snapshot().count { it.state == RomQState.FAILED && it.error != "Cancelled" },
        )
    }

    /** The first-push question (30-operations.md 7.3), one system at a time; answering re-runs the pass. */
    private fun askFirstPush(asks: List<RomFirstPush>, i: Int) {
        if (i >= asks.size) { runNet { manualPass() }; return }
        if (!alive()) return
        val a = asks[i]
        val page = RomPages.firstPush(a.system, a.files.size, RomSyncPlan.fmt(a.bytes)) { ans ->
            runNet {
                core.answerFirstPush(a, ans)
                ui { askFirstPush(asks, i + 1) }
            }
        }
        SlotPageHost(activity).open(page)
    }

    // ------------------------------------------------------------------------------------------ requests

    fun processor(): RomRequestProcessor? = core.processor()

    /** Reads this device's request queue and starts what is new (40-app.md 7). */
    fun refreshRequests(): Boolean = core.refreshRequests()

    /** Shows the first request that waits for Do It or Dismiss, when slot is in front and no game runs. */
    fun askPendingRequest() {
        if (!alive() || isPlaying()) return
        val p = processor() ?: return
        val e = p.pendingConfirmations().firstOrNull() ?: return
        SlotPageHost(activity).open(RomPages.request(e.summary,
            doIt = { runNet { p.confirm(e.id); startTransfers() } },
            dismiss = { runNet { p.dismiss(e.id) } }))
    }

    // ------------------------------------------------------------------------------------------ data for the page

    /** The ROM Sync page's data. Scans the ROM folders: call it off the UI thread. */
    fun pageData(): RomPageData = core.pageData()

    private companion object {
        const val TAG = "RomUi"
        /** Debug requests: between two reads, and after one that failed. */
        const val REPORT_MS = 60_000L
        const val REPORT_RETRY_MS = 5L * 60 * 1000
        const val RECHECK_MS = 10L * 60 * 1000
        const val SETUP_OFF = "Cloud Saves is Off. Turn it on in Cloud Saves."
        const val SETUP_NO_LIST = "The server's list can't be read."
    }
}
