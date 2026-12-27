package fyi.slot.konkr.saves.cloud.android

import fyi.slot.konkr.sync.SavesPart
import fyi.slot.konkr.sync.SavesTally
import fyi.slot.konkr.sync.PendingUpload
import fyi.slot.konkr.sync.SyncItem
import fyi.slot.konkr.sync.android.SyncNowUi
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.cloud.StateNeedKind
import fyi.slot.konkr.saves.cloud.ProblemText
import fyi.slot.konkr.saves.cloud.ProblemSource
import fyi.slot.konkr.saves.cloud.ProblemLedger
import fyi.slot.konkr.saves.cloud.ProblemRules
import fyi.slot.konkr.saves.cloud.Problem
import fyi.slot.konkr.roms.RomSyncPrefs
import fyi.slot.konkr.roms.RomQueue
import fyi.slot.konkr.roms.RomQState
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.net.TailscaleLimit
import fyi.slot.konkr.net.TailscaleWake
import fyi.slot.konkr.roms.android.RomRuntime
import fyi.slot.konkr.saves.BackupInfo
import fyi.slot.konkr.saves.Candidate
import fyi.slot.konkr.saves.FileSaveStore
import fyi.slot.konkr.saves.LaunchRestore
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.SaveEvents
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.SaveNameCleanup
import fyi.slot.konkr.saves.StartedFile
import fyi.slot.konkr.saves.android.AndroidSaves
import fyi.slot.konkr.saves.android.SaveBackupsCloud
import fyi.slot.konkr.saves.android.SaveUi
import fyi.slot.konkr.saves.cloud.AutoResults
import fyi.slot.konkr.saves.cloud.AutoSyncPolicy
import fyi.slot.konkr.saves.cloud.CancelScope
import fyi.slot.konkr.saves.cloud.CancelToken
import fyi.slot.konkr.saves.cloud.ClockCheck
import fyi.slot.konkr.saves.cloud.CloudConflict
import fyi.slot.konkr.saves.cloud.CloudEvents
import fyi.slot.konkr.saves.cloud.CloudIndicator
import fyi.slot.konkr.saves.cloud.CloudKnown
import fyi.slot.konkr.saves.cloud.CloudLayout
import fyi.slot.konkr.saves.cloud.CloudMarks
import fyi.slot.konkr.saves.cloud.CloudNow
import fyi.slot.konkr.saves.cloud.CloudOwed
import fyi.slot.konkr.saves.cloud.CloudPages
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.CloudPreset
import fyi.slot.konkr.saves.cloud.CloudProbe
import fyi.slot.konkr.saves.cloud.CloudReport
import fyi.slot.konkr.saves.cloud.CloudReportWait
import fyi.slot.konkr.saves.cloud.CloudRuns
import fyi.slot.konkr.saves.cloud.CloudStates
import fyi.slot.konkr.saves.cloud.CloudStatusHub
import fyi.slot.konkr.saves.cloud.CloudSync
import fyi.slot.konkr.saves.cloud.ConflictReason
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.HeldGames
import fyi.slot.konkr.saves.cloud.KeyValueStore
import fyi.slot.konkr.saves.cloud.LaunchBudget
import fyi.slot.konkr.saves.cloud.LaunchCheck
import fyi.slot.konkr.saves.cloud.LaunchMeter
import fyi.slot.konkr.saves.cloud.ManualStateSync
import fyi.slot.konkr.saves.cloud.NotCheckedWhy
import fyi.slot.konkr.saves.cloud.Owed
import fyi.slot.konkr.saves.cloud.OwedFacts
import fyi.slot.konkr.saves.cloud.PreconditionProbe
import fyi.slot.konkr.saves.cloud.PreviousSave
import fyi.slot.konkr.saves.cloud.PullMissingReport
import fyi.slot.konkr.saves.cloud.PullWanted
import fyi.slot.konkr.saves.cloud.Reach
import fyi.slot.konkr.saves.cloud.ReachCause
import fyi.slot.konkr.saves.cloud.ReachNetwork
import fyi.slot.konkr.saves.cloud.Redact
import fyi.slot.konkr.saves.cloud.Resolution
import fyi.slot.konkr.saves.cloud.ResolveResult
import fyi.slot.konkr.saves.cloud.SaveCopy
import fyi.slot.konkr.saves.cloud.SlotChoice
import fyi.slot.konkr.saves.cloud.SlotQuestion
import fyi.slot.konkr.saves.cloud.SlotQuestionList
import fyi.slot.konkr.saves.cloud.SlotTarget
import fyi.slot.konkr.saves.cloud.StateCopy
import fyi.slot.konkr.saves.cloud.StateId
import fyi.slot.konkr.saves.cloud.WantedOpen
import fyi.slot.konkr.saves.cloud.StateIndex
import fyi.slot.konkr.saves.cloud.StateLayout
import fyi.slot.konkr.saves.cloud.StateReport
import fyi.slot.konkr.saves.cloud.StorageCheck
import fyi.slot.konkr.saves.cloud.SyncMode
import fyi.slot.konkr.saves.cloud.SyncOutcome
import fyi.slot.konkr.saves.cloud.SyncTiming
import fyi.slot.konkr.saves.cloud.SyncReport
import fyi.slot.konkr.saves.cloud.SyncTimeouts
import fyi.slot.konkr.saves.cloud.TrackedDav
import fyi.slot.konkr.saves.cloud.WaitItem
import fyi.slot.konkr.saves.cloud.WebDavApi
import fyi.slot.konkr.saves.cloud.WebDavClient
import fyi.slot.konkr.saves.cloud.valueOrNull
import fyi.slot.konkr.setup.SetupCheckFail
import fyi.slot.konkr.setup.SetupFlow
import fyi.slot.konkr.setup.SetupName
import fyi.slot.konkr.setup.SetupNameSeen
import fyi.slot.konkr.setup.SetupPages
import fyi.slot.konkr.setup.SetupProbe
import fyi.slot.konkr.setup.SetupServerFiles
import fyi.slot.konkr.sync.SyncActivity
import fyi.slot.konkr.sync.SyncSource
import fyi.slot.konkr.sync.SyncText
import fyi.slot.konkr.sync.SyncWork
import fyi.slot.konkr.sync.android.SyncKeepAlive
import fyi.slot.konkr.sync.android.SyncNotifier
import fyi.slot.konkr.sync.android.SyncUploads
import fyi.slot.konkr.ui.SlotAsk
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageHost
import fyi.slot.konkr.ui.SlotPageSession
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    override fun putStringNow(key: String, value: String?) {
        val stored = prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()
        if (!stored) Log.w("SlotCloud", "$key kept in memory only: the settings could not be written")
    }
}

