package fyi.slot.konkr.saves.cloud.android

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.saves.Candidate
import fyi.slot.konkr.saves.CompositeSaveEvents
import fyi.slot.konkr.saves.FileSaveStore
import fyi.slot.konkr.saves.LaunchRestore
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.SaveEvents
import fyi.slot.konkr.saves.android.AndroidSaves
import fyi.slot.konkr.saves.android.SaveUi
import fyi.slot.konkr.saves.BackupInfo
import fyi.slot.konkr.saves.SaveNameCleanup
import fyi.slot.konkr.saves.android.SaveBackupsCloud
import fyi.slot.konkr.saves.cloud.ClockCheck
import fyi.slot.konkr.saves.cloud.CloudConflict
import fyi.slot.konkr.saves.cloud.PreviousSave
import fyi.slot.konkr.saves.cloud.StorageCheck
import fyi.slot.konkr.saves.cloud.CloudEvents
import fyi.slot.konkr.saves.cloud.CloudLayout
import fyi.slot.konkr.saves.cloud.CloudMarks
import fyi.slot.konkr.saves.cloud.CloudPages
import fyi.slot.konkr.saves.cloud.CloudStates
import fyi.slot.konkr.saves.cloud.ConflictReason
import fyi.slot.konkr.saves.cloud.ManualStateSync
import fyi.slot.konkr.saves.cloud.ResolveResult
import fyi.slot.konkr.saves.cloud.SaveCopy
import fyi.slot.konkr.saves.cloud.StateCopy
import fyi.slot.konkr.saves.cloud.StateIndex
import fyi.slot.konkr.saves.cloud.StateLayout
import fyi.slot.konkr.saves.cloud.CloudPreset
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.CloudStatusHub
import fyi.slot.konkr.saves.cloud.CancelScope
import fyi.slot.konkr.saves.cloud.CloudRuns
import fyi.slot.konkr.saves.cloud.SyncTimeouts
import fyi.slot.konkr.saves.cloud.CloudSync
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.KeyValueStore
import fyi.slot.konkr.saves.cloud.CloudProbe
import fyi.slot.konkr.saves.cloud.LaunchCheck
import fyi.slot.konkr.saves.cloud.LaunchMeter
import fyi.slot.konkr.saves.cloud.LaunchBudget
import fyi.slot.konkr.saves.cloud.NotCheckedWhy
import fyi.slot.konkr.saves.cloud.PreconditionProbe
import fyi.slot.konkr.saves.cloud.Redact
import fyi.slot.konkr.saves.cloud.Resolution
import fyi.slot.konkr.saves.cloud.SyncOutcome
import fyi.slot.konkr.saves.cloud.StateReport
import fyi.slot.konkr.saves.cloud.SyncReport
import fyi.slot.konkr.saves.cloud.WebDavApi
import fyi.slot.konkr.saves.cloud.WebDavClient
import fyi.slot.konkr.saves.cloud.valueOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import fyi.slot.konkr.ui.SlotAsk
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageHost

/** [KeyValueStore] over the private SharedPreferences file [CloudPrefs.FILE]. */
internal class SharedPrefsStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun putString(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }
    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/**
 * Cloud save sync on Android (task G, WG5): the Cloud Saves page (Library > Saves, UI
 * action 57), the first-sync plan, the Keep cloud / Keep this device / Keep both question, the
 * check before a launch, the push after an eject and the background sync after a library scan.
 *
 * Wiring (MainActivity):
 *  - action 57 -> [showPage];
 *  - `loadGameFromSaf`, on the game loader, right after SaveUi.restoreOnLaunch -> [beforeLaunch];
 *  - `drainPendingSaveFlush` with `"exited": true`, on the game loader -> [onGameExited];
 *  - after a library scan -> [afterLibraryScan];
 *  - app start -> `SlotLog.setSecrets(CloudUi.storedSecrets(context))`.
 *
 * Threads: all network work runs on [net] (one thread), except the launch check, which runs on
 * the game loader within its 2 s budget. Local file work of the sync engine goes through the
 * game loader ([localIo], re-entrant). Dialogs on the UI thread. Nothing here blocks a launch
 * for more than the cloud check (2 s) or a question the player is asked (120 s at most), and
 * every failure is logged and swallowed. Nothing syncs while a game runs or launches
 * ([isPlaying], the same LaunchWindow-aware test SaveUi uses).
 *
 * The account (server address, user, password) lives only in the private preferences file
 * [CloudPrefs.FILE]: not in SettingsBackup's copies, not in Export Saves.
 */
