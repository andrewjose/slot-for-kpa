package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.sha256Hex
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/*
 * Cloud save STATES (3.0.18): the resume state slot. writes when a game is ejected
 * ("<stem>.state.auto" in the RetroArch states folder, or slot.'s private States/<Core>/) goes
 * to the save server too, so the next device can carry on from the exact moment.
 *
 * Separate from CloudSync (the saves engine) on purpose: its own lock, its own executor in the
 * glue, its own size cap and time limits, its own small index file. The save file stays the
 * source of truth; a state is a disposable convenience:
 *  - server layout `slot-saves/_states/<Core>/<stem>.state.auto` plus a small text sidecar
 *    `<stem>.state.auto.meta` (sha256, size, the state file's ETag right after upload, when it
 *    was made, device, app version, core, and the [StatePairing] hash of the save files it
 *    was taken with: the .srm, plus the core's .nv/.mcr/.flash/.ngf where it has them);
 *  - no `_versions/` for states (they are large and superseded by the next eject; the save,
 *    which IS versioned, is what can never be lost), but writes are still conditional
 *    (If-Match / If-None-Match: *), and the client still never deletes or moves anything;
 *  - a one-sided change syncs by itself; when both changed (3.0.20, S-ASK) the player chooses, never the
 *    newer time; a replaced local state is kept as a local backup (the last
 *    [StateLimits.KEEP_LOCAL_BACKUPS], plus the autosave backups) and can be put back with one tap;
 *  - a state is only ever used with the save it was taken with (the "pairing"), by the same
 *    core (the core folder is part of the path) and for the same game (save stem).
 *
 * Pure Kotlin/JDK: the device side is behind [LocalStates]; tests use fakes.
 */

/** Size and time limits for state transfers. */
internal object StateLimits {
    /** Largest state sent or taken, local or remote (a RetroArch rzip state of a 64 MiB core state fits). */
    const val MAX_STATE_BYTES: Long = 64L * 1024 * 1024

    /** Largest sidecar read. */
    const val MAX_META_BYTES: Int = 4 * 1024

    /** Transfers: connect 5 s, 30 s per read, 10 minutes for the whole request (64 MiB at ~110 KiB/s). */
    val TRANSFER = DavTimeouts(connectMillis = 5_000, readMillis = 30_000, totalMillis = 10 * 60_000L)

    /** The launch never waits longer than the save check's 2 s for a state (only a stat and the sidecar). */
    const val LAUNCH_PROBE_MS: Long = 2_000L

    /** Local backups of replaced resume states kept per game. */
    const val KEEP_LOCAL_BACKUPS: Int = 2

    /** How long the exit push waits for a states sync that is already running. */
    const val EXIT_LOCK_WAIT_MS: Long = 30_000L
}

/** Server paths for states. */
internal object StateLayout {
    const val DIR = "_states"
    const val EXT = "state.auto"
    const val META_SUFFIX = ".meta"

    fun coreDir(core: String): String = "${CloudLayout.ROOT}/$DIR/$core"

    fun file(core: String, stem: String): String = "${coreDir(core)}/$stem.$EXT"

    fun meta(core: String, stem: String): String = file(core, stem) + META_SUFFIX

    /** The local and remote file name: "<stem>.state.auto". */
    fun fileName(stem: String): String = "$stem.$EXT"

    /** 3.0.20 (E ii): the mark of a kept (replaced) eject state: "<stem>.a-<sha24>.state". */
    const val KEPT_MARK = ".a-"

    /**
     * 3.0.20 (E ii): before an eject state replaces the cloud's, the cloud's is copied (server-side
     * COPY, create-only) to this immutable content-addressed name next to it, with its sidecar as
     * `<name>.meta`. Never read back by the app (recover by hand, or prune with
     * tools/save-server/prune_versions.py --states); its shape matches neither [stemOf] nor the
     * manual states' `.m-` names, so no listing takes it for a live state.
     */
    fun kept(core: String, stem: String, sha: String): String = "${coreDir(core)}/$stem$KEPT_MARK${sha.take(24)}.state"

    /**
     * 3.0.20 (H): the picture of eject state [stateSha] ("<stem>.p-<sha24>.png"), uploaded create-only next to it;
     * immutable (the name carries the state's content), so it always shows the state it was taken with.
     */
    fun picture(core: String, stem: String, stateSha: String): String = "${coreDir(core)}/$stem.p-${stateSha.take(24)}.png"

    /** Largest picture uploaded or fetched. */
    const val MAX_PICTURE_BYTES = 512 * 1024

    /** A game whose state can be synced: a real core folder and safe names. */
    fun syncable(game: LibraryGame): Boolean =
        CloudLayout.syncable(game.primaryKey) && SaveKey(game.core, game.saveStem, EXT).isSafe &&
            WebDavClient.safeSegment(fileName(game.saveStem) + META_SUFFIX)

    /** The stem of a listed state file name, or null for anything else (the sidecar too). */
    fun stemOf(name: String): String? =
        if (name.endsWith(".$EXT") && name.length > EXT.length + 1) name.dropLast(EXT.length + 1) else null
}

/** The sidecar next to a remote state. */
internal data class StateMeta(
    val sha256: String,
    val size: Long,
    /** The state file's ETag right after it was uploaded: the sidecar describes THAT file only. */
    val etag: String,
    /** When the state was made (the eject), epoch ms on the device that made it; 0 unknown. */
    val madeMs: Long,
    val device: String,
    val app: String,
    val core: String,
    /** The [StatePairing] hash of the save files the state was taken with, or [NO_SAVE]. */
    val save: String,
    /** 3.0.19: [RomIdentity] of the ROM the state was taken with, or [RomIdentity.NONE] (sidecars before the fix, or unreadable ROM). */
    val rom: String = RomIdentity.NONE,
) {
    fun format(): String = buildString {
        append(HEADER).append('\n')
        append("sha256=").append(sha256).append('\n')
        append("size=").append(size).append('\n')
        append("etag=").append(etag).append('\n')
        append("made=").append(madeMs).append('\n')
        append("device=").append(device).append('\n')
        append("app=").append(app).append('\n')
        append("core=").append(core).append('\n')
        append("save=").append(save).append('\n')
        append("rom=").append(rom).append('\n')
    }

    companion object {
        const val HEADER = "slot-state-meta 1"
        const val NO_SAVE = "none"
        private val HEX64 = Regex("^[0-9a-f]{64}$")

        fun isSha(s: String) = HEX64.matches(s)

        /** A field value that cannot break the line format. */
        fun clean(s: String): String = s.filter { it.code in 0x20..0x7e }.take(120)

        /** Strict parse; null for anything malformed. */
        fun parse(bytes: ByteArray): StateMeta? {
            if (bytes.size > StateLimits.MAX_META_BYTES) return null
            val text = try {
                String(bytes, Charsets.UTF_8)
            } catch (e: Exception) {
                return null
            }
            val lines = text.split('\n').map { it.removeSuffix("\r") }.filter { it.isNotEmpty() }
            if (lines.firstOrNull() != HEADER) return null
            val map = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val eq = line.indexOf('=')
                if (eq <= 0) return null
                map[line.substring(0, eq)] = line.substring(eq + 1)
            }
            val sha = map["sha256"]?.takeIf { isSha(it) } ?: return null
            val size = map["size"]?.toLongOrNull()?.takeIf { it in 1..StateLimits.MAX_STATE_BYTES * 2 } ?: return null
            val etag = map["etag"]?.takeIf { it.isNotEmpty() } ?: return null
            val made = map["made"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val core = map["core"]?.takeIf { it.isNotEmpty() } ?: return null
            val save = map["save"]?.takeIf { it == NO_SAVE || isSha(it) } ?: return null
            val rom = map["rom"]?.takeIf { it == RomIdentity.NONE || isSha(it) } ?: RomIdentity.NONE
            return StateMeta(sha, size, etag, made, map["device"].orEmpty(), map["app"].orEmpty(), core, save, rom)
        }
    }
}

/**
 * Which save a state "goes with" (the pairing hash in the sidecar's `save=`, the index's pairs
 * and the one-shot marker).
 *
 * The hash covers every save file the core keeps for the game, not only the SRAM: Geolith's
 * `.nv` NVRAM and `.mcr` memory card, Beetle NeoPop's `.flash`, RACE's `.ngf` hold in-game
 * progress too, so a state taken with other copies of them could roll that progress back.
 *  - A core with only `.srm` (every core but those three): the sha256 of the `.srm` bytes,
 *    exactly the value used before this rule existed, so sidecars and markers already written
 *    still match. No `.srm` (or an empty one): [StateMeta.NO_SAVE].
 *  - A core with extra save files: the sha256 of the UTF-8 text
 *    `"slot-save-set 1\n" + "<ext>=<sha256 of that file, or none>\n"` for each of `srm` and the
 *    core's extras sorted by extension (`flash`,`srm` / `mcr`,`nv`,`srm` / `ngf`,`srm`). None
 *    of the files present (or all empty): [StateMeta.NO_SAVE].
 *  - `.rtc` is never part of it: it is the real-time clock, rewritten with wall-clock data on
 *    every run, not progress; with it no state would ever pair on another device.
 *  - A file that exists but cannot be read makes the whole hash unknown (null / [UNREADABLE]):
 *    the state is then treated as unpaired (asked about or skipped), never as paired.
 */
internal object StatePairing {
    const val SET_HEADER = "slot-save-set 1"

    /** Never equal to a hash: what the launch uses when a save file could not be read. */
    const val UNREADABLE = "unreadable"

    /** The extensions hashed for [core], sorted: `srm` plus [SaveKinds.extraSaveExts]. */
    fun exts(core: String): List<String> = (listOf(SaveKinds.PRIMARY_EXT) + SaveKinds.extraSaveExts(core)).distinct().sorted()

    /**
     * The pairing hash from the bytes of each file of [exts] (missing key or null: no such
     * file; empty counts as none).
     */
    fun combine(core: String, files: Map<String, ByteArray?>): String {
        val exts = exts(core)
        if (exts.size == 1) {
            val srm = files[SaveKinds.PRIMARY_EXT]
            return if (srm == null || srm.isEmpty()) StateMeta.NO_SAVE else sha256Hex(srm)
        }
        val parts = exts.map { ext -> ext to files[ext]?.takeIf { it.isNotEmpty() }?.let { sha256Hex(it) } }
        if (parts.all { it.second == null }) return StateMeta.NO_SAVE
        val text = buildString {
            append(SET_HEADER).append('\n')
            for ((ext, sha) in parts) append(ext).append('=').append(sha ?: StateMeta.NO_SAVE).append('\n')
        }
        return sha256Hex(text.toByteArray(Charsets.UTF_8))
    }

