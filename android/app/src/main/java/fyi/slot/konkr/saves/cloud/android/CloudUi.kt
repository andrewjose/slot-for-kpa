package fyi.slot.konkr.saves.cloud.android

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.SlotModalDialog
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
import fyi.slot.konkr.saves.cloud.CloudPreset
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.CloudStatusHub
import fyi.slot.konkr.saves.cloud.CancelScope
import fyi.slot.konkr.saves.cloud.CloudRuns
import fyi.slot.konkr.saves.cloud.SyncTimeouts
import fyi.slot.konkr.saves.cloud.CloudSync
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.FirstSyncPlan
import fyi.slot.konkr.saves.cloud.KeyValueStore
import fyi.slot.konkr.saves.cloud.CloudProbe
import fyi.slot.konkr.saves.cloud.LaunchCheck
import fyi.slot.konkr.saves.cloud.LaunchMeter
import fyi.slot.konkr.saves.cloud.LaunchBudget
import fyi.slot.konkr.saves.cloud.NotCheckedWhy
import fyi.slot.konkr.saves.cloud.PreconditionProbe
import fyi.slot.konkr.saves.cloud.Redact
import fyi.slot.konkr.saves.cloud.Resolution
import fyi.slot.konkr.saves.cloud.Side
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import fyi.slot.konkr.ui.SlotNotice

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

    /** G6: the server size was checked (and a warning toasted) once this session. */
    private val storageChecked = AtomicBoolean(false)

    /** G4: the clock warning was toasted once this session. */
    private val clockWarned = AtomicBoolean(false)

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
                Log.setSecrets(prefs.secrets()) // the preset may have set a password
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
                    toast(CloudUiText.pauseToast(paused, game.title))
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
                    if (report != null && report !== before) finished(sync, report, interactive = false)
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

    private fun toast(text: String) = ui {
        if (alive()) SlotNotice.show(text)
    }

    /** Runs [block] on the network thread; a failure is logged (and swallowed). */
    private fun network(what: String, block: () -> Unit) {
        try {
            net.execute(CloudRuns.control.queued {
                try {
                    block()
                } catch (e: Exception) {
                    Log.w(TAG, "Cloud saves: $what failed", e)
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: $what not started", e)
        }
    }

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private fun timeText(ms: Long): String = synchronized(timeFormat) { timeFormat.format(Date(ms)) }

    private fun now(): String = timeText(System.currentTimeMillis())

    private fun redact(text: String): String = Redact.apply(text, prefs.secrets())

    /** For a notice that carries a free-text reason: no credentials, and no server address either. */
    private fun scrub(text: String): String = CloudNotices.reason(redact(text), CloudUiText.hostOf(prefs.url))

    /** One dialog. B (or any dismissal that is not a [go]) runs [onExit]. */
    private inner class Screen(title: String, message: String, private val onExit: () -> Unit, scrollButtons: Boolean = false) {
        private var moving = false
        val dialog = SlotModalDialog(activity, title, message, scrollButtons = scrollButtons) { if (!moving) onExit() }

        fun go(label: String, action: () -> Unit): TextView = dialog.addButton(label) {
            moving = true
            dialog.dismiss()
            action()
        }

        fun stay(label: String, action: () -> Unit): TextView = dialog.addButton(label) { action() }

        /** Closes this dialog from a [stay] button, then runs [action] (onExit does not run). */
        fun leave(action: () -> Unit) {
            moving = true
            dialog.dismiss()
            action()
        }

        fun show() {
            try {
                dialog.show()
            } catch (e: Exception) {
                Log.e(TAG, "Cannot open a cloud saves dialog", e)
                onExit()
            }
        }
    }

    private fun screen(title: String, message: String, onExit: () -> Unit = {}, scrollButtons: Boolean = false, build: Screen.() -> Unit) = ui {
        if (!alive()) {
            onExit()
        } else {
            try {
                val s = Screen(title, message, onExit, scrollButtons)
                s.build()
                s.show()
            } catch (e: Exception) {
                Log.e(TAG, "Cannot build a cloud saves dialog", e)
            }
        }
    }

    /**
     * Asks a yes/no question from a worker thread and BLOCKS until the answer (120 s at most;
     * no answer counts as no and the question goes away). Never call on the UI thread.
     */
    private fun askBlocking(title: String, message: String, yes: String, no: String): Boolean {
        val ready = CountDownLatch(1)
        val answer = AtomicBoolean(false)
        val shown = AtomicReference<Screen?>(null)
        ui {
            if (!alive()) {
                ready.countDown()
            } else {
                try {
                    val s = Screen(title, message, onExit = { ready.countDown() })
                    s.go(yes) {
                        answer.set(true)
                        ready.countDown()
                    }
                    s.go(no) { ready.countDown() }
                    shown.set(s)
                    s.show()
                } catch (e: Exception) {
                    Log.e(TAG, "Cannot open a cloud saves question", e)
                    ready.countDown()
                }
            }
        }
        val answered = try {
            ready.await(ASK_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!answered) {
            ui {
                try {
                    shown.getAndSet(null)?.dialog?.dismiss()
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot close a cloud saves question", e)
                }
            }
        }
        return answered && answer.get()
    }

    // --- the Cloud Saves page (action 57) ------------------------------------------------------

    /** Library > Saves > Cloud Saves. Call on the UI thread. */
    fun showPage() {
        // The status needs the save index (a file read on first use): gather it off the UI thread.
        gameLoader.execute {
            var first: Boolean? = null
            var conflicts: List<CloudConflict> = emptyList()
            var stateQuestions = 0
            var hashedNames = 0
            try {
                localIo.markCurrentThread()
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
            ui { mainPage(first, conflicts, hashedNames, stateQuestions) }
        }
    }

    private fun mainPage(first: Boolean?, conflicts: List<CloudConflict>, hashedNames: Int = 0, stateQuestions: Int = 0) {
        val paused = prefs.pausedCount
        val message = CloudUiText.page(
            prefs.url, prefs.user, prefs.deviceName, prefs.mode, prefs.waitBeforeLaunch,
            redact(prefs.lastStatus), first, conflicts.size + stateQuestions,
            preconditionsIgnored = prefs.preconditions == PreconditionProbe.IGNORED,
            launchCheck = prefs.lastLaunchCheck,
            warnings = CloudUiText.warningsLine(prefs.clockWarning, prefs.storageWarning) +
                (if (paused > 0) " $paused game${if (paused == 1) "" else "s"} paused (Save Backups)." else "") +
                CloudUiText.hashedNamesNote(hashedNames),
        )
        screen(CloudUiText.TITLE, message) {
            if (CloudRuns.control.running) go("CANCEL SYNC") { cancelSync() }
            go("SYNC NOW") { syncNow() }
            go("TEST CONNECTION") { testConnection() }
            go("SERVER AND LOGIN") { accountPage() }
            go("OPTIONS") { optionsPage() }
            val total = conflicts.size + stateQuestions
            if (total > 0) go("CHOOSE SAVES ($total)") { conflictsFlow(conflicts, 0) }
        }
    }

    private fun accountPage() {
        val hadPassword = prefs.password.isNotEmpty()
        screen(
            "SERVER AND LOGIN",
            "Use https:// only. ${CloudUiText.HTTPS_HELP}",
            onExit = { showPage() },
        ) {
            val address = dialog.addInput("SERVER ADDRESS", "https://pc.tailnet.ts.net/")
            address.setText(prefs.url)
            val user = dialog.addInput("USER", "User name on the save server")
            user.setText(prefs.user)
            val password = dialog.addInput(
                "PASSWORD",
                if (hadPassword) "Leave empty to keep the saved one" else "Password",
                password = true,
            )
            val device = dialog.addInput("DEVICE NAME", Build.MODEL ?: "This device")
            device.setText(prefs.deviceName)
            stay("SAVE") {
                val url = address.text.toString().trim()
                val name = user.text.toString().trim()
                val typed = password.text.toString()
                val problem = CloudUiText.urlProblem(url)
                val retype = CloudUiText.mustRetypePassword(prefs.url, prefs.user, url, name)
                when {
                    problem != null -> dialog.setError(problem)
                    name.isEmpty() -> dialog.setError("Enter the user.")
                    // A new server or user never inherits the saved password.
                    retype && typed.isEmpty() -> dialog.setError(CloudUiText.RETYPE_PASSWORD)
                    else -> {
                        val deviceName = device.text.toString().trim()
                        leave {
                            saveAccount(url, name, typed, deviceName)
                            showPage()
                        }
                    }
                }
            }
            go("CANCEL") { showPage() }
        }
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
            storageChecked.set(false)
            clockWarned.set(false)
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
        Log.i(TAG, "Cloud saves: account saved for ${CloudUiText.hostOf(prefs.url)}")
    }

    /** SlotLog redacts the stored password (call after it changes). */
    fun applySecrets() {
        try {
            Log.setSecrets(prefs.secrets())
        } catch (e: Exception) {
            // never fail over logging
        }
    }

    private fun optionsPage() {
        // The undo row needs a file read: off the UI thread first.
        gameLoader.execute {
            val label = try {
                states.undoLabel()
            } catch (e: Exception) {
                null
            }
            ui { optionsPage(label) }
        }
    }

    private fun optionsPage(undoLabel: String?) {
        screen(
            "CLOUD SAVE OPTIONS",
            CloudUiText.OPTIONS_HELP,
            onExit = { showPage() },
        ) {
            var modeRow: TextView? = null
            modeRow = stay(CloudUiText.modeRow(prefs.mode)) {
                prefs.mode = prefs.mode.next()
                modeRow?.text = CloudUiText.modeRow(prefs.mode)
                toast(CloudUiText.modeToast(prefs.mode))
            }
            var waitToggle: TextView? = null
            waitToggle = stay(CloudUiText.toggle("WAIT FOR CLOUD CHECK", prefs.waitBeforeLaunch)) {
                prefs.waitBeforeLaunch = !prefs.waitBeforeLaunch
                waitToggle?.text = CloudUiText.toggle("WAIT FOR CLOUD CHECK", prefs.waitBeforeLaunch)
            }
            var budgetRow: TextView? = null
            budgetRow = stay(CloudUiText.budgetRow(prefs.launchBudgetMs)) {
                prefs.launchBudgetMs = LaunchBudget.next(prefs.launchBudgetMs)
                budgetRow?.text = CloudUiText.budgetRow(prefs.launchBudgetMs)
                toast(CloudUiText.budgetToast(prefs.launchBudgetMs))
            }
            var timeoutRow: TextView? = null
            timeoutRow = stay(CloudUiText.timeoutRow(prefs.syncTimeoutMs)) {
                prefs.syncTimeoutMs = SyncTimeouts.next(prefs.syncTimeoutMs)
                timeoutRow?.text = CloudUiText.timeoutRow(prefs.syncTimeoutMs)
                toast(CloudUiText.timeoutToast(prefs.syncTimeoutMs))
            }
            var statesToggle: TextView? = null
            statesToggle = stay(states.toggleLabel()) { statesToggle?.text = states.toggle() }
            undoLabel?.let { label -> go(label) { states.undoLast() } }
            go("BACK") { showPage() }
        }
    }

    private fun testConnection() {
        val url = prefs.url
        val problem = if (url.isEmpty()) "No server address yet." else CloudUiText.urlProblem(url)
        if (problem != null) {
            result("TEST CONNECTION", problem)
            return
        }
        toast("Testing the server...")
        network("connection test") {
            val dav = WebDavClient(url, prefs.user, prefs.password)
            val sentAt = System.currentTimeMillis()
            val text = when (val o = dav.options()) {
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
            result("TEST CONNECTION", redact(text))
        }
    }

    private fun result(title: String, message: String) {
        screen(title, message, onExit = { showPage() }) {
            go("OK") { showPage() }
        }
    }

    // --- Sync Now and the first-sync plan -----------------------------------------------------

    private fun syncNow() {
        when {
            isPlaying() -> toast(CloudNotices.ejectFirst())
            !prefs.enabled -> toast(CloudNotices.problem("Sync mode is Off", "Change it in Options"))
            prefs.url.isEmpty() || prefs.user.isEmpty() -> toast(CloudNotices.problem("Set the server and login first"))
            CloudUiText.urlProblem(prefs.url) != null -> result(CloudUiText.TITLE, CloudUiText.urlProblem(prefs.url)!!)
            else -> {
                toast("Syncing cloud saves... (Cloud Saves page: CANCEL SYNC stops it)")
                network("sync") { runCapped { syncAll(confirmed = false, interactive = true) } }
            }
        }
    }

    /**
     * Runs one cloud run (on a network thread) under the SYNC TIMEOUT of the options and the CANCEL SYNC
     * button: both stop the same token. A sync in the status bar's cloud icon area is stopped from the Cloud
     * Saves page (the status bar takes no taps).
     */
    private fun <T> runCapped(block: () -> T): T = CloudRuns.control.run(prefs.syncTimeoutMs) { block() }

    /** CANCEL SYNC: stops every cloud run in progress, in-flight requests included. Never blocks. */
    private fun cancelSync() {
        val n = CloudRuns.control.cancelAll()
        toast(if (n > 0) CloudNotices.news("Cancelling the sync") else CloudNotices.flash("No sync is running"))
    }

    /** On the network thread. */
    private fun syncAll(confirmed: Boolean, interactive: Boolean) {
        val e = engine() ?: return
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
            return
        }
        CloudUiText.statusAfter(outcome, now())?.let { prefs.lastStatus = it }
        when (outcome) {
            // A cancelled or timed-out saves run takes the save states with it ("press SYNC NOW to continue").
            // E1: a cancel that landed after the saves part finished still keeps the states from starting.
            is SyncOutcome.Done -> if (!CloudUiText.statesFollow(outcome.report.stopped ?: CancelScope.stopped(), CancelScope.current()?.remainingMs())) {
                finished(e.sync, outcome.report, interactive)
            } else if (interactive && states.enabled) {
                // SYNC NOW: one report for saves and save states, once the states are done.
                states.afterSavesSync(library, interactive = true) { statesReport ->
                    finished(e.sync, outcome.report, interactive = true, statesReport = statesReport)
                }
            } else {
                finished(e.sync, outcome.report, interactive)
                states.afterSavesSync(library, interactive)
            }
            is SyncOutcome.NeedsFirstSyncConfirmation -> if (interactive) {
                val statesLine = states.firstSyncPlanText(library)
                ui { firstSyncPlan(outcome.plan, statesLine) }
            }
            SyncOutcome.GameRunning -> if (interactive) toast(CloudNotices.ejectFirst())
            SyncOutcome.AlreadyRunning -> if (interactive) toast(CloudNotices.alreadyRunning())
            SyncOutcome.NotStarted -> {}
            is SyncOutcome.Unreachable -> {
                Log.i(TAG, "Cloud saves: couldn't sync: " + scrub(CloudUiText.describe(outcome.failure)))
                if (interactive) toast(CloudNotices.syncFailed(outcome.failure))
            }
        }
    }

    /**
     * G6, once per session (and at TEST CONNECTION): the server's quota, else the sum of its
     * listing, against [StorageCheck]'s limits. A warning goes to the page and one toast.
     */
    private fun checkStorageOnce(dav: WebDavApi) {
        if (!storageChecked.compareAndSet(false, true)) return
        try {
            when (val r = StorageCheck.measure(dav)) {
                is DavOk -> {
                    val warning = StorageCheck.warning(r.value).orEmpty()
                    prefs.storageWarning = warning
                    if (warning.isNotEmpty()) toast(warning)
                }
                is DavFailure -> storageChecked.set(false) // try again at the next sync
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: server size check failed", e)
        }
    }

    /** After any finished sync: status line, toast, and (when the player asked) the choices. */
    private fun finished(sync: CloudSync, report: SyncReport, interactive: Boolean, statesReport: StateReport? = null) {
        try {
            // G4: the clock check of this run (the report says it too).
            val clock = ClockCheck.warning(sync.clockSkewMs).orEmpty()
            prefs.clockWarning = clock
            if (clock.isNotEmpty() && !interactive && clockWarned.compareAndSet(false, true)) toast(clock)
            prefs.lastStatus = CloudUiText.statusAfter(report, now()) +
                (statesReport?.let { " | " + it.summary() } ?: "")
            val pending = sync.pendingConflicts()
            val stateQs = states.questionCount()
            CloudUiText.syncToast(report, interactive, pending.size + stateQs, statesReport?.summary())?.let { toast(scrub(it)) }
            if (interactive && clock.isNotEmpty()) toast(clock)
            when {
                // G2: SYNC NOW replaced saves on this device: offer RESTORE PREVIOUS for each.
                interactive && report.replaced.isNotEmpty() -> ui { reportPage(report.replaced.toList(), pending) }
                interactive && pending.isNotEmpty() -> ui { conflictsFlow(pending, 0) }
                interactive && stateQs > 0 -> stateQuestionsStart()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: report failed", e)
        }
    }

    /**
     * G2: the SYNC NOW report when it downloaded over saves of this device: one RESTORE PREVIOUS
     * per replaced game (at most [REPORT_GAMES]; the rest via Save Backups), then the choices.
     */
    private fun reportPage(replaced: List<LibraryGame>, pending: List<CloudConflict>) {
        val shown = replaced.take(REPORT_GAMES)
        val more = replaced.size - shown.size
        val message = "Downloaded over the save on this device: " + shown.joinToString(", ") { it.title } +
            (if (more > 0) " and $more more" else "") +
            ". Each one's previous save is in its Save Backups; RESTORE PREVIOUS puts it back."
        val next: () -> Unit = { if (pending.isNotEmpty()) conflictsFlow(pending, 0) }
        screen("SYNC REPORT", message, onExit = next) {
            for (game in shown) {
                go("${CloudUiText.RESTORE_PREVIOUS}: ${game.title}") { restorePrevious(game, null) { reportPage(replaced, pending) } }
            }
            go("OK") { next() }
        }
    }

    /**
     * G2: RESTORE PREVIOUS for [game]: finds the newest "cloud" backup that differs from the
     * current save, asks, then restores it (backing up the current save first). [back] reopens
     * the screen it came from. Never deletes anything.
     */
    private fun restorePrevious(game: LibraryGame, currentSha: String?, back: () -> Unit) {
        if (isPlaying()) {
            toast(CloudNotices.ejectFirst())
            back()
            return
        }
        gameLoader.execute {
            val info: BackupInfo? = try {
                localIo.markCurrentThread()
                val list = saves.backups.list(game)
                PreviousSave.pick(list, currentSha ?: PreviousSave.currentSha(game, saves.locator))
            } catch (e: Exception) {
                Log.w(TAG, "Cloud saves: previous save lookup failed", e)
                null
            }
            ui {
                if (info == null) {
                    toast(CloudNotices.redacted(CloudUiText.restorePreviousResult(PreviousSave.Result.NoPrevious, game.title), ::scrub))
                    back()
                } else {
                    val size = info.files.firstOrNull { it.ext == "srm" }?.size ?: info.totalSize
                    screen(CloudUiText.RESTORE_PREVIOUS, CloudUiText.restorePreviousQuestion(game.title, timeText(info.createdMs), size),
                        onExit = back) {
                        go("RESTORE") { applyPrevious(game, info, back) }
                        go("CANCEL") { back() }
                    }
                }
            }
        }
    }

    private fun applyPrevious(game: LibraryGame, info: BackupInfo, back: () -> Unit) {
        gameLoader.execute {
            val result = try {
                localIo.markCurrentThread()
                if (isPlaying()) {
                    PreviousSave.Result.Failed("a game is running")
                } else {
                    PreviousSave.restore(game, info, saves.backups, saves.locator, saves.restore, saves.backupSource)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cloud saves: restore previous failed", e)
                PreviousSave.Result.Failed(e.javaClass.simpleName)
            }
            Log.i(TAG, "Cloud saves: restore previous ${game.title}: $result")
            toast(CloudNotices.redacted(CloudUiText.restorePreviousResult(result, game.title), ::scrub))
            ui { back() }
        }
    }

    private fun firstSyncPlan(plan: FirstSyncPlan, statesLine: String = "") {
        screen("FIRST CLOUD SYNC", plan.message() + statesLine) {
            go("SYNC") {
                toast("Syncing cloud saves...")
                network("first sync") { runCapped { syncAll(confirmed = true, interactive = true) } }
            }
            go("NOT NOW") {}
        }
    }

    // --- 3.0.20: SYNC THIS GAME and CLOUD COPIES (Save Backups, every Sync Mode) ---------------------

    /** Why a per-game cloud action cannot run now (shown on a screen), or null. */
    private fun handRefusal(playing: Boolean): String? = when {
        playing || isPlaying() -> CloudUiText.BLOCKED
        CloudRuns.control.exclusiveHeld -> "Clean Up Save Names is working; try again when it has finished."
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
        handRefusal(playing)?.let { why ->
            screen("SYNC THIS GAME", why, onExit = back) { go("OK") { back() } }
            return
        }
        if (prefs.isPaused(game.core, game.saveStem)) {
            screen("SYNC THIS GAME", CloudUiText.syncPausedQuestion(game.title), onExit = back) {
                go("SYNC ONCE") { runSyncThisGame(game, override = true, back = back) }
                go("CANCEL") { back() }
            }
            return
        }
        runSyncThisGame(game, override = false, back = back)
    }

    private fun runSyncThisGame(game: LibraryGame, override: Boolean, back: () -> Unit) {
        toast("Syncing ${game.title}... (Cloud Saves page: CANCEL SYNC stops it)")
        ui { back() }
        network("sync this game") {
            val e = engine(anyMode = true) ?: return@network
            if (e.sync.isFirstSync()) {
                toast(CloudNotices.firstSyncFirst())
                return@network
            }
            runCapped {
                val outcome = CloudStatusHub.machine.tracked({ pendingCount(e.sync) }) { e.sync.syncGame(game, ignorePause = override) }
                Log.i(TAG, redact("Cloud saves: SYNC THIS GAME ${game.title}: $outcome"))
                when (outcome) {
                    is SyncOutcome.Done -> {
                        val report = outcome.report
                        // U2: the states get what is left of the same cap, and nothing when under 1 s is left.
                        val remaining = CancelScope.current()?.remainingMs()
                        if (!CloudUiText.statesFollow(report.stopped ?: CancelScope.stopped(), remaining)) {
                            finished(e.sync, report, interactive = true)
                        } else {
                            states.syncThisGame(game, override, remaining?.coerceAtLeast(1L)) { statesReport ->
                                finished(e.sync, report, interactive = true, statesReport = statesReport)
                            }
                        }
                    }
                    SyncOutcome.GameRunning -> toast(CloudNotices.ejectFirst())
                    SyncOutcome.AlreadyRunning -> toast(CloudNotices.alreadyRunning())
                    SyncOutcome.NotStarted -> toast(CloudNotices.firstSyncFirst())
                    is SyncOutcome.Unreachable -> toast(CloudNotices.syncFailed(outcome.failure))
                    is SyncOutcome.NeedsFirstSyncConfirmation -> toast(CloudNotices.firstSyncFirst())
                }
            }
        }
    }

    /**
     * CLOUD COPIES: what the server holds for this game (current save, older copies in _versions, its save states)
     * next to this device's copy, as cards. Read only against the server; PULL puts a chosen copy on this device
     * (the current save is backed up first; the blank / size guards still ask). Every Sync Mode, once a server is set.
     */
    private fun cloudCopies(game: LibraryGame, playing: Boolean, back: () -> Unit) {
        handRefusal(playing)?.let { why ->
            screen("CLOUD COPIES", why, onExit = back) { go("OK") { back() } }
            return
        }
        toast("Looking at the cloud copies of ${game.title}...")
        network("cloud copies") {
            val e = engine(anyMode = true) ?: return@network
            if (e.sync.isFirstSync()) {
                result("CLOUD COPIES", CloudUiText.FIRST_SYNC_FIRST)
                return@network
            }
            // The read side of the run gate: no Clean Up meanwhile, CANCEL SYNC stops it.
            val listed = runCapped {
                val saves = e.sync.listCopies(game)
                val st = states.listStateCopies(game)
                saves to st
            }
            val here = try {
                localIo.call {
                    saves.locator.location(game)?.let { loc -> loc.store.stat(loc.path(game.primaryKey)) }
                }
            } catch (x: Exception) {
                null
            }
            when (val s = listed.first) {
                is DavFailure -> {
                    Log.i(TAG, scrub("Cloud saves: cloud copies of ${game.title} unreadable: $s"))
                    toast(CloudNotices.copiesUnreadable(s))
                    ui { back() }
                }
                is DavOk -> ui { copiesPage(game, s.value, listed.second, here?.takeIf { !it.isDir }?.let { it.size to it.mtime }, back) }
            }
        }
    }

    private fun copiesPage(
        game: LibraryGame,
        copies: CloudSync.SaveCopies,
        stateCopies: List<fyi.slot.konkr.saves.cloud.StateCopy>,
        here: Pair<Long, Long>?,
        back: () -> Unit,
    ) {
        val reopen: () -> Unit = { cloudCopies(game, false, back) }
        screen("CLOUD COPIES", CloudUiText.copiesHeadline(game.title, copies.versions.size, stateCopies.size), onExit = back, scrollButtons = true) {
            dialog.addCard(CloudUiText.copyCardHere(prefs.deviceName, here) { timeText(it) }) { toast("This is the save on this device.") }
            val pictures = ArrayList<Pair<SlotModalDialog.Card, () -> ByteArray?>>()
            copies.current?.let { cur ->
                val card = dialog.addCard(CloudUiText.copyCard(cur) { timeText(it) }) { leave { confirmPullCopy(game, cur, reopen) } }
                pictures.add(card to { states.cloudCopyInfo(game, fyi.slot.konkr.saves.cloud.CloudLayout.shaFromEtag(cur.etag)).picture })
            }
            for (v in copies.versions.take(MAX_VERSION_CARDS)) {
                dialog.addCard(CloudUiText.copyCard(v) { timeText(it) }) { leave { confirmPullCopy(game, v, reopen) } }
            }
            for (st in stateCopies) {
                val card = dialog.addCard(CloudUiText.stateCard(st) { timeText(it) }) { leave { confirmPullState(game, st, reopen) } }
                st.picturePath?.let { path -> pictures.add(card to { states.statePicture(path) }) }
            }
            go("BACK") { back() }
            if (pictures.isNotEmpty()) {
                Thread({
                    for ((card, fetch) in pictures) {
                        val bmp = try { decode(fetch()) } catch (x: Exception) { null }
                        if (bmp != null) ui { card.setPicture(bmp) }
                    }
                }, "slot-cloud-copies").apply { isDaemon = true }.start()
            }
        }
    }

    private fun confirmPullCopy(game: LibraryGame, copy: fyi.slot.konkr.saves.cloud.SaveCopy, back: () -> Unit, confirmed: Boolean = false, why: String = "") {
        screen("PULL THIS SAVE", why + CloudUiText.pullCopyQuestion(game.title, copy) { timeText(it) }, onExit = back) {
            go(if (confirmed) "PULL ANYWAY" else "PULL") {
                if (isPlaying()) {
                    toast(CloudNotices.ejectFirst())
                    back()
                    return@go
                }
                network("pull a cloud copy") {
                    val e = engine(anyMode = true) ?: return@network
                    val r = runCapped { e.sync.pullCopy(game, copy, confirmed) }
                    when (r) {
                        is CloudSync.PullCopyResult.NeedsConfirm -> ui {
                            confirmPullCopy(game, copy, back, confirmed = true, why = CloudUiText.pullGuardText(r.reasons) + " ")
                        }
                        CloudSync.PullCopyResult.Done -> {
                            toast(CloudNotices.news("Cloud copy is on this device", "Undo: Save Backups > Restore Previous"))
                            ui { back() }
                        }
                        is CloudSync.PullCopyResult.Failed -> {
                            Log.i(TAG, "Cloud saves: ${game.title}: cloud copy not pulled: " + scrub(r.message.toString()))
                            toast(CloudNotices.redacted(CloudNotices.pullFailed(r.message), ::scrub))
                            ui { back() }
                        }
                    }
                }
            }
            go("BACK") { back() }
        }
    }

    private fun confirmPullState(game: LibraryGame, copy: fyi.slot.konkr.saves.cloud.StateCopy, back: () -> Unit, unknownRom: Boolean = false) {
        val question = if (unknownRom) CloudUiText.UNKNOWN_ROM_QUESTION else CloudUiText.pullStateQuestion(game.title, copy)
        screen("PULL THIS STATE", question, onExit = back) {
            go(if (unknownRom) "PULL ANYWAY" else "PUT IN A STATE SLOT") {
                if (isPlaying()) {
                    toast(CloudNotices.ejectFirst())
                    back()
                    return@go
                }
                network("pull a cloud state") {
                    val (slot, why) = runCapped { states.pullStateCopy(game, copy, allowUnknownRom = unknownRom) }
                    if (slot == null && why == fyi.slot.konkr.saves.cloud.ManualStateSync.UNKNOWN_ROM) {
                        ui { confirmPullState(game, copy, back, unknownRom = true) } // E2: the second, named confirmation
                        return@network
                    }
                    if (slot == null) Log.i(TAG, "Cloud saves: ${game.title}: state not pulled: " + scrub(why.toString()))
                    toast(
                        if (slot != null) CloudNotices.stateInSlot(CloudUiText.slotName(slot), game.title)
                        else CloudNotices.redacted(CloudNotices.pullFailed(why), ::scrub),
                    )
                    ui { back() }
                }
            }
            go("BACK") { back() }
        }
    }

    // --- Keep cloud / Keep this device / Keep both ---------------------------------------------

    /**
     * 3.0.20 (H/I): CHOOSE A SAVE shows the two copies as cards (picture of the paired eject state when there is
     * one, size, saved time, device, what is special about it). The pictures load in the background and never
     * hold the screen up. A tap on a card (touch) or A on it asks to confirm that copy; the rows below are the
     * same as before, so the controller works unchanged.
     */
    private fun conflictsFlow(list: List<CloudConflict>, index: Int) {
        // S-ASK: after the save questions come the eject-state questions (asked only once their save was clean).
        if (index >= list.size) {
            stateQuestionsStart()
            return
        }
        val c = list[index]
        val (deviceLines, cloudLines) = CloudUiText.conflictCards(c, prefs.deviceName, null) { timeText(it) }
        screen("CHOOSE A SAVE", CloudUiText.conflictHeadline(c), scrollButtons = true) {
            val deviceCard = dialog.addCard(deviceLines) { leave { confirmCard(list, index, cloud = false) } }
            val cloudCard = dialog.addCard(cloudLines) {
                if (c.remoteMissing) toast("The cloud has no copy of this save.") else leave { confirmCard(list, index, cloud = true) }
            }
            if (!c.remoteMissing) go("KEEP CLOUD") { resolve(list, index, Resolution.KeepCloud) }
            go("KEEP THIS DEVICE") { resolve(list, index, Resolution.KeepDevice) }
            if (!c.remoteMissing) go("KEEP BOTH") { keepBoth(list, index) }
            go(CloudUiText.RESTORE_PREVIOUS) { restorePrevious(c.game, c.localSha) { conflictsFlow(list, index) } }
            val later = go("LATER") {}
            // U10: with no cloud copy the safe first choice is LATER, not an upload.
            if (c.remoteMissing) dialog.initialFocus = later
            loadCardPictures(c, deviceCard, cloudCard)
        }
    }

    /** Best effort, off the UI thread: never blocks or fails the screen. */
    private fun loadCardPictures(c: CloudConflict, deviceCard: SlotModalDialog.Card, cloudCard: SlotModalDialog.Card) {
        try {
            gameLoader.execute {
                val png = try {
                    localIo.markCurrentThread()
                    states.devicePicture(c.game)
                } catch (e: Exception) {
                    null
                }
                decode(png)?.let { bmp -> ui { deviceCard.setPicture(bmp) } }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: device picture skipped", e)
        }
        if (c.remoteMissing) return
        Thread({
            try {
                val info = states.cloudCopyInfo(c.game, c.remoteSha)
                decode(info.picture)?.let { bmp -> ui { cloudCard.setPicture(bmp) } }
                info.device?.let { d ->
                    val line = CloudUiText.conflictCards(c, prefs.deviceName, d) { timeText(it) }.second.first()
                    ui { cloudCard.setLine(0, line) }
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

    /** S-ASK: the open eject-state questions, one screen each, cards like CHOOSE A SAVE. */
    private fun stateQuestionsStart() {
        try {
            gameLoader.execute {
                val list = try {
                    localIo.markCurrentThread()
                    states.stateQuestions()
                } catch (e: Exception) {
                    emptyList()
                }
                if (list.isNotEmpty()) ui { stateFlow(list, 0) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: state questions not shown", e)
        }
    }

    private fun stateFlow(list: List<Pair<LibraryGame, fyi.slot.konkr.saves.cloud.StateIndex.Question>>, index: Int) {
        if (index >= list.size) return
        val (game, q) = list[index]
        val (deviceLines, cloudLines) = CloudUiText.stateQuestionCards(q, prefs.deviceName) { timeText(it) }
        screen("CHOOSE A SAVE STATE", CloudUiText.stateQuestionHeadline(game.title), scrollButtons = true) {
            // L2: a tap on a card asks once more, like the save cards.
            val deviceCard = dialog.addCard(deviceLines) { leave { confirmStateCard(list, index, keepCloud = false) } }
            val cloudCard = dialog.addCard(cloudLines) { leave { confirmStateCard(list, index, keepCloud = true) } }
            go("KEEP CLOUD") { resolveState(list, index, keepCloud = true) }
            go("KEEP THIS DEVICE") { resolveState(list, index, keepCloud = false) }
            go("LATER") { stateFlow(list, index + 1) } // L1: on to the next question
            try {
                gameLoader.execute {
                    val png = try { states.devicePicture(game) } catch (e: Exception) { null }
                    decode(png)?.let { bmp -> ui { deviceCard.setPicture(bmp) } }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cloud saves: state picture skipped", e)
            }
            Thread({
                val bmp = try {
                    decode(states.statePicture(fyi.slot.konkr.saves.cloud.StateLayout.picture(game.core, game.saveStem, q.remoteSha)))
                } catch (e: Exception) {
                    null
                }
                if (bmp != null) ui { cloudCard.setPicture(bmp) }
            }, "slot-cloud-state-picture").apply { isDaemon = true }.start()
        }
    }

    private fun confirmStateCard(list: List<Pair<LibraryGame, fyi.slot.konkr.saves.cloud.StateIndex.Question>>, index: Int, keepCloud: Boolean) {
        val game = list[index].first
        screen("CHOOSE A SAVE STATE", CloudUiText.stateCardConfirm(game.title, keepCloud), onExit = { stateFlow(list, index) }) {
            go(if (keepCloud) "USE THE CLOUD STATE" else "KEEP THIS DEVICE'S STATE") { resolveState(list, index, keepCloud) }
            go("BACK") { stateFlow(list, index) }
        }
    }

    private fun resolveState(list: List<Pair<LibraryGame, fyi.slot.konkr.saves.cloud.StateIndex.Question>>, index: Int, keepCloud: Boolean) {
        val (game, q) = list[index]
        if (isPlaying()) {
            toast(CloudNotices.ejectFirst())
            return
        }
        if (CloudRuns.control.exclusiveHeld) {
            toast(CloudNotices.cleanUpRunning())
            return
        }
        network("state choice") {
            val r = runCapped { states.resolveStateQuestion(game, q, keepCloud) }
            Log.i(TAG, redact("Cloud saves: state of ${game.title} -> ${if (keepCloud) "cloud" else "this device"}: $r"))
            engine(anyMode = true)?.let { CloudStatusHub.machine.setPending(pendingCount(it.sync)) }
            toast(CloudNotices.redacted(CloudUiText.stateResolved(r, game.title), ::scrub))
            ui { stateFlow(list, index + 1) }
        }
    }

    private fun confirmCard(list: List<CloudConflict>, index: Int, cloud: Boolean) {
        val c = list[index]
        screen("CHOOSE A SAVE", CloudUiText.cardConfirm(c, cloud), onExit = { conflictsFlow(list, index) }) {
            if (cloud) go("USE THE CLOUD COPY") { resolve(list, index, Resolution.KeepCloud) }
            else go("KEEP THIS DEVICE'S COPY") { resolve(list, index, Resolution.KeepDevice) }
            go("BACK") { conflictsFlow(list, index) }
        }
    }

    private fun keepBoth(list: List<CloudConflict>, index: Int) {
        val c = list[index]
        screen(
            "KEEP BOTH",
            "Which copy should ${c.game.title} use now? The other one is kept in the cloud's " +
                "_versions folder and in _replaced on this device.",
            onExit = { conflictsFlow(list, index) },
        ) {
            go("USE THE CLOUD COPY") { resolve(list, index, Resolution.KeepBoth(Side.CLOUD)) }
            go("USE THIS DEVICE'S COPY") { resolve(list, index, Resolution.KeepBoth(Side.DEVICE)) }
            go("BACK") { conflictsFlow(list, index) }
        }
    }

    private fun resolve(list: List<CloudConflict>, index: Int, resolution: Resolution) {
        val c = list[index]
        if (isPlaying()) {
            toast(CloudNotices.ejectFirst())
            return
        }
        // E5: not while Clean Up Save Names works (it renames what the answer would write).
        if (CloudRuns.control.exclusiveHeld) {
            toast(CloudNotices.cleanUpRunning())
            return
        }
        network("conflict choice") {
            // U1: a question from SYNC THIS GAME can be answered in any Sync Mode (OFF included).
            val e = engine(anyMode = true)
            if (e == null) {
                toast(CloudNotices.problem("Cloud sync is off or not set up"))
                return@network
            }
            // E5: inside a run (the read side of the Clean Up gate, SYNC TIMEOUT, CANCEL SYNC), in every Sync Mode.
            val r = runCapped { e.sync.resolve(c, resolution) }
            CloudStatusHub.machine.setPending(pendingCount(e.sync))
            Log.i(TAG, redact("Cloud saves: ${c.game.title} ${c.key.ext} -> $resolution: $r"))
            toast(CloudNotices.redacted(CloudUiText.resolved(r, c.game.title), ::scrub))
            ui { conflictsFlow(list, index + 1) }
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
                    askBlocking(
                        "YOUR SYNCED SAVE",
                        "No save for ${game.title} on this device. The cloud has the save you synced (${candidate.label}): " +
                            "use it? (slot.'s own older copy is offered next if you say no.)",
                        "USE CLOUD SAVE",
                        "NOT THIS ONE",
                    )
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

    private fun askMissing(game: LibraryGame, candidate: Candidate): Boolean = askBlocking(
        "NO SAVE FOUND",
        "No save for ${game.title} on this device. Use the ${candidate.label}?",
        "USE IT",
        "START WITHOUT",
    )

    /** An offer from an earlier background check: asked once; no answer keeps this device's save. */
    private fun offer(sync: CloudSync, game: LibraryGame, candidate: Candidate) {
        val take = askBlocking(
            "CLOUD SAVE CHANGED",
            "The cloud save for ${game.title} changed on another device (${candidate.label}); this device's did not. " +
                "Use the cloud one? This device's save is backed up first.",
            "USE CLOUD SAVE",
            "KEEP THIS DEVICE'S",
        )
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
            runCapped { syncAll(confirmed = false, interactive = false) }
        }
    }

    companion object {
        private const val TAG = "SlotCloud"
        private const val ASK_TIMEOUT_S = 120L

        /** U3: pictures larger than this on a side are not decoded. */
        private const val MAX_PICTURE_PX = 2048

        /** U3: pictures are sampled down to about this many pixels on the short side. */
        private const val CARD_PICTURE_PX = 160

        /** CLOUD COPIES shows at most this many older copies (newest first). */
        private const val MAX_VERSION_CARDS = 8

        /** G2: the SYNC NOW report lists at most this many replaced games with a button each. */
        private const val REPORT_GAMES = 4

        /** The stored password for SlotLog.setSecrets at app start (no CloudUi needed). */
        fun storedSecrets(context: Context): List<String> = try {
            CloudPrefs(SharedPrefsStore(context.getSharedPreferences(CloudPrefs.FILE, Context.MODE_PRIVATE))).secrets()
        } catch (e: Exception) {
            emptyList()
        }
    }
}
