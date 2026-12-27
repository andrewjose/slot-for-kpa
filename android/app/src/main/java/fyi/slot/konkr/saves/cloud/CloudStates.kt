package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.AtomicText
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.sha256Hex
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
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

    /** ST5: how long a launch waits for a run that is stopping for it. */
    const val LAUNCH_LOCK_WAIT_MS: Long = 5_000L

    /** ST5: a launch's state check has at least this long, whatever the save check used. */
    const val LAUNCH_MIN_MS: Long = 2_000L

    /** ST5: a newer state is downloaded for at most this long before the launch says that it is not here. */
    const val LAUNCH_DOWNLOAD_MS: Long = 15_000L

    /** A folder's listing answers for a game with nothing to do for at most this long; then its own file is asked for. */
    const val LISTING_FRESH_MS: Long = 60_000L

    /** How long a look at the state folders is used, how often a pass takes one, and for how few games none is taken. */
    const val SURVEY_FRESH_MS: Long = 30_000L
    const val SURVEY_TAKES: Int = 4
    const val SURVEY_MIN_GAMES: Int = 8

    /** ST7: an announcement older than this (server time) is ignored. */
    const val ANNOUNCED_MS: Long = 14L * 24 * 60 * 60 * 1000

    /**
     * With the states sync off: a game that was opened and ejected within this long, without a save, was looked at, not
     * played on ([CloudStates.noteLaunch]).
     */
    const val BRIEF_SITTING_MS: Long = 60_000L

    /** A state on the server without a description for this long (server time) is not being written any more. */
    const val NO_DESCRIPTION_MS: Long = 10L * 60 * 1000

    /** ST7: the announcement is a small request that must get out before the device sleeps. */
    val ANNOUNCE = DavTimeouts(connectMillis = 5_000, readMillis = 5_000, totalMillis = 10_000L)
}

/** Server paths for states. */
internal object StateLayout {
    const val DIR = "_states"
    const val EXT = "state.auto"
    const val META_SUFFIX = ".meta"

    fun coreDir(core: String): String = "${CloudLayout.ROOT}/$DIR/$core"

    fun file(core: String, stem: String): String = "${coreDir(core)}/$stem.$EXT"

    fun meta(core: String, stem: String): String = file(core, stem) + META_SUFFIX

    /** ST7: a device names the state it is about to send here, before it sends it ([CloudStates.announce]). */
    const val NEXT_SUFFIX = ".next"