    /**
     * The pairing hash, reading each file with [read] (null: absent). Null when any read
     * throws [IOException]: unknown, so never paired.
     */
    fun saveSha(core: String, read: (ext: String) -> ByteArray?): String? = try {
        combine(core, exts(core).associateWith { read(it) })
    } catch (e: IOException) {
        null
    }
}

/**
 * The one-shot marker slot. leaves in `Saves/<rom id>.<core>.cloud-state.once` when it puts a
 * cloud state in place: RetroArchStorage.importBeforeLaunch reads it to tell "this folder state
 * came from the cloud WITH this save" (resume it, even though the save was just restored) from
 * "a cloud state, but the save in use is another one" (set the state aside, boot from the save).
 */
internal object StateMarker {
    private const val HEADER = "slot-cloud-state 1"

    enum class Verdict {
        /** No marker, or the folder state is not the one the marker describes. */
        NONE,

        /** The folder state is the cloud one and the save in use is the one it was taken with. */
        PAIRED,

        /** The folder state is the cloud one but the save in use is another: do not resume it. */
        UNPAIRED,
    }

    fun content(stateSha: String, saveSha: String): ByteArray = "$HEADER\n$stateSha\n$saveSha\n".toByteArray(Charsets.UTF_8)

    /**
     * @param stateSha sha256 of the folder auto-state now (null: none).
     * @param saveSha the [StatePairing] hash of the save files the launch will use (null or
     *   [StateMeta.NO_SAVE]: none; [StatePairing.UNREADABLE]: one could not be read).
     */
    fun verdict(marker: ByteArray?, stateSha: String?, saveSha: String?): Verdict {
        if (marker == null || stateSha == null || marker.size > 512) return Verdict.NONE
        val lines = String(marker, Charsets.UTF_8).split('\n').map { it.trim() }
        if (lines.size < 3 || lines[0] != HEADER) return Verdict.NONE
        if (lines[1] != stateSha) return Verdict.NONE
        // A save file of the launch could not be read: the pairing is unknown, never PAIRED.
        if (saveSha == StatePairing.UNREADABLE) return Verdict.UNPAIRED
        val used = saveSha ?: StateMeta.NO_SAVE
        return if (lines[2] == used) Verdict.PAIRED else Verdict.UNPAIRED
    }
}

/** What to do with one game's state. */
internal enum class StateAction {
    NOTHING,
    RECORD_BASE,
    PUSH_NEW,
    PUSH,
    PULL,

    /** The cloud state belongs to another save than this device's: left alone. */
    SKIP_PAIRING,

    /** This device's state may be older than its save (or of unknown pairing): not uploaded. */
    SKIP_UNPAIRED_LOCAL,

    /** The cloud state's sidecar is missing or does not describe the file (an upload in progress). */
    SKIP_REMOTE_UNKNOWN,

    /** Over [StateLimits.MAX_STATE_BYTES]. */
    SKIP_TOO_BIG,

    /** Neither state goes with this device's save: both stay as they are. */
    UNDECIDED,

    /**
     * 3.0.20 (S-ASK): both this device's eject state and the cloud's changed since this device last synced it (or it
     * never did and they differ), and BOTH go with the save this device has: the player chooses. The newer time
     * never decides.
     */
    ASK,

    /**
     * 3.0.18 (G1): the state that would win is tiny ([ShrinkGuard.stateShrinks]) and would
     * replace a real one: both stay as they are.
     */
    SKIP_SMALLER,
}

/** One side's state for [StateDecide]. [madeMs] 0 = unknown. [pairedSave] null = unknown. */
internal data class StateSide(val sha: String, val size: Long, val madeMs: Long, val pairedSave: String?)

internal object StateDecide {
    /**
     * The decision for one game's resume state. Evaluated top to bottom:
     *
     * | local | remote | condition                              | action               |
     * |-------|--------|----------------------------------------|----------------------|
     * | -     | -      |                                        | NOTHING              |
     * | any   | ?      | sidecar missing/inconsistent           | SKIP_REMOTE_UNKNOWN  |
     * | any   | big    | remote over the cap                    | SKIP_TOO_BIG         |
     * | big   | any    | local over the cap                     | SKIP_TOO_BIG         |
     * | -     | R      | R.save == this device's save           | PULL else SKIP_PAIRING |
     * | L     | -      | L.save == this device's save           | PUSH_NEW else SKIP_UNPAIRED_LOCAL |
     * | L     | R      | same content                           | RECORD_BASE          |
     * | L     | R      | L == base (only the cloud changed)     | PULL / SKIP_PAIRING  |
     * | L     | R      | R == base (only this device changed)   | PUSH / SKIP_UNPAIRED_LOCAL |
     * | L     | R      | both changed / no base, both with this save | ASK (3.0.20: the player chooses) |
     * | L     | R      | both changed / no base, only L with it | PUSH (the cloud's kept as .a- first) |
     * | L     | R      | both changed / no base, only R with it | PULL                 |
     * | L     | R      | both changed / no base, neither        | UNDECIDED            |
     * | L     | R      | the winner is tiny, the loser not (G1) | SKIP_SMALLER         |
     *
     * Times and [clockSkewed] decide nothing since 3.0.20 (the parameter is kept for the call sites): both changed
     * and both paired asks even with a bad clock.
     *
     * "Pairing": a state carries the battery save it was taken with. A cloud state is only
     * taken when this device's save is exactly that save (so loading the state cannot roll the
     * save back), and only a state known to go with this device's current save is uploaded.
     */
    fun decide(
        local: StateSide?,
        remotePresent: Boolean,
        remote: StateSide?,
        baseSha: String?,
        currentSave: String?,
        clockSkewed: Boolean = false,
    ): StateAction {
        val action = decideTimes(local, remotePresent, remote, baseSha, currentSave, clockSkewed)
        // G1: a tiny state never replaces a real one, whichever way it would go.
        if (action == StateAction.PULL && local != null && remote != null &&
            ShrinkGuard.stateShrinks(local.size, remote.size)
        ) return StateAction.SKIP_SMALLER
        if (action == StateAction.PUSH && local != null && remote != null &&
            ShrinkGuard.stateShrinks(remote.size, local.size)
        ) return StateAction.SKIP_SMALLER
        return action
    }

