package fyi.slot.konkr.saves.cloud.android

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import fyi.slot.konkr.RetroArchCompression
import fyi.slot.konkr.RetroArchStorage
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.SlotModalDialog
import fyi.slot.konkr.saves.LaunchRestore
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.android.AndroidSaves
import fyi.slot.konkr.saves.android.SafSaveStore
import fyi.slot.konkr.saves.android.SaveUi
import fyi.slot.konkr.saves.cloud.AutosaveBackups
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.StateCopy
import fyi.slot.konkr.saves.cloud.CancelScope
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.CloudRuns
import fyi.slot.konkr.saves.cloud.CloudStates
import fyi.slot.konkr.saves.cloud.CloudStatusHub
import fyi.slot.konkr.saves.cloud.CloudSync
import fyi.slot.konkr.saves.cloud.KeyValueStore
import fyi.slot.konkr.saves.cloud.LocalStateStat
import fyi.slot.konkr.saves.cloud.LocalStates
import fyi.slot.konkr.saves.cloud.StateBackupRule
import fyi.slot.konkr.saves.cloud.StateIndex
import fyi.slot.konkr.saves.cloud.StateLayout
import fyi.slot.konkr.saves.cloud.StateLimits
import fyi.slot.konkr.saves.cloud.StateMarker
import fyi.slot.konkr.saves.cloud.StatePairing
import fyi.slot.konkr.saves.cloud.StateMeta
import fyi.slot.konkr.saves.cloud.StateOffer
import fyi.slot.konkr.saves.cloud.StateReport
import fyi.slot.konkr.saves.cloud.WebDavApi
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import fyi.slot.konkr.saves.cloud.Redact
import fyi.slot.konkr.ui.SlotNotice

/** "Sync save states" (3.0.18): ON by default once cloud sync is set up (Andrew asked for it). */
internal class CloudStatePrefs(private val store: KeyValueStore) {
    var syncStates: Boolean
        get() = store.getBoolean(K_STATES, true)
        set(value) = store.putBoolean(K_STATES, value)

    companion object {
        const val K_STATES = "syncStates"
    }
}

/**
 * The device side of cloud save states: the game's resume state "<stem>.state.auto" in the
 * chosen states folder (SAF), else slot.'s private `States/<Core>/`, read and written as
 * streams; the save it goes with; the local undo backups; the markers read by
 * RetroArchStorage.importBeforeLaunch and written by the native side.
 * Runs on the game loader (through the engine's LocalIo).
 */
internal class AndroidLocalStates(private val context: Context, private val saves: AndroidSaves) : LocalStates {
    private val files: File get() = context.filesDir

    private fun stateName(game: LibraryGame) = StateLayout.fileName(game.saveStem)

    private fun statePath(game: LibraryGame) = "${game.core}/${stateName(game)}"

    /** The SAF states folder, or null for slot.'s private States/. */
    private fun safStore(game: LibraryGame): SafSaveStore? = saves.locator.statesStore(game) as? SafSaveStore

    private fun privateFile(game: LibraryGame) = File(files, "States/${game.core}/${stateName(game)}")

    private fun id(game: LibraryGame) = "${RetroArchStorage.romIdentity(game.uri)}.${RetroArchStorage.coreLower(game.core)}"

    fun cloudMarker(game: LibraryGame) = File(files, "Saves/${id(game)}.cloud-state.once")

    fun resumeFailedMarker(game: LibraryGame) = File(files, "Saves/${id(game)}.resume-failed.once")

    private fun guard(game: LibraryGame, kind: String) = File(files, "Saves/${id(game)}.$kind")

    /** 3.0.20 (J): the rolling 3 local backups of each game's autosave (private, never synced or exported). */
    val autosaves = AutosaveBackups(File(files, "States/_autosave-backups"))

    /** U9: size and mtime of the autosave's picture, or null. */
    private fun pictureStat(game: LibraryGame): kotlin.Pair<Long, Long>? {
        val name = "${statePath(game)}.png"
        val saf = safStore(game)
        if (saf != null) return saf.stat(name)?.takeIf { !it.isDir && it.size > 0 }?.let { it.size to it.mtime }
        val f = File(files, "States/$name")
        return if (f.isFile && f.length() > 0) f.length() to f.lastModified() else null
    }

    /** The autosave's picture ("<stem>.state.auto.png"), copied into [dest]; false when there is none. */
    private fun copyPicture(game: LibraryGame, dest: File): Boolean {
        val name = "${statePath(game)}.png"
        val saf = safStore(game)
        val input = if (saf != null) {
            val uri = saf.documentUri(name) ?: return false
            context.contentResolver.openInputStream(uri)
        } else {
            File(files, "States/$name").takeIf { it.isFile }?.let { FileInputStream(it) }
        } ?: return false
        input.use { copyCapped(it, dest) }
        return true
    }

    /**
     * 3.0.20 (H): the autosave's picture, capped (null: none, unreadable, too big, or U9: older than the state, so
     * it shows another moment).
     */
    override fun picture(game: LibraryGame): ByteArray? {
        try {
            val stateTime = stat(game)?.mtime ?: 0L
            val pic = pictureStat(game) ?: return null
            if (stateTime > 0L && pic.second > 0L && pic.second + 2_000L < stateTime) return null
            val f = File.createTempFile("pic-", ".part", File(files, "SaveCloud/states/tmp").apply { mkdirs() })
            try {
                return if (copyPicture(game, f) && f.length() in 1L..StateLayout.MAX_PICTURE_BYTES.toLong()) f.readBytes() else null
            } finally {
                f.delete()
            }
        } catch (e: Exception) {
            return null
        }
    }