/**
 * Cloud save sync on Android (task G, WG5): the Cloud Saves page (Library > Saves, UI
 * action 57), the first-sync plan, the Keep cloud / Keep this device / Keep both question, the
 * check before a launch, the push after an eject and the background sync after a library scan.
 *
 * Wiring (MainActivity; docs/onboarding/SPEC.md section 8 has the exact calls):
 *  - action 57 -> [showPage];
 *  - `loadGameFromSaf`, on the game loader, right after SaveUi.restoreOnLaunch -> [beforeLaunch];
 *  - `drainPendingSaveFlush`, on the game loader -> [onGameEjected] with `"exited": true`, [onGameSuspended] with
 *    `"suspended": true`;
 *  - onResume, onPause -> [onForeground], [onBackground]; the network callback -> [onNetwork], [onNetworkLost];
 *  - after a library scan -> [onLibraryReady]; the shelf is idle -> [onShelfIdle]; onDestroy -> [close];
 *  - app start -> `SlotLog.setSecrets(CloudUi.storedSecrets(context))`.
 *
 * When it runs by itself is [CloudAuto]'s to decide; what is owed is [CloudOwed]'s.
 *
 * Threads: all network work runs on [net] (one thread), except the launch check, which runs on
 * the game loader within its budget. Local file work of the sync engine goes through the
 * game loader ([localIo], re-entrant). Dialogs on the UI thread. Nothing here blocks a launch
 * for more than the cloud check (Launch Check Wait), Tailscale's 8 s, a state's download (15 s) or a question the
 * player is asked (120 s at most), and every failure is logged and swallowed. Nothing syncs while a game runs or launches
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
    /** A game is loaded and its launch is over ([isPlaying] is true from the start of the launch on). Any thread. */
    private val gameRuns: () -> Boolean,
    /** Pauses the loaded game into its menu (true), or lets it go on when that is what paused it (false). Any thread. */
    private val pauseGame: (Boolean) -> Unit = {},
    /** Save and eject the loaded game. Any thread. */
    private val ejectGame: () -> Unit = {},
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

    /** What did not sync and will not by itself (Cloud Saves > Didn't Sync). */
    /** Games already named in the log as left out. */
    private val leftOutLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val problems by lazy { ProblemLedger(File(cloudDir, "problems.tsv")) }

    private val marks: CloudMarks by lazy { CloudMarks(File(cloudDir, "marks.tsv")) }

    /** G2: the games with a save on the server, as last seen. One for every engine of this process. */
    private val known: CloudKnown by lazy { CloudKnown(File(cloudDir, "known.tsv")) }

    /** G1: written by ROM Sync, in any process state. */
    private val pullWanted: PullWanted by lazy { PullWanted(File(cloudDir, "pull-wanted.tsv")) }

    private val pacer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "slot-cloud-pacer").apply { isDaemon = true }
    }

    // What the background work knows, for the icon and the pages. Written on the worker threads.
    /** What is owed ([countOwed]). */
    @Volatile private var owed = Owed()
    @Volatile private var pending: List<PendingUpload> = emptyList()
    /** The library as last read; null before the first look. */
    @Volatile private var library: LibraryIndex? = null
    /** The device has a network. */
    @Volatile private var online = true
    /** Why the last try got no answer; null once one did. */
    @Volatile private var lastCause: ReachCause? = null
    /** elapsedRealtime of that try. */
    @Volatile private var lastSilent = 0L
    /** The server was away since the last good run. */
    @Volatile private var wasAway = false
    /** [SyncReport.held] of the last run. */
    @Volatile private var held: Set<StateId> = emptySet()
    /** G1: downloaded games on the shelf whose save is still to be looked for. */
    @Volatile private var wantedOpen = 0

    /** The downloaded games still open after the last look, for the debug report. */
    @Volatile private var wantedList: List<Pair<StateId, WantedOpen>> = emptyList()
    /** The game that is loaded or being launched. */
    @Volatile private var loaded: LibraryGame? = null
    /** ST9: [loaded], when what it wrote at the last sleep has not been sent. */
    @Volatile private var asleep: Asleep? = null

    /** One sleep, not only its game: the same game may be put to sleep again while the upload still runs. */
    private class Asleep(val game: LibraryGame)
    /** C6: START ANYWAY was chosen since slot came to the front. */
    @Volatile private var quietUntilFront = false
    /** The questions that were announced, and the causes that were said since slot came to the front. */
    private val notified: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val reachSaid: MutableSet<ReachCause> = ConcurrentHashMap.newKeySet()
    private val wake = TailscaleLimit(SystemClock::elapsedRealtime)
    /** The eject whose uploads are being queued. Game loader only. */
    private var eject: Eject? = null
    /** How the push that just ran on this thread ended (CloudEvents.onPushEnded). */
    private val pushed = ThreadLocal<SyncOutcome?>()
    /** For the upload job, while this screen lives. */
    private val uploads: () -> Boolean = { auto.sendOwed() }

    /** Pending from saving a new server/user until the old server's records are cleared. */
    private val reset = AccountReset(prefs)

    /** When it all runs by itself. */
    private val auto = CloudAuto(AutoWork(), pacer, SystemClock::elapsedRealtime)

    /** Cloud save states (3.0.18): the resume state after an eject, on its own thread. */
    val states: CloudStatesUi get() = statesLazy.value

    private val statesLazy = lazy {
        CloudStatesUi(activity, gameLoader, uiHandler, isPlaying, saveUi, prefs,
            CloudStatePrefs(SharedPrefsStore(activity.getSharedPreferences(CloudPrefs.FILE, Context.MODE_PRIVATE))),
            localIo = localIo,
            backend = { anyMode -> engine(anyMode)?.let { it.dav to it.sync } },
            // MANUAL: states move only on SYNC NOW. OFF: CloudStatesUi.enabled needs prefs.configured.
            manualMode = { !prefs.automatic },
            launchNotes = { launchNotes },
            unchecked = { game, why, failure -> askUnchecked(game, why, failure) },
            causeText = { failure -> failure?.let { causeOf(it) }?.let { Reach.sentence(it) }.orEmpty() },
            changed = { auto.recount() },
            uncopied = ::isUncopied,
            ran = ::noteStates,
        )
    }

    /** The game that is loaded or being launched, a GBA game with Share GBA Saves too. */
    @Volatile private var playing: LibraryGame? = null

    /**
     * ST10: the newest save of this game is not in the save folder: its copy failed at the eject or the sleep, or (A1) slot.
     * ended in the middle of the game. Any thread but the UI's. Of the game that is loaded only the first counts: what it
     * writes while it runs is not due in the folder yet.
     */
    private fun isUncopied(core: String, stem: String): Boolean = prefs.isUncopied(core, stem) ||
        (playing?.let { it.core == core && it.saveStem == stem } != true && try {
            // Nothing is queued for the game loader behind a launch: until then the game is left alone.
            saves.ownNewer(core, stem) { look -> if (!localIo.onOwnerThread() && isPlaying()) true else localIo.call(look) }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: slot.'s own copy of $core/$stem could not be compared", e)
            false
        })

    /**
     * Whether the game of the ROM at [uri] has a save or an eject state that is not in the cloud yet. False for a game
     * that is paused or that Cloud Saves does not know. Not on the UI thread; asks no server, never throws.
     */
    fun hasUnsentSave(uri: String): Boolean = try {
        val game = if (prefs.configured) library?.byUri(uri) else null
        if (game == null || prefs.isPaused(game.core, game.saveStem)) false
        else (engine()?.sync?.isUnsent(game) ?: marks.isUnsent(game.core, game.saveStem)) ||
            isUncopied(game.core, game.saveStem) ||
            StateId(game.core, game.saveStem) in states.owed().unsent
    } catch (e: Exception) {
        Log.w(TAG, "Cloud saves: could not tell whether a save is unsent", e)
        false
    }

    /** `_replaced/` for games whose saves only live in slot. (no save folder). */
    private val replacedFallback: FileSaveStore by lazy { FileSaveStore(cloudDir) }

    /** G6: the server size was checked once this session. */
    private val storageChecked = AtomicBoolean(false)

    init {
        // The screen was made again in this process: the one before must not go on beside this one, with its own lock.
        live?.get()?.supersede()
        live = WeakReference(this)
        // The status bar's cloud icon shows only while sync is MANUAL or AUTOMATIC with a server set.
        CloudStatusHub.enabled = { prefs.configured }
        val me = WeakReference(this)
        CloudStatusHub.report = { me.get()?.debugReport() }
        hookSaveBackups()
        applyPersonalPreset()
        SyncKeepAlive.init(activity)
        SyncUploads.run = uploads
        // slot ended between a new account and the clearing of the old one's records: no engine before that is done.
        if (reset.pending) uiHandler.post { finishReset() }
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
                    if (paused) auto.recount() else auto.wantAll()
                }
                return CloudUiText.pauseRow(prefs.isPaused(game.core, game.saveStem))
            }

            override fun cloudFirstAtLaunch(game: LibraryGame): MissingAnswer = this@CloudUi.cloudFirstAtLaunch(game)

            override fun autosaveCount(game: LibraryGame): Int = states.autosaveCount(game)

            override fun handActions(game: LibraryGame): Boolean = prefs.url.isNotEmpty() && prefs.user.isNotEmpty()

            override fun syncThisGame(game: LibraryGame, playing: Boolean, back: () -> Unit) =
                this@CloudUi.syncThisGame(game, playing, back)

            override fun cloudCopies(game: LibraryGame, playing: Boolean, back: () -> Unit) =
                this@CloudUi.cloudCopies(game, playing, back)

            override fun openAutosaves(game: LibraryGame, playing: Boolean, back: () -> Unit) =
                states.openAutosaves(game, playing, back)

            override fun savesReplaced(games: List<LibraryGame>) = this@CloudUi.savesReplaced(games)

            override fun restoredLocalCopyAtLaunch(game: LibraryGame) {
                launchFlags.set(LaunchFlags(game.core, game.saveStem, restoredLocalCopy = true, declinedCloud = launchFlagsFor(game)?.declinedCloud == true))
            }

            override fun forgetState(core: String, name: String) = states.forgetKey(core, name)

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
                    if (marks.isUnsent(core, game.saveStem)) { // H5: or the old name would stay unsent for good
                        marks.markUnsent(core, plain)
                        marks.clearUnsent(core, game.saveStem)
                    }
                    // G5: a game that was paused stays so.
                    if (prefs.isPaused(core, game.saveStem)) prefs.setPaused(core, plain, true)
                    // ST10 goes with the game: the renamed file is still the older one.
                    if (prefs.isUncopied(core, game.saveStem)) {
                        prefs.setUncopied(core, plain, true)
                        prefs.setUncopied(core, game.saveStem, false)
                    }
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
    /** A newer [CloudUi] exists in this process: no engine of this one's is made again. */
    @Volatile private var superseded = false

    /** The engine for the current account, or null when sync is off or not usable. */
    @Synchronized
    private fun engine(anyMode: Boolean = false): Engine? {
        // 3.0.20: SYNC THIS GAME and CLOUD COPIES work in every Sync Mode (OFF included) once a server is set.
        if (!prefs.configured && !(anyMode && prefs.url.isNotEmpty() && prefs.user.isNotEmpty())) return null
        if (reset.pending || superseded) return null // the old server's bases are still being cleared
        val url = prefs.url
        if (CloudUiText.urlProblem(url) != null) return null
        val user = prefs.user
        val password = prefs.password
        engine?.let { if (it.url == url && it.user == user && it.password == password) return it }
        engine?.let { // another login: the old engine must not go on beside the new one
            it.sync.retire()
            CloudStatusHub.machine.reset()
        }
        val dav = TrackedDav(WebDavClient(url, user, password), SyncActivity)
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
            // ST10: a game whose newest save is not in the save folder is left alone like a paused one.
            isPaused = { core, stem -> prefs.isPaused(core, stem) || isUncopied(core, stem) },
            // G4: the last known skew survives an app restart, so the launch check before this
            // session's first sync still refuses newest-wins; every clock check updates it.
            initialClockSkewMs = prefs.clockSkewMs,
            onClockCheck = { prefs.rememberClockCheck(it) },
            launchBudgetMs = { prefs.launchBudgetMs },
            firstSyncDone = { prefs.firstSyncDone },
            onFirstSync = { prefs.firstSyncDone = it },
            known = known,
            stateSides = { game, askServer -> states.sides(game, askServer) },
            timing = { Log.i(SyncTiming.TAG, it) },
        )
        val events = CloudEvents(
            sync,
            enabled = { prefs.autoConfigured },
            runAsync = { task -> pushAfterEject(sync, task) },
            paused = { g -> prefs.isPaused(g.core, g.saveStem) || isUncopied(g.core, g.saveStem) },
            resolve = { g -> localIo.call { saves.refreshed(g) } },
            manual = { prefs.configured && !prefs.automatic },
            onPushEnded = { _, outcome -> pushed.set(outcome) },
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

    // --- guided setup (setup/android/SetupUi) --------------------------------------------------

    /** Saves restored by the syncs of this process; the setup counts from where it started. */
    @Volatile var savesRestored = 0
        private set

    /** Questions that wait for the player. */
    val waitingCount: Int get() = owed.waiting.size

    /** This build's server preset, or null (the published build). Reads an asset: not for every frame. */
    fun setupPreset(): CloudPreset? = try {
        CloudPreset.parse(activity.assets.open(CloudPreset.ASSET).use { String(it.readBytes(), Charsets.UTF_8) })
    } catch (e: Exception) {
        null
    }

    /** The server form of step 1. The stored password is not in it. */
    fun accountForm(): CloudPages.AccountForm = SetupPages.form(
        prefs.url, prefs.user, prefs.deviceName, hasPassword = prefs.password.isNotEmpty(), preset = setupPreset())

    /** SAVE on [form]: null when it was stored, else why not (also set on the form). */
    fun saveForm(form: CloudPages.AccountForm): String? {
        form.problem = form.check(prefs.url, prefs.user)
        if (form.problem == null) {
            saveAccount(form.url.trim(), form.user.trim(), form.password, form.device.trim())
            reloadMain()
        }
        return form.problem
    }

    /** Another name for this device (P7); everything else stays. */
    fun setupDeviceName(name: String) = saveAccount(prefs.url, prefs.user, "", name)

    /**
     * The connection test without its page. [wake]: RETRY after Tailscale was down, so it is asked to connect first.
     * [then] on the UI thread.
     */
    fun setupProbe(wake: Boolean, then: (SetupProbe) -> Unit) {
        val url = prefs.url
        onNet("setup check", {
            if (CloudUiText.urlProblem(url) != null) {
                // Refused here, without a request: cleartext only ever to this device.
                SetupFlow.probeFailed(DavFailure.Refused("http"), Reach.hostOf(url), emptyList())
            } else {
                if (wake) wakeForPlayer()
                val dav = WebDavClient(url, prefs.user, prefs.password)
                val failure: DavFailure? = when (val o = dav.options()) {
                    is DavFailure -> o
                    is DavOk -> when (val s = dav.stat("${CloudLayout.ROOT}/")) {
                        is DavOk -> null
                        is DavFailure.NotFound -> null // the first sync makes it
                        is DavFailure -> s
                    }
                }
                if (failure != null) {
                    SetupFlow.probeFailed(failure, Reach.hostOf(url), networks())
                } else {
                    val found = CloudProbe.run(dav)
                    if (found != PreconditionProbe.UNKNOWN) prefs.preconditions = found
                    SetupProbe.Passed
                }
            }
        }) { result ->
            then(result ?: SetupProbe.Failed(SetupCheckFail.OTHER, "The check didn't finish."))
        }
    }

    private val setupStore by lazy { SharedPrefsStore(activity.getSharedPreferences(CloudPrefs.FILE, Context.MODE_PRIVATE)) }

    private fun neverSynced(seen: Boolean?): Boolean =
        SetupNameSeen.neverSynced(localIo.call { saves.index.all().any { it.cloudBaseSha != null } }, prefs.firstSyncDone, seen)

    private fun seenName(name: String): Boolean? =
        SetupNameSeen.decode(setupStore.getString(KEY_NAME_SEEN), SetupNameSeen.key(prefs.url, name))

    /**
     * P7: before this install's first sync writes `_devices/<name>.json`, notes whether another device's file is
     * there. Network thread. A look that fails is made again next time.
     */
    private fun noteDeviceName(dav: WebDavApi) {
        try {
            val name = CloudLayout.safeDevice(prefs.deviceName)
            if (seenName(name) != null || !neverSynced(null)) return
            val taken = when (dav.stat(CloudLayout.deviceFile(name))) {
                is DavOk -> true
                is DavFailure.NotFound -> false
                is DavFailure -> return
            }
            setupStore.putStringNow(KEY_NAME_SEEN, SetupNameSeen.encode(SetupNameSeen.key(prefs.url, name), taken))
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: the device name was not looked up")
        }
    }

    /** Step 2b: does another device sync under this name. [then] on the UI thread. */
    fun setupNameLookup(then: (SetupName) -> Unit) {
        onNet("setup device name", {
            val dav = WebDavClient(prefs.url, prefs.user, prefs.password)
            val name = CloudLayout.safeDevice(prefs.deviceName)
            noteDeviceName(dav)
            val seen = seenName(name)
            if (!neverSynced(seen)) {
                SetupName(neverSynced = false, taken = false, suggested = "")
            } else if (seen == null) {
                null // the server did not say
            } else if (!seen) {
                SetupName(neverSynced = true, taken = false, suggested = "")
            } else {
                SetupServerFiles.devices { dav.propfind(it, 1) }?.let { names ->
                    SetupName(neverSynced = true, taken = true, suggested = SetupFlow.nextName(name, names + name))
                }
            }
        }) { found ->
            then(found ?: SetupName(true, false, "",
                SetupProbe.Failed(SetupCheckFail.OTHER, "The server's devices can't be read.")))
        }
    }

    /**
     * Gets the saves of the downloaded games now, as a run by itself would (G1). [then] on the UI thread; false: the
     * server was not reached or something else was in the way, so ask again. Nothing to do (sync Off) is true.
     */
    fun setupSync(then: (Boolean) -> Unit) {
        onNet("setup saves", {
            if (!prefs.configured) return@onNet true
            val e = engine()
            if (isPlaying() || e == null || CloudRuns.control.namesPending) return@onNet false
            runCapped {
                listing {
                    noteDeviceName(e.dav)
                    val result = getWanted(e, libraryNow())
                    countOwed(retry = false, settled = false)
                    result != AutoSyncPolicy.Result.UNREACHABLE && result != AutoSyncPolicy.Result.UNREACHABLE_NO_NET &&
                        result != AutoSyncPolicy.Result.BUSY
                }
            }
        }) { reached -> then(reached == true) }
    }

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
        var now = ""
        val page: SlotPage = CloudPages.main({ mainView(this) }, object : CloudPages.MainActions {
            override fun sync() = syncNow(this@Main)
            override fun cancel() {
                // a Sync Now that is at its ROMs has no cloud run to stop
                if (!CloudRuns.control.running && SyncNowUi.running) SyncNowUi.cancelRunning()
                else cancelSync(waiting = this@Main.syncing)
            }
            override fun test() = testConnection(flow, this@Main)
            override fun account() = accountPage(this@Main)
            override fun options() = optionsPage(flow)
            override fun choose() = chooseSaves(flow, conflicts)
            override fun waiting() = flow.host.open(waitingPage(flow))
            override fun problems() = flow.host.open(CloudPages.problems({ this@CloudUi.problems.visible() }) { p ->
                flow.host.open(CloudPages.problem(p, ::scrub))
            })
            override fun retry() = retryNow(this@Main)
            override fun openTailscale() = openTailscaleApp()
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
            auto.recount()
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
                val running = CloudRuns.control.running || SyncNowUi.running
                val now = nowLine()
                if ((running != m.running || now != m.now) && m.flow.host.isCurrent(m.page)) {
                    val over = m.running && !running
                    m.running = running
                    m.now = now
                    m.update()
                    if (over) reload(m)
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
        val statesLeft = if (url.isEmpty()) emptyList() else states.leftAlone()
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
                    CloudUiText.hashedNamesNote(m.hashedNames) +
                    owed.late.joinToString("") { " " + CloudUiText.lateState(it.meta.device, it.id.stem) },
            ) + CloudPages.statesLeftHelp(statesLeft).let { if (it.isEmpty()) "" else "\n$it" },
            statesLeft = statesLeft.size,
            syncing = m.syncing || CloudRuns.control.running || SyncNowUi.running,
            choices = choices,
            applying = applying.isNotEmpty(),
            now = if (url.isEmpty()) "" else nowLine(),
            waiting = owed.waiting.size,
            problems = if (url.isEmpty()) 0 else problems.visible().size,
            unreachable = CloudStatusHub.indicator().let { icon ->
                // M7: an ATTENTION icon covers it; TRY AGAIN stays.
                val hidden = icon == CloudIndicator.ATTENTION && CloudStatusHub.machine.trouble() == CloudIndicator.UNREACHABLE
                if (icon == CloudIndicator.UNREACHABLE || hidden) away() else null
            },
        )
    }

    /** NOW: what runs, else what the status bar's icon means at this moment. */
    private fun nowLine(): String {
        if (!prefs.configured) return if (prefs.url.isEmpty()) "" else "Sync is off"
        return CloudNow.line(SyncActivity.current(SyncSource.CLOUD)?.let { SyncText.line(it) }, CloudStatusHub.indicator(), owed, away(), isPlaying(),
            CloudStatusHub.machine.trouble())
    }

    /** Why the server can't be reached, as far as it is known. */
    private fun away(): ReachCause? = if (online) lastCause else ReachCause.NO_NETWORK

    /** TRY AGAIN on the page: the player pressed it, so Tailscale may come to the front for a moment. */
    private fun retryNow(m: Main) {
        if (m.syncing) return
        if (lastCause != ReachCause.TAILSCALE_DOWN || !online) return syncNow(m)
        m.syncing = true
        m.update()
        onNet("start Tailscale", { wakeForPlayer() }) {
            m.syncing = false
            syncNow(m)
        }
    }

    private fun openTailscaleApp() {
        if (!TailscaleWake.open(activity)) toast(CloudNotices.problem("The Tailscale app isn't on this device"))
    }

    // --- WAITING FOR YOU (T6) ----------------------------------------------------------------------------

    private fun waitingPage(flow: Flow): SlotPage {
        return CloudPages.waiting({ owed.waiting }) { item ->
            fun left() {
                // Off the list at once; the recount that follows confirms it.
                owed = owed.let { o -> Owed(o.byItself, o.waiting.filter { it != item }, o.notSent, o.late, o.expected, o.unsent) }
                flow.host.back()
                reloadMain()
            }
            flow.host.open(CloudPages.waitItem(item, act = { waitAction(flow, item, it) }, leave = { need ->
                states.leave(need)
                left()
            }, leaveGone = { gone ->
                marks.leaveGone(gone.id.core, gone.id.stem)
                auto.recount()
                left()
            }))
        }
    }

    private fun waitAction(flow: Flow, item: WaitItem, action: CloudPages.WaitAction) {
        when (action) {
            CloudPages.WaitAction.CHOOSE -> {
                val conflicts = engine(anyMode = true)?.sync?.pendingConflicts().orEmpty()
                    .filter { it.key.core == item.game.core && it.key.stem == item.game.saveStem }
                flow.host.replace(conflictPage(flow, conflicts, 0) ?: stateQuestionsPage(flow))
            }
            CloudPages.WaitAction.SYNC -> syncThisGame(item.game, isPlaying()) { reloadMain() }
            CloudPages.WaitAction.COPIES, CloudPages.WaitAction.GET_ANYWAY -> cloudCopies(item.game, isPlaying()) { reloadMain() }
        }
    }

    // --- KEEP SAVES IN SYNC? and the notification channel (T2, T8) -------------------------------------------

    private var askedToSync = false
    private var channelMade = false

    /**
     * The shelf is in front, idle, with no page over it and no game loaded. UI thread; cheap, so it may be called over
     * and over. Asks KEEP SAVES IN SYNC? once per start until it has an answer; after that the sync notification's
     * channel is made, which is when Android 13 asks for the notification permission.
     */
    fun onShelfIdle() {
        if (!alive() || isPlaying() || prefs.url.isEmpty() || prefs.user.isEmpty()) return
        if (prefs.shouldAskAutomatic) {
            if (askedToSync) return
            askedToSync = true
            val host = SlotPageHost(activity, SlotPageSession.ASK_QUIET_MS)
            host.open(CloudPages.keepInSync { automatic ->
                prefs.autoAsked = true
                if (automatic) prefs.mode = SyncMode.AUTOMATIC
                Log.i(TAG, "Cloud saves: keep in sync: $automatic")
                host.close()
                modeChanged()
            })
            return
        }
        if (channelMade) return
        channelMade = true
        if (!SyncNotifier.hasChannel(activity)) SyncNotifier.createChannel(activity)
    }

    private val modeSettled = Runnable { modeChanged() }

    /** The mode is another one now. */
    private fun modeChanged() {
        CloudStatusHub.machine.setStarting(false)
        if (prefs.autoConfigured) auto.restart() else auto.recount()
        reloadMain()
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
            reset.begin()
            synchronized(this) {
                engine?.sync?.retire()
                engine = null
            }
            states.retire()
            reset.retired()
        }
        if (oldUrl.isEmpty()) prefs.startAutomatic() // T2: a new setup keeps itself in sync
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
            prefs.lastStatus = if (prefs.automatic) "New server or user." else "New server or user: the first sync shows its plan first."
            notified.clear()
            held = emptySet()
            lastCause = null
            CloudStatusHub.machine.reset()
            reset.stored()
            finishReset()
        } else {
            auto.restart()
        }
        Log.i(TAG, "Cloud saves: account saved")
    }

    /**
     * The old account's records go: only then may an engine for the new one be made. When that fails nothing syncs, and
     * it is tried again when slot comes to the front and at the next start. The games that wait for their saves (G1)
     * stay on their list: the new server is asked about them.
     */
    private fun finishReset() {
        try {
            gameLoader.execute {
                try {
                    val done = reset.finish {
                        marks.clearAll() // stale marks and offers described the old server too
                        known.clearAll()
                        problems.clear() // the old server's failures
                        val cleared = saves.index.clearCloudBases()
                        if (!saves.index.flush()) throw java.io.IOException("the save index can't be written")
                        Log.i(TAG, "Cloud saves: account changed, $cleared sync records reset")
                    }
                    if (done) {
                        CloudStatusHub.machine.setBlocked(false)
                        auto.restart()
                    }
                } catch (e: Exception) {
                    resetFailed()
                    Log.w(TAG, "Cloud saves: could not reset sync records; nothing syncs until that works", e)
                }
            }
        } catch (e: Exception) {
            resetFailed()
            Log.w(TAG, "Cloud saves: could not reset sync records yet", e)
        }
    }

    /** The icon says so: without this it would just be gone, with nothing syncing. */
    private fun resetFailed() {
        CloudStatusHub.machine.setBlocked(true)
        prefs.lastStatus = "New account: old sync records not cleared, not syncing"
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
        val options = CloudPages.options(prefs, { states.syncStates }, {
            states.syncStates = it
            if (it) auto.wantAll() else auto.recount()
        }, { undo }, modeChanged = {
            // The row steps through the modes: what Automatic starts (a first sync, even) starts for the one it stays on.
            uiHandler.removeCallbacks(modeSettled)
            uiHandler.postDelayed(modeSettled, MODE_SETTLES_MS)
            auto.recount()
        }) {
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

        /** How the run went, for Sync Now; null until it has said. */
        @Volatile var result: SavesPart? = null

        /** Counted in [handRuns]. */
        var counted = false

        fun end() {
            if (ended.compareAndSet(false, true)) {
                if (counted) handRuns.decrementAndGet()
                ui { over() }
            }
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

    /** Syncs the player started that are not over. */
    private val handRuns = java.util.concurrent.atomic.AtomicInteger()

    /**
     * The saves and states of a Sync Now run; [over] runs on the UI thread with how it went. The first-sync plan and
     * the Sync Report open in a window of their own, as for a run the player walked away from. UI thread.
     */
    fun syncForAll(over: (SavesPart) -> Unit) {
        if (handRuns.get() > 0) {
            over(SavesPart.AlreadySyncing)
            return
        }
        // A page that is never shown: nobody waits on it.
        val away = CloudPages.progress(CloudUiText.TITLE, "SYNCING CLOUD SAVES")
        var asker: Asker? = null
        val a = Asker(Flow(), away) {
            try {
                reloadMain()
            } finally {
                over(asker?.result ?: SavesPart.Failed) // or Sync Now would say it runs for ever
            }
        }
        asker = a
        startSync(a, confirmed = false)
    }

    /** X on the SYNC NOW page while the saves sync. False: not now. */
    fun cancelForAll(): Boolean = cancelSync()

    /** Counts again what is owed and what did not sync. */
    fun recount() = auto.recount()

    fun didntSyncCount(): Int = if (prefs.url.isEmpty()) 0 else problems.visible().size

    /** Saves and states of this device that are still to be sent, as last counted ([countOwed]). */
    fun pendingUploads(): List<PendingUpload> = pending

    /** The Didn't Sync list in a window of its own. */
    fun showProblems() = ui {
        if (alive()) {
            val flow = Flow()
            flow.host.open(CloudPages.problems({ problems.visible() }) { p -> flow.host.open(CloudPages.problem(p, ::scrub)) })
        }
    }

    private fun syncNow(m: Main) {
        when {
            SyncNowUi.running -> {}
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
        asker.counted = true
        handRuns.incrementAndGet()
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
    private fun cancelSync(waiting: Boolean = true, what: String = "Cancelling the sync"): Boolean {
        if (applying.isNotEmpty()) {
            toast(CloudNotices.cancelLater())
            return false
        }
        val n = CloudRuns.control.cancelAll()
        toast(if (n > 0 || waiting) CloudNotices.news(what) else CloudNotices.flash("No sync is running"))
        return true
    }

    /** "Checking for newer saves" on the NOW row and the notification, under whatever [block] sends and gets. */
    private inline fun <T> listing(block: () -> T): T {
        val token = SyncActivity.begin(SyncWork.Listing)
        try {
            return block()
        } finally {
            token.end()
        }
    }

    /**
     * SYNC NOW, on the network thread. True when the save states part goes on and will end [asker] itself.
     */
    private fun syncAll(confirmed: Boolean, asker: Asker): Boolean {
        val e = engine() ?: return false
        noteDeviceName(e.dav)
        checkStorageOnce(e.dav)
        val library = localIo.call { saves.library() }
        val outcome = listing {
            CloudStatusHub.machine.tracked({ null }) { e.sync.syncAll(library, confirmed) }
        }
        val stoppedBy = CancelScope.stopped()
        if (stoppedBy != null && outcome is SyncOutcome.Unreachable) {
            // Cut off before it could list the server: nothing was changed.
            val text = SyncTimeouts.stoppedText(stoppedBy, prefs.syncTimeoutMs, 0, 0).replace(": 0 saves synced, 0 left, press", ": press")
            prefs.lastStatus = text
            toast(CloudNotices.syncStopped(stoppedBy, prefs.syncTimeoutMs))
            if (stoppedBy == CancelToken.Reason.CANCELLED) auto.cancel()
            asker.result = if (stoppedBy == CancelToken.Reason.TIMED_OUT) SavesPart.TimedOut(0) else SavesPart.Cancelled(0)
            return false
        }
        CloudUiText.statusAfter(outcome, now())?.let { prefs.lastStatus = it }
        when (outcome) {
            // A cancelled or timed-out saves run takes the save states with it ("press SYNC NOW to continue").
            // E1: a cancel that landed after the saves part finished still keeps the states from starting.
            is SyncOutcome.Done -> if (states.enabled &&
                CloudUiText.statesFollow(outcome.report.stopped ?: CancelScope.stopped(), CancelScope.current()?.remainingMs())) {
                // One report for saves and save states, once the states are done.
                states.afterSavesSync(library) { statesReport ->
                    // a throw must not leave the run "Running" for the rest of the session
                    try {
                        val ran = statesReport?.takeIf { it.notRun == null }
                        asker.result = savesPart(e.sync, outcome.report, statesReport)
                        finished(e.sync, outcome.report, asker, statesReport = ran, full = true)
                        ranByHand(outcome.report, statesReport)
                    } finally {
                        asker.end()
                    }
                }
                return true
            } else {
                val skipped = statesLeftOut(outcome.report)
                finished(e.sync, outcome.report, asker, statesReport = skipped, full = true)
                ranByHand(outcome.report, skipped)
                asker.result = savesPart(e.sync, outcome.report, skipped)
            }
            is SyncOutcome.NeedsFirstSyncConfirmation -> {
                asker.result = SavesPart.FirstSync
                val plan = outcome.plan.message() + states.firstSyncPlanText(library)
                ui {
                    if (asker.canShow()) asker.show { f -> firstSyncPage(f, plan) } else toast(CloudNotices.firstSyncFirst())
                }
            }
            SyncOutcome.GameRunning -> {
                asker.result = SavesPart.GameStarted
                toast(CloudNotices.ejectFirst())
            }
            SyncOutcome.AlreadyRunning -> {
                asker.result = SavesPart.AlreadySyncing
                toast(CloudNotices.alreadyRunning())
            }
            // the engine is retired: the server or account was just changed
            SyncOutcome.NotStarted -> asker.result = SavesPart.Failed
            is SyncOutcome.Unreachable -> {
                Log.i(TAG, "Cloud saves: couldn't sync: " + scrub(CloudUiText.describe(outcome.failure)))
                noteServer(outcome.failure)
                val cause = causeOf(outcome.failure)
                lastCause = cause
                asker.result = SavesPart.Unreachable(cause)
                // The page has the rows for it: TRY AGAIN and OPEN TAILSCALE.
                toast(if (cause == null) CloudNotices.syncFailed(outcome.failure) else CloudNotices.reach(cause, starting = false))
                auto.recount()
            }
        }
        return false
    }

    /** How a finished run of saves and states went, for Sync Now's line. */
    private fun savesPart(sync: CloudSync, report: SyncReport, statesReport: StateReport?): SavesPart =
        SavesTally.of(report, states.enabled, statesReport, choose = sync.pendingConflicts().size + states.questionCount())

    /** M9: the saves went through, but the save states got no turn: said like states that timed out. Null: nothing to say. */
    private fun statesLeftOut(report: SyncReport): StateReport? {
        if (!states.enabled || report.stopped != null || report.gameStarted) return null
        CloudStatusHub.machine.statesSkipped()
        return StateReport().also { it.stopped = CancelScope.stopped() ?: CancelToken.Reason.TIMED_OUT }
    }

    /** SYNC NOW went over every game: what is left is counted again, and what waited for the player may be gone. */
    private fun ranByHand(report: SyncReport, states: StateReport?) {
        held = HeldGames.after(held, report)
        lastCause = null
        auto.handRunEnded(report.errors.isEmpty() && report.stopped == null && !report.gameStarted &&
            (states == null || states.result() == AutoSyncPolicy.Result.OK))
        if (report.stopped == CancelToken.Reason.CANCELLED || states?.stopped == CancelToken.Reason.CANCELLED) auto.cancel()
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
    private fun finished(sync: CloudSync, report: SyncReport, asker: Asker?, statesReport: StateReport? = null, notices: Boolean = true,
                         full: Boolean = false) {
        noteSaves(report, full)
        statesReport?.let { noteStates(it) }
        tellProblems()
        try {
            // G4: the clock check of this run (the report says it too).
            val clock = ClockCheck.warning(sync.clockSkewMs).orEmpty()
            prefs.clockWarning = clock
            // A look that found nothing new says nothing new: the line keeps what the last real sync did.
            val nothing = asker == null && report.pushed.isEmpty() && report.pulled.isEmpty() && report.recorded.isEmpty() &&
                report.errors.isEmpty() && report.stopped == null && prefs.lastStatus.startsWith("Synced ")
            if (!nothing) prefs.lastStatus = CloudUiText.statusAfter(report, now()) +
                (statesReport?.let { " | " + it.summary() } ?: "")
            prefs.addSyncNotes(now(), CloudNotices.syncNotes(report))
            val pending = sync.pendingConflicts()
            val stateQs = states.questionCount()
            val choices = pending.size + stateQs
            if (asker == null) {
                // A question is announced once, not again at every return to slot.
                val new = pending.map { CloudPages.conflictId(it) }.count { notified.add(it) }
                if (notices) for (n in CloudNotices.backgroundSync(report, if (new > 0) choices else 0)) toast(CloudNotices.redacted(n, ::scrub), always = true)
                return
            }
            pending.forEach { notified.add(CloudPages.conflictId(it)) }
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
            restore = { game -> restorePrevious(flow, game) },
        ) {
            val next = if (pending.isEmpty()) null else conflictPage(flow, pending, 0)
            if (next != null) replace(next) else back()
        }
    }

    /**
     * G2: RESTORE PREVIOUS for [game], over the page it was chosen on: finds the newest "cloud" backup that differs
     * from the current save, asks, then restores it (backing up the current save first). Never deletes anything.
     */
    private fun restorePrevious(flow: Flow, game: LibraryGame) {
        if (isPlaying()) {
            toast(CloudNotices.ejectFirst())
            return
        }
        val wait = CloudPages.progress(CloudUiText.RESTORE_PREVIOUS, "FINDING THE PREVIOUS SAVE")
        flow.host.open(wait)
        onLoader("previous save lookup", {
            PreviousSave.pick(saves.backups.list(game), PreviousSave.current(game, saves.locator))
        }) { info ->
            if (!flow.host.isCurrent(wait)) return@onLoader
            if (info == null) {
                toast(CloudNotices.redacted(CloudUiText.restorePreviousResult(PreviousSave.Result.NoPrevious, game.title), ::scrub))
                flow.step(wait, null)
            } else {
                val size = info.main?.size ?: info.totalSize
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
            if (result is PreviousSave.Result.Done) savesReplaced(listOf(game))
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
            // ST10: before the pause question, whose answer would send the older file in the save folder.
            prefs.isUncopied(game.core, game.saveStem) ->
                flow.host.open(CloudPages.message("SYNC THIS GAME", CloudPages.waitText(WaitItem.Uncopied(game)).why))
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
        if (isUncopied(game.core, game.saveStem)) { // also when a pause is overridden: the older file would be sent
            toast(CloudNotices.problem("Not synced: play and eject once more", "Its newest save isn't in your save folder yet"))
            return false
        }
        return runCapped {
            val outcome = listing {
                CloudStatusHub.machine.tracked({ null }, whole = false) { states.byHand { e.sync.syncGame(game, ignorePause = override) } }
            }
            Log.i(TAG, scrub("Cloud saves: SYNC THIS GAME ${game.title}: $outcome"))
            when (outcome) {
                is SyncOutcome.Done -> {
                    val report = outcome.report
                    // U2: the states get what is left of the same cap, and nothing when under 1 s is left.
                    val remaining = CancelScope.current()?.remainingMs()
                    if (!CloudUiText.statesFollow(report.stopped ?: CancelScope.stopped(), remaining)) {
                        finished(e.sync, report, asker, statesReport = statesLeftOut(report))
                        auto.recount()
                    } else {
                        states.syncThisGame(game, override, remaining?.coerceAtLeast(1L)) { statesReport ->
                            finished(e.sync, report, asker, statesReport = statesReport)
                            auto.recount()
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
            pullState = { copy, slot -> pickSlot(flow, game, copy, slot) })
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
        val (copies, stateCopies, table) = runCapped {
            Triple(e.sync.listCopies(game), states.listStateCopies(game), states.slotTable(game))
        }
        val here = try {
            localIo.call { saves.locator.location(game)?.let { loc -> SaveKinds.mainExts(game.core).firstNotNullOfOrNull { loc.store.stat(loc.path(game.key(it))) } } }
        } catch (x: Exception) {
            null
        }
        return when (copies) {
            is DavFailure -> {
                Log.i(TAG, scrub("Cloud saves: cloud copies of ${game.title} unreadable: $copies"))
                Listed.Unreadable(copies)
            }
            is DavOk -> Listed.Found(CloudPages.Copies.Lists(copies.value.current, copies.value.versions.take(MAX_VERSION_CARDS),
                copies.value.versions.size, stateCopies, here?.takeIf { !it.isDir }?.let { it.size to it.mtime }, table))
        }
    }

    /** Best effort, one after the other, for as long as the window is there. */
    private fun loadCopyPictures(flow: Flow, page: SlotPage, state: CloudPages.Copies, lists: CloudPages.Copies.Lists) {
        val wanted = ArrayList<Pair<String, () -> ByteArray?>>()
        for (cur in lists.current) {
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
                    engine(anyMode = true)?.let { e -> runCapped { states.byHand { e.sync.pullCopy(game, copy, confirmed = reasons.isNotEmpty()) } } }
                }) { r ->
                    handBusy = false
                    if (r === CloudSync.PullCopyResult.Done) savesReplaced(listOf(game)) else auto.recount()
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

    /** Round B: a state card was chosen: look at the ten slots, then ask which one. [own]: where the table has it. */
    private fun pickSlot(flow: Flow, game: LibraryGame, copy: StateCopy, own: Int?) {
        if (isPlaying()) return toast(CloudNotices.ejectFirst())
        val wait = CloudPages.progress("PULL THIS STATE", "LOOKING AT THE SLOTS")
        flow.host.open(wait)
        onNet("slot targets", { runCapped { states.slotTargets(game) } }) { found ->
            if (!flow.host.isCurrent(wait)) return@onNet
            val targets = found?.first.orEmpty()
            if (targets.isEmpty()) {
                Log.i(TAG, "Cloud saves: ${game.title}: slots not known: " + scrub(found?.second.toString()))
                toast(CloudNotices.redacted(CloudNotices.pullFailed(found?.second), ::scrub))
                flow.step(wait, null)
            } else {
                flow.step(wait, CloudPages.pickSlot(targets, own, ::timeText) {
                    flow.host.open(pullStatePage(flow, game, copy, it, unknownRom = false))
                })
            }
        }
    }

    private fun pullStatePage(flow: Flow, game: LibraryGame, copy: StateCopy, target: SlotTarget, unknownRom: Boolean): SlotPage =
        CloudPages.pullState(game.title, copy, target, unknownRom) {
            if (startPull()) {
                val wait = pulling("PULL THIS STATE")
                flow.host.replace(wait)
                onNet("pull a cloud state", {
                    runCapped { states.pullStateCopy(game, copy, allowUnknownRom = unknownRom, slot = target.slot) }
                }) { r ->
                    handBusy = false
                    val slot = r?.first
                    val why = r?.second
                    if (slot == null && why == ManualStateSync.UNKNOWN_ROM && flow.host.isCurrent(wait)) {
                        flow.step(wait, pullStatePage(flow, game, copy, target, unknownRom = true)) // E2: the second, named confirmation
                    } else {
                        if (slot == null) Log.i(TAG, "Cloud saves: ${game.title}: state not pulled: " + scrub(why.toString()))
                        toast(
                            when {
                                slot != null -> CloudNotices.stateInSlot(CloudUiText.slotNumber(slot).toString(), game.title)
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
            override fun restorePrevious() = this@CloudUi.restorePrevious(flow, c.game)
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
        onLoader("state questions", { states.stateQuestions() to states.slotQuestions() }) { found ->
            flow.step(from, statePage(flow, found?.first.orEmpty(), 0, found?.second.orEmpty()))
            reloadMain()
        }

    /**
     * CHOOSE A SAVE STATE for the first question from [index] on, cards like CHOOSE A SAVE; after the last one those
     * about manual slots ([slots]); null: none left.
     */
    private fun statePage(flow: Flow, list: List<Pair<LibraryGame, StateIndex.Question>>, index: Int, slots: List<SlotQuestion>): SlotPage? {
        val at = (index until list.size).firstOrNull { CloudPages.stateId(list[it].second) !in applying }
            ?: return slotPage(flow, slots, 0)
        val (game, q) = list[at]
        val cards = CloudPages.Cards()
        val answer: (Boolean) -> Unit = { resolveState(flow, list, at, it, slots) }
        var page: SlotPage? = null
        fun shown(change: () -> Unit) = ui {
            change()
            if (page?.let { flow.host.isCurrent(it) } == true) flow.host.update()
        }
        val made = CloudPages.stateQuestion(game.title, q, prefs.deviceName, cards, ::timeText,
            // L2: a card asks once more, like the save cards.
            choose = { keepCloud -> flow.host.open(CloudPages.confirmState(game.title, keepCloud, sent = states.sendable(q)) { answer(keepCloud) }) },
            resolve = answer,
            later = { page?.let { flow.step(it, statePage(flow, list, at + 1, slots)) } }) // L1: on to the next question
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

    /** Round B: the question about one manual slot, for the first from [index] on; null: none left. */
    private fun slotPage(flow: Flow, list: List<SlotQuestion>, index: Int): SlotPage? {
        val at = (index until list.size).firstOrNull { CloudPages.slotId(list[it]) !in applying } ?: return null
        val q = list[at]
        val cards = CloudPages.Cards()
        var page: SlotPage? = null
        fun shown(change: () -> Unit) = ui {
            change()
            if (page?.let { flow.host.isCurrent(it) } == true) flow.host.update()
        }
        val answer: (SlotChoice) -> Unit = { choice ->
            // LATER changes nothing: on to the next one.
            if (choice == SlotChoice.LATER) page?.let { flow.step(it, slotPage(flow, list, at + 1)) }
            else resolveSlot(flow, list, at, choice)
        }
        val made = CloudPages.slotQuestion(q, prefs.deviceName, cards, ::timeText,
            choose = { keepCloud ->
                flow.host.open(CloudPages.confirmSlot(q.game.title, keepCloud) {
                    answer(if (keepCloud) SlotChoice.KEEP_CLOUD else SlotChoice.KEEP_DEVICE)
                })
            },
            resolve = answer)
        page = made
        onLoader("slot picture", { decode(states.slotPicture(q.game, q.slot)) }) { bmp ->
            if (bmp != null) shown { cards.device = bmp }
        }
        Thread({
            val bmp = try {
                decode(states.statePicture(q.headPicture))
            } catch (e: Exception) {
                null
            }
            if (bmp != null) shown { cards.cloud = bmp }
        }, "slot-cloud-state-picture").apply { isDaemon = true }.start()
        return made
    }

    private fun resolveSlot(flow: Flow, list: List<SlotQuestion>, index: Int, choice: SlotChoice) {
        val q = list[index]
        val id = CloudPages.slotId(q)
        if (!canApply(id)) return
        val wait = applyingPage(flow, id, "CHOOSE A SAVE STATE")
        var result: CloudStates.StateResolve? = null
        var fresh: List<SlotQuestion> = emptyList()
        onNet("slot choice", {
            val r = try {
                runCapped { states.answerSlot(q, choice) }
            } catch (x: Exception) {
                Log.w(TAG, "Cloud saves: slot choice failed", x)
                CloudStates.StateResolve.Failed(x.javaClass.simpleName)
            }
            Log.i(TAG, scrub("Cloud saves: a slot of ${q.game.title} -> $choice: $r"))
            if (r === CloudStates.StateResolve.Stale) fresh = localIo.call { states.slotQuestions() }
            result = r
            auto.recount()
        }) {
            applying.remove(id)
            when (val r = result) {
                is CloudStates.StateResolve.Failed -> {
                    // The engine's own words, on a page; a notice when the player has left.
                    if (flow.host.isCurrent(wait)) {
                        flow.step(wait, CloudPages.message("CHOOSE A SAVE STATE", scrub(CloudUiText.slotFailed(q.game.title, r.message))))
                    } else {
                        toast(CloudNotices.redacted(CloudUiText.slotResolved(r, q.game.title, choice), ::scrub))
                    }
                }
                CloudStates.StateResolve.Stale -> {
                    toast(CloudUiText.slotResolved(r, q.game.title, choice))
                    flow.step(wait, slotPage(flow, SlotQuestionList.afterStale(list, index, fresh), 0))
                }
                CloudStates.StateResolve.Done -> {
                    toast(CloudUiText.slotResolved(r, q.game.title, choice))
                    flow.step(wait, slotPage(flow, list, index + 1))
                }
                null -> flow.step(wait, null)
            }
            reloadMain()
        }
    }

    private fun resolveState(flow: Flow, list: List<Pair<LibraryGame, StateIndex.Question>>, index: Int, keepCloud: Boolean,
                             slots: List<SlotQuestion>) {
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
            auto.recount()
        }) {
            applying.remove(id)
            flow.step(wait, statePage(flow, list, index + 1, slots))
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
                    runCapped { states.byHand { e.sync.resolve(c, resolution) } }
                } catch (x: Exception) {
                    Log.w(TAG, "Cloud saves: conflict choice failed", x)
                    ResolveResult.Failed(x.javaClass.simpleName)
                }
                // The answer counts for the save state too (ST4, WP11 review: every answer), and only the state engine can move that.
                if (r === ResolveResult.Done) states.lookAt(listOf(c.game))
                auto.recount()
                Log.i(TAG, scrub("Cloud saves: ${c.game.title} ${c.key.ext} -> $resolution: $r"))
                toast(CloudNotices.redacted(CloudUiText.resolved(r, c.game.title, resolution), ::scrub))
                CloudPages.stillOpen(list, index, e.sync.pendingConflicts())
            }
        }) { left ->
            applying.remove(id)
            val next = if (left == null) null else conflictPage(flow, left, index + 1)
            // After the save questions come the eject-state questions.
            if (left != null && next == null) stateQuestions(flow, wait) else flow.step(wait, next)
            reloadMain()
        }
    }

    // --- by itself: start, return, network, retry (T1), and after slot left the screen (T8) -------------------

    /** onResume. */
    fun onForeground() {
        reachSaid.clear()
        quietUntilFront = false
        wake.foreground()
        if (reset.pending) finishReset() // it failed before
        onLoader("library", { libraryNow() }) { auto.recount() }
        auto.onForeground()
        lookAtLoaded()
    }

    // --- S1: a game that stayed loaded while slot was away ------------------------------------------------------

    private val resumeLook = ResumeLook(SystemClock::elapsedRealtime)

    /** EJECT AND USE THAT ONE: the game whose cloud save is to be taken when its eject comes, and until when that counts. */
    private class Take(val game: LibraryGame, val untilMs: Long)
    @Volatile private var take: Take? = null

    /**
     * The loaded game may have been played on elsewhere: asks the server about its save and its state, and the player when
     * one of them is another now. The game is paused under the page. A thread of its own: the question may stand for
     * minutes, and nothing else is to wait for it.
     */
    private fun lookAtLoaded() {
        val game = playing ?: return
        // Not during a launch: that one looks at the cloud itself, and may be about to download the very save.
        if (!gameRuns() || !prefs.configured || prefs.isPaused(game.core, game.saveStem) || prefs.isUncopied(game.core, game.saveStem)) return
        if (!resumeLook.begin()) return
        Thread({
            var reached = false
            try {
                reached = lookedAtLoaded(game)
            } catch (e: Exception) {
                Log.w(TAG, "Cloud saves: the loaded game could not be compared", e)
            } finally {
                resumeLook.ended(reached)
            }
        }, "slot-cloud-resume").apply { isDaemon = true }.start()
    }

    /** True: the server answered (or there is nothing to ask it). */
    private fun lookedAtLoaded(game: LibraryGame): Boolean {
        val e = engine() ?: return true
        fun still() = gameRuns() && playing === game && auto.inFront
        val (save, state) = CloudRuns.control.run(RESUME_LOOK_MS) {
            val save = e.sync.movedOn(game)
            save to (if (save is DavOk) states.movedOn(game) else null)
        }
        if (save !is DavOk) return false
        val moved = save.value
        if (moved == null && state == null) return true
        val id = "${game.core}/${game.saveStem} ${moved?.id} ${state?.sha256}"
        if (resumeLook.isKept(id) || !still()) return true
        Log.i(TAG, "Cloud saves: ${game.title} was played on elsewhere (save: ${moved != null}, state: ${state != null})")
        pauseGame(true)
        val ms = state?.madeMs?.takeIf { it > 0L } ?: moved?.savedMs ?: 0L
        // B, and no answer: the game stays in its menu, and is asked about at the next return.
        val answer = SlotAsk.blocking<CloudPages.ResumeAnswer?>(activity, none = null, timeoutMs = RESUME_ASK_MS) { give ->
            CloudPages.movedOn(game.title, state?.device ?: moved?.device, if (ms > 0L) timeText(ms) else "") { give(it) }
        }
        when (answer) {
            CloudPages.ResumeAnswer.EJECT -> if (gameRuns() && playing === game) {
                take = Take(game, SystemClock.elapsedRealtime() + TAKE_MS)
                ejectGame()
            }
            CloudPages.ResumeAnswer.KEEP -> {
                resumeLook.keep(id)
                pauseGame(false)
            }
            null -> {}
        }
        return true
    }

    /**
     * After the eject that EJECT AND USE THAT ONE asked for, behind the uploads of that eject (which replace nothing
     * another device made): the cloud's save and state are put in place. What was here goes to Save Backups and to the
     * autosave backups. What fails is asked about as after any eject.
     */
    private fun takeTheirs(game: LibraryGame) {
        network("the other device's save") {
            val e = engine() ?: return@network
            val r = runCapped { e.sync.takeCloud(game) }
            Log.i(TAG, scrub("Cloud saves: ${game.title}: the other device's save: $r"))
            if (r != ResolveResult.Done) {
                toast(CloudNotices.theirsWaits())
                auto.changed()
                return@network
            }
            states.takeTheirs(game) { ok ->
                toast(if (ok) CloudNotices.tookTheirs(game.title) else CloudNotices.theirsWaits())
                auto.changed()
            }
        }
    }

    /** onPause, on the main thread, after the suspend export was queued. [leaving]: the export of an eject or a sleep still runs. */
    fun onBackground(leaving: () -> Boolean = { false }) = auto.onBackground(leaving)

    /** A network, or a VPN, is there or has changed. */
    fun onNetwork() {
        auto.onNetwork()
        val wait = resumeLook.again() ?: return
        uiHandler.postDelayed({ if (auto.inFront && resumeLook.again() != null) lookAtLoaded() }, wait)
    }

    /** A network is gone. */
    fun onNetworkLost() = auto.onNetworkLost()

    /** The loaded game is gone, however it ended. An eject's own hook may come before or after this. */
    fun onGameEnded() {
        resumeLook.over()
        loaded = null
        playing = null
        asleep = null
        auto.onGameEnded()
    }

    /**
     * A launch ended before its game started: BACK, another cancelled question, an error. On the game loader. What was
     * noted for it is not the next launch's, and what waited for the game runs.
     */
    fun onLaunchStopped() {
        pendingMeter = null
        launchFlags.set(null)
        launchNotes = LaunchNotes()
        loaded = null
        playing = null
        auto.onGameEnded()
        if (lookAfterStop) {
            lookAfterStop = false
            auto.lookNow()
        }
    }

    /** After a library scan, once a changed library is stored ([changed]). Any thread. */
    fun onLibraryReady(changed: Boolean) = onLoader("library", { libraryNow() }) { auto.onLibraryReady(changed) }

    private fun supersede() {
        superseded = true
        auto.retire()
        synchronized(this) {
            engine?.sync?.retire()
            engine = null
        }
        if (statesLazy.isInitialized()) states.retire()
    }

    /** onDestroy. */
    fun close() {
        if (SyncUploads.run === uploads) SyncUploads.run = null
        auto.close()
    }

    private fun libraryNow(): LibraryIndex = localIo.call { saves.library() }.also { library = it }

    /** The device's networks now; the status bar hears of it at once. */
    private fun networks(): List<ReachNetwork> = RomRuntime.networks(activity).also {
        online = Reach.hasNetwork(it)
        CloudStatusHub.machine.setOnline(online)
    }

    /** T3, for a request that got no answer; null for every other failure. Not for a run that was stopped. */
    private fun causeOf(failure: DavFailure): ReachCause? = Reach.cause(failure, Reach.hostOf(prefs.url), networks())

    /** T3's notice: once per cause while slot is in front. */
    private fun sayReach(cause: ReachCause, starting: Boolean, launching: Boolean = false) {
        if (!launching && (!auto.inFront || isPlaying())) return
        if (reachSaid.add(cause)) toast(CloudNotices.reach(cause, starting))
    }

    /** Waits up to [TUNNEL_S] seconds for a VPN. One that was up before says nothing: then it only gives it a moment. */
    private fun tunnelUp(wasUp: Boolean): Boolean {
        for (i in 1..TUNNEL_S) {
            try {
                Thread.sleep(1_000L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            if (CancelScope.stopped() != null) return false
            if (if (wasUp) i >= 3 else networks().any { it.vpn }) return true
        }
        return false
    }

    /** Asks Tailscale to connect without the player, as often as [TailscaleLimit] allows. True: it was asked. */
    private fun askTailscale(cause: ReachCause): Boolean =
        cause == ReachCause.TAILSCALE_DOWN && prefs.startTailscale && auto.inFront && TailscaleWake.installed(activity) &&
            wake.take() && TailscaleWake.connect(activity)

    /** The player pressed TRY AGAIN: the quiet way first, then through Tailscale's own screen. Not on the UI thread. */
    private fun wakeForPlayer(): Boolean {
        val wasUp = networks().any { it.vpn }
        toast(CloudNotices.progress("Connecting Tailscale", CONNECTING))
        try {
            if (TailscaleWake.connect(activity) && tunnelUp(wasUp)) return true
            return TailscaleWake.connectInFront(activity) && tunnelUp(wasUp)
        } finally {
            ui { SlotNotice.clear(CONNECTING) }
        }
    }

    /** For the debug report the PC asked for: from memory, no request. Any thread. */
    private fun debugReport(): CloudReport {
        val now = owed
        val (icon, why) = CloudStatusHub.explain()
        return CloudReport(
            icon = icon,
            why = why,
            trouble = CloudStatusHub.machine.trouble(),
            running = SyncActivity.current(SyncSource.CLOUD)?.let { SyncText.line(it) },
            byItself = now.byItself,
            unsent = now.unsent,
            notSent = now.notSent,
            late = now.late.size,
            waiting = now.waiting.map { item -> CloudPages.waitText(item).let { CloudReportWait(it.kind, item.game.title, it.why) } } +
                problems.visible().map { CloudReportWait("Didn't sync", it.item, it.why) },
            wanted = wantedList.map { it.second },
        )
    }

    /** What [CloudAuto] needs done. */
    private inner class AutoWork : CloudAuto.Env {
        override val configured: Boolean get() = prefs.configured
        override val automatic: Boolean get() = prefs.autoConfigured
        override fun playing(): Boolean = isPlaying()
        override fun network(): CloudAuto.NetworkSeen = networks().let { all ->
            CloudAuto.NetworkSeen(Reach.hasNetwork(all), all.map { it.toString() }.sorted().joinToString())
        }

        override fun run(begin: () -> Boolean, ended: (AutoSyncPolicy.Result, full: Boolean, progressed: Boolean) -> Unit) = autoRun(begin, ended)
        override fun wanted(): Boolean = pullWanted.entries().isNotEmpty()
        override fun asleep(): Boolean = asleep != null && isPlaying()
        override fun snapshot(ended: (AutoSyncPolicy.Result) -> Unit) = sendAsleep(ended)
        override fun unsent(): Boolean = owed.unsent > 0
        override fun owed(): Owed = owed
        override fun refresh(retry: Boolean, settled: Boolean) = countOwed(retry, settled)
        override fun starting(on: Boolean) = CloudStatusHub.machine.setStarting(on)
        override fun hold() {
            SyncKeepAlive.hold("uploads after slot left the screen")
        }

        override fun release() = SyncKeepAlive.release()
        override fun leftOver(set: Boolean) = if (set) SyncUploads.schedule(activity.applicationContext) else SyncUploads.cancel(activity.applicationContext)
    }

    // --- what did not sync -----------------------------------------------------------------------------

    private fun noteSaves(report: SyncReport, full: Boolean) = noting {
        val now = System.currentTimeMillis()
        val done = (report.pushed + report.pulled + report.recorded).mapTo(HashSet()) { it.path }
        report.touched.forEach { done.add(it.title) }
        val whole = full && report.failure == null && report.stopped == null && !report.gameStarted
        val found = report.errors.mapNotNull { ProblemText.parse(ProblemSource.SAVE, it, it in report.retrying) } +
            report.skipped.mapNotNull { ProblemText.parse(ProblemSource.SAVE, it, false) }
        problems.update(ProblemSource.SAVE, found, now) { whole || it.item in done }
        if (report.failure == null) problems.update(ProblemSource.SERVER, emptyList(), now) { true }
    }

    private fun noteStates(report: StateReport) = noting {
        val clean = report.errors.isEmpty() && report.notRun == null && report.stopped == null && !report.busy
        val found = report.errors.mapNotNull { ProblemText.parse(ProblemSource.STATE, it, it in report.retrying) } +
            report.skipped.mapNotNull { ProblemText.parse(ProblemSource.STATE, it, false) }
        problems.update(ProblemSource.STATE, found, System.currentTimeMillis()) {
            it.item in report.seenGames || (clean && it.item == "Sync")
        }
    }

    private fun noteServer(failure: DavFailure) = noting {
        if (CancelScope.stopped() != null) return@noting
        problems.update(ProblemSource.SERVER,
            listOf(Problem(ProblemSource.SERVER, "Cloud server", CloudUiText.describe(failure), failure.transient)),
            System.currentTimeMillis()) { true }
    }

    /** What stands now without a report: the waiting list, the clock, names that can't sync, ROM Sync's failures. */
    private fun noteStanding(waiting: List<WaitItem>) = noting {
        val now = System.currentTimeMillis()
        val wait = waiting.filter { it !is WaitItem.SaveQuestion && it !is WaitItem.StateQuestion }.map {
            val t = CloudPages.waitText(it)
            val later = it is WaitItem.Need && it.need.kind == StateNeedKind.HELD
            Problem(ProblemSource.WAIT, it.game.title, "${t.kind}: ${t.why}", later)
        } + wantedList.mapNotNull { (_, o) -> ProblemRules.wanted(o.title, o.why, o.soon) }
        problems.update(ProblemSource.WAIT, wait, now) { true }
        val clock = prefs.clockWarning
        val clockListed = waiting.any { it is WaitItem.Need && it.need.kind == StateNeedKind.CLOCK_OFF }
        problems.update(ProblemSource.CLOCK,
            if (clock.isEmpty() || clockListed) emptyList() else listOf(Problem(ProblemSource.CLOCK, "Clock", clock)), now) { true }
        library?.let { index ->
            problems.close(setOf(ProblemSource.SAVE, ProblemSource.STATE), now,
                ProblemRules.gone(index.games) { prefs.isPaused(it.core, it.saveStem) })
            problems.update(ProblemSource.NAME, index.games.filter {
                CloudLayout.whyLeftOut(it.core, it.saveStem) != null
            }.map {
                val why = CloudLayout.whyLeftOut(it.core, it.saveStem).orEmpty()
                if (leftOutLogged.add("${it.core}/${it.saveStem}")) Log.w(TAG, "Cloud saves: ${it.title} (${it.core}) is left out of sync: $why")
                Problem(ProblemSource.NAME, it.title, why)
            }, now) { true }
        }
        val raw = activity.getSharedPreferences(RomRuntime.PREFS_FILE, Context.MODE_PRIVATE)
        val roms = RomRuntime.queue(activity).snapshot().filter { it.state == RomQState.FAILED }.mapNotNull {
            val again = it.error?.startsWith(RomQueue.NETWORK_ERROR) == true && it.autoRetries < RomQueue.MAX_AUTO_RETRIES
            ProblemRules.romFailed(it.path, it.error, again)
        } + RomSyncPrefs(SharedPrefsStore(raw)).needsYou.map { Problem(ProblemSource.ROM, it.path, it.reason) }
        problems.update(ProblemSource.ROM, roms, now) { true }
    }

    private fun tellProblems() = noting {
        val n = problems.take()
        if (n > 0) toast(CloudNotices.didNotSync(n), always = true)
    }

    /** Keeping the list never gets in the way of a sync. */
    private inline fun noting(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: what did not sync could not be noted", e)
        }
    }

    /** T6: what is owed now, for the icon, the NOW row and WAITING FOR YOU. No request; not on the UI thread. */
    private fun countOwed(retry: Boolean, settled: Boolean) {
        try {
            val e = if (prefs.configured) engine() else null
            var unsent: List<PendingUpload> = emptyList()
            val next = if (e == null) Owed() else {
                val owedStates = states.owed()
                val all = library?.games?.mapTo(HashSet()) { StateId(it.core, it.saveStem) }
                val left = marks.leftIds()
                fun gone(ids: Set<StateId>) = CloudOwed.gone(ids, all, left) { prefs.isPaused(it.core, it.stem) } // H5
                val games = library?.games.orEmpty().filter { !prefs.isPaused(it.core, it.saveStem) }.associateBy { StateId(it.core, it.saveStem) }
                val unsentSaves = games.filterValues { e.sync.isUnsent(it) }
                unsent = unsentSaves.values.map { PendingUpload(it.title, SyncItem.SAVE) } +
                    owedStates.unsent.mapNotNull { games[it] }.map { PendingUpload(it.title, SyncItem.STATE) }
                CloudOwed.of(OwedFacts(
                    automatic = prefs.automatic,
                    library = games,
                    unsentSaves = unsentSaves.keys,
                    uncopied = games.keys.filterTo(HashSet()) { isUncopied(it.core, it.stem) },
                    saveQuestions = e.sync.pendingConflicts().mapTo(HashSet()) { StateId(it.key.core, it.key.stem) },
                    stateQuestions = states.asking(),
                    heldSaves = held,
                    states = owedStates,
                    goneSaves = gone(marks.unsentIds()),
                    goneStates = gone(owedStates.unsent),
                    needs = states.needs(),
                    wanted = wantedOpen,
                    retry = retry,
                    settled = settled,
                    cancelled = auto.cancelled,
                    now = System.currentTimeMillis() + (e.sync.clockSkewMs ?: 0L),
                ))
            }
            owed = next
            pending = unsent
            CloudStatusHub.machine.setOwed(next)
            if (e != null && library != null) {
                noteStanding(next.waiting)
                tellProblems()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud saves: what is owed is not known", e)
        }
    }

    /** One run by itself; the icon counts it from the moment it is queued. See [CloudAuto.Env.run]. */
    private fun autoRun(begin: () -> Boolean, ended: (AutoSyncPolicy.Result, Boolean, Boolean) -> Unit) {
        if (CloudRuns.control.namesPending) { // the first scan is not that far: it is tried again in a moment
            ended(AutoSyncPolicy.Result.BUSY, begin(), false)
            return
        }
        val machine = CloudStatusHub.machine
        machine.begin()
        val once = AtomicBoolean(false)
        var full = false
        val over: (AutoSyncPolicy.Result, Boolean) -> Unit = { r, progressed ->
            if (once.compareAndSet(false, true)) {
                machine.abort()
                ended(r, full, progressed)
            }
        }
        val started = network("automatic sync") {
            full = begin()
            var goesOn = false
            try {
                goesOn = runCapped { oneRun(full, over) }
            } finally {
                if (!goesOn) over(AutoSyncPolicy.Result.FAILED, false)
            }
        }
        if (!started) {
            full = begin()
            over(AutoSyncPolicy.Result.BUSY, false)
        }
    }

    /** On the network thread, inside a run. True: [over] was called, or the states part will. */
    private fun oneRun(full: Boolean, over: (AutoSyncPolicy.Result, Boolean) -> Unit): Boolean {
        val untilNext = AutoSyncPolicy.Result.UNREACHABLE_NO_NET // not a good run, and no timer: the next trigger looks again
        if (isPlaying()) {
            over(AutoSyncPolicy.Result.BUSY, false)
            return true
        }
        val e = if (Reach.hasNetwork(networks())) engine() else null
        if (e == null) {
            over(untilNext, false)
            return true
        }
        // For SYNC_RUN in the Debug Log ([SyncTiming]): written only when the saves started.
        val began = System.nanoTime()
        fun since(mark: Long) = (System.nanoTime() - mark) / 1_000_000L
        var libraryMs = 0L
        var beforeMs = 0L
        var savesMs = 0L
        var savesTries = 0
        var waitMs = 0L
        var statesMs = 0L
        fun closeRun(result: AutoSyncPolicy.Result, moved: Boolean, whole: Boolean) {
            if (savesTries > 0) {
                Log.i(SyncTiming.TAG, SyncTiming.run(whole, since(began), libraryMs, beforeMs, savesMs, savesTries, waitMs, statesMs))
            }
            over(result, moved)
        }
        listing {
            var mark = System.nanoTime()
            noteDeviceName(e.dav)
            beforeMs = since(mark)
            mark = System.nanoTime()
            val library = libraryNow()
            libraryMs = since(mark)
            mark = System.nanoTime()
            val wanted = getWanted(e, library)
            if (!prefs.automatic) { // MANUAL, or switched while this waited: only that list goes on by itself
                over(wanted, false)
                return true
            }
            val first = e.sync.isFirstSync()
            if (first || full) checkStorageOnce(e.dav)
            beforeMs += since(mark)
            fun saves(): SyncOutcome {
                val from = System.nanoTime()
                savesTries++
                try {
                    return CloudStatusHub.machine.tracked({ null }) {
                        // T2: the first sync by itself moves only what is missing on one side; what differs becomes a question.
                        if (first || full) e.sync.syncAll(library, confirmedFirstSync = first) else e.sync.syncChanged(library)
                    }
                } finally {
                    savesMs += since(from)
                }
            }
            var outcome = saves()
            val silent = (outcome as? SyncOutcome.Unreachable)?.failure
            if (silent != null && CancelScope.stopped() == null) {
                val cause = causeOf(silent)
                if (cause != null) {
                    lastCause = cause
                    val wasUp = networks().any { it.vpn }
                    val asked = askTailscale(cause)
                    sayReach(cause, asked)
                    if (asked) {
                        val from = System.nanoTime()
                        val up = tunnelUp(wasUp)
                        waitMs = since(from)
                        if (up) outcome = saves()
                    }
                }
            }
            val stopped = CancelScope.stopped()
            val result = AutoResults.of(outcome, Reach.hasNetwork(networks()), stopped)
            val report = (outcome as? SyncOutcome.Done)?.report
            if (report == null) {
                val failure = (outcome as? SyncOutcome.Unreachable)?.failure
                if (failure != null && stopped == null) noServer(failure)
                closeRun(result, false, first || full)
                return true
            }
            val lost = report.failure
            if (lost == null) lastCause = null else if (stopped == null) noServer(lost, status = false)
            held = HeldGames.after(held, report)
            savesRestored += report.pulled.size // one thread writes it
            finished(e.sync, report, asker = null, notices = !first, full = first || full)
            val moved = report.pushed.isNotEmpty() || report.pulled.isNotEmpty() || report.recorded.isNotEmpty()
            if (result == AutoSyncPolicy.Result.BUSY || !CloudUiText.statesFollow(report.stopped ?: stopped, CancelScope.current()?.remainingMs())) {
                // M9: the saves went through and no time was left for the states: the run goes on, it is not done.
                val skipped = states.enabled && result != AutoSyncPolicy.Result.BUSY && report.stopped == null
                if (skipped) CloudStatusHub.machine.statesSkipped()
                closeRun(if (skipped) AutoResults.worse(result, AutoResults.stopped(stopped ?: CancelToken.Reason.TIMED_OUT)) else result, moved, first || full)
                return true
            }
            val statesFrom = System.nanoTime()
            states.follow(library, full || first, report.touched.toSet()) { r ->
                statesMs = since(statesFrom)
                stateAway(r)
                val both = AutoResults.worse(result, AutoResults.of(r, online))
                try {
                    if (r != null && !first) CloudNotices.newStateQuestions(r)?.let { toast(it, always = true) }
                    if (both == AutoSyncPolicy.Result.OK) wentThrough(report, first)
                } finally {
                    closeRun(both, moved || r?.progressed == true, first || full)
                }
            }
        }
        return true
    }

    /** The first good run of a new setup, or after the server was away, says so once. */
    private fun wentThrough(report: SyncReport, first: Boolean) {
        countOwed(retry = false, settled = true)
        val now = owed
        when {
            first -> toast(CloudNotices.setUp(report, now.waiting.size), always = true)
            wasAway && now.byItself == 0 -> toast(CloudNotices.backAgain(now.waiting.size))
        }
        wasAway = false
    }

    /** A run did not reach the server, or lost it. */
    private fun noServer(failure: DavFailure, status: Boolean = true) {
        val cause = causeOf(failure)
        lastCause = cause
        if (cause != null) {
            wasAway = true
            lastSilent = SystemClock.elapsedRealtime()
        }
        if (status) CloudUiText.statusAfter(SyncOutcome.Unreachable(failure), now())?.let { prefs.lastStatus = it }
        Log.i(TAG, "Cloud saves: couldn't sync: " + scrub(CloudUiText.describe(failure)))
        noteServer(failure)
    }

    /** The states part lost the server: the page then says why, as for the saves. */
    private fun stateAway(r: StateReport?) {
        val failure = r?.failure
        if (failure is DavFailure.Network && r.stopped == null) noServer(failure, status = false)
    }

    /** G1: the saves (and states) of games ROM Sync downloaded, for each that has none here. Network thread, inside a run. */
    private fun getWanted(e: Engine, library: LibraryIndex): AutoSyncPolicy.Result {
        val ok = AutoSyncPolicy.Result.OK
        if (pullWanted.entries().isEmpty()) {
            CloudStatusHub.machine.wantedLooked(failed = false)
            wantedOpen = 0
            wantedList = emptyList()
            return ok
        }
        val discs = discNames()
        val matches = pullWanted.match(library.copies) { discs[it.uri].orEmpty() }
        val games = matches.flatMap { it.games }.distinctBy { it.primaryKey }
        if (games.isEmpty()) {
            CloudStatusHub.machine.wantedLooked(failed = false)
            wantedOpen = 0
            wantedList = emptyList()
            return ok
        }
        val report = e.sync.pullMissing(games, states.sharesGbaSaves())
        if (report.blocked == PullMissingReport.Blocked.ACCOUNT_CHANGED) return ok // the new server is asked about all of them
        // A game goes off the list once its state was looked for as well.
        val stateReport = if (report.unreachable == null) states.pullFor(report.settled.toList()) else null
        if (stateReport != null) {
            report.settled.retainAll(stateReport.settled)
            report.open.putAll(stateReport.openWhy)
        }
        for (game in games) {
            val why = when {
                prefs.isPaused(game.core, game.saveStem) -> "its sync is paused"
                states.sharedGba(game) -> "Share GBA Saves is on"
                else -> continue
            }
            report.open[StateId(game.core, game.saveStem)] = WantedOpen(game.title, why, soon = false)
        }
        val given = pullWanted.settle(matches, report)
        val left = pullWanted.entries().toSet()
        wantedOpen = pullWanted.openSoon(matches, left, report)
        val stillOpen = matches.filter { it.entry in left }.flatMap { it.games }
            .mapTo(HashSet()) { StateId(it.core, it.saveStem) }
        wantedList = report.open.filterKeys { it in stillOpen }.map { (id, o) -> id to o }
        val titles = report.restored.map { it.title }
        savesRestored += report.restored.size
        val stateTitles = stateReport?.pulled.orEmpty().distinct()
        if (titles.isNotEmpty()) toast(CloudNotices.savesRestored(titles), always = true)
        else if (stateTitles.isNotEmpty()) toast(CloudNotices.statesRestored(stateTitles), always = true)
        Log.i(TAG, "Cloud saves: downloaded games: ${titles.size} saves restored, $wantedOpen to look for again, " +
            "${left.size - wantedOpen} waiting")
        for ((id, o) in wantedList.take(5)) Log.i(TAG, "Cloud saves: downloaded game still open: ${o.title} (${id.core}): ${o.why}")
        for (entry in given) Log.i(TAG, "Cloud saves: downloaded game no longer looked for: ${entry.platform}/${entry.fileName}")
        report.unreachable?.let { failure ->
            if (CancelScope.stopped() == null) {
                CloudStatusHub.machine.checkFailed(failure)
                noServer(failure, status = false)
            }
            return AutoResults.of(failure, online)
        }
        val cut = CancelScope.stopped()
        if (cut == null && report.blocked == null) {
            CloudStatusHub.machine.wantedLooked(report.errors.isNotEmpty() || stateReport?.errors?.isNotEmpty() == true)
        }
        return when {
            cut != null -> AutoResults.stopped(cut) // H4
            report.blocked != null -> AutoSyncPolicy.Result.BUSY
            report.errors.isNotEmpty() -> AutoSyncPolicy.Result.FAILED
            else -> AutoResults.of(stateReport, online)
        }
    }

    /** The file names of every disc of the library's multi-disc games, by the game's address. */
    private fun discNames(): Map<String, List<String>> = try {
        val out = HashMap<String, List<String>>()
        val games = org.json.JSONObject(File(activity.filesDir, AndroidSaves.ROM_CACHE_NAME).readText(Charsets.UTF_8)).optJSONArray("games")
        for (i in 0 until (games?.length() ?: 0)) {
            val game = games?.optJSONObject(i) ?: continue
            val names = game.optJSONArray("disc_names") ?: continue
            out[game.optString("uri")] = (0 until names.length()).map { names.optString(it) }.filter { it.isNotEmpty() }
        }
        out
    } catch (e: Exception) {
        emptyMap()
    }

    // --- eject and sleep ---------------------------------------------------------------------------------------

    /** The uploads after one eject: [CloudAuto] hears of them once, when both are over. */
    private inner class Eject {
        /** The save's upload was queued; it reports for itself. Game loader. */
        var saveQueued = false

        private var save: AutoSyncPolicy.Result? = null
        private var state: AutoSyncPolicy.Result? = null
        private var told = false

        fun save(r: AutoSyncPolicy.Result) = part { if (save == null) save = r }
        fun state(r: AutoSyncPolicy.Result) = part { if (state == null) state = r }

        private fun part(set: () -> Unit) {
            val both = synchronized(this) {
                set()
                val a = save
                val b = state
                if (a == null || b == null || told) null else AutoResults.worse(a, b).also { told = true }
            }
            if (both != null) auto.ejectEnded(both)
        }
    }

    /**
     * The upload of a save after an eject ([CloudEvents], game loader). Automatic-only work: a mode change to MANUAL or
     * OFF made while it waited in the queue cancels it. The task itself still runs (it re-checks and skips), so it
     * releases its queue mark: the eject state waits for it (3.0.20 E).
     */
    private fun pushAfterEject(sync: CloudSync, task: () -> Unit) {
        val mine = eject
        mine?.saveQueued = true
        val machine = CloudStatusHub.machine
        machine.begin()
        try {
            net.execute(CloudRuns.control.queued {
                pushed.remove()
                var result = AutoSyncPolicy.Result.FAILED
                try {
                    val stopped = if (prefs.autoConfigured) runCapped { task(); CancelScope.stopped() } else { task(); null }
                    val outcome = pushed.get()
                    // Null: it did not run (paused, gone, another mode). Not a failure; the game keeps its mark.
                    result = if (outcome == null) AutoSyncPolicy.Result.OK else AutoResults.of(outcome, online, stopped)
                    if (outcome is SyncOutcome.Done) finished(sync, outcome.report, asker = null)
                    val failure = (outcome as? SyncOutcome.Unreachable)?.failure ?: (outcome as? SyncOutcome.Done)?.report?.failure
                    if (failure != null && stopped == null) noServer(failure, status = outcome is SyncOutcome.Unreachable)
                } finally {
                    val outcome = pushed.get()
                    pushed.remove()
                    if (outcome == null) machine.abort() else machine.finish(outcome, null, whole = false)
                    mine?.save(result)
                }
            })
        } catch (e: Exception) {
            machine.abort()
            mine?.save(AutoSyncPolicy.Result.BUSY)
            throw e
        }
    }

    /**
     * The game was ejected and its save exported. On the game loader, after SaveUi.onGameExited. In every mode; what is
     * sent is sent on the network threads.
     *
     * @param stateWritten the eject wrote a resume state, and both copies (save and state folder) worked.
     * @param saveCopied the save's copy to the save folder worked (true when there is none). False (ST10): the file
     *   there is an older one: nothing of this game is synced until a later copy works.
     */
    fun onGameEjected(rawUri: String, coreKey: String, stateWritten: Boolean, saveCopied: Boolean = true) {
        try {
            localIo.markCurrentThread()
            loaded = null
            playing = null
            asleep = null
            val game = saves.gameForExit(rawUri, coreKey)
            if (game != null) {
                prefs.setUncopied(game.core, game.saveStem, !saveCopied) // in every mode: sync may be turned on later
                // First of all (ST1), before anything can look at the game's state.
                if (prefs.configured) states.noteEject(game, stateWritten && saveCopied)
                states.checkResume(game)
                if (prefs.configured) ejected(game, stateWritten, saveCopied)
                val chosen = take?.takeIf { it.game.core == game.core && it.game.saveStem == game.saveStem && SystemClock.elapsedRealtime() <= it.untilMs }
                take = null
                if (chosen != null && prefs.configured) takeTheirs(game)
            }
        } catch (error: Exception) {
            Log.w(TAG, "Cloud push after exit skipped", error)
        } finally {
            eject = null
            auto.onGameEnded()
        }
    }

    private fun ejected(game: LibraryGame, stateWritten: Boolean, saveCopied: Boolean) {
        val e = engine() ?: return
        when {
            prefs.isPaused(game.core, game.saveStem) -> {} // G5: nothing is uploaded
            !saveCopied -> e.sync.noteUnsent(game)
            !prefs.automatic -> e.events.gameExited(game) // MANUAL: remembered as not sent
            else -> {
                val uploads = Eject()
                eject = uploads
                auto.ejectBegan()
                network("announcement") { states.announce(game) } // ST7: first of all
                try {
                    e.events.gameExited(game)
                } finally {
                    if (!uploads.saveQueued) uploads.save(AutoSyncPolicy.Result.OK) // the mode changed just now: nothing to wait for
                    // After the save is queued: the state waits for it by itself.
                    states.pushAfterEject(game, stateWritten) {
                        stateAway(it)
                        uploads.state(AutoResults.of(it, online))
                    }
                }
                return
            }
        }
        auto.changed()
    }

    /**
     * ST9: the device went to sleep, or slot to the background, with [rawUri]'s game loaded; its save and resume state are
     * exported. On the game loader; the parameters are [onGameEjected]'s. They are sent [CloudAuto.BACK_MS] after slot left the
     * screen, unless it is back before.
     */
    fun onGameSuspended(rawUri: String, coreKey: String, stateWritten: Boolean, saveCopied: Boolean = true) {
        try {
            localIo.markCurrentThread()
            val game = saves.gameForExit(rawUri, coreKey) ?: return
            prefs.setUncopied(game.core, game.saveStem, !saveCopied)
            if (!prefs.configured) return
            loaded = game
            states.noteEject(game, stateWritten && saveCopied, asleep = true)
            val e = engine() ?: return
            if (prefs.isPaused(game.core, game.saveStem)) return
            e.sync.noteUnsent(game)
            if (saveCopied && prefs.automatic) {
                asleep = Asleep(game)
                auto.slept()
            } else {
                auto.changed()
            }
        } catch (error: Exception) {
            Log.w(TAG, "Cloud upload of a sleeping game skipped", error)
        }
    }

    /** ST9: announcement, save, state, in that order. [ended] once. */
    private fun sendAsleep(ended: (AutoSyncPolicy.Result) -> Unit) {
        val sleep = asleep
        val e = engine()
        if (sleep == null || e == null) return ended(AutoSyncPolicy.Result.OK)
        val game = sleep.game
        val machine = CloudStatusHub.machine
        machine.begin()
        val queued = network("upload of a sleeping game") {
            var goesOn = false
            var result = AutoSyncPolicy.Result.FAILED
            try {
                states.announce(game)
                val (outcome, stopped) = runCapped {
                    machine.tracked({ null }, whole = false) { e.sync.pushSnapshot(game) } to CancelScope.stopped()
                }
                networks()
                result = AutoResults.of(outcome, online, stopped)
                if (result == AutoSyncPolicy.Result.OK) {
                    goesOn = true
                    states.pushSnapshot(game) { r ->
                        stateAway(r)
                        val state = AutoResults.of(r, online)
                        // What is left for the eject is not a failure: it is not tried again before that.
                        if (state == AutoSyncPolicy.Result.OK && asleep === sleep) asleep = null
                        ended(state)
                    }
                }
            } finally {
                machine.abort()
                if (!goesOn) ended(result)
            }
        }
        if (!queued) {
            machine.abort()
            ended(AutoSyncPolicy.Result.BUSY)
        }
    }

    /**
     * The save of each of [all] is another one now, by a restore or an import outside a launch: it is to be sent, and
     * its state must be looked at again. Only an eject or a sleep pairs a state with a save: nothing is paired here.
     */
    private fun savesReplaced(all: List<LibraryGame>) {
        network("replaced saves") {
            for (game in all) prefs.setUncopied(game.core, game.saveStem, false) // the save folder has the newest one now
            val sync = if (prefs.configured) engine()?.sync else null
            val games = all.filter { !prefs.isPaused(it.core, it.saveStem) }
            if (sync == null || games.isEmpty()) return@network
            for (game in games) sync.noteUnsent(game)
            if (prefs.automatic) {
                auto.lookNow()
                states.lookAt(games)
            } else {
                auto.changed() // MANUAL: not sent, until Sync Now
            }
        }
    }

    // --- launch ------------------------------------------------------------------------------------------------

    /**
     * Call from `loadGameFromSaf` on the game loader, after SaveUi.restoreOnLaunch and before
     * the normal save import. BACK: the launch must stop (the player went back). Never throws; an error means START.
     *
     *  1. G2, every mode but OFF: no save on this device and none in slot.'s mirror or backups: the server is asked,
     *     and its copy is offered. Known to be there but out of reach: a page.
     *  2. AUTOMATIC: CloudSync.launchCheck: with the wait ON a newer cloud save is downloaded now
     *     (Launch Check Wait; a page or a notice when that fails); with it OFF an offer found by
     *     an earlier background check is asked about once, and a new background check starts.
     */
    fun beforeLaunch(
        rawUri: String,
        romName: String,
        romExt: String,
        coreFolder: String,
        saveStem: String,
        shareGbaSaves: Boolean,
    ): LaunchGo {
        loaded = null
        playing = null
        val flags = launchFlags.getAndSet(null)
        // 5d: one budget for every check of this launch, the cloud-first offer's included.
        var meter = pendingMeter ?: LaunchMeter()
        pendingMeter = null
        lastMeter = meter
        launchNotes = LaunchNotes()
        try {
            if (!prefs.configured) return LaunchGo.START
            localIo.markCurrentThread()
            // Same limit as SaveUi: with Share GBA Saves the save may live under the other core.
            val shared = LaunchRestore.skipForSharedGba(romExt, shareGbaSaves)
            val e = engine()
            if (e == null) {
                if (shared) return LaunchGo.START
                // The old account's records could not be cleared: nothing syncs, and that is not to be silent.
                if (reset.pending) toast(CloudUiText.notCheckedToast(NotCheckedWhy.ERROR, prefs.launchBudgetMs))
                return LaunchGo.START
            }
            val game = saves.gameForLaunch(rawUri, romName, romExt, coreFolder, saveStem) ?: return LaunchGo.START
            if (!shared) loaded = game
            val uncopied = isUncopied(game.core, game.saveStem)
            playing = game
            // G5, ST10: no cloud at all for a paused game, nor for one whose save did not reach the save folder.
            if (LaunchLook.noteOnly(shared, prefs.isPaused(game.core, game.saveStem), uncopied) {
                    e.sync.noteOtherFolder(game)
                }) return LaunchGo.START
            val mine = flags?.takeIf { it.core == game.core && it.stem == game.saveStem }
            while (true) {
                when (checkSave(e, game, mine, meter)) {
                    CloudPages.LaunchAnswer.RETRY -> { // TRY AGAIN: with a fresh budget
                        meter = LaunchMeter()
                        lastMeter = meter
                        launchNotes = LaunchNotes()
                    }
                    CloudPages.LaunchAnswer.BACK -> {
                        loaded = null
                        return LaunchGo.BACK
                    }
                    else -> return LaunchGo.START
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Cloud check before launch skipped", error)
        }
        return LaunchGo.START
    }

    /**
     * Before [beforeLaunch], on the game loader: slot.'s newer save goes to the save folder now ([RetroArchStorage.copyOwnBack]).
     * It is this device's latest and is owed to the server, in every Sync Mode; without that mark it would look like an old
     * copy that was put into the folder (H1). [kept]: files that were chosen over the folder's and not made from them. When
     * the folder's is the synced one, their upload must ask, also when the launch that asked never got to [afterImport].
     * Never throws.
     */
    fun copyingBack(rawUri: String, romName: String, romExt: String, coreFolder: String, saveStem: String, kept: List<StartedFile>) {
        try {
            localIo.markCurrentThread()
            val e = engine(anyMode = true) ?: return
            val game = saves.gameForLaunch(rawUri, romName, romExt, coreFolder, saveStem) ?: return
            e.sync.noteCopyBack(game, kept)
        } catch (error: Exception) {
            Log.w(TAG, "The save that is copied back is not marked as unsent", error)
        }
    }

    /** After [copyingBack]: all of the save is in the folder. */
    fun saveCopiedBack(coreFolder: String, saveStem: String) = prefs.setUncopied(coreFolder, saveStem, false)

    /**
     * After the launch put the save folder and slot.'s own copy together, on the game loader: what the game really starts
     * from ([CloudSync.noteStartedFrom]). Also during the import, just before it sends a kept save to the folder. In every
     * mode. Never throws.
     */
    fun afterImport(rawUri: String, romName: String, romExt: String, coreFolder: String, saveStem: String, shareGbaSaves: Boolean,
                    files: List<StartedFile>) {
        try {
            if (files.isEmpty()) return
            localIo.markCurrentThread()
            val e = engine(anyMode = true) ?: return // with Sync Mode Off too: it can be turned on later
            val game = saves.gameForLaunch(rawUri, romName, romExt, coreFolder, saveStem) ?: return
            val sharedWith = if (!LaunchRestore.skipForSharedGba(romExt, shareGbaSaves)) null
                else (SaveNameCleanup.familyFolders(coreFolder) - coreFolder).firstOrNull { it == "mGBA" || it == "gpSP" }
            e.sync.noteStartedFrom(game, files, sharedWith) { saves.mirror.read(it) }
        } catch (error: Exception) {
            Log.w(TAG, "Cloud launch note skipped", error)
        }
    }

    /** One look at the save of [game]: RETRY, START or BACK. */
    private fun checkSave(e: Engine, game: LibraryGame, mine: LaunchFlags?, meter: LaunchMeter): CloudPages.LaunchAnswer {
        val go = CloudPages.LaunchAnswer.START
        val connected = Reach.hasNetwork(networks())
        // A (FRESH_START): every launch that did not just take the cloud copy says what it started from.
        fun note(declined: Boolean) {
            if (e.sync.noteLaunchStart(game, mine?.restoredLocalCopy == true, declined || mine?.declinedCloud == true)) {
                Log.i(TAG, "Cloud saves: ${game.title} started without its synced save; its upload will ask")
            }
        }
        if (mine?.cloudRestored == true) { // the cloud copy was just restored (offered before the mirror)
            launchNotes = LaunchNotes(network = connected, anyMode = true)
        } else {
            val known = e.sync.knowsCloudSave(game)
            e.sync.holdFirstSyncOpen() // what is restored here becomes a base; that must not end the first sync
            val asking = SyncActivity.begin(SyncWork.Listing) // until the player is asked
            val missing = try { meter.charge { stop ->
                CloudMissingSave(e.dav, saves.index, LaunchBudget.timeoutsLeft(meter.leftMs(prefs.launchBudgetMs))).run(
                    game,
                    saves.locator,
                    saves.sources,
                    saves.restore,
                    // With nothing known, a server that was silent a moment ago does not hold up every new game.
                    askNetwork = connected && (known || !justSilent()),
                    recordBase = true,
                    seen = { e.sync.noteCloudSave(game, it) },
                ) { candidate ->
                    stop()
                    asking.end()
                    askMissing(game, candidate)
                }
            } } finally {
                asking.end()
            }
            when (missing) {
                is CloudMissingSave.Result.Restored -> {
                    Log.i(TAG, "Cloud saves: restored ${game.title} at launch, ${missing.keys.size} files")
                    toast(CloudNotices.restored(game.title))
                    noteLaunch(game.title, null)
                    CloudStatusHub.machine.reached()
                    held = held - StateId(game.core, game.saveStem)
                    launchNotes = LaunchNotes(anyMode = true)
                    return go
                }
                CloudMissingSave.Result.Cancelled -> return CloudPages.LaunchAnswer.BACK
                CloudMissingSave.Result.Declined -> {
                    // A: the player starts without the synced save: marked fresh AND stale.
                    note(declined = true)
                    noteLaunch(game.title, null)
                    launchNotes = LaunchNotes(skip = true)
                    return go
                }
                is CloudMissingSave.Result.Failed -> {
                    Log.w(TAG, scrub("Cloud saves: restore at launch failed: ${missing.message}"))
                    return notReached(game, "The cloud save couldn't be put on this device.", null) { note(declined = true) }
                }
                is CloudMissingSave.Result.Unreachable -> {
                    val failure = missing.failure
                    Log.i(TAG, scrub("Cloud saves: launch check for ${game.title} failed: $failure"))
                    CloudStatusHub.machine.checkFailed(failure)
                    val cause = causeOf(failure)
                    lastCause = cause
                    if (cause != null) lastSilent = SystemClock.elapsedRealtime()
                    if (known) {
                        if (cause != null && reconnected(cause)) return CloudPages.LaunchAnswer.RETRY
                        val sentence = cause?.let { Reach.sentence(it) }
                            ?: (CloudUiText.describe(failure).replaceFirstChar { it.uppercaseChar() }.trimEnd('.') + ".")
                        return notReached(game, sentence, cause) { note(declined = true) }
                    }
                    note(declined = false)
                    noteLaunch(game.title, NotCheckedWhy.UNREACHABLE)
                    launchNotes = LaunchNotes(network = false)
                    if (cause != null) sayReach(cause, askTailscale(cause), launching = true)
                    else toast(CloudUiText.notCheckedToast(NotCheckedWhy.ERROR, prefs.launchBudgetMs))
                    return go
                }
                CloudMissingSave.Result.NotAsked -> {
                    val cause = if (connected) lastCause ?: ReachCause.SERVER_SILENT else ReachCause.NO_NETWORK
                    if (known) return notReached(game, Reach.sentence(cause), cause) { note(declined = true) }
                    note(declined = false)
                    noteLaunch(game.title, NotCheckedWhy.UNREACHABLE)
                    launchNotes = LaunchNotes(network = false)
                    sayReach(cause, starting = false, launching = true)
                    return go
                }
                CloudMissingSave.Result.NotNeeded -> note(declined = false)
            }
        }
        if (mine?.cloudRestored != true) {
            // H6: a question that is already open, with or without a server.
            val open = e.sync.questionsOf(game)
            if (open.isNotEmpty()) {
                val answer = askTwoSaves(game, open)
                if (answer == go) {
                    marks.markStale(game.core, game.saveStem)
                    noteLaunch(game.title, if (prefs.automatic) null else NotCheckedWhy.MANUAL)
                }
                return answer
            }
        }
        if (!prefs.automatic) {
            noteLaunch(game.title, NotCheckedWhy.MANUAL) // G: the page says why
            return go
        }

        val wait = prefs.waitBeforeLaunch
        // Nobody to ask: no request, no wait. The game is marked, so a later clash asks.
        if (wait && (!connected || (quietUntilFront && justSilent()))) {
            if (saves.index.synced(game)) marks.markStale(game.core, game.saveStem)
            noteLaunch(game.title, NotCheckedWhy.UNREACHABLE)
            launchNotes = LaunchNotes(network = false, anyMode = launchNotes.anyMode)
            if (!connected) sayReach(ReachCause.NO_NETWORK, starting = false, launching = true)
            return go
        }
        when (val check = meter.charge { listing { e.sync.launchCheck(game, wait, meter.leftMs(prefs.launchBudgetMs)) } }) {
            LaunchCheck.Proceed -> noteLaunch(game.title, if (wait) null else NotCheckedWhy.WAIT_OFF)
            is LaunchCheck.NotChecked -> {
                if (check.failure != null) CloudStatusHub.machine.checkFailed(check.failure) else CloudStatusHub.machine.checkFailed(check.why)
                noteLaunch(game.title, if (check.failure is DavFailure.Tls) NotCheckedWhy.ERROR else check.why)
                launchNotes = LaunchNotes(network = check.why != NotCheckedWhy.UNREACHABLE, anyMode = launchNotes.anyMode)
                val answer = askUnchecked(game, check.why, check.failure)
                if (answer != go) return answer
            }
            is LaunchCheck.Pulled -> {
                CloudStatusHub.machine.reached()
                toast(CloudNotices.news("Using the cloud save", "It changed on another device"))
                noteLaunch(game.title, null)
            }
            is LaunchCheck.Offer -> {
                noteLaunch(game.title, NotCheckedWhy.WAIT_OFF)
                val answer = offer(e.sync, game, check.candidate)
                if (answer != go) return answer
            }
            is LaunchCheck.Asks -> {
                CloudStatusHub.machine.reached()
                auto.recount()
                noteLaunch(game.title, null)
                val answer = askTwoSaves(game, check.conflicts)
                if (answer != go) return answer
            }
        }
        if (!wait) network("background check") {
            // Automatic only: not after a switch to MANUAL/OFF or a pause made meanwhile.
            if (prefs.autoConfigured && !prefs.isPaused(game.core, game.saveStem)) e.sync.backgroundCheck(game)
        }
        return go
    }

    /** H6: [twoSavesId] of what the player started anyway: the page does not come twice for the same cloud save. */
    private val startedAnyway = HashSet<String>()

    /**
     * H6: the save of [game] waits for a choice. A page the first time, a notice after START for as long as the
     * cloud's stays the same. BLOCKS (game loader). START or BACK.
     */
    private fun askTwoSaves(game: LibraryGame, open: List<CloudConflict>): CloudPages.LaunchAnswer {
        val ids = open.map { CloudPages.twoSavesId(it) }
        if (ids.isNotEmpty() && startedAnyway.containsAll(ids)) {
            toast(CloudUiText.needsChoiceToast())
            return CloudPages.LaunchAnswer.START
        }
        val old = open.any { it.reason == ConflictReason.OLD_COPY || ConflictReason.OLD_COPY in it.notes }
        val answer = ask(CloudPages.LaunchAnswer.BACK) { give -> CloudPages.twoSaves(game.title, old, give) }
        if (answer == CloudPages.LaunchAnswer.START) startedAnyway.addAll(ids) else lookAfterStop = true
        return answer
    }

    /** The launch ends for a choice: the next look raises the question if none is open yet. */
    @Volatile private var lookAfterStop = false

    /** The server was silent within the last minute. */
    private fun justSilent(): Boolean = lastSilent > 0L && SystemClock.elapsedRealtime() - lastSilent < SILENT_MS

    /** Tailscale was asked by itself and is up now: check again, without a page. Game loader. */
    private fun reconnected(cause: ReachCause): Boolean {
        val wasUp = networks().any { it.vpn }
        if (!askTailscale(cause)) return false
        toast(CloudNotices.progress("Connecting Tailscale", CONNECTING))
        try {
            return tunnelUp(wasUp)
        } finally {
            ui { SlotNotice.clear(CONNECTING) }
        }
    }

    /** CLOUD SAVE NOT REACHED: no save here, one in the cloud, and it can't be had now. [startNew]: START NEW ANYWAY. BLOCKS. */
    private fun notReached(game: LibraryGame, sentence: String, cause: ReachCause?, startNew: () -> Unit): CloudPages.LaunchAnswer {
        noteLaunch(game.title, if (cause == null) NotCheckedWhy.ERROR else NotCheckedWhy.UNREACHABLE)
        val answer = askPlayer(cause) { tailscale, give -> CloudPages.saveNotReached(game.title, sentence, tailscale, give) }
        if (answer == CloudPages.LaunchAnswer.START) {
            startNew() // its save asks before it replaces the one in the cloud
            launchNotes = LaunchNotes(network = false, skip = true)
        }
        return answer
    }

    /**
     * T3 for a save or a state that could not be compared: a page when Tailscale, the server or another sync is in the
     * way of a game that was synced before, else a notice. BLOCKS (game loader). RETRY, START or BACK.
     */
    private fun askUnchecked(game: LibraryGame, why: NotCheckedWhy, failure: DavFailure?): CloudPages.LaunchAnswer {
        val go = CloudPages.LaunchAnswer.START
        // M8: a certificate that is not good is neither Tailscale nor a PC that is off, and has no cause of T3.
        val badTls = failure is DavFailure.Tls
        val cause = when (why) {
            NotCheckedWhy.UNREACHABLE -> if (badTls) null else causeOf(failure as? DavFailure.Network ?: DavFailure.Network("no answer"))
            NotCheckedWhy.BUSY -> null
            NotCheckedWhy.ERROR -> {
                toast(CloudUiText.notCheckedToast(why, prefs.launchBudgetMs))
                return go
            }
            NotCheckedWhy.MANUAL, NotCheckedWhy.WAIT_OFF -> return go
        }
        if (cause != null) {
            lastCause = cause
            lastSilent = SystemClock.elapsedRealtime()
        }
        if (quietUntilFront) return go
        val synced = saves.index.synced(game)
        if (cause == ReachCause.NO_NETWORK || !synced) {
            if (cause != null) sayReach(cause, askTailscale(cause), launching = true)
            else toast(CloudUiText.notCheckedToast(if (badTls) NotCheckedWhy.ERROR else why, prefs.launchBudgetMs))
            return go
        }
        if (cause != null && reconnected(cause)) return CloudPages.LaunchAnswer.RETRY
        val sentence = CloudPages.uncheckedSentence(cause, failure)
        val answer = askPlayer(cause) { tailscale, give -> CloudPages.notChecked(game.title, sentence, tailscale, give) }
        if (answer == go) quietUntilFront = true // C6: once, until slot next comes to the front
        return answer
    }

    /** One of T3's pages, over again after OPEN TAILSCALE. TRY AGAIN connects Tailscale first when that is the cause. */
    private fun askPlayer(cause: ReachCause?, page: (tailscale: Boolean, (CloudPages.LaunchAnswer) -> Unit) -> SlotPage): CloudPages.LaunchAnswer {
        val tailscale = cause == ReachCause.TAILSCALE_DOWN
        while (true) {
            val answer = ask(CloudPages.LaunchAnswer.BACK) { give -> page(tailscale, give) }
            if (answer == CloudPages.LaunchAnswer.TAILSCALE) {
                openTailscaleApp()
                continue
            }
            if (answer == CloudPages.LaunchAnswer.RETRY && tailscale && networks().none { it.vpn }) wakeForPlayer()
            return answer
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

    /** What the save check leaves for the state check of the same launch. Game loader only. */
    private var launchNotes = LaunchNotes()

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
     * the game was synced before (it has a base), the cloud copy is offered first, in MANUAL too (G2). USE: it was
     * restored. WITHOUT: turned down, which is remembered for [beforeLaunch] (the game then starts without its synced
     * save), or not to be had. BACK: to the shelf. Runs on the game loader within the launch budget; never throws.
     */
    private fun cloudFirstAtLaunch(game: LibraryGame): MissingAnswer {
        val no = MissingAnswer.WITHOUT
        try {
            if (!prefs.configured || prefs.isPaused(game.core, game.saveStem) || isUncopied(game.core, game.saveStem)) return no
            localIo.markCurrentThread()
            val e = engine() ?: return no
            if (!saves.index.synced(game) || !Reach.hasNetwork(networks())) return no
            val meter = LaunchMeter()
            pendingMeter = meter
            e.sync.holdFirstSyncOpen()
            val r = meter.charge { stop ->
                CloudMissingSave(e.dav, saves.index, LaunchBudget.timeoutsLeft(prefs.launchBudgetMs)).run(
                    game, saves.locator, emptyList(), saves.restore, askNetwork = true, recordBase = true,
                    seen = { e.sync.noteCloudSave(game, it) },
                ) { candidate ->
                    stop()
                    ask(MissingAnswer.BACK) { answer -> CloudPages.yourSyncedSave(game.title, candidate.label, answer) }
                }
            }
            return when (r) {
                is CloudMissingSave.Result.Restored -> {
                    launchFlags.set(LaunchFlags(game.core, game.saveStem, cloudRestored = true))
                    toast(CloudNotices.restored(game.title))
                    MissingAnswer.USE
                }
                CloudMissingSave.Result.Declined -> {
                    launchFlags.set(LaunchFlags(game.core, game.saveStem, declinedCloud = true))
                    no
                }
                CloudMissingSave.Result.Cancelled -> MissingAnswer.BACK
                else -> no
            }
        } catch (error: Exception) {
            Log.w(TAG, "Cloud-first offer skipped", error)
            return no
        }
    }

    /**
     * A question the game loader waits for (120 s at most). B, no answer and a page that can't be shown are all [none]:
     * the answer that changes nothing on this device.
     */
    private fun <T> ask(none: T, page: ((T) -> Unit) -> SlotPage): T = SlotAsk.blocking(activity, none = none, page = page)

    /** C8: B and no answer go back to the shelf; they never start a new game. */
    private fun askMissing(game: LibraryGame, candidate: Candidate): MissingAnswer {
        val playedOn = states.hasStateHere(game)
        return ask(MissingAnswer.BACK) { answer -> CloudPages.noSaveFound(game.title, candidate.label, playedOn, answer) }
    }

    /** An offer from an earlier background check: asked once; no answer keeps this device's save. */
    private fun offer(sync: CloudSync, game: LibraryGame, candidate: Candidate): CloudPages.LaunchAnswer {
        val go = CloudPages.LaunchAnswer.START
        val take = ask(false) { answer -> CloudPages.cloudSaveChanged(game.title, candidate.label, answer) }
        if (!take) {
            sync.declineOffer(game)
            return go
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
                auto.recount()
                return askTwoSaves(game, check.conflicts)
            }
            else -> {}
        }
        return go
    }

    companion object {
        /** The newest one of this process ([supersede]). */
        private var live: WeakReference<CloudUi>? = null

        private const val TAG = "SlotCloud"

        /** How often the Cloud Saves page looks whether a sync started or ended. */
        private const val WATCH_MS = 500L

        /** How long a mode must stay chosen before it starts anything. */
        private const val MODE_SETTLES_MS = 2_000L
        /** P7: what [noteDeviceName] found, in the private preferences. */
        private const val KEY_NAME_SEEN = "setupNameSeen"

        /** S1: how long the look at a loaded game may take, its page may stand, and its eject may need. */
        private const val RESUME_LOOK_MS = 20_000L
        private const val RESUME_ASK_MS = 30L * 60_000
        private const val TAKE_MS = 60_000L

        /** T3: how long Tailscale gets to connect. */
        private const val TUNNEL_S = 8

        /** G2: how long a silent server is not asked about games nobody knows a cloud save of. */
        private const val SILENT_MS = 60_000L

        /** The notice topic while Tailscale connects. */
        private const val CONNECTING = "cloud-tailscale"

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
