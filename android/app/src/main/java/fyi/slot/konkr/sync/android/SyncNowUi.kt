package fyi.slot.konkr.sync.android

import android.app.Activity
import android.os.Handler
import fyi.slot.konkr.roms.android.RomRuntime
import fyi.slot.konkr.roms.android.RomUi
import fyi.slot.konkr.saves.cloud.Reach
import fyi.slot.konkr.saves.cloud.android.CloudNotices
import fyi.slot.konkr.saves.cloud.android.CloudUi
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import fyi.slot.konkr.sync.RequestPart
import fyi.slot.konkr.sync.RomPart
import fyi.slot.konkr.sync.SavesPart
import fyi.slot.konkr.sync.SyncActivity
import fyi.slot.konkr.sync.SyncDetails
import fyi.slot.konkr.sync.SyncDetailsPage
import fyi.slot.konkr.sync.SyncDetailsText
import fyi.slot.konkr.sync.SyncNowPages
import fyi.slot.konkr.sync.SyncNowParts
import fyi.slot.konkr.sync.SyncNowRefusal
import fyi.slot.konkr.sync.SyncNowRun
import fyi.slot.konkr.sync.SyncNowState
import fyi.slot.konkr.sync.SyncNowText
import fyi.slot.konkr.sync.SyncSource
import fyi.slot.konkr.sync.SyncText
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageHost
import java.lang.ref.WeakReference

/** MENU > Sync Now: the page and the run behind it ([SyncNowRun]). Everything on the UI thread. */
internal class SyncNowUi(
    private val activity: Activity,
    private val cloudUi: CloudUi,
    private val romUi: RomUi,
    private val uiHandler: Handler,
    private val isPlaying: () -> Boolean,
) {
    companion object {
        private var current = WeakReference<SyncNowUi>(null)

        private fun active(): SyncNowUi? = current.get()?.takeIf { it.alive() && it.run.running }

        /** A run is going on: the two SYNC NOW rows of the feature pages wait for it. */
        val running: Boolean get() = active() != null

        fun cancelRunning() {
            active()?.run?.cancel()
        }
    }

    private var host: SlotPageHost? = null
    private var page: SlotPage? = null

    private val run: SyncNowRun = SyncNowRun(object : SyncNowParts {
        override fun refusal(): SyncNowRefusal? {
            val prefs = cloudUi.prefs
            return SyncNowRefusal.of(
                playing = isPlaying(),
                setUp = prefs.url.isNotEmpty() && prefs.user.isNotEmpty(),
                modeOn = prefs.enabled,
                addressOk = CloudUiText.urlProblem(prefs.url) == null,
                network = Reach.hasNetwork(RomRuntime.networks(activity.applicationContext)),
            )
        }

        override fun saves(over: (SavesPart) -> Unit) = cloudUi.syncForAll(over)
        override fun roms(cancelled: () -> Boolean, then: (RomPart, RequestPart) -> Unit) = romUi.syncNowPart(cancelled, then)
        override fun cancelSaves(): Boolean = cloudUi.cancelForAll()
        override fun recount() = cloudUi.recount()

        override fun ended(state: SyncNowState) {
            val shown = page
            val h = host
            if (shown != null && h != null && h.isCurrent(shown)) h.update()
            else toast(CloudNotices.news(SyncNowText.TITLE, SyncNowText.line(state)))
        }
    })

    /** DETAILS, while it is open. */
    private var details: SlotPage? = null

    private val ticker = object : Runnable {
        override fun run() {
            val h = host ?: return
            if (!alive() || !h.isShowing) return
            val below = details
            val reading = below != null && h.isCurrent(below)
            val shown = page
            if (reading || (shown != null && h.isCurrent(shown))) h.update()
            // once more after the run, so that the count of DIDN'T SYNC catches up
            if (reading || this@SyncNowUi.run.running) uiHandler.postDelayed(this, 1_000L)
        }
    }

    private val actions = object : SyncNowPages.Actions {
        override fun sync() = start()
        override fun cancel() {
            run.cancel()
            host?.update()
        }
        override fun problems() = cloudUi.showProblems()
        override fun details(nav: PageNav) {
            cloudUi.recount() // the list of what is still to be sent, counted off the UI thread
            val p = SyncDetailsPage.page(::facts)
            details = p
            nav.open(p)
            tick()
        }
    }

    /** UI action 67: the page, with a run started at once (the one that is going on already, when there is one). */
    fun open() {
        if (!alive()) return
        current = WeakReference(this)
        val h = host?.takeIf { it.isShowing } ?: SlotPageHost(activity).also { host = it }
        val p = SyncNowPages.page(::view, actions)
        page = p
        h.open(p)
        start()
    }

    private fun start() {
        run.start()
        host?.update()
        tick()
    }

    private fun tick() {
        uiHandler.removeCallbacks(ticker)
        uiHandler.postDelayed(ticker, 1_000L)
    }

    /** For DETAILS, from memory only: it is read every second on the UI thread. */
    private fun facts(): SyncDetails {
        val context = activity.applicationContext
        val prefs = cloudUi.prefs
        return SyncDetails(
            cloudWork = SyncActivity.current(SyncSource.CLOUD)?.let { SyncText.line(it) },
            checkingRoms = RomRuntime.checking.get() > 0,
            live = RomRuntime.live.get(),
            wait = RomRuntime.waitReason(context),
            playing = isPlaying(),
            running = run.running,
            queue = RomRuntime.queue(context).snapshot(),
            uploads = cloudUi.pendingUploads(),
            log = Log.recent.newestFirst(),
            secrets = prefs.logSecrets() + prefs.url + prefs.user,
            names = SyncDetailsText.names(prefs.url, prefs.user),
        )
    }

    private fun view(): SyncNowPages.View = SyncNowPages.View(
        line = SyncNowText.line(run.shown(SyncActivity.current()?.let { SyncText.line(it) })),
        running = run.running,
        didntSync = cloudUi.didntSyncCount(),
    )

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    private fun toast(text: String) {
        if (alive()) SlotNotice.show(text)
    }
}