    /**
     * 3.0.20 (H): this device's picture for its CHOOSE A SAVE card: the autosave's, only when that state was made
     * with the save the game has now (the same "not older than the save" rule as an upload). Game loader.
     */
    fun pairedPicture(game: LibraryGame): ByteArray? {
        val st = stat(game) ?: return null
        return if (stateMatchesSave(game, st)) picture(game) else null
    }

    /**
     * 3.0.20 (J): keeps the current autosave in the rolling set before it is replaced (game
     * loader). Cheap when unchanged (size + mtime, then a hash compare). Never throws.
     */
    /** D5: where the autosave came from and whether it is suspect, read NOW (before a launch removes the markers). */
    fun autosaveFlags(game: LibraryGame): kotlin.Pair<String, Boolean> =
        (if (cloudMarker(game).isFile) "cloud" else "local") to
            (resumeFailedMarker(game).isFile || guard(game, "state-stale.once").exists() || guard(game, "skip-resume.once").exists())

    fun keepAutosave(
        game: LibraryGame,
        why: String,
        inLibrary: ((String, String) -> Boolean)? = null,
        /** D5: flags read before the launch touched the markers (null: read them now). */
        flags: kotlin.Pair<String, Boolean>? = null,
    ): AutosaveBackups.Result = try {
        // C4: a state the core refused, or one older than its save, is never the pinned "last good" copy.
        val (origin, suspect) = flags ?: autosaveFlags(game)
        val r = autosaves.backUp(game.core, game.saveStem, origin, why, stat(game), { f -> copyTo(game, f) }, { f -> copyPicture(game, f) },
            restat = { stat(game) }, suspect = suspect, rom = game.filename)
        if (r is AutosaveBackups.Result.Kept) autosaves.enforceLimits(inLibrary = inLibrary)
        r
    } catch (e: Exception) {
        Log.w(TAG, "Autosave backup skipped", e)
        AutosaveBackups.Result.Failed(e.javaClass.simpleName)
    }

    /** 3.0.20 (J): puts backup [entry] back as the autosave (the current one is kept first). Game loader. */
    fun restoreAutosave(game: LibraryGame, entry: AutosaveBackups.Entry) {
        autosaves.restore(entry, { keepAutosave(game, "before-restore") }) { copy ->
            write(game, copy)
            // C5: read it back (SAF included) and compare before it counts as restored.
            val back = File.createTempFile("autosave-verify-", ".part", File(files, "SaveCloud/states/tmp").apply { mkdirs() })
            try {
                if (!copyTo(game, back) || CloudStates.sha256Of(back) != entry.sha) {
                    throw IOException("the restored autosave did not read back the same (the previous one is in the autosave backups)")
                }
            } finally {
                back.delete()
            }
        }
        // This device's own state again: no cloud pairing marker, no "did not load" note.
        cloudMarker(game).delete()
        resumeFailedMarker(game).delete()
    }

    override fun stat(game: LibraryGame): LocalStateStat? {
        val saf = safStore(game)
        if (saf != null) {
            val e = saf.stat(statePath(game)) ?: return null
            return if (e.isDir || e.size <= 0L) null else LocalStateStat(e.size, e.mtime)
        }
        val f = privateFile(game)
        return if (f.isFile && f.length() > 0L) LocalStateStat(f.length(), f.lastModified()) else null
    }

    private fun open(game: LibraryGame): InputStream? {
        val saf = safStore(game)
        if (saf != null) {
            val uri = saf.documentUri(statePath(game)) ?: return null
            return context.contentResolver.openInputStream(uri)
        }
        val f = privateFile(game)
        return if (f.isFile) FileInputStream(f) else null
    }

    override fun copyTo(game: LibraryGame, dest: File): Boolean {
        val input = open(game) ?: return false
        input.use { copyCapped(it, dest) }
        return true
    }

    override fun saveSha(game: LibraryGame): String? {
        val location = saves.locator.location(game) ?: return null
        // Every save file of the core (StatePairing): .srm, plus .nv/.mcr, .flash or .ngf.
        return StatePairing.saveSha(game.core) { ext ->
            val path = location.path("${game.saveStem}.$ext")
            val entry = location.store.stat(path) // IOException: unknown, never paired
            if (entry == null || entry.isDir || entry.size <= 0L) {
                null
            } else {
                location.store.read(path, SaveKinds.MAX_SAVE) ?: throw IOException("$path unreadable")
            }
        }
    }

    override fun stateMatchesSave(game: LibraryGame, state: LocalStateStat): Boolean {
        // The native side's guards: "the auto-state is older than the battery" and friends.
        for (kind in listOf("state-stale.once", "skip-resume.once", "state-export-protected")) {
            if (guard(game, kind).exists()) return false
        }
        val location = saves.locator.location(game) ?: return false
        // The newest of the save files the state pairs with (all of them, not only the .srm).
        var newest = 0L
        for (ext in StatePairing.exts(game.core)) {
            val save = try {
                location.store.stat(location.path("${game.saveStem}.$ext"))
            } catch (e: IOException) {
                return false
            } ?: continue
            if (save.mtime <= 0L) return false
            newest = maxOf(newest, save.mtime)
        }
        if (newest == 0L) return true // no save file at all
        if (state.mtime <= 0L) return false
        // The eject writes the saves, then the state (a few seconds apart through SAF at most).
        return state.mtime + 5_000L >= newest
    }

