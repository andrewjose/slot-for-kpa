package fyi.slot.konkr.setup.android

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.roms.android.RomRuntime
import fyi.slot.konkr.roms.android.RomUi
import fyi.slot.konkr.saves.cloud.android.CloudUi
import fyi.slot.konkr.setup.SetupActions
import fyi.slot.konkr.setup.SetupChoice
import fyi.slot.konkr.setup.SetupDriver
import fyi.slot.konkr.setup.SetupEnv
import fyi.slot.konkr.setup.SetupFacts
import fyi.slot.konkr.setup.SetupFlow
import fyi.slot.konkr.setup.SetupFolder
import fyi.slot.konkr.setup.SetupListing
import fyi.slot.konkr.setup.SetupName
import fyi.slot.konkr.setup.SetupPages
import fyi.slot.konkr.setup.SetupProbe
import fyi.slot.konkr.setup.SetupServer
import fyi.slot.konkr.setup.SetupStep
import fyi.slot.konkr.setup.SetupText
import fyi.slot.konkr.setup.SetupTransfers
import fyi.slot.konkr.ui.Notice
import fyi.slot.konkr.ui.NoticeKind
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageHost

/**
 * Guided setup on Android (docs/round-b-spec/SPEC.md G): the window, the folder picker and the calls into Cloud Saves
 * and ROM Sync. [SetupDriver] decides what happens. It owns no engine and stores only whether the setup was declined or
 * finished and step 4's answer; the account goes through Cloud Saves into its private preferences. UI thread only.
 */
