package fyi.slot.konkr.saves.cloud.android

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.Settings
import fyi.slot.konkr.DiscGroups
import fyi.slot.konkr.PrivateId
import fyi.slot.konkr.RetroArchCompression
import fyi.slot.konkr.RetroArchStorage
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.Systems
import fyi.slot.konkr.saves.LaunchRestore
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.android.AndroidSaves
import fyi.slot.konkr.saves.android.SafSaveStore
import fyi.slot.konkr.saves.android.SaveUi
import fyi.slot.konkr.saves.cloud.AutosaveBackups
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DeviceTag
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.StateCopy
import fyi.slot.konkr.saves.cloud.CancelScope
import fyi.slot.konkr.saves.cloud.CancelToken
import fyi.slot.konkr.saves.cloud.CloudPages
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.CloudRuns
import fyi.slot.konkr.saves.cloud.CloudStates
import fyi.slot.konkr.saves.cloud.CloudStatusHub
import fyi.slot.konkr.saves.cloud.CloudSync
import fyi.slot.konkr.saves.cloud.KeyValueStore
import fyi.slot.konkr.saves.cloud.LocalStateStat
import fyi.slot.konkr.saves.cloud.LocalStates
import fyi.slot.konkr.saves.cloud.ManualSlotPick
import fyi.slot.konkr.saves.cloud.NotCheckedWhy
import fyi.slot.konkr.saves.cloud.SlotChoice
import fyi.slot.konkr.saves.cloud.SlotQuestion
import fyi.slot.konkr.saves.cloud.SlotQuestionList
import fyi.slot.konkr.saves.cloud.SlotTable
import fyi.slot.konkr.saves.cloud.SlotTarget
import fyi.slot.konkr.saves.cloud.StateBackupRule
import fyi.slot.konkr.saves.cloud.StateId
import fyi.slot.konkr.saves.cloud.StateIndex
import fyi.slot.konkr.saves.cloud.StateLaunch
import fyi.slot.konkr.saves.cloud.StateLeft
import fyi.slot.konkr.saves.cloud.StateMeta
import fyi.slot.konkr.saves.cloud.StateLayout
import fyi.slot.konkr.saves.cloud.StateLimits
import fyi.slot.konkr.saves.cloud.StateMarker
import fyi.slot.konkr.saves.cloud.StatePairing
import fyi.slot.konkr.saves.cloud.StateNeed
import fyi.slot.konkr.saves.cloud.StateOffer
import fyi.slot.konkr.saves.cloud.StateOwed
import fyi.slot.konkr.saves.cloud.StateReplace
import fyi.slot.konkr.saves.cloud.StateReport
import fyi.slot.konkr.saves.cloud.StateSides
import fyi.slot.konkr.saves.cloud.StateTake
import fyi.slot.konkr.saves.cloud.SyncTiming
import fyi.slot.konkr.saves.cloud.WebDavApi
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import fyi.slot.konkr.saves.cloud.Redact
import fyi.slot.konkr.sync.SyncActivity
import fyi.slot.konkr.sync.SyncWork
import fyi.slot.konkr.ui.SlotAsk
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotPageHost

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
internal class AndroidLocalStates(
    private val context: Context,
    private val saves: AndroidSaves,
    /** ST8: the ROM's identity when it is known already ([AndroidLocalManualStates.knownRomIdentity]). */
    private val romIdentity: (LibraryGame) -> String? = { null },
) : LocalStates {
    private val files: File get() = context.filesDir

    private fun stateName(game: LibraryGame) = StateLayout.fileName(game.saveStem)

    private fun statePath(game: LibraryGame) = "${game.core}/${stateName(game)}"

    /** The SAF states folder, or null for slot.'s private States/. */
    private fun safStore(game: LibraryGame): SafSaveStore? = saves.locator.statesStore(game) as? SafSaveStore

    private fun privateFile(game: LibraryGame) = File(files, "States/${game.core}/${stateName(game)}")

    private fun id(game: LibraryGame) = "${PrivateId.of(game.core, game.saveStem)}.${RetroArchStorage.coreLower(game.core)}"

    /** A replacement of this game's state that was cut off and is not ended yet. */
    fun replaceOpen(game: LibraryGame): Boolean = replacing.isOpen(id(game))

    fun cloudMarker(game: LibraryGame) = File(files, "Saves/${id(game)}.cloud-state.once")

    fun resumeFailedMarker(game: LibraryGame) = File(files, "Saves/${id(game)}.resume-failed.once")

    private fun guard(game: LibraryGame, kind: String) = File(files, "Saves/${id(game)}.$kind")

    // --- ST8: the disc in the drive ------------------------------------------------------------------

    /** Where the native side remembers the disc of a multi-disc game: its number from 0, as text. */
    private fun discFile(game: LibraryGame) = File(files, "Saves/${PrivateId.of(game.core, game.saveStem)}.disc")

    /** The disc [game] is on, from 0; null for a game of one disc. */
    override fun disc(game: LibraryGame): Int? {
        if (!Systems.isDisc(game.romExt) || (DiscGroups.discsOf(files, game.uri)?.discs?.size ?: 0) < 2) return null
        return try {
            discFile(game).takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
        } catch (e: IOException) {
            0
        }
    }

    override fun setDisc(game: LibraryGame, disc: Int) {
        val count = DiscGroups.discsOf(files, game.uri)?.discs?.size ?: return
        if (disc !in 0 until count) return
        val from = disc(game)
        RetroArchStorage.stage(discFile(game), disc.toString().toByteArray(Charsets.UTF_8))
        // Put back after an install that failed: there was no change.
        discChange = if (from == null || discChange?.let { it.uri == game.uri && it.from == disc } == true) null else DiscChange(game.uri, from, disc)
    }

    /** The engine changes the disc just before it puts a state in place: what it was goes into the undo record. Game loader. */
    private class DiscChange(val uri: String, val from: Int, val to: Int)

    private var discChange: DiscChange? = null

    private fun discBefore(game: LibraryGame): Int? {
        val now = disc(game)
        return discChange?.takeIf { it.uri == game.uri && it.to == now }?.from ?: now
    }

    override fun knownRomIdentity(game: LibraryGame): String? = romIdentity(game)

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
            // C5: it is read back (SAF included) and compared before it counts as restored.
            val before = if (stat(game) == null) null else File(replacingDir.apply { mkdirs() }, "${id(game)}.before")
            if (before != null && !copyTo(game, before)) throw IOException("the current autosave could not be kept first; nothing replaced")
            // This device's own state again: no cloud pairing marker, no "did not load" note.
            replacing.replace(id(game), target(game), copy, StateReplace.Job(entry.sha, null, before, null)) { ownAgain(game) }
            before?.delete()
        }
    }

    /** The state in place is this device's own again. */
    private fun ownAgain(game: LibraryGame) {
        cloudMarker(game).delete()
        resumeFailedMarker(game).delete()
    }

    // --- M5: a replacement that was cut off ----------------------------------------------------------

    private val replacingDir = File(files, "SaveCloud/states/replacing")
    private val replacing = StateReplace(replacingDir) { Log.w(TAG, "Cloud states: $it") }
    private var settling = false

    private fun target(game: LibraryGame) = object : StateReplace.Target {
        override fun copyTo(dest: File): Boolean = this@AndroidLocalStates.copyTo(game, dest) && dest.length() > 0L

        override fun write(src: File) = this@AndroidLocalStates.write(game, src)

        override fun remove() {
            val saf = safStore(game)
            if (saf == null) {
                privateFile(game).delete()
            } else {
                saf.documentUri(statePath(game))?.let { DocumentsContract.deleteDocument(context.contentResolver, it) }
            }
        }

        override fun isWhole(file: File): Boolean = try {
            RetroArchCompression.requireSupportedContainer(file.readBytes())
            true
        } catch (e: RuntimeException) {
            false
        }
    }

    /** Before anything looks at the game's state: ends what a kill cut off. Throws [IOException] when it can't. */
    private fun settle(game: LibraryGame) {
        if (settling || !replacing.isOpen(id(game))) return
        settling = true
        try {
            replacing.settle(
                id(game), target(game),
                finish = { job ->
                    if (job.save != null) installed(game, job.sha, job.save, job.before, job.disc) else ownAgain(game)
                },
                back = { job -> if (job.disc != null && disc(game) != job.disc) setDisc(game, job.disc) },
            )
            File(replacingDir, "${id(game)}.before").delete()
            discChange = null
        } catch (e: RuntimeException) {
            throw IOException("a state replacement that was cut off could not be ended", e)
        } finally {
            settling = false
        }
    }

    override fun stat(game: LibraryGame): LocalStateStat? {
        settle(game)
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
        // 3. Write, then read back and compare. Noted first (M5): killed in the middle, the next look ends it.
        val before = discBefore(game)
        replacing.replace(id(game), target(game), src, StateReplace.Job(sha, save, backup, before)) {
            installed(game, sha, save, backup, before)
        }
        discChange = null
    }

    /** 4. Tells the next launch this state came with that save, lifts "state older than save", and keeps the undo. */
    private fun installed(game: LibraryGame, sha: String, save: String, backup: File?, disc: Int?) {
        RetroArchStorage.stage(cloudMarker(game), StateMarker.content(sha, save))
        guard(game, "state-stale.once").delete()
        resumeFailedMarker(game).delete()
        recordUndo(game, backup, disc)
    }

    private fun write(game: LibraryGame, src: File) {
        val saf = safStore(game)
        if (saf != null) {
            val path = statePath(game)
            if (saf.stat(path) == null) saf.write(path, ByteArray(0), createOnly = true)
            val uri = saf.documentUri(path) ?: throw IOException("cannot open $path")
            // On the storage before the note about it is closed, where the provider has a real file.
            val file = try {
                context.contentResolver.openFileDescriptor(uri, "rwt")
            } catch (e: Exception) {
                null
            }
            if (file != null) {
                file.use { f ->
                    FileOutputStream(f.fileDescriptor).use { o ->
                        FileInputStream(src).use { copy(it, o) }
                        try {
                            o.fd.sync()
                        } catch (e: IOException) {
                            Log.w(TAG, "Save state written, but the folder can't be synced", e)
                        }
                    }
                }
                return
            }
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
        val f = File(dir, StateBackupRule.name(game.saveStem, System.currentTimeMillis(), why))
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
        val mine = dir.listFiles()?.filter { StateBackupRule.isOf(game.saveStem, it.name) }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
        mine.drop(StateLimits.KEEP_LOCAL_BACKUPS).forEach { it.delete() }
        return f
    }

    private val undoFile: File get() = File(files, "SaveCloud/states/undo.tsv")

    /** The last cloud state put in place: game uri, core, stem, title, this device's previous state and its disc ("" for one disc). */
    private fun recordUndo(game: LibraryGame, backup: File?, disc: Int?) {
        try {
            if (backup == null) {
                undoFile.delete()
                return
            }
            val line = listOf(game.uri, game.filename, game.romExt, game.platform, game.core, game.saveStem, backup.path, disc?.toString().orEmpty())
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
        if (p == null || p.size !in 7..8) null else { // 7: from before the disc was kept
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
     * Returns the sha of the state put back, for [CloudStates.noteUndone].
     */
    fun undo(game: LibraryGame, backup: File): String {
        val copy = File.createTempFile("state-undo-", ".part", File(files, "SaveCloud/states/tmp").apply { mkdirs() })
        try {
            backup.inputStream().use { input -> copyCapped(input, copy) }
            val disc = undoFile.takeIf { it.isFile }?.readText()?.split('\t')?.getOrNull(7)?.toIntOrNull()
            keepAutosave(game, "before-undo") // J
            val before = StateBackupRule.backUpOrAbort(stat(game)) { backUpCurrent(game, "undone-cloud") }
            val sha = CloudStates.sha256Of(copy)
            replacing.replace(id(game), target(game), copy, StateReplace.Job(sha, null, before, null)) { ownAgain(game) }
            if (disc != null) setDisc(game, disc)
            discChange = null
            undoFile.delete()
            return sha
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

/** What the save check of a launch found out, for the state check that follows it. */
internal class LaunchNotes(
    /** The server can be asked. False: it was just found away, or there is no network. */
    val network: Boolean = true,
    /** G2: USE IT was chosen: the state that goes with that save comes too, in every mode. */
    val anyMode: Boolean = false,
    /** START WITHOUT, START NEW ANYWAY: no state is taken either. */
    val skip: Boolean = false,
)

/**
 * Cloud save states on Android (3.0.18; T7). Owned by [CloudUi] (`cloudUi.states`), which calls everything here but
 * [beforeLaunch] (MainActivity, right after `cloudUi.beforeLaunch`).
 *
 * Threads: transfers run on their own executor ([net]), separate from the saves' network
 * thread, so a big state never holds up a save upload. Local file work runs on the game loader.
 */
internal class CloudStatesUi(
    private val activity: Activity,
    private val gameLoader: Executor,
    private val uiHandler: Handler,
    private val isPlaying: () -> Boolean,
    private val saveUi: SaveUi,
    private val prefs: CloudPrefs,
    private val statePrefs: CloudStatePrefs,
    /** The game loader, shared with the saves engine: a question between the two is answered on the thread it was asked on. */
    private val localIo: ExecutorLocalIo,
    /** The saves engine's server client and engine for the current account, or null. */
    private val backend: (anyMode: Boolean) -> Pair<WebDavApi, CloudSync>?,
    /** True in the MANUAL sync mode. */
    private val manualMode: () -> Boolean,
    /** What the save check of the current launch left to say. Game loader. */
    private val launchNotes: () -> LaunchNotes,
    /** T3's page or notice for a launch that could not be checked. BLOCKS (game loader). RETRY, START or BACK. */
    private val unchecked: (LibraryGame, NotCheckedWhy, DavFailure?) -> CloudPages.LaunchAnswer,
    /** The sentence for a request that failed, "" when there is none. */
    private val causeText: (DavFailure?) -> String,
    /** The states have changed what is owed. */
    private val changed: () -> Unit,
    /** ST10, A1: the newest save of the game (core, save stem) is not in the save folder. */
    private val uncopied: (String, String) -> Boolean,
    /** Every run that looked, for what did not sync. */
    private val ran: (StateReport) -> Unit = {},
) {
    private val saves: AndroidSaves get() = saveUi.saves

    private val net: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-cloud-states").apply { priority = Thread.MIN_PRIORITY }
    }

    private val localManual: AndroidLocalManualStates by lazy { AndroidLocalManualStates(activity, saves) }
    private val local: AndroidLocalStates by lazy { AndroidLocalStates(activity, saves) { localManual.knownRomIdentity(it) } }

    private var engine: Pair<WebDavApi, CloudStates>? = null

    /** Games whose launch used a cloud state: checked for the native "did not load" note. */
    private val watching = HashSet<SaveKey>()

    val enabled: Boolean get() = prefs.configured && statePrefs.syncStates

    /** 3.0.20: SYNC THIS GAME / CLOUD COPIES runs in progress: they work in every Sync Mode once a server is set. */
    private val handRuns = java.util.concurrent.atomic.AtomicInteger(0)

    /** What the player started by hand for one game, its saves part too: [sides] then answers in every mode. */
    fun <T> byHand(block: () -> T): T {
        handRuns.incrementAndGet()
        try {
            return block()
        } finally {
            handRuns.decrementAndGet()
        }
    }

    private val serverSet: Boolean get() = prefs.url.isNotEmpty() && prefs.user.isNotEmpty()

    @Synchronized
    private fun engine(anyMode: Boolean = false): CloudStates? {
        if (!enabled && !(anyMode && serverSet)) return null
        val (dav, sync) = backend(anyMode) ?: return null
        engine?.let { if (it.first === dav) return it.second else it.second.retire() }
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
            isPaused = { core, stem -> prefs.isPaused(core, stem) || uncopied(core, stem) },
            clockSkewed = { sync.clockSkewed() },
            clockSkewMs = { sync.clockSkewMs },
            manualLocal = localManual,
            // 3.0.20 (E): the eject state waits for its save's exit push and is held while the save is not clean.
            saveHold = { g -> sync.stateHold(g) },
            snapshotHold = { g -> sync.stateHold(g, gameLoaded = true) },
            otherCores = { g -> (Systems.coreFoldersFor(g.platform) - g.core).toList() },
            deviceTag = { deviceTag },
            saveSynced = { g -> sync.saveSynced(g) },
            timing = { Log.i(SyncTiming.TAG, it) },
            survey = { games -> AndroidStatesSurvey(local, localManual).take(games) },
        )
        engine = dav to states
        return states
    }

    /**
     * ST11: the account is about to change. After this returns the old engine writes and uploads nothing more. The
     * next one is made when [backend] gives the new account's client.
     */
    @Synchronized
    fun retire() {
        engine?.second?.retire()
        engine = null
    }

    /** ST4, for the saves engine: who was played on from a save state. */
    fun sides(game: LibraryGame, askServer: Boolean): StateSides = engine(anyMode = true)?.sides(game, askServer) ?: StateSides.NEITHER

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

    /** Only a hash of it leaves the device, and only to the player's own server ([DeviceTag]). */
    private val deviceTag: String? by lazy {
        try {
            @SuppressLint("HardwareIds")
            val id = Settings.Secure.getString(activity.contentResolver, Settings.Secure.ANDROID_ID)
            DeviceTag.of(id, activity.packageName)
        } catch (e: Exception) {
            null
        }
    }

    private fun appVersion(): String = try {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
    } catch (e: Exception) {
        ""
    }

    /** With Share GBA Saves on, a GBA game has no synced save or state. */
    fun sharedGba(game: LibraryGame): Boolean = LaunchRestore.skipForSharedGba(game.romExt, sharesGbaSaves())

    fun sharesGbaSaves(): Boolean =
        activity.getSharedPreferences(AndroidSaves.PREFS, Context.MODE_PRIVATE).getBoolean("share_gba_saves", false)

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) block() else uiHandler.post { block() }
    }

    /** A failure's words for a notice: no credentials and no server address. */
    private fun failureText(e: Exception): String = scrub(e.message ?: e.javaClass.simpleName)

    private fun scrub(text: String): String = CloudNotices.reason(Redact.apply(text, prefs.secrets()), CloudUiText.hostOf(prefs.url))

    private fun toast(text: String) = ui {
        if (alive()) SlotNotice.show(text)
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

    /**
     * [work] on [net] as part of the status bar's cloud icon, then [done], once, with its report: null when it did not
     * get to run. The icon shows it from now on, not only once it has its turn.
     */
    private fun report(what: String, whole: Boolean, budgetMs: Long? = null, done: (StateReport?) -> Unit, work: () -> StateReport?) {
        val machine = CloudStatusHub.machine
        machine.begin()
        val queued = background(what, budgetMs) {
            var report: StateReport? = null
            val token = SyncActivity.begin(SyncWork.Listing)
            try {
                report = work()?.let { r -> machine.trackedStates(whole) { r } }
            } finally {
                token.end()
                machine.abort()
                try {
                    report?.let(ran)
                } finally {
                    done(report) // whoever waits is always told
                }
            }
        }
        if (!queued) {
            machine.abort()
            done(null)
        }
    }

    // --- runs ------------------------------------------------------------------------------------------

    /**
     * SYNC NOW, after the saves part ([CloudUi], network thread): the states of every game. [onDone] gets the report
     * and says how it went: one report for saves and states. The report is null when states are off or the run could
     * not be made; one with [StateReport.notRun] set did not look at the games, and says why.
     */
    fun afterSavesSync(library: LibraryIndex, onDone: (StateReport?) -> Unit) {
        // One time budget per sync: the states get what the saves part left of the cap (a run that was stopped
        // never gets here: CloudUi.syncAll skips the states then), not a second full cap.
        val budget = CancelScope.current()?.remainingMs()
        if (!enabled) {
            onDone(null)
            return
        }
        if (budget != null && budget < 1_000L) {
            toast(CloudNotices.problem("States not synced: time cap reached", "Press Sync Now to continue"))
            onDone(StateReport().also {
                it.notRun = "time cap reached"
                it.stopped = CancelScope.stopped() ?: CancelToken.Reason.TIMED_OUT
            })
            return
        }
        report("sync", whole = true, budgetMs = budget, done = onDone) {
            engine()?.let { e -> now(library)?.let { e.syncAll(it, automatic = false) } }?.also { keepStatus(it) }
        }
    }

    /**
     * ST3: the states of an automatic run, after its saves reached the server: every game after a full one, else only
     * those with something new. [onDone] gets the report, always once; null: states are not synced.
     */
    fun follow(library: LibraryIndex, full: Boolean, touched: Set<LibraryGame>, onDone: (StateReport?) -> Unit) {
        if (!enabled) {
            onDone(null)
            return
        }
        val budget = CancelScope.current()?.remainingMs()?.coerceAtLeast(1_000L)
        report("automatic sync", whole = true, budgetMs = budget, done = { onDone(it ?: missed()) }) {
            val e = engine() ?: return@report null
            val current = now(library) ?: return@report null
            val r = if (full) e.syncAll(current, automatic = true) else e.syncChanged(current, touched)
            keepStatus(r)
            Log.i(TAG, "Cloud states: ${r.summary()} skipped=${r.skipped} errors=${r.errors}")
            r
        }
    }

    /** The work never got its turn: still owed. */
    private fun missed(): StateReport = StateReport().also { it.fail("the save states could not be looked at") }

    /** The library as it is when this runs (a Clean Up may have renamed save names while it waited); null: unreadable, never sync under a stale name. */
    private fun now(library: LibraryIndex): LibraryIndex? = try {
        localIo.call { saves.library() }.takeIf { it.games.isNotEmpty() } ?: library
    } catch (x: Exception) {
        null
    }

    /** The states' half of the status line. */
    private fun keepStatus(r: StateReport) {
        if (r.notRun == null && !(r.isEmpty && " | " in prefs.lastStatus)) {
            prefs.lastStatus = prefs.lastStatus.substringBefore(" | ") + " | " + r.summary()
        }
    }

    /** ST6: the states of games that just got their save (network thread, inside a run; every mode but OFF). Null: states are not synced. */
    fun pullFor(games: Collection<LibraryGame>): StateReport? = if (!enabled || games.isEmpty()) null else engine()?.pullFor(games)

    /**
     * The save of each of [games] is another one after an answer or a restore: their states are looked at again. Never
     * through the eject's calls: only an eject or a sleep may pair a state with a save.
     */
    fun lookAt(games: Collection<LibraryGame>) {
        if (!statePrefs.syncStates) return
        report("states of changed saves", whole = false, done = { changed() }) {
            byHand {
                val now = games.mapNotNull { current(it) }
                if (now.isEmpty()) null
                else engine(anyMode = true)?.syncChanged(LibraryIndex(now), now.toSet(), automatic = false)?.also { keepStatus(it) }
            }
        }
    }

    /** [game] as the library has it now; null when it is gone or unreadable. */
    private fun current(game: LibraryGame): LibraryGame? = try {
        localIo.call { saves.refreshed(game) }
    } catch (x: Exception) {
        null
    }

    /** The first-sync plan's extra sentence (network thread; blocking, one listing per core). */
    fun firstSyncPlanText(library: LibraryIndex): String = try {
        engine()?.plan(library)?.message().orEmpty()
    } catch (e: Exception) {
        ""
    }

    // --- eject and sleep ---------------------------------------------------------------------------------

    /** After an eject, whatever the mode (game loader): did the cloud state this launch used load? */
    fun checkResume(game: LibraryGame) = checkResumeFailed(game, exited = true)

    /** ST1 (game loader, before anything else of an eject or a sleep, in every mode). */
    fun noteEject(game: LibraryGame, stateWritten: Boolean, asleep: Boolean = false) {
        // Also with Sync Save States off: what is noted then stays on this device.
        if (prefs.configured && !sharedGba(game)) engine(anyMode = true)?.noteEject(game, stateWritten, asleep)
    }

    /** ST7 (network thread, before the save's upload; AUTOMATIC). */
    fun announce(game: LibraryGame) {
        if (enabled && !manualMode() && !sharedGba(game)) engine()?.announce(game)
    }

    /**
     * After an eject in AUTOMATIC, once the save's upload is queued: the state that eject wrote, or only the new manual
     * states. It waits for the save by itself. [done] once: null when there was nothing to do.
     */
    fun pushAfterEject(game: LibraryGame, stateWritten: Boolean, done: (StateReport?) -> Unit) {
        if (!enabled || sharedGba(game)) {
            done(null)
            return
        }
        report("upload after eject", whole = false, done = done) {
            val e = engine() ?: return@report null
            if (manualMode()) return@report null // switched while it waited: states move only on SYNC NOW
            val now = current(game) ?: return@report null // gone or unreadable: never push under a stale name
            sending(now) { e.pushAfterExit(now, stateWritten) }
        }
    }

    /** ST9: after `CloudSync.pushSnapshot`, with the game still loaded (AUTOMATIC). [done] as [pushAfterEject]. */
    fun pushSnapshot(game: LibraryGame, done: (StateReport?) -> Unit) {
        if (!enabled || sharedGba(game)) {
            done(null)
            return
        }
        report("upload of a sleeping game", whole = false, done = done) {
            engine()?.takeIf { !manualMode() }?.let { e -> sending(game) { e.pushSnapshot(game) } }
        }
    }

    private fun sending(game: LibraryGame, push: () -> StateReport): StateReport {
        val r = push()
        CloudNotices.newStateQuestions(r)?.let { toast(it) }
        if (r.errors.isNotEmpty()) Log.w(TAG, "Cloud state of ${game.title}: ${r.errors}")
        keepStatus(r)
        return r
    }

    /** ST9, S1: slot came back with [game] still loaded: the newer moment another device made meanwhile, or null. */
    fun movedOn(game: LibraryGame): StateMeta? = if (!enabled || sharedGba(game)) null else engine()?.movedOn(game)

    /**
     * S1: the player chose the other device's moment of [game] over this one's, right after its eject and after
     * `CloudSync.takeCloud`. This device's goes to the autosave backups. In every mode. [done]: whether no question is left.
     */
    fun takeTheirs(game: LibraryGame, done: (Boolean) -> Unit) {
        if (!statePrefs.syncStates || sharedGba(game)) return done(true)
        var ok = false
        report("take the other device's state", whole = false, done = { done(ok) }) {
            byHand {
                val e = engine(anyMode = true) ?: return@byHand null
                val now = current(game) ?: return@byHand null
                val (r, answer) = e.takeCloud(now)
                ok = answer == CloudStates.StateResolve.Done
                if (!ok) Log.w(TAG, scrub("Cloud state of ${now.title} not taken: $answer"))
                r
            }
        }
    }

    /** This device has a resume state of [game] (game loader). */
    fun hasStateHere(game: LibraryGame): Boolean = try {
        enabled && local.stat(game) != null
    } catch (e: IOException) {
        false
    }

    // --- the launch (ST5) --------------------------------------------------------------------------------

    /**
     * Right after `cloudUi.beforeLaunch` (game loader). [cloudCheckStartedMs] is when the save check started
     * (SystemClock.elapsedRealtime): the state check gets what is left of the same budget, and at least 2 s of its own. A
     * newer moment that goes with the save is taken without a question (C12); whatever else is known about one is said on
     * a page. BACK: the launch must stop. Never throws.
     */
    fun beforeLaunch(
        rawUri: String,
        romName: String,
        romExt: String,
        coreFolder: String,
        saveStem: String,
        shareGbaSaves: Boolean,
        cloudCheckStartedMs: Long,
    ): LaunchGo {
        try {
            localIo.markCurrentThread()
            val game = saves.gameForLaunch(rawUri, romName, romExt, coreFolder, saveStem) ?: return LaunchGo.START
            // M5: first of all, a replacement of the state that was cut off is ended (it has markers of its own).
            val stateBefore = try { local.stat(game) } catch (e: IOException) { null }
            // D5: the autosave's origin and "suspect" flags are read before this launch removes or uses up the markers.
            val autosaveFlags = try { local.autosaveFlags(game) } catch (e: Exception) { "local" to true }
            local.resumeFailedMarker(game).delete() // only this launch's note counts
            if (!LaunchRestore.skipForSharedGba(romExt, shareGbaSaves) && cloudState(game, cloudCheckStartedMs) == LaunchGo.BACK) return LaunchGo.BACK
            // Sync Save States off: when this sitting began ([CloudStates.noteLaunch]). The same games as [noteEject].
            if (prefs.configured && !enabled && !sharedGba(game)) engine(anyMode = true)?.noteLaunch(game)
            // A state that was just put in place has flags of its own.
            val flags = try {
                if (local.stat(game) != stateBefore) local.autosaveFlags(game) else autosaveFlags
            } catch (e: IOException) {
                autosaveFlags
            }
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
                    val r = local.keepAutosave(game, "launch", present?.let { p -> { c: String, s: String -> (c to s) in p } }, flags)
                    if (r is AutosaveBackups.Result.Failed) Log.w(TAG, "Autosave backup of ${game.title}: ${r.message}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Autosave backup not queued", e)
            }
            if (local.cloudMarker(game).isFile) watch(game)
        } catch (error: Exception) {
            Log.w(TAG, "Cloud state check before launch skipped", error)
        }
        return LaunchGo.START
    }

    private fun cloudState(game: LibraryGame, cloudCheckStartedMs: Long): LaunchGo {
        val notes = launchNotes()
        val e = if (enabled && !notes.skip) engine() else null
        if (e == null) return LaunchGo.START
        var network = notes.network
        var leftMs = (prefs.launchBudgetMs - (android.os.SystemClock.elapsedRealtime() - cloudCheckStartedMs)).coerceAtLeast(0L)
        var shown = false
        while (true) {
            val token = SyncActivity.begin(SyncWork.Listing)
            val found = try {
                e.checkLaunch(game, network, System.nanoTime() + leftMs * 1_000_000L, check = prefs.waitBeforeLaunch, anyMode = notes.anyMode)
            } finally {
                token.end()
            }
            if (found !is StateLaunch.UpToDate || found.otherCore != null) shown = true
            when (settle(e, game, found)) {
                CloudPages.LaunchAnswer.RETRY -> {
                    network = true // the player asks for another try, whatever was found before
                    leftMs = prefs.launchBudgetMs
                }
                CloudPages.LaunchAnswer.BACK -> return LaunchGo.BACK
                else -> break
            }
        }
        // A state that is left alone is said once, and only where this launch has said nothing else about states.
        if (!shown && alive()) e.leftToSay(game)?.let {
            toast(CloudNotices.stateLeft(it.kind))
            e.said(it)
        }
        // It didn't wait: a newer one is looked for while the game plays, and asked about at the eject.
        if (!prefs.waitBeforeLaunch && !manualMode()) background("look for a newer state") {
            val newer = e.prefetch(game)
            if (newer != null) toast(CloudNotices.playedOn(newer.device))
        }
        return LaunchGo.START
    }

    /** RETRY: check again. START: go on. BACK: to the shelf. */
    private fun settle(e: CloudStates, game: LibraryGame, found: StateLaunch): CloudPages.LaunchAnswer {
        val go = CloudPages.LaunchAnswer.START
        return when (found) {
            is StateLaunch.UpToDate -> go.also {
                found.otherCore?.let { toast(CloudNotices.otherCore(it, game.core)) }
            }
            is StateLaunch.Newer -> take(e, found.offer)
            is StateLaunch.NotHere -> {
                val answer = ask { CloudPages.stateNotHere(found, causeText(found.failure), ::autosaveTime, it) }
                if (answer != go) answer else {
                    e.startWithout(found)
                    settle(e, game, found.otherwise)
                }
            }
            is StateLaunch.Both -> when (val answer = ask { CloudPages.twoStates(found, ::autosaveTime, it) }) {
                CloudPages.LaunchAnswer.USE -> take(e, found.offer)
                else -> answer
            }
            is StateLaunch.OtherRom -> when (val answer = ask { CloudPages.stateOfOtherRom(found.offer, ::autosaveTime, it) }) {
                CloudPages.LaunchAnswer.USE -> take(e, found.offer)
                CloudPages.LaunchAnswer.START -> go.also { e.startWithout(found) }
                else -> answer
            }
            is StateLaunch.NotChecked -> unchecked(game, found.why, found.failure)
        }
    }

    private fun take(e: CloudStates, offer: StateOffer): CloudPages.LaunchAnswer {
        if (!offer.downloaded) toast(CloudNotices.progress("Downloading the save state", DOWNLOADING))
        val taken = try {
            e.takeNewer(offer)
        } finally {
            ui { SlotNotice.clear(DOWNLOADING) }
        }
        return when (taken) {
            StateTake.Taken -> {
                toast(CloudNotices.resuming(offer.meta.device, if (offer.meta.madeMs > 0L) autosaveTime(offer.meta.madeMs) else ""))
                changed()
                CloudPages.LaunchAnswer.START
            }
            is StateTake.NotHere -> settle(e, offer.game, taken.page)
            is StateTake.Failed -> {
                Log.w(TAG, scrub("Cloud state of ${offer.game.title} not used: ${taken.message}"))
                toast(CloudNotices.problem("Couldn't get the cloud state", "Starting as usual"))
                CloudPages.LaunchAnswer.START
            }
        }
    }

    /** B, no answer in time and a page that can't be shown are BACK: nothing is declined and nothing starts unseen. */
    private fun ask(page: ((CloudPages.LaunchAnswer) -> Unit) -> fyi.slot.konkr.ui.SlotPage): CloudPages.LaunchAnswer =
        SlotAsk.blocking(activity, none = CloudPages.LaunchAnswer.BACK, page = page)

    /** A launch that used a cloud state: look for the native "did not load" note a few seconds in. */
    private fun watch(game: LibraryGame) {
        synchronized(watching) { watching.add(game.primaryKey) }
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
     * pointless: the eject writes a new state). The UNDO CLOUD STATE row on the options page does the same.
     */
    private fun checkResumeFailed(game: LibraryGame, exited: Boolean) {
        val watched = synchronized(watching) { game.primaryKey in watching }
        val note = local.resumeFailedMarker(game)
        if (watched && note.isFile) {
            note.delete()
            synchronized(watching) { watching.remove(game.primaryKey) }
            Log.w(TAG, "Cloud state of ${game.title} did not load on this device")
            pendingUndo = game.primaryKey
            if (!exited) {
                toast(CloudNotices.problem("Cloud state didn't load", "Started from the save. Eject to undo"))
            }
        }
        if (exited) {
            synchronized(watching) { watching.remove(game.primaryKey) }
            if (pendingUndo == game.primaryKey) {
                pendingUndo = null
                offerUndo(game)
            }
        }
    }

    @Volatile private var pendingUndo: SaveKey? = null

    /** Called through [checkResumeFailed] at an eject, or after it for a pending note. */
    private fun offerUndo(game: LibraryGame) {
        val (undoGame, backup) = local.undoable()?.takeIf { it.first.primaryKey == game.primaryKey } ?: return
        ui {
            if (alive()) SlotPageHost(activity).open(CloudPages.putBackState(game.title) {
                gameLoader.execute { undo(undoGame, backup) }
            })
        }
    }

    // --- Cloud Saves page rows --------------------------------------------------------------------

    /** The "Sync save states" option (a preference: read and written from memory). */
    var syncStates: Boolean
        get() = statePrefs.syncStates
        set(value) {
            statePrefs.syncStates = value
            if (!value) CloudStatusHub.machine.statesOff()
        }

    /** The game whose last cloud state can be undone, or null (call on the game loader). */
    fun undoTitle(): String? = local.undoable()?.first?.title

    /** Puts this device's previous state back for the last cloud state taken, and says how it went (game loader). */
    fun undoLast() {
        val (game, backup) = local.undoable() ?: run {
            toast(CloudNotices.flash("No cloud state to undo"))
            return
        }
        undo(game, backup)
    }

    private fun undo(game: LibraryGame, backup: File) {
        if (isPlaying()) {
            toast(CloudNotices.ejectFirst())
            return
        }
        try {
            localIo.markCurrentThread()
            val sha = local.undo(game, backup)
            // Not taken again by itself: the cloud state stays on the server for the other devices. Here and now: queued
            // behind a run, this note came after the next eject and hit the state of that one.
            engine(anyMode = true)?.noteUndone(game, sha)
            changed()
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
        report("sync this game", whole = false, budgetMs = budgetMs, done = { onDone(it?.takeIf { r -> r.notRun == null }) }) {
            byHand {
                val now = current(game) ?: return@byHand null
                engine(anyMode = true)?.syncAll(LibraryIndex(listOf(now)), automatic = false, ignorePause = ignorePause)
            }
        }
    }

    // --- 3.0.20 (S-ASK) eject-state questions ---------------------------------------------------

    /**
     * M5: how many eject-state questions can be answered now: exactly what [stateQuestions] lists (none while Sync
     * save states is off). Any thread (the library is read on the game loader).
     */
    fun questionCount(): Int = try {
        if (!statePrefs.syncStates) 0 else localIo.call { stateQuestions().size + slotQuestions().size }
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

    // --- round B: manual slot questions, and the slots as restore targets ---------------------------------------

    /** The engine's questions, also in the modes where it only works by hand ([byHand]). Memory only. */
    private fun openSlotQuestions(): List<SlotQuestion> =
        if (!statePrefs.syncStates) emptyList() else byHand { engine(anyMode = true)?.slotQuestions().orEmpty() }

    /** The open slot questions of games on the shelf (game loader). */
    fun slotQuestions(): List<SlotQuestion> {
        val open = openSlotQuestions()
        if (open.isEmpty()) return open
        return SlotQuestionList.filter(open, saves.library().games) { prefs.isPaused(it.core, it.saveStem) }
    }

    /** The player's answer to a slot question (network thread, inside a run). */
    fun answerSlot(q: SlotQuestion, choice: SlotChoice): CloudStates.StateResolve = byHand {
        engine(anyMode = true)?.answerSlot(q, choice) ?: CloudStates.StateResolve.Failed("cloud save states are off")
    }

    /** CLOUD COPIES: the game's slot table (network thread). Null: none, or it can't be had. */
    fun slotTable(game: LibraryGame): SlotTable? = try {
        (byHand { engine(anyMode = true)?.slotTable(game) } as? DavOk)?.value
    } catch (e: Exception) {
        null
    }

    /** CLOUD COPIES: the ten slots a state can be put into, or why that can't be told (network thread). */
    fun slotTargets(game: LibraryGame): Pair<List<SlotTarget>, String?> = try {
        byHand {
            engine(anyMode = true)?.slotTargets(game)
                ?: (emptyList<SlotTarget>() to "cloud save states are off (OPTIONS > SYNC SAVE STATES)")
        }
    } catch (x: Exception) {
        emptyList<SlotTarget>() to x.javaClass.simpleName
    }

    /** The picture of the state in [slot] here, for a question's card (game loader inside; never throws). */
    fun slotPicture(game: LibraryGame, slot: Int): ByteArray? = try {
        localIo.call {
            val tmp = File.createTempFile("slot-picture-", ".png", activity.cacheDir)
            try {
                if (localManual.thumbTo(game, ManualSlotPick.SUFFIXES[slot], tmp)) tmp.readBytes() else null
            } finally {
                tmp.delete()
            }
        }
    } catch (e: Exception) {
        null
    }

    /** The player's answer (network thread, inside a run). */
    fun resolveStateQuestion(game: LibraryGame, q: StateIndex.Question, keepCloud: Boolean): CloudStates.StateResolve = byHand {
        engine(anyMode = true)?.resolveQuestion(game, q, keepCloud) ?: CloudStates.StateResolve.Failed("cloud save states are off")
    }

    /** KEEP THIS DEVICE'S would upload it ([CloudStates.sendable]; memory and the index). */
    fun sendable(q: StateIndex.Question): Boolean = engine(anyMode = true)?.sendable(q) != false

    // --- T6: what is owed (any thread; memory, the index and one private folder) -------------------------------

    /** The games with an open state question: about the eject state, or about a manual slot. */
    fun asking(): Set<StateId> = if (!statePrefs.syncStates) emptySet() else
        engine(anyMode = true)?.questions().orEmpty().mapTo(HashSet()) { StateId(it.core, it.stem) } +
            openSlotQuestions().map { StateId(it.game.core, it.game.saveStem) }

    fun owed(): StateOwed = engine()?.owed() ?: StateOwed(emptySet(), emptySet(), emptySet(), emptyList())

    fun needs(): List<StateNeed> = engine()?.needs().orEmpty()

    fun leftAlone(): List<StateLeft> = engine()?.leftAlone().orEmpty()

    /** LEAVE IT. */
    fun leave(need: StateNeed) {
        engine()?.leave(need)
        changed()
    }

    /** CLOUD COPIES: the game's states on the server (network thread; read only). */
    fun listStateCopies(game: LibraryGame): List<StateCopy> = try {
        (engine(anyMode = true)?.listStateCopies(game) as? DavOk)?.value.orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    /** CLOUD COPIES: a listed state into the chosen manual slot (network thread). The slot, or why not. */
    fun pullStateCopy(game: LibraryGame, copy: StateCopy, allowUnknownRom: Boolean, slot: Int): Pair<String?, String?> {
        try {
            return byHand {
                engine(anyMode = true)?.pullStateCopy(game, copy, allowUnknownRom, slot)
                    ?: (null to "cloud save states are off (OPTIONS > SYNC SAVE STATES)")
            }
        } catch (x: Exception) {
            return null to x.javaClass.simpleName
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

    /** RESTORE AUTOSAVE from the game's Save Backups menu (UI thread). [back] reopens that menu, however this ends. */
    fun openAutosaves(game: LibraryGame, playing: Boolean, back: () -> Unit) {
        val host = SlotPageHost(activity, onClosed = { if (alive()) back() })
        val state = CloudPages.Autosaves(game, playing)
        val page = CloudPages.autosaves(state, ::autosaveTime) { entry ->
            if (playing || isPlaying()) toast(CloudNotices.ejectFirst()) else confirmAutosave(host, game, entry)
        }
        host.open(page)
        onLoader("autosave list", {
            local.autosaves.list(game.core, game.saveStem)
        }) { list ->
            state.list = list.orEmpty()
            if (host.isCurrent(page)) host.update()
        }
    }

    private fun autosaveTime(ms: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(ms))

    private fun confirmAutosave(host: SlotPageHost, game: LibraryGame, e: AutosaveBackups.Entry) {
        val warning = CloudUiText.autosaveWarning(e.core, e.rom, game.core,
            fyi.slot.konkr.saves.sha256Hex(game.filename.toByteArray(Charsets.UTF_8)), e.suspect)
        val question = CloudUiText.restoreAutosaveQuestion(warning, e.origin, autosaveTime(e.madeMs), game.title)
        host.open(CloudPages.confirmAutosave(question) { restoreAutosave(host, game, e) })
    }

    private fun restoreAutosave(host: SlotPageHost, game: LibraryGame, e: AutosaveBackups.Entry) {
        val wait = CloudPages.progress("RESTORE AUTOSAVE", "PUTTING THE AUTOSAVE BACK")
        host.replace(wait)
        host.busy = true // a local file is being replaced: not to be left or started twice
        onLoader("restore autosave", {
            try {
                if (isPlaying()) throw IOException("a game is running")
                local.restoreAutosave(game, e)
                engine(anyMode = true)?.noteRestored(game, e.sha) // here, not on the network thread: before anything can look at it
                changed()
                toast(CloudNotices.news(
                    "Autosave restored", CloudNotices.fit(game.title, suffix = ", ${autosaveTime(e.madeMs)}")))
            } catch (x: Exception) {
                Log.w(TAG, "Restore autosave failed", x)
                toast(CloudNotices.problem("Couldn't restore the autosave", failureText(x)))
            }
        }) {
            if (host.isCurrent(wait)) host.close() // back to Save Backups, as before
        }
    }

    // --- plumbing ------------------------------------------------------------------------------

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    /** [work] on the game loader, then always [done] on the UI thread: null when it failed or could not start. */
    private fun <T> onLoader(what: String, work: () -> T, done: (T?) -> Unit) {
        try {
            gameLoader.execute {
                var result: T? = null
                try {
                    localIo.markCurrentThread()
                    result = work()
                } catch (e: Exception) {
                    Log.w(TAG, "Cloud states: $what failed", e)
                } finally {
                    ui { done(result) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloud states: $what not started", e)
            ui { done(null) }
        }
    }

    companion object {
        /** The notice topic of a state download a launch waits for. */
        private const val DOWNLOADING = "cloud-state-download"

        /** Two small requests. */
        private const val TAG = "SlotCloud"
    }
}