    override fun install(game: LibraryGame, src: File, sha: String, save: String) {
        // 1. Only a state the import can read: an rzip/RASTATE container with a MEM and END block.
        if (src.length() !in 1L..StateLimits.MAX_STATE_BYTES) throw IOException("bad state size")
        try {
            RetroArchCompression.requireSupportedContainer(src.readBytes())
        } catch (e: IllegalArgumentException) {
            throw IOException("not a usable state: ${e.message}")
        } catch (e: IllegalStateException) {
            throw IOException("not a usable state: ${e.message}")
        }
        // 2. Undo: keep this device's current state first; without that copy nothing is replaced.
        keepAutosave(game, "before-cloud") // J: also in the rolling autosave set (best effort)
        val backup = StateBackupRule.backUpOrAbort(stat(game)) { backUpCurrent(game, "before-cloud") }
        // 3. Write, then read back and compare.
        try {
            write(game, src)
            val back = File.createTempFile("state-verify-", ".part", File(files, "SaveCloud/states/tmp").apply { mkdirs() })
            try {
                if (!copyTo(game, back) || CloudStates.sha256Of(back) != sha) throw IOException("the state did not read back the same")
            } finally {
                back.delete()
            }
        } catch (e: IOException) {
            if (backup != null) {
                try {
                    write(game, backup)
                } catch (again: IOException) {
                    Log.w(TAG, "Previous state not put back; it is kept in ${backup.path}", again)
                }
            }
            throw e
        }
        // 4. Tell the next launch this state came with that save, and lift "state older than save".
        RetroArchStorage.stage(cloudMarker(game), StateMarker.content(sha, save))
        guard(game, "state-stale.once").delete()
        resumeFailedMarker(game).delete()
        recordUndo(game, backup)
    }

    private fun write(game: LibraryGame, src: File) {
        val saf = safStore(game)
        if (saf != null) {
            val path = statePath(game)
            if (saf.stat(path) == null) saf.write(path, ByteArray(0), createOnly = true)
            val uri = saf.documentUri(path) ?: throw IOException("cannot open $path")
            val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("cannot write $path")
            out.use { o -> FileInputStream(src).use { copy(it, o) } }
            return
        }
        val f = privateFile(game)
        f.parentFile?.mkdirs()
        val part = File(f.parentFile, f.name + ".partial")
        try {
            FileOutputStream(part).use { o ->
                FileInputStream(src).use { copy(it, o) }
                o.fd.sync()
            }
            if (!part.renameTo(f)) throw IOException("cannot replace ${f.name}")
        } finally {
            part.delete()
        }
    }

    // --- undo ----------------------------------------------------------------------------------

    private fun backupDir(game: LibraryGame) = File(files, "SaveCloud/states/replaced/${game.core}")

    /**
     * Copies the current state into the backups (the newest [StateLimits.KEEP_LOCAL_BACKUPS] stay).
     * Null (or an IOException) when no copy was made: callers go through [StateBackupRule].
     */
    private fun backUpCurrent(game: LibraryGame, why: String): File? {
        if (stat(game) == null) return null
        val dir = backupDir(game).apply { mkdirs() }
        if (!dir.isDirectory) return null
        val f = File(dir, "${game.saveStem}.${System.currentTimeMillis()}-$why.${StateLayout.EXT}")
        val copied = try {
            copyTo(game, f)
        } catch (e: IOException) {
            f.delete()
            throw e
        }
        if (!copied || f.length() <= 0L) {
            f.delete()
            return null
        }
        val mine = dir.listFiles()?.filter { it.name.startsWith("${game.saveStem}.") && it.name.endsWith(".${StateLayout.EXT}") }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
        mine.drop(StateLimits.KEEP_LOCAL_BACKUPS).forEach { it.delete() }
        return f
    }

    private val undoFile: File get() = File(files, "SaveCloud/states/undo.tsv")

    /** The last cloud state put in place: game uri, core, stem, title and this device's previous state. */
    private fun recordUndo(game: LibraryGame, backup: File?) {
        try {
            if (backup == null) {
                undoFile.delete()
                return
            }
            val line = listOf(game.uri, game.filename, game.romExt, game.platform, game.core, game.saveStem, backup.path)
            if (line.any { p -> p.any { it == '\t' || it == '\n' } }) return
            undoFile.parentFile?.mkdirs()
            undoFile.writeText(line.joinToString("\t"))
        } catch (e: IOException) {
            Log.w(TAG, "Undo record not kept", e)
        }
    }

    /** The game whose last cloud state can be undone, with this device's previous state, or null. */
    fun undoable(): Pair<LibraryGame, File>? = try {
        val p = undoFile.takeIf { it.isFile }?.readText()?.split('\t')
        if (p == null || p.size != 7) null else {
            val backup = File(p[6])
            if (!backup.isFile) null else LibraryGame(p[0], p[1], p[2], p[3], p[4], p[5]) to backup
        }
    } catch (e: IOException) {
        null
    }

    /**
     * Puts this device's previous resume state back (the cloud one is kept as a backup in turn).
     * The marker is not written: the next launch treats it as this device's own state again,
     * and the cloud state that was undone is not taken again automatically (declined).
     */
    fun undo(game: LibraryGame, backup: File) {
        val copy = File.createTempFile("state-undo-", ".part", File(files, "SaveCloud/states/tmp").apply { mkdirs() })
        try {
            backup.inputStream().use { input -> copyCapped(input, copy) }
            keepAutosave(game, "before-undo") // J
            StateBackupRule.backUpOrAbort(stat(game)) { backUpCurrent(game, "undone-cloud") }
            write(game, copy)
            cloudMarker(game).delete()
            resumeFailedMarker(game).delete()
            undoFile.delete()
        } finally {
            copy.delete()
        }
    }