internal class SetupUi(
    private val activity: Activity,
    private val uiHandler: Handler,
    private val cloudUi: CloudUi,
    private val romUi: RomUi,
    private val romFolder: () -> SetupFolder,
    private val anyRomFolder: () -> Boolean,
    private val chooseRomFolder: () -> Unit,
    /** A scan runs, or a scanned library waits to be shown. */
    private val libraryBusy: () -> Boolean,
) {
    private val store = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val env = object : SetupEnv {
        override fun server() = cloudUi.prefs.let { SetupServer(it.url, it.user, it.password.isNotEmpty(), it.deviceName) }
        override fun folder() = romFolder()
        override fun metered() = romUi.prefs.wifiOnly && !RomRuntime.onUnmetered(activity.applicationContext)
        override var choice: SetupChoice?
            get() = SetupChoice.parse(store.getString(KEY_CHOICE, null))
            set(value) = store.edit().putString(KEY_CHOICE, value?.name).apply()
        override var done: Boolean
            get() = store.getBoolean(KEY_DONE, false)
            set(value) = store.edit().putBoolean(KEY_DONE, value).apply()
        override fun probe(wake: Boolean, then: (SetupProbe) -> Unit) = cloudUi.setupProbe(wake, then)
        override fun lookUpName(then: (SetupName) -> Unit) = cloudUi.setupNameLookup(then)
        override fun listing(then: (SetupListing, Long) -> Unit) {
            romUi.setupListing(then)
        }
        override fun queue(choice: SetupChoice, then: (String?) -> Unit) {
            romUi.setupQueue(choice, then)
        }
        override fun sync(then: (Boolean) -> Unit) = cloudUi.setupSync(then)
        override fun transfers(): SetupTransfers = romUi.setupTransfers().let {
            it.copy(busy = it.busy || libraryBusy(), savesRestored = cloudUi.savesRestored, waiting = cloudUi.waitingCount)
        }
        override fun finished(games: Int, saves: Int) {
            Log.i(TAG, "Setup done: $games games, $saves saves")
            SlotNotice.post(Notice(NoticeKind.NOTICE, SetupText.DONE_TITLE, SetupText.doneLine(games, saves), kept = true))
        }
    }

    private val driver = SetupDriver(env) { refresh() }

    private var host: SlotPageHost? = null
    /** The step page in the window, its step and what it was last drawn from. */
    private var page: SlotPage? = null
    private var step: SetupStep? = null
    private var drawn: SetupFacts? = null
    private var ticking = false
    private var offered = false

    private val tick = Runnable {
        ticking = false
        refresh()
    }

    /**
     * The shelf is in front and idle; cheap, asked over and over. Shows the welcome page once per start in a build with
     * a server preset. True: the setup has the screen, or just took it.
     */
    fun onShelfIdle(): Boolean {
        if (host?.isShowing == true) return true
        if (offered) return false
        offered = true
        if (store.getBoolean(KEY_DECLINED, false) || env.done || anyRomFolder()) return false
        if (!SetupFlow.shouldOffer(cloudUi.setupPreset() != null, folderChosen = false, done = false, declined = false)) return false
        val welcome = SetupPages.welcome(actions)
        page = null
        step = null
        newHost().open(welcome)
        return true
    }

    /** Library > Set Up From Server: straight to the first step that is not done. */
    fun open() {
        if (host?.isShowing == true || !alive()) return
        driver.reopen()
        start()
    }

    /** The ROM folders changed, above all when the picker came back. */
    fun onFoldersChanged() {
        driver.folderChanged()
        if (host != null || driver.working) refresh()
    }

    private fun alive() = !activity.isDestroyed && !activity.isFinishing

    private fun newHost(): SlotPageHost {
        lateinit var made: SlotPageHost
        made = SlotPageHost(activity, onClosed = { if (host === made) host = null })
        host = made
        return made
    }

    private fun start() {
        page = null
        step = null
        if (host == null) newHost()
        refresh()
    }

    /** Looks at the real state, moves on and draws. */
    private fun refresh() {
        if (!alive()) return
        try {
            driver.advance(SystemClock.elapsedRealtime())
            draw()
        } catch (e: Exception) {
            Log.w(TAG, "Setup step failed: " + e.javaClass.simpleName)
        }
        val more = host != null || driver.working
        if (more && !ticking) {
            ticking = true
            uiHandler.postDelayed(tick, TICK_MS)
        }
    }

    private fun draw() {
        val window = host ?: return
        val shown = page
        // Another page is over the step (the form of EDIT, LET ME CHOOSE): it is left alone.
        if (shown != null && !window.isCurrent(shown)) return
        val now = driver.shown()
        if (shown != null && now == step) {
            // The form is what the player types into: never rebuilt behind them.
            if (now == SetupStep.SERVER) return
            val facts = driver.facts()
            if (facts != drawn) {
                drawn = facts
                window.update()
            }
            return
        }
        val next = if (now == SetupStep.SERVER) serverPage(over = false) else SetupPages.step(now, { driver.facts() }, actions)
        if (window.isShowing) window.replace(next) else window.open(next)
        page = next
        step = now
        drawn = driver.facts()
    }

    /** Step 1, the Cloud Saves account form; [over]: opened by EDIT on top of the check, so CANCEL comes back to it. */
    private fun serverPage(over: Boolean): SlotPage {
        val form = cloudUi.accountForm()
        return SetupPages.server(form, Build.MODEL ?: "") {
            if (cloudUi.saveForm(form) == null) {
                driver.serverSaved()
                if (over) host?.back()
                refresh()
            }
        }
    }

    private fun close() {
        val window = host
        host = null
        page = null
        step = null
        window?.close()
    }

    private val actions = object : SetupActions {
        override fun start() {
            driver.reopen()
            // The welcome page is replaced by the first step.
            page = null
            refresh()
        }

        override fun folderOnly() {
            store.edit().putBoolean(KEY_DECLINED, true).apply()
            close()
            chooseRomFolder()
        }

        override fun notNow() {
            store.edit().putBoolean(KEY_DECLINED, true).apply()
            close()
        }

        override fun back(from: SetupStep) {
            if (driver.back(from)) refresh() else close()
        }

        override fun retry() {
            driver.retry()
            refresh()
        }

        override fun editServer() {
            host?.open(serverPage(over = true))
        }

        override fun openTailscale() {
            romUi.openTailscale()
        }

        override fun sameDevice() {
            driver.nameAnswered()
            refresh()
        }

        override fun useName(name: String) {
            cloudUi.setupDeviceName(name)
            driver.nameAnswered()
            refresh()
        }

        override fun chooseFolder() = chooseRomFolder()

        override fun choose(choice: SetupChoice) {
            driver.choose(choice)
            // From LET ME CHOOSE: back to the step first, then on to the next.
            val shown = page
            val window = host
            if (window != null && shown != null && !window.isCurrent(shown)) window.back()
            refresh()
        }

        override fun letMeChoose(nav: PageNav) {
            val offer = (driver.facts().listing as? SetupListing.Ready)?.offer ?: return
            nav.open(SetupPages.choose(offer, { driver.facts().freeBytes }, this))
        }

        override fun mode(dir: String): RomMode = romUi.prefs.mode(dir)

        override fun setMode(dir: String, mode: RomMode) = romUi.prefs.setMode(dir, mode)

        override fun leave() = close()
    }

    private companion object {
        const val TAG = "SlotSetup"
        /** The app's own preferences (MainActivity's file). */
        const val PREFS = "slot_konkr_library"
        const val KEY_DECLINED = "setup_declined"
        const val KEY_DONE = "setup_done"
        const val KEY_CHOICE = "setup_choice"
        const val TICK_MS = 1_000L
    }
}
