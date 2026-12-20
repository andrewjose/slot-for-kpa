package fyi.slot.konkr.roms.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import fyi.slot.konkr.RomFolders
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.SlotModalDialog
import fyi.slot.konkr.SlotToast
import fyi.slot.konkr.SlotTransitions
import fyi.slot.konkr.roms.RomAction
import fyi.slot.konkr.roms.RomFirstPush
import fyi.slot.konkr.roms.RomRequestProcessor
import fyi.slot.konkr.roms.RomRun
import fyi.slot.konkr.roms.RomServerIndexCache
import fyi.slot.konkr.roms.RomStatusHub
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomSyncPrefs
import fyi.slot.konkr.roms.RomSyncStore
import fyi.slot.konkr.roms.RomUiText
import fyi.slot.konkr.saves.cloud.CloudPrefs
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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

    /** Called once from MainActivity: sets the hooks, schedules the job, answers waiting requests. Never throws. */
    fun start() {
        try {
            val core = core
            RomStatusHub.source = { RomRuntime.live.get() }
            RomStatusHub.enabled = { core.configured() }
            val me = WeakReference(this)
            RomSyncHooks.batchFinished = { touched -> me.get()?.onBatchFinished(touched) }
            core.onMessage = { text -> me.get()?.toast(text) }
            ServerLibraryHooks.onOpened = { _ -> try { core.refreshRequests() } catch (e: Exception) { Log.w(TAG, "request check failed: " + e.javaClass.simpleName) } }
            RomSyncJobs.schedule(ctx)
            if (!configured()) return
            net.execute {
                try {
                    refreshRequests()
                    val last = prefs.lastCheckMs
                    val due = last == null || System.currentTimeMillis() - last > RomSyncJobs.PERIOD_MS
                    if (due && RomRuntime.waitReason(ctx) == null && !isPlaying()) automaticPass(manual = false)
                    ui { askPendingRequest() }
                } catch (e: Exception) {
                    Log.w(TAG, "start check failed: " + e.javaClass.simpleName)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ROM Sync start failed: " + e.javaClass.simpleName)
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

    // ------------------------------------------------------------------------------------------ small helpers

    fun ui(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) block() else uiHandler.post { block() }
    }

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    fun toast(text: String) = ui {
        if (alive()) SlotToast.makeText(activity, text, Toast.LENGTH_LONG).show()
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

    /** UI action 61: Settings > Library > ROM Sync. */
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
            toast("The Server Library is not in this build.")
        } catch (e: Exception) {
            Log.w(TAG, "Cannot open the Server Library: " + e.javaClass.simpleName)
            toast("Couldn't open the Server Library.")
        }
    }

    /** UI action 63: Library > Clean Up ROMs (WP-14's page; it always asks the server first). */
    fun showCleanUp() {
        if (!configured()) { notConfigured(); return }
        cleanUp.show()
    }

    /** The shared "Set up Cloud Saves and turn it on first" message with a button to the Cloud Saves page (action 57). */
    fun notConfigured() = ui {
        if (alive()) {
            val d = SlotModalDialog(activity, RomUiText.TITLE, RomUiText.NOT_CONFIGURED)
            d.addButton("OPEN CLOUD SAVES") { d.dismiss(); openCloudSaves() }
            d.addButton("CLOSE") { d.dismiss() }
            d.show()
        }
    }

    // ------------------------------------------------------------------------------------------ planning (the core)

    fun fetchListing(): RomServerIndexCache? = core.fetchListing()

    fun plan(run: RomRun, systems: List<String>?, unitIds: Set<String>?, cache: RomServerIndexCache?, listingOk: Boolean): RomPlanned =
        core.plan(run, systems, unitIds, cache, listingOk)

    fun enqueue(p: RomPlanned, requestId: String?, filter: (RomAction) -> Boolean = { true }): Int = core.enqueue(p, requestId, filter)

    /** Starts the transfer service for what was queued. */
    fun startTransfers(manual: Boolean) = core.startTransfers(manual)

    // ------------------------------------------------------------------------------------------ passes

    /**
     * The automatic pass (40-app.md 6.1) through the core. [manual] is Check Now: it starts the service as Andrew's
     * own run (Wi-Fi-only and charging-only do not apply once), reports what happened and asks the first-push
     * question; a background pass never asks, it just does not push for that system yet.
     */
    fun automaticPass(manual: Boolean): Int {
        if (!configured()) return 0
        val r = core.pass(manual, start = true)
        if (manual) {
            if (!r.reachable) toast("The server can't be reached.")
            else if (r.askFirstPush.isNotEmpty()) ui { askFirstPush(r.askFirstPush, 0) }
            else if (r.queued == 0) toast(if (r.listingOk) "Nothing to transfer." else "The server list is out of date; only safe downloads were planned.")
        }
        return r.queued
    }

    /** Check Now (ROM Sync page): a pass on the net thread, then a refresh of the request queue. */
    fun checkNow(then: () -> Unit) {
        runNet {
            try {
                refreshRequests()
                automaticPass(manual = true)
            } finally {
                ui { then() }
            }
        }
    }

    /** The first-push question (30-operations.md 7.3), one system at a time; answering re-runs the pass. */
    private fun askFirstPush(asks: List<RomFirstPush>, i: Int) {
        if (i >= asks.size) { runNet { automaticPass(manual = true) }; return }
        if (!alive()) return
        val a = asks[i]
        val text = a.system.uppercase(Locale.ROOT) + ": " + a.files.size + " file(s) on this device are not on the server (" +
            RomSyncPlan.fmt(a.bytes) + "). Upload them so your other devices can get them?"
        val d = SlotModalDialog(activity, "UPLOAD NEW ROMS?", text, messageLines = 4)
        val answer = { ans: RomSyncPlan.FirstPushAnswer ->
            d.dismiss()
            runNet {
                core.answerFirstPush(a, ans)
                ui { askFirstPush(asks, i + 1) }
            }
        }
        d.addButton("NOT NOW") { answer(RomSyncPlan.FirstPushAnswer.NOT_NOW) }
        d.addButton("UPLOAD THEM") { answer(RomSyncPlan.FirstPushAnswer.UPLOAD) }
        d.addButton("KEEP THEM ON THIS DEVICE ONLY") { answer(RomSyncPlan.FirstPushAnswer.KEEP_LOCAL) }
        d.show()
    }

    // ------------------------------------------------------------------------------------------ requests

    fun processor(): RomRequestProcessor? = core.processor()

    /** Reads this device's request queue and starts what is new (40-app.md 7). */
    fun refreshRequests() = core.refreshRequests()

    /** Shows the first request that waits for Do It or Dismiss, when slot is in front and no game runs. */
    fun askPendingRequest() {
        if (!alive() || isPlaying()) return
        val p = processor() ?: return
        val e = p.pendingConfirmations().firstOrNull() ?: return
        val d = SlotModalDialog(activity, "REQUEST FROM ANOTHER MACHINE", e.summary, messageLines = 4)
        d.addButton("DO IT") { d.dismiss(); runNet { p.confirm(e.id); startTransfers(false) } }
        d.addButton("DISMISS") { d.dismiss(); runNet { p.dismiss(e.id) } }
        d.show()
    }

    // ------------------------------------------------------------------------------------------ data for the page

    /** The ROM Sync page's data. Scans the ROM folders: call it off the UI thread. */
    fun pageData(): RomPageData = core.pageData()

    private companion object {
        const val TAG = "RomUi"
    }
}