    private fun copyCapped(input: InputStream, dest: File) {
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > StateLimits.MAX_STATE_BYTES) throw IOException("state over the size cap")
                out.write(buf, 0, n)
            }
        }
    }

    private fun copy(input: InputStream, out: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        out.flush()
    }

    companion object {
        private const val TAG = "SlotCloud"
    }
}

/**
 * Cloud save states on Android (3.0.18). Owned by [CloudUi] (`cloudUi.states`); MainActivity
 * calls [beforeLaunch] right after `cloudUi.beforeLaunch` and [onGameExited] right after
 * `cloudUi.onGameExited` (with the payload's `"state"` flag). CloudUi calls [afterSavesSync]
 * when a save sync finished, [firstSyncPlanText] for the first-sync plan, and the option rows.
 *
 * Threads: transfers run on their own executor ([net]), separate from the saves' network
 * thread, so a big state never holds up a save upload. Local file work runs on the game loader.
 *
 * MANUAL sync mode hook: [manualMode]. Every automatic entry (eject, launch, after a library
 * scan) passes `automatic = true` and does nothing in MANUAL mode; SYNC NOW passes false.
 */
internal class CloudStatesUi(
    private val activity: Activity,
    private val gameLoader: Executor,
    private val uiHandler: Handler,
    private val isPlaying: () -> Boolean,
    private val saveUi: SaveUi,
    private val prefs: CloudPrefs,
    private val statePrefs: CloudStatePrefs,
    /** The saves engine's server client and engine for the current account, or null. */
    private val backend: (anyMode: Boolean) -> Pair<WebDavApi, CloudSync>?,
    /** True in the MANUAL sync mode (the other 3.0.18 change wires its setting here). */
    private val manualMode: () -> Boolean = { false },
) {
    private val saves: AndroidSaves get() = saveUi.saves

    private val net: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-cloud-states").apply { priority = Thread.MIN_PRIORITY }
    }

    private val localIo = ExecutorLocalIo(gameLoader)
    private val local: AndroidLocalStates by lazy { AndroidLocalStates(activity, saves) }
    private val localManual: AndroidLocalManualStates by lazy { AndroidLocalManualStates(activity, saves) }

    private var engine: Pair<WebDavApi, CloudStates>? = null

    /** Games whose launch used a cloud state: checked for the native "did not load" note. */
    private val watching = HashSet<String>()

    init {
        try {
            gameLoader.execute { localIo.markCurrentThread() }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud states: no game loader yet", e)
        }
    }

    val enabled: Boolean get() = prefs.configured && statePrefs.syncStates

    /** 3.0.20: SYNC THIS GAME / CLOUD COPIES runs in progress: they work in every Sync Mode once a server is set. */
    private val handRuns = java.util.concurrent.atomic.AtomicInteger(0)

    private val serverSet: Boolean get() = prefs.url.isNotEmpty() && prefs.user.isNotEmpty()

    @Synchronized
    private fun engine(anyMode: Boolean = false): CloudStates? {
        if (!enabled && !(anyMode && serverSet)) return null
        val (dav, sync) = backend(anyMode) ?: return null
        engine?.let { if (it.first === dav) return it.second }
        val work = File(activity.filesDir, "SaveCloud/states").apply { mkdirs() }
        val states = CloudStates(
            dav,
            StateIndex(File(work, "index.tsv"), StateIndex.accountKey(prefs.url, prefs.user)),
            local,
            localIo,
            work,
            deviceName = { prefs.deviceName },
            appVersion = appVersion(),
            isPlaying = isPlaying,
            enabled = { enabled || (handRuns.get() > 0 && serverSet && statePrefs.syncStates) },
            manualMode = manualMode,
            savesFirstSync = { sync.isFirstSync() },
            log = { Log.i(TAG, it) },
            isPaused = { core, stem -> prefs.isPaused(core, stem) },
            clockSkewed = { sync.clockSkewed() },
            clockSkewMs = { sync.clockSkewMs },
            manualLocal = localManual,
            // 3.0.20 (E): the eject state waits for its save's exit push and is held while the save is not clean.
            saveHold = { g -> sync.stateHold(g) },
        )
        engine = dav to states
        return states
    }

    /**
     * Clean Up Save Names gave [game] the plain name [stem]: forget what the states engine knew about that key
     * (it may be an old life of the same name) so the next sync asks instead of overwriting. Uses the running
     * engine's index when there is one, else the file directly (no engine is writing then).
     */
    fun forgetKey(core: String, stem: String) {
        try {
            val running = engine()
            if (running != null) {
                running.forget(core, stem)
            } else if (prefs.configured) {
                val work = File(activity.filesDir, "SaveCloud/states")
                if (work.isDirectory) StateIndex(File(work, "index.tsv"), StateIndex.accountKey(prefs.url, prefs.user)).forget(core, stem)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud states: could not flag $core/$stem after a rename", e)
        }
    }

    private fun appVersion(): String = try {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
    } catch (e: Exception) {
        ""
    }

    private fun sharedGba(game: LibraryGame): Boolean = LaunchRestore.skipForSharedGba(
        game.romExt,
        activity.getSharedPreferences(AndroidSaves.PREFS, Context.MODE_PRIVATE).getBoolean("share_gba_saves", false),
    )

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) block() else uiHandler.post { block() }
    }

    /** A failure's words for a notice: no credentials and no server address. */
    private fun failureText(e: Exception): String = CloudNotices.reason(
        Redact.apply(e.message ?: e.javaClass.simpleName, prefs.secrets()), CloudUiText.hostOf(prefs.url),
    )

    private fun toast(text: String) = ui {
        if (!activity.isDestroyed && !activity.isFinishing) {
            SlotNotice.show(text)
        }
    }

    /** Runs [block] on [net]; false when it could not be queued. */
    private fun background(what: String, budgetMs: Long? = null, block: () -> Unit): Boolean = try {
        net.execute(CloudRuns.control.queued {
            try {
                CloudRuns.control.run(budgetMs ?: prefs.syncTimeoutMs) { block() }
            } catch (e: Exception) {
                Log.w(TAG, "Cloud states: $what failed", e)
            }
        })
        true
    } catch (e: Exception) {
        Log.w(TAG, "Cloud states: $what not started", e)
        false
    }

    /** A state transfer as part of the status bar's cloud icon: SYNCING while it runs, ERROR (cross) on errors; a failure that was only unreachability keeps UNREACHABLE. */
    private fun tracked(block: () -> StateReport): StateReport =
        CloudStatusHub.machine.trackedPart({ it.errors.isNotEmpty() }, { it.notRun != null }, block)

    // --- hooks ---------------------------------------------------------------------------------

    /**
     * After a save sync finished (CloudUi, network thread): the states of every game, in the
     * background. In MANUAL mode only SYNC NOW ([interactive]) moves states; in OFF nothing does
     * ([enabled] needs a configured mode). [onDone] gets the report (null when nothing ran) and
     * then owns the toast: SYNC NOW uses it to give one report for saves and states.
     */
    fun afterSavesSync(library: LibraryIndex, interactive: Boolean, onDone: ((StateReport?) -> Unit)? = null) {
        if (!enabled || (!interactive && manualMode())) {
            onDone?.invoke(null)
            return
        }
        // One time budget per sync: the states get what the saves part left of the cap (a run that was stopped
        // never gets here: CloudUi.syncAll skips the states then), not a second full cap.
        val budget = CancelScope.current()?.remainingMs()
        if (budget != null && budget < 1_000L) {
            toast(CloudNotices.problem("States not synced: time cap reached", "Press Sync Now to continue"))
            onDone?.invoke(null)
            return
        }
        val queued = background("sync", budget) {
            var report: StateReport? = null
            try {
                val e = engine() ?: return@background
                // The library as it is when this runs (a Clean Up may have renamed stems while it waited).
                val current = try { localIo.call { saves.library() } } catch (x: Exception) { null } ?: return@background // never sync under a stale stem
                report = tracked { e.syncAll(current, automatic = !interactive) }
                report?.let { noteAsked(it) }
                reportDone(report, interactive, toast = onDone == null)
            } finally {
                onDone?.invoke(report?.takeIf { it.notRun == null })
            }
        }
        if (!queued) onDone?.invoke(null)
    }

    /** The first-sync plan's extra sentence (network thread; blocking, one listing per core). */
    fun firstSyncPlanText(library: LibraryIndex): String = try {
        engine()?.plan(library)?.message().orEmpty()
    } catch (e: Exception) {
        ""
    }

    /** After an eject (game loader): upload the state that eject wrote, in the background. */
    fun onGameExited(rawUri: String, coreKey: String, stateWritten: Boolean) {
        try {
            localIo.markCurrentThread()
            val game = saves.gameForExit(rawUri, coreKey)
            if (game != null) checkResumeFailed(game, exited = true)
            if (!enabled || game == null || sharedGba(game)) return
            background("upload after eject") {
                val e = engine() ?: return@background
                if (manualMode()) return@background // MANUAL: states move only on SYNC NOW
                val current = try { localIo.call { saves.refreshed(game) } } catch (x: Exception) { null } ?: return@background // gone or unreadable: skip, never push under a stale stem
                val report = tracked { e.pushAfterExit(current, stateWritten, automatic = true) }
                noteAsked(report)
                if (report.errors.isNotEmpty()) Log.w(TAG, "Cloud state of ${game.title}: ${report.errors}")
                if (!report.isEmpty) prefs.lastStatus = prefs.lastStatus.substringBefore(" | ") + " | " + report.summary()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud state upload after eject skipped", e)
        }
    }

    /**
     * Right after `cloudUi.beforeLaunch` (game loader). [cloudCheckStartedMs] is when the save
     * check started (SystemClock.elapsedRealtime): the state check gets what is left of the
     * same 2 s, and only with "Wait for cloud check" on does it use the network at all (a stat
     * and the sidecar). A newer cloud state is OFFERED ("USE CLOUD STATE"); taking it downloads
     * it now, which the player chose. Without the wait, a background look downloads a newer one
     * for the next launch. Never throws.
     */
    fun beforeLaunch(
        rawUri: String,
        romName: String,
        romExt: String,
        coreFolder: String,
        saveStem: String,
        shareGbaSaves: Boolean,
        cloudCheckStartedMs: Long,
    ) {
        try {
            localIo.markCurrentThread()
            val game = saves.gameForLaunch(rawUri, romName, romExt, coreFolder, saveStem) ?: return
            // D5: the autosave's origin and "suspect" flags are read before this launch removes or uses up the markers.
            val autosaveFlags = try { local.autosaveFlags(game) } catch (e: Exception) { "local" to true }
            local.resumeFailedMarker(game).delete() // only this launch's note counts
            // 3.0.20 (J): this session's eject will replace the autosave: keep it first. Queued on the
            // game loader so it runs right after the launch, never in its way (with or without cloud).
            try {
                gameLoader.execute {
                    // D3: only a complete, non-empty library list may make a set "missing".
                    val present = try {
                        saves.library().games.map { it.core to it.saveStem }.toSet().takeIf { it.isNotEmpty() }
                    } catch (e: Exception) {
                        null
                    }
                    val r = local.keepAutosave(game, "launch", present?.let { p -> { c: String, s: String -> (c to s) in p } }, autosaveFlags)
                    if (r is AutosaveBackups.Result.Failed) Log.w(TAG, "Autosave backup of ${game.title}: ${r.message}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Autosave backup not queued", e)
            }
            if (enabled && !LaunchRestore.skipForSharedGba(romExt, shareGbaSaves)) {
                val e = engine()
                if (e != null) {
                    val spent = android.os.SystemClock.elapsedRealtime() - cloudCheckStartedMs
                    // 3.0.20 (G): what is left of the same LAUNCH CHECK BUDGET (2 s by default).
                    val leftMs = (prefs.launchBudgetMs - spent).coerceAtLeast(0L)
                    val offer = e.launchCheck(game, network = prefs.waitBeforeLaunch && leftMs > 0,
                        deadlineNanos = System.nanoTime() + leftMs * 1_000_000L)
                    if (offer != null) askOffer(e, offer)
                    if (!prefs.waitBeforeLaunch) background("look for a newer state") { e.prefetch(game) }
                }
            }
            if (local.cloudMarker(game).isFile) watch(game)
        } catch (error: Exception) {
            Log.w(TAG, "Cloud state check before launch skipped", error)
        }
    }

    private fun askOffer(e: CloudStates, offer: StateOffer) {
        val m = offer.meta
        val from = if (m.device.isNotEmpty()) " from ${m.device}" else ""
        val take = askBlocking(
            "NEWER SAVE STATE",
            "The cloud has a newer save state$from for ${offer.game.title} (${CloudUiText.sizeText(m.size)}), " +
                "taken with the save this device has. Resume from it? This device's state is kept and can be put back.",
            "USE CLOUD STATE",
            "KEEP THIS DEVICE'S",
        )
        if (!take) {
            e.declineOffer(offer)
            return
        }
        if (!offer.downloaded) toast("Downloading the save state...")
        if (e.acceptOffer(offer)) toast(CloudNotices.news("Resuming from the cloud state"))
        else toast(CloudNotices.problem("Couldn't get the cloud state", "Starting as usual"))
    }

    /** A launch that used a cloud state: look for the native "did not load" note a few seconds in. */
    private fun watch(game: LibraryGame) {
        synchronized(watching) { watching.add(game.uri) }
        for (delay in longArrayOf(4_000L, 10_000L)) {
            uiHandler.postDelayed({
                try {
                    gameLoader.execute { checkResumeFailed(game, exited = false) }
                } catch (e: Exception) {
                    Log.w(TAG, "Cloud state load check skipped", e)
                }
            }, delay)
        }
    }

    /**
     * The native side could not load the cloud state (another core build, a damaged file): the
     * game started from its save, which nothing touched. During play the player is told; at the
     * eject slot. offers to put this device's previous state back (doing it during play would be
     * pointless: the eject writes a new state). The UNDO row on the options page does the same.
     */
    private fun checkResumeFailed(game: LibraryGame, exited: Boolean) {
        val watched = synchronized(watching) { game.uri in watching }
        val note = local.resumeFailedMarker(game)
        if (watched && note.isFile) {
            note.delete()
            synchronized(watching) { watching.remove(game.uri) }
            Log.w(TAG, "Cloud state of ${game.title} did not load on this device")
            pendingUndo = game.uri
            if (!exited) {
                toast(CloudNotices.problem("Cloud state didn't load", "Started from the save. Eject to undo"))
            }
        }
        if (exited) {
            synchronized(watching) { watching.remove(game.uri) }
            if (pendingUndo == game.uri) {
                pendingUndo = null
                offerUndo(game)
            }
        }
    }

    @Volatile private var pendingUndo: String? = null

    /** Called by [onGameExited] through [checkResumeFailed], or after it for a pending note. */
    private fun offerUndo(game: LibraryGame) {
        val (undoGame, backup) = local.undoable()?.takeIf { it.first.uri == game.uri } ?: return
        ui {
            try {
                val d = SlotModalDialog(activity, "PUT BACK THE PREVIOUS STATE?",
                    "The cloud save state for ${game.title} didn't load on this device, so the game started " +
                        "from its save. Put this device's previous save state back? The next launch then " +
                        "resumes from that older moment; the state you just made is kept as a backup.")
                d.addButton("PUT IT BACK") {
                    d.dismiss()
                    gameLoader.execute { undo(undoGame, backup) }
                }
                d.addButton("NOT NOW") { d.dismiss() }
                d.show()
            } catch (e: Exception) {
                Log.w(TAG, "Cannot ask about the previous state", e)
            }
        }
    }

    // --- Cloud Saves page rows --------------------------------------------------------------------

    fun toggleLabel(): String = CloudUiText.toggle("SYNC SAVE STATES", statePrefs.syncStates)

    fun toggle(): String {
        statePrefs.syncStates = !statePrefs.syncStates
        return toggleLabel()
    }

    /** "UNDO CLOUD STATE (<game>)" when there is one to undo (call on the game loader). */
    fun undoLabel(): String? = local.undoable()?.let { "UNDO CLOUD STATE (${it.first.title})" }

    /** One tap: put this device's previous state back for the last cloud state taken. */
    fun undoLast() {
        gameLoader.execute {
            val (game, backup) = local.undoable() ?: run {
                toast(CloudNotices.flash("No cloud state to undo"))
                return@execute
            }
            undo(game, backup)
        }
    }

    private fun undo(game: LibraryGame, backup: File) {
        if (isPlaying()) {
            toast(CloudNotices.ejectFirst())
            return
        }
        try {
            localIo.markCurrentThread()
            local.undo(game, backup)
            // Not taken again by itself: the cloud state stays on the server for the other devices.
            engine()?.let { e -> background("forget the undone state") { e.forgetUndone(game) } }
            toast(CloudNotices.news("Previous state is back", CloudNotices.fit(game.title)))
        } catch (e: Exception) {
            Log.w(TAG, "Cloud state undo failed", e)
            toast(CloudNotices.problem("Couldn't put the state back", failureText(e)))
        }
    }

    // --- 3.0.20: SYNC THIS GAME and CLOUD COPIES -------------------------------------------------

    /**
     * SYNC THIS GAME, the save-states part (after the saves part, on this executor, within what is left of the same
     * cap). Works in every Sync Mode; [ignorePause] when the player confirmed it for a paused game. [onDone] gets
     * the report (null when nothing ran).
     */
    fun syncThisGame(game: LibraryGame, ignorePause: Boolean, budgetMs: Long?, onDone: (StateReport?) -> Unit) {
        if (!statePrefs.syncStates) {
            onDone(null)
            return
        }
        val queued = background("sync this game", budgetMs) {
            var report: StateReport? = null
            handRuns.incrementAndGet()
            try {
                val e = engine(anyMode = true) ?: return@background
                val current = try { localIo.call { saves.refreshed(game) } } catch (x: Exception) { null } ?: return@background
                report = tracked { e.syncAll(LibraryIndex(listOf(current)), automatic = false, ignorePause = ignorePause) }
            } finally {
                handRuns.decrementAndGet()
                onDone(report?.takeIf { it.notRun == null })
            }
        }
        if (!queued) onDone(null)
    }

    // --- 3.0.20 (S-ASK) eject-state questions ---------------------------------------------------

    /**
     * M5: how many eject-state questions can be answered now: exactly what [stateQuestions] lists (none while Sync
     * save states is off). Any thread (the library is read on the game loader).
     */
    fun questionCount(): Int = try {
        if (!statePrefs.syncStates) 0 else localIo.call { stateQuestions().size }
    } catch (e: Exception) {
        0
    }

    /**
     * The open questions with their library games (game loader). M5: a question of a game that is no longer in a
     * (non-empty) library is closed (the next sync asks again if it still applies); none while states sync is off.
     */
    fun stateQuestions(): List<kotlin.Pair<LibraryGame, StateIndex.Question>> {
        if (!statePrefs.syncStates) return emptyList()
        val e = engine(anyMode = true) ?: return emptyList()
        val r = fyi.slot.konkr.saves.cloud.StateQuestionFilter.filter(e.questions(), saves.library().games, statePrefs.syncStates)
        for (q in r.toClose) e.closeQuestion(q.core, q.stem)
        return r.listed
    }

    /** The player's answer (network thread, inside a run). */
    fun resolveStateQuestion(game: LibraryGame, q: StateIndex.Question, keepCloud: Boolean): CloudStates.StateResolve {
        handRuns.incrementAndGet()
        try {
            val e = engine(anyMode = true) ?: return CloudStates.StateResolve.Failed("cloud save states are off")
            return e.resolveQuestion(game, q, keepCloud)
        } finally {
            handRuns.decrementAndGet()
        }
    }

    /** S-ASK: a background exit push that ended in a question says so once. */
    private fun noteAsked(report: StateReport) {
        if (report.asked.isNotEmpty()) toast(CloudUiText.stateAskedToast(report.asked.first()))
        // the status bar's count: save questions plus open state questions
        try {
            val sync = backend(true)?.second ?: return
            CloudStatusHub.machine.setPending(sync.pendingConflicts().size + questionCount())
        } catch (e: Exception) {
            // the count catches up at the next sync
        }
    }

    /** CLOUD COPIES: the game's states on the server (network thread; read only). */
    fun listStateCopies(game: LibraryGame): List<StateCopy> = try {
        (engine(anyMode = true)?.listStateCopies(game) as? DavOk)?.value.orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    /** CLOUD COPIES: a listed state into a manual slot (network thread). The slot, or why not. */
    fun pullStateCopy(game: LibraryGame, copy: StateCopy, allowUnknownRom: Boolean = false): Pair<String?, String?> {
        handRuns.incrementAndGet()
        try {
            val e = engine(anyMode = true) ?: return null to "cloud save states are off (OPTIONS > SYNC SAVE STATES)"
            return e.pullStateCopy(game, copy, allowUnknownRom)
        } catch (x: Exception) {
            return null to x.javaClass.simpleName
        } finally {
            handRuns.decrementAndGet()
        }
    }

    /** CLOUD COPIES: a state's picture (network thread, best effort). */
    fun statePicture(path: String): ByteArray? = try {
        engine(anyMode = true)?.statePicture(path)
    } catch (e: Exception) {
        null
    }

    // --- 3.0.20 (H): pictures for the CHOOSE A SAVE cards ------------------------------------------

    /** This device's paired autosave picture (runs on the game loader; null when none). Never throws. */
    fun devicePicture(game: LibraryGame): ByteArray? = try {
        localIo.call { local.pairedPicture(game) }
    } catch (e: Exception) {
        null
    }

    /** The cloud copy's uploader and picture (network; short limits). Works whenever a server is set. */
    fun cloudCopyInfo(game: LibraryGame, remoteSaveSha: String?): CloudStates.CopyInfo =
        try {
            engine(anyMode = true)?.cloudCopyInfo(game, remoteSaveSha) ?: CloudStates.CopyInfo(null, null)
        } catch (e: Exception) {
            CloudStates.CopyInfo(null, null)
        }

    // --- 3.0.20 (J): RESTORE AUTOSAVE ------------------------------------------------------------

    /** C6: Clean Up renamed [from] to [to] in these core folders: the autosave backups follow (game loader). */
    fun renameAutosaves(cores: List<String>, from: String, to: String) {
        for (core in cores) try {
            local.autosaves.rename(core, from, to)
        } catch (e: Exception) {
            Log.w(TAG, "Autosave backups not renamed", e)
        }
    }

    /** How many autosave backups [game] has (game loader). */
    fun autosaveCount(game: LibraryGame): Int = try {
        local.autosaves.list(game.core, game.saveStem).size
    } catch (e: Exception) {
        0
    }

    /** RESTORE AUTOSAVE from the game's Save Backups menu (UI thread). [back] reopens that menu. */
    fun openAutosaves(game: LibraryGame, playing: Boolean, back: () -> Unit) {
        gameLoader.execute {
            val list = try {
                local.autosaves.list(game.core, game.saveStem)
            } catch (e: Exception) {
                emptyList()
            }
            ui { autosavesPage(game, playing, list, back) }
        }
    }

    private fun autosaveTime(ms: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(ms))

    /** A one-screen list: one row per backup, newest first. B or BACK returns to Save Backups. */
    private fun autosavesPage(game: LibraryGame, playing: Boolean, list: List<AutosaveBackups.Entry>, back: () -> Unit) {
        if (activity.isDestroyed || activity.isFinishing) return
        var moving = false
        val d = SlotModalDialog(activity, "RESTORE AUTOSAVE",
            CloudUiText.autosaveHelp(game.title, list.size, playing)) { if (!moving) back() }
        for (e in list) {
            d.addButton(CloudUiText.autosaveRow(autosaveTime(e.madeMs), e.origin, e.why, e.size, e.picture != null)) {
                moving = true
                d.dismiss()
                if (playing || isPlaying()) {
                    toast(CloudNotices.ejectFirst())
                    back()
                } else {
                    confirmAutosave(game, e, back)
                }
            }
        }
        d.addButton("BACK") {
            moving = true
            d.dismiss()
            back()
        }
        try {
            d.show()
        } catch (x: Exception) {
            Log.e(TAG, "Cannot open RESTORE AUTOSAVE", x)
            back()
        }
    }

    private fun confirmAutosave(game: LibraryGame, e: AutosaveBackups.Entry, back: () -> Unit) {
        var moving = false
        val d = SlotModalDialog(activity, "RESTORE AUTOSAVE",
            CloudUiText.autosaveWarning(e.core, e.rom, game.core, fyi.slot.konkr.saves.sha256Hex(game.filename.toByteArray(Charsets.UTF_8)), e.suspect) +
                "Put back the ${e.origin} autosave of ${autosaveTime(e.madeMs)} as ${game.title}'s resume state? " +
                "The current one is kept as a backup first.", messageLines = 8) { if (!moving) back() }
        d.addButton("RESTORE") {
            moving = true
            d.dismiss()
            gameLoader.execute {
                try {
                    if (isPlaying()) throw java.io.IOException("a game is running")
                    localIo.markCurrentThread()
                    local.restoreAutosave(game, e)
                    toast(CloudNotices.news(
                        "Autosave restored", CloudNotices.fit(game.title, suffix = ", ${autosaveTime(e.madeMs)}")))
                } catch (x: Exception) {
                    Log.w(TAG, "Restore autosave failed", x)
                    toast(CloudNotices.problem("Couldn't restore the autosave", failureText(x)))
                }
                ui { back() }
            }
        }
        d.addButton("CANCEL") {
            moving = true
            d.dismiss()
            back()
        }
        try {
            d.show()
        } catch (x: Exception) {
            back()
        }
    }

    // --- plumbing ------------------------------------------------------------------------------

    private fun reportDone(report: StateReport, interactive: Boolean, toast: Boolean = true) {
        Log.i(TAG, "Cloud states: ${report.summary()} skipped=${report.skipped} errors=${report.errors}")
        if (report.notRun != null) {
            if (interactive && enabled) Log.i(TAG, "Cloud states not synced: ${report.notRun}")
            return
        }
        prefs.lastStatus = prefs.lastStatus.substringBefore(" | ") + " | " + report.summary()
        if (!toast) return
        if (interactive || report.pulled.isNotEmpty() || report.errors.isNotEmpty()) {
            if (!report.isEmpty || interactive) toast(CloudNotices.statesSummary(report))
        }
    }

    private fun askBlocking(title: String, message: String, yes: String, no: String): Boolean {
        val ready = CountDownLatch(1)
        val answer = AtomicBoolean(false)
        var shown: SlotModalDialog? = null
        ui {
            if (activity.isDestroyed || activity.isFinishing) {
                ready.countDown()
            } else {
                try {
                    val d = SlotModalDialog(activity, title, message) { ready.countDown() }
                    d.addButton(yes) {
                        answer.set(true)
                        d.dismiss()
                        ready.countDown()
                    }
                    d.addButton(no) {
                        d.dismiss()
                        ready.countDown()
                    }
                    shown = d
                    d.show()
                } catch (e: Exception) {
                    Log.e(TAG, "Cannot open a cloud states question", e)
                    ready.countDown()
                }
            }
        }
        val answered = try {
            ready.await(120L, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!answered) ui {
            try {
                shown?.dismiss()
            } catch (e: Exception) {
            }
        }
        return answered && answer.get()
    }

    companion object {
        private const val TAG = "SlotCloud"
    }
}