    fun next(core: String, stem: String): String = file(core, stem) + NEXT_SUFFIX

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
    /** ST8: the disc (from 0) in the drive when the state was made; null for a game on one disc, or not known. */
    val disc: Int? = null,
    /**
     * Round B: the slot (0..9) a manual state was in when it was uploaded. For information, and the mark of a build that
     * knows the [SlotTable]; null in what 3.2.0 or older sent.
     */
    val slot: Int? = null,
) {
    /** ST8: both ROMs are known and they are not the same one. */
    fun otherRom(mine: String?): Boolean = mine != null && mine != RomIdentity.NONE && rom != RomIdentity.NONE && rom != mine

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
        if (disc != null) append("disc=").append(disc).append('\n')
        if (slot != null) append("slot=").append(slot).append('\n')
    }

    companion object {
        const val HEADER = "slot-state-meta 1"

        /** ST7: the `etag=` of an announced state: there is no file yet. */
        const val NO_ETAG = "-"

        /** ST7: the content of an announcement that was taken back (it parses as none). */
        val WITHDRAWN: ByteArray = "slot-state-next none\n".toByteArray(Charsets.UTF_8)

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
            val disc = map["disc"]?.toIntOrNull()?.takeIf { it in 0..99 }
            val slot = map["slot"]?.toIntOrNull()?.takeIf { it in SlotTable.SLOTS }
            return StateMeta(sha, size, etag, made, map["device"].orEmpty(), map["app"].orEmpty(), core, save, rom, disc, slot)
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
 *  - Nestopia writes the one (.srm, a cartridge) or the other (.sav, a disk): without a .sav it is as for a core with
 *    only `.srm`, so what was written before slot. knew the .sav still matches.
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
    fun combine(core: String, files: Map<String, ByteArray?>): String =
        combineShas(core, files.mapValues { (_, b) -> b?.takeIf { it.isNotEmpty() }?.let { sha256Hex(it) } })

    /** The same from the sha256 of each file (missing key or null: no such file, or an empty one). */
    fun combineShas(core: String, shas: Map<String, String?>): String {
        val exts = exts(core)
        if (exts.size == 1 || (core == "Nestopia" && shas["sav"] == null)) return shas[SaveKinds.PRIMARY_EXT] ?: StateMeta.NO_SAVE
        val parts = exts.map { ext -> ext to shas[ext] }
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
 * The one-shot marker slot. leaves in `Saves/<id>.<core>.cloud-state.once` when it puts a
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

/**
 * Tells a device's own announcement from another device's, also after slot was installed again (its index is gone then,
 * and two devices can have the same name). One more line, `install=`, in the announcement only; older builds ignore it.
 * It holds a hash of the id Android gives this app on this device: no permission is needed, it is another one for every
 * app maker and after a factory reset, and the id can't be had back from it.
 */
internal object DeviceTag {
    private const val KEY = "install="
    private val TAG = Regex("[0-9a-f]{24}")

    /** Null without an id. [app]: the package, for two builds of slot side by side. */
    fun of(androidId: String?, app: String): String? =
        androidId?.trim()?.takeIf { it.isNotEmpty() }?.let { sha256Hex("slot-install\n$app\n$it".toByteArray(Charsets.UTF_8)).take(24) }

    fun line(tag: String?): String = if (tag == null) "" else "$KEY$tag\n"

    /** The tag of the announcement [bytes], or null. */
    fun read(bytes: ByteArray): String? =
        String(bytes, Charsets.UTF_8).lineSequence().map { it.trim() }.firstOrNull { it.startsWith(KEY) }?.removePrefix(KEY)?.takeIf { TAG.matches(it) }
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

/** Why a save state is left as it is, as said once at a launch. [code] is its line in the index (LEAVE IT's set). */
internal enum class StateLeftKind(val code: String) { OTHER_SAVE("said-pair"), NOT_KNOWN("said-unknown"), NO_DESCRIPTION("said-nodesc") }

/** A game whose save state was left alone, and the content of the state that was. */
internal data class StateLeft(val game: LibraryGame, val kind: StateLeftKind, val sha: String)

/** One side's state for [StateDecide]. [madeMs] 0 = unknown. [pairedSave] null = unknown. */
internal data class StateSide(val sha: String, val size: Long, val madeMs: Long, val pairedSave: String?)

internal object StateDecide {
    /**
     * What there is to tell the player about an [action] that leaves a state alone, and which state: null when there is
     * nothing (also for "may be older than its save", which the next eject puts right without anyone's help).
     */
    fun leftKind(action: StateAction, save: String?, local: StateSide?, remote: StateSide?): Pair<StateLeftKind, String>? = when {
        action == StateAction.SKIP_PAIRING && save != null && remote != null -> StateLeftKind.OTHER_SAVE to remote.sha
        (action == StateAction.SKIP_UNPAIRED_LOCAL || action == StateAction.UNDECIDED) && local != null && local.pairedSave == null ->
            StateLeftKind.NOT_KNOWN to local.sha
        action == StateAction.UNDECIDED && remote != null -> StateLeftKind.OTHER_SAVE to remote.sha
        else -> null
    }

    /**
     * The action when [decide] gives it whatever the save is, else null: nothing on either side, or the same content on
     * both. The save then need not be read.
     */
    fun withoutSave(local: StateSide?, remotePresent: Boolean, remote: StateSide?): StateAction? = when {
        local == null && !remotePresent -> StateAction.NOTHING
        local != null && remote != null && local.size <= StateLimits.MAX_STATE_BYTES &&
            remote.size <= StateLimits.MAX_STATE_BYTES && local.sha == remote.sha -> StateAction.RECORD_BASE
        else -> null
    }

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
     * | L     | R      | both changed / no base, only R with it | PULL; ASK when it is not known which save L goes with |
     * | L     | R      | both changed / no base, neither        | UNDECIDED            |
     * | L     | R      | the winner is tiny, the loser not (G1) | SKIP_SMALLER         |
     *
     * Times and [clockSkewed] decide nothing since 3.0.20 (the parameter is kept for the call sites): both changed
     * and both paired asks even with a bad clock.
     *
     * "Pairing": a state carries the battery save it was taken with. A cloud state is only
     * taken when this device's save is exactly that save (so loading the state cannot roll the
     * save back), and only a state known to go with this device's current save is uploaded.
     * A local state nothing is known about ([StateSide.pairedSave] null: put back by RESTORE AUTOSAVE or an undo, or
     * from before the sync) is never uploaded, and never replaced without the player's word.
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

    /**
     * May this device's state replace a cloud state that its own device never described (it uploaded the file and not the
     * sidecar)? The caller has made sure that this is a normal run, that the file is not this device's own upload and
     * that no announcement describes it; it keeps the cloud's state first and uploads only over the file it looked at.
     * All of these must hold:
     *  - the server names the content ([etagSha]), so that the kept copy can be checked, and it is another one;
     *  - the file has been there for [StateLimits.NO_DESCRIPTION_MS] by the server's clock ([ageMs]; null: not known);
     *  - the state here goes with the save that is here now, and is newer than the last synced one: a device with nothing
     *    new never replaces;
     *  - it is not tiny next to the cloud's (G1).
     */
    fun replacesAbandoned(local: StateSide?, save: String?, baseSha: String?, remoteSize: Long, etagSha: String?, ageMs: Long?): Boolean {
        if (local == null || save == null || local.pairedSave != save || local.sha == baseSha) return false
        if (etagSha == null || etagSha == local.sha) return false
        if (ageMs == null || ageMs < StateLimits.NO_DESCRIPTION_MS) return false
        return remoteSize > 0L && !ShrinkGuard.stateShrinks(remoteSize, local.size)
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
            remotePaired && local.pairedSave == null -> StateAction.ASK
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
     * For a state not seen at an eject: true when, by the file times, it may have been made with the current save
     * (no "state older than the save" guard, and it is not older than the save file). A file time proves nothing (a
     * restore makes an old state new): this is only good for asking more often and for a picture, never for sending or
     * taking a state.
     */
    fun stateMatchesSave(game: LibraryGame, state: LocalStateStat): Boolean

    /**
     * Puts [src] (sha [sha]) in place as the resume state, taken with save [save]. The current
     * one is kept first as a local backup (undo). Throws [IOException] when anything fails; the
     * previous state is then put back.
     */
    fun install(game: LibraryGame, src: File, sha: String, save: String)

    /** ST8: the disc (from 0) the next launch starts with; null for a game that is not on several discs. */
    fun disc(game: LibraryGame): Int? = null

    /** ST8: makes [disc] the one the next launch starts with. Throws [IOException] when it cannot be stored. */
    fun setDisc(game: LibraryGame, disc: Int) {}

    /**
     * ST8: the game's [RomIdentity] when it is known already ([RomIdentityCache]), else null. Never reads the ROM:
     * neither an upload nor a launch waits for that.
     */
    fun knownRomIdentity(game: LibraryGame): String? = null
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

    /** The name of a backup of the state of [stem] made at [ms]. */
    fun name(stem: String, ms: Long, why: String): String = "$stem.$ms-$why.${StateLayout.EXT}"

    /** Whether [name] is a backup of [stem] itself: "Super Mario Bros" is also how "Super Mario Bros. 3" begins. */
    fun isOf(stem: String, name: String): Boolean =
        name.startsWith("$stem.") && MADE.matches(name.substring(stem.length + 1))

    private val MADE = Regex("[0-9]{10,}-[a-z-]+" + Regex.escape("." + StateLayout.EXT))
}

// ---------------------------------------------------------------------------------------------
// Persistent index
// ---------------------------------------------------------------------------------------------

/** A game as the state engine knows it (it may not be in the library any more). */
internal data class StateId(val core: String, val stem: String)

/**
 * Per game (core + stem): the base (the state content both sides had at the last state sync,
 * with the remote ETag then), the pairing learned at an eject (state sha -> save sha, when),
 * a local sha cache keyed by size+mtime, and cloud states the player turned down. Tied to one
 * account ([account]); another account starts empty. Thread-safe; tab-separated file.
 *
 * Lines added for ST1 to ST12 (older builds skip every line they do not know):
 * `S` eject state not sent, `V` manual states not looked at since an eject, `R` newer on the server, `O` announced by
 * this install, `W` started without it, `A` left as it is, `Z` uploaded while asleep, `K` disc of a state,
 * `C` manual sidecar, `G` manual slot hash, `T` with the states sync off: the state that came with its save.
 * Round B: `X` the base of a manual slot ([SlotBaseLine]), `Y` the slot table last looked at, and the states folder then,
 * `E` a manual state that was deleted here.
 */
internal class StateIndex(private val file: File?, val account: String) {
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

    /**
     * An eject state the last listing showed that is not the synced one, and that was not taken since. The fields after
     * [etag] are null until its sidecar was read.
     */
    data class Newer(val etag: String, val meta: StateMeta?)

    /** The hash of a manual slot file, valid while its size and time stay the same. */
    data class SlotHash(val size: Long, val mtime: Long, val sha: String)

    /** The sidecar of a manual state on the server, valid while the sidecar's own ETag stays the same. */
    data class Sidecar(val etag: String, val meta: StateMeta)

    private val unsent = HashSet<String>()
    private val unsentManual = HashSet<String>()
    private val marksSet = HashMap<String, Int>()
    private val newer = HashMap<String, Newer>()
    private val announced = HashMap<String, String>()
    private val without = HashMap<String, String>()
    private val left = HashMap<String, LinkedHashSet<String>>()
    private val snapshots = HashMap<String, String>()
    private val withSave = HashMap<String, String>()
    private val discs = HashMap<String, kotlin.Pair<String, Int>>()
    private val sidecars = HashMap<String, HashMap<String, Sidecar>>()
    private val slots = HashMap<String, HashMap<String, SlotHash>>()
    private val slotBases = HashMap<String, Map<Int, String>>()
    private val slotsSeen = HashMap<String, SlotsSeen>()
    private val deletedManual = HashMap<String, Set<String>>()

    /** Round B: the states folder ([SlotsHere.place]) the bases of a game belong to, and the ETag of the table when nothing was left to do. */
    data class SlotsSeen(val place: String, val tableEtag: String?)

    /** Caches changed since the last write; [flush] or the next real change stores them. */
    private var dirty = false
    private var retired = false

    /** ST11: nothing is stored any more (another account's index may own the file now). */
    fun retire() = synchronized(lock) { retired = true }

    fun flush() = synchronized(lock) { if (dirty && !retired) persist() }

    // ST1

    fun isUnsent(core: String, stem: String): Boolean = synchronized(lock) { id(core, stem) in unsent }

    fun isManualUnsent(core: String, stem: String): Boolean = synchronized(lock) { id(core, stem) in unsentManual }

    fun unsentGames(): Set<StateId> = synchronized(lock) { unsent.mapTo(HashSet()) { stateId(it) } }

    /** Changes with every [noteEject]: a run clears only the marks that were there when it looked. */
    fun marksSet(core: String, stem: String): Int = synchronized(lock) { marksSet[id(core, stem)] ?: 0 }

    /**
     * An eject: what it wrote is owed ([state]: an eject state too), stored together with the state's pair. No [pair]: it
     * could not be read, and the one of the state before it is dropped.
     */
    fun noteEject(core: String, stem: String, state: Boolean, pair: Pair?, disc: Int?) = update(core, stem) {
        val k = id(core, stem)
        marksSet.merge(k, 1, Int::plus)
        unsentManual.add(k)
        if (state) unsent.add(k)
        if (pair != null) {
            pairs[k] = pair
            if (disc != null) discs[k] = pair.stateSha to disc else discs.remove(k)
        } else if (state) {
            pairs.remove(k)
            discs.remove(k)
        }
    }

    fun markUnsent(core: String, stem: String) {
        if (!isUnsent(core, stem)) update(core, stem) { unsent.add(id(core, stem)) }
    }

    fun clearUnsent(core: String, stem: String, marksSeen: Int) {
        synchronized(lock) {
            if (isUnsent(core, stem) && marksSet(core, stem) == marksSeen) update(core, stem) { unsent.remove(id(core, stem)) }
        }
    }

    fun clearManualUnsent(core: String, stem: String, marksSeen: Int) {
        synchronized(lock) {
            if (isManualUnsent(core, stem) && marksSet(core, stem) == marksSeen) {
                update(core, stem) { unsentManual.remove(id(core, stem)) }
            }
        }
    }

    /** ST8: the disc state [sha] was made with, when that was noted. */
    fun disc(core: String, stem: String, sha: String): Int? =
        synchronized(lock) { discs[id(core, stem)]?.takeIf { it.first == sha }?.second }

    fun setDisc(core: String, stem: String, sha: String, disc: Int?) = update(core, stem) {
        if (disc == null) discs.remove(id(core, stem)) else discs[id(core, stem)] = sha to disc
    }

    // ST5, ST7, ST9

    fun newer(core: String, stem: String): Newer? = synchronized(lock) { newer[id(core, stem)] }

    fun newerGames(): Map<StateId, Newer> = synchronized(lock) { newer.mapKeys { stateId(it.key) } }

    fun setNewer(core: String, stem: String, n: Newer?, lazy: Boolean = false) {
        if (newer(core, stem) == n) return
        update(core, stem, n?.etag.orEmpty(), lazy) { if (n == null) newer.remove(id(core, stem)) else newer[id(core, stem)] = n }
    }

    /** The state this install announced last and that is not settled yet. */
    fun announced(core: String, stem: String): String? = synchronized(lock) { announced[id(core, stem)]?.substringBefore(' ') }

    /**
     * Every announcement of this install that may be the one on the server: the last one, and those before it while no
     * answer said that the last one arrived.
     */
    fun announcedAll(core: String, stem: String): Set<String> =
        synchronized(lock) { announced[id(core, stem)]?.split(' ')?.toSet() ?: emptySet() }

    fun setAnnounced(core: String, stem: String, sha: String?) = put(announced, core, stem, sha)

    /** Before the request: its answer can get lost (the device falls asleep) although the server has it. */
    fun announcing(core: String, stem: String, sha: String) = synchronized(lock) {
        put(announced, core, stem, (listOf(sha) + (announcedAll(core, stem) - sha)).take(ANNOUNCED_KEPT).joinToString(" "))
    }

    /** Settled, unless another state was announced since [last] was read. */
    fun clearAnnounced(core: String, stem: String, last: String) = synchronized(lock) {
        if (announced(core, stem) == last) put(announced, core, stem, null)
    }

    /** The state (its sha, or `etag:` and its ETag while it has no sidecar) the player started without. */
    fun without(core: String, stem: String): String? = synchronized(lock) { without[id(core, stem)] }

    fun setWithout(core: String, stem: String, key: String?) = put(without, core, stem, key)

    /** The eject state on the server that this install uploaded from a sleeping game, when it is still that one. */
    fun snapshot(core: String, stem: String): String? = synchronized(lock) { snapshots[id(core, stem)] }

    fun setSnapshot(core: String, stem: String, sha: String?) = put(snapshots, core, stem, sha)

    /**
     * With the states sync off: the state (null: none) written by the eject that wrote the save [save], and that save.
     * Another state with this save is play from a save state alone.
     */
    data class WithSave(val state: String?, val save: String)

    fun withSave(core: String, stem: String): WithSave? = synchronized(lock) { withSave[id(core, stem)] }?.split(' ')
        ?.takeIf { it.size == 2 }?.let { WithSave(it[0].takeIf { s -> s != "-" }, it[1]) }

    fun setWithSave(core: String, stem: String, w: WithSave) = put(withSave, core, stem, "${w.state ?: "-"} ${w.save}")

    private fun put(map: HashMap<String, String>, core: String, stem: String, value: String?) {
        if (synchronized(lock) { map[id(core, stem)] } == value) return
        update(core, stem, value.orEmpty()) { if (value == null) map.remove(id(core, stem)) else map[id(core, stem)] = value }
    }

    // T6: LEAVE IT

    fun isLeft(core: String, stem: String, kind: String, sha: String): Boolean =
        synchronized(lock) { left[id(core, stem)]?.contains("$kind\t$sha") == true }

    fun leave(core: String, stem: String, kind: String, sha: String) = update(core, stem, kind + sha) {
        val set = left.getOrPut(id(core, stem)) { LinkedHashSet() }
        set.add("$kind\t$sha")
        while (set.size > ManualLimits.KNOWN_PER_GAME) set.remove(set.first())
    }

    // ST12

    fun sidecar(core: String, stem: String, name: String, etag: String?): StateMeta? =
        if (etag == null) null else synchronized(lock) { sidecars[id(core, stem)]?.get(name)?.takeIf { it.etag == etag }?.meta }

    fun setSidecar(core: String, stem: String, name: String, etag: String?, meta: StateMeta) {
        if (etag == null || !storable(name, meta.etag, meta.device, meta.app)) return
        update(core, stem, etag, lazy = true) { sidecars.getOrPut(id(core, stem)) { HashMap() }[name] = Sidecar(etag, meta) }
    }

    /** Forgets the sidecars that are no longer listed. */
    fun keepSidecars(core: String, stem: String, names: Set<String>) {
        if (synchronized(lock) { sidecars[id(core, stem)]?.keys?.all { it in names } } != false) return
        update(core, stem, lazy = true) { sidecars[id(core, stem)]?.keys?.retainAll(names) }
    }

    fun slotHash(core: String, stem: String, suffix: String): SlotHash? = synchronized(lock) { slots[id(core, stem)]?.get(suffix) }

    fun setSlotHash(core: String, stem: String, suffix: String, h: SlotHash) =
        update(core, stem, suffix, lazy = true) { slots.getOrPut(id(core, stem)) { HashMap() }[suffix] = h }

    // Round B: unified manual states

    /** slot -> what both sides held in it at its last sync. */
    fun slotBases(core: String, stem: String): Map<Int, String> = synchronized(lock) { slotBases[id(core, stem)] } ?: emptyMap()

    fun setSlotBases(core: String, stem: String, bases: Map<Int, String>) {
        if (slotBases(core, stem) == bases) return
        update(core, stem) { if (bases.isEmpty()) slotBases.remove(id(core, stem)) else slotBases[id(core, stem)] = bases.toMap() }
    }

    /** Contents that were deleted from a slot here: one never comes back by itself, whatever slot it gets elsewhere. */
    fun deletedManual(core: String, stem: String): Set<String> = synchronized(lock) { deletedManual[id(core, stem)] } ?: emptySet()

    /** The slots hold [here] now: a slot with a base that is not among them was emptied by the player. A state that is here again is not deleted. */
    fun noteDeleted(core: String, stem: String, here: Map<Int, String?>) {
        val before = deletedManual(core, stem)
        val held = here.values.mapNotNullTo(HashSet()) { it?.let(SlotDecide::key) } // a base can be the table's 24 digits
        val now = (before + slotBases(core, stem).filterKeys { it !in here }.values).filter { SlotDecide.key(it) !in held }.takeLast(ManualLimits.KNOWN_PER_GAME).toSet()
        if (now != before) update(core, stem) { if (now.isEmpty()) deletedManual.remove(id(core, stem)) else deletedManual[id(core, stem)] = now }
    }

    fun slotsSeen(core: String, stem: String): SlotsSeen? = synchronized(lock) { slotsSeen[id(core, stem)] }

    /**
     * The game's slots are in [place] now. The bases of another folder say nothing about the files here: they go, and the
     * game starts again as a first unified sync.
     */
    fun slotsAt(core: String, stem: String, place: String) {
        if (slotsSeen(core, stem)?.place == place) return
        update(core, stem, place) {
            slotBases.remove(id(core, stem))
            slotsSeen[id(core, stem)] = SlotsSeen(place, null)
        }
    }

    fun setTableSeen(core: String, stem: String, etag: String?) {
        val before = slotsSeen(core, stem) ?: return
        if (before.tableEtag != etag) update(core, stem, etag.orEmpty(), lazy = true) { slotsSeen[id(core, stem)] = before.copy(tableEtag = etag) }
    }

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

    private fun stateId(id: String) = StateId(id.substringBefore('\t'), id.substringAfter('\t'))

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
    fun addKnownManual(core: String, stem: String, sha: String, whenMs: Long) = update(core, stem, sha, lazy = sha in knownManual(core, stem)) {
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
     * choice) so its next sync starts from "never synced" and asks. Known manual states are kept; the bases of its slots
     * are not (the name may have been another game's).
     */
    fun forget(core: String, stem: String) = update(core, stem) {
        bases.remove(id(core, stem))
        pairs.remove(id(core, stem))
        hashes.remove(id(core, stem))
        declined.remove(id(core, stem))
        pending.remove(id(core, stem))
        noRom.remove(id(core, stem))
        questions.remove(id(core, stem))
        for (m in listOf(newer, announced, without, left, snapshots, withSave, discs, sidecars, slots, slotBases, slotsSeen, deletedManual)) m.remove(id(core, stem))
        unsent.remove(id(core, stem))
        unsentManual.remove(id(core, stem))
    }

    fun setBase(core: String, stem: String, base: Base?) = update(core, stem, base?.etag.orEmpty()) {
        if (base == null) bases.remove(id(core, stem)) else bases[id(core, stem)] = base
    }

    fun setPair(core: String, stem: String, pair: Pair) = update(core, stem) { pairs[id(core, stem)] = pair }

    fun setHash(core: String, stem: String, hash: Hash) = update(core, stem, lazy = true) { hashes[id(core, stem)] = hash }

    fun setDeclined(core: String, stem: String, sha: String?) = update(core, stem) {
        if (sha == null) declined.remove(id(core, stem)) else declined[id(core, stem)] = sha
    }

    /** [lazy]: a cache, written with the next real change or by [flush]. */
    private fun update(core: String, stem: String, extra: String = "", lazy: Boolean = false, block: () -> Unit) {
        if (!storable(core, stem, extra)) return
        synchronized(lock) {
            if (retired) return
            block()
            if (lazy) dirty = true else persist()
        }
    }

    private fun load() {
        val f = file ?: return
        val text = try {
            if (f.isFile) f.readText(Charsets.UTF_8) else return
        } catch (e: IOException) {
            return
        }
        AtomicText.noteEmpty(f, text)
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
                p.size == 3 && p[0] == "S" -> unsent.add(id(p[1], p[2]))
                p.size == 3 && p[0] == "V" -> unsentManual.add(id(p[1], p[2]))
                p.size == 4 && p[0] == "R" -> newer[id(p[1], p[2])] = Newer(p[3], null)
                p.size == 4 + META_FIELDS && p[0] == "R" -> newer[id(p[1], p[2])] = Newer(p[3], metaOf(p, 4, p[1]))
                p.size == 4 && p[0] == "O" -> announced[id(p[1], p[2])] = p[3]
                p.size == 4 && p[0] == "W" -> without[id(p[1], p[2])] = p[3]
                p.size == 4 && p[0] == "Z" -> snapshots[id(p[1], p[2])] = p[3]
                p.size == 4 && p[0] == "T" -> withSave[id(p[1], p[2])] = p[3]
                p.size == 5 && p[0] == "A" -> left.getOrPut(id(p[1], p[2])) { LinkedHashSet() }.add(p[3] + "\t" + p[4])
                p.size == 5 && p[0] == "K" -> p[4].toIntOrNull()?.let { discs[id(p[1], p[2])] = p[3] to it }
                // One more field when the sidecar has a slot=; 3.2.0 skips such a line and reads the sidecar again.
                (p.size == 5 + META_FIELDS || p.size == 6 + META_FIELDS) && p[0] == "C" ->
                    metaOf(p, 5, p[1])?.let {
                        sidecars.getOrPut(id(p[1], p[2])) { HashMap() }[p[3]] = Sidecar(p[4], it.copy(slot = p.getOrNull(5 + META_FIELDS)?.toIntOrNull()))
                    }
                p[0] == SlotBaseLine.LETTER -> SlotBaseLine.parse(p)?.let {
                    val k = id(it.core, it.stem)
                    slotBases[k] = slotBases[k].orEmpty() + (it.slot to it.sha)
                }
                p.size == 4 && p[0] == "E" -> deletedManual[id(p[1], p[2])] = deletedManual[id(p[1], p[2])].orEmpty() + p[3]
                p.size == 5 && p[0] == "Y" -> slotsSeen[id(p[1], p[2])] = SlotsSeen(p[3], p[4].ifEmpty { null })
                p.size == 7 && p[0] == "G" -> {
                    val size = p[4].toLongOrNull() ?: continue
                    val mtime = p[5].toLongOrNull() ?: continue
                    slots.getOrPut(id(p[1], p[2])) { HashMap() }[p[3]] = SlotHash(size, mtime, p[6])
                }
                p.size == 5 && p[0] == "M" -> p[4].toLongOrNull()?.let { known.getOrPut(id(p[1], p[2])) { LinkedHashMap() }[p[3]] = it }
            }
        }
    }

    /** A sidecar as [META_FIELDS] fields of a line (its core is the line's). */
    private fun fields(m: StateMeta) = listOf(m.sha256, m.size, m.etag, m.madeMs, StateMeta.clean(m.device), StateMeta.clean(m.app), m.save,
        m.rom, m.disc ?: "").joinToString("\t")

    private fun metaOf(p: List<String>, at: Int, core: String): StateMeta? {
        val size = p[at + 1].toLongOrNull() ?: return null
        val made = p[at + 3].toLongOrNull() ?: return null
        return StateMeta(p[at], size, p[at + 2], made, p[at + 4], p[at + 5], core, p[at + 6], p[at + 7], p[at + 8].toIntOrNull())
    }

    private fun persist() {
        dirty = false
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
            fun line(type: String, vararg parts: Any) = sb.append(type).append('\t').append(parts.joinToString("\t")).append('\n')
            for (k in unsent) line("S", k)
            for (k in unsentManual) line("V", k)
            for ((k, n) in newer) if (n.meta == null) line("R", k, n.etag) else line("R", k, n.etag, fields(n.meta))
            for ((k, v) in announced) line("O", k, v)
            for ((k, v) in without) line("W", k, v)
            for ((k, v) in snapshots) line("Z", k, v)
            for ((k, v) in withSave) line("T", k, v)
            for ((k, set) in left) for (v in set) line("A", k, v)
            for ((k, d) in discs) line("K", k, d.first, d.second)
            for ((k, m) in sidecars) for ((name, c) in m) line("C", k, name, c.etag, fields(c.meta) + (c.meta.slot?.let { "\t$it" } ?: ""))
            for ((k, m) in slots) for ((suffix, h) in m) line("G", k, suffix, h.size, h.mtime, h.sha)
            for ((k, m) in slotBases) for ((slot, sha) in m) SlotBaseLine(stateId(k).core, stateId(k).stem, slot, sha).format()?.let { sb.append(it).append('\n') }
            for ((k, set) in deletedManual) for (v in set) line("E", k, v)
            for ((k, y) in slotsSeen) line("Y", k, y.place, y.tableEtag.orEmpty())
            for ((k, m) in known) for ((sha, at) in m) sb.append("M\t").append(k).append('\t').append(sha).append('\t').append(at).append('\n')
            AtomicText.write(f, sb.toString())
        } catch (e: IOException) {
            dirty = true // memory still holds it: the next change or flush tries again
        }
    }

    companion object {
        private const val ANNOUNCED_KEPT = 4
        private const val HEADER = "#slot-cloud-states 1"
        private const val META_FIELDS = 9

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

    /** ST3: the first request that failed, with its type (null: none did). One cut off by a stop is not kept. */
    var failure: DavFailure? = null
        internal set

    /** ST3: another run held the lock for too long: nothing was looked at, and it is still owed. */
    var busy = false
        internal set

    /** ST3: the run stopped, or did not start, because a game was launched or runs: the rest is still owed. */
    var gameStarted = false
        internal set

    /** T6: what this run left for the player ([CloudStates.needs] has the ones of every run). */
    val needs = ArrayList<StateNeed>()

    /** ST6: the games of [CloudStates.pullFor] that need no further try. */
    val settled = LinkedHashSet<LibraryGame>()

    /** Why games of [CloudStates.pullFor] that are not in [settled] are still open. */
    val openWhy = LinkedHashMap<StateId, WantedOpen>()

    /** The [errors] that another try may get past (network, 5xx, changed meanwhile). */
    val retrying = HashSet<String>()

    /** Games whose state this run looked at to the end: what it says nothing about them is over. */
    val seenGames = HashSet<String>()

    /** A failure: listed as an error, or only counted when the run was stopped (a cut-off request is not news). */
    fun fail(message: String, cause: DavFailure? = null) {
        if (CancelScope.stopped() == null) {
            errors.add(message)
            if (cause != null && (cause.transient || cause is DavFailure.PreconditionFailed)) retrying.add(message)
            if (failure == null) failure = cause
        } else {
            problems++
        }
    }

    /** Something was sent, taken or recorded: a stopped run is worth going on with at once. */
    val progressed: Boolean get() = pushed.isNotEmpty() || pulled.isNotEmpty() || recorded.isNotEmpty() ||
        manualPushed.isNotEmpty() || manualPulled.isNotEmpty()

    /**
     * ST3: this run for [AutoSyncPolicy.ended], which wants the worse of the save and the state result. A run that is
     * not allowed now (off, manual mode, first sync open) has nothing owed: OK.
     */
    fun result(hasNetwork: Boolean = true): AutoSyncPolicy.Result = when {
        busy || gameStarted -> AutoSyncPolicy.Result.BUSY
        stopped == CancelToken.Reason.TIMED_OUT -> AutoSyncPolicy.Result.PARTIAL
        stopped != null -> AutoSyncPolicy.Result.FAILED
        failure is DavFailure.Network ->
            if (hasNetwork) AutoSyncPolicy.Result.UNREACHABLE else AutoSyncPolicy.Result.UNREACHABLE_NO_NET
        errors.isNotEmpty() || problems > 0 -> AutoSyncPolicy.Result.FAILED
        else -> AutoSyncPolicy.Result.OK
    }

    /** 3.0.20 (S-ASK): games whose eject state got a NEW question in this run (CHOOSE SAVES; one toast each). */
    val asked = ArrayList<String>()

    /** Round B: games with a NEW question about a manual slot ([CloudStates.slotQuestions]). */
    val slotAsked = ArrayList<String>()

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
        if (slotAsked.isNotEmpty()) append(", ${slotAsked.size} manual to choose")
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
internal data class StateOffer(
    val game: LibraryGame,
    val meta: StateMeta,
    val downloaded: Boolean,
    /** The state here when the offer was made (null: none, or not noted): another one is never replaced unseen. */
    val localSha: String? = null,
)

/** T6: why something of the state sync waits for the player. [code] goes into the index with LEAVE IT. */
internal enum class StateNeedKind(val code: String) {
    /**
     * The state here is not sent, because of its save. It waits for the player only when that save has a question
     * ([CloudSync.pendingConflicts]); else slot sends it by itself once the save is there ([StateOwed.unsent]).
     */
    HELD("held"),

    /** The state here is over [StateLimits.MAX_STATE_BYTES]. */
    TOO_BIG("big"),

    /** One side's eject state is tiny and would replace a real one. */
    TINY("tiny"),

    /** ST8: the cloud's eject state was made with another version of this ROM. */
    OTHER_ROM("rom"),

    /** Manual states not sent: the game's share of the server is full. */
    MANUAL_GAME_CAP("mcap"),
    MANUAL_TOO_BIG("mbig"),

    /** A manual state on the server has no free slot here. */
    MANUAL_NO_SLOT("mslot"),

    /** A manual state on the server whose ROM is not this one, or cannot be compared (GET IT ANYWAY: Cloud Copies). */
    MANUAL_ROM("mrom"),

    /** Manual states on the server are not taken while this device's clock is off. */
    CLOCK_OFF("clock"),
}

/** One line of WAITING FOR YOU. [sha] names the content, so that LEAVE IT counts for this one only. */
internal data class StateNeed(val game: LibraryGame, val kind: StateNeedKind, val sha: String, val detail: String)

/** ST7: a state another device said it would send and that has not arrived. [serverMs]: the server's time of that. */
internal data class StateAnnounced(val id: StateId, val meta: StateMeta, val serverMs: Long)

/**
 * T6: what is owed without anybody doing something. A game that waits for the player ([CloudStates.needs] but
 * [StateNeedKind.HELD], an open state question) is not in [unsent] or [newer]. Games that left the library may still be named.
 */
internal data class StateOwed(
    val unsent: Set<StateId>,
    val newer: Set<StateId>,
    /** Downloaded, not put in place yet. */
    val downloaded: Set<StateId>,
    val announced: List<StateAnnounced>,
)

/** ST5: what the state check knows when a game is launched. */
internal sealed class StateLaunch {
    /**
     * This device resumes the newest moment that is known, or there is nothing to take. [otherCore]: no moment for the
     * core in use, but the cloud has one for this other core of the shelf.
     */
    data class UpToDate(val otherCore: String? = null) : StateLaunch()

    /** A newer moment that goes with the save here: [CloudStates.takeNewer] without a question (C12). */
    data class Newer(val offer: StateOffer) : StateLaunch()

    enum class Missing {
        /** The other device said it would send it. */
        ANNOUNCED,

        /** It is on the server, but its description is not: still being sent. */
        UPLOADING,

        /** It is on the server and could not be downloaded, or not in time. */
        NOT_DOWNLOADED,
    }

    /**
     * SAVE STATE NOT HERE YET. [device] and [madeMs] (0) may be unknown. START WITHOUT IT:
     * [CloudStates.startWithout], then go on with [otherwise] (an older one that can be taken, or UpToDate).
     */
    data class NotHere(
        val game: LibraryGame,
        val why: Missing,
        val device: String?,
        val madeMs: Long,
        /** Names the state for [CloudStates.startWithout]. */
        val key: String,
        val failure: DavFailure? = null,
        val otherwise: StateLaunch = UpToDate(),
    ) : StateLaunch()

    /**
     * TWO SAVE STATES. USE: [CloudStates.takeNewer] with [offer]. RESUME THIS ONE: nothing to call, the question stays
     * in Choose Saves. [tiny]: one of the two is suspiciously small. [otherRom]: ST8 applies to the other one too.
     */
    data class Both(val offer: StateOffer, val localMadeMs: Long, val otherRom: Boolean = false, val tiny: Boolean = false) : StateLaunch()

    /** SAVE STATE FROM ANOTHER ROM VERSION. TRY THE STATE: takeNewer. START FROM THE SAVE: startWithout. */
    data class OtherRom(val offer: StateOffer) : StateLaunch()

    /** Nothing can be said. BUSY: slot is still syncing another game. */
    data class NotChecked(val why: NotCheckedWhy, val failure: DavFailure? = null) : StateLaunch()
}

/** How [CloudStates.takeNewer] ended. */
internal sealed class StateTake {
    object Taken : StateTake()

    /** Show this page. */
    data class NotHere(val page: StateLaunch.NotHere) : StateTake()

    /** It was here, but could not be put in place; the state that was here still is. */
    data class Failed(val message: String) : StateTake()
}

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
    private val server: WebDavApi,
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
    manualLocal: LocalSlotStates? = null,
    /**
     * 3.0.20 (E i/iii): why the game's eject state must not be uploaded now (its save has a
     * question waiting, a fresh-start or unchecked mark, looks blank, or its exit push has not run
     * yet), or null. The saves engine's [CloudSync.stateHold]. Manual states are not held: none is ever resumed
     * by itself, and one is only replaced here while it is on the server.
     */
    private val saveHold: (LibraryGame) -> String? = { null },
    /** ST9: the same for a game that is asleep but loaded: [CloudSync.stateHold] with `gameLoaded = true`. */
    private val snapshotHold: (LibraryGame) -> String? = saveHold,
    /** The other cores slot can run the game with (E20): only looked at, never taken from. */
    private val otherCores: (LibraryGame) -> List<String> = { emptyList() },
    /** [DeviceTag.of] this device; null: not known, then an announcement of an earlier install counts as another device's. */
    private val deviceTag: () -> String? = { null },
    /** The save files here are the ones last synced ([CloudSync.saveSynced]). Only asked while the states sync is off. */
    private val saveSynced: (LibraryGame) -> Boolean = { false },
    /** Milliseconds that only go forward and stand still while the device sleeps: how long a game was open. */
    private val awake: () -> Long = { System.nanoTime() / 1_000_000L },
    /** The timing line of each pass ([SyncTiming]), for the Debug Log. */
    private val timing: (String) -> Unit = {},
    /**
     * One look at the state folders for a pass, on the game loader; null: none. It only ever proves that a game has
     * nothing to do ([idleLocal]).
     */
    private val survey: (List<LibraryGame>) -> StatesSurvey? = { null },
) {
    private val lock = ReentrantLock()

    /** The pass that runs now, for its timing line; null between passes. */
    @Volatile private var passNow: Pass? = null
    private val passTimer: PassTimer? get() = passNow?.timer

    /** Counts everything that may change a state file here: a survey from before is not used any more. */
    private val localEpoch = AtomicLong()

    private class TakenLook(val states: StatesSurvey, val takenNanos: Long, val epoch: Long)

    /** Set on the pass's own thread for its eject and manual loops: its requests are counted. */
    private val passDav = ThreadLocal<WebDavApi?>()
    private val dav: WebDavApi get() = passDav.get() ?: server

    private fun <T> timed(kind: PassTimer.Kind, block: () -> T): T {
        val t = passTimer ?: return block()
        return t.time(kind, block)
    }

    private val manual: ManualStateSync? = manualLocal?.let {
        ManualStateSync(server, index, it, localIo, workDir, deviceName, appVersion, clock, isPlaying, log, clockSkewed, clockSkewMs) { localEpoch.incrementAndGet() }
    }

    // -- process memory (guarded by [memory]) ---------------------------------------------------

    private val memory = Any()

    /** ST3: eject states that were looked at and rightly left alone: their ETag then ("" for none). */
    private val looked = HashMap<StateId, String>()

    /** The content of the server's eject state when its sidecar was last read. */
    private val lastRemote = HashMap<StateId, String>()

    /** ST7: the announcement last read of each game (null: withdrawn, or nothing readable), and its ETag. */
    private class Announcement(val etag: String?, val serverMs: Long, val meta: StateMeta?, val device: String?)

    private val announcements = HashMap<StateId, Announcement>()

    /** E20: the eject states each listed core folder has. */
    private val listedStems = HashMap<String, Set<String>>()

    private val ejectNeeds = HashMap<StateId, List<StateNeed>>()
    private val manualNeeds = HashMap<StateId, List<StateNeed>>()

    /** Round B: the open slot questions of each game, as its last look left them. Every look at a game with one asks again. */
    private val slotAsks = HashMap<StateId, List<SlotQuestion>>()

    /** The games whose state was left alone at their last look, for the launch notice and the Cloud Saves page. */
    private val leftNow = HashMap<StateId, StateLeft>()

    private fun <T> memory(block: () -> T): T = synchronized(memory) { block() }

    private fun noteLeft(game: LibraryGame, left: Pair<StateLeftKind, String>?) = memory<Unit> {
        if (left == null) leftNow.remove(id(game)) else leftNow[id(game)] = StateLeft(game, left.first, left.second)
    }

    /** The notice still owed for [game], or null: nothing left alone, paused, or said already. */
    fun leftToSay(game: LibraryGame): StateLeft? {
        if (retired || !enabled() || paused(game)) return null
        val left = memory { leftNow[id(game)] } ?: return null
        return left.takeUnless { index.isLeft(game.core, game.saveStem, it.kind.code, it.sha) }
    }

    /** [left] has been shown: the same state is not spoken of again, also after a restart. */
    fun said(left: StateLeft) = index.leave(left.game.core, left.game.saveStem, left.kind.code, left.sha)

    /** Every state left alone at its last look, by title. */
    fun leftAlone(): List<StateLeft> = if (retired) emptyList() else memory { leftNow.values.toList() }.sortedBy { it.game.title }

    private fun id(game: LibraryGame) = StateId(game.core, game.saveStem)

    // -- ST11 -----------------------------------------------------------------------------------

    private val retireLock = Any()

    @Volatile private var retired = false

    /**
     * ST11: the player switched to another server or user. After this returns nothing is recorded, marked, put in place
     * or uploaded any more (a task under way stops at its next step), and nothing downloaded is left behind. Call it
     * before the engine of the new account is made.
     */
    fun retire() {
        localEpoch.incrementAndGet()
        synchronized(retireLock) {
            retired = true
            index.retire()
            File(workDir, INCOMING).deleteRecursively()
        }
        memory {
            looked.clear()
            lastRemote.clear()
            announcements.clear()
            listedStems.clear()
            ejectNeeds.clear()
            manualNeeds.clear()
            slotAsks.clear()
            leftNow.clear()
        }
    }

    /** See [StateIndex.forget]. */
    fun forget(core: String, stem: String) {
        localEpoch.incrementAndGet()
        index.forget(core, stem)
        memory {
            val id = StateId(core, stem)
            for (m in listOf(looked, lastRemote, announcements, ejectNeeds, manualNeeds, slotAsks, leftNow)) m.remove(id)
        }
        manual?.forget(core, stem)
    }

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
        retired -> "the server account changed"
        !enabled() -> "save state sync is off"
        automatic && manualMode() -> "manual sync mode"
        savesFirstSync() -> "the first cloud sync is not confirmed yet"
        else -> null
    }

    /** Who looks at a game, and so what may be done with it. */
    private enum class Look {
        /** A run, or the upload after an eject. */
        RUN,

        /** While the game plays: download only, nothing put in place. */
        PREFETCH,

        /** ST9: the game sleeps: upload only, and only a change made here alone. */
        SNAPSHOT,

        /** ST6: download only, and only where there is no state. */
        PULL_FOR,
    }

    /** A launch waits: thrown instead of queueing work for the game loader, which would run before or behind it. */
    private class LaunchWaits : Exception()

    /** Local work of [look]. Once a launch waits nothing is queued for the game loader any more (ST3). */
    private fun <T> io(look: Look, block: () -> T): T {
        if (look != Look.PREFETCH && look != Look.SNAPSHOT && isPlaying()) throw LaunchWaits()
        return localIo.call(block)
    }

    // -- entry points ---------------------------------------------------------------------------

    /**
     * ST1. An eject or a sleep of [game] is over ([stateWritten]: it wrote an eject state, and copied it to the states
     * folder). Call on the game loader, first of all: before any check of the mode, a lock or a running game. The
     * state is noted as owed together with the save it goes with, and stays owed until it is on the server, or was
     * looked at and is stale. While the states sync is off nothing is owed; only [noteWithSave] is.
     *
     * This is the only place where an eject state gets its save. When either can't be read (tried twice), the state stays
     * owed without one: it is not sent, and the next eject writes one that is.
     */
    fun noteEject(game: LibraryGame, stateWritten: Boolean, asleep: Boolean = false) {
        localEpoch.incrementAndGet()
        if (retired || !StateLayout.syncable(game)) return
        if (!enabled()) return if (stateWritten) noteWithSave(game, asleep) else Unit
        var pair: StateIndex.Pair? = null
        var disc: Int? = null
        for (tries in 1..2) {
            if (!stateWritten || pair != null) break
            try {
                localIo.call {
                    val stat = local.stat(game) ?: return@call
                    val save = local.saveSha(game) ?: return@call
                    val sha = localSha(game, stat, StateReport(), forceRead = true) ?: return@call
                    pair = StateIndex.Pair(sha, save, clock())
                    disc = local.disc(game)
                }
            } catch (e: Exception) {
                log("cloud states: ${game.title}: the eject state could not be read: ${e.javaClass.simpleName}")
            }
        }
        index.noteEject(game.core, game.saveStem, stateWritten, pair, disc)
        memory { looked.remove(id(game)) }
    }

    /** Games that went to sleep in the same sitting in which they wrote their save. */
    private val savedAsleep = HashSet<StateId>()

    /** With the states sync off: when a game was launched ([awake]), and whether its state was ahead of its save then. */
    private class Sitting(val at: Long, val ahead: Boolean?)

    private val sittings = HashMap<StateId, Sitting>()

    /**
     * With the states sync off, at a launch of [game], after the save check: when the sitting begins, and whether the
     * state it resumes already is play from a save state alone. [noteWithSave] needs both to tell a game that was only
     * opened and ejected from one that was played on. Game loader; one stat, and the state is read only when it is not
     * the one last looked at. Never throws.
     */
    fun noteLaunch(game: LibraryGame) {
        localEpoch.incrementAndGet()
        try {
            if (retired || !StateLayout.syncable(game)) return
            if (enabled()) {
                memory { sittings.remove(id(game)) }
                return
            }
            val ahead = localAhead(game, off = true)
            memory { sittings[id(game)] = Sitting(awake(), ahead) }
        } catch (e: Exception) {
            log("cloud states: ${game.title}: the launch was not noted: ${e.javaClass.simpleName}")
        }
    }

    /**
     * ST4 with the states sync off: remembers, on this device only, whether the state an eject (or, [asleep], a sleep)
     * wrote came with a new save. When it did not, the game was played on from a save state alone: a newer save from the
     * cloud then asks before it sets that state aside ([localAhead]). A state that did come with its save does not ask:
     * that save was sent, and it would ask at every hand-over. Game loader, before the save is sent.
     *
     * A game that was only opened and ejected again ([StateLimits.BRIEF_SITTING_MS] at most, counted while the device is
     * awake, from a state that was not ahead itself) was not played on: its new state stands in for the one it resumed.
     * Without this, a look at a game would make the next hand-over ask. Its state from before the launch is in the
     * autosave backups all the same.
     */
    private fun noteWithSave(game: LibraryGame, asleep: Boolean) {
        val core = game.core
        val stem = game.saveStem
        try {
            localIo.call {
                val stat = local.stat(game) ?: return@call
                val save = local.saveSha(game) ?: return@call
                val sha = localSha(game, stat, StateReport(), forceRead = true) ?: return@call
                val last = index.withSave(core, stem)?.takeIf { it.save == save }
                val sameSitting = last != null && memory { id(game) in savedAsleep }
                val saved = sameSitting || (last == null && save != StateMeta.NO_SAVE && !saveSynced(game))
                memory { if (saved && asleep) savedAsleep.add(id(game)) else savedAsleep.remove(id(game)) }
                // A sleep is not the end of the sitting: the eject that follows counts from the same launch.
                val sitting = memory { if (asleep) sittings[id(game)] else sittings.remove(id(game)) }
                val brief = sitting != null && sitting.ahead == false && (awake() - sitting.at) in 0 until StateLimits.BRIEF_SITTING_MS
                if (saved || brief) index.setWithSave(core, stem, StateIndex.WithSave(sha, save))
                else if (last == null) index.setWithSave(core, stem, StateIndex.WithSave(null, save))
            }
        } catch (e: Exception) {
            log("cloud states: ${game.title}: the eject state could not be read: ${e.javaClass.simpleName}")
        }
    }

    /**
     * ST7. Tells the other devices which state of [game] this one is about to send, so that a launch there does not
     * take silence for "nothing new". Network thread, right after [noteEject] and before the save's upload; takes no
     * lock. Best effort: false when nothing was announced. The server takes no unconditional write outside
     * `_devices/`, so the file is created, or replaced under the ETag just read ([putAnnouncement]).
     */
    fun announce(game: LibraryGame): Boolean {
        val core = game.core
        val stem = game.saveStem
        try {
            if (gate(automatic = true) != null || !StateLayout.syncable(game) || paused(game) || !index.isUnsent(core, stem)) return false
            val pair = index.pair(core, stem) ?: return false
            if (index.base(core, stem)?.sha == pair.stateSha) return false // already there
            val size = index.hash(core, stem)?.takeIf { it.sha == pair.stateSha }?.size ?: return false
            if (size !in 1..StateLimits.MAX_STATE_BYTES) return false
            val meta = sidecarOf(game, pair.stateSha, size, StateMeta.NO_ETAG, pair.madeMs, pair.save)
            val client = dav.withTimeouts(StateLimits.ANNOUNCE)
            val path = StateLayout.next(core, stem)
            val bytes = (meta.format() + DeviceTag.line(deviceTag())).toByteArray(Charsets.UTF_8)
            index.announcing(core, stem, pair.stateSha)
            val r = putAnnouncement(client, core, path, bytes)
            if (r !is DavOk) {
                log("cloud states: ${game.title} not announced: $r")
                return false
            }
            if (index.announced(core, stem) == pair.stateSha) index.setAnnounced(core, stem, pair.stateSha)
            return true
        } catch (e: Exception) {
            log("cloud states: ${game.title} not announced: ${e.javaClass.simpleName}")
            return false
        }
    }

    /**
     * The announcement's write: create it, or replace the one there (the last eject wins) under its ETag. A write
     * that lost a race is tried once more. Never without a condition, and the file is never deleted first.
     */
    private fun putAnnouncement(client: WebDavApi, core: String, path: String, bytes: ByteArray): DavResult<DavPutResult> {
        var tries = 0
        while (true) {
            val condition = when (val s = client.stat(path)) {
                is DavOk -> {
                    val etag = s.value.etag
                    if (s.value.isDir || etag == null) return DavFailure.Refused("the announcement there has no ETag")
                    PutCondition.IfMatch(etag)
                }
                is DavFailure.NotFound -> PutCondition.CreateOnly
                is DavFailure -> return s
            }
            var r = client.put(path, bytes, condition)
            if (r is DavFailure.Conflict) {
                client.mkdirs(StateLayout.coreDir(core))
                r = client.put(path, bytes, PutCondition.CreateOnly)
            }
            if (r !is DavFailure.PreconditionFailed || ++tries >= 2) return r
        }
    }

    /** Sync Now, and a full automatic run (after the saves): every game of [library] is looked at. */
    fun syncAll(library: LibraryIndex, automatic: Boolean, ignorePause: Boolean = false): StateReport =
        run(library, automatic, ignorePause, light = false, touched = emptySet())

    /**
     * ST3: a light run, after every light save run that reached the server. One listing per core folder; a game is
     * looked at only when the listing shows something new for it, something is owed for it, or its save moved in this
     * run ([touched]: [SyncReport.touched]). Nothing is read here for the others.
     */
    fun syncChanged(library: LibraryIndex, touched: Set<LibraryGame>, automatic: Boolean = true): StateReport {
        val ids = touched.mapTo(HashSet()) { id(it) }
        // Their save is another one now, so "rightly left alone" is over, also when this run never gets to them.
        memory { looked.keys.removeAll(ids) }
        return run(library, automatic, ignorePause = false, light = true, touched = ids)
    }

    private fun run(library: LibraryIndex, automatic: Boolean, ignorePause: Boolean, light: Boolean, touched: Set<StateId>): StateReport {
        val report = StateReport()
        gate(automatic)?.let { report.notRun = it; return report }
        if (isPlaying()) return report.also { it.notRun = "a game is running"; it.gameStarted = true }
        if (!lock.tryLock()) return report.also { it.notRun = "a state sync is already running"; it.busy = true }
        try {
            val pass = Pass(PassTimer())
            passNow = pass
            manual?.timer = pass.timer
            try {
                runLocked(library, report, ignorePause, light, touched, pass)
                pass.phase(0)
                timing(SyncTiming.states(!light, pass.games, pass.timer.since(pass.began), pass.ms[1], pass.ms[2], pass.ms[3],
                    pass.quickEject, pass.quickManual, !pass.early && !report.gameStarted && report.stopped == null, report.left, pass.timer))
            } finally {
                passDav.remove()
                passNow = null
                manual?.timer = null
            }
        } finally {
            index.flush()
            lock.unlock()
        }
        if (report.gameStarted) report.notRun = "a game started"
        lastReport = report
        log("cloud states${if (light) " (light)" else ""}: ${report.summary()}")
        return report
    }

    private class Work(val game: LibraryGame, val listed: Listed?, val serverMs: Long, val eject: Boolean, val manual: Boolean)

    /** The listing of a core folder, and when it was asked for ([nanoClock]). */
    private class Listed(val listing: ManualStateSync.Listing, val takenNanos: Long)

    /** What one pass measures. Phases: 1 the listings, 2 the eject states, 3 the manual states. */
    private class Pass(val timer: PassTimer) {
        val began = timer.mark()
        val ms = LongArray(4)
        private var now = 0
        private var from = began
        var games = 0
        var quickEject = 0
        var quickManual = 0

        /** It ended before every game had its turn. */
        var early = false

        fun phase(next: Int) {
            if (now > 0) ms[now] = timer.since(from)
            now = next
            from = timer.mark()
        }
    }

    private fun runLocked(library: LibraryIndex, report: StateReport, ignorePause: Boolean, light: Boolean, touched: Set<StateId>, pass: Pass) {
        /** True (and noted) when the run must end before the next game. */
        fun stops(left: Int): Boolean {
            if (retired) {
                report.left = left
                return true
            }
            CancelScope.stopped()?.let {
                report.stopped = it
                report.left = left
                return true
            }
            if (report.gameStarted || isPlaying()) {
                report.gameStarted = true
                report.left = left
                return true
            }
            return false
        }
        fun ends(left: Int): Boolean = stops(left).also { if (it) pass.early = true }

        val games = ArrayList<LibraryGame>()
        for (game in library.games) {
            if (!StateLayout.syncable(game)) continue
            if (paused(game) && !ignorePause) {
                if (game.title !in report.paused) report.paused.add(game.title)
            } else {
                games.add(game)
            }
        }
        pass.games = games.size
        pass.phase(1)
        // 1. One listing per core folder, for eject states, announcements and manual states.
        val work = ArrayList<Work>()
        for ((core, mine) in games.groupBy { it.core }) {
            if (ends(games.size)) return
            val listed = when (val l = listing(core)) {
                is DavOk -> l.value
                is DavFailure -> {
                    report.fail("$core: the save states could not be listed ($l)", l)
                    if (l is DavFailure.Network) { // nobody there: every game would wait for its own time limit
                        report.left = games.size
                        pass.early = true
                        return
                    }
                    null
                }
            }
            val listing = listed?.listing
            for (game in mine) {
                val entry = listing?.get(StateLayout.fileName(game.saveStem))
                if (listing != null) noteListed(game, entry, listing)
                val stem = game.saveStem
                val marked = index.isUnsent(core, stem)
                val eject = !light || id(game) in touched || marked || (listing != null && wantsEject(game, entry))
                val slots = listing != null && manual != null && ManualLayout.syncable(game) &&
                    (!light || index.isManualUnsent(core, stem) || manual.wants(game, listing))
                if (!eject && !slots) continue
                val made = if (marked) index.pair(core, stem)?.madeMs ?: 0L else 0L
                work.add(Work(game, listed, maxOf(entry?.mtime ?: 0L, made), eject, slots))
            }
        }
        if (!light) {
            for (core in games.flatMap { others(it) }.toSet() - games.mapTo(HashSet()) { it.core }) {
                if (ends(games.size)) return
                listing(core)
            }
        }
        // One look at the state folders, taken when first needed, and again when something here changed since.
        var taken: TakenLook? = null
        var takes = 0
        fun look(): StatesSurvey? {
            if (isPlaying()) return null
            val have = taken
            if (have != null && have.epoch == localEpoch.get() &&
                nanoClock() - have.takenNanos in 0L..StateLimits.SURVEY_FRESH_MS * 1_000_000L
            ) return have.states
            if (takes >= StateLimits.SURVEY_TAKES || work.size < StateLimits.SURVEY_MIN_GAMES) return null
            takes++
            // Before the listing: a change while it is made leaves it stale.
            val epoch = localEpoch.get()
            val asked = nanoClock()
            val states = try {
                localIo.call { if (isPlaying()) null else pass.timer.time(PassTimer.Kind.SURVEY) { survey(games) } }
            } catch (e: Exception) {
                null
            }
            taken = states?.let { TakenLook(it, asked, epoch) }
            return states
        }
        // 2. The eject states, the newest on the server first: most likely the game that was just played elsewhere.
        pass.phase(2)
        passDav.set(TimedDav(server, pass.timer))
        work.sortByDescending { it.serverMs }
        val ejects = work.filter { it.eject }
        var unanswered = 0
        for ((i, w) in ejects.withIndex()) {
            if (ends(ejects.size - i)) return
            val errors = report.errors.size
            syncOne(w.game, report, Look.RUN, w.listed, ::look)
            unanswered = if (report.errors.size > errors && report.failure is DavFailure.Network) unanswered + 1 else 0
            if (unanswered >= MAX_UNANSWERED) {
                report.left = ejects.size - i - 1
                pass.early = true
                return
            }
        }
        // 3. The manual states.
        pass.phase(3)
        val manuals = work.filter { it.manual }
        for ((i, w) in manuals.withIndex()) {
            if (ends(manuals.size - i)) return
            syncManual(w.game, w.listed!!.listing, report, look = ::look)
        }
    }

    /** The files of a core folder; an empty one when the server has no such folder. */
    private fun listing(core: String): DavResult<Listed> {
        val asked = nanoClock()
        val entries = when (val r = timed(PassTimer.Kind.LIST) { dav.propfind(StateLayout.coreDir(core), 1) }) {
            is DavOk -> r.value.filter { !it.isDir }
            is DavFailure.NotFound -> emptyList()
            is DavFailure -> return r
        }
        val stems = entries.filter { it.size != 0L }.mapNotNullTo(HashSet()) { StateLayout.stemOf(it.name) }
        memory { listedStems[core] = stems }
        return DavOk(Listed(ManualStateSync.Listing(entries), asked))
    }

    private fun others(game: LibraryGame): List<String> = try {
        otherCores(game).filter { it != game.core && StateLayout.syncable(game.copy(core = it)) }
    } catch (e: Exception) {
        emptyList()
    }

    private fun sameEtag(a: String?, b: String?): Boolean = if (a == null || b == null) a == b else CloudLayout.sameEtag(a, b)

    /** What a listing says about [game]: a state newer than the synced one, and an announcement (read when it is new). */
    private fun noteListed(game: LibraryGame, entry: DavEntry?, listing: ManualStateSync.Listing) {
        val core = game.core
        val stem = game.saveStem
        val there = entry?.takeIf { it.size != 0L }
        val before = index.newer(core, stem)
        val etag = there?.etag
        when {
            etag == null || sameEtag(etag, index.base(core, stem)?.etag) -> index.setNewer(core, stem, null, lazy = true)
            before != null && sameEtag(before.etag, etag) -> {}
            // looked at in this process and rightly left alone; or this device's own upload, waiting for its sidecar
            memory { looked[id(game)] }?.let { sameEtag(it, etag) } == true || index.pending(core, stem) != null -> {}
            else -> index.setNewer(core, stem, StateIndex.Newer(etag, null), lazy = true)
        }
        val next = listing.get(StateLayout.fileName(stem) + StateLayout.NEXT_SUFFIX)
        if (next == null || next.size == 0L || settledByTime(there?.mtime, next.mtime)) {
            memory { announcements.remove(id(game)) }
            return
        }
        val known = memory { announcements[id(game)] }
        if (known != null && next.etag != null && sameEtag(known.etag, next.etag) && known.serverMs == next.mtime) return
        readAnnouncement(game, dav)
    }

    /** ST7: a state file newer than the announcement, by the server's own times, answers it. */
    private fun settledByTime(stateMs: Long?, nextMs: Long): Boolean = stateMs != null && nextMs > 0L && stateMs > nextMs

    /** Reads the announcement of [game]; null when there is none (kept in memory either way), or the failure. */
    private fun readAnnouncement(game: LibraryGame, client: WebDavApi): DavFailure? {
        val a = when (val r = client.get(StateLayout.next(game.core, game.saveStem), StateLimits.MAX_META_BYTES)) {
            is DavOk -> Announcement(r.value.etag, r.value.mtime, StateMeta.parse(r.value.bytes)?.takeIf { it.core == game.core }, DeviceTag.read(r.value.bytes))
            is DavFailure.NotFound, is DavFailure.TooLarge -> null
            is DavFailure -> return r
        }
        memory { if (a == null) announcements.remove(id(game)) else announcements[id(game)] = a }
        return null
    }

    /**
     * ST7: the state another device announced and has not sent, or null. Settled: the server's state is that one, or
     * was that one when this device last took it. Not counted: this install's own, one that slot sent from this device
     * before it was installed again (what it named is gone with that install: it will never arrive), a state turned down
     * here, one older than 14 days by the server's clock.
     */
    private fun announcedFor(id: StateId): StateAnnounced? {
        val a = memory { announcements[id] } ?: return null
        val meta = a.meta ?: return null
        if (meta.sha256 == index.base(id.core, id.stem)?.sha || meta.sha256 == memory { lastRemote[id] }) return null
        if (meta.sha256 in index.announcedAll(id.core, id.stem) || meta.sha256 == index.pair(id.core, id.stem)?.stateSha) return null
        if (a.device != null && a.device == deviceTag()) return null
        if (meta.sha256 == index.declined(id.core, id.stem)) return null
        val skew = try {
            clockSkewMs()
        } catch (e: Exception) {
            null
        }
        // Without a measured skew this device's clock proves nothing: the announcement counts.
        if (skew != null && a.serverMs > 0L && clock() + skew - a.serverMs > StateLimits.ANNOUNCED_MS) return null
        return StateAnnounced(id, meta, a.serverMs)
    }

    /** ST3: does a light run have to look at the eject state of [game]? Reads nothing. */
    private fun wantsEject(game: LibraryGame, entry: DavEntry?): Boolean {
        val core = game.core
        val stem = game.saveStem
        if (index.isUnsent(core, stem) || index.pending(core, stem) != null || index.announced(core, stem) != null) return true
        val etag = entry?.takeIf { it.size != 0L }?.let { it.etag ?: return false }
        if (sameEtag(etag, index.base(core, stem)?.etag)) return false
        return memory { looked[id(game)] }?.let { sameEtag(it, etag.orEmpty()) } != true
    }

    /**
     * After an eject. [stateWritten]: the eject wrote a new resume state (the save-flush payload
     * said so); only then is it uploaded. [noteEject] comes before it, on the game loader. A state that has no note from
     * there is not sent and not noted here (review M11): the save's own upload has been in between, and may have brought
     * another device's save.
     */
    fun pushAfterExit(game: LibraryGame, stateWritten: Boolean, automatic: Boolean = true): StateReport {
        localEpoch.incrementAndGet()
        val report = StateReport()
        gate(automatic)?.let { report.notRun = it; return report }
        if (!stateWritten && manual == null) return report.also { it.notRun = "no state written at this eject" }
        if (!StateLayout.syncable(game)) return report.also { it.notRun = "not syncable" }
        if (paused(game)) return report.also { it.notRun = "cloud sync paused for this game"; it.paused.add(game.title) }
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return report.also { it.notRun = "a state sync is already running"; it.busy = true }
        try {
            if (isPlaying()) return report.also { it.notRun = "a game is running"; it.gameStarted = true }
            if (!stateWritten) {
                // 3.0.19: no resume state this time, but Polaroids taken during the session still go up.
                syncManualFor(game, report)
                if (report.isEmpty && report.skipped.isEmpty()) report.notRun = "no state written at this eject"
                lastReport = report
                log("cloud manual states after exit of ${game.title}: ${report.summary()}")
                return report
            }
            val learned = io(Look.RUN) { noted(game) }
            if (learned) syncOne(game, report, Look.RUN) else report.notRun = "the eject could not note which save its state goes with"
            syncManualFor(game, report)
            if (!learned && !report.isEmpty) report.notRun = null
        } catch (e: LaunchWaits) {
            report.gameStarted = true
            report.notRun = "a game is running"
        } catch (e: Exception) {
            report.fail("${game.title}: ${e.javaClass.simpleName}")
        } finally {
            index.flush()
            lock.unlock()
        }
        lastReport = report
        log("cloud states after exit of ${game.title}: ${report.summary()}")
        return report
    }

    /** The state in place is the one its eject noted: the pair stands, even if the save here has moved on since. */
    private fun noted(game: LibraryGame): Boolean {
        // Also when a run has sent it, or found it stale, in the meantime: pairing it again would tie it to whatever
        // save is here now.
        val pair = index.pair(game.core, game.saveStem) ?: return false
        val stat = local.stat(game) ?: return false
        return localSha(game, stat, StateReport()) == pair.stateSha
    }

    /**
     * ST9: uploads the eject state that was written when the device went to sleep, while the game is still loaded.
     * After [noteEject], [announce] and [CloudSync.pushSnapshot]; AUTOMATIC only. Nothing on this device is written, and
     * anything but a change made here alone is left for the eject.
     */
    fun pushSnapshot(game: LibraryGame): StateReport {
        localEpoch.incrementAndGet()
        val report = StateReport()
        gate(automatic = true)?.let { report.notRun = it; return report }
        if (!StateLayout.syncable(game)) return report.also { it.notRun = "not syncable" }
        if (paused(game)) return report.also { it.notRun = "cloud sync paused for this game"; it.paused.add(game.title) }
        if (!index.isUnsent(game.core, game.saveStem)) return report.also { it.notRun = "no state written" }
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return report.also { it.notRun = "a state sync is already running"; it.busy = true }
        try {
            syncOne(game, report, Look.SNAPSHOT)
        } finally {
            index.flush()
            lock.unlock()
        }
        lastReport = report
        log("cloud state snapshot of ${game.title}: ${report.summary()}")
        return report
    }

    /**
     * ST9: slot came back with [game] still loaded: the state another device made since, or null. One stat (and the
     * sidecar when it shows another state); nothing is downloaded. In MANUAL too (S1). The player is asked, or the eject asks.
     */
    fun movedOn(game: LibraryGame): StateMeta? {
        try {
            if (gate(automatic = false) != null || !StateLayout.syncable(game) || paused(game)) return null
            val client = dav.withTimeouts(StateLimits.ANNOUNCE)
            val base = index.base(game.core, game.saveStem)
            val entry = client.stat(StateLayout.file(game.core, game.saveStem)).valueOrNull() ?: return null
            if (entry.isDir || entry.size == 0L || (base != null && sameEtag(entry.etag, base.etag))) return null
            val meta = (remote(game, client) as? Remote.Found)?.meta ?: return null
            return meta.takeIf {
                it.sha256 != base?.sha && it.sha256 != index.pair(game.core, game.saveStem)?.stateSha &&
                    it.sha256 != index.declined(game.core, game.saveStem)
            }
        } catch (e: Exception) {
            return null
        }
    }

    /**
     * ST6: the states of games that just got their save here (G1), in every mode but Off and with the first sync still
     * open: the eject state only where there is none, manual states by the usual rules. Uploads nothing. A game in
     * [StateReport.settled] needs no further try.
     */
    fun pullFor(games: Collection<LibraryGame>): StateReport {
        localEpoch.incrementAndGet()
        val report = StateReport()
        if (retired || !enabled()) return report.also { it.notRun = if (retired) "the server account changed" else "save state sync is off" }
        if (isPlaying()) return report.also { it.notRun = "a game is running"; it.gameStarted = true }
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return report.also { it.notRun = "a state sync is already running"; it.busy = true }
        try {
            for ((core, mine) in games.groupBy { it.core }) {
                if (report.stopped != null || report.gameStarted || retired) break
                val wanted = mine.filter { StateLayout.syncable(it) && !paused(it) }
                report.settled.addAll(mine - wanted.toSet())
                if (wanted.isEmpty()) continue
                val listed = when (val l = listing(core)) {
                    is DavOk -> l.value
                    is DavFailure -> {
                        report.fail("$core: the save states could not be listed ($l)", l)
                        if (l is DavFailure.Network) break
                        continue
                    }
                }
                val listing = listed.listing
                for (game in wanted) {
                    CancelScope.stopped()?.let { report.stopped = it }
                    if (isPlaying()) report.gameStarted = true
                    if (report.stopped != null || report.gameStarted || retired) break
                    noteListed(game, listing.get(StateLayout.fileName(game.saveStem)), listing)
                    // With a state here the usual runs decide.
                    val here = try {
                        io(Look.PULL_FOR) { local.stat(game) } != null
                    } catch (e: LaunchWaits) {
                        report.openWhy[id(game)] = WantedOpen(game.title, "a game is running", soon = true)
                        continue
                    } catch (e: Exception) {
                        report.openWhy[id(game)] = WantedOpen(game.title, "its state folder can't be read", soon = false)
                        report.fail("${game.title}: its state folder can't be read (${e.javaClass.simpleName})")
                        continue
                    }
                    val eject = here || syncOne(game, report, Look.PULL_FOR, listed)
                    val errorsBefore = report.errors.size
                    val skippedBefore = report.skipped.size
                    val manuals = manual == null || !ManualLayout.syncable(game) || syncManual(game, listing, report, canPush = false)
                    if (eject && manuals) report.settled.add(game)
                    else if (!manuals && id(game) !in report.openWhy) {
                        val soon = report.gameStarted || report.stopped != null || isPlaying() || report.errors.size > errorsBefore
                        val why = report.skipped.drop(skippedBefore).lastOrNull() ?: "its Polaroids are not finished"
                        report.openWhy[id(game)] = WantedOpen(game.title, why, soon)
                    }
                }
            }
        } finally {
            index.flush()
            lock.unlock()
        }
        lastReport = report
        log("cloud states for new games: ${report.summary()}")
        return report
    }

    // -- the launch (ST5) ------------------------------------------------------------------------

    /**
     * Before a launch, on the game loader, after the save check: what is known about a newer moment of [game]. It
     * answers instead of staying silent, writes nothing here and downloads nothing.
     *
     * @param network there is a network (without one, what the last listing showed still counts).
     * @param check Wait for Cloud Check is on. Off: a request is made only for a state already known to be newer.
     * @param deadlineNanos the end of the launch budget; the check has at least [StateLimits.LAUNCH_MIN_MS] of its own.
     * @param anyMode after USE IT (G2) or for a game that was just downloaded: also in MANUAL.
     */
    fun checkLaunch(
        game: LibraryGame,
        network: Boolean,
        deadlineNanos: Long,
        check: Boolean = true,
        anyMode: Boolean = false,
        lockWaitMs: Long = StateLimits.LAUNCH_LOCK_WAIT_MS,
    ): StateLaunch {
        try {
            if (retired || !enabled() || (!anyMode && manualMode()) || !StateLayout.syncable(game) || paused(game)) return StateLaunch.UpToDate()
            if (!tryLock(lockWaitMs)) return knownWithout(game, NotCheckedWhy.BUSY, null, readLocal(game), check)
            try {
                val here = readLocal(game) ?: return StateLaunch.NotChecked(NotCheckedWhy.ERROR)
                val known = index.newer(game.core, game.saveStem) != null || waiting(game) != null ||
                    index.question(game.core, game.saveStem) != null || announcedFor(id(game)) != null
                if (!network || (!check && !known)) return knownWithout(game, NotCheckedWhy.UNREACHABLE, null, here, check)
                return ask(game, here, deadlineNanos, check)
            } finally {
                index.flush()
                lock.unlock()
            }
        } catch (e: Exception) {
            log("cloud states launch check failed: ${e.javaClass.simpleName}")
            return StateLaunch.NotChecked(NotCheckedWhy.ERROR)
        }
    }

    /** The save and the state here. [side] null: no state. */
    private class Here(val save: String, val side: StateSide?)

    /** Null when the save or the state could not be read. */
    private fun readLocal(game: LibraryGame): Here? {
        val save = local.saveSha(game) ?: return null
        val stat = local.stat(game) ?: return Here(save, null)
        return Here(save, side(game, stat, shaHere(game, stat) ?: return null))
    }

    /** The state here by content; one over the cap is never synced and has no hash ([TOO_BIG]). Null: unreadable. */
    private fun shaHere(game: LibraryGame, stat: LocalStateStat): String? =
        if (stat.size > StateLimits.MAX_STATE_BYTES) TOO_BIG else localSha(game, stat, StateReport())

    private fun ask(game: LibraryGame, here: Here, deadlineNanos: Long, check: Boolean): StateLaunch {
        val end = maxOf(deadlineNanos - nanoClock(), StateLimits.LAUNCH_MIN_MS * 1_000_000L) + nanoClock()
        fun client(): WebDavApi? {
            val left = (end - nanoClock()) / 1_000_000L
            if (left < 50L) return null
            val step = minOf(left, 2_000L).toInt()
            return dav.withTimeouts(DavTimeouts(step, step, left))
        }
        val late = DavFailure.Network("the launch check had no time left")
        val found = when (val r = client()?.let { remote(game, it) } ?: Remote.Failed(late)) {
            is Remote.Failed -> return knownWithout(game, whyOf(r.failure), r.failure, here, check)
            is Remote.Found -> r
            Remote.Absent -> null
        }
        val quick = client()
        val failed = if (quick == null) late else readAnnouncement(game, quick)
        if (settledByTime(found?.entry?.mtime, memory { announcements[id(game)]?.serverMs } ?: 0L)) memory { announcements.remove(id(game)) }
        val rest = when {
            found == null -> nothingThere(game, here, client())
            found.meta == null -> beingSent(game, found, here)
            else -> {
                adoptPending(game, found.meta, client())
                judge(game, found.meta, here, found.entry.etag, record = true)
            }
        }
        if (found == null) {
            val base = index.base(game.core, game.saveStem)?.sha
            noteLeft(game, StateDecide.leftKind(StateDecide.decide(here.side, false, null, base, here.save, skewed()), here.save, here.side, null))
        }
        announcedFor(id(game))?.let { a ->
            if (a.meta.sha256 != here.side?.sha && index.without(game.core, game.saveStem) != a.meta.sha256) {
                return StateLaunch.NotHere(game, StateLaunch.Missing.ANNOUNCED, a.meta.device.ifEmpty { null }, a.meta.madeMs, a.meta.sha256, otherwise = rest)
            }
        }
        // The state file was seen, only the announcement was not: "nothing new" would be a guess.
        if (failed != null && rest is StateLaunch.UpToDate && check) return StateLaunch.NotChecked(whyOf(failed), failed)
        return rest
    }

    private fun whyOf(failure: DavFailure): NotCheckedWhy =
        if (failure is DavFailure.Network || failure is DavFailure.Tls) NotCheckedWhy.UNREACHABLE else NotCheckedWhy.ERROR

    /** No state on the server for this core: is there one for another core of the shelf (E20)? */
    private fun nothingThere(game: LibraryGame, here: Here, client: WebDavApi?): StateLaunch {
        for (core in others(game)) {
            if (memory { listedStems[core]?.contains(game.saveStem) } == true) return StateLaunch.UpToDate(core)
            if (here.side != null || client == null) continue
            val r = client.stat(StateLayout.file(core, game.saveStem))
            if (r is DavOk && !r.value.isDir && r.value.size != 0L) return StateLaunch.UpToDate(core)
        }
        return StateLaunch.UpToDate()
    }

    /** There is a state without a sidecar that describes it: this device's own upload, or one under way elsewhere. */
    private fun beingSent(game: LibraryGame, found: Remote.Found, here: Here): StateLaunch {
        val etag = found.entry.etag
        val sha = CloudLayout.shaFromEtag(etag)
        val mine = here.side?.sha
        if (sameEtag(etag, index.base(game.core, game.saveStem)?.etag) || (sha != null && sha == mine)) return StateLaunch.UpToDate()
        val pending = index.pending(game.core, game.saveStem)
        if (pending != null && pending.sha == mine && pending.size == found.entry.size && sha == null) return StateLaunch.UpToDate()
        val key = sha ?: "etag:${etag.orEmpty()}"
        if (index.without(game.core, game.saveStem) == key || (sha != null && sha == index.declined(game.core, game.saveStem))) {
            return StateLaunch.UpToDate()
        }
        val named = memory { announcements[id(game)]?.meta }?.takeIf { it.sha256 == sha }
        return StateLaunch.NotHere(game, StateLaunch.Missing.UPLOADING, named?.device?.ifEmpty { null }, named?.madeMs ?: 0L, key)
    }

    /** The server's state is known: is it newer than this device's, and may it be taken? */
    private fun judge(game: LibraryGame, meta: StateMeta, here: Here, etag: String?, record: Boolean = false): StateLaunch {
        adoptPending(game, meta)
        val core = game.core
        val stem = game.saveStem
        val base = index.base(core, stem)?.sha
        if (meta.sha256 == index.declined(core, stem)) return StateLaunch.UpToDate().also { if (record) noteLeft(game, null) }
        // Started without it before: its page does not come again. It is still taken once it can be.
        fun left(kind: StateNeedKind, sha: String?) = sha != null && index.isLeft(core, stem, kind.code, sha)
        val pageDone = meta.sha256 == index.without(core, stem)
        val offer = StateOffer(game, meta, waiting(game)?.first == meta, here.side?.sha)
        val otherRom = meta.otherRom(knownRom(game))
        val remoteSide = StateSide(meta.sha256, meta.size, meta.madeMs, meta.save)
        val action = StateDecide.decide(here.side, true, remoteSide, base, here.save, skewed())
        // Only what the server answered now is kept: a look without it changes nothing.
        if (record) noteLeft(game, StateDecide.leftKind(action, here.save, here.side, remoteSide))
        return when (action) {
            StateAction.PULL -> when {
                otherRom -> if (pageDone || left(StateNeedKind.OTHER_ROM, meta.sha256)) StateLaunch.UpToDate() else StateLaunch.OtherRom(offer)
                else -> StateLaunch.Newer(offer)
            }
            StateAction.ASK -> {
                val mine = here.side!!
                index.setQuestion(core, stem, question(game, mine, meta, etag))
                StateLaunch.Both(offer, mine.madeMs, otherRom)
            }
            StateAction.SKIP_SMALLER ->
                if (pageDone || meta.sha256 == base || left(StateNeedKind.TINY, if (here.side!!.size < meta.size) here.side.sha else meta.sha256)) StateLaunch.UpToDate()
                else StateLaunch.Both(offer, here.side!!.madeMs, otherRom, tiny = true)
            // The rest: this device's is the newest, or the server's goes with a save this device does not have,
            // and that is the save check's to say.
            else -> StateLaunch.UpToDate(
                others(game).firstOrNull { here.side == null && memory { listedStems[it]?.contains(stem) } == true },
            )
        }
    }

    /** What can be said without the server: a state downloaded before, an open question, what the last listing showed. */
    private fun knownWithout(game: LibraryGame, why: NotCheckedWhy, failure: DavFailure?, here: Here?, check: Boolean): StateLaunch {
        val core = game.core
        val stem = game.saveStem
        val unknown = if (check || why == NotCheckedWhy.BUSY) StateLaunch.NotChecked(why, failure) else StateLaunch.UpToDate()
        if (here == null) return StateLaunch.NotChecked(NotCheckedWhy.ERROR, failure)
        if (why != NotCheckedWhy.BUSY) {
            waiting(game)?.let { (meta, file) ->
                if (file.length() == meta.size) judge(game, meta, here, meta.etag).let { if (it !is StateLaunch.UpToDate) return it }
            }
        }
        val a = announcedFor(id(game))?.takeIf { it.meta.sha256 != here.side?.sha && it.meta.sha256 != index.without(core, stem) }
        if (a != null) {
            return StateLaunch.NotHere(game, StateLaunch.Missing.ANNOUNCED, a.meta.device.ifEmpty { null }, a.meta.madeMs, a.meta.sha256, failure)
        }
        index.question(core, stem)?.let { q ->
            if (q.localSha == here.side?.sha && q.remoteSha != index.without(core, stem)) {
                return StateLaunch.NotHere(game, StateLaunch.Missing.NOT_DOWNLOADED, q.remoteDevice.ifEmpty { null }, q.remoteMadeMs, q.remoteSha, failure)
            }
        }
        val n = index.newer(core, stem) ?: return unknown
        if (n.meta != null) {
            // The sidecar was read: the same decision as with the server, but it cannot be had now.
            if (judge(game, n.meta, here, n.etag) is StateLaunch.UpToDate) return unknown
            return StateLaunch.NotHere(game, StateLaunch.Missing.NOT_DOWNLOADED, n.meta.device.ifEmpty { null }, n.meta.madeMs, n.meta.sha256, failure)
        }
        val sha = CloudLayout.shaFromEtag(n.etag)
        val key = sha ?: "etag:${n.etag}"
        if (sha != null && (sha == here.side?.sha || sha == index.declined(core, stem))) return unknown
        if (key == index.without(core, stem)) return unknown
        return StateLaunch.NotHere(game, StateLaunch.Missing.NOT_DOWNLOADED, null, 0L, key, failure)
    }

    /**
     * ST5: downloads [offer] (unless it is here already) and puts it in place for the launch; the state that was here is
     * kept as a backup. On the game loader. For [StateLaunch.Newer] without a question, else after the player chose it.
     */
    fun takeNewer(offer: StateOffer, budgetMs: Long = StateLimits.LAUNCH_DOWNLOAD_MS): StateTake {
        localEpoch.incrementAndGet()
        val game = offer.game
        val meta = offer.meta
        fun notHere(failure: DavFailure?): StateTake {
            // The player started without this one before: said again, but not asked again.
            if (index.without(game.core, game.saveStem) == meta.sha256) return StateTake.Failed("it could not be downloaded")
            return StateTake.NotHere(
                StateLaunch.NotHere(game, StateLaunch.Missing.NOT_DOWNLOADED, meta.device.ifEmpty { null }, meta.madeMs, meta.sha256, failure),
            )
        }
        if (retired) return StateTake.Failed("the server account changed")
        val end = nanoClock() + budgetMs * 1_000_000L
        if (!tryLock(minOf(budgetMs, StateLimits.LAUNCH_LOCK_WAIT_MS))) return notHere(null)
        try {
            val report = StateReport()
            val src = waiting(game)?.takeIf { it.first == meta && it.second.length() == meta.size }?.second ?: run {
                val left = ((end - nanoClock()) / 1_000_000L).coerceAtLeast(1L)
                val step = minOf(left, 5_000L).toInt()
                download(game, meta, report, dav.withTimeouts(DavTimeouts(step, step, left))) ?: return notHere(report.failure)
            }
            if (!install(game, src, meta, report, launching = true, seen = Seen(offer.localSha))) {
                return StateTake.Failed(report.errors.firstOrNull() ?: report.skipped.firstOrNull() ?: "not put in place")
            }
            noteLeft(game, null)
            return StateTake.Taken
        } finally {
            index.flush()
            lock.unlock()
        }
    }

    /** ST5: START WITHOUT IT. The page does not return for this state. It is not turned down: a later eject asks. */
    fun startWithout(page: StateLaunch.NotHere) = index.setWithout(page.game.core, page.game.saveStem, page.key)

    /** ST5: START FROM THE SAVE. */
    fun startWithout(page: StateLaunch.OtherRom) =
        index.setWithout(page.offer.game.core, page.offer.game.saveStem, page.offer.meta.sha256)

    // -- ST4 -------------------------------------------------------------------------------------

    /**
     * ST4, for [CloudSync]: who was played on from a save state since the last sync. Takes no lock and never calls the
     * saves engine. A state turned down here (KEEP THIS DEVICE'S, undone) is not ahead.
     *
     * A state on the server counts only when it goes with the save that is on the server: when another device sent its
     * save but not its state, the state that is still there belongs to an older save, and replacing the save leaves
     * nothing behind. The usual case costs one stat; the sidecar and the save are read only for another state.
     *
     * With the states sync off only this device is looked at, and nothing is requested.
     */
    fun sides(game: LibraryGame, askServer: Boolean): StateSides {
        if (retired || !StateLayout.syncable(game)) return StateSides.NEITHER
        if (!enabled()) return StateSides(localAhead(game, off = true), cloudAhead = false)
        return StateSides(localAhead(game), if (askServer) cloudAhead(game) else null)
    }

    private fun localAhead(game: LibraryGame, off: Boolean = false): Boolean? = try {
        localIo.call {
            val stat = local.stat(game) ?: return@call false
            val save = local.saveSha(game) ?: return@call null
            if (stat.size > StateLimits.MAX_STATE_BYTES) return@call !off && local.stateMatchesSave(game, stat)
            val sha = localSha(game, stat, StateReport()) ?: return@call null
            if (sha == index.base(game.core, game.saveStem)?.sha) return@call false
            // Not known which save it goes with: replacing the save would leave this moment behind, so it asks when in doubt.
            when (val pair = index.pair(game.core, game.saveStem)?.takeIf { it.stateSha == sha }?.save) {
                // Sync off: a state from before this was noted does not ask (as before): it may be one that came with its save.
                null -> if (off) index.withSave(game.core, game.saveStem)?.let { it.save == save && it.state != sha } ?: false
                    else local.stateMatchesSave(game, stat)
                UNDONE -> true // put back by the player
                else -> pair == save
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun cloudAhead(game: LibraryGame): Boolean? {
        val core = game.core
        val stem = game.saveStem
        val base = index.base(core, stem)
        val entry = when (val r = dav.stat(StateLayout.file(core, stem))) {
            is DavOk -> r.value
            is DavFailure.NotFound -> return false
            is DavFailure -> return null
        }
        if (entry.isDir || entry.size == 0L) return false
        if (base != null && sameEtag(entry.etag, base.etag)) return false
        val meta = (remote(game, dav) as? Remote.Found)?.meta ?: return null // being sent, or it could not be read
        if (meta.sha256 == base?.sha || meta.sha256 == index.declined(core, stem)) return false
        if (meta.sha256 == index.hash(core, stem)?.sha) return false // the same moment as here
        if (meta.sha256 == index.pending(core, stem)?.sha) return false // this device's own upload, whose answer was lost
        if (meta.size > StateLimits.MAX_STATE_BYTES) return false // no device takes it
        val leftIt = meta.sha256 == index.without(core, stem) || index.isLeft(core, stem, StateNeedKind.OTHER_ROM.code, meta.sha256)
        if (leftIt && meta.otherRom(knownRom(game))) return false // START FROM THE SAVE, or LEAVE IT
        return meta.save == (cloudSave(game) ?: return null)
    }

    /** The [StatePairing] hash of the save files on the server; null when one could not be read. */
    private fun cloudSave(game: LibraryGame): String? {
        val shas = HashMap<String, String?>()
        for (ext in StatePairing.exts(game.core)) {
            val path = CloudLayout.file(game.key(ext))
            val entry = when (val r = dav.stat(path)) {
                is DavOk -> r.value
                is DavFailure.NotFound -> continue
                is DavFailure -> return null
            }
            if (entry.isDir || entry.size == 0L) continue
            shas[ext] = CloudLayout.shaFromEtag(entry.etag) ?: when (val g = dav.get(path, SaveKinds.MAX_SAVE)) {
                is DavOk -> sha256Hex(g.value.bytes)
                is DavFailure -> return null
            }
        }
        return StatePairing.combineShas(game.core, shas)
    }

    // -- T6 --------------------------------------------------------------------------------------

    /** What waits for the player, without the ones left as they are ([leave]) and the open questions ([questions]). */
    fun needs(): List<StateNeed> {
        if (retired || !enabled()) return emptyList()
        return memory { (ejectNeeds.values + manualNeeds.values).flatten() }
            .filter { !index.isLeft(it.game.core, it.game.saveStem, it.kind.code, it.sha) }
    }

    /** LEAVE IT: exactly this content stops counting; another one counts again. */
    fun leave(need: StateNeed) = index.leave(need.game.core, need.game.saveStem, need.kind.code, need.sha)

    /** What slot still does by itself. Reads the index and one private folder, no server. */
    fun owed(): StateOwed {
        if (retired || !enabled()) return StateOwed(emptySet(), emptySet(), emptySet(), emptyList())
        val asked = index.questions().mapTo(HashSet()) { StateId(it.core, it.stem) } + 
            memory { ejectNeeds.filter { e -> e.value.any { it.kind != StateNeedKind.HELD } }.keys.toSet() }
        val announced = memory { announcements.keys.toList() }.mapNotNull { announcedFor(it) }
        return StateOwed(index.unsentGames() - asked, index.newerGames().keys - asked, waitingGames() - asked, announced)
    }

    // -- the launch until 3.0.23 (the glue still calls it) ----------------------------------------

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
                val localSide = stat?.let { s -> localSha(game, s, report)?.let { side(game, s, it) } }
                // 1. A state downloaded while a game ran.
                waiting(game)?.let { (meta, file) ->
                    if (file.length() == meta.size && offerable(localSide, meta, game, save)) {
                        return StateOffer(game, meta, downloaded = true, localSha = localSide?.sha)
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
                return if (offerable(localSide, meta, game, save)) StateOffer(game, meta, downloaded = false, localSha = localSide?.sha) else null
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
        localEpoch.incrementAndGet()
        val game = offer.game
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return false
        try {
            val file = if (offer.downloaded) waiting(game)?.takeIf { it.first == offer.meta }?.second else null
            val src = file ?: download(game, offer.meta, StateReport()) ?: return false
            val ok = install(game, src, offer.meta, StateReport(), launching = true, seen = Seen(offer.localSha))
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
     * RESTORE AUTOSAVE has put state [sha] in place (game loader, in the same go: no eject can come in between). Noted as put
     * back by the player: it is not sent, and nothing replaces it or its save without asking. A state that is known to go with a
     * save (the one in place, restored over itself) keeps that. Killed before this note, the state is one
     * nothing is known about, which is not sent either.
     */
    fun noteRestored(game: LibraryGame, sha: String) {
        localEpoch.incrementAndGet()
        if (index.pair(game.core, game.saveStem)?.stateSha != sha) {
            index.setPair(game.core, game.saveStem, StateIndex.Pair(sha, UNDONE, clock()))
        }
        memory { looked.remove(id(game)) }
    }

    /**
     * The player put this device's previous state [sha] back (undo): the cloud state that was undone is not taken again
     * by itself, and the state put back is never uploaded as if it went with the current save (it goes with an older
     * one) until the next eject pairs a new state. Game loader, right after the state is in place, like [noteRestored]:
     * takes no lock, so that it never waits for a run (a run that looked at the old state changes nothing: it compares
     * the content again before it sends or replaces a state). Another state that is there by now keeps its own note.
     */
    fun noteUndone(game: LibraryGame, sha: String) {
        localEpoch.incrementAndGet()
        index.base(game.core, game.saveStem)?.let { index.setDeclined(game.core, game.saveStem, it.sha) }
        val here = try {
            localIo.call { local.stat(game)?.let { localSha(game, it, StateReport(), forceRead = true) } }
        } catch (e: Exception) {
            null // not known what is there: then nothing is known about it, and it is not sent either
        }
        if (here == sha) noteRestored(game, sha) else memory { looked.remove(id(game)) }
    }

    /**
     * While a game plays (the launch did not wait): looks for a newer cloud state. One that changed only in the cloud
     * is downloaded, without putting it in place. Returns the state another device made since, for one notice; the
     * eject, or the next launch, asks or takes it.
     */
    fun prefetch(game: LibraryGame, automatic: Boolean = true): StateMeta? {
        if (gate(automatic) != null || !StateLayout.syncable(game) || paused(game)) return null
        if (!tryLock(0L)) return null
        try {
            syncOne(game, StateReport(), Look.PREFETCH)
            return index.newer(game.core, game.saveStem)?.meta
        } catch (e: Exception) {
            log("cloud states prefetch failed: ${e.javaClass.simpleName}")
            return null
        } finally {
            index.flush()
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
        if (manual == null || !ManualLayout.syncable(game) || report.gameStarted) return
        when (val l = listing(game.core)) {
            is DavOk -> syncManual(game, l.value.listing, report)
            is DavFailure -> report.fail("${game.title}: manual save states: the server listing failed", l)
        }
    }

    /** False when the game's manual states must be looked at again. */
    private fun syncManual(
        game: LibraryGame, listing: ManualStateSync.Listing, report: StateReport, canPush: Boolean = true, outcome: SlotOutcome = SlotOutcome(),
        /** A pass's look at the folders ([idleSlots]). */
        look: (() -> StatesSurvey?)? = null,
    ): Boolean {
        val m = manual ?: return true
        if (retired) return false
        if (isPlaying()) {
            report.gameStarted = true
            return false
        }
        val marks = index.marksSet(game.core, game.saveStem)
        // Read only for an upload: it goes into the state's sidecar.
        val saveLater: () -> String? = {
            try {
                io(Look.RUN) { timed(PassTimer.Kind.SAVE) { local.saveSha(game) } }
            } catch (e: LaunchWaits) {
                report.gameStarted = true
                null
            } catch (e: Exception) {
                null
            }
        }
        val needs = ArrayList<StateNeed>()
        val emptyHere = idleSlots(game, listing, canPush, outcome, look)
        if (emptyHere != null) passNow?.let { it.quickManual++ }
        val done = m.sync(game, listing, report, canPull = !isPlaying(), saveSha = null, canPush = canPush, needs = needs, outcome = outcome,
            saveLater = saveLater, here = emptyHere) { retired }
        if (isPlaying()) report.gameStarted = true
        if (done || needs.isNotEmpty() || outcome.asks != null) memory { if (!retired) manualNeeds[id(game)] = needs }
        outcome.asks?.let { asks ->
            val before = memory {
                if (retired) return@memory emptyList<SlotQuestion>()
                val old = slotAsks[id(game)].orEmpty()
                // One that can't be answered right now is still a question while both sides hold what it showed.
                val kept = old.mapNotNull { q ->
                    outcome.held.firstOrNull {
                        it.slot == q.slot && SlotDecide.key(it.localSha) == SlotDecide.key(q.localSha) &&
                            SlotDecide.key(it.headSha) == SlotDecide.key(q.headSha)
                    }?.takeIf { asks.none { a -> a.slot == q.slot } }?.let { q.copy(freeSlot = it.freeSlot) }
                }
                slotAsks[id(game)] = (asks + kept).sortedBy { it.slot }
                old
            }
            if (asks.any { a -> before.none { it.sameAs(a) } }) report.slotAsked.add(game.title)
        }
        report.needs.addAll(needs)
        if (done && canPush) index.clearManualUnsent(game.core, game.saveStem, marks)
        return done
    }

    /**
     * This device's slot files, when the survey proves there are none and nothing else is to be done for the game; else
     * null, and the folder is read. No slot bases: a deletion is never noted from a survey. The same folder as before:
     * nothing is forgotten from a survey either.
     */
    private fun idleSlots(
        game: LibraryGame, listing: ManualStateSync.Listing, canPush: Boolean, outcome: SlotOutcome, look: (() -> StatesSurvey?)?,
    ): SlotsHere? {
        if (look == null || isPlaying()) return null
        val place = try {
            look()?.noSlotsAt(game)
        } catch (e: Exception) {
            null
        } ?: return null
        val idle = !isPlaying() && canPush && outcome.answers.isEmpty() &&
            !index.isManualUnsent(game.core, game.saveStem) &&
            listing.manualOf(game.saveStem).isEmpty() &&
            index.slotBases(game.core, game.saveStem).isEmpty() &&
            index.slotsSeen(game.core, game.saveStem)?.place == place
        return if (idle) SlotsHere(place, emptyList()) else null
    }

    /** How a look at one eject state ended. */
    private enum class Ended {
        /** Both sides agree, or nothing is owed. */
        DONE,

        /** The state here is out of date (another save is in use): it is not owed any more. */
        STALE,

        /** Rightly left alone until something changes; the state here stays owed. */
        LEFT,

        /** Not finished: to be looked at again. */
        AGAIN,
    }

    /** What one look found out, for the bookkeeping after it. */
    private class Notes {
        var left: Pair<StateLeftKind, String>? = null
        val needs = ArrayList<StateNeed>()
        var etag: String? = null
        var remote: Remote.Found? = null

        /** The server's state is newer than this device's and was not taken. */
        var newer = false

        /** [Look.PULL_FOR] that is to be tried again: why, and whether slot can finish it by itself now. */
        var why: String? = null
        var soon = true
    }

    /** False when the game must be looked at again. [listed]: may answer for a game with nothing to do ([settledByListing]). */
    private fun syncOne(
        game: LibraryGame, report: StateReport, look: Look, listed: Listed? = null,
        /** A pass's look at the folders ([idleLocal]). */
        survey: (() -> StatesSurvey?)? = null,
    ): Boolean {
        if (!StateLayout.syncable(game)) return true
        if (retired) return false
        val core = game.core
        val stem = game.saveStem
        val marks = index.marksSet(core, stem)
        val seen = Notes()
        val ended = try {
            lookAt(game, report, look, seen, listed, survey)
        } catch (e: LaunchWaits) {
            report.gameStarted = true
            Ended.AGAIN
        } catch (e: Exception) {
            report.fail("${game.title}: ${e.javaClass.simpleName}")
            Ended.AGAIN
        }
        if (retired) return false
        report.needs.addAll(seen.needs)
        val again = ended == Ended.AGAIN
        if (again && look == Look.PULL_FOR) {
            report.openWhy[id(game)] = WantedOpen(game.title, seen.why ?: "not finished", seen.soon)
        }
        memory {
            if (again) looked.remove(id(game)) else looked[id(game)] = seen.etag.orEmpty()
            if (!again || seen.needs.isNotEmpty()) ejectNeeds[id(game)] = seen.needs
        }
        // A run that could not finish its look says nothing new about the state.
        if (look == Look.RUN && (!again || seen.left?.first == StateLeftKind.NO_DESCRIPTION)) {
            noteLeft(game, seen.left)
            report.seenGames.add(game.title)
        }
        val etag = seen.remote?.entry?.etag
        if (seen.newer && etag != null) index.setNewer(core, stem, StateIndex.Newer(etag, seen.remote?.meta), lazy = true)
        else if (!again || (look == Look.PREFETCH && seen.remote?.meta != null)) index.setNewer(core, stem, null, lazy = true)
        if (ended == Ended.DONE || ended == Ended.STALE) {
            if (look != Look.PREFETCH) clearWaiting(game) // in place, or for a save that is not here any more
            index.clearUnsent(core, stem, marks)
            if (index.marksSet(core, stem) == marks) settleAnnounced(game)
        }
        return !again
    }

    /** What was decided about a game, and about which state on the server. */
    private class Judged(val action: StateAction, val remote: Remote.Found?, val remoteSide: StateSide?, val base: String?)

    /** What [idleLocal] proved: the local side, and the server's from the listing it was proven against. */
    private class Idle(val stat: LocalStateStat?, val sha: String?, val remote: Remote)

    /**
     * The local side (stat and sha), when the survey and the listing prove that there is nothing to do; else null and the
     * file is read. Only two cases: no state on either side, and the same state on both sides, recorded already.
     */
    private fun idleLocal(
        game: LibraryGame, look: Look, listed: Listed?, survey: (() -> StatesSurvey?)?,
    ): Idle? {
        if (look != Look.RUN || listed == null || survey == null) return null
        if (isPlaying()) throw LaunchWaits()
        val core = game.core
        val stem = game.saveStem
        if (index.isUnsent(core, stem) || index.pending(core, stem) != null) return null
        val seen = try {
            survey()?.eject(game)
        } catch (e: Exception) {
            null
        } ?: return null
        val remote = remoteFromListing(game, listed) ?: return null
        return when (seen) {
            // Nulls in [Idle] are "no state here"; returning null is "not proven, read it".
            Surveyed.Absent -> if (remote === Remote.Absent) Idle(null, null, remote) else null
            is Surveyed.File -> {
                val found = remote as? Remote.Found ?: return null
                val meta = found.meta ?: return null
                val hash = index.hash(core, stem) ?: return null
                val base = index.base(core, stem) ?: return null
                val same = seen.stat.mtime > 0L && seen.stat.size <= StateLimits.MAX_STATE_BYTES &&
                    hash.size == seen.stat.size && hash.mtime == seen.stat.mtime &&
                    hash.sha == meta.sha256 && meta.size == seen.stat.size &&
                    base.sha == hash.sha && base.etag != null && base.etag == found.entry.etag
                if (same) Idle(seen.stat, hash.sha, remote) else null
            }
        }
    }

    private fun lookAt(
        game: LibraryGame, report: StateReport, look: Look, seen: Notes, listed: Listed?, survey: (() -> StatesSurvey?)?,
    ): Ended {
        val core = game.core
        val stem = game.saveStem
        fun need(kind: StateNeedKind, sha: String, detail: String) = seen.needs.add(StateNeed(game, kind, sha, detail))

        val idle = idleLocal(game, look, listed, survey)
        val (stat, sha) = idle?.let { kotlin.Pair(it.stat, it.sha) } ?: io(look) {
            val stat = timed(PassTimer.Kind.STAT) { local.stat(game) }
            var sha = stat?.let { localSha(game, it, report) }
            // Owed, but not the state its eject noted: the remembered hash may be wrong (same size, same time), so it is read.
            if (sha != null && index.isUnsent(core, stem) && index.pair(core, stem)?.stateSha != sha) sha = localSha(game, stat!!, report, forceRead = true)
            kotlin.Pair(stat, sha)
        }
        // Read only when something depends on it ([StateDecide.withoutSave]): it reads every save file of the game.
        val save: String? by lazy { io(look) { timed(PassTimer.Kind.SAVE) { local.saveSha(game) } } }
        if (stat != null && sha == null) { // unreadable or too big: reported
            if (stat.size <= StateLimits.MAX_STATE_BYTES) return Ended.AGAIN
            need(StateNeedKind.TOO_BIG, "${stat.size}-${stat.mtime}", "this device's save state is over ${StateLimits.MAX_STATE_BYTES shr 20} MiB")
            return Ended.DONE
        }
        val localSide = if (stat != null && sha != null) side(game, stat, sha) else null
        fun judge(from: Remote.Found?): Judged {
            val meta = from?.meta
            if (meta != null) adoptPending(game, meta, dav)
            val there = meta?.let { StateSide(it.sha256, it.size, it.madeMs, it.save) }
            val base = index.base(core, stem)?.sha
            var action = StateDecide.withoutSave(localSide, from != null, there)
                ?: StateDecide.decide(localSide, from != null, there, base, save, skewed())
            val declined = meta != null && meta.sha256 == index.declined(core, stem)
            if (action == StateAction.PULL && declined) action = StateAction.NOTHING
            // M1: the player already turned this cloud state down (launch offer or KEEP THIS DEVICE): that answer
            // stands, so it is this device's state that goes up (with the hold and S2 checks; the cloud's kept as .a-).
            if (action == StateAction.ASK && declined) {
                // N1: the same tiny-state guard (G1) as any push.
                action = if (localSide?.pairedSave == null) {
                    StateAction.SKIP_UNPAIRED_LOCAL // kept here, never sent as a moment of this save
                } else if (there != null && ShrinkGuard.stateShrinks(there.size, localSide.size)) {
                    StateAction.SKIP_SMALLER
                } else {
                    StateAction.PUSH
                }
            }
            return Judged(action, from, there, base)
        }
        // The folder's listing is enough for a game with nothing to do; whatever is acted on is asked for again.
        // An idle answer keeps the server side it was proven with: asked again, the listing could be too old by now, and a
        // survey's local side must never be judged against a fresh server one.
        val quick = if (idle != null) idle.remote else listed?.let { remoteFromListing(game, it) }
        val soon = quick?.let { judge(it as? Remote.Found) }?.takeIf { settledByListing(game, it.action, it.remote, sha) }
        if (idle != null) {
            // A survey only ever ends in "nothing to do". Should it come to anything else after all, nothing of it is
            // used: the game is looked at again, file by file.
            if (soon == null || (soon.action != StateAction.NOTHING && soon.action != StateAction.RECORD_BASE)) {
                return lookAt(game, report, look, seen, listed, null)
            }
            passNow?.let { it.quickEject++ }
        }
        val judged = soon ?: run {
            val first = when (val r = remote(game, dav)) {
                is Remote.Failed -> {
                    report.fail("${game.title}: ${r.failure}", r.failure)
                    return Ended.AGAIN
                }
                is Remote.Found -> r
                Remote.Absent -> null
            }
            val known = (if (first != null && first.meta == null) repairPending(game, first, report) else null) ?: first
            judge(if (known != null && look == Look.RUN) describe(game, known) else known)
        }
        val remote = judged.remote
        seen.remote = remote
        seen.etag = remote?.entry?.etag
        val meta = remote?.meta
        val remoteSide = judged.remoteSide
        val base = judged.base
        // Its device never described the cloud's state: it can be replaced once that is certain ([StateDecide.replacesAbandoned]).
        val nameless = remote?.takeIf { look == Look.RUN && judged.action == StateAction.SKIP_REMOTE_UNKNOWN && !ownUpload(game, it.entry) }
        val namelessSha = nameless?.let { CloudLayout.shaFromEtag(it.entry.etag) }
        val namelessAge = nameless?.let { serverAge(it.entry.mtime) }
        val abandonedSha = namelessSha?.takeIf {
            nameless.unannounced && StateDecide.replacesAbandoned(localSide, save, base, nameless.entry.size, it, namelessAge)
        }
        val action = if (abandonedSha != null) StateAction.PUSH else judged.action
        seen.newer = action == StateAction.PULL || action == StateAction.ASK || (action == StateAction.SKIP_SMALLER && meta?.sha256 != base)
        // NOTHING and RECORD_BASE leave nothing to tell, and must not read the save to find that out.
        seen.left = if (action == StateAction.NOTHING || action == StateAction.RECORD_BASE) null
        else StateDecide.leftKind(action, save, localSide, remoteSide)
        // Without a description for long enough it is not "being written" any more: the player is told.
        val written = remote?.entry?.mtime ?: 0L
        if (action == StateAction.SKIP_REMOTE_UNKNOWN && written > 0 &&
            clock() + (clockSkewMs() ?: 0L) - written >= StateLimits.NO_DESCRIPTION_MS) {
            seen.left = StateLeftKind.NO_DESCRIPTION to remote?.entry?.etag.orEmpty()
        }
        when (look) {
            Look.PREFETCH -> if (action != StateAction.PULL) return Ended.AGAIN
            Look.SNAPSHOT -> {
                val alone = action == StateAction.PUSH_NEW || action == StateAction.RECORD_BASE ||
                    (action == StateAction.PUSH && meta?.sha256 == base)
                if (!alone) {
                    report.skipped.add("${game.title}: the sleeping game's state is left for the eject ($action)")
                    return Ended.AGAIN
                }
            }
            Look.PULL_FOR -> if (action != StateAction.PULL) {
                // Not here yet, or its sidecar is not: worth another try. Anything else is not for this device.
                seen.why = when {
                    announcedFor(id(game)) != null -> "another device has not sent its state yet"
                    remote == null -> return Ended.DONE // the server has none
                    action == StateAction.SKIP_REMOTE_UNKNOWN -> "the cloud state has no description yet"
                    save == null -> "its save here can't be compared (too big or unreadable)"
                    else -> return Ended.DONE
                }
                seen.soon = false
                return Ended.AGAIN
            }
            Look.RUN -> {}
        }
        // S-ASK / L3: a question that no longer applies (one side moved on, both are the same now, or neither goes
        // with the save) is closed; a transient skip (sidecar being written, too big, smaller) leaves it as it is.
        if (action in CLOSES_QUESTION) index.setQuestion(core, stem, null)
        fun hold(): String? = try {
            if (look == Look.SNAPSHOT) snapshotHold(game) else saveHold(game)
        } catch (e: Exception) {
            "its save could not be checked"
        }
        /** The state here does not go with the save here. */
        fun stale(): Ended = when {
            save == null -> Ended.AGAIN
            // Its eject could not note the save: it is not on the server, and that is not to look like "all done".
            localSide != null && localSide.pairedSave == null && index.isUnsent(core, stem) &&
                index.pair(core, stem)?.stateSha != localSide.sha -> Ended.LEFT
            else -> Ended.STALE
        }
        /** The state stays here, and is sent once its save is clean. */
        fun held(why: String): Ended {
            index.markUnsent(core, stem)
            if (look != Look.SNAPSHOT && isPlaying()) report.gameStarted = true
            else need(StateNeedKind.HELD, localSide?.sha.orEmpty(), why)
            return Ended.AGAIN
        }
        when (action) {
            StateAction.NOTHING -> return Ended.DONE
            StateAction.RECORD_BASE -> {
                index.setBase(core, stem, StateIndex.Base(sha!!, remote?.entry?.etag))
                report.recorded.add(game.title)
                return Ended.DONE
            }
            StateAction.PUSH_NEW, StateAction.PUSH -> {
                val hold = hold()
                if (hold != null) {
                    report.skipped.add("${game.title}: state not uploaded: $hold")
                    log("cloud states: ${game.title} held: $hold")
                    return held(hold)
                }
                // S2: the hold may have waited for the save's exit push, which can change the save (a pull):
                // the decision above was made with the old one, so it is not acted on.
                if (io(look) { timed(PassTimer.Kind.SAVE) { local.saveSha(game) } } != save) {
                    report.skipped.add("${game.title}: state not uploaded: the save changed during this sync (the next one decides again)")
                    log("cloud states: ${game.title}: save changed while the state waited; not uploaded")
                    index.markUnsent(core, stem)
                    return Ended.AGAIN
                }
                if (push(game, localSide!!, remote, report, look, abandonedSha)) {
                    seen.etag = index.base(core, stem)?.etag
                    return Ended.DONE
                }
                index.markUnsent(core, stem)
                return Ended.AGAIN
            }
            StateAction.PULL -> {
                if (meta!!.otherRom(knownRom(game))) {
                    report.skipped.add("${game.title}: the cloud state was made with another version of this ROM (asked at the launch)")
                    need(StateNeedKind.OTHER_ROM, meta.sha256, "made with another version of this ROM")
                    return Ended.LEFT
                }
                val file = waiting(game)?.takeIf { it.first == meta && it.second.length() == meta.size }?.second
                    ?: download(game, meta, report) ?: return Ended.AGAIN
                if (isPlaying() || look == Look.PREFETCH) {
                    keepWaiting(game, meta, file)
                    report.waiting.add(game.title)
                    if (look != Look.PREFETCH) report.gameStarted = true
                    return Ended.AGAIN
                }
                if (!install(game, file, meta, report, launching = false, seen = Seen(sha))) return Ended.AGAIN
                seen.newer = false
                return Ended.DONE
            }
            StateAction.SKIP_PAIRING -> {
                report.skipped.add(
                    if (save == null) "${game.title}: its save here can't be compared (too big or unreadable)"
                    else "${game.title}: the cloud state goes with another save",
                )
                return if (save == null) Ended.AGAIN else Ended.DONE
            }
            StateAction.SKIP_UNPAIRED_LOCAL -> {
                report.skipped.add(
                    if (localSide?.pairedSave == null) "${game.title}: it is not known which save this device's state goes with; the next eject sends a new one"
                    else "${game.title}: this device's state may be older than its save",
                )
                return stale()
            }
            StateAction.SKIP_REMOTE_UNKNOWN -> {
                // A new state here waits behind it, and it can't be told when, or as what, the cloud's may be replaced.
                val waits = nameless != null && seen.left?.first == StateLeftKind.NO_DESCRIPTION && (namelessSha == null || namelessAge == null) &&
                    save != null && localSide != null && localSide.pairedSave == save && localSide.sha != base
                report.skipped.add(
                    if (waits) "${game.title}: the cloud state was never finished by its device; this device's state is not uploaded"
                    else "${game.title}: the cloud state is being written or has no description",
                )
                return Ended.AGAIN
            }
            StateAction.SKIP_TOO_BIG -> {
                report.skipped.add("${game.title}: state over ${StateLimits.MAX_STATE_BYTES shr 20} MiB")
                need(StateNeedKind.TOO_BIG, meta?.sha256.orEmpty(), "the cloud's save state is over ${StateLimits.MAX_STATE_BYTES shr 20} MiB")
                return Ended.LEFT
            }
            StateAction.UNDECIDED -> {
                report.skipped.add("${game.title}: neither state goes with this device's save")
                return stale()
            }
            StateAction.ASK -> {
                // S-ASK: while the save itself is not clean (a question, a fresh start, its push not done) the
                // state question waits: the save is answered first, then the state is looked at again.
                val hold = hold()
                if (hold != null) {
                    // A launch says nothing about the save: an open question stays as it is.
                    if (isPlaying()) throw LaunchWaits()
                    // M3: an open question is closed while the save is not clean (it comes back once it is), so
                    // it can never be answered past the save's own question.
                    index.setQuestion(core, stem, null)
                    report.skipped.add("${game.title}: state question waits: $hold")
                    return held(hold)
                }
                return when (index.setQuestion(core, stem, question(game, localSide!!, meta!!, remote.entry.etag))) {
                    true -> {
                        report.asked.add(game.title) // M4: told once per new question
                        log("cloud states: ${game.title}: both eject states changed; the player chooses")
                        Ended.LEFT
                    }
                    false -> {
                        report.open++
                        Ended.LEFT
                    }
                    null -> {
                        report.skipped.add("${game.title}: the state question could not be stored") // L4
                        Ended.AGAIN
                    }
                }
            }
            StateAction.SKIP_SMALLER -> {
                val mineIsTiny = (localSide?.size ?: 0L) < (remoteSide?.size ?: 0L)
                report.skipped.add(
                    if (mineIsTiny) "${game.title}: this device's state is much smaller than the cloud's (not uploaded over it)"
                    else "${game.title}: the cloud's state is much smaller than this device's (not taken)",
                )
                need(StateNeedKind.TINY, (if (mineIsTiny) localSide?.sha else meta?.sha256).orEmpty(),
                    if (mineIsTiny) "this device's save state is suspiciously small" else "the cloud's save state is suspiciously small")
                return Ended.LEFT
            }
        }
    }

    /** The undescribed file [entry] is, or may be, what this device was uploading: [repairPending] settles it. */
    private fun ownUpload(game: LibraryGame, entry: DavEntry): Boolean {
        val p = index.pending(game.core, game.saveStem) ?: return false
        return p.prevEtag != entry.etag || p.sha == CloudLayout.shaFromEtag(entry.etag)
    }

    /** How long a file of the server's time [mtime] has been there, by the server's clock; null when that is not certain. */
    private fun serverAge(mtime: Long): Long? = try {
        if (mtime <= 0L || clockSkewed()) null else clockSkewMs()?.let { clock() + it - mtime }
    } catch (e: Exception) {
        null
    }

    private fun question(game: LibraryGame, mine: StateSide, meta: StateMeta, etag: String?) = StateIndex.Question(
        game.core, game.saveStem, mine.sha, mine.size, mine.madeMs,
        meta.sha256, etag.orEmpty(), meta.size, meta.madeMs, StateMeta.clean(meta.device),
    )

    private fun knownRom(game: LibraryGame): String? = try {
        local.knownRomIdentity(game)
    } catch (e: Exception) {
        null
    }

    /** The sidecar this device writes for a state. */
    private fun sidecarOf(game: LibraryGame, sha: String, size: Long, etag: String, madeMs: Long, save: String) = StateMeta(
        sha, size, etag, madeMs, StateMeta.clean(CloudLayout.safeDevice(safe { deviceName() })), StateMeta.clean(appVersion), game.core, save,
        knownRom(game) ?: RomIdentity.NONE, index.disc(game.core, game.saveStem, sha),
    )

    /**
     * ST7: this install announced a state and is done with the game. When the server has that state (or a later one of
     * this device) the announcement is answered. Otherwise the state was dropped (KEEP CLOUD, stale): the
     * announcement then names the state that counts now, or nothing. Another device's newer announcement stays. Best
     * effort: a failure leaves the note, and the next run tries again.
     */
    private fun settleAnnounced(game: LibraryGame) {
        val core = game.core
        val stem = game.saveStem
        val mine = index.announced(core, stem) ?: return
        val base = index.base(core, stem)?.sha
        if (base == mine) return index.clearAnnounced(core, stem, mine)
        try {
            val path = StateLayout.next(core, stem)
            val now = when (val r = dav.get(path, StateLimits.MAX_META_BYTES)) {
                is DavOk -> r.value
                is DavFailure.NotFound -> return index.clearAnnounced(core, stem, mine)
                is DavFailure -> return
            }
            if (StateMeta.parse(now.bytes)?.sha256 in index.announcedAll(core, stem)) {
                val counts = (remote(game, dav) as? Remote.Found)?.meta
                val bytes = counts?.copy(etag = StateMeta.NO_ETAG)?.format()?.toByteArray(Charsets.UTF_8) ?: StateMeta.WITHDRAWN
                val r = dav.put(path, bytes, PutCondition.IfMatch(now.etag ?: return))
                if (r is DavFailure && r !is DavFailure.PreconditionFailed) return
                log("cloud states: ${game.title}: the announced state is not sent any more")
            }
            index.clearAnnounced(core, stem, mine)
        } catch (e: Exception) {
            log("cloud states: ${game.title}: the announcement was not updated: ${e.javaClass.simpleName}")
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
        if (retired) return null
        val meta = sidecarOf(game, p.sha, p.size, etag, p.madeMs, p.paired)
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

    /**
     * The server's state is the one this device was uploading when the answer got lost: it is the last synced one. Without
     * this the next eject would take it for another device's. The same when another device has gone on from it: it then
     * kept a copy of it ([keepReplaced]), and what is there now follows it.
     */
    private fun adoptPending(game: LibraryGame, meta: StateMeta, client: WebDavApi? = null) {
        val p = index.pending(game.core, game.saveStem) ?: return
        if (p.sha != meta.sha256) {
            val kept = client?.stat(StateLayout.kept(game.core, game.saveStem, p.sha))?.valueOrNull() ?: return
            if (kept.isDir || kept.size != p.size || CloudLayout.shaFromEtag(kept.etag)?.let { it != p.sha } == true) return
            index.setBase(game.core, game.saveStem, StateIndex.Base(p.sha, null))
            index.setPending(game.core, game.saveStem, null)
            return
        }
        index.setBase(game.core, game.saveStem, StateIndex.Base(meta.sha256, meta.etag))
        index.setPending(game.core, game.saveStem, null)
    }

    /**
     * The local side. Its save is only what an eject, a sleep or a taken cloud state noted; never guessed from the file
     * times: a restored autosave is an old moment in a new file, and was sent as if it went with the save of now.
     */
    private fun side(game: LibraryGame, stat: LocalStateStat, sha: String): StateSide {
        val pair = index.pair(game.core, game.saveStem)?.takeIf { it.stateSha == sha }
            ?: return StateSide(sha, stat.size, stat.mtime, null)
        return StateSide(sha, stat.size, pair.madeMs, pair.save.takeIf { it != UNDONE })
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
            val sha = timed(PassTimer.Kind.HASH) { if (local.copyTo(game, tmp)) sha256Of(tmp) else null } ?: return null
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
        /**
         * [from]: where [meta] comes from when the sidecar on the server does not describe the file. [unannounced]: the
         * announcement was looked for, and there is none about this file.
         */
        class Found(
            val entry: DavEntry, val meta: StateMeta?, val metaEtag: String?, val metaPresent: Boolean, val from: Source = Source.SIDECAR,
            val unannounced: Boolean = false,
        ) : Remote()

        enum class Source { SIDECAR, ANNOUNCEMENT, BASE }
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
                val meta = StateMeta.parse(m.value.bytes)?.takeIf { describes(it, entry, game) }
                if (meta != null) {
                    memory { lastRemote[id(game)] = meta.sha256 }
                    // Not fetched again while the listing shows the same sidecar ([remoteFromListing]).
                    val name = StateLayout.fileName(game.saveStem)
                    if (index.sidecar(game.core, game.saveStem, name, m.value.etag) != meta) {
                        index.setSidecar(game.core, game.saveStem, name, m.value.etag, meta)
                    }
                }
                if (meta != null) Remote.Found(entry, meta, m.value.etag, true) else undescribed(game, client, entry, m.value.etag, true)
            }
            is DavFailure.NotFound -> undescribed(game, client, entry, null, false)
            is DavFailure.TooLarge -> Remote.Found(entry, null, null, true)
            is DavFailure -> Remote.Failed(m)
        }
    }

    /**
     * The file is there but nothing describes it: its device fell asleep between the two uploads, maybe for weeks. It is
     * known all the same when it is the one last synced here, or when its ETag names the content and the announcement
     * (ST7) is about exactly that content.
     */
    private fun undescribed(game: LibraryGame, client: WebDavApi, entry: DavEntry, metaEtag: String?, metaPresent: Boolean): Remote.Found {
        val none = Remote.Found(entry, null, metaEtag, metaPresent)
        val etag = entry.etag ?: return none
        val base = index.base(game.core, game.saveStem)
        if (base != null && sameEtag(base.etag, etag)) {
            val save = index.pair(game.core, game.saveStem)?.takeIf { it.stateSha == base.sha }?.save ?: UNKNOWN_SAVE
            return Remote.Found(entry, StateMeta(base.sha, entry.size, etag, 0L, "", "", game.core, save), metaEtag, metaPresent, Remote.Source.BASE)
        }
        val sha = CloudLayout.shaFromEtag(etag) ?: return none
        if (index.pending(game.core, game.saveStem)?.sha == sha) return none // this device's own: repairPending
        val said = when (val a = client.get(StateLayout.next(game.core, game.saveStem), StateLimits.MAX_META_BYTES)) {
            is DavOk -> StateMeta.parse(a.value.bytes)
            is DavFailure.NotFound, is DavFailure.TooLarge -> null
            is DavFailure -> return none // not known
        }
        if (said == null || said.sha256 != sha || said.core != game.core || (entry.size >= 0 && said.size != entry.size)) {
            return Remote.Found(entry, null, metaEtag, metaPresent, unannounced = true)
        }
        memory { lastRemote[id(game)] = sha }
        return Remote.Found(entry, said.copy(etag = etag), metaEtag, metaPresent, Remote.Source.ANNOUNCEMENT)
    }

    /**
     * The missing sidecar is written from the announcement, so that every device can use the state even after the next
     * announcement. Its own device then finds its upload finished ([adoptPending]).
     */
    private fun describe(game: LibraryGame, found: Remote.Found): Remote.Found {
        if (found.from != Remote.Source.ANNOUNCEMENT || retired || !putMeta(game, found.meta!!, found)) return found
        log("cloud states: ${game.title}: the missing description was written from the announcement")
        return remote(game, dav) as? Remote.Found ?: found
    }

    /**
     * What a fresh listing says about the state of [game], without a request, or null when the server must be asked: the
     * listing is too old, an upload of this device is not settled, or the sidecar was not read before or does not
     * describe the listed file.
     */
    private fun remoteFromListing(game: LibraryGame, listed: Listed): Remote? {
        val age = nanoClock() - listed.takenNanos
        if (age < 0L || age > StateLimits.LISTING_FRESH_MS * 1_000_000L || index.pending(game.core, game.saveStem) != null) return null
        val name = StateLayout.fileName(game.saveStem)
        val entry = listed.listing.get(name)?.takeIf { it.size != 0L } ?: return Remote.Absent
        val metaEtag = listed.listing.get(name + StateLayout.META_SUFFIX)?.etag ?: return null
        val meta = index.sidecar(game.core, game.saveStem, name, metaEtag)?.takeIf { describes(it, entry, game) } ?: return null
        memory { lastRemote[id(game)] = meta.sha256 }
        return Remote.Found(entry, meta, metaEtag, true)
    }

    /**
     * May [action], decided on a listing, stand? Only what sends, takes, asks and records nothing, and a create-only
     * upload (a state that is there by now makes it fail). [StateAction.RECORD_BASE] when that very state is recorded
     * already: every game that is the same on both sides.
     */
    private fun settledByListing(game: LibraryGame, action: StateAction, remote: Remote.Found?, sha: String?): Boolean = when (action) {
        StateAction.NOTHING, StateAction.SKIP_PAIRING, StateAction.SKIP_UNPAIRED_LOCAL, StateAction.UNDECIDED,
        StateAction.SKIP_TOO_BIG, StateAction.SKIP_SMALLER -> true
        StateAction.PUSH_NEW -> remote == null
        StateAction.RECORD_BASE -> index.base(game.core, game.saveStem).let { it != null && it.sha == sha && it.etag != null && it.etag == remote?.entry?.etag }
        StateAction.PUSH, StateAction.PULL, StateAction.ASK, StateAction.SKIP_REMOTE_UNKNOWN -> false
    }

    /** [meta] describes exactly the file [entry]. */
    private fun describes(meta: StateMeta, entry: DavEntry, game: LibraryGame): Boolean =
        entry.etag != null && meta.etag == entry.etag && (entry.size < 0 || meta.size == entry.size) && meta.core == game.core &&
            (CloudLayout.shaFromEtag(entry.etag)?.let { it == meta.sha256 } ?: true)

    /**
     * True when the state is on the server, with its sidecar, and recorded. [abandonedSha]: the content of the cloud's
     * state when nothing describes it and it may be replaced all the same ([StateDecide.replacesAbandoned]).
     */
    private fun push(
        game: LibraryGame, side: StateSide, remote: Remote.Found?, report: StateReport, look: Look = Look.RUN, abandonedSha: String? = null,
    ): Boolean {
        val core = game.core
        val stem = game.saveStem
        val tmp = tempFile("up")
        try {
            if (!io(look) { local.copyTo(game, tmp) }) return false
            val sha = sha256Of(tmp)
            if (sha != side.sha) {
                index.setHash(core, stem, StateIndex.Hash(-1L, 0L, sha)) // never trust the remembered one again
                report.skipped.add("${game.title}: the state changed during the sync")
                return false
            }
            val condition = if (remote == null) PutCondition.CreateOnly
            else PutCondition.IfMatch(remote.entry.etag ?: run {
                report.skipped.add("${game.title}: the server sent no ETag for the cloud state")
                return false
            })
            val client = transfer
            // E ii: the cloud's state is kept under an immutable name before it is replaced.
            // ST9: not a snapshot of a sleeping game this install uploaded itself: its next moment follows it anyway.
            val ownSnapshot = remote?.meta != null && remote.meta.sha256 == index.snapshot(core, stem)
            if (remote != null && !ownSnapshot) {
                val kept = if (abandonedSha != null) keepAbandoned(game, remote, abandonedSha, client, report)
                else keepReplaced(game, remote, client, report)
                if (!kept) return false
            }
            if (retired) return false
            val madeMs = side.madeMs.takeIf { it > 0 } ?: clock()
            val paired = side.pairedSave ?: return false // never sent without the save it goes with
            index.setPending(core, stem, StateIndex.Pending(sha, tmp.length(), madeMs, paired, remote?.entry?.etag.orEmpty()))
            var put = client.putFile(StateLayout.file(core, stem), tmp, condition)
            if (put is DavFailure.Conflict) {
                client.mkdirs(StateLayout.coreDir(core))
                put = client.putFile(StateLayout.file(core, stem), tmp, condition)
            }
            if (put is DavFailure.PreconditionFailed && condition == PutCondition.CreateOnly) {
                put = overEmpty(client, StateLayout.file(core, stem), tmp) ?: put
            }
            val putEtag = when (put) {
                is DavOk -> put.value.etag
                is DavFailure.PreconditionFailed -> {
                    index.setPending(core, stem, null)
                    report.skipped.add("${game.title}: the cloud state changed during the sync")
                    return false
                }
                is DavFailure -> {
                    // A cut-off request may still have reached the server: the pending record stays and the next
                    // run checks the server file against it (it never trusts it without comparing the content).
                    report.fail("${game.title}: upload failed ($put)", put)
                    return false
                }
            }
            // G3: one PROPFIND of the file (never a download: states are large) must show this
            // device's size and the ETag the PUT returned (and the sha when the ETag carries one).
            // Until it does, no sidecar is written (other devices skip the file) and no base.
            val seen = when (val st = client.stat(StateLayout.file(core, stem))) {
                is DavOk -> st.value
                is DavFailure -> {
                    report.fail("${game.title}: the uploaded state could not be checked ($st)", st)
                    return false
                }
            }
            UploadCheck.stateProblem(sha, tmp.length(), putEtag, seen)?.let { why ->
                report.fail("${game.title}: state uploaded, but $why; not recorded")
                return false
            }
            val etag = putEtag ?: seen.etag
            if (etag == null) {
                report.fail("${game.title}: the server sent no ETag for the uploaded state")
                return false
            }
            val meta = sidecarOf(game, sha, tmp.length(), etag, madeMs, paired)
            // Another device may have described this very upload first, from the announcement ([describe]).
            fun describedAlready() = (dav.get(StateLayout.meta(core, stem), StateLimits.MAX_META_BYTES) as? DavOk)
                ?.value?.bytes?.let { StateMeta.parse(it) }?.let { it.sha256 == sha && it.etag == etag && it.save == paired } == true
            if (putMeta(game, meta, remote)) {
                // G3: the sidecar is small: read it back whole.
                val metaBack = dav.get(StateLayout.meta(core, stem), StateLimits.MAX_META_BYTES)
                if (metaBack !is DavOk || StateMeta.parse(metaBack.value.bytes) != meta) {
                    report.fail("${game.title}: the state description could not be read back as written; not recorded")
                    return false
                }
            } else if (!describedAlready()) {
                // The state is up but the sidecar is not: other devices skip it until the next push.
                report.fail("${game.title}: the state description was not written")
                return false
            }
            index.setBase(core, stem, StateIndex.Base(sha, etag))
            index.setPending(core, stem, null)
            index.setSnapshot(core, stem, if (look == Look.SNAPSHOT) sha else null)
            memory { lastRemote[id(game)] = sha }
            report.pushed.add(game.title)
            log("cloud: uploaded the save state of ${game.title}")
            if (look == Look.SNAPSHOT || !isPlaying()) putPicture(game, sha)
            return true
        } catch (e: IOException) {
            report.fail("${game.title}: ${e.javaClass.simpleName}")
            return false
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
        when (val r = copyOnce(game, client, from, to)) {
            is DavOk, is DavFailure.PreconditionFailed -> {}
            is DavFailure.NotFound -> return true // gone meanwhile: the If-Match upload then fails on its own
            is DavFailure -> {
                report.fail("${game.title}: the cloud state could not be kept before replacing it ($r); not uploaded", r)
                return false
            }
        }
        val seen = client.stat(to).valueOrNull()
        val shaInTag = CloudLayout.shaFromEtag(seen?.etag)
        if (seen == null || seen.isDir || (seen.size >= 0 && seen.size != meta.size) || (shaInTag != null && shaInTag != meta.sha256)) {
            report.fail("${game.title}: the kept copy of the cloud state does not match it; not uploaded")
            return false
        }
        if (remote.metaPresent && remote.from == Remote.Source.SIDECAR) {
            when (val r = copyOnce(game, client, StateLayout.meta(game.core, game.saveStem), to + StateLayout.META_SUFFIX)) {
                is DavOk, is DavFailure.PreconditionFailed, is DavFailure.NotFound -> {}
                is DavFailure -> log("cloud states: the kept state's description was not copied: $r")
            }
        }
        log("cloud states: ${game.title}: the replaced cloud state is kept as ${to.substringAfterLast('/')}")
        return true
    }

    /**
     * [keepReplaced] for a cloud state without a description, whose content [sha] only the server's ETag names. Its
     * description may have come meanwhile: then nothing is replaced. The copy counts as kept only when the server says that
     * it has the same size and the same content. No sidecar is copied: there is none for it.
     */
    private fun keepAbandoned(game: LibraryGame, remote: Remote.Found, sha: String, client: WebDavApi, report: StateReport): Boolean {
        when (val m = client.get(StateLayout.meta(game.core, game.saveStem), StateLimits.MAX_META_BYTES)) {
            is DavOk -> if (StateMeta.parse(m.value.bytes)?.let { describes(it, remote.entry, game) } == true) {
                report.skipped.add("${game.title}: the cloud state changed during the sync (its description arrived)")
                return false
            }
            is DavFailure.NotFound -> {}
            is DavFailure -> {
                report.fail("${game.title}: the cloud state's description could not be read ($m); not uploaded", m)
                return false
            }
        }
        val to = StateLayout.kept(game.core, game.saveStem, sha)
        when (val r = copyOnce(game, client, StateLayout.file(game.core, game.saveStem), to)) {
            is DavOk, is DavFailure.PreconditionFailed -> {} // 412: kept already; checked below
            is DavFailure -> {
                report.fail("${game.title}: the unfinished cloud state could not be kept before replacing it ($r); not uploaded", r)
                return false
            }
        }
        val seen = client.stat(to).valueOrNull()
        if (seen == null || seen.isDir || seen.size != remote.entry.size || CloudLayout.shaFromEtag(seen.etag) != sha) {
            report.fail("${game.title}: the kept copy of the unfinished cloud state does not match it; not uploaded")
            return false
        }
        log("cloud states: ${game.title}: the unfinished cloud state is kept as ${to.substringAfterLast('/')}")
        return true
    }

    /** Server-side COPY that never overwrites. */
    private fun copyOnce(game: LibraryGame, client: WebDavApi, from: String, to: String): DavResult<Unit> {
        var r = client.copy(from, to, overwrite = false)
        if (r is DavFailure.Conflict) {
            client.mkdirs(StateLayout.coreDir(game.core))
            r = client.copy(from, to, overwrite = false)
        }
        return r
    }

    // -- 3.0.20 (S-ASK) questions ---------------------------------------------------------------

    /** The open eject-state questions (persisted). */
    fun questions(): List<StateIndex.Question> = index.questions()

    /** KEEP THIS DEVICE'S would upload the state of [q]: it is known which save it goes with. Reads the index only. */
    fun sendable(q: StateIndex.Question): Boolean =
        index.pair(q.core, q.stem)?.let { it.stateSha == q.localSha && it.save != UNDONE } == true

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
        localEpoch.incrementAndGet()
        if (retired) return StateResolve.Failed("the server account changed")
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
            val marks = index.marksSet(core, stem)
            val (save, stat, sha) = io(Look.RUN) {
                val sv = local.saveSha(game)
                val st = local.stat(game)
                Triple(sv, st, st?.let { localSha(game, it, report, forceRead = true) })
            }
            val localSide = if (stat != null && sha != null) side(game, stat, sha) else null
            val remote = when (val r = remote(game, dav)) {
                is Remote.Found -> r
                is Remote.Failed -> return StateResolve.Failed(r.failure.toString())
                Remote.Absent -> null
            }
            remote?.meta?.let { adoptPending(game, it) }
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
                    if (io(Look.RUN) { local.saveSha(game) } != save) {
                        index.setQuestion(core, stem, null)
                        return StateResolve.Stale
                    }
                    if (!install(game, file, meta, report, launching = false, seen = Seen(q.localSha))) {
                        return StateResolve.Failed(report.errors.firstOrNull() ?: report.skipped.firstOrNull() ?: "not put in place")
                    }
                } finally {
                    // the downloaded temp file never stays behind (a throwing save read included)
                    if (file.exists()) file.delete()
                }
            } else {
                // M3 / S2 / N2: the save must still be clean and the one the decision was made with.
                holdNow()?.let { return StateResolve.Failed("state question waits: $it") }
                if (io(Look.RUN) { local.saveSha(game) } != save) {
                    index.setQuestion(core, stem, null)
                    return StateResolve.Stale
                }
                // One that is not known to go with the save here stays here; the next eject writes one that does.
                if (localSide!!.pairedSave != null && !push(game, localSide, remote, report)) {
                    return StateResolve.Failed(report.errors.firstOrNull() ?: report.skipped.firstOrNull() ?: "upload failed")
                }
                // M2: the cloud state the player turned down is not offered or asked about again.
                index.setDeclined(core, stem, q.remoteSha)
                index.clearUnsent(core, stem, marks)
            }
            // M2: a cloud state downloaded earlier for the launch offer is moot now, whichever was chosen.
            clearWaiting(game)
            index.setQuestion(core, stem, null)
            index.setNewer(core, stem, null)
            settleAnnounced(game)
            log("cloud states: ${game.title}: question answered (${if (keepCloud) "cloud" else "this device"})")
            return StateResolve.Done
        } catch (e: LaunchWaits) {
            return StateResolve.Failed("a game is running")
        } catch (e: Exception) {
            return StateResolve.Failed(e.javaClass.simpleName)
        } finally {
            lock.unlock()
        }
    }

    /**
     * S1: the player chose the cloud's moment of [game] over this device's, right after the eject; [CloudSync.takeCloud] has
     * put its save here. The usual run, and its question about the eject state answered with the cloud's.
     */
    fun takeCloud(game: LibraryGame): kotlin.Pair<StateReport, StateResolve> {
        localEpoch.incrementAndGet()
        val r = syncAll(LibraryIndex(listOf(game)), automatic = false)
        r.notRun?.let { return r to StateResolve.Failed(it) }
        val q = questions().firstOrNull { it.core == game.core && it.stem == game.saveStem }
        return r to when {
            q != null -> resolveQuestion(game, q, keepCloud = true)
            r.errors.isNotEmpty() -> StateResolve.Failed(r.errors.first())
            else -> StateResolve.Done
        }
    }

    // -- round B: manual slots ---------------------------------------------------------------------

    /** The open questions about manual slots. In memory: after a restart the next look at such a game finds them again. */
    fun slotQuestions(): List<SlotQuestion> = if (retired || !enabled()) emptyList() else memory { slotAsks.values.flatten() }

    /**
     * Applies the player's answer to [q]: the game is synced once more with it, by the same rules (what is not on the
     * server now, or has no Polaroid yet, is not replaced after an answer either). Stale: one side holds something else
     * by now; nothing was done and the next sync looks again.
     */
    fun answerSlot(q: SlotQuestion, choice: SlotChoice): StateResolve {
        localEpoch.incrementAndGet()
        if (choice == SlotChoice.LATER) return StateResolve.Done
        val game = q.game
        fun blocked(): String? = when {
            retired -> "the server account changed"
            isPlaying() -> "a game is running"
            savesFirstSync() -> "the first cloud sync is not confirmed yet"
            else -> null
        }
        blocked()?.let { return StateResolve.Failed(it) }
        if (manual == null) return StateResolve.Failed("manual save states are not set up on this device")
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return StateResolve.Failed("a state sync is running")
        try {
            blocked()?.let { return StateResolve.Failed(it) }
            val listing = when (val l = listing(game.core)) {
                is DavOk -> l.value.listing
                is DavFailure -> return StateResolve.Failed(l.toString())
            }
            val report = StateReport()
            val outcome = SlotOutcome(mapOf(q.slot to SlotAnswer(q.localSha, q.headSha, choice)))
            val done = syncManual(game, listing, report, outcome = outcome)
            if (outcome.stale) {
                memory { slotAsks[id(game)] = slotAsks[id(game)].orEmpty().filter { !it.sameAs(q) } }
                return StateResolve.Stale
            }
            val open = outcome.asks?.firstOrNull { it.slot == q.slot }
            val why = outcome.blocked[q.slot] ?: when {
                open != null && !open.sameAs(q) -> return StateResolve.Stale
                open != null -> "no slot is free on both sides"
                !done && outcome.asks == null -> report.errors.firstOrNull() ?: report.skipped.firstOrNull() ?: "not finished"
                else -> null
            }
            log("cloud states: ${game.title}: slot ${q.slot + 1} answered ($choice): ${why ?: "done"}")
            if (why != null) return StateResolve.Failed(why)
            memory { slotAsks[id(game)] = slotAsks[id(game)].orEmpty().filter { !it.sameAs(q) } }
            return StateResolve.Done
        } catch (e: Exception) {
            return StateResolve.Failed(e.javaClass.simpleName)
        } finally {
            index.flush()
            lock.unlock()
        }
    }

    /** The slot table of [game] for Cloud Copies: null = none, or none that can be read. One GET. */
    fun slotTable(game: LibraryGame): DavResult<SlotTable?> = when (val r = manual?.table(game)) {
        null -> DavOk(null)
        is DavFailure -> r
        is DavOk -> DavOk((r.value.read as? SlotTableRead.Ok)?.table)
    }

    /** The ten slots as targets of a restore ([pullStateCopy]); one listing. An error text instead when they can't be told. */
    fun slotTargets(game: LibraryGame): Pair<List<SlotTarget>, String?> {
        val m = manual ?: return emptyList<SlotTarget>() to "manual save states are not set up on this device"
        if (isPlaying()) return emptyList<SlotTarget>() to "a game is running"
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return emptyList<SlotTarget>() to "a state sync is running"
        try {
            return m.targets(game)
        } finally {
            index.flush()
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
     * with its sidecar when it describes the file, and where its picture would be. Every state the slot table names
     * is listed; [MAX_LISTED_STATES] limits the rest. Read only (one PROPFIND, the slot table, and one small GET per
     * state).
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
        // The table says which ones a slot needs, so it is read before anything is cut.
        // One that can't be fetched or read names nothing, as on the page itself.
        val listed = found.any { it.second } && entries.any { it.name == "${game.saveStem}.${SlotTable.EXT}" }
        val table = if (listed) (slotTable(game) as? DavOk)?.value else null
        for ((e, manual) in CloudCopies.cut(game.saveStem, found, table, MAX_LISTED_STATES)) {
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

    /** 3.0.20 CLOUD COPIES: [copy] into a manual slot (see [ManualStateSync.pullByHand]; [slot] 0..9, null = slot picks); the slot, or why not. */
    fun pullStateCopy(game: LibraryGame, copy: StateCopy, allowUnknownRom: Boolean = false, slot: Int? = null): Pair<String?, String?> {
        localEpoch.incrementAndGet()
        val m = manual ?: return null to "manual save states are not set up on this device"
        val meta = copy.meta ?: return null to "it has no description on the server (still being uploaded?)"
        if (isPlaying()) return null to "a game is running"
        if (!tryLock(StateLimits.EXIT_LOCK_WAIT_MS)) return null to "a state sync is running"
        try {
            return m.pullByHand(game, copy.path, meta, copy.picturePath, allowUnknownRom, slot)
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
            val paired = remoteSaveSha != null &&
                StatePairing.combineShas(game.core, mapOf(SaveKinds.PRIMARY_EXT to remoteSaveSha)) == remoteSaveSha && meta.save == remoteSaveSha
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
    private fun download(game: LibraryGame, meta: StateMeta, report: StateReport, client: WebDavApi = transfer): File? {
        val tmp = tempFile("down")
        val r = client.getToFile(StateLayout.file(game.core, game.saveStem), tmp, StateLimits.MAX_STATE_BYTES)
        when (r) {
            is DavFailure -> {
                tmp.delete()
                report.fail("${game.title}: download failed ($r)", r)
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

    /** The state here when it was decided to replace it (null: none). */
    private class Seen(val localSha: String?)

    /**
     * Puts a downloaded state in place (local backup first, inside [LocalStates.install]). Only over the state that was
     * [seen]: one written since (a short session during the download) is never replaced.
     */
    private fun install(game: LibraryGame, file: File, meta: StateMeta, report: StateReport, launching: Boolean, seen: Seen): Boolean {
        localEpoch.incrementAndGet()
        val core = game.core
        val stem = game.saveStem
        try {
            val done = if (!launching && isPlaying()) false else localIo.call {
                // Nothing is put in place while a game runs (the launch itself is allowed).
                if (!launching && isPlaying()) return@call false
                // Re-check right before writing: the save must still be the one the state goes with.
                if (local.saveSha(game) != meta.save) {
                    report.skipped.add("${game.title}: the save changed; the cloud state was not used")
                    return@call false
                }
                val now = local.stat(game)?.let { shaHere(game, it) ?: throw IOException("this device's state could not be read") }
                if (now != seen.localSha) {
                    report.skipped.add("${game.title}: this device's state changed meanwhile; the cloud state was not used")
                    return@call false
                }
                if (retired) return@call false
                // ST8: the disc first, so that a state is never in place with another disc in the drive.
                val disc = local.disc(game)
                if (meta.disc != null && disc != null && disc != meta.disc) local.setDisc(game, meta.disc)
                try {
                    local.install(game, file, meta.sha256, meta.save)
                } catch (e: Exception) {
                    if (meta.disc != null && disc != null && disc != meta.disc) local.setDisc(game, disc)
                    throw e
                }
                index.clearUnsent(core, stem, index.marksSet(core, stem)) // the state that was owed is a backup now
                // Recorded here, on the game loader: a launch and its eject cannot come in between.
                index.setPair(core, stem, StateIndex.Pair(meta.sha256, meta.save, meta.madeMs))
                index.setDisc(core, stem, meta.sha256, meta.disc)
                index.setBase(core, stem, StateIndex.Base(meta.sha256, meta.etag))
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
            index.setNewer(core, stem, null)
            index.setWithout(core, stem, null)
            if (launching) index.setQuestion(core, stem, null)
            memory {
                looked.remove(id(game))
                ejectNeeds.remove(id(game))
            }
            clearWaiting(game)
            report.pulled.add(game.title)
            log("cloud: downloaded the save state of ${game.title}")
            return true
        } catch (e: Exception) {
            report.fail("${game.title}: the cloud state was not put in place (${e.javaClass.simpleName})")
            return false
        } finally {
            // One that waited already stays: it may be the only copy that can be had without a connection.
            if (file != waitingFile(game)) file.delete()
        }
    }

    // -- downloaded, not yet installed ----------------------------------------------------------

    private fun waitingDir(core: String) = File(workDir, "$INCOMING/$core")
    private fun waitingFile(game: LibraryGame) = File(waitingDir(game.core), StateLayout.fileName(game.saveStem))
    private fun waitingMeta(game: LibraryGame) = File(waitingDir(game.core), StateLayout.fileName(game.saveStem) + StateLayout.META_SUFFIX)

    private fun keepWaiting(game: LibraryGame, meta: StateMeta, file: File) {
        val target = waitingFile(game)
        synchronized(retireLock) {
            if (retired) {
                file.delete()
                return
            }
            if (file == target) return // it waited already
            try {
                waitingDir(game.core).mkdirs()
                waitingMeta(game).delete() // never this file with the old description
                Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                waitingMeta(game).writeText(meta.format() + ACCOUNT + index.account + "\n", Charsets.UTF_8)
            } catch (e: IOException) {
                file.delete()
            }
        }
    }

    /** A downloaded state of THIS account that is not in place yet, with its sidecar. */
    private fun waiting(game: LibraryGame): kotlin.Pair<StateMeta, File>? {
        val f = waitingFile(game)
        val m = waitingMeta(game)
        if (retired || !f.isFile || !m.isFile) return null
        val meta = try {
            val bytes = m.readBytes()
            if (!String(bytes, Charsets.UTF_8).endsWith("\n$ACCOUNT${index.account}\n")) return null
            StateMeta.parse(bytes)
        } catch (e: IOException) {
            null
        } ?: return null
        return meta to f
    }

    private fun waitingGames(): Set<StateId> {
        val out = HashSet<StateId>()
        for (dir in File(workDir, INCOMING).listFiles().orEmpty()) {
            for (f in dir.listFiles().orEmpty()) StateLayout.stemOf(f.name)?.let { out.add(StateId(dir.name, it)) }
        }
        return out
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

        /** Downloaded and not put in place yet, under the work folder; each sidecar there ends with its account. */
        private const val INCOMING = "incoming"
        private const val ACCOUNT = "account="

        /** Stands for the content of a state here that is over the size cap. */
        private const val TOO_BIG = "too big"

        /** A run ends after this many games in a row that got no answer. */
        private const val MAX_UNANSWERED = 3

        /** CLOUD COPIES: at most this many states per game that no slot names (the eject one and the newest manual ones). */
        const val MAX_LISTED_STATES = 12

        /** The save of a synced state is not remembered: never equal to a save's sha. */
        private const val UNKNOWN_SAVE = "unknown"

        /** The pairing of a state put back by an undo or RESTORE AUTOSAVE: never equal to a save's sha, so never uploaded as current. */
        const val UNDONE = "undone"

        /**
         * A file without content (an upload the server lost) is "no state" everywhere here, but it is in the way of a
         * create-only PUT: replaced, by its ETag. Null when it is anything else.
         */
        internal fun overEmpty(client: WebDavApi, path: String, src: File): DavResult<DavPutResult>? {
            val there = client.stat(path).valueOrNull() ?: return null
            if (there.isDir || there.size != 0L) return null
            return client.putFile(path, src, PutCondition.IfMatch(there.etag ?: return null))
        }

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