internal class CloudUi(
    private val activity: Activity,
    private val gameLoader: Executor,
    private val uiHandler: Handler,
    private val isPlaying: () -> Boolean,
    private val saveUi: SaveUi,
) {
    private val saves: AndroidSaves get() = saveUi.saves

    val prefs = CloudPrefs(
        SharedPrefsStore(activity.getSharedPreferences(CloudPrefs.FILE, Context.MODE_PRIVATE)),
        defaultDeviceName = Build.MODEL ?: "",
    )

    /** The network thread: every sync, test and background check. */
    private val net: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-cloud-sync").apply { priority = Thread.MIN_PRIORITY }
    }

    private val localIo = ExecutorLocalIo(gameLoader)

    private val cloudDir: File get() = File(activity.filesDir, "SaveCloud").apply { mkdirs() }

    private val marks: CloudMarks by lazy { CloudMarks(File(cloudDir, "marks.tsv")) }

    /** Cloud save states (3.0.18): the resume state after an eject, on its own thread. */
    val states: CloudStatesUi by lazy {
        CloudStatesUi(activity, gameLoader, uiHandler, isPlaying, saveUi, prefs,
            CloudStatePrefs(SharedPrefsStore(activity.getSharedPreferences(CloudPrefs.FILE, Context.MODE_PRIVATE))),
            backend = { anyMode -> engine(anyMode)?.let { it.dav to it.sync } },
            // MANUAL: states move only on SYNC NOW. OFF: CloudStatesUi.enabled needs prefs.configured.
            manualMode = { !prefs.automatic },
        )
    }

    /** `_replaced/` for games whose saves only live in slot. (no save folder). */
    private val replacedFallback: FileSaveStore by lazy { FileSaveStore(cloudDir) }

    /** G6: the server size was checked once this session. */
    private val storageChecked = AtomicBoolean(false)

    init {
        // The status bar's cloud icon shows only while sync is MANUAL or AUTOMATIC with a server set.
        CloudStatusHub.enabled = { prefs.configured }
        hookSaveBackups()
        applyPersonalPreset()
        // Learn the game loader's thread early (also re-learned by every hook that runs there).
        try {
            gameLoader.execute { localIo.markCurrentThread() }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: no game loader yet", e)
        }
    }

    /**
     * A personal build may carry assets/personal/cloud.json (server address, user, optional
     * password). Filled in once, only while the address is empty; absent in the published build.
     */
    private fun applyPersonalPreset() {
        try {
            if (prefs.presetApplied) return
            val text = try {
                activity.assets.open(CloudPreset.ASSET).use { String(it.readBytes(), Charsets.UTF_8) }
            } catch (e: java.io.IOException) {
                return // no preset asset: the normal case
            }
            if (prefs.applyPreset(CloudPreset.parse(text))) {
                Log.setSecrets(prefs.logSecrets()) // the preset may have set a password
                Log.i(TAG, "Cloud saves: personal preset applied")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: personal preset skipped")
        }
    }

    /**
     * G5: the per-game "CLOUD SYNC: ON / PAUSED" row of Save Backups (action 58, SaveUi). Called
     * from init and again by MainActivity before it opens Save Backups (idempotent).
     */
    fun hookSaveBackups() {
        saveUi.cloud = object : SaveBackupsCloud {
            override fun pauseLabel(game: LibraryGame): String? =
                if (prefs.url.isEmpty()) null else CloudUiText.pauseRow(prefs.isPaused(game.core, game.saveStem))

            override fun togglePause(game: LibraryGame): String {
                val paused = !prefs.isPaused(game.core, game.saveStem)
                if (!prefs.setPaused(game.core, game.saveStem, paused)) {
                    toast(CloudNotices.problem("Can't pause this game", "Its save name can't be stored"))
                } else {
                    Log.i(TAG, "Cloud saves: ${game.core}/${game.saveStem} ${if (paused) "paused" else "resumed"}")
                }
                return CloudUiText.pauseRow(prefs.isPaused(game.core, game.saveStem))
            }

            override fun cloudFirstAtLaunch(game: LibraryGame): Boolean = this@CloudUi.cloudFirstAtLaunch(game)

            override fun autosaveCount(game: LibraryGame): Int = states.autosaveCount(game)

            override fun handActions(game: LibraryGame): Boolean = prefs.url.isNotEmpty() && prefs.user.isNotEmpty()

            override fun syncThisGame(game: LibraryGame, playing: Boolean, back: () -> Unit) =
                this@CloudUi.syncThisGame(game, playing, back)

            override fun cloudCopies(game: LibraryGame, playing: Boolean, back: () -> Unit) =
                this@CloudUi.cloudCopies(game, playing, back)

            override fun openAutosaves(game: LibraryGame, playing: Boolean, back: () -> Unit) =
                states.openAutosaves(game, playing, back)

            override fun restoredLocalCopyAtLaunch(game: LibraryGame) {
                launchFlags.set(LaunchFlags(game.core, game.saveStem, restoredLocalCopy = true, declinedCloud = launchFlagsFor(game)?.declinedCloud == true))
            }

            override fun nameCleaned(game: LibraryGame, plain: String) {
                // D4: the local autosave backups follow the rename whether or not cloud sync is set up.
                states.renameAutosaves(SaveNameCleanup.familyFolders(game.core).let { if (game.core in it) it else it + game.core }, game.saveStem, plain)
                if (prefs.url.isEmpty()) return
                for (core in SaveNameCleanup.familyFolders(game.core).let { if (game.core in it) it else it + game.core }) {
                    // No base means the next sync of this name cannot silently upload or download: if the two
                    // sides differ it asks (NEVER_SYNCED); a both-changed game also asks (stale mark).
                    for (entry in saves.index.all()) {
                        if (entry.key.core == core && entry.key.stem.equals(plain, ignoreCase = true)) {
                            saves.index.update(entry.key) { it.copy(cloudBaseSha = null, cloudEtag = null, cloudSyncedAt = 0L) }
                        }
                    }
                    marks.markStale(core, plain)
                    states.forgetKey(core, plain)
                    // What was recorded under the old hashed name (eject base, pending, rom=none uploads) is moot now.
                    states.forgetKey(core, game.saveStem)
                }
                Log.i(TAG, "Cloud saves: ${game.title} renamed to its plain save name, sync will ask")
            }
        }
    }

    // --- the engine ----------------------------------------------------------------------------

    private class Engine(
        val url: String,
        val user: String,
        val password: String,
        val dav: WebDavApi,
        val sync: CloudSync,
        val events: SaveEvents,
    )

    private var engine: Engine? = null

    /** True from saving a new server/user until the old server's sync bases are cleared. */
    private val resettingBases = AtomicBoolean(false)

    /** The engine for the current account, or null when sync is off or not usable. */
    @Synchronized
    private fun engine(anyMode: Boolean = false): Engine? {
        // 3.0.20: SYNC THIS GAME and CLOUD COPIES work in every Sync Mode (OFF included) once a server is set.
        if (!prefs.configured && !(anyMode && prefs.url.isNotEmpty() && prefs.user.isNotEmpty())) return null
        if (resettingBases.get()) return null // the old server's bases are still being cleared
        val url = prefs.url
        if (CloudUiText.urlProblem(url) != null) return null
        val user = prefs.user
        val password = prefs.password
        engine?.let { if (it.url == url && it.user == user && it.password == password) return it }
        if (engine != null) CloudStatusHub.machine.reset() // another server or login: forget the old result
        val dav = WebDavClient(url, user, password)
        val sync = CloudSync(
            dav,
            saves.index,
            saves.locator,
            saves.backups,
            saves.restore,
            replacedFallback,
            deviceName = { prefs.deviceName },
            isPlaying = isPlaying,
            localIo = localIo,
            marks = marks,
            log = { Log.i(TAG, it) },
            initialProbe = prefs.preconditions,
            onProbe = { prefs.preconditions = it },
            manualMode = { !prefs.automatic },
            isPaused = { core, stem -> prefs.isPaused(core, stem) },
            // G4: the last known skew survives an app restart, so the launch check before this
            // session's first sync still refuses newest-wins; every clock check updates it.
            initialClockSkewMs = prefs.clockSkewMs,
            onClockCheck = { prefs.rememberClockCheck(it) },
            launchBudgetMs = { prefs.launchBudgetMs },
        )
        val events = CloudEvents(
            sync,
            enabled = { prefs.autoConfigured },
            runAsync = { task ->
                val before = sync.lastReport
                net.execute(CloudRuns.control.queued {
                    // Automatic-only work (the push after an eject): a mode change to MANUAL or
                    // OFF made while it waited in the queue cancels it. SYNC NOW never comes here.
                    // The task itself still runs (it re-checks and skips) so it releases its
                    // queue mark: the eject state waits for it (3.0.20 E).
                    if (!prefs.autoConfigured) {
                        task()
                        return@queued
                    }
                    runCapped { task() }
                    val report = sync.lastReport
                    if (report != null && report !== before) finished(sync, report, asker = null)
                })
            },
            status = CloudStatusHub.machine,
            paused = { g -> prefs.isPaused(g.core, g.saveStem) },
            resolve = { g -> localIo.call { saves.refreshed(g) } },
        )
        return Engine(url, user, password, dav, sync, events).also { engine = it }
    }

    // --- plumbing ------------------------------------------------------------------------------

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) block() else uiHandler.post { block() }
    }

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    /** [always]: also when this screen is gone; the next one of slot's shows it. */
    private fun toast(text: String, always: Boolean = false) = ui {
        if (always || alive()) SlotNotice.show(text)
    }

    /** Runs [block] on the network thread; a failure is logged (and swallowed). False when it could not be queued. */
    private fun network(what: String, block: () -> Unit): Boolean = try {
        net.execute(CloudRuns.control.queued {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "Cloud saves: $what failed", e)
            }
        })
        true
    } catch (e: Exception) {
        Log.w(TAG, "Cloud saves: $what not started", e)
        false
    }

    /** [work] on the network thread, then always [done] on the UI thread: null when it failed or could not start. */
    private fun <T> onNet(what: String, work: () -> T?, done: (T?) -> Unit) {
        val started = network(what) {
            var result: T? = null
            try {
                result = work()
            } finally {
                ui { done(result) }
            }
        }
        if (!started) ui { done(null) }
    }

    /** As [onNet], on the game loader. */
    private fun <T> onLoader(what: String, work: () -> T?, done: (T?) -> Unit) {
        try {
            gameLoader.execute {
                var result: T? = null
                try {
                    localIo.markCurrentThread()
                    result = work()
                } catch (e: Exception) {
                    Log.w(TAG, "Cloud saves: $what failed", e)
                } finally {
                    ui { done(result) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: $what not started", e)
            ui { done(null) }
        }
    }

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private fun timeText(ms: Long): String = synchronized(timeFormat) { timeFormat.format(Date(ms)) }

    private fun now(): String = timeText(System.currentTimeMillis())

    private fun redact(text: String): String = Redact.apply(text, prefs.secrets())

    /** For a notice that carries a free-text reason: no credentials, and no server address either. */
    private fun scrub(text: String): String = CloudNotices.reason(redact(text), CloudUiText.hostOf(prefs.url))

    /**
     * One window of cloud pages (CloudPages). Everything about pages happens on the UI thread. [done] runs when the
     * window is gone, however it went: Save Backups opens again there.
     */
    private inner class Flow(done: () -> Unit = {}) {
        val host = SlotPageHost(activity, onClosed = { if (alive()) done() })

        /** [from] is over: shows [next] in its place, or goes back. Nothing when the player has left [from]. */
        fun step(from: SlotPage, next: SlotPage?) {
            if (!host.isCurrent(from)) return
            if (next != null) host.replace(next) else host.back()
        }
    }

    /** UI thread: the questions whose answer is being applied. None of them is shown, or answered, again meanwhile. */
    private val applying = HashSet<String>()

    /** UI thread: SYNC THIS GAME or a pull is at work; no other one starts. */
    private var handBusy = false

    // --- the Cloud Saves page (action 57) ------------------------------------------------------

    /** The open Cloud Saves page and what it knows from the last look at the save index. UI thread. */
    private inner class Main {
        val flow: Flow = Flow { if (main === this) main = null }
        var loaded = false
        var first: Boolean? = null
        var conflicts: List<CloudConflict> = emptyList()
        var stateQuestions = 0
        var hashedNames = 0
        /** SYNC NOW was pressed here and is not over. */
        var syncing = false
        /** What the last tick saw. */
        var running = false
        val page: SlotPage = CloudPages.main({ mainView(this) }, object : CloudPages.MainActions {
            override fun sync() = syncNow(this@Main)
            override fun cancel() = cancelSync(waiting = this@Main.syncing)
            override fun test() = testConnection(flow, this@Main)
            override fun account() = accountPage(this@Main)
            override fun options() = optionsPage(flow)
            override fun choose() = chooseSaves(flow, conflicts)
        })

        fun update() {
            if (flow.host.isCurrent(page)) flow.host.update()
        }
    }

    private var main: Main? = null

    /** Library > Saves > Cloud Saves. */
    fun showPage() = ui {
        if (alive() && main?.flow?.host?.isShowing != true) {
            val m = Main()
            main = m
            m.flow.host.open(m.page)
            reload(m)
            watchRuns(m)
        }
    }

    /** The status needs the save index (a file read on first use): gathered off the UI thread. */
    private fun reload(m: Main) = onLoader("status", {
        var first: Boolean? = null
        var conflicts: List<CloudConflict> = emptyList()
        var stateQuestions = 0
        var hashedNames = 0
        try {
            hashedNames = saves.library().games.count { CloudUiText.hasHashedSaveName(it.saveStem) }
            val e = engine()
            if (e != null) {
                first = e.sync.isFirstSync()
                conflicts = e.sync.pendingConflicts()
            } else if (prefs.url.isNotEmpty()) {
                first = saves.index.all().none { it.cloudBaseSha != null }
            }
            stateQuestions = states.questionCount() // S-ASK: open eject-state questions count too
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves status unavailable", e)
        }
        val seen: () -> Unit = {
            m.first = first
            m.conflicts = conflicts
            m.stateQuestions = stateQuestions
            m.hashedNames = hashedNames
        }
        seen
    }) { seen ->
        seen?.invoke()
        m.loaded = true
        m.update()
    }

    private fun reloadMain() {
        main?.let { reload(it) }
    }

    /** Runs start and end on other threads (a background sync too): the page follows twice a second while it is up. */
    private fun watchRuns(m: Main) {
        uiHandler.postDelayed({
            if (main === m && alive()) {
                val running = CloudRuns.control.running
                if (running != m.running && m.flow.host.isCurrent(m.page)) {
                    m.running = running
                    m.update()
                    if (!running) reload(m)
                }
                watchRuns(m)
            }
        }, WATCH_MS)
    }

    private fun mainView(m: Main): CloudPages.MainView {
        val paused = prefs.pausedCount
        val url = prefs.url
        val status = redact(prefs.lastStatus)
        val choices = m.conflicts.size + m.stateQuestions
        val ignored = prefs.preconditions == PreconditionProbe.IGNORED
        return CloudPages.MainView(
            loading = !m.loaded,
            note = CloudUiText.pageNote(url, prefs.user, prefs.mode, m.first, choices),
            server = if (url.isEmpty()) "Not set" else CloudUiText.hostOf(url) + if (prefs.user.isEmpty()) "" else " as ${prefs.user}",
            lastSync = CloudUiText.lastSync(status),
            warnings = if (url.isEmpty()) emptyList() else CloudUiText.shortWarnings(ignored, prefs.clockWarning.isNotEmpty(),
                prefs.storageWarning.isNotEmpty(), paused, m.hashedNames),
            details = CloudUiText.page(
                url, prefs.user, prefs.deviceName, prefs.mode, prefs.waitBeforeLaunch,
                status, m.first, choices,
                preconditionsIgnored = ignored,
                launchCheck = prefs.lastLaunchCheck,
                notes = redact(prefs.syncNotes),
                warnings = CloudUiText.warningsLine(prefs.clockWarning, prefs.storageWarning) +
                    (if (paused > 0) " $paused game${if (paused == 1) "" else "s"} paused (Save Backups)." else "") +
                    CloudUiText.hashedNamesNote(m.hashedNames),
            ),
            syncing = m.syncing || CloudRuns.control.running,
            choices = choices,
            applying = applying.isNotEmpty(),
        )
    }

    /** CHOOSE SAVES: the save questions, then the save-state questions. */
    private fun chooseSaves(flow: Flow, conflicts: List<CloudConflict>) {
        flow.host.open(conflictPage(flow, conflicts, 0) ?: stateQuestionsPage(flow))
    }

    private fun accountPage(m: Main) {
        val host = m.flow.host
        val form = CloudPages.AccountForm(prefs.url, prefs.user, prefs.deviceName, hadPassword = prefs.password.isNotEmpty())
        host.open(CloudPages.account(form, Build.MODEL ?: "") {
            form.problem = form.check(prefs.url, prefs.user)
            if (form.problem == null) {
                saveAccount(form.url.trim(), form.user.trim(), form.password, form.device.trim())
                m.first = null
                m.conflicts = emptyList() // of the old account until the reload says otherwise
                m.stateQuestions = 0
                host.back()
                reload(m)
            }
        })
    }

    private fun saveAccount(url: String, user: String, password: String, device: String) {
        val oldUrl = prefs.url
        val oldUser = prefs.user
        val retype = CloudUiText.mustRetypePassword(oldUrl, oldUser, url, user)
        val switched = oldUrl.isNotEmpty() && (url.trim().trimEnd('/') != oldUrl || user != oldUser)
        if (switched) {
            // Stop the engine of the old server first: after retire() returns it records no base,
            // sets no mark and writes nothing local, so the clearing below cannot be undone by a
            // sync that is still running. New engines wait (engine() is null) until it is done.
            resettingBases.set(true)
            synchronized(this) {
                engine?.sync?.retire()
                engine = null
            }
        }
        prefs.url = url
        prefs.user = user
        if (retype) prefs.password = password // never carry the old password to a new server or user
        else if (password.isNotEmpty()) prefs.password = password
        prefs.deviceName = device
        if (switched) {
            prefs.preconditions = null
            prefs.rememberClockCheck(null) // the old server's clock check says nothing about the new one
            prefs.storageWarning = ""
            prefs.clearSyncNotes()
            storageChecked.set(false)
        }
        applySecrets()
        if (switched) {
            // The three-way base belongs to the old server: start over with a first sync (plan,
            // and a question for every file that differs) instead of trusting it.
            prefs.lastStatus = "New server or user: the first sync shows its plan first."
            gameLoader.execute {
                try {
                    marks.clearAll() // stale marks and offers described the old server too
                    val cleared = saves.index.clearCloudBases()
                    Log.i(TAG, "Cloud saves: account changed, $cleared sync records reset")
                } catch (e: Exception) {
                    Log.w(TAG, "Cloud saves: could not reset sync records", e)
                } finally {
                    resettingBases.set(false)
                }
            }
        }
        Log.i(TAG, "Cloud saves: account saved")
    }

    /** SlotLog redacts the stored password and the server's name (call after either changes). */
    fun applySecrets() {
        try {
            Log.setSecrets(prefs.logSecrets())
        } catch (e: Exception) {
            // never fail over logging
        }
    }

    private fun optionsPage(flow: Flow) {
        val host = flow.host
        var undo: String? = null
        var page: SlotPage? = null
        // The undo row needs a file read: it appears when that is done.
        fun loadUndo() = onLoader("undo row", { states.undoTitle() }) { title ->
            undo = title
            if (page?.let { host.isCurrent(it) } == true) host.update()
        }
        val options = CloudPages.options(prefs, { states.syncStates }, { states.syncStates = it }, { undo }) {
            undo = null
            val wait = CloudPages.progress("UNDO CLOUD STATE", "RESTORING THE STATE")
            host.open(wait)
            host.busy = true // a local file is being replaced: not to be left or started twice
            onLoader("undo", { states.undoLast() }) {
                flow.step(wait, null)
                loadUndo()
            }
        }
        page = options
        host.open(options)
        loadUndo()
    }

    private fun testConnection(flow: Flow, m: Main) {
        val url = prefs.url
        val problem = if (url.isEmpty()) "No server address yet." else CloudUiText.urlProblem(url)
        if (problem != null) {
            flow.host.open(CloudPages.message("TEST CONNECTION", problem))
            return
        }
        val wait = CloudPages.progress("TEST CONNECTION", "TESTING THE SERVER", note = CloudUiText.hostOf(url))
        flow.host.open(wait)
        onNet("connection test", { testText(url) }) { text ->
            // Left before it ended: what it found is on the Cloud Saves page.
            flow.step(wait, CloudPages.message("TEST CONNECTION", redact(text ?: "The test didn't finish. Try it again.")))
            reload(m)
        }
    }

    /** On the network thread. */
    private fun testText(url: String): String {
        val dav = WebDavClient(url, prefs.user, prefs.password)
        val sentAt = System.currentTimeMillis()
        return when (val o = dav.options()) {
            is DavFailure -> "Couldn't connect: ${CloudUiText.describe(o)}."
            is DavOk -> {
                // G4: the server's Date against this device's clock.
                val skew = ClockCheck.skewMs(o.value.serverDateMs, sentAt, System.currentTimeMillis())
                prefs.rememberClockCheck(skew)
                try {
                    engine()?.sync?.clockSkewMs = skew
                } catch (e: Exception) {
                    // the page still shows the result
                }
                // G6: how full the server is.
                val use = StorageCheck.measure(dav).valueOrNull()
                if (use != null) {
                    prefs.storageWarning = StorageCheck.warning(use).orEmpty()
                    storageChecked.set(true)
                }
                val classes = o.value.davClasses ?: "not reported"
                val folder = when (val s = dav.stat("${CloudLayout.ROOT}/")) {
                    is DavOk -> "found"
                    is DavFailure.NotFound -> "not there yet (the first sync makes it)"
                    is DavFailure -> CloudUiText.describe(s)
                }
                val probe = CloudProbe.run(dav)
                if (probe != PreconditionProbe.UNKNOWN) prefs.preconditions = probe
                "Connected to ${CloudUiText.hostOf(url)}. WebDAV: $classes. " +
                    "${CloudLayout.ROOT} folder: $folder. ${CloudUiText.probeText(probe)} " +
                    "${CloudUiText.clockText(skew)} ${CloudUiText.storageText(use)}"
            }
        }
    }

    // --- Sync Now and the first-sync plan -----------------------------------------------------

    /**
     * A sync the player started: [page] in [flow] waits for it. [over] runs once on the UI thread when it has ended,
     * after its outcome was shown.
     */
    private inner class Asker(private val flow: Flow, private val page: SlotPage, private val over: () -> Unit) {
        private val ended = AtomicBoolean(false)

        fun end() {
            if (ended.compareAndSet(false, true)) ui { over() }
        }

        /** The player is still looking at the page that waits. */
        fun waiting(): Boolean = flow.host.isCurrent(page)

        private fun mainInFront(): Main? = main?.takeIf { it.flow.host.isCurrent(it.page) }

        /** UI thread: [show] would show it. */
        fun canShow(): Boolean = alive() && (waiting() || mainInFront() != null || !isPlaying())

        /**
         * Shows an outcome where the player waits for it: over the Cloud Saves page, in place of a progress page. Once
         * they have moved on it gets a window of its own, as it always did, but never over a game or a launch
         * ([canShow]): it would take the controller, and nothing on it can be answered there.
         */
        fun show(build: (Flow) -> SlotPage?) {
            if (!canShow()) return
            val m = mainInFront()
            when {
                waiting() && page.id != CloudPages.MAIN -> build(flow)?.let { flow.host.replace(it) }
                m != null -> build(m.flow)?.let { m.flow.host.open(it) }
                else -> Flow().let { f -> build(f)?.let { f.host.open(it) } }
            }
        }
    }

    private fun syncNow(m: Main) {
        when {
            isPlaying() -> toast(CloudNotices.ejectFirst())
            !prefs.enabled -> toast(CloudNotices.problem("Sync mode is Off", "Change it in Options"))
            prefs.url.isEmpty() || prefs.user.isEmpty() -> toast(CloudNotices.problem("Set the server and login first"))
            CloudUiText.urlProblem(prefs.url) != null ->
                m.flow.host.open(CloudPages.message(CloudUiText.TITLE, CloudUiText.urlProblem(prefs.url)!!))
            !m.syncing -> {
                m.syncing = true // the row does nothing from here on; X cancels
                startSync(Asker(m.flow, m.page) {
                    m.syncing = false
                    m.update()
                    reload(m)
                }, confirmed = false)
            }
        }
    }

    private fun startSync(asker: Asker, confirmed: Boolean) {
        val started = network("sync") {
            var statesOwnTheRest = false
            try {
                statesOwnTheRest = runCapped { syncAll(confirmed, asker) }
            } finally {
                if (!statesOwnTheRest) asker.end()
            }
        }
        if (!started) asker.end()
    }

    /**
     * Runs one cloud run (on a network thread) under the SYNC TIMEOUT of the options and the CANCEL SYNC
     * button: both stop the same token. A sync in the status bar's cloud icon area is stopped from the Cloud
     * Saves page (the status bar takes no taps).
     */
    private fun <T> runCapped(block: () -> T): T = CloudRuns.control.run(prefs.syncTimeoutMs) { block() }

    /**
     * CANCEL SYNC: stops every cloud run in progress, in-flight requests included, and what still [waiting] in the
     * queue. Not while an answer to a save question is one of them. UI thread.
     */
    private fun cancelSync(waiting: Boolean = true, what: String = "Cancelling the sync") {
        if (applying.isNotEmpty()) {
            toast(CloudNotices.cancelLater())
            return
        }
        val n = CloudRuns.control.cancelAll()
        toast(if (n > 0 || waiting) CloudNotices.news(what) else CloudNotices.flash("No sync is running"))
    }

    /**
     * On the network thread. [asker] is null for a background sync. True when the save states part goes on and will
     * end [asker] itself.
     */
    private fun syncAll(confirmed: Boolean, asker: Asker?): Boolean {
        val interactive = asker != null
        val e = engine() ?: return false
        checkStorageOnce(e.dav)
        val library = localIo.call { saves.library() }
        val outcome = CloudStatusHub.machine.tracked({ pendingCount(e.sync) }) {
            e.sync.syncAll(library, confirmed)
        }
        val stoppedBy = CancelScope.stopped()
        if (stoppedBy != null && outcome is SyncOutcome.Unreachable) {
            // Cut off before it could list the server: nothing was changed.
            val text = SyncTimeouts.stoppedText(stoppedBy, prefs.syncTimeoutMs, 0, 0).replace(": 0 saves synced, 0 left, press", ": press")
            prefs.lastStatus = text
            toast(CloudNotices.syncStopped(stoppedBy, prefs.syncTimeoutMs))
            return false
        }
        CloudUiText.statusAfter(outcome, now())?.let { prefs.lastStatus = it }
        when (outcome) {
            // A cancelled or timed-out saves run takes the save states with it ("press SYNC NOW to continue").
            // E1: a cancel that landed after the saves part finished still keeps the states from starting.
            is SyncOutcome.Done -> if (!CloudUiText.statesFollow(outcome.report.stopped ?: CancelScope.stopped(), CancelScope.current()?.remainingMs())) {
                finished(e.sync, outcome.report, asker)
            } else if (asker != null && states.enabled) {
                // SYNC NOW: one report for saves and save states, once the states are done.
                states.afterSavesSync(library, interactive = true) { statesReport ->
                    finished(e.sync, outcome.report, asker, statesReport = statesReport)
                    asker.end()
                }
                return true
            } else {
                finished(e.sync, outcome.report, asker)
                states.afterSavesSync(library, interactive)
            }
            is SyncOutcome.NeedsFirstSyncConfirmation -> if (asker != null) {
                val plan = outcome.plan.message() + states.firstSyncPlanText(library)
                ui {
                    if (asker.canShow()) asker.show { f -> firstSyncPage(f, plan) } else toast(CloudNotices.firstSyncFirst())
                }
            }
            SyncOutcome.GameRunning -> if (interactive) toast(CloudNotices.ejectFirst())
            SyncOutcome.AlreadyRunning -> if (interactive) toast(CloudNotices.alreadyRunning())
            SyncOutcome.NotStarted -> {}
            is SyncOutcome.Unreachable -> {
                Log.i(TAG, "Cloud saves: couldn't sync: " + scrub(CloudUiText.describe(outcome.failure)))
                if (interactive) toast(CloudNotices.syncFailed(outcome.failure))
            }
        }
        return false
    }

    /**
     * G6, once per session (and at TEST CONNECTION): the server's quota, else the sum of its
     * listing, against [StorageCheck]'s limits. A warning is a line of the Cloud Saves page.
     */
    private fun checkStorageOnce(dav: WebDavApi) {
        if (!storageChecked.compareAndSet(false, true)) return
        try {
            when (val r = StorageCheck.measure(dav)) {
                is DavOk -> prefs.storageWarning = StorageCheck.warning(r.value).orEmpty()
                is DavFailure -> storageChecked.set(false) // try again at the next sync
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: server size check failed", e)
        }
    }

    /**
     * After any finished sync: the status line, then either notices (background: a replaced save, and what needs the
     * player) or, when the player asked, what they have to choose, else the report.
     */
    private fun finished(sync: CloudSync, report: SyncReport, asker: Asker?, statesReport: StateReport? = null) {
        try {
            // G4: the clock check of this run (the report says it too).
            val clock = ClockCheck.warning(sync.clockSkewMs).orEmpty()
            prefs.clockWarning = clock
            prefs.lastStatus = CloudUiText.statusAfter(report, now()) +
                (statesReport?.let { " | " + it.summary() } ?: "")
            prefs.addSyncNotes(now(), CloudNotices.syncNotes(report))
            val pending = sync.pendingConflicts()
            val stateQs = states.questionCount()
            val choices = pending.size + stateQs
            if (asker == null) {
                for (n in CloudNotices.backgroundSync(report, choices)) toast(CloudNotices.redacted(n, ::scrub), always = true)
                return
            }
            ui {
                // G2: SYNC NOW replaced saves on this device: the report offers RESTORE PREVIOUS for each.
                if ((report.replaced.isNotEmpty() && asker.canShow()) || (choices == 0 && asker.waiting())) {
                    asker.show { f -> reportPage(f, report, statesReport, clock, choices, pending) }
                } else {
                    for (n in CloudNotices.syncDone(report, statesReport, choices)) toast(CloudNotices.redacted(n, ::scrub), always = true)
                    if (pending.isNotEmpty()) asker.show { f -> conflictPage(f, pending, 0) }
                    else if (stateQs > 0) asker.show { f -> stateQuestionsPage(f) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: report failed", e)
        }
    }

    /**
     * The SYNC REPORT; G2: with one RESTORE PREVIOUS per game whose save was downloaded over (at most
     * [REPORT_GAMES]; the rest via Save Backups). Leaving it goes on to the choices.
     */
    private fun reportPage(flow: Flow, report: SyncReport, statesReport: StateReport?, clock: String, choices: Int,
                           pending: List<CloudConflict>): SlotPage {
        val shown = report.replaced.take(REPORT_GAMES)
        return CloudPages.report(
            CloudPages.reportRows(report, statesReport, choices),
            scrub(CloudPages.reportText(report, statesReport, report.replaced.toList(), shown.size, clock)),
            shown,
            restore = { game -> restorePrevious(flow, game, null) },
        ) {
            val next = if (pending.isEmpty()) null else conflictPage(flow, pending, 0)
            if (next != null) replace(next) else back()
        }
    }

    /**
     * G2: RESTORE PREVIOUS for [game], over the page it was chosen on: finds the newest "cloud" backup that differs
     * from the current save, asks, then restores it (backing up the current save first). Never deletes anything.
     */
    private fun restorePrevious(flow: Flow, game: LibraryGame, currentSha: String?) {
        if (isPlaying()) {
            toast(CloudNotices.ejectFirst())
            return
        }
        val wait = CloudPages.progress(CloudUiText.RESTORE_PREVIOUS, "FINDING THE PREVIOUS SAVE")
        flow.host.open(wait)
        onLoader("previous save lookup", {
            PreviousSave.pick(saves.backups.list(game), currentSha ?: PreviousSave.currentSha(game, saves.locator))
        }) { info ->
            if (!flow.host.isCurrent(wait)) return@onLoader
            if (info == null) {
                toast(CloudNotices.redacted(CloudUiText.restorePreviousResult(PreviousSave.Result.NoPrevious, game.title), ::scrub))
                flow.step(wait, null)
            } else {
                val size = info.files.firstOrNull { it.ext == "srm" }?.size ?: info.totalSize
                flow.step(wait, CloudPages.restorePrevious(CloudUiText.restorePreviousQuestion(game.title, timeText(info.createdMs), size)) {
                    applyPrevious(flow, game, info)
                })
            }
        }
    }

    private fun applyPrevious(flow: Flow, game: LibraryGame, info: BackupInfo) {
        val wait = CloudPages.progress(CloudUiText.RESTORE_PREVIOUS, "RESTORING THE SAVE")
        flow.host.replace(wait)
        flow.host.busy = true // local files are being replaced: not to be left or started twice
        onLoader("restore previous", {
            try {
                if (isPlaying()) {
                    PreviousSave.Result.Failed("a game is running")
                } else {
                    PreviousSave.restore(game, info, saves.backups, saves.locator, saves.restore, saves.backupSource)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cloud saves: restore previous failed", e)
                PreviousSave.Result.Failed(e.javaClass.simpleName)
            }
        }) { r ->
            val result = r ?: PreviousSave.Result.Failed("it could not start")
            Log.i(TAG, "Cloud saves: restore previous ${game.title}: $result")
            toast(CloudNotices.redacted(CloudUiText.restorePreviousResult(result, game.title), ::scrub))
            flow.step(wait, null)
        }
    }

    private fun firstSyncPage(flow: Flow, plan: String): SlotPage = CloudPages.firstSync(plan) {
        val wait = CloudPages.progress(CloudUiText.TITLE, "SYNCING CLOUD SAVES", cancel = { cancelSync() })
        flow.host.replace(wait)
        startSync(Asker(flow, wait) {
            flow.step(wait, null)
            reloadMain()
        }, confirmed = true)
    }

    // --- 3.0.20: SYNC THIS GAME and CLOUD COPIES (Save Backups, every Sync Mode) ---------------------

    /** Why a per-game cloud action cannot run now (shown on a screen), or null. */
    private fun handRefusal(playing: Boolean): String? = when {
        playing || isPlaying() -> CloudUiText.BLOCKED
        CloudRuns.control.exclusiveHeld -> "Clean Up Save Names is working; try again when it has finished."
        handBusy -> "The last one is still running; try again when it has finished."
        prefs.url.isEmpty() || prefs.user.isEmpty() -> "Set the server and login first (Library > Saves > Cloud Saves)."
        CloudUiText.urlProblem(prefs.url) != null -> CloudUiText.urlProblem(prefs.url)
        else -> null
    }

    /**
     * SYNC THIS GAME: the normal sync of one game (saves, then its save states), same rules, guards and questions
     * as SYNC NOW, under the SYNC TIMEOUT and CANCEL SYNC. A paused game runs only after the player confirms it
     * for this one run. The first sync must have been confirmed (SYNC NOW shows its plan).
     */
    private fun syncThisGame(game: LibraryGame, playing: Boolean, back: () -> Unit) {
        val flow = Flow(back)
        val why = handRefusal(playing)
        when {
            why != null -> flow.host.open(CloudPages.message("SYNC THIS GAME", why))
            prefs.isPaused(game.core, game.saveStem) ->
                flow.host.open(CloudPages.syncPaused(game.title) { runSyncThisGame(flow, game, override = true) })
            else -> runSyncThisGame(flow, game, override = false)
        }
    }

    private fun runSyncThisGame(flow: Flow, game: LibraryGame, override: Boolean) {
        val wait = CloudPages.progress("SYNC THIS GAME", "SYNCING", note = CloudNotices.fit(game.title), cancel = { cancelSync() })
        flow.host.replace(wait) // of the question, or the first page
        handBusy = true
        val asker = Asker(flow, wait) {
            handBusy = false
            flow.step(wait, null) // Save Backups again
            reloadMain()
        }
        val started = network("sync this game") {
            var statesOwnTheRest = false
            try {
                statesOwnTheRest = syncGame(game, override, asker)
            } finally {
                if (!statesOwnTheRest) asker.end()
            }
        }
        if (!started) asker.end()
    }

    /** On the network thread; true as [syncAll]. */
    private fun syncGame(game: LibraryGame, override: Boolean, asker: Asker): Boolean {
        val e = engine(anyMode = true)
        if (e == null) {
            toast(CloudNotices.problem("Cloud sync is off or not set up"))
            return false
        }
        if (e.sync.isFirstSync()) {
            toast(CloudNotices.firstSyncFirst())
            return false
        }
        return runCapped {
            val outcome = CloudStatusHub.machine.tracked({ pendingCount(e.sync) }) { e.sync.syncGame(game, ignorePause = override) }
            Log.i(TAG, scrub("Cloud saves: SYNC THIS GAME ${game.title}: $outcome"))
            when (outcome) {
                is SyncOutcome.Done -> {
                    val report = outcome.report
                    // U2: the states get what is left of the same cap, and nothing when under 1 s is left.
                    val remaining = CancelScope.current()?.remainingMs()
                    if (!CloudUiText.statesFollow(report.stopped ?: CancelScope.stopped(), remaining)) {
                        finished(e.sync, report, asker)
                    } else {
                        states.syncThisGame(game, override, remaining?.coerceAtLeast(1L)) { statesReport ->
                            finished(e.sync, report, asker, statesReport = statesReport)
                            asker.end()
                        }
                        return@runCapped true
                    }
                }
                SyncOutcome.GameRunning -> toast(CloudNotices.ejectFirst())
                SyncOutcome.AlreadyRunning -> toast(CloudNotices.alreadyRunning())
                SyncOutcome.NotStarted -> toast(CloudNotices.firstSyncFirst())
                is SyncOutcome.Unreachable -> toast(CloudNotices.syncFailed(outcome.failure))
                is SyncOutcome.NeedsFirstSyncConfirmation -> toast(CloudNotices.firstSyncFirst())
            }
            false
        }
    }

    /**
     * CLOUD COPIES: what the server holds for this game (current save, older copies in _versions, its save states)
     * next to this device's copy, as cards. Read only against the server; PULL puts a chosen copy on this device
     * (the current save is backed up first; the blank / size guards still ask). Every Sync Mode, once a server is set.
     */
    private fun cloudCopies(game: LibraryGame, playing: Boolean, back: () -> Unit) {
        val flow = Flow(back)
        val why = handRefusal(playing)
        if (why != null) flow.host.open(CloudPages.message("CLOUD COPIES", why)) else openCopies(flow, game)
    }

    private sealed class Listed {
        object NoEngine : Listed()
        object FirstSync : Listed()
        class Unreadable(val failure: DavFailure) : Listed()
        class Found(val lists: CloudPages.Copies.Lists) : Listed()
    }

    /** Opens the list, or shows it again (freshly read) when it is on the way back in [flow]. */
    private fun openCopies(flow: Flow, game: LibraryGame) {
        val state = CloudPages.Copies(game)
        val page = CloudPages.copies(state, prefs.deviceName, ::timeText, { handBusy }, { cancelSync(what = "Cancelling") },
            pull = { flow.host.open(pullPage(flow, game, it, emptyList())) },
            pullState = { flow.host.open(pullStatePage(flow, game, it, unknownRom = false)) })
        flow.host.open(page)
        onNet("cloud copies", { listCopies(game) }) { found ->
            when (found) {
                is Listed.Found -> {
                    state.lists = found.lists
                    if (flow.host.isCurrent(page)) {
                        flow.host.update()
                        loadCopyPictures(flow, page, state, found.lists)
                    }
                }
                is Listed.FirstSync -> flow.step(page, CloudPages.message("CLOUD COPIES", CloudUiText.FIRST_SYNC_FIRST))
                else -> if (flow.host.isCurrent(page)) {
                    toast(if (found is Listed.Unreadable) CloudNotices.copiesUnreadable(found.failure)
                        else CloudNotices.problem("Couldn't read the cloud copies"))
                    flow.step(page, null)
                }
            }
        }
    }

    /** On the network thread. */
    private fun listCopies(game: LibraryGame): Listed {
        val e = engine(anyMode = true) ?: return Listed.NoEngine
        if (e.sync.isFirstSync()) return Listed.FirstSync
        // The read side of the run gate: no Clean Up meanwhile, CANCEL SYNC stops it.
        val (copies, stateCopies) = runCapped { e.sync.listCopies(game) to states.listStateCopies(game) }
        val here = try {
            localIo.call { saves.locator.location(game)?.let { loc -> loc.store.stat(loc.path(game.primaryKey)) } }
        } catch (x: Exception) {
            null
        }
        return when (copies) {
            is DavFailure -> {
                Log.i(TAG, scrub("Cloud saves: cloud copies of ${game.title} unreadable: $copies"))
                Listed.Unreadable(copies)
            }
            is DavOk -> Listed.Found(CloudPages.Copies.Lists(copies.value.current, copies.value.versions.take(MAX_VERSION_CARDS),
                copies.value.versions.size, stateCopies, here?.takeIf { !it.isDir }?.let { it.size to it.mtime }))
        }
    }

    /** Best effort, one after the other, for as long as the window is there. */
    private fun loadCopyPictures(flow: Flow, page: SlotPage, state: CloudPages.Copies, lists: CloudPages.Copies.Lists) {
        val wanted = ArrayList<Pair<String, () -> ByteArray?>>()
        lists.current?.let { cur ->
            wanted.add(cur.path to { states.cloudCopyInfo(state.game, CloudLayout.shaFromEtag(cur.etag)).picture })
        }
        for (st in lists.states) st.picturePath?.let { path -> wanted.add(st.path to { states.statePicture(path) }) }
        if (wanted.isEmpty()) return
        Thread({
            for ((key, fetch) in wanted) {
                if (!flow.host.isShowing) break
                val bmp = try { decode(fetch()) } catch (x: Exception) { null } ?: continue
                ui {
                    state.pictures[key] = bmp
                    if (flow.host.isCurrent(page)) flow.host.update()
                }
            }
        }, "slot-cloud-copies").apply { isDaemon = true }.start()
    }

    private fun pulling(title: String): SlotPage =
        CloudPages.progress(title, "PUTTING IT ON THIS DEVICE", cancel = { cancelSync(what = "Cancelling") }, cancelWord = "Cancel")

    /** A pull may start now; else says why not. Sets [handBusy] when it may. */
    private fun startPull(): Boolean {
        val why = when {
            isPlaying() -> CloudNotices.ejectFirst()
            handBusy -> CloudNotices.alreadyRunning()
            else -> null
        }
        if (why != null) toast(why) else handBusy = true
        return why == null
    }

    /** After a pull that ended: the list again, freshly read, unless the player is elsewhere. */
    private fun pullOver(flow: Flow, wait: SlotPage, game: LibraryGame) {
        if (flow.host.isCurrent(wait) || flow.host.currentId == CloudPages.copiesId(game)) openCopies(flow, game)
    }

    /** [reasons]: what the guards found the first time; the second question names them. */
    private fun pullPage(flow: Flow, game: LibraryGame, copy: SaveCopy, reasons: List<ConflictReason>): SlotPage =
        CloudPages.pullSave(game.title, copy, reasons, ::timeText) {
            if (startPull()) {
                val wait = pulling("PULL THIS SAVE")
                flow.host.replace(wait)
                onNet("pull a cloud copy", {
                    engine(anyMode = true)?.let { e -> runCapped { e.sync.pullCopy(game, copy, confirmed = reasons.isNotEmpty()) } }
                }) { r ->
                    handBusy = false
                    if (r is CloudSync.PullCopyResult.NeedsConfirm) {
                        if (flow.host.isCurrent(wait)) {
                            flow.step(wait, pullPage(flow, game, copy, r.reasons))
                        } else {
                            toast(CloudNotices.problem("Not pulled: it needs your OK", CloudNotices.fit(game.title)))
                            pullOver(flow, wait, game)
                        }
                    } else {
                        if (r === CloudSync.PullCopyResult.Done) {
                            toast(CloudNotices.news("Cloud copy is on this device", "Undo: Save Backups > Backups"))
                        } else {
                            val why = (r as? CloudSync.PullCopyResult.Failed)?.message
                            Log.i(TAG, "Cloud saves: ${game.title}: cloud copy not pulled: " + scrub(why.toString()))
                            toast(CloudNotices.redacted(CloudNotices.pullFailed(why), ::scrub))
                        }
                        pullOver(flow, wait, game)
                    }
                }
            }
        }

    private fun pullStatePage(flow: Flow, game: LibraryGame, copy: StateCopy, unknownRom: Boolean): SlotPage =
        CloudPages.pullState(game.title, copy, unknownRom) {
            if (startPull()) {
                val wait = pulling("PULL THIS STATE")
                flow.host.replace(wait)
                onNet("pull a cloud state", {
                    runCapped { states.pullStateCopy(game, copy, allowUnknownRom = unknownRom) }
                }) { r ->
                    handBusy = false
                    val slot = r?.first
                    val why = r?.second
                    if (slot == null && why == ManualStateSync.UNKNOWN_ROM && flow.host.isCurrent(wait)) {
                        flow.step(wait, pullStatePage(flow, game, copy, unknownRom = true)) // E2: the second, named confirmation
                    } else {
                        if (slot == null) Log.i(TAG, "Cloud saves: ${game.title}: state not pulled: " + scrub(why.toString()))
                        toast(
                            when {
                                slot != null -> CloudNotices.stateInSlot(CloudUiText.slotName(slot), game.title)
                                why == ManualStateSync.UNKNOWN_ROM ->
                                    CloudNotices.problem("Not pulled: it needs your OK", CloudNotices.fit(game.title))
                                else -> CloudNotices.redacted(CloudNotices.pullFailed(why), ::scrub)
                            },
                        )
                        pullOver(flow, wait, game)
                    }
                }
            }
        }

    // --- Keep cloud / Keep this device / Keep both ---------------------------------------------

    /**
     * 3.0.20 (H/I): CHOOSE A SAVE for the first question of [list] from [index] on (null: none left): the two copies
     * as cards (picture of the paired eject state when there is one, size, saved time, device, what is special about
     * it), which load in the background and never hold the page up. A card asks to confirm that copy; the rows below
     * answer at once.
     */
    private fun conflictPage(flow: Flow, list: List<CloudConflict>, index: Int): SlotPage? {
        val at = (index until list.size).firstOrNull { CloudPages.conflictId(list[it]) !in applying } ?: return null
        val c = list[at]
        val cards = CloudPages.Cards()
        val answer: (Resolution) -> Unit = { resolve(flow, list, at, it) }
        val page = CloudPages.conflict(c, prefs.deviceName, cards, ::timeText, object : CloudPages.ConflictActions {
            override fun card(cloud: Boolean) = flow.host.open(CloudPages.confirmCard(c, cloud, answer))
            override fun resolve(resolution: Resolution) = answer(resolution)
            override fun keepBoth() = flow.host.open(CloudPages.keepBoth(c, answer))
            override fun restorePrevious() = this@CloudUi.restorePrevious(flow, c.game, c.localSha)
        })
        loadCardPictures(flow, page, c, cards)
        return page
    }

    /** Best effort, off the UI thread: never blocks or fails the page. */
    private fun loadCardPictures(flow: Flow, page: SlotPage, c: CloudConflict, cards: CloudPages.Cards) {
        fun shown(change: () -> Unit) = ui {
            change()
            if (flow.host.isCurrent(page)) flow.host.update()
        }
        onLoader("device picture", { decode(states.devicePicture(c.game)) }) { bmp ->
            if (bmp != null) shown { cards.device = bmp }
        }
        if (c.remoteMissing) return
        Thread({
            try {
                val info = states.cloudCopyInfo(c.game, c.remoteSha)
                val bmp = decode(info.picture)
                if (bmp != null || info.device != null) shown {
                    cards.cloud = bmp
                    cards.cloudDevice = info.device
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cloud saves: cloud picture skipped", e)
            }
        }, "slot-cloud-picture").apply { isDaemon = true }.start()
    }

    /**
     * U3: bounds first; anything over [MAX_PICTURE_PX] on a side is refused, the rest is sampled down to about the
     * card's size; any failure (an out-of-memory included) means no picture.
     */
    private fun decode(png: ByteArray?): android.graphics.Bitmap? = try {
        if (png == null || png.isEmpty()) {
            null
        } else {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0 || w > MAX_PICTURE_PX || h > MAX_PICTURE_PX) {
                null
            } else {
                var sample = 1
                while (w / (sample * 2) >= CARD_PICTURE_PX && h / (sample * 2) >= CARD_PICTURE_PX) sample *= 2
                android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            }
        }
    } catch (e: Throwable) {
        null
    }

    /** S-ASK: save questions plus open eject-state questions (the status bar's count). */
    private fun pendingCount(sync: CloudSync): Int = sync.pendingConflicts().size + try {
        states.questionCount()
    } catch (e: Exception) {
        0
    }

    /**
     * S-ASK: the open eject-state questions, asked after the save questions (only once their save was clean): a page
     * that waits for their list, then goes on to the first of them, or back when there is none.
     */
    private fun stateQuestionsPage(flow: Flow): SlotPage {
        val wait = CloudPages.progress("CHOOSE SAVES", "LOOKING FOR QUESTIONS")
        stateQuestions(flow, wait)
        return wait
    }

    private fun stateQuestions(flow: Flow, from: SlotPage) =
        onLoader("state questions", { states.stateQuestions() }) { list ->
            flow.step(from, statePage(flow, list.orEmpty(), 0))
            reloadMain()
        }

    /** CHOOSE A SAVE STATE for the first question from [index] on, cards like CHOOSE A SAVE; null: none left. */
    private fun statePage(flow: Flow, list: List<Pair<LibraryGame, StateIndex.Question>>, index: Int): SlotPage? {
        val at = (index until list.size).firstOrNull { CloudPages.stateId(list[it].second) !in applying } ?: return null
        val (game, q) = list[at]
        val cards = CloudPages.Cards()
        val answer: (Boolean) -> Unit = { resolveState(flow, list, at, it) }
        var page: SlotPage? = null
        fun shown(change: () -> Unit) = ui {
            change()
            if (page?.let { flow.host.isCurrent(it) } == true) flow.host.update()
        }
        val made = CloudPages.stateQuestion(game.title, q, prefs.deviceName, cards, ::timeText,
            // L2: a card asks once more, like the save cards.
            choose = { keepCloud -> flow.host.open(CloudPages.confirmState(game.title, keepCloud) { answer(keepCloud) }) },
            resolve = answer,
            later = { page?.let { flow.step(it, statePage(flow, list, at + 1)) } }) // L1: on to the next question
        page = made
        onLoader("state picture", { decode(states.devicePicture(game)) }) { bmp ->
            if (bmp != null) shown { cards.device = bmp }
        }
        Thread({
            val bmp = try {
                decode(states.statePicture(StateLayout.picture(game.core, game.saveStem, q.remoteSha)))
            } catch (e: Exception) {
                null
            }
            if (bmp != null) shown { cards.cloud = bmp }
        }, "slot-cloud-state-picture").apply { isDaemon = true }.start()
        return made
    }

    /** An answer can be applied now; else says why not and the question stays. */
    private fun canApply(id: String): Boolean = when {
        id in applying -> false
        isPlaying() -> { toast(CloudNotices.ejectFirst()); false }
        // E5: not while Clean Up Save Names works (it renames what the answer would write).
        CloudRuns.control.exclusiveHeld -> { toast(CloudNotices.cleanUpRunning()); false }
        else -> true
    }

    /**
     * The page while an answer is applied. It has the question's id, so it takes the question's place (and that of a
     * confirmation over it): nothing on the way back can answer it again.
     */
    private fun applyingPage(flow: Flow, id: String, title: String): SlotPage {
        applying.add(id)
        return CloudPages.applying(title, id).also { flow.host.open(it) }
    }

    private fun resolveState(flow: Flow, list: List<Pair<LibraryGame, StateIndex.Question>>, index: Int, keepCloud: Boolean) {
        val (game, q) = list[index]
        val id = CloudPages.stateId(q)
        if (!canApply(id)) return
        val wait = applyingPage(flow, id, "CHOOSE A SAVE STATE")
        onNet("state choice", {
            val r = try {
                runCapped { states.resolveStateQuestion(game, q, keepCloud) }
            } catch (x: Exception) {
                Log.w(TAG, "Cloud saves: state choice failed", x)
                CloudStates.StateResolve.Failed(x.javaClass.simpleName)
            }
            Log.i(TAG, scrub("Cloud saves: state of ${game.title} -> ${if (keepCloud) "cloud" else "this device"}: $r"))
            toast(CloudNotices.redacted(CloudUiText.stateResolved(r, game.title, keepCloud), ::scrub))
            engine(anyMode = true)?.let { CloudStatusHub.machine.setPending(pendingCount(it.sync)) }
        }) {
            applying.remove(id)
            flow.step(wait, statePage(flow, list, index + 1))
            reloadMain()
        }
    }

    private fun resolve(flow: Flow, list: List<CloudConflict>, index: Int, resolution: Resolution) {
        val c = list[index]
        val id = CloudPages.conflictId(c)
        if (!canApply(id)) return
        val wait = applyingPage(flow, id, "CHOOSE A SAVE")
        onNet("conflict choice", {
            // U1: a question from SYNC THIS GAME can be answered in any Sync Mode (OFF included).
            val e = engine(anyMode = true)
            if (e == null) {
                toast(CloudNotices.problem("Cloud sync is off or not set up"))
                null
            } else {
                val r = try {
                    // E5: inside a run (the read side of the Clean Up gate, SYNC TIMEOUT, CANCEL SYNC), in every Sync Mode.
                    runCapped { e.sync.resolve(c, resolution) }
                } catch (x: Exception) {
                    Log.w(TAG, "Cloud saves: conflict choice failed", x)
                    ResolveResult.Failed(x.javaClass.simpleName)
                }
                CloudStatusHub.machine.setPending(pendingCount(e.sync))
                Log.i(TAG, scrub("Cloud saves: ${c.game.title} ${c.key.ext} -> $resolution: $r"))
                toast(CloudNotices.redacted(CloudUiText.resolved(r, c.game.title, resolution), ::scrub))
                r
            }
        }) { r ->
            applying.remove(id)
            val next = if (r == null) null else conflictPage(flow, list, index + 1)
            // After the save questions come the eject-state questions.
            if (r != null && next == null) stateQuestions(flow, wait) else flow.step(wait, next)
            reloadMain()
        }
    }

    // --- launch, exit, library scan -------------------------------------------------------------

    /**
     * Call from `loadGameFromSaf` on the game loader, after SaveUi.restoreOnLaunch and before
     * the normal save import. Never throws and never stops the launch.
     *
     *  1. No save on this device and none in slot.'s mirror or backups: the cloud copy is offered
     *     (asked only when "Wait for cloud check" is on or the last library scan saw the file).
     *  2. Otherwise CloudSync.launchCheck: with the wait ON a newer cloud save is downloaded now
     *     (2 s budget; "Cloud saves not checked" when that fails); with it OFF an offer found by
     *     an earlier background check is asked about once, and a new background check starts.
     */
    fun beforeLaunch(
        rawUri: String,
        romName: String,
        romExt: String,
        coreFolder: String,
        saveStem: String,
        shareGbaSaves: Boolean,
    ) {
        val flags = launchFlags.getAndSet(null)
        // 5d: one budget for every check of this launch, the cloud-first offer's included.
        val meter = pendingMeter ?: LaunchMeter()
        pendingMeter = null
        lastMeter = meter
        try {
            if (!prefs.autoConfigured) {
                if (prefs.configured) noteLaunch(saveStem, NotCheckedWhy.MANUAL) // G: the page says why
                return
            }
            localIo.markCurrentThread()
            // Same limit as SaveUi: with Share GBA Saves the save may live under the other core.
            if (LaunchRestore.skipForSharedGba(romExt, shareGbaSaves)) return
            val e = engine() ?: return
            val game = saves.gameForLaunch(rawUri, romName, romExt, coreFolder, saveStem) ?: return
            if (prefs.isPaused(game.core, game.saveStem)) return // G5: no cloud at all for this game
            val mine = flags?.takeIf { it.core == game.core && it.stem == game.saveStem }
            val wait = prefs.waitBeforeLaunch
            val first = e.sync.isFirstSync()
            val missing = if (mine?.cloudRestored == true) {
                CloudMissingSave.Result.NotNeeded // the cloud copy was just restored (offered before the mirror)
            } else {
                val askNetwork = wait || e.sync.hasCloudSave(game)
                meter.charge { stop ->
                    CloudMissingSave(e.dav, saves.index, LaunchBudget.timeoutsLeft(meter.leftMs(prefs.launchBudgetMs))).run(
                        game,
                        saves.locator,
                        saves.sources,
                        saves.restore,
                        askNetwork = askNetwork,
                        recordBase = !first,
                    ) { candidate ->
                        stop()
                        askMissing(game, candidate)
                    }
                }
            }
            // A (FRESH_START): every launch that did not just take the cloud copy says what it started from.
            fun note(declined: Boolean) {
                if (e.sync.noteLaunchStart(game, mine?.restoredLocalCopy == true, declined || mine?.declinedCloud == true)) {
                    Log.i(TAG, "Cloud saves: ${game.title} started without its synced save; its upload will ask")
                }
            }
            when (missing) {
                is CloudMissingSave.Result.Restored -> {
                    Log.i(TAG, "Cloud saves: restored ${game.title} at launch, ${missing.keys.size} files, " +
                        "base ${if (missing.baseRecorded) "recorded" else "not recorded"}")
                    toast(CloudNotices.restored(game.title))
                    noteLaunch(game.title, null)
                    return
                }
                is CloudMissingSave.Result.Failed -> {
                    Log.w(TAG, scrub("Cloud saves: restore at launch failed: ${missing.message}"))
                    toast(CloudNotices.redacted(CloudNotices.restoreFailed(missing.message), ::scrub))
                    note(declined = false)
                    noteLaunch(game.title, NotCheckedWhy.ERROR)
                    return
                }
                CloudMissingSave.Result.Declined -> {
                    // A: the player starts without the synced save: marked fresh AND stale.
                    note(declined = true)
                    noteLaunch(game.title, null)
                    return
                }
                is CloudMissingSave.Result.Unreachable -> {
                    Log.i(TAG, scrub("Cloud saves: launch check for ${game.title} failed: ${missing.failure}"))
                    // A base means this game was synced: a save made now must be asked about later.
                    if (saves.index.get(game.primaryKey)?.cloudBaseSha != null) marks.markStale(game.core, game.saveStem)
                    note(declined = false)
                    CloudStatusHub.machine.checkFailed(missing.failure)
                    toast(CloudUiText.notCheckedToast(NotCheckedWhy.UNREACHABLE, prefs.launchBudgetMs))
                    noteLaunch(game.title, NotCheckedWhy.UNREACHABLE)
                    return
                }
                CloudMissingSave.Result.NotNeeded -> if (mine?.cloudRestored != true) note(declined = false)
            }
            val checked = meter.charge { e.sync.launchCheck(game, wait, meter.leftMs(prefs.launchBudgetMs)) }
            when (val check = checked) {
                LaunchCheck.Proceed -> noteLaunch(game.title, if (wait) null else NotCheckedWhy.WAIT_OFF)
                is LaunchCheck.NotChecked -> {
                    CloudStatusHub.machine.checkFailed(check.why)
                    toast(CloudUiText.notCheckedToast(check.why, prefs.launchBudgetMs))
                    noteLaunch(game.title, check.why)
                }
                is LaunchCheck.Pulled -> {
                    CloudStatusHub.machine.succeeded()
                    toast(CloudNotices.news("Using the cloud save", "It changed on another device"))
                    noteLaunch(game.title, null)
                }
                is LaunchCheck.Offer -> {
                    noteLaunch(game.title, NotCheckedWhy.WAIT_OFF)
                    offer(e.sync, game, check.candidate)
                }
                is LaunchCheck.Asks -> {
                    CloudStatusHub.machine.setPending(pendingCount(e.sync))
                    toast(CloudUiText.needsChoiceToast())
                    noteLaunch(game.title, null)
                }
            }
            if (!wait) network("background check") {
                // Automatic only: not after a switch to MANUAL/OFF or a pause made meanwhile.
                if (prefs.autoConfigured && !prefs.isPaused(game.core, game.saveStem)) e.sync.backgroundCheck(game)
            }
        } catch (error: Exception) {
            Log.w(TAG, "Cloud check before launch skipped", error)
        }
    }

    /** 3.0.20 (A): what the restore questions of the current launch did (SaveUi hook -> [beforeLaunch]). */
    private data class LaunchFlags(
        val core: String,
        val stem: String,
        val restoredLocalCopy: Boolean = false,
        val declinedCloud: Boolean = false,
        val cloudRestored: Boolean = false,
    )

    private val launchFlags = AtomicReference<LaunchFlags?>(null)

    /** 5d: [cloudFirstAtLaunch]'s meter, waiting for [beforeLaunch]; and the launch's, for the state check. Game loader only. */
    private var pendingMeter: LaunchMeter? = null
    private var lastMeter: LaunchMeter? = null

    /** 5d: what the save checks of the current launch spent of the budget, for the state check that follows. */
    fun launchSpentMs(): Long = lastMeter?.spentMs ?: 0L

    private fun launchFlagsFor(game: LibraryGame): LaunchFlags? =
        launchFlags.get()?.takeIf { it.core == game.core && it.stem == game.saveStem }

    /** 3.0.20 (G): keeps the "Last launch check" line of the Cloud Saves page ([why] null = checked). */
    private fun noteLaunch(title: String, why: NotCheckedWhy?) {
        try {
            prefs.lastLaunchCheck = CloudUiText.launchCheckLine(now(), title, CloudUiText.launchResult(why, prefs.launchBudgetMs))
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: launch note not kept", e)
        }
    }

    /**
     * 3.0.20 (A): SaveUi is about to offer a mirror/backup copy for a game with no save here. When
     * the game was synced before (it has a base), the cloud copy is offered first; true when it was
     * restored. A decline is remembered for [beforeLaunch] (the game then starts without its synced
     * save). Runs on the game loader within the launch budget; never throws.
     */
    private fun cloudFirstAtLaunch(game: LibraryGame): Boolean {
        try {
            if (!prefs.autoConfigured || prefs.isPaused(game.core, game.saveStem)) return false
            localIo.markCurrentThread()
            val e = engine() ?: return false
            if (e.sync.isFirstSync() || saves.index.get(game.primaryKey)?.cloudBaseSha == null) return false
            val meter = LaunchMeter()
            pendingMeter = meter
            val r = meter.charge { stop ->
                CloudMissingSave(e.dav, saves.index, LaunchBudget.timeoutsLeft(prefs.launchBudgetMs)).run(
                    game, saves.locator, emptyList(), saves.restore, askNetwork = true, recordBase = true,
                ) { candidate ->
                    stop()
                    ask { answer -> CloudPages.yourSyncedSave(game.title, candidate.label, answer) }
                }
            }
            return when (r) {
                is CloudMissingSave.Result.Restored -> {
                    launchFlags.set(LaunchFlags(game.core, game.saveStem, cloudRestored = true))
                    toast(CloudNotices.restored(game.title))
                    true
                }
                CloudMissingSave.Result.Declined -> {
                    launchFlags.set(LaunchFlags(game.core, game.saveStem, declinedCloud = true))
                    false
                }
                else -> false
            }
        } catch (error: Exception) {
            Log.w(TAG, "Cloud-first offer skipped", error)
            return false
        }
    }

    /**
     * A question the game loader waits for (120 s at most). B, no answer and a page that can't be shown are all no:
     * the answer that changes nothing on this device.
     */
    private fun ask(page: ((Boolean) -> Unit) -> SlotPage): Boolean = SlotAsk.blocking(activity, none = false, page = page)

    private fun askMissing(game: LibraryGame, candidate: Candidate): Boolean =
        ask { answer -> CloudPages.noSaveFound(game.title, candidate.label, answer) }

    /** An offer from an earlier background check: asked once; no answer keeps this device's save. */
    private fun offer(sync: CloudSync, game: LibraryGame, candidate: Candidate) {
        val take = ask { answer -> CloudPages.cloudSaveChanged(game.title, candidate.label, answer) }
        if (!take) {
            sync.declineOffer(game)
            return
        }
        // The same download the "wait" check does (forLaunch: allowed inside the launch window).
        when (val check = sync.launchCheck(game, waitForCloud = true)) {
            is LaunchCheck.Pulled -> toast(CloudNotices.using(game.title))
            is LaunchCheck.NotChecked -> {
                Log.i(TAG, "Cloud saves: ${game.title}: offered save not fetched (${check.why})")
                toast(CloudNotices.problem("Couldn't get the cloud save", CloudNotices.COMPARED_AT_EXIT))
            }
            is LaunchCheck.Asks -> {
                // Same as beforeLaunch: the player said yes, but the files now need a choice.
                CloudStatusHub.machine.setPending(pendingCount(sync))
                toast(CloudUiText.needsChoiceToast())
            }
            else -> {}
        }
    }

    /**
     * The game was ejected and its save exported (`"exited": true`). Call on the game loader after
     * SaveUi.onGameExited. Queues the upload of that game on the network thread.
     */
    fun onGameExited(rawUri: String, coreKey: String) {
        try {
            if (!prefs.autoConfigured) return
            localIo.markCurrentThread()
            val e = engine() ?: return
            val game = saves.gameForExit(rawUri, coreKey) ?: return
            if (prefs.isPaused(game.core, game.saveStem)) return // G5: nothing is uploaded
            CompositeSaveEvents(listOf(e.events)).gameExited(game)
        } catch (error: Exception) {
            Log.w(TAG, "Cloud push after exit skipped", error)
        }
    }

    /**
     * After a library scan (any thread): refreshes the "has a cloud save" flags and syncs every
     * game in the background. Before the first sync is confirmed only the flags are refreshed:
     * the first sync starts from SYNC NOW, where its plan is shown. Silent on failure.
     */
    fun afterLibraryScan() {
        if (!prefs.autoConfigured) return
        network("background sync") {
            if (!prefs.autoConfigured) return@network // switched to MANUAL or OFF while queued
            val e = engine() ?: return@network
            if (isPlaying()) return@network
            val library = localIo.call { saves.library() }
            e.sync.refreshCloudFlags(library)
            if (e.sync.isFirstSync() || isPlaying()) return@network
            runCapped { syncAll(confirmed = false, asker = null) }
        }
    }

    companion object {
        private const val TAG = "SlotCloud"

        /** How often the Cloud Saves page looks whether a sync started or ended. */
        private const val WATCH_MS = 500L

        /** U3: pictures larger than this on a side are not decoded. */
        private const val MAX_PICTURE_PX = 2048

        /** U3: pictures are sampled down to about this many pixels on the short side. */
        private const val CARD_PICTURE_PX = 160

        /** CLOUD COPIES shows at most this many older copies (newest first). */
        private const val MAX_VERSION_CARDS = 8

        /** G2: the SYNC NOW report lists at most this many replaced games with a button each. */
        private const val REPORT_GAMES = 4

        /** The stored password and server name for SlotLog.setSecrets at app start (no CloudUi needed). */
        fun storedSecrets(context: Context): List<String> = try {
            CloudPrefs(SharedPrefsStore(context.getSharedPreferences(CloudPrefs.FILE, Context.MODE_PRIVATE))).logSecrets()
        } catch (e: Exception) {
            emptyList()
        }
    }
}