    private fun decideTimes(
        local: StateSide?,
        remotePresent: Boolean,
        remote: StateSide?,
        baseSha: String?,
        currentSave: String?,
        clockSkewed: Boolean,
    ): StateAction {
        if (local == null && !remotePresent) return StateAction.NOTHING
        if (remotePresent && remote == null) return StateAction.SKIP_REMOTE_UNKNOWN
        if (remote != null && remote.size > StateLimits.MAX_STATE_BYTES) return StateAction.SKIP_TOO_BIG
        if (local != null && local.size > StateLimits.MAX_STATE_BYTES) return StateAction.SKIP_TOO_BIG
        fun pull() = if (remote!!.pairedSave != null && currentSave != null && remote.pairedSave == currentSave) {
            StateAction.PULL
        } else {
            StateAction.SKIP_PAIRING
        }
        fun push(new: Boolean) = if (local!!.pairedSave != null && currentSave != null && local.pairedSave == currentSave) {
            if (new) StateAction.PUSH_NEW else StateAction.PUSH
        } else {
            StateAction.SKIP_UNPAIRED_LOCAL
        }
        if (local == null) return pull()
        if (remote == null) return push(new = true)
        if (local.sha == remote.sha) return StateAction.RECORD_BASE
        if (baseSha != null && local.sha == baseSha) return pull()
        if (baseSha != null && remote.sha == baseSha) return push(new = false)
        // 3.0.20 (S-ASK): both changed (or never synced and different). Never newest-wins: when both go with this
        // device's save the player chooses; when only one does, that one is the consistent pair; else both stay.
        val localPaired = local.pairedSave != null && currentSave != null && local.pairedSave == currentSave
        val remotePaired = remote.pairedSave != null && currentSave != null && remote.pairedSave == currentSave
        return when {
            localPaired && remotePaired -> StateAction.ASK
            localPaired -> push(new = false)
            remotePaired -> pull()
            else -> StateAction.UNDECIDED
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Device side (port)
// ---------------------------------------------------------------------------------------------

/** Size and time of the local resume state file. */
internal data class LocalStateStat(val size: Long, val mtime: Long)

/**
 * The resume state on this device. All calls run through the engine's [LocalIo] (the game
 * loader on Android). Implementations stream: a state is never required to fit in memory here.
 */
internal interface LocalStates {
    /** The game's current resume state ("<stem>.state.auto"), or null when there is none. */
    fun stat(game: LibraryGame): LocalStateStat?

    /** Copies the current resume state into [dest]; false when there is none. */
    fun copyTo(game: LibraryGame, dest: File): Boolean

    /** 3.0.20 (H): the current resume state's picture ("<stem>.state.auto.png"), or null. */
    fun picture(game: LibraryGame): ByteArray? = null

    /**
     * The [StatePairing] hash of the game's current save files (the .srm, plus the core's
     * extra save files), [StateMeta.NO_SAVE] when it has none, null when one is unreadable.
     */
    fun saveSha(game: LibraryGame): String?

    /**
     * For a state not seen at an eject: true when it was evidently made with the current save
     * (no "state older than the save" guard, and it is not older than the save file).
     */
    fun stateMatchesSave(game: LibraryGame, state: LocalStateStat): Boolean

    /**
     * Puts [src] (sha [sha]) in place as the resume state, taken with save [save]. The current
     * one is kept first as a local backup (undo). Throws [IOException] when anything fails; the
     * previous state is then put back.
     */
    fun install(game: LibraryGame, src: File, sha: String, save: String)
}

/**
 * The rule for replacing the resume state on this device (cloud install, undo): the current
 * state is copied to a local backup first, and when there IS a current state but that copy
 * could not be made, nothing is overwritten (no undo would exist for it).
 */
internal object StateBackupRule {
    /**
     * @param current the current state's stat (null: there is none, nothing to keep).
     * @param backUp makes the backup copy; null or an exception when it could not.
     * @return the backup (null only when there was no current state).
     * @throws IOException when a current state exists and no backup could be made.
     */
    fun backUpOrAbort(current: LocalStateStat?, backUp: () -> File?): File? {
        if (current == null) return null
        val made = try {
            backUp()
        } catch (e: IOException) {
            throw IOException("this device's current state could not be kept as a backup (${e.message}); nothing replaced", e)
        }
        return made ?: throw IOException("this device's current state could not be kept as a backup; nothing replaced")
    }
}

// ---------------------------------------------------------------------------------------------
// Persistent index
// ---------------------------------------------------------------------------------------------

/**
 * Per game (core + stem): the base (the state content both sides had at the last state sync,
 * with the remote ETag then), the pairing learned at an eject (state sha -> save sha, when),
 * a local sha cache keyed by size+mtime, and cloud states the player turned down. Tied to one
 * account ([account]); another account starts empty. Thread-safe; tab-separated file.
 */
internal class StateIndex(private val file: File?, private val account: String) {
    data class Base(val sha: String, val etag: String?)
    data class Pair(val stateSha: String, val save: String, val madeMs: Long)
    data class Hash(val size: Long, val mtime: Long, val sha: String)

    /**
     * An eject-state upload that started: written BEFORE the PUT so a stop between the PUT and its sidecar can be
     * repaired by the next run (the server file is verified against [sha] before the sidecar is written).
     */
    data class Pending(val sha: String, val size: Long, val madeMs: Long, val paired: String, val prevEtag: String)

    private val lock = Any()
    private val bases = HashMap<String, Base>()
    private val pairs = HashMap<String, Pair>()
    private val hashes = HashMap<String, Hash>()
    private val declined = HashMap<String, String>()
    private val known = HashMap<String, LinkedHashMap<String, Long>>()
    private val pending = HashMap<String, Pending>()
    private val noRom = HashMap<String, LinkedHashSet<String>>()

    /** 3.0.20 (S-ASK): an open eject-state question (persisted: it survives a restart). */
    data class Question(
        val core: String,
        val stem: String,
        val localSha: String,
        val localSize: Long,
        val localMadeMs: Long,
        val remoteSha: String,
        val remoteEtag: String,
        val remoteSize: Long,
        val remoteMadeMs: Long,
        val remoteDevice: String,
    )

    private val questions = LinkedHashMap<String, Question>()

    fun question(core: String, stem: String): Question? = synchronized(lock) { questions[id(core, stem)] }

    fun questions(): List<Question> = synchronized(lock) { questions.values.toList() }

    /**
     * Stores or closes a question. Returns true when [q] is NEW (no question before, or another pair of shas: M4, the
     * player is told once per new question), false when it was already open with the same shas (or [q] is null), and
     * null when it could not be stored (L4).
     */
    fun setQuestion(core: String, stem: String, q: Question?): Boolean? {
        val before = question(core, stem)
        if (q == null) {
            if (before != null) update(core, stem) { questions.remove(id(core, stem)) }
            return false
        }
        if (!storable(core, stem, q.remoteEtag + q.remoteDevice)) {
            // N5: an older question for the game is not left answerable for content that moved on.
            if (before != null) update(core, stem) { questions.remove(id(core, stem)) }
            return null
        }
        update(core, stem, q.remoteEtag + q.remoteDevice) { questions[id(core, stem)] = q }
        return before == null || before.localSha != q.localSha || before.remoteSha != q.remoteSha
    }

    init {
        load()
    }

    private fun id(core: String, stem: String) = "$core\t$stem"

    private fun storable(vararg parts: String) = parts.all { p -> p.none { it == '\t' || it == '\n' || it == '\r' } }

    fun base(core: String, stem: String): Base? = synchronized(lock) { bases[id(core, stem)] }
    fun pair(core: String, stem: String): Pair? = synchronized(lock) { pairs[id(core, stem)] }
    fun hash(core: String, stem: String): Hash? = synchronized(lock) { hashes[id(core, stem)] }
    fun declined(core: String, stem: String): String? = synchronized(lock) { declined[id(core, stem)] }
    /** Contents of manual states whose sidecar THIS install uploaded without a ROM identity (only these may be completed). */
    fun noRomUploads(core: String, stem: String): Set<String> = synchronized(lock) { noRom[id(core, stem)]?.toSet() ?: emptySet() }

    fun addNoRom(core: String, stem: String, sha: String) = update(core, stem, sha) {
        val set = noRom.getOrPut(id(core, stem)) { LinkedHashSet() }
        set.add(sha)
        while (set.size > ManualLimits.KNOWN_PER_GAME) set.remove(set.first())
    }

    fun removeNoRom(core: String, stem: String, sha: String) = update(core, stem, sha) { noRom[id(core, stem)]?.remove(sha) }

    fun pending(core: String, stem: String): Pending? = synchronized(lock) { pending[id(core, stem)] }

    fun setPending(core: String, stem: String, p: Pending?) = update(core, stem, (p?.prevEtag.orEmpty() + p?.paired.orEmpty())) {
        if (p == null) pending.remove(id(core, stem)) else pending[id(core, stem)] = p
    }

    /** 3.0.19: contents of manual states this device has uploaded, downloaded or seen on both sides. */
    fun knownManual(core: String, stem: String): Set<String> = synchronized(lock) { known[id(core, stem)]?.keys?.toSet() ?: emptySet() }

    /** Remembers [sha] as known for the game (the newest [ManualLimits.KNOWN_PER_GAME] are kept). */
    fun addKnownManual(core: String, stem: String, sha: String, whenMs: Long) = update(core, stem, sha) {
        val m = known.getOrPut(id(core, stem)) { LinkedHashMap() }
        m.remove(sha)
        m[sha] = whenMs
        if (m.size > ManualLimits.KNOWN_PER_GAME) {
            val drop = m.entries.sortedBy { it.value }.take(m.size - ManualLimits.KNOWN_PER_GAME).map { it.key }
            drop.forEach { m.remove(it) }
        }
    }

    /**
     * Drops what is known about a game's eject state on the server (base, pairing, local hash, declined
     * choice) so its next sync starts from "never synced" and asks. Known manual states are kept.
     */
    fun forget(core: String, stem: String) = update(core, stem) {
        bases.remove(id(core, stem))
        pairs.remove(id(core, stem))
        hashes.remove(id(core, stem))
        declined.remove(id(core, stem))
        pending.remove(id(core, stem))
        noRom.remove(id(core, stem))
        questions.remove(id(core, stem))
    }

    fun setBase(core: String, stem: String, base: Base?) = update(core, stem, base?.etag.orEmpty()) {
        if (base == null) bases.remove(id(core, stem)) else bases[id(core, stem)] = base
    }

    fun setPair(core: String, stem: String, pair: Pair) = update(core, stem) { pairs[id(core, stem)] = pair }

    fun setHash(core: String, stem: String, hash: Hash) = update(core, stem) { hashes[id(core, stem)] = hash }

    fun setDeclined(core: String, stem: String, sha: String?) = update(core, stem) {
        if (sha == null) declined.remove(id(core, stem)) else declined[id(core, stem)] = sha
    }

    private fun update(core: String, stem: String, extra: String = "", block: () -> Unit) {
        if (!storable(core, stem, extra)) return
        synchronized(lock) {
            block()
            persist()
        }
    }

    private fun load() {
        val f = file ?: return
        val text = try {
            if (f.isFile) f.readText(Charsets.UTF_8) else return
        } catch (e: IOException) {
            return
        }
        val lines = text.lineSequence().map { it.removeSuffix("\r") }.toList()
        if (lines.firstOrNull() != "$HEADER\t$account") return // another account: start empty
        for (raw in lines.drop(1)) {
            val p = raw.split('\t')
            when {
                p.size == 5 && p[0] == "B" -> bases[id(p[1], p[2])] = Base(p[3], p[4].ifEmpty { null })
                p.size == 6 && p[0] == "P" -> p[5].toLongOrNull()?.let { pairs[id(p[1], p[2])] = Pair(p[3], p[4], it) }
                p.size == 6 && p[0] == "H" -> {
                    val size = p[3].toLongOrNull() ?: continue
                    val mtime = p[4].toLongOrNull() ?: continue
                    hashes[id(p[1], p[2])] = Hash(size, mtime, p[5])
                }
                p.size == 4 && p[0] == "N" -> noRom.getOrPut(id(p[1], p[2])) { LinkedHashSet() }.add(p[3])
                p.size == 8 && p[0] == "U" -> {
                    val size = p[4].toLongOrNull() ?: continue
                    val made = p[5].toLongOrNull() ?: continue
                    pending[id(p[1], p[2])] = Pending(p[3], size, made, p[6], p[7])
                }
                p.size == 4 && p[0] == "D" -> declined[id(p[1], p[2])] = p[3]
                p.size == 12 && p[0] == "Q" -> {
                    val ls = p[4].toLongOrNull() ?: continue
                    val lm = p[5].toLongOrNull() ?: continue
                    val rs = p[8].toLongOrNull() ?: continue
                    val rm = p[9].toLongOrNull() ?: continue
                    questions[id(p[1], p[2])] = Question(p[1], p[2], p[3], ls, lm, p[6], p[7], rs, rm, p[10] + p[11])
                }
                p.size == 5 && p[0] == "M" -> p[4].toLongOrNull()?.let { known.getOrPut(id(p[1], p[2])) { LinkedHashMap() }[p[3]] = it }
            }
        }
    }

    private fun persist() {
        val f = file ?: return
        try {
            val sb = StringBuilder("$HEADER\t$account\n")
            for ((k, b) in bases) sb.append("B\t").append(k).append('\t').append(b.sha).append('\t').append(b.etag.orEmpty()).append('\n')
            for ((k, p) in pairs) sb.append("P\t").append(k).append('\t').append(p.stateSha).append('\t').append(p.save).append('\t').append(p.madeMs).append('\n')
            for ((k, h) in hashes) sb.append("H\t").append(k).append('\t').append(h.size).append('\t').append(h.mtime).append('\t').append(h.sha).append('\n')
            for ((k, u) in pending) sb.append("U\t").append(k).append('\t').append(u.sha).append('\t').append(u.size).append('\t')
                .append(u.madeMs).append('\t').append(u.paired).append('\t').append(u.prevEtag).append('\n')
            for ((k, set) in noRom) for (sha in set) sb.append("N\t").append(k).append('\t').append(sha).append('\n')
            for ((k, d) in declined) sb.append("D\t").append(k).append('\t').append(d).append('\n')
            for ((k, q) in questions) sb.append("Q\t").append(k).append('\t').append(q.localSha).append('\t').append(q.localSize).append('\t')
                .append(q.localMadeMs).append('\t').append(q.remoteSha).append('\t').append(q.remoteEtag).append('\t')
                .append(q.remoteSize).append('\t').append(q.remoteMadeMs).append('\t').append(q.remoteDevice).append("\t\n")
            for ((k, m) in known) for ((sha, at) in m) sb.append("M\t").append(k).append('\t').append(sha).append('\t').append(at).append('\n')
            val parent = f.parentFile
            if (parent != null && !parent.isDirectory) parent.mkdirs()
            val tmp = File(parent, f.name + ".tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            // memory still holds it; best effort
        }
    }

    companion object {
        private const val HEADER = "#slot-cloud-states 1"

        /** The account a base belongs to: the server address and user (never the password). */
        fun accountKey(url: String, user: String): String =
            (url.trim().trimEnd('/') + "|" + user.trim()).filter { it != '\t' && it != '\n' && it != '\r' }
    }
}

/**
 * 3.0.20 (S-ASK, M5): which open questions CHOOSE SAVES can list (pure, so the JVM tests pin it): none while Sync
 * save states is off; a question whose game is not in the library is closed when the library list is non-empty (a
 * card being unmounted gives an empty list: nothing is closed then).
 */
internal object StateQuestionFilter {
    data class Result(val listed: List<kotlin.Pair<LibraryGame, StateIndex.Question>>, val toClose: List<StateIndex.Question>)

    fun filter(questions: List<StateIndex.Question>, games: List<LibraryGame>, syncStates: Boolean): Result {
        if (!syncStates) return Result(emptyList(), emptyList())
        val listed = ArrayList<kotlin.Pair<LibraryGame, StateIndex.Question>>()
        val close = ArrayList<StateIndex.Question>()
        for (q in questions) {
            val g = games.firstOrNull { it.core == q.core && it.saveStem == q.stem }
            if (g != null) listed.add(g to q) else if (games.isNotEmpty()) close.add(q)
        }
        return Result(listed, close)
    }
}

// ---------------------------------------------------------------------------------------------
// Results
// ---------------------------------------------------------------------------------------------

/** What one states run did. */
internal class StateReport {
    val pushed = ArrayList<String>()
    val pulled = ArrayList<String>()
    val recorded = ArrayList<String>()

    /** 3.0.19: manual save states (Polaroids) uploaded / downloaded, one entry per state (the game's title). */
    val manualPushed = ArrayList<String>()
    val manualPulled = ArrayList<String>()

    /** 3.0.19: why the run stopped before every game was looked at (cancel or time cap), and how many were left. */
    var stopped: CancelToken.Reason? = null
    var left: Int = 0

    /** "<title>: why" for states left alone on purpose (pairing, size, unknown, undecided). */
    val skipped = ArrayList<String>()
    val errors = ArrayList<String>()

    /** Failures that happened after a stop: counted (the game is not recorded as synced), never listed as errors. */
    var problems = 0

    /** A failure: listed as an error, or only counted when the run was stopped (a cut-off request is not news). */
    fun fail(message: String) {
        if (CancelScope.stopped() == null) errors.add(message) else problems++
    }

    /** 3.0.20 (S-ASK): games whose eject state got a NEW question in this run (CHOOSE SAVES; one toast each). */
    val asked = ArrayList<String>()

    /** M4: questions that were already open and still are (counted, never toasted again). */
    var open: Int = 0

    /** Cloud states downloaded while a game ran: offered at that game's next launch. */
    val waiting = ArrayList<String>()

    /** Why nothing ran (disabled, manual mode, first sync not confirmed, a game running), or null. */
    var notRun: String? = null

    /** 3.0.18 (G5): games skipped because their cloud sync is paused (titles). */
    val paused = ArrayList<String>()

    val isEmpty: Boolean get() = pushed.isEmpty() && pulled.isEmpty() && manualPushed.isEmpty() && manualPulled.isEmpty() &&
        errors.isEmpty() && waiting.isEmpty()

    fun summary(): String = buildString {
        append("save states: uploaded ${pushed.size + manualPushed.size}, downloaded ${pulled.size + manualPulled.size}")
        stopped?.let { append(if (it == CancelToken.Reason.TIMED_OUT) ", timed out" else ", cancelled").append(", $left left") }
        if (waiting.isNotEmpty()) append(", ${waiting.size} waiting")
        if (asked.isNotEmpty()) append(", ${asked.size} to choose")
        if (skipped.isNotEmpty()) append(", ${skipped.size} left alone")
        if (paused.isNotEmpty()) append(", ${paused.size} paused")
        if (errors.isNotEmpty()) append(", ${errors.size} failed")
        if (problems > 0) append(", $problems not finished")
    }
}

/** Counts for the first-sync plan. */
internal data class StatePlan(val cloudOnly: Int, val deviceOnly: Int, val both: Int) {
    fun message(): String = if (cloudOnly + deviceOnly + both == 0) "" else
        " Save states: $cloudOnly only on the server, $deviceOnly only on this device, $both on both " +
            "(when both differ and go with your save you choose which to keep; a replaced state is kept)."
}

/** A cloud state that changed only in the cloud (a PULL), for the game about to start. */
internal data class StateOffer(val game: LibraryGame, val meta: StateMeta, val downloaded: Boolean)

// ---------------------------------------------------------------------------------------------
// The engine
// ---------------------------------------------------------------------------------------------

/**
 * @param dav the server; transfers use [StateLimits.TRANSFER] on top of it.
 * @param enabled "Sync save states" is on and cloud sync is configured.
 * @param manualMode the MANUAL sync mode: entry points called with `automatic = true` do nothing.
 * @param savesFirstSync true until the first save sync was confirmed: states wait for it.
 * @param workDir private folder for temporary files and downloaded-but-not-installed states.
 */
internal class CloudStates(
    private val dav: WebDavApi,
    private val index: StateIndex,
    private val local: LocalStates,
    private val localIo: LocalIo,
    private val workDir: File,
    private val deviceName: () -> String,
    private val appVersion: String,
    private val isPlaying: () -> Boolean,
    private val enabled: () -> Boolean,
    private val manualMode: () -> Boolean = { false },
    private val savesFirstSync: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val nanoClock: () -> Long = System::nanoTime,
    private val log: (String) -> Unit = {},
    /** 3.0.18 (G5): the game (core, save stem) has its cloud sync PAUSED: skipped everywhere. */
    private val isPaused: (core: String, stem: String) -> Boolean = { _, _ -> false },
    /** 3.0.18 (G4): the device clock is more than 2 minutes off the server's (the saves engine's last check). */
    private val clockSkewed: () -> Boolean = { false },
    /** 3.0.19: server time minus device time in ms from the saves engine's last clock check, null = unknown. */
    private val clockSkewMs: () -> Long? = { null },
    /** 3.0.19: the manual save states (Polaroid slots) on this device; null = manual states are not synced. */
    manualLocal: LocalManualStates? = null,
    /**
     * 3.0.20 (E i/iii): why the game's eject state must not be uploaded now (its save has a
     * question waiting, a fresh-start or unchecked mark, looks blank, or its exit push has not run
     * yet), or null. The saves engine's [CloudSync.stateHold]. Manual states (create-only,
     * content-addressed, never replace anything) are not held.
     */
    private val saveHold: (LibraryGame) -> String? = { null },
) {
    private val lock = ReentrantLock()

    private val manual: ManualStateSync? = manualLocal?.let {
        ManualStateSync(dav, index, it, localIo, workDir, deviceName, appVersion, clock, isPlaying, log, clockSkewed, clockSkewMs)
    }

    /** See [StateIndex.forget]. */
    fun forget(core: String, stem: String) = index.forget(core, stem)

    private fun paused(game: LibraryGame): Boolean = try {
        isPaused(game.core, game.saveStem)
    } catch (e: Exception) {
        false
    }

    private fun skewed(): Boolean = try {
        clockSkewed()
    } catch (e: Exception) {
        false
    }
    private val transfer: WebDavApi get() = dav.withTimeouts(StateLimits.TRANSFER)

    @Volatile var lastReport: StateReport? = null
        private set

    private fun gate(automatic: Boolean): String? = when {
        !enabled() -> "save state sync is off"
        automatic && manualMode() -> "manual sync mode"
        savesFirstSync() -> "the first cloud sync is not confirmed yet"
        else -> null
    }

    // -- entry points ---------------------------------------------------------------------------

    /** Sync Now / after a library scan (after the saves sync): every game of [library]. */
    fun syncAll(library: LibraryIndex, automatic: Boolean, ignorePause: Boolean = false): StateReport {
        val report = StateReport()
        gate(automatic)?.let { report.notRun = it; return report }
        if (isPlaying()) return report.also { it.notRun = "a game is running" }
        if (!lock.tryLock()) return report.also { it.notRun = "a state sync is already running" }
        try {
            val listings = HashMap<String, ManualStateSync.Listing?>()
            val games = library.games
            for ((i, game) in games.withIndex()) {
                CancelScope.stopped()?.let { reason ->
                    report.stopped = reason
                    report.left = games.size - i
                    return@let
                }
                if (report.stopped != null) break
                if (isPlaying()) {
                    report.notRun = "a game started"
                    break
                }
                if (StateLayout.syncable(game) && paused(game) && !ignorePause) {
                    if (game.title !in report.paused) report.paused.add(game.title)
                    continue
                }
                syncOne(game, report, stateWrittenNow = false)
                // 3.0.19: the game's manual save states, with one server listing per core folder.
                manual?.let { m ->
                    if (ManualLayout.syncable(game)) {
                        val listing = listings.getOrPut(game.core) { m.list(game.core) }
                        if (listing == null) report.fail("${game.title}: manual save states: the server listing failed")
                        else syncManual(game, listing, report, canPull = true)
                    }
                }
            }
        } finally {
            lock.unlock()
        }
        lastReport = report
        log("cloud states: ${report.summary()}")
        return report
    }

    /**
     * After an eject. [stateWritten]: the eject wrote a new resume state (the save-flush payload
     * said so); only then is it paired with the save just exported and uploaded.
     */
    fun pushAfterExit(game: LibraryGame, stateWritten: Boolean, automatic: Boolean = true): StateReport {
        val report = StateReport()
        gate(automatic)?.let { report.notRun = it; return report }
        if (!stateWritten && manual == null) return report.also { it.notRun = "no state written at this eject" }
        if (!StateLayout.syncable(game)) return report.also { it.notRun = "not syncable" }
        if (paused(game)) return report.also { it.notRun = "cloud sync paused for this game"; it.paused.add(game.title) }
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return report.also { it.notRun = "a state sync is already running" }
        try {
            if (isPlaying()) return report.also { it.notRun = "a game is running" }
            if (!stateWritten) {
                // 3.0.19: no resume state this time, but Polaroids taken during the session still go up.
                syncManualFor(game, report)
                if (report.isEmpty && report.skipped.isEmpty()) report.notRun = "no state written at this eject"
                lastReport = report
                log("cloud manual states after exit of ${game.title}: ${report.summary()}")
                return report
            }
            // The state and the save were written together by this eject: remember they belong together.
            val learned = localIo.call {
                val stat = local.stat(game) ?: return@call false
                val save = local.saveSha(game) ?: return@call false
                val sha = localSha(game, stat, report, forceRead = true) ?: return@call false
                index.setPair(game.core, game.saveStem, StateIndex.Pair(sha, save, clock()))
                true
            }
            if (learned) syncOne(game, report, stateWrittenNow = true)
            else report.notRun = "no resume state or save to pair"
            syncManualFor(game, report)
            if (!learned && !report.isEmpty) report.notRun = null
        } catch (e: Exception) {
            report.fail("${game.title}: ${e.javaClass.simpleName}")
        } finally {
            lock.unlock()
        }
        lastReport = report
        log("cloud states after exit of ${game.title}: ${report.summary()}")
        return report
    }

    /**
     * Before a launch (on the game loader). Never downloads a state: a downloaded one waiting
     * from an earlier run is checked locally; with [mayAsk] network allowed, one stat and the
     * sidecar within [deadlineNanos]. Returns an offer when only the cloud state changed (a PULL), pairs with
     * this device's save and was not turned down; the glue asks "USE CLOUD STATE".
     */
    fun launchCheck(game: LibraryGame, network: Boolean, deadlineNanos: Long, automatic: Boolean = true): StateOffer? {
        try {
            if (gate(automatic) != null || !StateLayout.syncable(game) || paused(game)) return null
            if (!lock.tryLock()) return null
            try {
                val report = StateReport()
                val save = local.saveSha(game) ?: return null
                val stat = local.stat(game)
                val localSide = stat?.let { s -> localSha(game, s, report)?.let { side(game, s, it, save) } }
                // 1. A state downloaded while a game ran.
                waiting(game)?.let { (meta, file) ->
                    if (file.length() == meta.size && offerable(localSide, meta, game, save)) {
                        return StateOffer(game, meta, downloaded = true)
                    }
                }
                if (!network) return null
                // 2. One stat + the sidecar, within what is left of the launch budget.
                val left = (deadlineNanos - nanoClock()) / 1_000_000L
                if (left < 200L) return null
                val step = minOf(left, 2_000L).toInt()
                val quick = dav.withTimeouts(DavTimeouts(step, step, left))
                val remote = when (val r = remote(game, quick)) {
                    is Remote.Found -> r
                    else -> return null
                }
                val meta = remote.meta ?: return null
                if ((deadlineNanos - nanoClock()) < 0L) return null
                return if (offerable(localSide, meta, game, save)) StateOffer(game, meta, downloaded = false) else null
            } finally {
                lock.unlock()
            }
        } catch (e: Exception) {
            log("cloud states launch check failed: ${e.javaClass.simpleName}")
            return null
        }
    }

    /** The player took the offer: download (unless already here) and put the state in place. */
    fun acceptOffer(offer: StateOffer): Boolean {
        val game = offer.game
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return false
        try {
            val file = if (offer.downloaded) waiting(game)?.takeIf { it.first == offer.meta }?.second else null
            val src = file ?: download(game, offer.meta, StateReport()) ?: return false
            val ok = install(game, src, offer.meta, StateReport(), launching = true)
            clearWaiting(game)
            return ok
        } finally {
            lock.unlock()
        }
    }

    /** The player kept this device's state: that cloud state is not offered or taken again. */
    fun declineOffer(offer: StateOffer) {
        index.setDeclined(offer.game.core, offer.game.saveStem, offer.meta.sha256)
        clearWaiting(offer.game)
    }

    /**
     * The player put this device's previous state back (undo): the cloud state that was undone is
     * not taken again by itself, and the state put back is never uploaded as if it went with the
     * current save (it goes with an older one) until the next eject pairs a new state.
     */
    fun forgetUndone(game: LibraryGame) {
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return
        try {
            index.base(game.core, game.saveStem)?.let { index.setDeclined(game.core, game.saveStem, it.sha) }
            val report = StateReport()
            localIo.call {
                val stat = local.stat(game) ?: return@call
                val sha = localSha(game, stat, report, forceRead = true) ?: return@call
                index.setPair(game.core, game.saveStem, StateIndex.Pair(sha, UNDONE, stat.mtime))
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * While a game plays (the launch did not wait): look for a cloud state that changed only in the cloud (a PULL) and download
     * it, without putting it in place; the next launch offers it.
     */
    fun prefetch(game: LibraryGame, automatic: Boolean = true) {
        if (gate(automatic) != null || !StateLayout.syncable(game) || paused(game)) return
        if (!tryLock(0L)) return
        try {
            val report = StateReport()
            syncOne(game, report, stateWrittenNow = false, pullOnly = true)
        } catch (e: Exception) {
            log("cloud states prefetch failed: ${e.javaClass.simpleName}")
        } finally {
            lock.unlock()
        }
    }

    /** Counts for the first-sync plan: one listing per core folder and a stat per game. */
    fun plan(library: LibraryIndex): StatePlan {
        if (!enabled()) return StatePlan(0, 0, 0)
        var cloudOnly = 0
        var deviceOnly = 0
        var both = 0
        val byCore = library.games.filter { StateLayout.syncable(it) }.groupBy { it.core }
        for ((core, games) in byCore) {
            val remote: Set<String> = when (val r = dav.propfind(StateLayout.coreDir(core), 1)) {
                is DavOk -> r.value.filter { !it.isDir && it.size != 0L }.mapNotNull { StateLayout.stemOf(it.name) }.toSet()
                else -> emptySet()
            }
            for (g in games) {
                val here = try {
                    localIo.call { local.stat(g) } != null
                } catch (e: Exception) {
                    false
                }
                val there = g.saveStem in remote
                when {
                    here && there -> both++
                    here -> deviceOnly++
                    there -> cloudOnly++
                }
            }
        }
        return StatePlan(cloudOnly, deviceOnly, both)
    }

    // -- one game -------------------------------------------------------------------------------

    /** After an eject: this game's manual states, with its own listing. */
    private fun syncManualFor(game: LibraryGame, report: StateReport) {
        val m = manual ?: return
        if (!ManualLayout.syncable(game)) return
        val listing = m.list(game.core)
        if (listing == null) report.fail("${game.title}: manual save states: the server listing failed")
        else syncManual(game, listing, report, canPull = true)
    }

    private fun syncManual(game: LibraryGame, listing: ManualStateSync.Listing, report: StateReport, canPull: Boolean) {
        val m = manual ?: return
        val save = try {
            localIo.call { local.saveSha(game) }
        } catch (e: Exception) {
            null
        }
        m.sync(game, listing, report, canPull && !isPlaying(), save)
    }

    private fun syncOne(game: LibraryGame, report: StateReport, stateWrittenNow: Boolean, pullOnly: Boolean = false) {
        if (!StateLayout.syncable(game)) return
        try {
            val core = game.core
            val stem = game.saveStem
            val read = localIo.call {
                val save = local.saveSha(game)
                val stat = local.stat(game)
                val sha = stat?.let { localSha(game, it, report) }
                Triple(save, stat, sha)
            }
            val (save, stat, sha) = read
            if (stat != null && sha == null) return // unreadable or too big: reported
            val localSide = if (stat != null && sha != null) side(game, stat, sha, save) else null
            val first = when (val r = remote(game, dav)) {
                is Remote.Failed -> {
                    report.fail("${game.title}: ${r.failure}")
                    return
                }
                is Remote.Found -> r
                Remote.Absent -> null
            }
            val remote = (if (first != null && first.meta == null) repairPending(game, first, report) else null) ?: first
            val remoteSide = remote?.meta?.let { StateSide(it.sha256, it.size, it.madeMs, it.save) }
            var action = StateDecide.decide(localSide, remote != null, remoteSide, index.base(core, stem)?.sha, save, skewed())
            if (action == StateAction.PULL && remote?.meta?.sha256 == index.declined(core, stem)) action = StateAction.NOTHING
            // M1: the player already turned this cloud state down (launch offer or KEEP THIS DEVICE): that answer
            // stands, so it is this device's state that goes up (with the hold and S2 checks; the cloud's kept as .a-).
            if (action == StateAction.ASK && remote?.meta?.sha256 == index.declined(core, stem)) {
                // N1: the same tiny-state guard (G1) as any push.
                action = if (localSide != null && remoteSide != null && ShrinkGuard.stateShrinks(remoteSide.size, localSide.size)) {
                    StateAction.SKIP_SMALLER
                } else {
                    StateAction.PUSH
                }
            }
            if (pullOnly && action != StateAction.PULL) return
            // S-ASK / L3: a question that no longer applies (one side moved on, both are the same now, or neither goes
            // with the save) is closed; a transient skip (sidecar being written, too big, smaller) leaves it as it is.
            if (action in CLOSES_QUESTION) index.setQuestion(core, stem, null)
            when (action) {
                StateAction.NOTHING -> {}
                StateAction.RECORD_BASE -> {
                    index.setBase(core, stem, StateIndex.Base(sha!!, remote?.entry?.etag))
                    report.recorded.add(game.title)
                }
                StateAction.PUSH_NEW, StateAction.PUSH -> {
                    val hold = try {
                        saveHold(game)
                    } catch (e: Exception) {
                        "its save could not be checked"
                    }
                    // S2: the hold may have waited for the save's exit push, which can change the save (a pull):
                    // the decision above was made with the old one, so it is not acted on.
                    val saveNow = if (hold == null) localIo.call { local.saveSha(game) } else null
                    if (hold != null) {
                        report.skipped.add("${game.title}: state not uploaded: $hold")
                        log("cloud states: ${game.title} held: $hold")
                    } else if (saveNow != save) {
                        report.skipped.add("${game.title}: state not uploaded: the save changed during this sync (the next one decides again)")
                        log("cloud states: ${game.title}: save changed while the state waited; not uploaded")
                    } else {
                        push(game, localSide!!, remote, report)
                    }
                }
                StateAction.PULL -> {
                    val meta = remote!!.meta!!
                    val file = download(game, meta, report) ?: return
                    if (isPlaying() || pullOnly) {
                        keepWaiting(game, meta, file)
                        report.waiting.add(game.title)
                    } else {
                        install(game, file, meta, report, launching = false)
                    }
                }
                StateAction.SKIP_PAIRING -> report.skipped.add("${game.title}: the cloud state goes with another save")
                StateAction.SKIP_UNPAIRED_LOCAL -> if (stateWrittenNow || localSide != null) {
                    report.skipped.add("${game.title}: this device's state may be older than its save")
                }
                StateAction.SKIP_REMOTE_UNKNOWN -> report.skipped.add("${game.title}: the cloud state is being written or has no description")
                StateAction.SKIP_TOO_BIG -> report.skipped.add("${game.title}: state over ${StateLimits.MAX_STATE_BYTES shr 20} MiB")
                StateAction.UNDECIDED -> report.skipped.add("${game.title}: neither state goes with this device's save")
                StateAction.ASK -> {
                    // S-ASK: while the save itself is not clean (a question, a fresh start, its push not done) the
                    // state question waits: the save is answered first, then the state is looked at again.
                    val hold = try {
                        saveHold(game)
                    } catch (e: Exception) {
                        "its save could not be checked"
                    }
                    if (hold != null) {
                        // M3: an open question is closed while the save is not clean (it comes back once it is), so
                        // it can never be answered past the save's own question.
                        index.setQuestion(core, stem, null)
                        report.skipped.add("${game.title}: state question waits: $hold")
                    } else {
                        val m = remote!!.meta!!
                        val fresh = index.setQuestion(core, stem, StateIndex.Question(core, stem, localSide!!.sha, localSide.size, localSide.madeMs,
                            m.sha256, remote.entry.etag.orEmpty(), m.size, m.madeMs, StateMeta.clean(m.device)))
                        when (fresh) {
                            true -> {
                                report.asked.add(game.title) // M4: told once per new question
                                log("cloud states: ${game.title}: both eject states changed; the player chooses")
                            }
                            false -> report.open++
                            null -> report.skipped.add("${game.title}: the state question could not be stored") // L4
                        }
                    }
                }
                StateAction.SKIP_SMALLER -> report.skipped.add(
                    if ((localSide?.size ?: 0L) < (remoteSide?.size ?: 0L)) "${game.title}: this device's state is much smaller than the cloud's (not uploaded over it)"
                    else "${game.title}: the cloud's state is much smaller than this device's (not taken)",
                )
            }
        } catch (e: Exception) {
            report.fail("${game.title}: ${e.javaClass.simpleName}")
        }
    }

    /**
     * A stop (cancel or time cap) between an upload's PUT and its sidecar leaves a server file nobody can use. The
     * upload was recorded before the PUT: when the server file is exactly that content (the ETag's sha, else a
     * download compared by sha-256) the missing sidecar is written now. Anything else is someone else's file: the
     * record is dropped and the usual rules apply.
     */
    private fun repairPending(game: LibraryGame, remote: Remote.Found, report: StateReport): Remote.Found? {
        val core = game.core
        val stem = game.saveStem
        val p = index.pending(core, stem) ?: return null
        val etag = remote.entry.etag
        if (etag == null || etag == p.prevEtag || (remote.entry.size >= 0 && remote.entry.size != p.size)) {
            if (etag != null && etag != p.prevEtag) index.setPending(core, stem, null) // another size: not ours
            return null
        }
        val shaInTag = CloudLayout.shaFromEtag(etag)
        val ours = if (shaInTag != null) shaInTag == p.sha else {
            val tmp = tempFile("repair")
            try {
                val r = transfer.getToFile(StateLayout.file(core, stem), tmp, StateLimits.MAX_STATE_BYTES)
                if (r is DavFailure) return null // try again next run
                sha256Of(tmp) == p.sha
            } catch (e: IOException) {
                return null
            } finally {
                tmp.delete()
            }
        }
        if (!ours) {
            index.setPending(core, stem, null)
            return null
        }
        val meta = StateMeta(p.sha, p.size, etag, p.madeMs, StateMeta.clean(CloudLayout.safeDevice(safe { deviceName() })),
            StateMeta.clean(appVersion), core, p.paired)
        if (!putMeta(game, meta, remote)) {
            report.fail("${game.title}: the state description was not written")
            return null
        }
        index.setBase(core, stem, StateIndex.Base(p.sha, etag))
        index.setPending(core, stem, null)
        report.pushed.add(game.title)
        log("eject state sidecar repaired after an interrupted upload: ${game.title}")
        return when (val r = remote(game, dav)) {
            is Remote.Found -> r
            else -> null
        }
    }

    /** The local side: its pairing from the eject record, else inferred, else unknown. */
    private fun side(game: LibraryGame, stat: LocalStateStat, sha: String, save: String?): StateSide {
        val pair = index.pair(game.core, game.saveStem)?.takeIf { it.stateSha == sha }
        if (pair != null) return StateSide(sha, stat.size, pair.madeMs, pair.save)
        val inferred = if (save != null && local.stateMatchesSave(game, stat)) save else null
        return StateSide(sha, stat.size, stat.mtime, inferred)
    }

    /** A cloud state worth offering at launch: a PULL by the decision table (only the cloud changed) and not declined. */
    private fun offerable(localSide: StateSide?, meta: StateMeta, game: LibraryGame, save: String): Boolean {
        if (meta.core != game.core) return false
        if (index.declined(game.core, game.saveStem) == meta.sha256) return false
        val action = StateDecide.decide(localSide, true, StateSide(meta.sha256, meta.size, meta.madeMs, meta.save),
            index.base(game.core, game.saveStem)?.sha, save, skewed())
        return action == StateAction.PULL
    }

    /** The local state's sha (cached by size + mtime; read when they changed or [forceRead]). */
    private fun localSha(game: LibraryGame, stat: LocalStateStat, report: StateReport, forceRead: Boolean = false): String? {
        if (stat.size > StateLimits.MAX_STATE_BYTES) {
            report.skipped.add("${game.title}: state over ${StateLimits.MAX_STATE_BYTES shr 20} MiB")
            return null
        }
        val cached = index.hash(game.core, game.saveStem)
        if (!forceRead && cached != null && stat.mtime > 0 && cached.size == stat.size && cached.mtime == stat.mtime) return cached.sha
        val tmp = tempFile("hash")
        try {
            if (!local.copyTo(game, tmp)) return null
            val sha = sha256Of(tmp)
            index.setHash(game.core, game.saveStem, StateIndex.Hash(stat.size, stat.mtime, sha))
            return sha
        } catch (e: IOException) {
            report.fail("${game.title}: this device's state could not be read")
            return null
        } finally {
            tmp.delete()
        }
    }

    // -- server ---------------------------------------------------------------------------------

    private sealed class Remote {
        object Absent : Remote()
        class Found(val entry: DavEntry, val meta: StateMeta?, val metaEtag: String?, val metaPresent: Boolean) : Remote()
        class Failed(val failure: DavFailure) : Remote()
    }

    /**
     * The remote state: stat of the file, then its sidecar. [Remote.Found.meta] is null unless the
     * sidecar describes exactly this file (same ETag and size, the same core, and the same sha
     * when the ETag carries one).
     */
    private fun remote(game: LibraryGame, client: WebDavApi): Remote {
        val path = StateLayout.file(game.core, game.saveStem)
        val entry = when (val s = client.stat(path)) {
            is DavOk -> if (s.value.isDir) return Remote.Absent else s.value
            is DavFailure.NotFound -> return Remote.Absent
            is DavFailure -> return Remote.Failed(s)
        }
        if (entry.size == 0L) return Remote.Absent
        val metaPath = StateLayout.meta(game.core, game.saveStem)
        return when (val m = client.get(metaPath, StateLimits.MAX_META_BYTES)) {
            is DavOk -> {
                val meta = StateMeta.parse(m.value.bytes)?.takeIf { meta ->
                    entry.etag != null && meta.etag == entry.etag && (entry.size < 0 || meta.size == entry.size) &&
                        meta.core == game.core &&
                        (CloudLayout.shaFromEtag(entry.etag)?.let { it == meta.sha256 } ?: true)
                }
                Remote.Found(entry, meta, m.value.etag, true)
            }
            is DavFailure.NotFound -> Remote.Found(entry, null, null, false)
            is DavFailure.TooLarge -> Remote.Found(entry, null, null, true)
            is DavFailure -> Remote.Failed(m)
        }
    }

    private fun push(game: LibraryGame, side: StateSide, remote: Remote.Found?, report: StateReport) {
        val core = game.core
        val stem = game.saveStem
        val tmp = tempFile("up")
        try {
            val copied = localIo.call { local.copyTo(game, tmp) }
            if (!copied) return
            val sha = sha256Of(tmp)
            if (sha != side.sha) {
                report.skipped.add("${game.title}: the state changed during the sync")
                return
            }
            val condition = if (remote == null) PutCondition.CreateOnly
            else PutCondition.IfMatch(remote.entry.etag ?: run {
                report.skipped.add("${game.title}: the server sent no ETag for the cloud state")
                return
            })
            val client = transfer
            // E ii: the cloud's state is kept under an immutable name before it is replaced.
            if (remote != null && !keepReplaced(game, remote, client, report)) return
            val madeMs = side.madeMs.takeIf { it > 0 } ?: clock()
            val paired = side.pairedSave ?: StateMeta.NO_SAVE
            index.setPending(core, stem, StateIndex.Pending(sha, tmp.length(), madeMs, paired, remote?.entry?.etag.orEmpty()))
            var put = client.putFile(StateLayout.file(core, stem), tmp, condition)
            if (put is DavFailure.Conflict) {
                client.mkdirs(StateLayout.coreDir(core))
                put = client.putFile(StateLayout.file(core, stem), tmp, condition)
            }
            val putEtag = when (put) {
                is DavOk -> put.value.etag
                is DavFailure.PreconditionFailed -> {
                    index.setPending(core, stem, null)
                    report.skipped.add("${game.title}: the cloud state changed during the sync")
                    return
                }
                is DavFailure -> {
                    // A cut-off request may still have reached the server: the pending record stays and the next
                    // run checks the server file against it (it never trusts it without comparing the content).
                    report.fail("${game.title}: upload failed ($put)")
                    return
                }
            }
            // G3: one PROPFIND of the file (never a download: states are large) must show this
            // device's size and the ETag the PUT returned (and the sha when the ETag carries one).
            // Until it does, no sidecar is written (other devices skip the file) and no base.
            val seen = when (val st = client.stat(StateLayout.file(core, stem))) {
                is DavOk -> st.value
                is DavFailure -> {
                    report.fail("${game.title}: the uploaded state could not be checked ($st)")
                    return
                }
            }
            UploadCheck.stateProblem(sha, tmp.length(), putEtag, seen)?.let { why ->
                report.fail("${game.title}: state uploaded, but $why; not recorded")
                return
            }
            val etag = putEtag ?: seen.etag
            if (etag == null) {
                report.fail("${game.title}: the server sent no ETag for the uploaded state")
                return
            }
            val meta = StateMeta(sha, tmp.length(), etag, madeMs,
                StateMeta.clean(CloudLayout.safeDevice(safe { deviceName() })), StateMeta.clean(appVersion), core, paired)
            if (!putMeta(game, meta, remote)) {
                // The state is up but the sidecar is not: other devices skip it until the next push.
                report.fail("${game.title}: the state description was not written")
                return
            }
            // G3: the sidecar is small: read it back whole.
            val metaBack = dav.get(StateLayout.meta(core, stem), StateLimits.MAX_META_BYTES)
            if (metaBack !is DavOk || StateMeta.parse(metaBack.value.bytes) != meta) {
                report.fail("${game.title}: the state description could not be read back as written; not recorded")
                return
            }
            index.setBase(core, stem, StateIndex.Base(sha, etag))
            index.setPending(core, stem, null)
            report.pushed.add(game.title)
            putPicture(game, sha)
        } catch (e: IOException) {
            report.fail("${game.title}: ${e.javaClass.simpleName}")
        } finally {
            tmp.delete()
        }
    }

    /**
     * 3.0.20 (E ii): server-side COPY (Overwrite: F) of the cloud's eject state and its sidecar to
     * [StateLayout.kept]. The name carries the content's sha, so "already there" (412) means
     * "already kept". The copy is then checked by one PROPFIND (its size, and the sha when the
     * ETag carries one); anything else is a failure and the push does not happen. True when kept.
     */
    private fun keepReplaced(game: LibraryGame, remote: Remote.Found, client: WebDavApi, report: StateReport): Boolean {
        val meta = remote.meta ?: run {
            report.skipped.add("${game.title}: the cloud state has no description; not replaced")
            return false
        }
        val from = StateLayout.file(game.core, game.saveStem)
        val to = StateLayout.kept(game.core, game.saveStem, meta.sha256)
        fun copy(src: String, dst: String): DavResult<Unit> {
            var r = client.copy(src, dst, overwrite = false)
            if (r is DavFailure.Conflict) {
                client.mkdirs(StateLayout.coreDir(game.core))
                r = client.copy(src, dst, overwrite = false)
            }
            return r
        }
        when (val r = copy(from, to)) {
            is DavOk, is DavFailure.PreconditionFailed -> {}
            is DavFailure.NotFound -> return true // gone meanwhile: the If-Match upload then fails on its own
            is DavFailure -> {
                report.fail("${game.title}: the cloud state could not be kept before replacing it ($r); not uploaded")
                return false
            }
        }
        val seen = client.stat(to).valueOrNull()
        val shaInTag = CloudLayout.shaFromEtag(seen?.etag)
        if (seen == null || seen.isDir || (seen.size >= 0 && seen.size != meta.size) || (shaInTag != null && shaInTag != meta.sha256)) {
            report.fail("${game.title}: the kept copy of the cloud state does not match it; not uploaded")
            return false
        }
        if (remote.metaPresent) {
            when (val r = copy(StateLayout.meta(game.core, game.saveStem), to + StateLayout.META_SUFFIX)) {
                is DavOk, is DavFailure.PreconditionFailed, is DavFailure.NotFound -> {}
                is DavFailure -> log("cloud states: the kept state's description was not copied: $r")
            }
        }
        log("cloud states: ${game.title}: the replaced cloud state is kept as ${to.substringAfterLast('/')}")
        return true
    }

    // -- 3.0.20 (S-ASK) questions ---------------------------------------------------------------

    /** The open eject-state questions (persisted). */
    fun questions(): List<StateIndex.Question> = index.questions()

    /** M5: closes a question (its game left the library); the next sync asks again if it still applies. */
    fun closeQuestion(core: String, stem: String) {
        index.setQuestion(core, stem, null)
    }

    sealed class StateResolve {
        object Done : StateResolve()

        /** One side changed since the question was asked; it was closed and the next sync looks again. */
        object Stale : StateResolve()

        data class Failed(val message: String) : StateResolve()
    }

    /**
     * Applies the player's answer to [q] for [game]: [keepCloud] downloads and installs the cloud's eject state (this
     * device's is kept in the autosave backups first, inside the install); otherwise this device's is uploaded (the
     * cloud's is kept as the immutable `.a-<sha>` copy first). Both sides are looked at again first: anything that
     * differs from the question closes it (Stale).
     */
    fun resolveQuestion(game: LibraryGame, q: StateIndex.Question, keepCloud: Boolean): StateResolve {
        if (isPlaying()) return StateResolve.Failed("a game is running")
        // M3/N2: never past the save's own question (or a fresh start / an exit push still running): checked before
        // the lock, again once it is taken, and again right before anything is written.
        fun holdNow(): String? = try {
            saveHold(game)
        } catch (e: Exception) {
            "its save could not be checked"
        }
        holdNow()?.let { return StateResolve.Failed("state question waits: $it") }
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return StateResolve.Failed("a state sync is running")
        try {
            holdNow()?.let { return StateResolve.Failed("state question waits: $it") }
            val core = game.core
            val stem = game.saveStem
            val report = StateReport()
            val (save, stat, sha) = localIo.call {
                val sv = local.saveSha(game)
                val st = local.stat(game)
                Triple(sv, st, st?.let { localSha(game, it, report, forceRead = true) })
            }
            val localSide = if (stat != null && sha != null) side(game, stat, sha, save) else null
            val remote = when (val r = remote(game, dav)) {
                is Remote.Found -> r
                is Remote.Failed -> return StateResolve.Failed(r.failure.toString())
                Remote.Absent -> null
            }
            val remoteSide = remote?.meta?.let { StateSide(it.sha256, it.size, it.madeMs, it.save) }
            val action = StateDecide.decide(localSide, remote != null, remoteSide, index.base(core, stem)?.sha, save, skewed())
            if (action != StateAction.ASK || localSide?.sha != q.localSha || remoteSide?.sha != q.remoteSha) {
                index.setQuestion(core, stem, null)
                return StateResolve.Stale
            }
            if (keepCloud) {
                val meta = remote!!.meta!!
                val file = download(game, meta, report) ?: return StateResolve.Failed(report.errors.firstOrNull() ?: report.skipped.firstOrNull() ?: "download failed")
                try {
                    // N2: the download can take a while: the save must still be clean and the same.
                    holdNow()?.let { return StateResolve.Failed("state question waits: $it") }
                    if (localIo.call { local.saveSha(game) } != save) {
                        index.setQuestion(core, stem, null)
                        return StateResolve.Stale
                    }
                    if (!install(game, file, meta, report, launching = false)) {
                        return StateResolve.Failed(report.errors.firstOrNull() ?: report.skipped.firstOrNull() ?: "not put in place")
                    }
                } finally {
                    // the downloaded temp file never stays behind (a throwing save read included)
                    if (file.exists()) file.delete()
                }
            } else {
                // M3 / S2 / N2: the save must still be clean and the one the decision was made with.
                holdNow()?.let { return StateResolve.Failed("state question waits: $it") }
                if (localIo.call { local.saveSha(game) } != save) {
                    index.setQuestion(core, stem, null)
                    return StateResolve.Stale
                }
                push(game, localSide!!, remote, report)
                if (game.title !in report.pushed) {
                    return StateResolve.Failed(report.errors.firstOrNull() ?: report.skipped.firstOrNull() ?: "upload failed")
                }
                // M2: the cloud state the player turned down is not offered or asked about again.
                index.setDeclined(core, stem, q.remoteSha)
            }
            // M2: a cloud state downloaded earlier for the launch offer is moot now, whichever was chosen.
            clearWaiting(game)
            index.setQuestion(core, stem, null)
            log("cloud states: ${game.title}: question answered (${if (keepCloud) "cloud" else "this device"})")
            return StateResolve.Done
        } catch (e: Exception) {
            return StateResolve.Failed(e.javaClass.simpleName)
        } finally {
            lock.unlock()
        }
    }

    /** 3.0.20 (H): best effort, create-only: the state's picture for the CHOOSE A SAVE cards of other devices. */
    private fun putPicture(game: LibraryGame, stateSha: String) {
        try {
            val png = localIo.call { local.picture(game) } ?: return
            if (png.isEmpty() || png.size > StateLayout.MAX_PICTURE_BYTES) return
            when (val r = dav.put(StateLayout.picture(game.core, game.saveStem, stateSha), png, PutCondition.CreateOnly)) {
                is DavOk, is DavFailure.PreconditionFailed -> {}
                is DavFailure -> log("cloud states: picture of ${game.title} not uploaded: $r")
            }
        } catch (e: Exception) {
            log("cloud states: picture of ${game.title} skipped: ${e.javaClass.simpleName}")
        }
    }

    /**
     * 3.0.20 CLOUD COPIES: the game's states on the server (eject state first, then manual ones newest first), each
     * with its sidecar when it describes the file, and where its picture would be. Read only (one PROPFIND and one
     * small GET per state).
     */
    fun listStateCopies(game: LibraryGame): DavResult<List<StateCopy>> {
        if (!StateLayout.syncable(game)) return DavOk(emptyList())
        val entries = when (val r = dav.propfind(StateLayout.coreDir(game.core), 1)) {
            is DavOk -> r.value
            is DavFailure.NotFound -> return DavOk(emptyList())
            is DavFailure -> return r
        }
        val out = ArrayList<StateCopy>()
        // U6: newest first BEFORE the cut (the eject state first, then manual states by server time).
        val found = CloudCopies.states(game.saveStem, game.core, entries).sortedWith(compareBy<kotlin.Pair<DavEntry, Boolean>> { it.second }.thenByDescending { it.first.mtime })
        for ((e, manual) in found.take(MAX_LISTED_STATES)) {
            val meta = (dav.get(e.path + StateLayout.META_SUFFIX, StateLimits.MAX_META_BYTES) as? DavOk)?.value?.bytes
                ?.let { StateMeta.parse(it) }
                ?.takeIf { m -> m.core == game.core && (e.size < 0 || m.size == e.size) && (e.etag == null || m.etag == e.etag) }
            val picture = when {
                manual -> e.path + ".png"
                meta != null -> StateLayout.picture(game.core, game.saveStem, meta.sha256)
                else -> null
            }
            out.add(StateCopy(e.path, manual, e.size, meta, picture))
        }
        return DavOk(out.sortedWith(compareBy<StateCopy> { it.manual }.thenByDescending { it.meta?.madeMs ?: 0L }))
    }

    /** 3.0.20 CLOUD COPIES: [copy] into a manual slot (see [ManualStateSync.pullByHand]); the slot, or why not. */
    fun pullStateCopy(game: LibraryGame, copy: StateCopy, allowUnknownRom: Boolean = false): Pair<String?, String?> {
        val m = manual ?: return null to "manual save states are not set up on this device"
        val meta = copy.meta ?: return null to "it has no description on the server (still being uploaded?)"
        if (isPlaying()) return null to "a game is running"
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return null to "a state sync is running"
        try {
            return m.pullByHand(game, copy.path, meta, copy.picturePath, allowUnknownRom)
        } finally {
            lock.unlock()
        }
    }

    /** A picture of a listed state (best effort, short limits): null when there is none. */
    fun statePicture(path: String): ByteArray? = try {
        (dav.withTimeouts(DavTimeouts(2_000, 2_000, 4_000L)).get(path, StateLayout.MAX_PICTURE_BYTES) as? DavOk)?.value?.bytes?.takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        null
    }

    /** 3.0.20 (H): who made the cloud's eject state and its picture, when that state goes with [saveSha]. */
    data class CopyInfo(val device: String?, val picture: ByteArray?)

    /**
     * 3.0.20 (H): for the CHOOSE A SAVE card of the cloud copy (main save sha [remoteSaveSha]): the cloud eject
     * state's sidecar, and its picture when the state was taken with exactly that save (cores with only an .srm:
     * the pairing hash is the .srm's sha). Read only, short time limits, never throws; null fields = unknown.
     */
    fun cloudCopyInfo(game: LibraryGame, remoteSaveSha: String?): CopyInfo {
        return try {
            if (!StateLayout.syncable(game)) return CopyInfo(null, null)
            val quick = dav.withTimeouts(DavTimeouts(2_000, 2_000, 4_000L))
            val meta = (quick.get(StateLayout.meta(game.core, game.saveStem), StateLimits.MAX_META_BYTES) as? DavOk)
                ?.value?.bytes?.let { StateMeta.parse(it) } ?: return CopyInfo(null, null)
            val paired = remoteSaveSha != null && StatePairing.exts(game.core).size == 1 && meta.save == remoteSaveSha
            if (!paired) return CopyInfo(null, null)
            val png = (quick.get(StateLayout.picture(game.core, game.saveStem, meta.sha256), StateLayout.MAX_PICTURE_BYTES) as? DavOk)
                ?.value?.bytes?.takeIf { it.isNotEmpty() }
            CopyInfo(meta.device.ifEmpty { null }, png)
        } catch (e: Exception) {
            CopyInfo(null, null)
        }
    }

    /**
     * The sidecar: create-only when new, else If-Match on the one seen. A 412 means someone else wrote it first:
     * give up (the next run reads theirs); a newer sidecar is never overwritten.
     */
    private fun putMeta(game: LibraryGame, meta: StateMeta, remote: Remote.Found?): Boolean {
        val path = StateLayout.meta(game.core, game.saveStem)
        val bytes = meta.format().toByteArray(Charsets.UTF_8)
        val present = remote?.metaPresent == true
        val condition = if (!present) PutCondition.CreateOnly else PutCondition.IfMatch(remote?.metaEtag ?: return false)
        return dav.put(path, bytes, condition) is DavOk
    }

    /** Downloads the remote state into a temp file and checks it is what the sidecar says. */
    private fun download(game: LibraryGame, meta: StateMeta, report: StateReport): File? {
        val tmp = tempFile("down")
        val r = transfer.getToFile(StateLayout.file(game.core, game.saveStem), tmp, StateLimits.MAX_STATE_BYTES)
        when (r) {
            is DavFailure -> {
                tmp.delete()
                report.fail("${game.title}: download failed ($r)")
                return null
            }
            is DavOk -> {
                val sha = try {
                    sha256Of(tmp)
                } catch (e: IOException) {
                    null
                }
                if (sha != meta.sha256 || tmp.length() != meta.size || (r.value.etag != null && r.value.etag != meta.etag)) {
                    tmp.delete()
                    report.skipped.add("${game.title}: the cloud state changed during the download")
                    return null
                }
                return tmp
            }
        }
    }

    /** Puts a downloaded state in place (local backup first, inside [LocalStates.install]). */
    private fun install(game: LibraryGame, file: File, meta: StateMeta, report: StateReport, launching: Boolean): Boolean {
        try {
            val done = localIo.call {
                // Nothing is put in place while a game runs (the launch itself is allowed).
                if (!launching && isPlaying()) return@call false
                // Re-check right before writing: the save must still be the one the state goes with.
                if (local.saveSha(game) != meta.save) {
                    report.skipped.add("${game.title}: the save changed; the cloud state was not used")
                    return@call false
                }
                local.install(game, file, meta.sha256, meta.save)
                local.stat(game)?.let { index.setHash(game.core, game.saveStem, StateIndex.Hash(it.size, it.mtime, meta.sha256)) }
                true
            }
            if (!done) {
                if (!launching && isPlaying()) {
                    keepWaiting(game, meta, file)
                    report.waiting.add(game.title)
                }
                return false
            }
            index.setBase(game.core, game.saveStem, StateIndex.Base(meta.sha256, meta.etag))
            index.setPair(game.core, game.saveStem, StateIndex.Pair(meta.sha256, meta.save, meta.madeMs))
            report.pulled.add(game.title)
            return true
        } catch (e: Exception) {
            report.fail("${game.title}: the cloud state was not put in place (${e.javaClass.simpleName})")
            return false
        } finally {
            file.delete()
        }
    }

    // -- downloaded, not yet installed ----------------------------------------------------------

    private fun waitingDir(game: LibraryGame) = File(workDir, "incoming/${game.core}")
    private fun waitingFile(game: LibraryGame) = File(waitingDir(game), StateLayout.fileName(game.saveStem))
    private fun waitingMeta(game: LibraryGame) = File(waitingDir(game), StateLayout.fileName(game.saveStem) + StateLayout.META_SUFFIX)

    private fun keepWaiting(game: LibraryGame, meta: StateMeta, file: File) {
        try {
            waitingDir(game).mkdirs()
            val target = waitingFile(game)
            Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            waitingMeta(game).writeText(meta.format(), Charsets.UTF_8)
        } catch (e: IOException) {
            file.delete()
        }
    }

    private fun waiting(game: LibraryGame): kotlin.Pair<StateMeta, File>? {
        val f = waitingFile(game)
        val m = waitingMeta(game)
        if (!f.isFile || !m.isFile) return null
        val meta = try {
            StateMeta.parse(m.readBytes())
        } catch (e: IOException) {
            null
        } ?: return null
        return meta to f
    }

    private fun clearWaiting(game: LibraryGame) {
        waitingFile(game).delete()
        waitingMeta(game).delete()
    }

    // -- helpers --------------------------------------------------------------------------------

    private fun tempFile(kind: String): File {
        val dir = File(workDir, "tmp").apply { mkdirs() }
        return File.createTempFile("state-$kind-", ".part", dir)
    }

    private fun tryLock(waitMs: Long): Boolean = try {
        lock.tryLock(waitMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private inline fun safe(block: () -> String): String = try {
        block()
    } catch (e: Exception) {
        ""
    }

    companion object {
        /** L3: the actions that close an open eject-state question (anything else is transient and leaves it). */
        private val CLOSES_QUESTION = setOf(
            StateAction.RECORD_BASE, StateAction.PUSH, StateAction.PUSH_NEW, StateAction.PULL, StateAction.NOTHING, StateAction.UNDECIDED,
        )

        /** CLOUD COPIES lists at most this many states per game (the eject one and the newest manual ones). */
        const val MAX_LISTED_STATES = 12

        /** The pairing of a state put back by undo: never equal to a save's sha, so never uploaded as current. */
        const val UNDONE = "undone"

        /** sha256 hex of a file, streamed. */
        fun sha256Of(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            val hex = "0123456789abcdef"
            val sb = StringBuilder(64)
            for (b in md.digest()) {
                val v = b.toInt() and 0xff
                sb.append(hex[v shr 4]).append(hex[v and 15])
            }
            return sb.toString()
        }
    }
}
