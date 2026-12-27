package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.FolderCopies
import fyi.slot.konkr.saves.AtomicText
import fyi.slot.konkr.saves.BackupOutcome
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.BackupsApi
import fyi.slot.konkr.saves.Candidate
import fyi.slot.konkr.saves.LaunchRestore
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.RestoreResult
import fyi.slot.konkr.saves.SaveEvents
import fyi.slot.konkr.saves.SaveIndex
import fyi.slot.konkr.saves.SaveIndexEntry
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.SaveLocation
import fyi.slot.konkr.saves.SaveLocationKind
import fyi.slot.konkr.saves.SaveLocator
import fyi.slot.konkr.saves.SaveRestore
import fyi.slot.konkr.saves.SaveSource
import fyi.slot.konkr.saves.SaveStore
import fyi.slot.konkr.saves.StartedFile
import fyi.slot.konkr.saves.sha256Hex
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/*
 * Cloud save sync (task G, WG2): the three-way engine over [WebDavApi].
 *
 * Server layout, under the configured URL:
 *   slot-saves/<Core>/<stem>.<ext>                                  the current save
 *   slot-saves/_versions/<Core>/<stem>/<yyyyMMdd-HHmmss>-<device>.<ext>  every replaced copy
 *   slot-saves/_devices/<device>.json                               last sync (informational)
 *
 * Per file: L = local sha (the game's location, else slot.'s private working copy), R = the
 * remote file (etag, sha), B = the base in SaveIndex (cloudBaseSha + cloudEtag at the last sync).
 * See [CloudDecide]. Deletes are never propagated (a file missing on one side is copied across),
 * and the client cannot delete or move anything on the server (WebDavApi has no such call).
 *
 * Pure Kotlin/JDK (+ org.json like the rest of saves/): no Android types; the clock, the
 * "is a game running" test and the thread that does local file work are injected.
 */

// ---------------------------------------------------------------------------------------------
// Layout
// ---------------------------------------------------------------------------------------------

/** Paths on the server and in the local `_replaced/` folder. All "/"-joined, not encoded. */
internal object CloudLayout {
    const val ROOT = "slot-saves"
    const val VERSIONS = "_versions"
    const val DEVICES = "_devices"
    const val REPLACED = "_replaced"

    private val STAMP: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
    private val SHA_ETAG = Regex("^(?:W/)?\"?sha256-([0-9a-fA-F]{64})\"?$")

    fun stamp(ms: Long): String = STAMP.format(Instant.ofEpochMilli(ms))

    fun coreDir(core: String): String = "$ROOT/$core"

    fun file(key: SaveKey): String = "$ROOT/${key.core}/${key.fileName}"

    fun versionsDir(key: SaveKey): String = "$ROOT/$VERSIONS/${key.core}/${key.stem}"

    fun version(key: SaveKey, stampMs: Long, device: String): String =
        "${versionsDir(key)}/${stamp(stampMs)}-$device.${key.ext}"

    fun devicesDir(): String = "$ROOT/$DEVICES"

    fun deviceFile(device: String): String = "$ROOT/$DEVICES/$device.json"

    /** `_replaced/<Core>/<stem>.<yyyyMMdd-HHmmss>.<ext>`, relative to the save root. */
    fun replaced(key: SaveKey, stampMs: Long): String =
        "$REPLACED/${key.core}/${key.stem}.${stamp(stampMs)}.${key.ext}"

    /** A device name safe for a file name: ASCII letters, digits, '-', '_', '.'; max 40. */
    fun safeDevice(name: String): String {
        val cleaned = name.trim().map { c ->
            if ((c.isLetterOrDigit() && c.code < 128) || c == '-' || c == '_') c else '_'
        }.joinToString("").trim('_')
        return cleaned.take(40).ifEmpty { "device" }
    }

    /** The sha256 carried by an ETag of the form `"sha256-<hex>"` (the save server's), else null. */
    fun shaFromEtag(etag: String?): String? =
        etag?.let { SHA_ETAG.matchEntire(it.trim())?.groupValues?.get(1)?.lowercase() }

    /**
     * E4: whether two ETags name the same content: the sha-256 when both carry one, else the opaque values without a
     * weak prefix, quotes and the "-gzip" / "-br" suffix some servers add to a compressed answer.
     */
    fun sameEtag(a: String, b: String): Boolean {
        val sa = shaFromEtag(a)
        val sb = shaFromEtag(b)
        if (sa != null && sb != null) return sa == sb
        fun norm(e: String) = e.trim().removePrefix("W/").trim('"').removeSuffix("-gzip").removeSuffix("-br")
        return norm(a) == norm(b)
    }

    /**
     * Why a game is left out of sync, or null when it is not. A game without a core keeps no save and is not
     * spoken of. Keep in step with [syncable] and [StateLayout.syncable].
     */
    fun whyLeftOut(core: String, stem: String): String? = when {
        core.isEmpty() -> null
        core.startsWith("_") -> "its core folder starts with _, which is slot.'s own on the server"
        !SaveKey(core, stem, SaveKinds.PRIMARY_EXT).isSafe -> "its file name can't be synced: rename it"
        !WebDavClient.safeSegment(StateLayout.fileName(stem) + StateLayout.META_SUFFIX) ->
            "its name is too long for a save state: rename it"
        else -> null
    }

    /** Keys that are synced: a real core folder (not "", not "_..."), safe parts. */
    fun syncable(key: SaveKey): Boolean =
        key.isSafe && key.core.isNotEmpty() && !key.core.startsWith("_")
}

// ---------------------------------------------------------------------------------------------
// Decision table
// ---------------------------------------------------------------------------------------------

/** What to do with one file. */
internal enum class FileAction {
    /** Nothing on either side, or already in sync. */
    NOTHING,

    /** Same content on both sides: remember it as the base, transfer nothing. */
    RECORD_BASE,

    /** Only on this device: upload (never treated as "deleted in the cloud"). */
    PUSH_NEW,

    /** Only in the cloud: download (never treated as "deleted on this device"). */
    PULL_NEW,

    /** Changed here only: upload (old remote copy to _versions first, If-Match). */
    PUSH,

    /** Changed in the cloud only: download (backup "cloud" first, adopt marker). */
    PULL,

    /**
     * Changed on both sides, this device's is newer: upload, cloud copy kept in _versions.
     * 3.0.20: [CloudDecide] no longer produces it for saves (both changed always ASKs); kept so
     * the engine's branches and older tests still read.
     */
    LOCAL_WINS,

    /** Changed on both sides, the cloud's is newer (3.0.20: never produced for saves, see [LOCAL_WINS]). */
    REMOTE_WINS,

    /** The player must choose (Keep cloud / Keep this device / Keep both). Never auto-picked. */
    ASK,
}

internal object CloudDecide {
    /**
     * The three-way decision for one file.
     *
     * @param localSha null when there is no (non-empty) local file.
     * @param remotePresent there is a non-empty remote file.
     * @param remoteSha its content hash; must be known when both sides are present.
     * @param baseSha the content both sides had at the last sync, null when never synced.
     * @param launchedUnchecked the game was played after a launch whose cloud check failed or
     *   found a newer cloud save that was not taken: a change on both sides then ASKs instead
     *   of letting the newer mtime win (it would overwrite a save the player never saw).
     * @param clockSkewed this device's clock is more than [ClockCheck.MAX_SKEW_MS] off the
     *   server's (3.0.18, G4): the times cannot be compared, so a change on both sides ASKs.
     *
     * 3.0.20 (D): a save changed on BOTH sides always ASKs. The newer modification time no
     * longer picks a winner (two devices that both played since the last sync each hold real
     * progress; the later eject is not "better"). The times are still passed for the question's
     * wording and for the tests that pin the old parameters; they decide nothing here.
     */
    fun decide(
        localSha: String?,
        remotePresent: Boolean,
        remoteSha: String?,
        baseSha: String?,
        localMtime: Long,
        remoteMtime: Long,
        launchedUnchecked: Boolean,
        clockSkewed: Boolean = false,
    ): FileAction {
        if (localSha == null) return if (remotePresent) FileAction.PULL_NEW else FileAction.NOTHING
        if (!remotePresent) return FileAction.PUSH_NEW
        if (remoteSha == null) return FileAction.NOTHING // unknown remote content: never guess
        if (localSha == remoteSha) return FileAction.RECORD_BASE
        if (baseSha == null) return FileAction.ASK
        if (localSha == baseSha) return FileAction.PULL
        if (remoteSha == baseSha) return FileAction.PUSH
        return FileAction.ASK
    }
}

// ---------------------------------------------------------------------------------------------
// Public types for the glue (WG5)
// ---------------------------------------------------------------------------------------------

/**
 * Runs local file work (reads of the save folder, backups, restores, `_replaced/` writes) on
 * the thread that owns save I/O (MainActivity.gameLoader). Must be RE-ENTRANT: when called on
 * that thread already (the launch check runs there) it runs [block] directly instead of
 * queueing it, or it would deadlock. Exceptions from [block] propagate.
 */
internal interface LocalIo {
    fun <T> call(block: () -> T): T

    companion object {
        /** Runs on the calling thread (tests, or when the caller is already on gameLoader). */
        val DIRECT: LocalIo = object : LocalIo {
            override fun <T> call(block: () -> T): T = block()
        }
    }
}

/** Why a file is a [CloudConflict] (the question's wording follows it). */
internal enum class ConflictReason {
    /** No base: this device and the cloud never synced this file and the copies differ. */
    NEVER_SYNCED,

    /** Both changed since the last sync and the times cannot say which is newer (equal or unknown). */
    CHANGED_BOTH,

    /** The game was played after a launch whose cloud check failed or was skipped. */
    UNCHECKED,

    /**
     * 3.0.18 (G1): the copy that would win is much smaller than the one it would replace
     * ([ShrinkGuard]): a truncated or blank save must never replace a real one by itself.
     */
    SHRINKS,

    /** 3.0.18 (G4): both changed and this device's clock is too far off the server's to compare times. */
    CLOCK_SKEW,

    /**
     * Both changed and the sync mode is MANUAL: no launch check ever ran, so the newer time is
     * never trusted and the player chooses (whatever the times say).
     */
    MANUAL_MODE,

    /**
     * 3.0.20 (A): this device started the game without its synced save (no save here, a copy
     * from slot.'s mirror or a backup, or the cloud restore was declined): what it would upload
     * may be a fresh start, so it is never uploaded over the cloud copy by itself.
     */
    FRESH_START,

    /** 3.0.20 (B): the copy that would win looks blank ([BlankGuard]) and the one it would replace does not. */
    BLANK,

    /** 3.0.20 (C): the main save would change size ([SizeGuard]): another core, revision or a damaged file. */
    SIZE_CHANGED,

    /**
     * 3.0.20 (D): both changed, and the cloud copy changed while this device played (another
     * device uploaded after this one's launch check): both hold new progress.
     */
    CONCURRENT,

    /**
     * ST4: only one side's save changed, but the other side was played on from a save state since the last sync
     * ([StateSides], [CloudConflict.stateAhead] says which): replacing its save would leave that progress behind.
     */
    STATE_AHEAD,

    /**
     * H1: what this device would upload is slot.'s own copy, and the save folder's (the one last synced) is gone or
     * was replaced by it: it may be older than the cloud's. Or the game saves in another folder than at the last
     * sync (its first ROM folder is gone, or is a new one), and that one had a save already.
     */
    OLD_COPY,
}

/** A file whose cloud and device copies both exist and differ and that the player must decide. */
internal data class CloudConflict(
    val game: LibraryGame,
    val key: SaveKey,
    val localSha: String,
    val localSize: Long,
    val localMtime: Long,
    val remoteEtag: String?,
    val remoteSha: String?,
    val remoteSize: Long,
    val remoteMtime: Long,
    val reason: ConflictReason = ConflictReason.NEVER_SYNCED,
    /** 3.0.20: the cloud has no copy (a FRESH_START upload that would create it); KEEP CLOUD is not possible. */
    val remoteMissing: Boolean = false,
    /** 3.0.20: this device's copy looks blank ([BlankGuard]). */
    val localBlank: Boolean = false,
    /** 3.0.20: the cloud copy looks blank; null = not known (it was not downloaded). */
    val remoteBlank: Boolean? = null,
    /** 3.0.20: further reasons that also apply (shown as extra sentences), never [reason] itself. */
    val notes: Set<ConflictReason> = emptySet(),
    /** ST4, only with [ConflictReason.STATE_AHEAD]: the side that was played on from a save state. */
    val stateAhead: Side? = null,
)

/** Which copy wins a [CloudConflict]. */
internal enum class Side { CLOUD, DEVICE }

/** The player's answer to a [CloudConflict]. */
internal sealed class Resolution {
    /** The cloud copy replaces this device's (which is backed up with reason "cloud"). */
    object KeepCloud : Resolution()

    /** This device's copy replaces the cloud's (which is kept in `_versions/`). */
    object KeepDevice : Resolution()

    /**
     * [winner] becomes the current save on both sides; the loser is kept on BOTH sides as well:
     * in the server's `_versions/` and in the local `_replaced/`.
     */
    data class KeepBoth(val winner: Side) : Resolution()
}

internal sealed class ResolveResult {
    object Done : ResolveResult()

    /** One of the copies changed since the question was asked; the next sync asks again. */
    object Stale : ResolveResult()

    data class Failed(val message: String) : ResolveResult()
}

/** What one sync did. Lists are filled while it runs; read them after it returns. */
internal class SyncReport {
    val pushed = ArrayList<SaveKey>()
    val pulled = ArrayList<SaveKey>()

    /** ST3: the games whose save was uploaded or downloaded in this run (their state must be looked at). */
    val touched = LinkedHashSet<LibraryGame>()

    /**
     * The first request of this run that failed, with its type (null: none did, or only something on this device
     * failed). A request cut off by a cancel or the time cap is not a failure of the server and is not kept here.
     */
    var failure: DavFailure? = null
        internal set

    /** The run stopped because a game was launched: not finished, and not a failure of the server. */
    var gameStarted: Boolean = false
        internal set

    /** Same content on both sides; the base was recorded. */
    val recorded = ArrayList<SaveKey>()

    /** Files the player must decide about (also in [CloudSync.pendingConflicts]). */
    val conflicts = ArrayList<CloudConflict>()

    /** Toast/log lines: a newer copy won and where the older one was kept. */
    val notices = ArrayList<String>()

    /** Failures (network, server, local write). The sync went on with the other files. */
    val errors = ArrayList<String>()

    /** The [errors] that another try may get past (network, 5xx, changed meanwhile). */
    val retrying = HashSet<String>()

    /** Files left alone on purpose (over 2 MiB, changed twice during the sync, no ETag). */
    val skipped = ArrayList<String>()

    /** Remote saves in synced core folders that match no library game (left alone). */
    var remoteWithoutGame: Int = 0

    /** 3.0.18 (G5): games skipped because their cloud sync is PAUSED (titles). */
    val paused = ArrayList<String>()

    /**
     * Games with no save here whose cloud save was NOT downloaded because slot.'s private mirror holds other,
     * never uploaded content, or because this device was played on from a save state (ST4): the player chooses at
     * the launch.
     */
    val held = ArrayList<LibraryGame>()

    /**
     * 3.0.18 (G2): games whose save on this device was replaced by a download in this run (a
     * "cloud" backup of the old one exists): the report offers RESTORE PREVIOUS for them.
     */
    val replaced = ArrayList<LibraryGame>()

    /** 3.0.18 (G4): server time minus device time at the start of this run, null = not known. */
    var clockSkewMs: Long? = null

    /** Errors, conflicts and give-ups so far (decides whether a game is fully in sync). */
    internal var problems: Int = 0

    /** 3.0.19: why the run stopped before it went through every game (cancel or time cap), null = it finished. */
    var stopped: CancelToken.Reason? = null

    /** Games not looked at because the run stopped. */
    var left: Int = 0

    /** The time cap this run had (ms, 0 = none), for the message. */
    var timeoutMs: Long = 0L

    fun summary(): String = buildString {
        append("uploaded ${pushed.size}, downloaded ${pulled.size}")
        stopped?.let { append(if (it == CancelToken.Reason.TIMED_OUT) ", timed out" else ", cancelled").append(", $left left") }
        if (conflicts.isNotEmpty()) append(", ${conflicts.size} to choose")
        if (skipped.isNotEmpty()) append(", ${skipped.size} skipped")
        if (paused.isNotEmpty()) append(", ${paused.size} paused")
        if (errors.isNotEmpty()) append(", ${errors.size} failed")
        if (ClockCheck.skewed(clockSkewMs)) append(", device clock off by ${ClockCheck.gapText(clockSkewMs!!)}")
    }
}

/** One file of a [FirstSyncPlan]. */
internal data class PlannedFile(val game: LibraryGame, val key: SaveKey)

/**
 * What the first sync (no cloud base anywhere in SaveIndex) would do. Shown to the player
 * before anything is downloaded: "N saves on the server match games in your library; restore?"
 * On yes the glue calls [CloudSync.syncAll] with confirmedFirstSync = true; on no nothing happens
 * (sync stays at "first sync" until confirmed).
 */
internal data class FirstSyncPlan(
    /** Only on the server: restored on yes. */
    val restore: List<PlannedFile>,
    /** Only on this device: uploaded. */
    val upload: List<PlannedFile>,
    /** Same on both sides: only remembered. */
    val same: List<PlannedFile>,
    /** On both sides and different: the player chooses for each (ASK), after yes. */
    val conflicts: List<CloudConflict>,
    /** Server files that match no library game: left where they are. */
    val remoteWithoutGame: List<String>,
    /** The server ignores conditional PUTs: only new files are added, nothing is replaced. */
    val preconditionsIgnored: Boolean = false,
    /** 3.0.18 (G5): games left out because their cloud sync is paused (titles). */
    val paused: List<String> = emptyList(),
) {
    /** Library games with at least one save on the server. */
    val matchedGames: Int
        get() = (restore.map { it.game.uri } + same.map { it.game.uri } + conflicts.map { it.game.uri })
            .toSet().size

    /**
     * True whenever the first sync would do anything (download, upload, remember or ask): the
     * player sees the plan first, uploads included. False only for an empty plan (nothing on
     * either side), which simply runs.
     */
    val needsConfirmation: Boolean
        get() = restore.isNotEmpty() || upload.isNotEmpty() || same.isNotEmpty() || conflicts.isNotEmpty()

    fun message(): String = buildString {
        if (matchedGames > 0) append("$matchedGames saves on the server match games in your library.")
        else append("The server has no saves for the games in your library yet.")
        if (restore.isNotEmpty()) append(" Restore ${restore.size} file(s) that are only on the server?")
        if (upload.isNotEmpty()) append(" Upload ${upload.size} file(s) that are only on this device.")
        if (conflicts.isNotEmpty()) append(" ${conflicts.size} differ from this device: you choose for each.")
        if (remoteWithoutGame.isNotEmpty()) {
            append(" ${remoteWithoutGame.size} server save(s) match no game here and stay on the server.")
        }
        if (paused.isNotEmpty()) append(" ${paused.size} game(s) with cloud sync paused are left out.")
        if (preconditionsIgnored) {
            append(" Warning: this server ignores conditional uploads, so slot. will only ADD new saves and " +
                "never replace a cloud copy. Use tools/save-server/save_server.py for full sync.")
        }
    }
}

internal sealed class SyncOutcome {
    data class Done(val report: SyncReport) : SyncOutcome()

    /** First sync: show [plan] and ask; on yes call syncAll(library, confirmedFirstSync = true). */
    data class NeedsFirstSyncConfirmation(val plan: FirstSyncPlan) : SyncOutcome()

    /** A game is running (or launching): nothing was done. */
    object GameRunning : SyncOutcome()

    /** Another sync holds the lock. */
    object AlreadyRunning : SyncOutcome()

    /** The first sync has not been confirmed yet; exit pushes wait for it. */
    object NotStarted : SyncOutcome()

    /** The server could not be reached or refused the login. */
    data class Unreachable(val failure: DavFailure) : SyncOutcome()
}

/** What the launch path should do about the cloud for one game. */
internal sealed class LaunchCheck {
    /** Launch normally. */
    object Proceed : LaunchCheck()

    /**
     * The check failed or ran out of time: toast "Cloud check skipped", then launch.
     * 3.0.20 (G): [why] says why, for the toast and the Cloud Saves page.
     */
    data class NotChecked(
        val why: NotCheckedWhy = NotCheckedWhy.UNREACHABLE,
        /** M8: the request that failed, so that the page names the real cause (null: none did). */
        val failure: DavFailure? = null,
    ) : LaunchCheck()

    /** A newer cloud save was downloaded before the launch (backup taken, adopt marker written). */
    data class Pulled(val keys: List<SaveKey>) : LaunchCheck()

    /**
     * An earlier background check found a newer cloud save and this device's save has not
     * changed since: ask the player; yes -> [CloudSync.acceptOffer], no -> [CloudSync.declineOffer].
     */
    data class Offer(val candidate: Candidate) : LaunchCheck()

    /**
     * 3.0.18 (G1/G4): the cloud copy was NOT taken because it needs the player's choice (much
     * smaller, or the clocks cannot be compared). H6: also when both sides changed, or this device's save is an
     * older copy ([ConflictReason.OLD_COPY]). slot. says so before the game starts with this device's save; the
     * question waits in CHOOSE SAVES. [conflicts] is empty when the next sync has still to ask it.
     */
    data class Asks(val conflicts: List<CloudConflict>) : LaunchCheck()
}

/** 3.0.20 (G): why a launch check ended [LaunchCheck.NotChecked] (or did not run). */
internal enum class NotCheckedWhy {
    /** The server did not answer within the launch budget (or refused). */
    UNREACHABLE,

    /** Another sync held the engine for longer than the launch may wait. */
    BUSY,

    /** Something failed while checking (an answer that could not be used, a local read). */
    ERROR,

    /** Sync mode MANUAL: no launch check runs (glue only). */
    MANUAL,

    /** Wait for cloud check is OFF: the check runs in the background while the game plays (glue only). */
    WAIT_OFF,
}

// ---------------------------------------------------------------------------------------------
// Persistent per-game marks
// ---------------------------------------------------------------------------------------------

/**
 * Per game (core + stem): "launched unchecked" (played after a launch whose cloud check failed,
 * or that skipped a newer cloud save) and a pending offer found by a background check.
 * Kept in [file] (tab-separated; null = memory only) so an app restart does not forget that a
 * save was made on top of an unchecked one. Thread-safe.
 */
internal class CloudMarks(private val file: File?) {
    data class Offer(val etag: String?, val mtime: Long, val size: Long)

    private val lock = Any()
    private val stale = LinkedHashSet<String>()
    private val offers = LinkedHashMap<String, Offer>()

    /** 3.0.20 (A): games started without their synced save (see [ConflictReason.FRESH_START]). */
    private val fresh = LinkedHashSet<String>()

    /** Games whose exit push was queued and that have not synced cleanly since: a light sync looks at them. */
    private val unsent = LinkedHashSet<String>()

    /** H5: [leaveGone]. */
    private val left = LinkedHashSet<String>()

    init {
        load()
    }

    fun isStale(core: String, stem: String): Boolean = synchronized(lock) { id(core, stem) in stale }

    fun markStale(core: String, stem: String) {
        synchronized(lock) {
            if (storable(core, stem) && stale.add(id(core, stem))) persist()
        }
    }

    fun clearStale(core: String, stem: String) {
        synchronized(lock) {
            if (stale.remove(id(core, stem))) persist()
        }
    }

    fun offer(core: String, stem: String): Offer? = synchronized(lock) { offers[id(core, stem)] }

    /** 3.0.20 (A): the game was started without its synced save; cleared only by a resolve, pull or recorded base. */
    fun isFresh(core: String, stem: String): Boolean = synchronized(lock) { id(core, stem) in fresh }

    fun markFresh(core: String, stem: String) {
        synchronized(lock) {
            if (storable(core, stem) && fresh.add(id(core, stem))) persist()
        }
    }

    fun clearFresh(core: String, stem: String) {
        synchronized(lock) {
            if (fresh.remove(id(core, stem))) persist()
        }
    }

    /** Set at an eject, a sleep and (MANUAL) by [CloudSync.noteUnsent]; cleared by a clean sync of the game. */
    fun isUnsent(core: String, stem: String): Boolean = synchronized(lock) { id(core, stem) in unsent }

    fun markUnsent(core: String, stem: String) {
        synchronized(lock) {
            if (!storable(core, stem)) return
            val again = left.remove(id(core, stem)) // played again: it counts again
            if (unsent.add(id(core, stem)) || again) persist()
        }
    }

    fun clearUnsent(core: String, stem: String) {
        synchronized(lock) {
            if (unsent.remove(id(core, stem))) persist()
        }
    }

    /** H5: every game with the unsent mark, in the library or not. */
    fun unsentIds(): Set<StateId> = synchronized(lock) { unsent.mapTo(LinkedHashSet()) { stateId(it) } }

    /** H5: LEAVE IT for a game that is not in the library: nothing of it counts until it is played again. */
    fun leaveGone(core: String, stem: String) {
        synchronized(lock) {
            if (!storable(core, stem)) return
            val id = id(core, stem)
            val was = unsent.remove(id)
            if (left.add(id) || was) persist()
        }
    }

    fun leftIds(): Set<StateId> = synchronized(lock) { left.mapTo(HashSet()) { stateId(it) } }

    private fun stateId(id: String) = StateId(id.substringBefore('\t'), id.substringAfter('\t'))

    /** Forgets every mark and offer (the account changed: they described the old server). */
    fun clearAll() {
        synchronized(lock) {
            if (stale.isEmpty() && offers.isEmpty() && fresh.isEmpty() && unsent.isEmpty() && left.isEmpty()) return
            left.clear()
            stale.clear()
            offers.clear()
            fresh.clear()
            unsent.clear()
            persist()
        }
    }

    fun setOffer(core: String, stem: String, offer: Offer?) {
        synchronized(lock) {
            val id = id(core, stem)
            if (offer == null) {
                if (offers.remove(id) != null) persist()
            } else if (storable(core, stem) && (offer.etag ?: "").none { it == '\t' || it == '\n' || it == '\r' }) {
                offers[id] = offer
                persist()
            }
        }
    }

    private fun id(core: String, stem: String) = "$core\t$stem"

    private fun storable(core: String, stem: String) =
        (core + stem).none { it == '\t' || it == '\n' || it == '\r' }

    private fun load() {
        val f = file ?: return
        val text = try {
            if (f.isFile) f.readText(Charsets.UTF_8) else return
        } catch (e: IOException) {
            return
        }
        AtomicText.noteEmpty(f, text)
        for (raw in text.lineSequence()) {
            val p = raw.removeSuffix("\r").split('\t')
            when {
                p.size == 3 && p[0] == "S" -> stale.add(id(p[1], p[2]))
                p.size == 3 && p[0] == "F" -> fresh.add(id(p[1], p[2]))
                p.size == 3 && p[0] == "P" -> unsent.add(id(p[1], p[2]))
                p.size == 3 && p[0] == "L" -> left.add(id(p[1], p[2]))
                p.size == 6 && p[0] == "O" -> {
                    val mtime = p[4].toLongOrNull() ?: continue
                    val size = p[5].toLongOrNull() ?: continue
                    offers[id(p[1], p[2])] = Offer(p[3].ifEmpty { null }, mtime, size)
                }
            }
        }
    }

    private fun persist() {
        val f = file ?: return
        try {
            val sb = StringBuilder("#slot-cloud-marks 1\n")
            for (s in stale) sb.append("S\t").append(s).append('\n')
            for (s in fresh) sb.append("F\t").append(s).append('\n')
            for (s in unsent) sb.append("P\t").append(s).append('\n')
            for (s in left) sb.append("L\t").append(s).append('\n')
            for ((k, o) in offers) {
                sb.append("O\t").append(k).append('\t').append(o.etag.orEmpty())
                    .append('\t').append(o.mtime).append('\t').append(o.size).append('\n')
            }
            AtomicText.write(f, sb.toString())
        } catch (e: IOException) {
            // memory still holds the marks; the file is best effort
        }
    }
}

// ---------------------------------------------------------------------------------------------
// The engine
// ---------------------------------------------------------------------------------------------

/**
 * The sync engine. One instance per configured server. All public calls are blocking and do
 * network I/O: call them on the network executor, never on the UI thread. Local file work goes
 * through [localIo]. Nothing runs while [isPlaying] is true (checked at the start and again
 * right before every local write, on the [localIo] thread), except the launch check, which runs
 * before the game starts.
 *
 * @param dav the server (normal time limits; the launch check derives its own 2 s client).
 * @param index the SaveIndex whose cloud fields are the three-way base.
 * @param locator where each game's saves live now.
 * @param backups taken with reason "cloud" before any download replaces a save.
 * @param restore the SaveRestore that writes downloads (same path as any restore: backup,
 *   write, adopt marker, restoreDone event).
 * @param replacedFallback the app files store for `_replaced/` when a game has no save folder
 *   (PRIVATE_ONLY); otherwise `_replaced/` sits in the game's save root.
 * @param deviceName this device's name (setting; made file-safe here).
 * @param isPlaying true while a game runs or is launching.
 * @param marks per-game launch marks (give it a file under filesDir so they survive restarts).
 * @param log debug log lines; never contain credentials (DavFailure details do not).
 * @param firstSyncDone the stored first-sync flag ([CloudPrefs.firstSyncDone]); null = never stored, then "some
 *   file has a base" says the first sync is over.
 * @param onFirstSync stores that flag. Never called by a retired engine.
 */
internal class CloudSync(
    private val dav: WebDavApi,
    private val index: SaveIndex,
    private val locator: SaveLocator,
    private val backups: BackupsApi,
    private val restore: SaveRestore,
    private val replacedFallback: SaveStore,
    private val deviceName: () -> String,
    private val isPlaying: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val localIo: LocalIo = LocalIo.DIRECT,
    private val marks: CloudMarks = CloudMarks(null),
    /**
     * True in MANUAL sync mode: no launch check ran, so every play counts as "launched unchecked"
     * and a file changed on both sides ASKs instead of letting the newer time win.
     */
    private val manualMode: () -> Boolean = { false },
    private val log: (String) -> Unit = {},
    /** Monotonic clock for the launch check's one 2 s deadline (tests inject one). */
    private val nanoClock: () -> Long = System::nanoTime,
    /** What an earlier probe of this server found (kept in the preferences), if anything. */
    initialProbe: PreconditionProbe? = null,
    /** Called with a HONOURED or IGNORED probe result so the glue can keep it. */
    private val onProbe: (PreconditionProbe) -> Unit = {},
    /** 3.0.18 (G5): the game (core, save stem) has its cloud sync PAUSED: every sync skips it. */
    private val isPaused: (core: String, stem: String) -> Boolean = { _, _ -> false },
    /**
     * 3.0.18 (G4): the skew the last clock check found, kept by the glue ([CloudPrefs.clockSkewMs])
     * so a launch check that runs before this engine's first sync still refuses newest-wins.
     */
    initialClockSkewMs: Long? = null,
    /** Called with every clock check's result (null: the server sent no Date) so the glue can keep it. */
    private val onClockCheck: (Long?) -> Unit = {},
    /** 3.0.20 (G): the launch check's whole budget in ms (OPTIONS > LAUNCH CHECK BUDGET; [LaunchBudget]). */
    private val launchBudgetMs: () -> Long = { LaunchBudget.DEFAULT },
    private val firstSyncDone: () -> Boolean? = { null },
    private val onFirstSync: (Boolean) -> Unit = {},
    /** The games known to have a save on the server (give it a file under filesDir). */
    private val known: CloudKnown = CloudKnown(null),
    /**
     * ST4: which side was played on from a save state since the last sync ([CloudStates]). Asked only when a save is
     * about to replace another one; `askServer` is false when only this device's side matters (a download), so no
     * request is needed then. It must not take the state engine's lock. The default says neither.
     */
    private val stateSides: (game: LibraryGame, askServer: Boolean) -> StateSides = { _, _ -> StateSides.NEITHER },
    /** The timing line of each full or light run ([SyncTiming]), for the Debug Log. */
    private val timing: (String) -> Unit = {},
) {
    private val lock = ReentrantLock()

    /** Set (once, for good) when the account changed: this engine then writes nothing more. */
    @Volatile private var retired = false
    private val retireLock = Any()

    @Volatile private var probe: PreconditionProbe? = initialProbe?.takeIf { it != PreconditionProbe.UNKNOWN }
    private val pending = LinkedHashMap<SaveKey, CloudConflict>()

    /**
     * 3.0.20 (D): the remote ETag this device saw for a file at the launch check (or the
     * background check) of the current session. A sync that later finds both sides changed and
     * a different remote ETag knows the cloud copy changed WHILE this device played
     * ([ConflictReason.CONCURRENT]). Memory only; cleared after the game's next full sync.
     */
    private val seenAtLaunch = ConcurrentHashMap<SaveKey, String>()

    /** 3.0.20 (E): exit pushes queued or running per game (core TAB stem): the state push waits for them. */
    private val exitQueued = ConcurrentHashMap<String, Int>()

    /** Whether the server held a file at the last look at it (memory only; absent: not looked at yet). */
    private val seenThere = ConcurrentHashMap<SaveKey, Boolean>()

    /** Counts the exit pushes queued per game, so a run that read the game before one does not clear its mark. */
    private val exitCount = ConcurrentHashMap<String, Int>()

    init {
        // An install from before the flag that has synced already: its first sync is over.
        if (storedFirstSync() == null && anyBase()) storeFirstSync(true)
    }

    private fun anyBase(): Boolean = index.all().any { it.cloudBaseSha != null }

    private fun storedFirstSync(): Boolean? = try {
        firstSyncDone()
    } catch (e: Exception) {
        null
    }

    private fun storeFirstSync(done: Boolean) {
        synchronized(retireLock) {
            if (retired) return
            try {
                onFirstSync(done)
            } catch (e: Exception) {
                // the glue's bookkeeping never stops a sync
            }
        }
    }

    /**
     * Call before anything records a base outside a confirmed sync (G1, G2, a hand pull): while the first sync is
     * still open this stores that it is, so the new base does not end it and MANUAL still shows its plan.
     */
    fun holdFirstSyncOpen() {
        if (isFirstSync()) storeFirstSync(false)
    }

    /** The cloud as a SaveSource (last in the launch precedence list), within the current LAUNCH CHECK BUDGET. */
    val source: CloudSource get() = CloudSource(dav, LaunchBudget.timeouts(launchBudgetMs()))

    /**
     * 3.0.18 (G4): server time minus device time from the last check (at TEST CONNECTION or a
     * sync start), null when unknown (never checked, or the server sent no Date).
     */
    @Volatile var clockSkewMs: Long? = initialClockSkewMs

    /** True when the last clock check found the clocks more than 2 minutes apart. */
    fun clockSkewed(): Boolean = ClockCheck.skewed(clockSkewMs)

    /**
     * One OPTIONS, its Date header against [clock]. A failed request keeps what was known; a
     * server without a Date header makes it unknown (null: newest-wins as before).
     */
    fun checkClock(client: WebDavApi = dav): Long? {
        when (val r = ClockCheck.measure(client, clock)) {
            is DavOk -> {
                clockSkewMs = r.value
                if (ClockCheck.skewed(r.value)) log("cloud: device clock off the server's by ${r.value} ms")
                try {
                    onClockCheck(r.value)
                } catch (e: Exception) {
                    // the glue's bookkeeping never stops a sync
                }
            }
            is DavFailure -> {}
        }
        return clockSkewMs
    }

    private fun paused(game: LibraryGame): Boolean = try {
        isPaused(game.core, game.saveStem)
    } catch (e: Exception) {
        false
    }

    /** The last finished report of syncAll/syncGame, for the status line. */
    @Volatile var lastReport: SyncReport? = null
        private set

    /**
     * The player switched to another server or user. After this returns the engine records no
     * base, sets no mark, writes nothing local and uploads nothing (a task already running
     * stops at its next step), so the caller can clear the old server's bases without a late
     * write undoing it.
     */
    fun retire() {
        synchronized(retireLock) { retired = true }
    }

    /** True when the probe found that the server ignores conditional PUTs (no replacing). */
    fun preconditionsIgnored(): Boolean = probe == PreconditionProbe.IGNORED

    /** The probe result so far (null: not run, or inconclusive). */
    fun preconditionProbe(): PreconditionProbe? = probe

    /** Runs the precondition probe once per engine (an inconclusive result is retried next time). */
    private fun ensureProbe(client: WebDavApi): PreconditionProbe {
        probe?.let { return it }
        val result = CloudProbe.run(client)
        if (result != PreconditionProbe.UNKNOWN) {
            probe = result
            log("cloud: server preconditions $result")
            try {
                onProbe(result)
            } catch (e: Exception) {
                // the glue's bookkeeping never stops a sync
            }
        }
        return result
    }

    private fun markStale(game: LibraryGame) {
        synchronized(retireLock) { if (!retired) marks.markStale(game.core, game.saveStem) }
    }

    private fun setOffer(game: LibraryGame, offer: CloudMarks.Offer?) {
        synchronized(retireLock) { if (offer == null || !retired) marks.setOffer(game.core, game.saveStem, offer) }
    }

    private fun markFresh(game: LibraryGame) {
        synchronized(retireLock) { if (!retired) marks.markFresh(game.core, game.saveStem) }
    }

    /** 3.0.20 (A): true while [game] carries the FRESH_START mark. */
    fun isFresh(game: LibraryGame): Boolean = marks.isFresh(game.core, game.saveStem)

    /**
     * 3.0.20 (A): call at every launch (after the restore questions, before the launch check),
     * except when the cloud copy itself was just restored. When this game was synced before (it
     * has a base) and it now starts WITHOUT that save, it gets the FRESH_START mark: an upload
     * of what it saves is then asked about instead of replacing the cloud copy. That is the case
     * when there is no save here at all, or when the save here was just restored from slot.'s
     * mirror or a backup ([restoredLocalCopy]) and is not the synced one. [declinedCloud]: the
     * player turned down the cloud copy at this launch; the game is also marked stale.
     * Returns true when the mark was set. Never throws.
     */
    fun noteLaunchStart(game: LibraryGame, restoredLocalCopy: Boolean, declinedCloud: Boolean): Boolean = try {
        val off = retired || !CloudLayout.syncable(game.primaryKey) || paused(game)
        if (!off) forgetOldExtras(game)
        if (off || !index.synced(game)) {
            false
        } else {
            if (declinedCloud) markStale(game)
            val here = mainKeys(game).associateWith { localSha(game, it) }
            val fresh = here.values.all { it == null } || startsFromOldCopy(game) || ((restoredLocalCopy || declinedCloud) &&
                here.any { (key, sha) -> index.get(key)?.cloudBaseSha.let { it != null && it != sha } })
            if (fresh) {
                markFresh(game)
                log("cloud: ${game.title} started without its synced save; its next upload asks")
            }
            fresh
        }
    } catch (e: Exception) {
        log("cloud: launch note failed: ${e.javaClass.simpleName}")
        false
    }

    /**
     * M1, for a launch that is not looked at any further (a paused game, a failed copy to the save folder): only an
     * older save in another folder than the synced one counts. What is made of it is slot.'s latest from the eject on,
     * so the mark is all that says where it came from. Not for a game under Share Core Saves: which core's save it
     * starts from is only known after the launch put them together ([noteStartedFrom]).
     * Reads this device only and asks nothing. Returns true when the mark was set. Never throws.
     */
    fun noteOtherFolder(game: LibraryGame): Boolean = try {
        if (retired || !CloudLayout.syncable(game.primaryKey)) {
            false
        } else {
            forgetOldExtras(game, onlyOtherFolder = true)
            startsFromOldCopy(game, game.primaryKey, onlyOtherFolder = true).also {
                if (it) {
                    markFresh(game)
                    log("cloud: ${game.title} started from a save of another folder than the synced one; its next upload asks")
                }
            }
        }
    } catch (e: Exception) {
        log("cloud: launch note failed: ${e.javaClass.simpleName}")
        false
    }

    /**
     * A1: what the game really starts from, after the launch put the save folder and slot.'s own copy together ([files]).
     * The folder can have the synced save (a download put it there) while the game goes on from slot.'s own one, which was
     * not made from it: "Resume where you left off", or a save that was kept. What it saves would look like a change of the
     * synced save, so the game gets the FRESH_START mark and its upload asks. Not when slot.'s own was made from the synced
     * save: that is what it last saw in the folder.
     *
     * With Share Core Saves for a GBA game ([sharedWith]: the other core's folder name) the launch may take the other core's
     * save, in another size. It counts as slot.'s latest when it is what one of the two cores last had here ([mirror]) and
     * that was synced, or is still to be sent; else a save from another folder than the synced one's is an old one (M1).
     * Reads the index and [files] only. Returns true when the mark was set. Never throws.
     */
    fun noteStartedFrom(game: LibraryGame, files: List<StartedFile>, sharedWith: String? = null, mirror: (SaveKey) -> ByteArray? = { null }): Boolean = try {
        val other = files.any { f ->
            val key = game.key(f.ext)
            val base = index.get(key)?.cloudBaseSha
            val started = f.started
            if (f.ext == CLOCK_EXT || base == null || started == null || sha256Hex(started) == base) return@any false
            val synced = f.folder?.takeIf { sha256Hex(it) == base }
            if (synced != null && SaveKinds.sameSave(synced, started)) return@any false
            if (sharedWith != null) {
                val cores = listOf(game, game.copy(core = sharedWith))
                if (cores.any { latestHere(it, it.key(f.ext), started, mirror) }) return@any false
                if (cores.any { movedFolder(it, it.key(f.ext)) }) return@any true
            }
            synced != null && f.seen != base
        }
        val mark = other && !retired && CloudLayout.syncable(game.primaryKey)
        if (mark) {
            markFresh(game)
            log("cloud: ${game.title} goes on from another save than the synced one; its next upload asks")
        }
        mark
    } catch (e: Exception) {
        log("cloud: launch note failed: ${e.javaClass.simpleName}")
        false
    }

    /**
     * slot.'s own save of [game] is about to replace the save folder's, which it never reached ([RetroArchStorage.copyOwnBack]):
     * it is to be sent. [kept]: the files of it that were not made from the folder's; over the synced save they ask.
     */
    fun noteCopyBack(game: LibraryGame, kept: List<StartedFile>) {
        noteStartedFrom(game, kept)
        noteUnsent(game)
    }

    /** [bytes] is what the core of [key] last had here, and that is no old one: it was synced, never was, or is to be sent. */
    private fun latestHere(game: LibraryGame, key: SaveKey, bytes: ByteArray, mirror: (SaveKey) -> ByteArray?): Boolean {
        val entry = index.get(key) ?: return false
        val last = mirror(key) ?: return false
        return SaveKinds.sameSave(last, bytes) &&
            (entry.cloudBaseSha == null || entry.cloudBaseSha == sha256Hex(last) || isUnsent(game))
    }

    /** M1: the saves of [game] are in another folder now than [key] was at the last sync. */
    private fun movedFolder(game: LibraryGame, key: SaveKey): Boolean = localIo.call {
        val location = locator.location(game) ?: return@call false
        index.get(key)?.takeIf { it.cloudBaseSha != null }?.let { otherFolder(location, it) } ?: false
    }

    /** 3.0.20 (E): an exit push of [game] was queued ([CloudEvents]); the state push waits for [exitPushFinished]. */
    fun exitPushQueued(game: LibraryGame) {
        exitQueued.merge(gameId(game), 1, Int::plus)
        noteUnsent(game)
    }

    /**
     * [game] was played and what it saved is not on the server yet. An exit push does this by itself; in MANUAL,
     * where nothing is pushed, the eject calls it. The mark survives a restart, holds the game's state ([stateHold])
     * and goes with the next clean sync of the game.
     */
    fun noteUnsent(game: LibraryGame) {
        if (!CloudLayout.syncable(game.primaryKey)) return
        synchronized(retireLock) { // count and mark together: afterGame looks at both
            exitCount.merge(gameId(game), 1, Int::plus)
            if (!retired) marks.markUnsent(game.core, game.saveStem)
        }
    }

    /**
     * The game of a queued exit push has another save name [now]: the mark goes with it, or the old name would stay
     * unsent for good. Not while another push of the old name is queued (that one moves it).
     */
    fun moveUnsent(queued: LibraryGame, now: LibraryGame) {
        noteUnsent(now)
        synchronized(retireLock) {
            if (!retired && (exitQueued[gameId(queued)] ?: 0) <= 1) marks.clearUnsent(queued.core, queued.saveStem)
        }
    }

    /** True while [game] carries the mark of [noteUnsent]. */
    fun isUnsent(game: LibraryGame): Boolean = marks.isUnsent(game.core, game.saveStem)

    private fun clearUnsent(game: LibraryGame, exitsBefore: Int) {
        synchronized(retireLock) {
            if (!retired && exits(game) == exitsBefore) marks.clearUnsent(game.core, game.saveStem)
        }
    }

    fun exitPushFinished(game: LibraryGame) {
        exitQueued.computeIfPresent(gameId(game)) { _, n -> if (n <= 1) null else n - 1 }
    }

    private fun gameId(game: LibraryGame) = "${game.core}\t${game.saveStem}"

    /**
     * 3.0.20 (E i/iii): why the eject state of [game] must NOT be uploaded now, or null when it
     * may be. Waits (up to [waitMs], or until the run is cancelled) for this game's queued exit
     * push of the save, then holds the state while the save:
     *  - has a question waiting in CHOOSE SAVES,
     *  - carries the FRESH_START or "launched unchecked" mark (the save upload did not go
     *    through cleanly, so the cloud may hold progress this state does not include),
     *  - looks blank ([BlankGuard]),
     *  - ST2: carries the unsent mark, or one of the files a state is paired with ([StatePairing.exts]: the .srm and
     *    the core's extras, not the .rtc) is not exactly its cloud base, or is missing here while the server is known
     *    to have one. So the cloud never gets a state whose save it does not have.
     * A held state stays on this device and goes up at a later sync once the save is clean.
     *
     * A game that starts ends the wait, and holds: nothing is queued for the game loader behind a launch.
     * [gameLoaded]: for the snapshot of a game that is asleep but still loaded (ST9), where that does not apply.
     * Takes no engine lock.
     */
    fun stateHold(game: LibraryGame, waitMs: Long = 2 * EXIT_LOCK_WAIT_MS, gameLoaded: Boolean = false): String? {
        val until = System.nanoTime() + waitMs * 1_000_000L
        while ((exitQueued[gameId(game)] ?: 0) > 0) {
            if (!gameLoaded && isPlaying()) return "a game is running"
            if (System.nanoTime() >= until || CancelScope.stopped() != null) return "the save upload of this eject has not finished"
            try {
                Thread.sleep(100L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return "the save upload of this eject has not finished"
            }
        }
        if (retired) return "the server account changed"
        if (!gameLoaded && isPlaying()) return "a game is running"
        if (pendingConflicts().any { it.key.core == game.core && it.key.stem == game.saveStem }) {
            return "the save needs your choice first (CHOOSE SAVES)"
        }
        if (marks.isFresh(game.core, game.saveStem)) return "the game started without its synced save"
        if (marks.isStale(game.core, game.saveStem)) return "the save was not synced cleanly (the cloud was not checked)"
        // S3: many real saves are mostly one byte value (a memory card with one save, a game played only through
        // resume states): offBase names a blank-looking save only when it is NOT the synced one.
        offBase(game, StatePairing.exts(game.core))?.let { return it }
        if (isUnsent(game)) return "the save has not been sent yet"
        return null
    }

    /** Whether the save files of [game] here are the ones last synced: there is nothing new to send. Takes no engine lock. */
    fun saveSynced(game: LibraryGame): Boolean = !retired && offBase(game, StatePairing.exts(game.core)) == null

    /**
     * Why the files [exts] of [game] are not what was last synced with the server, or null when every one is. A file
     * that is missing here counts when the server is known to have it: seen there at the last look, or, with no look
     * yet, synced before. A save deleted on both sides so does not hold its state for good. Reads this device only.
     */
    private fun offBase(game: LibraryGame, exts: List<String>): String? {
        val reads = try {
            localIo.call {
                val location = locator.location(game) ?: return@call null
                val run = Run(dav, forLaunch = true)
                exts.map { game.key(it) to readLocal(location, game.key(it), run) }
            }
        } catch (e: Exception) {
            return "the save could not be read"
        } ?: return "the save folder is not available"
        val noSave = reads.none { (key, read) -> key.ext != CLOCK_EXT && read != LocalRead.Absent }
        for ((key, read) in reads) {
            val base = index.get(key)?.cloudBaseSha
            when (read) {
                is LocalRead.Present -> if (read.copy.sha != base) {
                    return if (key.ext == SaveKinds.PRIMARY_EXT && BlankGuard.looksBlank(read.copy.bytes)) {
                        "the save looks blank and is not the synced one"
                    } else {
                        "the save here (${key.ext}) is not the one in the cloud"
                    }
                }
                LocalRead.Absent -> if ((seenThere[key] ?: (base != null)) || (noSave && key.ext != CLOCK_EXT && hasCloudSave(game))) {
                    return "the cloud has a save (${key.ext}) that is not on this device"
                }
                LocalRead.TooBig -> return "the save is larger than 2 MiB and is not synced"
                is LocalRead.Unreadable -> return "the save could not be read"
            }
        }
        return null
    }

    /**
     * True until the first sync is over: the next Sync Now shows its plan. The stored flag says so; without one,
     * until some file has a cloud base.
     */
    fun isFirstSync(): Boolean = storedFirstSync()?.not() ?: !anyBase()

    /** H6: the open questions about the save of [game]. */
    fun questionsOf(game: LibraryGame): List<CloudConflict> =
        pendingConflicts().filter { it.key.core == game.core && it.key.stem == game.saveStem }

    /** Conflicts waiting for the player's choice (from any sync), oldest first. */
    fun pendingConflicts(): List<CloudConflict> = synchronized(pending) { pending.values.toList() }

    // -- Sync Now / exit push ----------------------------------------------------------------

    /**
     * Sync Now: every library game. On the first sync this only builds the plan and returns
     * [SyncOutcome.NeedsFirstSyncConfirmation] (unless there is nothing to restore or decide);
     * call again with [confirmedFirstSync] after the player said yes.
     */
    fun syncAll(library: LibraryIndex, confirmedFirstSync: Boolean = false): SyncOutcome {
        if (retired) return SyncOutcome.NotStarted
        if (isPlaying()) return SyncOutcome.GameRunning
        if (!lock.tryLock()) return SyncOutcome.AlreadyRunning
        try {
            checkClock(dav) // G4: before any decision, so newest-wins knows whether it may decide
            if (isFirstSync()) ensureProbe(dav) // before the plan, so the plan can warn
            if (isFirstSync() && !confirmedFirstSync) {
                val planned = buildPlan(library) ?: return SyncOutcome.GameRunning
                val plan = when (planned) {
                    is DavOk -> planned.value.copy(preconditionsIgnored = preconditionsIgnored())
                    is DavFailure -> return SyncOutcome.Unreachable(planned)
                }
                if (plan.needsConfirmation) return SyncOutcome.NeedsFirstSyncConfirmation(plan)
            }
            // Unconfirmed here means that the plan had nothing to decide (every save is already in sync, by G1 say).
            val firstRun = isFirstSync() && (confirmedFirstSync || anyBase())
            if (firstRun) storeFirstSync(false) // open until this run got somewhere, even if it is killed half way
            val run = Run(dav, forLaunch = false)
            run.report.clockSkewMs = clockSkewMs
            val outcome = runAll(library, run)
            if (firstRun && outcome is SyncOutcome.Done && run.endsFirstSync() &&
                (confirmedFirstSync || run.report.problems == 0)
            ) {
                storeFirstSync(true)
            }
            if (outcome is SyncOutcome.Done) {
                writeDeviceFile(run.report)
                lastReport = run.report
            }
            log("cloud sync: " + ((outcome as? SyncOutcome.Done)?.report?.summary() ?: outcome.toString()))
            return outcome
        } catch (e: Exception) {
            log("cloud sync failed: ${e.javaClass.simpleName}")
            return SyncOutcome.Unreachable(DavFailure.Protocol(0, e.javaClass.simpleName))
        } finally {
            lock.unlock()
        }
    }

    /**
     * The light run of an automatic sync (start, return, network): [runAll] that only looks at a game when the
     * server's listing shows a file with no base or another content than at the last sync, or the game is marked
     * unsent. Nothing local of any other game is read, so with nothing changed it costs one listing per core
     * folder. [SyncOutcome.NotStarted] while the first sync is open (that one is [syncAll]'s).
     */
    fun syncChanged(library: LibraryIndex): SyncOutcome {
        if (retired) return SyncOutcome.NotStarted
        if (isPlaying()) return SyncOutcome.GameRunning
        if (isFirstSync()) return SyncOutcome.NotStarted
        if (!lock.tryLock()) return SyncOutcome.AlreadyRunning
        try {
            val run = Run(dav, forLaunch = false)
            run.report.clockSkewMs = clockSkewMs
            val outcome = runAll(library, run, changedOnly = true)
            if (outcome is SyncOutcome.Done) {
                if (run.report.pushed.isNotEmpty() || run.report.pulled.isNotEmpty()) writeDeviceFile(run.report)
                lastReport = run.report
            }
            log("cloud light sync: " + ((outcome as? SyncOutcome.Done)?.report?.summary() ?: outcome.toString()))
            return outcome
        } catch (e: Exception) {
            log("cloud sync failed: ${e.javaClass.simpleName}")
            return SyncOutcome.Unreachable(DavFailure.Protocol(0, e.javaClass.simpleName))
        } finally {
            lock.unlock()
        }
    }

    /**
     * One game, after it was ejected (CloudEvents) or when an offer was accepted. Does nothing
     * before the first sync was confirmed. Waits up to [EXIT_LOCK_WAIT_MS] for a running sync.
     */
    fun syncGame(game: LibraryGame, ignorePause: Boolean = false): SyncOutcome {
        if (retired) return SyncOutcome.NotStarted
        if (isPlaying()) return SyncOutcome.GameRunning
        if (isFirstSync()) return SyncOutcome.NotStarted
        if (paused(game) && !ignorePause) {
            // G5: paused games are skipped, never synced; nothing is touched on either side.
            return SyncOutcome.Done(SyncReport().also { it.paused.add(game.title) })
        }
        if (!tryLock(EXIT_LOCK_WAIT_MS)) return SyncOutcome.AlreadyRunning
        try {
            checkClock(dav)
            val run = Run(dav, forLaunch = false)
            run.report.clockSkewMs = clockSkewMs
            syncOneGame(game, run, dav)
            noteCut(run)
            lastReport = run.report
            log("cloud sync ${game.title}: ${run.report.summary()}")
            return SyncOutcome.Done(run.report)
        } catch (e: Exception) {
            log("cloud sync of ${game.title} failed: ${e.javaClass.simpleName}")
            return SyncOutcome.Unreachable(DavFailure.Protocol(0, e.javaClass.simpleName))
        } finally {
            lock.unlock()
        }
    }

    /**
     * ST9: uploads the saves of [game] as they were written when the device went to sleep, while the game is still
     * loaded. Upload only: nothing on this device is written (the sync base is recorded) and nothing is asked.
     * Unless every file is in sync or changed on this device alone, all of it is left for the eject; the game then
     * keeps its unsent mark, which holds its state too ([stateHold] with gameLoaded = true). The caller waits the
     * few seconds of a short pause first and calls this in AUTOMATIC only.
     */
    fun pushSnapshot(game: LibraryGame): SyncOutcome {
        if (retired || isFirstSync() || !CloudLayout.syncable(game.primaryKey)) return SyncOutcome.NotStarted
        if (paused(game)) return SyncOutcome.Done(SyncReport().also { it.paused.add(game.title) })
        noteUnsent(game) // before the lock: a snapshot that never gets its turn is still owed
        if (!tryLock(EXIT_LOCK_WAIT_MS)) return SyncOutcome.AlreadyRunning
        try {
            val exits = exits(game)
            val run = Run(dav, forLaunch = false, snapshot = true)
            run.report.clockSkewMs = clockSkewMs
            val plan = planGame(game, run, { statLookup(dav, it) })
            if (plan != null && run.report.problems == 0) {
                if (!plan.held && plan.keys.all { it.action in SNAPSHOT }) sendSnapshot(plan, run) else leaveForEject(game, run)
            }
            if (run.report.problems == 0 && run.report.skipped.isEmpty()) {
                marks.clearStale(game.core, game.saveStem)
                clearUnsent(game, exits)
            }
            noteCut(run)
            log("cloud snapshot ${game.title}: ${run.report.summary()}")
            return SyncOutcome.Done(run.report)
        } catch (e: Exception) {
            log("cloud snapshot of ${game.title} failed: ${e.javaClass.simpleName}")
            return SyncOutcome.Unreachable(DavFailure.Protocol(0, e.javaClass.simpleName))
        } finally {
            lock.unlock()
        }
    }

    private fun sendSnapshot(plan: GamePlan, run: Run) {
        for (k in plan.keys) {
            if (retired || CancelScope.stopped() != null) {
                run.report.problems++
                return
            }
            when (k.action) {
                FileAction.RECORD_BASE -> {
                    recordBase(k.key, k.local!!.sha, k.remote?.etag, plan.location.root)
                    run.report.recorded.add(k.key)
                }
                FileAction.PUSH, FileAction.PUSH_NEW -> {
                    if (upload(plan.game, k, run, plan.location.root)) { // changed on the server just now
                        leaveForEject(plan.game, run)
                        return
                    }
                    // The session goes on: what this device just sent is not "another device changed it".
                    if (k.key in run.report.pushed) index.get(k.key)?.cloudEtag?.let { seenAtLaunch[k.key] = it }
                }
                else -> {}
            }
        }
    }

    private fun leaveForEject(game: LibraryGame, run: Run) {
        run.report.skipped.add("${game.title}: the cloud's save is not the one this game started from; left for the eject")
        run.report.problems++
    }

    // -- 3.0.20 CLOUD COPIES (read-only listing, explicit pulls) -------------------------------

    /** What the server holds of [game]'s save files (not the clock): the current ones and the `_versions` copies. */
    data class SaveCopies(val current: List<SaveCopy>, val versions: List<SaveCopy>)

    /** Read only (one stat for each save file the core can have, and one PROPFIND). */
    fun listCopies(game: LibraryGame): DavResult<SaveCopies> {
        if (!CloudLayout.syncable(game.primaryKey)) return DavOk(SaveCopies(emptyList(), emptyList()))
        val current = mainKeys(game).mapNotNull { key ->
            when (val r = statLookup(dav, key)) {
                is RemoteLookup.Found -> r.entry.takeIf { !it.isDir && it.size != 0L }
                    ?.let { SaveCopy(it.path, true, it.size, it.mtime, null, it.etag) }
                RemoteLookup.Absent -> null
                is RemoteLookup.Failed -> return r.failure
            }
        }
        val versions = when (val r = dav.propfind(CloudLayout.versionsDir(game.primaryKey), 1)) {
            is DavOk -> mainKeys(game).flatMap { CloudCopies.versions(it, r.value) }.sortedByDescending { it.savedMs }
            is DavFailure.NotFound -> emptyList()
            is DavFailure -> return r
        }
        return DavOk(SaveCopies(current, versions))
    }

    sealed class PullCopyResult {
        /** The copy was downloaded but the guards found something: ask, then call again with confirmed = true. */
        data class NeedsConfirm(val reasons: List<ConflictReason>, val size: Long, val blank: Boolean) : PullCopyResult()

        object Done : PullCopyResult()

        data class Failed(val message: String) : PullCopyResult()
    }

    /**
     * CLOUD COPIES > PULL: puts the server file [copy] (a current save file or a `_versions` copy) in place of this
     * device's file of that kind. Nothing is written on the server. The download is checked against a `sha256-` ETag,
     * then the blank / shrink / size guards compare it with this device's copy: anything they find returns
     * [PullCopyResult.NeedsConfirm] unless [confirmed]. The save is backed up first (reason "cloud", so RESTORE
     * PREVIOUS undoes it) and written through SaveRestore. Only a pull of the CURRENT file records the base;
     * an older copy is this device's own change from then on (the next sync uploads it and keeps the cloud's in
     * `_versions`, or asks when a guard applies).
     */
    fun pullCopy(game: LibraryGame, copy: SaveCopy, confirmed: Boolean): PullCopyResult {
        if (retired) return PullCopyResult.Failed("the server account changed")
        if (isPlaying()) return PullCopyResult.Failed("a game is running")
        if (!tryLock(EXIT_LOCK_WAIT_MS)) return PullCopyResult.Failed("a sync is running")
        try {
            val exits = exits(game)
            val key = game.key(copy.ext)
            if (key !in mainKeys(game)) return PullCopyResult.Failed("it is not a save of this game")
            val f = when (val g = dav.get(copy.path, SaveKinds.MAX_SAVE)) {
                is DavOk -> g.value
                is DavFailure -> return PullCopyResult.Failed("download failed ($g)")
            }
            if (f.bytes.isEmpty()) return PullCopyResult.Failed("the copy is empty")
            // U8: the current file changed since the list was shown: never pull something the player did not see.
            if (copy.current && copy.etag != null && f.etag != null && !CloudLayout.sameEtag(f.etag, copy.etag)) {
                return PullCopyResult.Failed("it changed on the server since you looked; open CLOUD COPIES again")
            }
            if (etagMismatch(f)) return PullCopyResult.Failed("the download does not match the server's checksum")
            val here = when (val l = localFile(game, key)) {
                is LocalRead.Present -> l.copy.bytes
                LocalRead.Absent, null -> null
                // Never over a save that could not be looked at (and so not backed up either).
                LocalRead.TooBig -> return PullCopyResult.Failed("this device's save is larger than 2 MiB")
                is LocalRead.Unreadable -> return PullCopyResult.Failed("this device's save can't be read (${l.message})")
            }
            if (here != null && !confirmed) {
                val reasons = ArrayList<ConflictReason>()
                if (BlankGuard.blanks(here, f.bytes)) reasons.add(ConflictReason.BLANK)
                if (ShrinkGuard.shrinks(here.size.toLong(), f.bytes.size.toLong())) reasons.add(ConflictReason.SHRINKS)
                if (key.ext == SaveKinds.PRIMARY_EXT && SizeGuard.changes(here.size.toLong(), f.bytes.size.toLong())) reasons.add(ConflictReason.SIZE_CHANGED)
                if (reasons.isNotEmpty()) return PullCopyResult.NeedsConfirm(reasons, f.bytes.size.toLong(), BlankGuard.looksBlank(f.bytes))
            }
            val result: RestoreResult = localIo.call {
                if (isPlaying()) return@call RestoreResult.Failed("a game is running")
                val same = when (val now = localFile(game, key)) {
                    is LocalRead.Present -> here != null && now.copy.bytes.contentEquals(here)
                    LocalRead.Absent, null -> here == null
                    LocalRead.TooBig, is LocalRead.Unreadable -> false
                }
                if (!same) return@call RestoreResult.Failed(CHANGED_MEANWHILE)
                val backup = try {
                    backups.before(game, BackupReason.CLOUD)
                } catch (e: Exception) {
                    BackupOutcome.Failed(e.message ?: "backup failed")
                }
                if (backup is BackupOutcome.Failed) return@call RestoreResult.Failed("could not back up the current save first: ${backup.message}")
                val candidate = Candidate(CloudSource.NAME, key, sha256Hex(f.bytes), copy.savedMs, f.bytes.size.toLong(), "", "cloud copy")
                restore.restore(game, candidate, FixedSource(linkedMapOf(key.ext to f.bytes)))
            }
            return when (result) {
                is RestoreResult.Done -> {
                    if (copy.current) {
                        holdFirstSyncOpen()
                        recordBase(key, sha256Hex(f.bytes), f.etag ?: copy.etag, localIo.call { locator.location(game) }?.root)
                        // U8: this device now holds the cloud copy: no question or unchecked mark is left for it.
                        forget(key)
                        if (questionsOf(game).isEmpty()) {
                            if (isWholeSave(key) || saveSynced(game)) synchronized(retireLock) { if (!retired) marks.clearStale(game.core, game.saveStem) }
                            clearUnsentIfSynced(game, exits)
                        }
                    }
                    log("cloud: ${game.title}: pulled ${if (copy.current) "the current cloud save" else "an older cloud copy"} by hand")
                    PullCopyResult.Done
                }
                is RestoreResult.Failed -> PullCopyResult.Failed(result.message)
            }
        } catch (e: Exception) {
            return PullCopyResult.Failed(e.javaClass.simpleName)
        } finally {
            lock.unlock()
        }
    }

    // -- Conflicts ---------------------------------------------------------------------------

    /** Applies the player's choice for [conflict]. Both copies are re-read first. */
    fun resolve(conflict: CloudConflict, resolution: Resolution): ResolveResult {
        if (retired) return ResolveResult.Failed("the server account changed")
        if (isPlaying()) return ResolveResult.Failed("a game is running")
        if (!tryLock(EXIT_LOCK_WAIT_MS)) return ResolveResult.Failed("a sync is running")
        try {
            val game = conflict.game
            val exits = exits(game)
            val run = Run(dav, forLaunch = false)
            // ST4: this answer is for the whole save and its state, so every file of the game is looked at, and who
            // was played on is not asked again (the same copies as in the question are, below).
            val whole = conflict.reason == ConflictReason.STATE_AHEAD
            val winner = when (resolution) {
                Resolution.KeepCloud -> Side.CLOUD
                Resolution.KeepDevice -> Side.DEVICE
                is Resolution.KeepBoth -> resolution.winner
            }
            // C1: the save's clock goes the same way ([clockFollows]).
            val withClock = conflict.key.ext == SaveKinds.PRIMARY_EXT
            val only = if (whole) null else setOfNotNull(conflict.key.ext, CLOCK_EXT.takeIf { withClock })
            val plan = planGame(game, run, { statLookup(dav, it) }, only = only, guardStates = false, answered = winner.takeIf { withClock })
                ?: return ResolveResult.Failed(run.report.errors.firstOrNull() ?: "no save location")
            if ((whole || withClock) && run.report.problems > 0) {
                // One of its files could not be looked at: the answer would be applied to a part of the save only.
                return ResolveResult.Failed(run.report.errors.firstOrNull() ?: stoppedText() ?: "the save could not be read")
            }
            val k = plan.keys.firstOrNull { it.key == conflict.key }
            val local = k?.local
            val remote = k?.remote
            // 3.0.20: a FRESH_START question may be about a file the cloud does not have (remoteMissing).
            val remoteOk = if (conflict.remoteMissing) remote == null || remote.size == 0L else remote != null && remote.etag == conflict.remoteEtag
            val open = k != null && (k.action == FileAction.ASK || (whole && k.action in MOVING))
            if (k == null || local == null || !remoteOk || !open ||
                local.sha != conflict.localSha ||
                (conflict.remoteSha != null && k.remoteSha != null && k.remoteSha != conflict.remoteSha)
            ) {
                if (run.report.errors.isNotEmpty()) return ResolveResult.Failed(run.report.errors.first())
                // A look cut short by the Sync Timeout or a cancel is no error of the report, and not "it changed":
                // the question stays open.
                stoppedText()?.let { return ResolveResult.Failed(it) }
                forgetStale(conflict)
                return ResolveResult.Stale
            }
            val keepBoth = resolution is Resolution.KeepBoth && !conflict.remoteMissing
            if (conflict.remoteMissing && winner == Side.CLOUD) {
                return ResolveResult.Failed("the cloud has no copy of this save; choose KEEP THIS DEVICE or LATER")
            }
            // The game's other files that changed on one side go with the answer, or the save would be half of each
            // (one with a question of its own keeps it). Uploads: the asked file last, so that a failure before it leaves
            // the question open.
            val others = plan.keys.filter { it !== k && it.action in MOVING }
            val taken = listOf(k) + others.filter { it.remote != null && it.remote.size != 0L }
            val result = if (winner == Side.CLOUD) {
                resolveToCloud(plan, taken, keepBoth, run)
            } else {
                (others.filter { it.local != null } + k).firstNotDone { resolveToDevice(plan, it, it.local!!, keepBoth, run) }
            }
            if (result == ResolveResult.Stale) forgetStale(conflict)
            if (result == ResolveResult.Done) {
                forget(conflict.key)
                if (winner == Side.CLOUD) for (t in taken) forget(t.key)
                if (questionsOf(game).isEmpty()) {
                    // 3.0.20 (A): the player chose, about the save. An answer about another file says nothing about it, and
                    // the save's own question can be gone from memory (slot. was started again): then the marks still ask.
                    if (isWholeSave(conflict.key) || saveSynced(game)) {
                        marks.clearStale(game.core, game.saveStem)
                        marks.clearFresh(game.core, game.saveStem)
                    }
                    clearUnsentIfSynced(game, exits) // so that the state may follow at once
                }
            }
            return result
        } catch (e: Exception) {
            return ResolveResult.Failed(e.javaClass.simpleName)
        } finally {
            lock.unlock()
        }
    }

    private fun stoppedText(): String? = CancelScope.stopped()?.let {
        if (it == CancelToken.Reason.TIMED_OUT) "the sync timeout was reached" else "it was cancelled"
    }

    private fun List<KeyPlan>.firstNotDone(resolve: (KeyPlan) -> ResolveResult): ResolveResult {
        for (k in this) resolve(k).let { if (it != ResolveResult.Done) return it }
        return ResolveResult.Done
    }

    /** After an answer or a hand pull: the unsent mark goes when no file of the game is owed any more. */
    private fun clearUnsentIfSynced(game: LibraryGame, exitsBefore: Int) {
        if (isUnsent(game) && !isPlaying() && offBase(game, SaveKinds.extsFor(game.core)) == null) clearUnsent(game, exitsBefore)
    }

    /** [ks]: the file asked about first, then the ones that go with it. All are written together or none is. */
    private fun resolveToCloud(plan: GamePlan, ks: List<KeyPlan>, keepBoth: Boolean, run: Run): ResolveResult {
        val files = LinkedHashMap<String, Pulled>()
        for (k in ks) {
            files[k.key.ext] = download(k, run) ?: return ResolveResult.Failed(run.report.errors.lastOrNull() ?: "download failed")
        }
        if (keepBoth) {
            for (k in ks) {
                val local = k.local ?: continue
                keepReplaced(plan.location, k.key, local.bytes, run)
                    ?: return ResolveResult.Failed("could not keep this device's copy in _replaced")
                if (!uploadVersion(k.key, local.bytes, run.dav)) {
                    return ResolveResult.Failed("could not keep this device's copy in the cloud's _versions")
                }
            }
        }
        pull(plan, files, run, chosen = true)
        return if (ks.all { it.key in run.report.pulled }) ResolveResult.Done
        else ResolveResult.Failed(run.report.errors.lastOrNull() ?: "download failed")
    }

    private fun resolveToDevice(plan: GamePlan, k: KeyPlan, local: LocalCopy, keepBoth: Boolean, run: Run): ResolveResult {
        val replaces = k.remote != null && k.remote.size != 0L
        if (keepBoth && replaces) {
            val file = download(k, run)
                ?: return ResolveResult.Failed(run.report.errors.lastOrNull() ?: "download failed")
            keepReplaced(plan.location, k.key, file.bytes, run)
                ?: return ResolveResult.Failed("could not keep the cloud copy in _replaced")
            if (copyToVersions(k.key, run.dav) != null) {
                return ResolveResult.Failed("could not keep the cloud copy in _versions")
            }
        }
        return when (val r = push(k.key, local, k.remote, run.dav, versionsDone = keepBoth && replaces, root = plan.location.root)) {
            PushResult.Ok -> {
                run.report.pushed.add(k.key)
                log("cloud: uploaded ${k.key.fileName}")
                pushNotice(plan.game, k, local)?.let { run.report.notices.add(it) }
                ResolveResult.Done
            }
            PushResult.Raced -> ResolveResult.Stale
            is PushResult.Failed -> ResolveResult.Failed(r.message)
        }
    }

    private fun forget(key: SaveKey) {
        synchronized(pending) { pending.remove(key) }
    }

    /** [asked] is out of date. A sync that ran while its page was open may have put a newer question in its place: that one stays. */
    private fun forgetStale(asked: CloudConflict) {
        synchronized(pending) { if (pending[asked.key] == asked) pending.remove(asked.key) }
    }

    // -- Launch ------------------------------------------------------------------------------

    /**
     * Pull-before-launch for a game that HAS a local save (a game without one is handled by
     * LaunchRestore with [source] last in the precedence list). Call on gameLoader before the
     * launch starts.
     *
     * [waitForCloud] ON: one look within 2 s (a stat, or a listing for a core with more than one save file); if the cloud copy changed and this device's did
     * not, it is downloaded now ([LaunchCheck.Pulled]); a failure or timeout gives
     * [LaunchCheck.NotChecked] and marks the game, so a save made in this session is ASKed
     * about later instead of overwriting the cloud copy by mtime.
     * OFF: no network here; returns an offer found by an earlier [backgroundCheck] (only if this
     * device's save is unchanged since the base), else Proceed. The glue then runs
     * [backgroundCheck] off the game thread; it never interrupts play.
     */
    fun launchCheck(game: LibraryGame, waitForCloud: Boolean, budgetLeftMs: Long? = null): LaunchCheck {
        try {
            val key = game.primaryKey
            if (retired || !CloudLayout.syncable(key) || isFirstSync() || paused(game)) return LaunchCheck.Proceed
            if (!waitForCloud) return pendingOffer(game)
            // One deadline (OPTIONS > LAUNCH CHECK BUDGET, 2 s by default) for everything below
            // (stat, GET, the lock wait): every request gets the time that is left, and host
            // lookups inside it are bounded by the same budget.
            // 5d: at a launch, what its earlier checks left of it (0: fails at once, as unreachable).
            val budgetMs = budgetLeftMs ?: LaunchBudget.valid(launchBudgetMs())
            val budget = BudgetedDav(dav, budgetMs, nanoClock)
            val there = when (val r = lookAtSave(budget, game)) {
                is DavOk -> r.value
                is DavFailure -> {
                    if (index.synced(game)) markStale(game)
                    return LaunchCheck.NotChecked(whyOf(r), r)
                }
            }
            if (there.isEmpty()) return LaunchCheck.Proceed
            for ((k, entry) in there) entry.etag?.let { seenAtLaunch[k] = it } // D: what this session started from
            val here = there.keys.associateWith { localSha(game, it) }
            val looks = there.mapValues { (k, entry) -> launchLook(game, k, entry, here[k]) }
            val asked = there.filterKeys { looks[it] == LaunchLookResult.ASK }
            if (asked.isNotEmpty()) return askBeforeLaunch(game, asked, budget, budgetMs)
            if (LaunchLookResult.EMPTIED in looks.values) {
                markStale(game)
                return LaunchCheck.Proceed
            }
            // No save file here at all: LaunchRestore's. One that only the cloud has comes along with the others.
            val pulls = LaunchLookResult.NEWER in looks.values || (LaunchLookResult.ONLY_THERE in looks.values &&
                mainKeys(game).any { (here[it] ?: localSha(game, it)) != null })
            if (!pulls) {
                if (looks.values.all { it == LaunchLookResult.SAME }) {
                    marks.clearStale(game.core, game.saveStem)
                    setOffer(game, null)
                }
                return LaunchCheck.Proceed
            }
            if (!tryLock(minOf(LaunchBudget.lockWaitMs(budgetMs), budget.leftMillis().coerceAtLeast(0L)))) {
                markStale(game)
                return LaunchCheck.NotChecked(NotCheckedWhy.BUSY)
            }
            try {
                val run = Run(budget, forLaunch = true)
                syncOneGame(game, run, budget, prefetched = there)
                val pulled = run.report.pulled.toList()
                if (run.report.problems > 0) markStale(game)
                setOffer(game, null)
                if (pulled.isNotEmpty()) return LaunchCheck.Pulled(pulled)
                if (run.report.conflicts.isNotEmpty() && run.report.errors.isEmpty()) {
                    return LaunchCheck.Asks(run.report.conflicts.toList())
                }
                return if (run.report.problems > 0) LaunchCheck.NotChecked(NotCheckedWhy.ERROR, run.report.failure) else LaunchCheck.Proceed
            } finally {
                lock.unlock()
            }
        } catch (e: Exception) {
            log("cloud launch check failed: ${e.javaClass.simpleName}")
            return LaunchCheck.NotChecked(NotCheckedWhy.ERROR)
        }
    }

    /** What a launch makes of one save file that the server has. */
    private enum class LaunchLookResult { SAME, NEWER, ONLY_THERE, ASK, EMPTIED, OWN_UPLOAD, NOTHING }

    private fun launchLook(game: LibraryGame, key: SaveKey, entry: DavEntry, here: String?): LaunchLookResult {
        val base = index.get(key)
        val baseSha = base?.cloudBaseSha
        return when {
            // never synced: two copies that differ are a question
            base == null || baseSha == null -> when {
                entry.size == 0L -> LaunchLookResult.NOTHING
                here == null -> LaunchLookResult.ONLY_THERE
                else -> LaunchLookResult.ASK
            }
            remoteMatchesBase(entry, base) -> when {
                here == null && entry.size != 0L -> if (extrasOnly(key)) LaunchLookResult.ONLY_THERE else LaunchLookResult.SAME
                startsFromOldCopy(game, key) -> LaunchLookResult.ASK
                else -> LaunchLookResult.SAME
            }
            here == null -> LaunchLookResult.ONLY_THERE
            here == baseSha -> LaunchLookResult.NEWER
            // Started again while its own upload is just ending: the cloud has this very save, only the base is not
            // noted yet. Seen without the lock, which that upload holds.
            CloudLayout.shaFromEtag(entry.etag) == here -> LaunchLookResult.OWN_UPLOAD
            // Both changed: the player is told before the game starts on one of the two.
            entry.size != 0L -> LaunchLookResult.ASK
            else -> LaunchLookResult.EMPTIED
        }
    }

    /** [key]'s core has more than the .srm, so one of its files can be missing while the save is there. */
    private fun extrasOnly(key: SaveKey) = SaveKinds.extraSaveExts(key.core).isNotEmpty()

    /**
     * H6: a save file of this device and the cloud's ([entries]) are not the same and neither may replace the other:
     * raises the question now, so that it is there when the player goes back to choose. Nothing is moved. Proceed
     * only when a closer look finds the same content.
     */
    private fun askBeforeLaunch(game: LibraryGame, entries: Map<SaveKey, DavEntry>, budget: BudgetedDav, budgetMs: Long): LaunchCheck {
        val unasked = LaunchCheck.Asks(emptyList())
        if (!tryLock(minOf(LaunchBudget.lockWaitMs(budgetMs), budget.leftMillis().coerceAtLeast(0L)))) {
            markStale(game)
            // No sha in the ETag: it may be this very save, by an upload that is just ending. Not checked, then.
            return if (entries.values.all { CloudLayout.shaFromEtag(it.etag) != null }) unasked else LaunchCheck.NotChecked(NotCheckedWhy.BUSY)
        }
        try {
            val run = Run(budget, forLaunch = true)
            val plan = planGame(game, run, { RemoteLookup.Found(entries.getValue(it)) }, only = entries.keys.map { it.ext }.toSet())
            val keys = plan?.keys.orEmpty()
            if (keys.size == entries.size && keys.all { it.action == FileAction.RECORD_BASE || it.action == FileAction.NOTHING }) return LaunchCheck.Proceed
            markStale(game)
            for (k in keys) if (k.action == FileAction.ASK) ask(conflictOf(game, k, k.reason), run)
            return if (run.report.conflicts.isEmpty()) unasked else LaunchCheck.Asks(run.report.conflicts.toList())
        } finally {
            lock.unlock()
        }
    }

    /**
     * S1: another device changed the save of a game that is loaded here. [id] names what the cloud has now, [device] made
     * it (null: not known), [savedMs] is when it arrived on the server (0: not known).
     */
    data class MovedOn(val id: String, val device: String?, val savedMs: Long)

    /**
     * S1: slot came back with [game] still loaded: whether its save in the cloud is another one than this device last
     * synced or saw at the launch; null: no. One request, and one more for the name of the device when it is. In every
     * mode; it needs no lock, writes nothing and asks nothing. A clock does not count.
     */
    fun movedOn(game: LibraryGame): DavResult<MovedOn?> {
        if (retired || isFirstSync() || !CloudLayout.syncable(game.primaryKey) || !index.synced(game)) return DavOk(null)
        if (paused(game)) return DavOk(null)
        if (marks.isFresh(game.core, game.saveStem)) return DavOk(null) // started without the synced save: the eject asks
        val client = dav.withTimeouts(DavTimeouts(5_000, 5_000, 8_000L))
        val there = when (val r = lookAtSave(client, game)) {
            is DavOk -> r.value
            is DavFailure -> return r
        }
        val moved = there.filter { (key, entry) ->
            val base = index.get(key)
            entry.size in 1..SaveKinds.MAX_SAVE.toLong() && (base == null || !remoteMatchesBase(entry, base)) &&
                !(entry.etag != null && seenAtLaunch[key]?.let { CloudLayout.sameEtag(it, entry.etag) } == true) &&
                CloudLayout.shaFromEtag(entry.etag).let { it == null || it != localSha(game, key) }
        }
        if (moved.isEmpty()) return DavOk(null)
        // Who replaced the last one: its copy in _versions has the name of the device that made the new one.
        val device = (client.propfind(CloudLayout.versionsDir(game.primaryKey), 1) as? DavOk)?.value
            ?.let { list -> moved.keys.flatMap { CloudCopies.versions(it, list) }.maxByOrNull { it.savedMs }?.device }
            ?.takeIf { it != device() }
        return DavOk(MovedOn(moved.entries.joinToString(" ") { (k, e) -> "${k.path}=${e.etag ?: e.mtime}" }, device, moved.values.maxOf { it.mtime }))
    }

    /**
     * S1: the player chose the cloud's save of [game] over the one here, right after its eject: what the cloud has of it now
     * replaces this device's, which goes to Save Backups. In every mode. Nothing is written on the server.
     */
    fun takeCloud(game: LibraryGame): ResolveResult {
        if (retired) return ResolveResult.Failed("the server account changed")
        if (isPlaying()) return ResolveResult.Failed("a game is running")
        if (paused(game)) return ResolveResult.Failed("the save of this session isn't in the save folder")
        if (!tryLock(EXIT_LOCK_WAIT_MS)) return ResolveResult.Failed("a sync is running")
        try {
            val exits = exits(game)
            val run = Run(dav, forLaunch = false)
            val plan = planGame(game, run, { statLookup(dav, it) }, guardStates = false, answered = Side.CLOUD)
            if (plan == null || run.report.problems > 0) {
                return ResolveResult.Failed(run.report.errors.firstOrNull() ?: stoppedText() ?: "the save could not be read")
            }
            val taken = plan.keys.filter { it.remote != null && it.remote.size != 0L && it.action != FileAction.NOTHING && it.action != FileAction.RECORD_BASE }
            if (taken.isNotEmpty()) resolveToCloud(plan, taken, keepBoth = false, run).let { if (it != ResolveResult.Done) return it }
            for (k in plan.keys) {
                if (k.action == FileAction.RECORD_BASE) recordBase(k.key, k.local!!.sha, k.remote?.etag, plan.location.root)
                if (k in taken || k.action == FileAction.RECORD_BASE || k.action == FileAction.NOTHING) forget(k.key)
            }
            if (questionsOf(game).isEmpty()) {
                if (saveSynced(game)) {
                    marks.clearStale(game.core, game.saveStem)
                    marks.clearFresh(game.core, game.saveStem)
                }
                clearUnsentIfSynced(game, exits)
            }
            log("cloud: ${game.title}: the cloud's save was taken after the eject")
            return ResolveResult.Done
        } catch (e: Exception) {
            return ResolveResult.Failed(e.javaClass.simpleName)
        } finally {
            lock.unlock()
        }
    }

    private fun whyOf(failure: DavFailure): NotCheckedWhy = when (failure) {
        is DavFailure.Network, is DavFailure.Tls -> NotCheckedWhy.UNREACHABLE
        else -> NotCheckedWhy.ERROR
    }

    /**
     * The asynchronous launch check ("Wait for cloud check" OFF): runs while the game plays,
     * writes nothing local. A newer cloud save with this device's unchanged is remembered as an
     * offer for the NEXT launch; any newer cloud save, or a failed check, marks the game so a
     * save made in this session is asked about rather than overwriting the cloud's by mtime.
     */
    fun backgroundCheck(game: LibraryGame) {
        try {
            val key = game.primaryKey
            if (retired || !CloudLayout.syncable(key) || isFirstSync() || paused(game)) return
            if (!index.synced(game)) return
            when (val r = lookAtSave(dav, game)) {
                is DavFailure -> markStale(game)
                is DavOk -> {
                    val there = r.value
                    if (there.isEmpty()) return
                    for ((k, entry) in there) entry.etag?.let { seenAtLaunch[k] = it } // D: what this session started from
                    val moved = there.filter { (k, entry) -> index.get(k)?.let { remoteMatchesBase(entry, it) } != true }
                    if (moved.isEmpty()) {
                        marks.clearStale(game.core, game.saveStem)
                        return
                    }
                    markStale(game)
                    if (moved.all { (k, entry) -> entry.size > 0 && entry.size <= SaveKinds.MAX_SAVE && localSha(game, k) == index.get(k)?.cloudBaseSha }) {
                        val newest = moved.values.maxByOrNull { it.mtime }!!
                        setOffer(game, CloudMarks.Offer(newest.etag, newest.mtime, newest.size))
                    }
                }
            }
        } catch (e: Exception) {
            log("cloud background check failed: ${e.javaClass.simpleName}")
        }
    }

    /** The player took the offer: download (backup "cloud" first, adopt marker). */
    fun acceptOffer(game: LibraryGame): SyncOutcome {
        setOffer(game, null)
        val outcome = syncGame(game)
        if (outcome is SyncOutcome.Done && outcome.report.problems == 0) marks.clearStale(game.core, game.saveStem)
        return outcome
    }

    /** The player declined: forget the offer; the game stays marked (a later change ASKs). */
    fun declineOffer(game: LibraryGame) {
        setOffer(game, null)
    }

    private fun pendingOffer(game: LibraryGame): LaunchCheck {
        val offer = marks.offer(game.core, game.saveStem) ?: return LaunchCheck.Proceed
        if (!index.synced(game) || mainKeys(game).any { key -> index.get(key)?.cloudBaseSha.let { it != null && it != localSha(game, key) } }) {
            // This device's save changed since (or is gone): no offer; the sync decides (and asks).
            setOffer(game, null)
            return LaunchCheck.Proceed
        }
        val entry = DavEntry(CloudLayout.file(game.primaryKey), false, offer.size, offer.etag, offer.mtime)
        return LaunchCheck.Offer(CloudSource.candidateOf(game.primaryKey, entry))
    }

    /** H1: the launch would play [oldCopy]: what it saves must not replace the cloud's by itself. */
    private fun startsFromOldCopy(game: LibraryGame): Boolean = startsFromOldCopy(game, game.primaryKey)

    private fun startsFromOldCopy(game: LibraryGame, key: SaveKey, onlyOtherFolder: Boolean = false): Boolean = localIo.call {
        val location = locator.location(game) ?: return@call false
        if (onlyOtherFolder && index.get(key)?.let { otherFolder(location, it) } != true) return@call false
        val read = readLocal(location, key, Run(dav, forLaunch = true))
        read is LocalRead.Present && oldCopy(location, key, read.copy)
    }

    /**
     * M1: the same for the core's extra save files (not the .rtc, which every session writes anew and
     * which goes with the answer about the .srm, see [resolve]). The fresh mark is
     * the main save's and goes with it, so such a file loses its base: when it differs from the cloud's, it is asked about.
     */
    private fun forgetOldExtras(game: LibraryGame, onlyOtherFolder: Boolean = false) {
        for (ext in StatePairing.exts(game.core) - SaveKinds.PRIMARY_EXT) {
            val key = game.key(ext)
            if (index.get(key)?.cloudBaseSha == null || !startsFromOldCopy(game, key, onlyOtherFolder)) continue
            synchronized(retireLock) {
                if (!retired) index.update(key) { it.copy(cloudBaseSha = null, cloudEtag = null, cloudSyncedAt = 0L, cloudRoot = null) }
            }
            log("cloud: ${game.title} started from another .$ext than the synced one; its next upload asks")
        }
    }

    /** The files that are the save of [game] ([SaveKinds.mainExts]), the .srm first. */
    private fun mainKeys(game: LibraryGame): List<SaveKey> = SaveKinds.mainExts(game.core).map { game.key(it) }

    /**
     * The save files of [game] that the server has (an empty one too), with one request: a stat, or for a core with
     * more than one a listing of its folder.
     */
    private fun lookAtSave(client: WebDavApi, game: LibraryGame): DavResult<Map<SaveKey, DavEntry>> {
        val keys = mainKeys(game)
        if (keys.size == 1) return when (val r = statLookup(client, keys[0])) {
            is RemoteLookup.Found -> DavOk(if (r.entry.isDir) emptyMap() else mapOf(keys[0] to r.entry))
            RemoteLookup.Absent -> DavOk(emptyMap())
            is RemoteLookup.Failed -> r.failure
        }
        return when (val r = listCore(client, game.core)) {
            is DavOk -> {
                for (key in keys) noteKnown(key, present = (r.value[key.fileName]?.size ?: 0L) != 0L)
                DavOk(keys.mapNotNull { key -> r.value[key.fileName]?.let { key to it } }.toMap())
            }
            is DavFailure -> r
        }
    }

    private fun localSha(game: LibraryGame, key: SaveKey): String? = (localFile(game, key) as? LocalRead.Present)?.copy?.sha

    /** This device's file [key] of [game]; null: no save location. */
    private fun localFile(game: LibraryGame, key: SaveKey): LocalRead? = localIo.call {
        val location = try {
            locator.location(game)
        } catch (e: Exception) {
            null
        } ?: return@call null
        readLocal(location, key, Run(dav, forLaunch = true))
    }

    // -- "has cloud save" ------------------------------------------------------------------------

    /**
     * After a library scan: one PROPFIND depth 1 per core folder of the library. Returns the
     * number of core folders that answered. A core that fails keeps its old flags.
     */
    fun refreshCloudFlags(library: LibraryIndex): Int {
        var reached = 0
        for (core in library.games.map { it.core }.distinct()) {
            if (!CloudLayout.syncable(SaveKey.primary(core, "x"))) continue
            when (val r = listCore(dav, core)) {
                is DavOk -> {
                    updateFlags(core, r.value)
                    reached++
                }
                is DavFailure -> {}
            }
        }
        return reached
    }

    /** True when the server was last seen to hold a save file of [game] that is not empty ([CloudKnown]). */
    fun hasCloudSave(game: LibraryGame): Boolean = known.contains(game.core, game.saveStem)

    /** G2: [hasCloudSave], or this device has synced the game's save before. No request is made. */
    fun knowsCloudSave(game: LibraryGame): Boolean =
        hasCloudSave(game) || index.synced(game)

    /** For a stat made outside this engine (the no-save question): the server has [game]'s save, or answered 404. */
    fun noteCloudSave(game: LibraryGame, present: Boolean) = noteKnown(game.primaryKey, present)

    private fun updateFlags(core: String, listing: Map<String, DavEntry>) {
        val stems = listing.values
            .filter { it.size != 0L }
            .mapNotNull { SaveKinds.parseName(it.name) }
            .filter { it.ext in SaveKinds.mainExts(core) }
            .map { it.stem }
        synchronized(retireLock) { if (!retired) known.replaceCore(core, stems) }
    }

    // -- G1: a downloaded game brings its save -----------------------------------------------------

    /**
     * Gets the cloud save of each of [games] that has NO save file here at all (save folder and private copy), one
     * listing per core folder, and nothing else: only new downloads are run. Works with the first sync still open
     * (which stays open). Left alone: paused games, GBA games while [shareGbaSaves] is on, an unreadable save
     * folder, and a game whose private mirror differs ([PullMissingReport.held]). Never blocks on a running sync.
     * The caller drops its [PullWanted] entries for [PullMissingReport.settled].
     */
    fun pullMissing(games: List<LibraryGame>, shareGbaSaves: Boolean = false): PullMissingReport {
        val out = PullMissingReport()
        if (retired) return out.also { it.blocked = PullMissingReport.Blocked.ACCOUNT_CHANGED }
        if (isPlaying()) return out.also { it.blocked = PullMissingReport.Blocked.PLAYING }
        if (!lock.tryLock()) return out.also { it.blocked = PullMissingReport.Blocked.BUSY }
        try {
            // A game that can't be synced is done with: the normal sync never touches it either.
            val (syncable, never) = games.partition { CloudLayout.syncable(it.primaryKey) }
            for (game in never) {
                log("cloud: ${game.title}: can't be synced (core '${game.core}')")
                out.settled.add(game)
            }
            val byCore = syncable.distinctBy { it.core to it.saveStem }.groupBy { it.core }
            if (byCore.isEmpty()) return out
            checkClock(dav)
            var listed = false
            for ((core, inCore) in byCore) {
                if (CancelScope.stopped() != null) break
                val listing = when (val l = listCore(dav, core)) {
                    is DavOk -> l.value
                    is DavFailure -> {
                        if (!listed && serverGone(l)) {
                            out.unreachable = l
                            return out
                        }
                        out.errors.add("$core: $l")
                        continue
                    }
                }
                listed = true
                updateFlags(core, listing)
                for (game in inCore) {
                    if (retired) return out.also { it.blocked = PullMissingReport.Blocked.ACCOUNT_CHANGED }
                    if (isPlaying()) return out.also { it.blocked = PullMissingReport.Blocked.PLAYING }
                    if (CancelScope.stopped() != null) break
                    try {
                        pullOneMissing(game, listing, shareGbaSaves, out)
                    } catch (e: Exception) {
                        out.errors.add("${game.title}: ${e.javaClass.simpleName}")
                        out.open[StateId(game.core, game.saveStem)] = WantedOpen(game.title, e.javaClass.simpleName, soon = true)
                    }
                }
            }
            log("cloud: missing saves: ${out.restored.size} restored of ${games.size}, ${out.errors.size} failed")
            return out
        } catch (e: Exception) {
            log("cloud: missing saves failed: ${e.javaClass.simpleName}")
            out.errors.add(e.javaClass.simpleName)
            return out
        } finally {
            if (retired) {
                // "The server has none" was said by the old server: the new one is asked about every game.
                out.settled.clear()
                out.blocked = PullMissingReport.Blocked.ACCOUNT_CHANGED
            }
            lock.unlock()
        }
    }

    private fun pullOneMissing(
        game: LibraryGame,
        listing: Map<String, DavEntry>,
        shareGbaSaves: Boolean,
        out: PullMissingReport,
    ) {
        // Every way out either settles the game or says why it stays open.
        fun open(why: String, soon: Boolean) {
            out.open[StateId(game.core, game.saveStem)] = WantedOpen(game.title, why, soon)
        }
        if (paused(game)) return open("its sync is paused", soon = false)
        val run = Run(dav, forLaunch = false)
        if (launchWaits(run)) return open("a game is running", soon = true)
        val location = localIo.call {
            try {
                locator.location(game)
            } catch (e: Exception) {
                null
            }
        } ?: return open("its save folder can't be opened", soon = false)
        var unreadable = false
        for (key in game.allKeys()) {
            if (launchWaits(run)) return open("a game is running", soon = true)
            when (localIo.call { readLocal(location, key, run) }) {
                LocalRead.Absent -> {}
                is LocalRead.Present, LocalRead.TooBig -> {
                    out.settled.add(game) // a save is here: the normal sync looks after it
                    return
                }
                is LocalRead.Unreadable -> unreadable = true
            }
        }
        if (unreadable) {
            out.errors.add("${game.title}: the save folder can't be read")
            return open("the save folder can't be read", soon = true)
        }
        // With Share GBA Saves the save may live under the other core: nothing is written for it here.
        if (LaunchRestore.skipForSharedGba(game.romExt, shareGbaSaves)) return open("Share GBA Saves is on", soon = false)
        // A folder named like a save is no save.
        val there = mainKeys(game).mapNotNull { listing[it.fileName] }.filter { !it.isDir && it.size != 0L }
        if (there.isEmpty()) {
            out.settled.add(game) // the server has none
            return
        }
        if (there.all { it.size > SaveKinds.MAX_SAVE }) {
            out.settled.add(game) // never synced: asking again would not change that
            return
        }
        val exits = exits(game)
        val plan = planGame(game, run, { key ->
            listing[key.fileName]?.let { RemoteLookup.Found(it) } ?: RemoteLookup.Absent
        }) ?: return open(run.report.errors.lastOrNull() ?: "stopped before it was looked at", soon = true)
        // A file that appeared since the look above: leave the game for the next run. With none, every key is either
        // a new download or nothing at all.
        if (plan.keys.any { it.local != null }) return open("a save appeared during the look", soon = true)
        if (plan.held) {
            out.held.add(game) // ST4: played on from a save state here; the launch asks
            return open("its save waits for your choice at the launch", soon = false)
        }
        if (run.report.problems == 0 && plan.keys.any { it.key.ext != CLOCK_EXT && it.action == FileAction.PULL_NEW }) {
            holdFirstSyncOpen() // before any base is recorded
            execute(plan, run, attempt = 0)
            afterGame(game, run, 0, exits)
        }
        out.errors.addAll(run.report.errors)
        if (run.report.pulled.any { it.ext != CLOCK_EXT }) {
            out.restored.add(game)
            out.settled.add(game)
        }
        if (run.report.held.isNotEmpty()) out.held.add(game)
        if (game !in out.settled) {
            open(run.report.errors.lastOrNull() ?: run.report.skipped.lastOrNull() ?: "not finished", run.report.errors.isNotEmpty())
        }
    }

    // -- Internals ---------------------------------------------------------------------------

    /**
     * The launch check's client: one deadline ([totalMillis] from now) for every request made
     * through it. Each call goes out on a client whose time limits are what is left (connect and
     * read capped at 2 s, total = the rest), so a stat followed by a GET can never add up to
     * more than the one budget, and a call after the deadline fails at once without any I/O.
     */
    private class BudgetedDav(
        private val base: WebDavApi,
        totalMillis: Long,
        private val nanoClock: () -> Long,
    ) : WebDavApi {
        private val total = totalMillis
        private val deadline = nanoClock() + totalMillis * 1_000_000L

        fun leftMillis(): Long = (deadline - nanoClock()) / 1_000_000L

        private fun <T> within(block: (WebDavApi) -> DavResult<T>): DavResult<T> {
            val left = leftMillis()
            if (left <= 0L) return DavFailure.Network("the ${total / 1000} s cloud check ran out of time")
            val step = minOf(left, total).toInt()
            return block(base.withTimeouts(DavTimeouts(step, step, left)))
        }

        override fun options() = within { it.options() }
        override fun propfind(path: String, depth: Int) = within { it.propfind(path, depth) }
        override fun stat(path: String) = within { it.stat(path) }
        override fun head(path: String) = within { it.head(path) }
        override fun get(path: String, maxBytes: Int) = within { it.get(path, maxBytes) }
        override fun put(path: String, bytes: ByteArray, condition: PutCondition) =
            within { it.put(path, bytes, condition) }
        override fun mkcol(path: String) = within { it.mkcol(path) }
        override fun mkdirs(path: String) = within { it.mkdirs(path) }
        override fun copy(from: String, to: String, overwrite: Boolean) =
            within { it.copy(from, to, overwrite) }
        override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
    }

    /** [fallback]: the save folder has no such file (or an empty or cut-off one); this is slot.'s private working copy. */
    private class LocalCopy(val bytes: ByteArray, val sha: String, val mtime: Long, val fallback: Boolean = false)

    private sealed class LocalRead {
        class Present(val copy: LocalCopy) : LocalRead()
        object Absent : LocalRead()
        object TooBig : LocalRead()
        class Unreadable(val message: String) : LocalRead()
    }

    private sealed class RemoteLookup {
        class Found(val entry: DavEntry) : RemoteLookup()
        object Absent : RemoteLookup()
        class Failed(val failure: DavFailure) : RemoteLookup()
    }

    /** One file's state and decision. [remoteFile] is set when it was already downloaded. */
    private class KeyPlan(
        val key: SaveKey,
        val local: LocalCopy?,
        val remote: DavEntry?,
        val remoteFile: DavFile?,
        val remoteSha: String?,
        val action: FileAction,
        val reason: ConflictReason = ConflictReason.NEVER_SYNCED,
        val notes: Set<ConflictReason> = emptySet(),
        val stateAhead: Side? = null,
    ) {
        fun with(action: FileAction, stateAhead: Side? = null) = KeyPlan(
            key, local, remote, remoteFile, remoteSha, action,
            if (stateAhead == null) reason else ConflictReason.STATE_AHEAD, notes, stateAhead,
        )
    }

    /** [held]: ST4, nothing of the game moves before the launch question is answered. */
    private class GamePlan(
        val game: LibraryGame,
        val location: SaveLocation,
        val keys: List<KeyPlan>,
        val held: Boolean = false,
    )

    private class Pulled(val bytes: ByteArray, val etag: String?, val mtime: Long)

    private sealed class PushResult {
        object Ok : PushResult()
        object Raced : PushResult()
        class Failed(val message: String, val failure: DavFailure? = null) : PushResult()
    }

    /**
     * One sync run: its client, its report and a per-run cache of local folder listings. [snapshot]: a game is
     * loaded but asleep ([pushSnapshot]).
     */
    private class Run(client: WebDavApi, val forLaunch: Boolean, val snapshot: Boolean = false) {
        val report = SyncReport()

        /** For the timing line; only [runAll] writes one. */
        val timer = PassTimer()
        val dav: WebDavApi = TimedDav(client, timer)
        var cores = 0
        var left = 0
        var complete = false

        /** For the first-sync flag: core folders gone through to the end, and whether any was not. */
        var coresHandled = 0
        var coresFailed = 0
        var gameStarted by report::gameStarted
        var games = 0

        /** A confirmed first sync is over unless it was stopped, or failed, before one core folder was handled. */
        fun endsFirstSync(): Boolean =
            games > 0 && (coresHandled > 0 || (report.stopped == null && !gameStarted && coresFailed == 0))

        private val listings = IdentityHashMap<SaveStore, HashMap<String, Map<String, SaveStore.Entry>>>()

        fun localEntries(location: SaveLocation): Map<String, SaveStore.Entry> =
            listings.getOrPut(location.store) { HashMap() }.getOrPut(location.coreDir) {
                location.store.list(location.coreDir).associateBy { it.name }
            }

        fun invalidateLocal() = listings.clear()

        fun error(message: String, failure: DavFailure? = null) {
            // The request cut off by a cancel or the time cap is not a server problem: counted (so the game
            // is not marked in sync and no base is written) but not listed.
            if (CancelScope.stopped() == null) {
                report.errors.add(message)
                if (failure != null && (failure.transient || failure is DavFailure.PreconditionFailed)) report.retrying.add(message)
                if (report.failure == null) report.failure = failure
            }
            report.problems++
        }
    }

    private fun tryLock(waitMs: Long): Boolean = try {
        lock.tryLock(waitMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun device(): String = CloudLayout.safeDevice(
        try {
            deviceName()
        } catch (e: Exception) {
            ""
        },
    )

    private fun remoteMatchesBase(entry: DavEntry, base: SaveIndexEntry): Boolean {
        val baseSha = base.cloudBaseSha ?: return false
        if (base.cloudEtag != null && entry.etag == base.cloudEtag) return true
        return CloudLayout.shaFromEtag(entry.etag) == baseSha
    }

    private fun statLookup(client: WebDavApi, key: SaveKey): RemoteLookup =
        when (val r = client.stat(CloudLayout.file(key))) {
            is DavOk -> {
                if (!r.value.isDir) noteKnown(key, present = r.value.size != 0L)
                RemoteLookup.Found(r.value)
            }
            is DavFailure.NotFound -> {
                noteKnown(key, present = false)
                RemoteLookup.Absent
            }
            is DavFailure -> RemoteLookup.Failed(r)
        }

    /** A game's save files say whether it "has a cloud save", its clock does not. It has none when none of them is there. */
    private fun noteKnown(key: SaveKey, present: Boolean) {
        seenThere[key] = present
        val mains = SaveKinds.mainExts(key.core)
        if (key.ext !in mains) return
        synchronized(retireLock) {
            if (retired) return
            if (present) known.add(key.core, key.stem)
            else if (mains.all { seenThere[key.withExt(it)] == false }) known.remove(key.core, key.stem)
        }
    }

    /** The files (not collections) directly in `slot-saves/<core>/`, by name; a missing folder is empty. */
    private fun listCore(client: WebDavApi, core: String): DavResult<Map<String, DavEntry>> {
        val dir = CloudLayout.coreDir(core)
        return when (val r = client.propfind(dir, 1)) {
            is DavOk -> DavOk(r.value.filter { !it.isDir && it.path != dir }.associateBy { it.name })
            is DavFailure.NotFound -> DavOk(emptyMap<String, DavEntry>())
            is DavFailure -> r
        }
    }

    /** Games that can be synced, one per (core, save stem). */
    private fun syncableGames(library: LibraryIndex): List<LibraryGame> =
        library.games.filter { CloudLayout.syncable(it.primaryKey) }.distinctBy { it.core to it.saveStem }

    /**
     * The folder's file is only the beginning of slot.'s own copy: its writing was cut off (a power cut, a kill). Not when
     * a sync, an eject or a restore put exactly this there: a real save can be a shorter one.
     */
    private fun cutOff(location: SaveLocation, key: SaveKey, folder: ByteArray): Boolean {
        val own = File(location.privateDir, key.fileName)
        if (location.kind == SaveLocationKind.PRIVATE_ONLY || own.length() <= folder.size || own.length() > SaveKinds.MAX_SAVE) return false
        val entry = index.get(key)
        val sha = sha256Hex(folder)
        return sha != entry?.cloudBaseSha && sha != entry?.mirrorSha && FolderCopies.cutOff(folder, own.readBytes())
    }

    /**
     * Reads this device's copy of [key]: the location's file, else (none, an empty one or one that was cut off) the
     * private working copy.
     */
    private fun readLocal(location: SaveLocation, key: SaveKey, run: Run): LocalRead {
        try {
            val entry = run.localEntries(location)[key.fileName]
            if (entry != null && !entry.isDir && entry.size > 0) {
                if (entry.size > SaveKinds.MAX_SAVE) return LocalRead.TooBig
                val bytes = run.timer.time(PassTimer.Kind.READ) { location.store.read(location.path(key)) }
                if (bytes != null && bytes.isNotEmpty() && !cutOff(location, key, bytes)) {
                    return LocalRead.Present(LocalCopy(bytes, sha256Hex(bytes), entry.mtime))
                }
            }
            val file = File(location.privateDir, key.fileName)
            if (file.isFile && file.length() > 0) {
                // A loaded game's working copy is not a finished save: only what was written to the folder is sent.
                if (run.snapshot) return LocalRead.Unreadable("not in the save folder yet")
                if (file.length() > SaveKinds.MAX_SAVE) return LocalRead.TooBig
                val bytes = file.readBytes()
                if (bytes.size > SaveKinds.MAX_SAVE) return LocalRead.TooBig
                if (bytes.isNotEmpty()) return LocalRead.Present(
                    LocalCopy(bytes, sha256Hex(bytes), file.lastModified(), fallback = location.kind != SaveLocationKind.PRIVATE_ONLY),
                )
            }
            return LocalRead.Absent
        } catch (e: IOException) {
            return LocalRead.Unreadable(e.message ?: "read failed")
        } catch (e: IllegalArgumentException) {
            return LocalRead.Unreadable("unsafe path")
        }
    }

    /**
     * H1: [local] is not the synced save and may well be an older one. A download writes the save folder only; the
     * private working copy follows at the game's next launch. So a private copy that stands in for a missing file, or
     * that was copied into a newly chosen folder, can be from before the last download, and must not go up by itself.
     * Not when slot. knows that it was played here and is its latest: the unsent mark, and the mirror (which follows
     * every download, eject and restore).
     *
     * M1: nor is a file "changed here" when it is in another folder than the synced one was ([otherFolder]): with saves
     * "with the ROMs" the first folder with the game counts, and another one can have an older save from before.
     */
    private fun oldCopy(location: SaveLocation, key: SaveKey, local: LocalCopy): Boolean {
        val entry = index.get(key) ?: return false
        val base = entry.cloudBaseSha ?: return false
        if (local.sha == base) return false
        val unsent = marks.isUnsent(key.core, key.stem)
        val latest = unsent && entry.mirrorSha == local.sha
        if (otherFolder(location, entry)) return !latest
        if (location.kind == SaveLocationKind.PRIVATE_ONLY) return false
        if (local.fallback) return !latest
        if (unsent || entry.mirrorSha != base) return false
        val own = File(location.privateDir, key.fileName)
        return try {
            own.isFile && own.length() == local.bytes.size.toLong() && own.readBytes().contentEquals(local.bytes)
        } catch (e: IOException) {
            true // not known: ask
        }
    }

    /**
     * Whether [location] is another folder than the one that held the base of [entry]. Of a base of 3.2.0 the folder can
     * be unknown: only "with the ROMs" the update itself can have moved it.
     */
    private fun otherFolder(location: SaveLocation, entry: SaveIndexEntry): Boolean = when (val was = entry.cloudRoot) {
        null -> false
        SaveIndex.UNKNOWN_ROOT -> location.kind == SaveLocationKind.WITH_ROMS
        else -> location.root.isNotEmpty() && was != location.root
    }

    /**
     * True when a launch is queued or a game runs, for a sync that is not that launch's own check. Asked before every
     * job for [localIo]: such a job would queue behind the launch, whose check in turn waits for this sync's lock, so
     * the launch would lose its whole lock wait and start unchecked.
     */
    private fun launchWaits(run: Run): Boolean {
        if (run.forLaunch || run.snapshot || !isPlaying()) return false
        run.gameStarted = true
        return true
    }

    /**
     * Reads both sides of every file of [game] (or only the extensions in [only]) and decides. [guardStates]: with
     * the question of ST4; not for a forecast (the first-sync plan) and not once it was answered. [answered]: the player
     * chose this side for the .srm.
     */
    private fun planGame(
        game: LibraryGame,
        run: Run,
        remoteOf: (SaveKey) -> RemoteLookup,
        only: Set<String>? = null,
        guardStates: Boolean = true,
        answered: Side? = null,
    ): GamePlan? {
        if (launchWaits(run)) {
            run.error("${game.title}: a game is running")
            return null
        }
        val location = localIo.call {
            try {
                locator.location(game)
            } catch (e: Exception) {
                null
            }
        }
        if (location == null) {
            // H1: never "nothing to do": the save could not be looked at.
            run.error("${game.title}: its save folder can't be opened")
            return null
        }
        val stale = marks.isStale(game.core, game.saveStem)
        val fresh = marks.isFresh(game.core, game.saveStem)
        val skewed = clockSkewed()
        val plans = ArrayList<KeyPlan>()
        for (key in game.allKeys()) {
            if (only != null && key.ext !in only) continue
            if (!CloudLayout.syncable(key)) continue
            if (launchWaits(run)) {
                run.error("${game.title}: a game is running")
                return null
            }
            var old = false
            val seenHere = localIo.call {
                readLocal(location, key, run).also { old = it is LocalRead.Present && oldCopy(location, key, it.copy) }
            }
            val local: LocalCopy? = when (val read = seenHere) {
                is LocalRead.Present -> read.copy
                LocalRead.Absent -> null
                LocalRead.TooBig -> {
                    run.report.skipped.add("${key.path}: larger than 2 MiB on this device")
                    continue
                }
                is LocalRead.Unreadable -> {
                    run.error("${key.path}: ${read.message}")
                    continue
                }
            }
            val remote: DavEntry? = when (val r = remoteOf(key)) {
                is RemoteLookup.Found -> r.entry
                RemoteLookup.Absent -> null
                is RemoteLookup.Failed -> {
                    run.error("${key.path}: ${r.failure}", r.failure)
                    continue
                }
            }
            if (remote?.isDir != true) seenThere[key] = remote != null && remote.size != 0L // a listing's answer too
            if (remote != null && remote.isDir) {
                run.report.skipped.add("${key.path}: is a folder on the server")
                continue
            }
            if (remote != null && remote.size > SaveKinds.MAX_SAVE) {
                run.report.skipped.add("${key.path}: larger than 2 MiB on the server")
                continue
            }
            val base = index.get(key)
            val baseSha = base?.cloudBaseSha
            var present: DavEntry? = remote?.takeIf { it.size != 0L }
            var remoteFile: DavFile? = null
            var remoteSha: String? = null
            if (present != null && local != null) {
                remoteSha = if (baseSha != null && present.etag != null && present.etag == base?.cloudEtag) {
                    baseSha
                } else {
                    CloudLayout.shaFromEtag(present.etag)
                }
                if (remoteSha == null) {
                    when (val g = run.dav.get(CloudLayout.file(key), SaveKinds.MAX_SAVE)) {
                        is DavOk -> {
                            if (etagMismatch(g.value)) {
                                run.error("${key.path}: the server's copy does not match its checksum (ETag); left alone")
                                continue
                            }
                            remoteFile = g.value
                            if (g.value.bytes.isEmpty()) present = null else remoteSha = sha256Hex(g.value.bytes)
                        }
                        is DavFailure.TooLarge -> {
                            run.report.skipped.add("${key.path}: larger than 2 MiB on the server")
                            continue
                        }
                        is DavFailure -> {
                            run.error("${key.path}: $g", g)
                            continue
                        }
                    }
                }
            }
            var action = CloudDecide.decide(
                localSha = local?.sha,
                remotePresent = present != null,
                remoteSha = remoteSha,
                baseSha = baseSha,
                localMtime = local?.mtime ?: 0L,
                remoteMtime = present?.mtime ?: 0L,
                launchedUnchecked = stale || manualMode(),
                clockSkewed = skewed,
            )
            val skipRecord = action == FileAction.RECORD_BASE && base != null &&
                base.cloudBaseSha == local?.sha && base.cloudEtag != null && base.cloudEtag == remote?.etag
            // In sync in this folder: a change to the file here is one made here from now on.
            if (skipRecord && local?.fallback == false) index.noteRoot(key, local.sha, location.root)
            if (skipRecord && fresh && isWholeSave(key)) {
                // Already in sync (this device holds exactly the synced save): nothing to hold back.
                synchronized(retireLock) { if (!retired) marks.clearFresh(game.core, game.saveStem) }
            }
            // 3.0.20: every reason that applies, the most important first (see REASON_ORDER).
            val reasons = LinkedHashSet<ConflictReason>()
            if (action == FileAction.ASK) {
                val seen = seenAtLaunch[key]
                reasons.add(
                    when {
                        baseSha == null -> ConflictReason.NEVER_SYNCED
                        seen != null && present?.etag != null && present.etag != seen -> ConflictReason.CONCURRENT
                        stale -> ConflictReason.UNCHECKED
                        manualMode() -> ConflictReason.MANUAL_MODE
                        skewed -> ConflictReason.CLOCK_SKEW
                        else -> ConflictReason.CHANGED_BOTH
                    },
                )
            }
            // A (FRESH_START): what this device would upload may be a fresh start; never by itself.
            if (fresh && (action in PUSHING || action == FileAction.ASK) &&
                (action != FileAction.PUSH_NEW || baseSha != null)
            ) {
                reasons.add(ConflictReason.FRESH_START)
            }
            if (old && (action in PUSHING || action == FileAction.ASK)) reasons.add(ConflictReason.OLD_COPY)
            // G1 (shrink), C (size), B (blank): a replace (either way) is checked against both copies.
            // The sizes must be known: a listing without a size is completed by one GET (capped like any save).
            if (local != null && present != null && action in REPLACING) {
                var remoteSize = remoteFile?.bytes?.size?.toLong() ?: present.size
                val pushing = action == FileAction.PUSH || action == FileAction.LOCAL_WINS
                val localBlank = BlankGuard.looksBlank(local.bytes)
                // S1/D1: a pull of any save file is downloaded HERE (download() reuses it), so its blank/size question is
                // raised by the plan itself and a re-plan in resolve() sees the same ASK (never a Stale loop).
                val pullingMain = !pushing // D1: every pull that replaces a file here (the .srm and the core's extras)
                if (remoteSize < 0L || remoteFile == null && ((pushing && localBlank) || pullingMain)) {
                    when (val g = run.dav.get(CloudLayout.file(key), SaveKinds.MAX_SAVE)) {
                        is DavOk -> {
                            if (etagMismatch(g.value)) {
                                run.error("${key.path}: the server's copy does not match its checksum (ETag); left alone")
                                continue
                            }
                            remoteFile = g.value
                            remoteSize = g.value.bytes.size.toLong()
                        }
                        is DavFailure.TooLarge -> {
                            run.report.skipped.add("${key.path}: larger than 2 MiB on the server")
                            continue
                        }
                        is DavFailure -> {
                            run.error("${key.path}: $g", g)
                            continue
                        }
                    }
                }
                val localSize = local.bytes.size.toLong()
                val oldSize = if (pushing) remoteSize else localSize
                val newSize = if (pushing) localSize else remoteSize
                if (ShrinkGuard.shrinks(oldSize, newSize)) reasons.add(ConflictReason.SHRINKS)
                if (key.ext == SaveKinds.PRIMARY_EXT && SizeGuard.changes(oldSize, newSize)) reasons.add(ConflictReason.SIZE_CHANGED)
                val rf = remoteFile
                if (rf != null) {
                    val blank = if (pushing) BlankGuard.blanks(rf.bytes, local.bytes) else BlankGuard.blanks(local.bytes, rf.bytes)
                    if (blank) reasons.add(ConflictReason.BLANK)
                }
                // (a pull whose bytes are not here yet is checked again right after its download, in execute)
            }
            var reason = ConflictReason.NEVER_SYNCED
            var notes: Set<ConflictReason> = emptySet()
            if (reasons.isNotEmpty()) {
                val ordered = reasons.sortedBy { REASON_ORDER.indexOf(it) }
                if (action != FileAction.ASK) {
                    log("cloud: ${key.path} $action held back: ${ordered.joinToString(", ")}")
                }
                action = FileAction.ASK
                reason = ordered.first()
                notes = ordered.drop(1).toSet()
            }
            plans.add(KeyPlan(key, local, remote, remoteFile, remoteSha, if (skipRecord) FileAction.NOTHING else action, reason, notes))
        }
        if (run.games == 0) index.flushRoots() // a run of many games does it once, at its end
        val plan = GamePlan(game, location, if (only == null || CLOCK_EXT in only) clockFollows(plans, answered) else plans)
        return if (guardStates) guardStates(plan, run) else plan
    }

    /**
     * C1: the clock (.rtc) goes the way of its save. Every session writes it anew, so it differs without any progress, and
     * a question about it alone would tell the player nothing. It is uploaded with an uploaded .srm, downloaded with a
     * downloaded one, and waits for the answer when that has a question. With the same save on both sides, a clock that
     * changed on both is this device's (the cloud's goes to `_versions`); one from a folder the saves moved to is the
     * cloud's. Without a save on either side it is left alone.
     */
    private fun clockFollows(plans: List<KeyPlan>, answered: Side?): List<KeyPlan> {
        val clock = plans.firstOrNull { it.key.ext == CLOCK_EXT } ?: return plans
        val save = plans.firstOrNull { it.key.ext == SaveKinds.PRIMARY_EXT }
        val here = clock.local != null
        val there = clock.remote != null && clock.remote.size != 0L
        // Nothing to move: not there, or the same on both sides.
        val up = when {
            !here -> FileAction.NOTHING
            clock.action == FileAction.RECORD_BASE || (there && clock.action == FileAction.NOTHING) -> clock.action
            else -> if (there) FileAction.PUSH else FileAction.PUSH_NEW
        }
        val down = when {
            !there -> FileAction.NOTHING
            clock.action == FileAction.RECORD_BASE || (here && clock.action == FileAction.NOTHING) -> clock.action
            else -> if (here) FileAction.PULL else FileAction.PULL_NEW
        }
        val action = when {
            save == null || (save.local == null && (save.remote == null || save.remote.size == 0L)) -> FileAction.NOTHING
            answered != null -> if (answered == Side.CLOUD) down else up
            save.action == FileAction.ASK -> FileAction.NOTHING
            save.action in PUSHING -> up
            save.action in PULLING -> down
            clock.action != FileAction.ASK -> clock.action
            clock.reason == ConflictReason.OLD_COPY -> down
            else -> up
        }
        return if (action == clock.action) plans else plans.map { if (it === clock) it.with(action) else it }
    }

    /**
     * ST4: a save and the state made with it are one thing. A save that changed on one side only still asks when the
     * other side was played on from a save state since the last sync, for it would replace the save that state goes
     * with. One question for the game: the first such file asks, and its other one-sided changes (the .rtc too) wait
     * for that answer ([resolve]). With no save here there is nothing to compare: the game is held for the launch.
     * The server's side unknown: as without this rule (the state engine keeps the cloud's state before replacing it),
     * unless this very question is open: a failed look is no answer to it.
     * This device's side unknown: an error, and nothing is replaced. Null when a game was launched.
     */
    private fun guardStates(plan: GamePlan, run: Run): GamePlan? {
        val game = plan.game
        val paired = plan.keys.filter { it.key.ext in StatePairing.exts(game.core) }
        val pulls = paired.filter { it.action in PULLING }
        val pushes = if (run.forLaunch) emptyList() else paired.filter { it.action in PUSHING } // a launch uploads nothing
        if (pulls.isEmpty() && pushes.isEmpty()) return plan
        if (launchWaits(run)) {
            run.error("${game.title}: a game is running")
            return null
        }
        val sides = try {
            stateSides(game, pushes.isNotEmpty())
        } catch (e: Exception) {
            log("cloud: ${game.title}: the save states could not be compared: ${e.javaClass.simpleName}")
            StateSides(localAhead = null, cloudAhead = null)
        }
        fun waiting(asks: KeyPlan?, side: Side?, held: Boolean = false) = GamePlan(
            game, plan.location,
            plan.keys.map { if (it === asks) it.with(FileAction.ASK, side) else if (it.action in MOVING) it.with(FileAction.NOTHING) else it },
            held,
        )
        if (pulls.isNotEmpty() && sides.localAhead == null) {
            run.error("${game.title}: this device's save state could not be read; its save is not replaced")
            return waiting(null, null)
        }
        if (pulls.isNotEmpty() && sides.localAhead == true) {
            val asks = pulls.firstOrNull { it.local != null }
            log("cloud: ${game.title}: not replaced here, it was played on from a save state")
            return if (asks != null) waiting(asks, Side.DEVICE) else waiting(null, null, held = true)
        }
        val cloudAhead = sides.cloudAhead ?: pendingConflicts().any {
            it.stateAhead == Side.CLOUD && it.key.core == game.core && it.key.stem == game.saveStem
        }
        if (pushes.isNotEmpty() && cloudAhead) {
            log("cloud: ${game.title}: not uploaded, another device played on from a save state")
            return waiting(pushes.first(), Side.CLOUD)
        }
        return plan
    }

    private fun syncOneGame(
        game: LibraryGame,
        run: Run,
        client: WebDavApi,
        prefetched: Map<SaveKey, DavEntry> = emptyMap(),
    ) {
        val before = run.report.problems
        val exits = exits(game)
        val plan = planGame(game, run, { k ->
            prefetched[k]?.let { RemoteLookup.Found(it) } ?: statLookup(client, k)
        }) ?: return
        execute(plan, run, attempt = 0)
        afterGame(game, run, before, exits)
    }

    private fun exits(game: LibraryGame): Int = exitCount[gameId(game)] ?: 0

    /** A game synced with no error, conflict or give-up is in sync: its launch mark is cleared. */
    private fun afterGame(game: LibraryGame, run: Run, problemsBefore: Int, exitsBefore: Int) {
        if (run.forLaunch) return
        if (run.report.problems == problemsBefore) {
            marks.clearStale(game.core, game.saveStem)
            if (!isWholeSave(game.primaryKey)) marks.clearFresh(game.core, game.saveStem) // several save files: all agree now
            clearUnsent(game, exitsBefore)
            // A question that no longer applies (the sides agree again) is closed: it would hold the state for good.
            for (key in game.allKeys()) forget(key)
        }
        // D: the session this launch began is over once the game was synced (or asked about).
        for (key in game.allKeys()) seenAtLaunch.remove(key)
    }

    private fun execute(plan: GamePlan, run: Run, attempt: Int) {
        val game = plan.game
        val pulls = LinkedHashMap<String, Pulled>()
        val raced = ArrayList<SaveKey>()
        var held = false
        var cut = false
        if (plan.held) {
            run.report.held.add(game)
            run.report.skipped.add("${game.title}: kept for the launch question (this device was played on from a save state)")
            run.report.problems++
        }
        for (k in plan.keys) {
            if (retired) {
                run.report.skipped.add("${k.key.path}: the server account changed; sync stopped")
                run.report.problems++
                break
            }
            when (k.action) {
                FileAction.NOTHING -> {}
                FileAction.RECORD_BASE -> {
                    recordBase(k.key, k.local!!.sha, k.remote?.etag, plan.location.root)
                    run.report.recorded.add(k.key)
                }
                FileAction.PUSH_NEW, FileAction.PUSH, FileAction.LOCAL_WINS -> {
                    if (run.forLaunch) continue // uploads wait for the game's exit
                    if (upload(game, k, run, plan.location.root)) raced.add(k.key)
                }
                FileAction.PULL_NEW, FileAction.PULL, FileAction.REMOTE_WINS -> {
                    val problems = run.report.problems
                    val file = download(k, run)
                    if (file == null) {
                        if (run.report.problems > problems) cut = true
                        continue
                    }
                    val here = k.local
                    if (here != null && k.action != FileAction.PULL_NEW) {
                        // G1 / B / C on the bytes downloaded now (the listing may be old, and a
                        // pull's blankness is only known once its bytes are here): ask instead.
                        val oldSize = here.bytes.size.toLong()
                        val newSize = file.bytes.size.toLong()
                        val found = ArrayList<ConflictReason>()
                        if (BlankGuard.blanks(here.bytes, file.bytes)) found.add(ConflictReason.BLANK)
                        if (ShrinkGuard.shrinks(oldSize, newSize)) found.add(ConflictReason.SHRINKS)
                        if (k.key.ext == SaveKinds.PRIMARY_EXT && SizeGuard.changes(oldSize, newSize)) found.add(ConflictReason.SIZE_CHANGED)
                        if (found.isNotEmpty()) {
                            log("cloud: ${k.key.path} ${k.action} held back after the download: ${found.joinToString(", ")}")
                            ask(conflictOf(game, k, found.first(), newSize, file.bytes, found.drop(1).toSet()), run)
                            continue
                        }
                    }
                    if (k.action == FileAction.REMOTE_WINS) {
                        val kept = keepReplaced(plan.location, k.key, k.local!!.bytes, run)
                        if (kept == null) {
                            run.error("${k.key.path}: could not keep this device's copy in _replaced; not downloaded")
                            continue
                        }
                        run.report.notices.add(
                            "${game.title}: the cloud save replaced this device's; " +
                                "this device's copy is kept in $kept",
                        )
                    }
                    if (k.action == FileAction.PULL_NEW && k.key.ext != CLOCK_EXT && mirrorHolds(k.key, file.bytes)) {
                        held = true
                    }
                    pulls[k.key.ext] = file
                }
                FileAction.ASK -> ask(conflictOf(game, k, k.reason), run)
            }
        }
        if (held) {
            // Nothing of this game is installed (its other files belong to the held save), and nothing is marked.
            pulls.clear()
            run.report.held.add(game)
            run.report.skipped.add("${game.title}: kept for the launch question (slot.'s own copy differs from the cloud's)")
            run.report.problems++
        }
        val planned = plan.keys.count { it.action == FileAction.PULL_NEW || it.action == FileAction.PULL || it.action == FileAction.REMOTE_WINS }
        if (!held && pulls.isNotEmpty() && (cut || (pulls.size < planned && CancelScope.stopped() != null))) {
            // A stop or a failure cut the downloads of this game short (the .srm without its .rtc, say): install none of it,
            // so the game is never left with half of a pair; the next run downloads it all.
            run.report.problems++
        } else if (pulls.isNotEmpty()) pull(plan, pulls, run)
        if (raced.isNotEmpty()) {
            if (attempt == 0) {
                // The cloud copy changed between the look and the upload: look again, once.
                val again = planGame(game, run, { statLookup(run.dav, it) }, only = raced.flatMap {
                    if (it.ext == CLOCK_EXT) listOf(it.ext, SaveKinds.PRIMARY_EXT) else listOf(it.ext)
                }.toSet())
                if (again != null) execute(again, run, attempt = 1)
            } else {
                for (key in raced) {
                    run.report.skipped.add("${key.path}: changed on the server during the sync; left for the next sync")
                    run.report.problems++
                }
            }
        }
    }

    /** Uploads one file and reports it. True when the server's copy changed since the plan: nothing was written. */
    private fun upload(game: LibraryGame, k: KeyPlan, run: Run, root: String): Boolean {
        if (k.action == FileAction.PUSH_NEW && k.remote == null) {
            // The listing may be minutes old: look once more right before creating.
            when (val again = statLookup(run.dav, k.key)) {
                RemoteLookup.Absent -> {}
                is RemoteLookup.Found -> {
                    if (!again.entry.isDir) return true // appeared meanwhile
                    run.report.skipped.add("${k.key.path}: is a folder on the server")
                    return false
                }
                is RemoteLookup.Failed -> {
                    run.error("${k.key.path}: ${again.failure}", again.failure)
                    return false
                }
            }
        }
        when (val r = push(k.key, k.local!!, k.remote, run.dav, versionsDone = false, root = root)) {
            PushResult.Ok -> {
                run.report.pushed.add(k.key)
                log("cloud: uploaded ${k.key.fileName}")
                run.report.touched.add(game)
                if (k.action == FileAction.LOCAL_WINS) {
                    run.report.notices.add(
                        "${game.title}: this device's save replaced the cloud's; " +
                            "the cloud's copy is kept in ${CloudLayout.versionsDir(k.key)}",
                    )
                }
                pushNotice(game, k, k.local)?.let { run.report.notices.add(it) }
            }
            PushResult.Raced -> return true
            is PushResult.Failed -> run.error("${k.key.path}: ${r.message}", r.failure)
        }
        return false
    }

    /**
     * The mirror is slot.'s latest copy of a save. When it is neither what was last synced nor what the cloud holds,
     * it was never uploaded, and downloading into the empty save location would replace it (a restore feeds the
     * mirror).
     */
    private fun mirrorHolds(key: SaveKey, cloud: ByteArray): Boolean {
        val entry = index.get(key) ?: return false
        val mirror = entry.mirrorSha ?: return false
        return mirror != entry.cloudBaseSha && mirror != sha256Hex(cloud)
    }

    /**
     * The question for [k] (this device's copy present; the cloud's too, except for a
     * FRESH_START upload of a file the cloud lacks). [remoteSize] / [remoteBytes] override what
     * the listing said (a download made since).
     */
    private fun conflictOf(
        game: LibraryGame,
        k: KeyPlan,
        reason: ConflictReason,
        remoteSize: Long? = null,
        remoteBytes: ByteArray? = null,
        notes: Set<ConflictReason> = k.notes,
    ): CloudConflict {
        val local = k.local!!
        val remote = k.remote?.takeIf { it.size != 0L } // an empty file is "no copy"
        val bytes = remoteBytes ?: k.remoteFile?.bytes
        val size = remoteSize ?: bytes?.size?.toLong() ?: remote?.size ?: 0L
        return CloudConflict(
            game, k.key, local.sha, local.bytes.size.toLong(), local.mtime,
            remote?.etag, k.remoteSha, size, remote?.mtime ?: 0L, reason,
            remoteMissing = remote == null,
            localBlank = BlankGuard.looksBlank(local.bytes),
            remoteBlank = bytes?.let { BlankGuard.looksBlank(it) },
            notes = notes - reason,
            stateAhead = k.stateAhead,
        )
    }

    /**
     * F: the line for the uploading device when an upload changed the cloud copy's size or
     * blankness (null when it did not, or the old copy's size is unknown).
     */
    private fun pushNotice(game: LibraryGame, k: KeyPlan, local: LocalCopy): String? {
        val remote = k.remote ?: return null
        val oldBytes = k.remoteFile?.bytes
        val oldSize = oldBytes?.size?.toLong() ?: remote.size
        val newSize = local.bytes.size.toLong()
        val parts = ArrayList<String>()
        if (oldSize >= 0L && oldSize != newSize) parts.add("its size changed from ${oldSize} to $newSize bytes")
        if (oldBytes != null) {
            val was = BlankGuard.looksBlank(oldBytes)
            val now = BlankGuard.looksBlank(local.bytes)
            if (!was && now) parts.add("it now looks blank") else if (was && !now) parts.add("it no longer looks blank")
        }
        if (parts.isEmpty()) return null
        return "${game.title} (${k.key.ext}): uploaded, and the cloud copy changed: ${parts.joinToString(", ")}. " +
            "The old one is kept in ${CloudLayout.versionsDir(k.key)}."
    }

    /** F: a `"sha256-<hex>"` ETag that names other bytes than [f]'s (a damaged or mixed-up transfer). */
    private fun etagMismatch(f: DavFile): Boolean =
        CloudLayout.shaFromEtag(f.etag)?.let { it != sha256Hex(f.bytes) } ?: false

    private fun ask(conflict: CloudConflict, run: Run) {
        synchronized(pending) { pending[conflict.key] = conflict }
        run.report.conflicts.add(conflict)
        run.report.problems++
    }

    /** [root]: the folder that has this content here; null when that can't be told. */
    private fun recordBase(key: SaveKey, sha: String, etag: String?, root: String?) {
        val now = clock()
        // Under the retire lock: once retire() has returned no base is written for the old server.
        synchronized(retireLock) {
            if (retired) return
            index.update(key) { it.copy(cloudBaseSha = sha, cloudEtag = etag, cloudSyncedAt = now, cloudRoot = root?.ifEmpty { null }) }
            // A (FRESH_START): both sides now hold the same main save: nothing left to hold back.
            if (isWholeSave(key)) marks.clearFresh(key.core, key.stem)
        }
    }

    /**
     * The remote bytes of [k] (already downloaded, or a GET now); null after recording why not.
     * F: when the ETag (the GET's, else the listing's) is `"sha256-<hex>"`, the bytes must hash
     * to it; a mismatch is an error and nothing is applied.
     */
    private fun download(k: KeyPlan, run: Run): Pulled? {
        fun checked(f: DavFile): Pulled? {
            val etag = f.etag ?: k.remote?.etag
            val want = CloudLayout.shaFromEtag(etag)
            if (want != null && want != sha256Hex(f.bytes)) {
                run.error("${k.key.path}: the download does not match the server's checksum (ETag); not applied")
                return null
            }
            return Pulled(f.bytes, etag, if (f.mtime > 0) f.mtime else k.remote?.mtime ?: 0L)
        }
        k.remoteFile?.let { f ->
            if (f.bytes.isNotEmpty()) return checked(f)
        }
        return when (val g = run.dav.get(CloudLayout.file(k.key), SaveKinds.MAX_SAVE)) {
            is DavOk -> {
                val f = g.value
                if (f.bytes.isEmpty()) {
                    null
                } else {
                    checked(f)
                }
            }
            is DavFailure.TooLarge -> {
                run.report.skipped.add("${k.key.path}: larger than 2 MiB on the server")
                null
            }
            is DavFailure -> {
                run.error("${k.key.path}: $g", g)
                null
            }
        }
    }

    /**
     * Writes downloaded files through SaveRestore: a "cloud" backup first (the restore's own
     * "restore" backup is then identical and skipped), the files, the adopt marker, restoreDone.
     * The primary (srm) always goes in the set; when it was not downloaded, this device's own
     * srm is written back unchanged. A core with extra save files may have no srm at all: they are the save then. A
     * clock alone, with no save to go with, is not written.
     * [chosen]: the player asked for these files. An srm here that is not the synced one is then left as it is, with
     * its own question, and only the files asked for are written.
     */
    private fun pull(plan: GamePlan, pulls: Map<String, Pulled>, run: Run, chosen: Boolean = false) {
        val game = plan.game
        val location = plan.location
        val primary = SaveKinds.PRIMARY_EXT
        val result: RestoreResult = if (launchWaits(run)) RestoreResult.Failed("a game is running") else localIo.call {
            if (retired) return@call RestoreResult.Failed("the server account changed")
            if (!run.forLaunch && isPlaying()) return@call RestoreResult.Failed("a game is running")
            // The downloads took time: never write over a save the plan did not see.
            if (changedSincePlan(plan, run)) return@call RestoreResult.Failed(CHANGED_MEANWHILE)
            val backup = try {
                backups.before(game, BackupReason.CLOUD)
            } catch (e: Exception) {
                BackupOutcome.Failed(e.message ?: "backup failed")
            }
            if (backup is BackupOutcome.Failed) {
                return@call RestoreResult.Failed("could not back up the current save first: ${backup.message}")
            }
            val files = LinkedHashMap<String, ByteArray>()
            if (primary !in pulls) {
                run.invalidateLocal()
                val current = readLocal(location, game.key(primary), run)
                if (current is LocalRead.Present) {
                    // H1: written to the folder, slot.'s older copy would pass for this device's save from then on.
                    if (oldCopy(location, game.key(primary), current.copy)) {
                        if (chosen) return@call restore.restoreExtras(game, pulls.mapValues { it.value.bytes })
                        return@call RestoreResult.Failed("${game.key(primary).fileName} here is not the synced one")
                    }
                    files[primary] = current.copy.bytes
                } else if (current != LocalRead.Absent || pulls.keys.none { it in SaveKinds.mainExts(game.core) }) {
                    return@call RestoreResult.Failed("no ${game.key(primary).fileName} to go with the download")
                }
            }
            for ((ext, p) in pulls) files[ext] = p.bytes
            val main = SaveKinds.mainExts(game.core).first { it in files }
            val candidate = Candidate(
                source = CloudSource.NAME,
                key = game.key(main),
                sha256 = sha256Hex(files.getValue(main)),
                mtime = pulls.values.maxOf { it.mtime },
                size = files.getValue(main).size.toLong(),
                ref = "",
                label = "cloud save",
            )
            restore.restore(game, candidate, FixedSource(files))
        }
        run.invalidateLocal()
        when (result) {
            is RestoreResult.Done -> {
                for ((ext, p) in pulls) {
                    val key = game.key(ext)
                    if (key !in result.keys) continue
                    recordBase(key, sha256Hex(p.bytes), p.etag, location.root)
                    noteKnown(key, present = true)
                    run.report.pulled.add(key)
                    log("cloud: downloaded ${key.fileName}")
                    run.report.touched.add(game)
                }
                // A: the synced main save is on this device now: nothing left to hold back.
                if (result.keys.any { isWholeSave(it) && it.ext in pulls }) {
                    synchronized(retireLock) { if (!retired) marks.clearFresh(game.core, game.saveStem) }
                }
                // G2: a save that existed here was replaced (its "cloud" backup was taken above).
                val hadLocal = plan.keys.any { it.local != null && it.key.ext in pulls && it.key in result.keys }
                if (hadLocal && run.report.replaced.none { it.uri == game.uri }) run.report.replaced.add(game)
                result.warning?.let { run.report.notices.add("${game.title}: $it") }
            }
            is RestoreResult.Failed -> {
                // H1: a failed write into a folder without the file puts slot.'s own copy there ([SaveWrites]).
                val missing = plan.keys.any {
                    it.key.ext != CLOCK_EXT && (it.local == null || it.local.fallback) && index.get(it.key)?.cloudBaseSha != null &&
                        (it.key.ext == primary || it.key.ext in pulls)
                }
                if (missing) markFresh(game)
                run.error("${game.title}: download not applied: ${result.message}")
            }
        }
    }

    /** On [localIo]: true when a file of [plan] is not (still) what the plan read, or cannot be read. */
    private fun changedSincePlan(plan: GamePlan, run: Run): Boolean {
        run.invalidateLocal()
        return plan.keys.any { k ->
            val seen = k.local
            when (val now = readLocal(plan.location, k.key, run)) {
                is LocalRead.Present -> seen == null || now.copy.sha != seen.sha
                LocalRead.Absent -> seen != null
                LocalRead.TooBig -> true
                is LocalRead.Unreadable -> true
            }
        }
    }

    /** [key] is all there is of its game's save (but for a clock): with it in sync, the save is. */
    private fun isWholeSave(key: SaveKey) = key.ext == SaveKinds.PRIMARY_EXT && SaveKinds.mainExts(key.core).size == 1

    /** Hands fixed bytes to SaveRestore. */
    private class FixedSource(private val files: Map<String, ByteArray>) : SaveSource {
        override val name: String = CloudSource.NAME
        override fun latest(key: SaveKey): Candidate? = null
        override fun fetch(candidate: Candidate): Map<String, ByteArray> = files
    }

    /**
     * Uploads [local] for [key]. A non-empty remote is first COPYed into `_versions/` (unless
     * [versionsDone]) and then replaced only If-Match its etag; a new file is created only if it
     * still does not exist. 412 -> [PushResult.Raced]; the caller re-plans.
     */
    private fun push(key: SaveKey, local: LocalCopy, remote: DavEntry?, client: WebDavApi, versionsDone: Boolean, root: String): PushResult {
        if (retired) return PushResult.Failed("the server account changed; not uploaded")
        val path = CloudLayout.file(key)
        val condition: PutCondition = if (remote == null) {
            PutCondition.CreateOnly
        } else {
            val etag = remote.etag ?: return PushResult.Failed("the server sent no ETag; not replaced")
            if (ensureProbe(client) == PreconditionProbe.IGNORED) {
                return PushResult.Failed(
                    "this server ignores conditional uploads, so it never replaces a cloud copy " +
                        "(tools/save-server/save_server.py does)",
                )
            }
            PutCondition.IfMatch(etag)
        }
        // Whatever is on the server right now goes to _versions first, a new file included: the
        // listing can be stale and a server that ignores If-None-Match would overwrite silently.
        // (An empty remote has nothing worth keeping; a missing one answers 404 = nothing to copy.)
        if (!versionsDone && !(remote != null && remote.size == 0L)) {
            copyToVersions(key, client)?.let {
                return PushResult.Failed("could not keep the old cloud copy in _versions; not replaced", it)
            }
        }
        var r = client.put(path, local.bytes, condition)
        if (r is DavFailure.Conflict) {
            client.mkdirs(CloudLayout.coreDir(key.core))
            r = client.put(path, local.bytes, condition)
        }
        return when (r) {
            is DavOk -> {
                val etag = r.value.etag ?: client.stat(path).valueOrNull()?.etag
                // G3: the base is recorded only once the server's copy is known to be this one.
                when (val v = verify(path, local, etag, client)) {
                    is Verified.Ok -> {
                        recordBase(key, local.sha, v.etag, root)
                        noteKnown(key, present = true)
                        PushResult.Ok
                    }
                    is Verified.Bad -> {
                        // The server may now hold a copy that is not this device's: the next sync
                        // must ASK (UNCHECKED), never let newest-wins pull that copy back here.
                        synchronized(retireLock) { if (!retired) marks.markStale(key.core, key.stem) }
                        PushResult.Failed("uploaded, but ${v.why}; not recorded as synced, nothing removed", v.failure)
                    }
                }
            }
            is DavFailure.PreconditionFailed -> PushResult.Raced
            is DavFailure -> PushResult.Failed(r.toString(), r)
        }
    }

    private sealed class Verified {
        class Ok(val etag: String?) : Verified()
        class Bad(val why: String, val failure: DavFailure? = null) : Verified()
    }

    /**
     * G3: after a successful PUT, is the server's file this device's [local] copy? A
     * `"sha256-<hex>"` ETag (save_server.py) answers without another request; an opaque or
     * missing one (rclone, other servers) means one GET of the file (capped at 2 MiB like every
     * save) and a byte compare. Its ETag (when sent) becomes the base's.
     */
    private fun verify(path: String, local: LocalCopy, etag: String?, client: WebDavApi): Verified {
        when (UploadCheck.byEtag(local.sha, etag)) {
            true -> return Verified.Ok(etag)
            false -> return Verified.Bad("the server reports other content for it (ETag)")
            null -> {}
        }
        return when (val g = client.get(path, SaveKinds.MAX_SAVE)) {
            is DavOk -> if (g.value.bytes.contentEquals(local.bytes)) {
                Verified.Ok(g.value.etag ?: etag)
            } else {
                log("cloud: verify of $path failed: ${g.value.bytes.size} bytes on the server, ${local.bytes.size} here")
                Verified.Bad("the server's copy differs from this device's (${g.value.bytes.size} bytes, not ${local.bytes.size})")
            }
            is DavFailure -> Verified.Bad("it could not be read back to check it ($g)", g)
        }
    }

    /** COPY (Overwrite: F) the current remote file of [key] into `_versions/`. Null when kept or gone, else why not. */
    private fun copyToVersions(key: SaveKey, client: WebDavApi): DavFailure? {
        val from = CloudLayout.file(key)
        val now = clock()
        val device = device()
        var step = 0
        var tries = 0
        while (tries++ < MAX_NAME_TRIES) {
            val to = CloudLayout.version(key, now + step * 1000L, device)
            when (val r = client.copy(from, to, overwrite = false)) {
                is DavOk -> return null
                is DavFailure.PreconditionFailed -> step++ // a version with that name exists: next second
                is DavFailure.Conflict -> client.mkdirs(CloudLayout.versionsDir(key)) // folder missing: make it, retry
                is DavFailure.NotFound -> return null // nothing there to keep (a new file); an If-Match PUT then fails
                is DavFailure -> {
                    log("cloud: could not copy $from to _versions: $r")
                    return r
                }
            }
        }
        return DavFailure.PreconditionFailed("no free name in _versions")
    }

    /** PUT (create only) [bytes] as a new `_versions/` entry of [key]. */
    private fun uploadVersion(key: SaveKey, bytes: ByteArray, client: WebDavApi): Boolean {
        client.mkdirs(CloudLayout.versionsDir(key))
        val now = clock()
        val device = device()
        for (step in 0 until MAX_NAME_TRIES) {
            val to = CloudLayout.version(key, now + step * 1000L, device)
            when (client.put(to, bytes, PutCondition.CreateOnly)) {
                is DavOk -> return true
                is DavFailure.PreconditionFailed -> continue
                is DavFailure -> return false
            }
        }
        return false
    }

    /**
     * Keeps this device's [bytes] of [key] in `<save root>/_replaced/<Core>/<stem>.<ts>.<ext>`
     * (the app files fallback for a game without a save folder). Never overwrites. Returns the
     * path written, or null.
     */
    private fun keepReplaced(location: SaveLocation, key: SaveKey, bytes: ByteArray, run: Run): String? =
        if (launchWaits(run)) null else localIo.call {
            if (!run.forLaunch && isPlaying()) return@call null
            val store = if (location.kind == SaveLocationKind.PRIVATE_ONLY) replacedFallback else location.store
            val now = clock()
            for (step in 0 until MAX_NAME_TRIES) {
                val path = CloudLayout.replaced(key, now + step * 1000L)
                val written = try {
                    store.write(path, bytes, createOnly = true)
                } catch (e: IOException) {
                    return@call null
                } catch (e: IllegalArgumentException) {
                    return@call null
                }
                if (written) return@call path
            }
            null
        }

    /** `_devices/<device>.json`: informational, failures ignored. */
    private fun writeDeviceFile(report: SyncReport) {
        try {
            val device = device()
            val json = JSONObject()
                .put("device", device)
                .put("lastSyncMs", clock())
                .put("uploaded", report.pushed.size)
                .put("downloaded", report.pulled.size)
                .put("conflicts", report.conflicts.size)
                .toString()
                .toByteArray(Charsets.UTF_8)
            val path = CloudLayout.deviceFile(device)
            if (dav.put(path, json, PutCondition.Unconditional) is DavFailure.Conflict) {
                dav.mkdirs(CloudLayout.devicesDir())
                dav.put(path, json, PutCondition.Unconditional)
            }
        } catch (e: Exception) {
            // informational only
        }
    }

    /**
     * Every library game against one listing per core folder. [changedOnly] ([syncChanged]): no listing of the
     * root (a missing core folder lists as empty), and a game nothing points at is not looked at.
     */
    private fun runAll(library: LibraryIndex, run: Run, changedOnly: Boolean = false): SyncOutcome {
        val began = run.timer.mark()
        return try {
            lookAtAll(library, run, changedOnly)
        } finally {
            index.flushRoots()
            timing(SyncTiming.saves(!changedOnly, run.games, run.cores, run.timer.since(began), run.complete, run.left, run.timer))
        }
    }

    private fun lookAtAll(library: LibraryIndex, run: Run, changedOnly: Boolean): SyncOutcome {
        val remoteCores: Set<String>? = if (changedOnly) {
            null // not asked
        } else when (val r = run.dav.propfind(CloudLayout.ROOT, 1)) {
            is DavOk -> r.value.filter { it.isDir && it.path != CloudLayout.ROOT }.map { it.name }.toSet()
            is DavFailure.NotFound -> emptySet<String>()
            is DavFailure -> return SyncOutcome.Unreachable(r)
        }
        var listed = false
        var clockChecked = false
        val groups = syncableGames(library).groupBy { it.core }
        var remaining = groups.values.sumOf { it.size }
        run.games = remaining
        run.cores = groups.size
        for ((core, games) in groups) {
            CancelScope.stopped()?.let { return stopRun(run, it, remaining) }
            val listing: Map<String, DavEntry> = if (remoteCores == null || core in remoteCores) {
                when (val l = listCore(run.dav, core)) {
                    is DavOk -> l.value
                    is DavFailure -> {
                        // With no root listing, the first request tells whether the server is there at all.
                        if (changedOnly && !listed && serverGone(l)) {
                            run.left = remaining
                            return SyncOutcome.Unreachable(l)
                        }
                        run.error("$core: $l", l)
                        CancelScope.stopped()?.let { return stopRun(run, it, remaining) } // H4: cut off, not failed
                        run.coresFailed++
                        remaining -= games.size
                        continue
                    }
                }
            } else {
                emptyMap()
            }
            listed = true
            updateFlags(core, listing)
            val stems = games.map { it.saveStem }.toSet()
            run.report.remoteWithoutGame += listing.keys.count { name ->
                val parsed = SaveKinds.parseName(name)
                parsed != null && parsed.stem !in stems
            }
            for (game in games) {
                CancelScope.stopped()?.let { return stopRun(run, it, remaining) }
                remaining--
                if (isPlaying()) {
                    run.left = remaining + 1
                    run.gameStarted = true
                    run.error("a game started; the sync stopped")
                    return SyncOutcome.Done(run.report)
                }
                if (paused(game)) {
                    run.report.paused.add(game.title) // G5: skipped, nothing touched
                    continue
                }
                if (changedOnly) {
                    if (!needsLook(game, listing)) continue
                    if (!clockChecked) {
                        clockChecked = true
                        checkClock(run.dav) // G4: before the first decision of this run
                        run.report.clockSkewMs = clockSkewMs
                    }
                }
                val exits = exits(game)
                val before = run.report.problems
                val plan = planGame(game, run, { key ->
                    listing[key.fileName]?.let { RemoteLookup.Found(it) } ?: RemoteLookup.Absent
                })
                if (plan != null) {
                    execute(plan, run, attempt = 0)
                    afterGame(game, run, before, exits)
                }
                if (run.gameStarted) { // this game is not done: nor is its core
                    run.left = remaining + 1
                    return SyncOutcome.Done(run.report)
                }
                // H4: the stop may have cut this game's own request, and it may be the last one.
                if (run.report.problems > before) CancelScope.stopped()?.let { return stopRun(run, it, remaining + 1) }
            }
            run.coresHandled++
        }
        // H4: every game had its turn, but what follows (the states) has not: no run that went through.
        CancelScope.stopped()?.let { return stopRun(run, it, 0) }
        run.complete = true
        return SyncOutcome.Done(run.report)
    }

    private fun serverGone(failure: DavFailure): Boolean =
        failure is DavFailure.Network || failure is DavFailure.Tls || failure is DavFailure.Unauthorized

    /** Whether a light run has a reason to read [game]'s local files. */
    private fun needsLook(game: LibraryGame, listing: Map<String, DavEntry>): Boolean {
        if (marks.isUnsent(game.core, game.saveStem)) return true
        return game.allKeys().any { key ->
            val entry = listing[key.fileName] ?: return@any false
            val base = index.get(key)
            if (base?.cloudBaseSha == null) entry.size != 0L else !remoteMatchesBase(entry, base)
        }
    }

    /** H4: a run of one game whose request was cut off is not finished ([Run.error] lists no error for it). */
    private fun noteCut(run: Run) {
        if (run.report.problems > 0) CancelScope.stopped()?.let { stopRun(run, it, 1) }
    }

    /** The run was cancelled or hit its time cap: stop between games, report what is left (nothing half done). */
    private fun stopRun(run: Run, reason: CancelToken.Reason, remaining: Int): SyncOutcome {
        run.report.stopped = reason
        run.report.left = remaining
        run.left = remaining
        run.report.timeoutMs = CancelScope.current()?.timeoutMs ?: 0L
        return SyncOutcome.Done(run.report)
    }

    /** The first-sync plan: what [runAll] would do, without doing it. Null when a game started: a part is no plan. */
    private fun buildPlan(library: LibraryIndex): DavResult<FirstSyncPlan>? {
        val run = Run(dav, forLaunch = false)
        val remoteCores = when (val r = dav.propfind(CloudLayout.ROOT, 1)) {
            is DavOk -> r.value.filter { it.isDir && it.path != CloudLayout.ROOT }.map { it.name }
                .filter { !it.startsWith("_") }.toSet()
            is DavFailure.NotFound -> emptySet<String>()
            is DavFailure -> return r
        }
        val restoreList = ArrayList<PlannedFile>()
        val upload = ArrayList<PlannedFile>()
        val same = ArrayList<PlannedFile>()
        val conflicts = ArrayList<CloudConflict>()
        val orphans = ArrayList<String>()
        val pausedGames = ArrayList<String>()
        val byCore = syncableGames(library).groupBy { it.core }
        for ((core, games) in byCore) {
            val listing: Map<String, DavEntry> = if (core in remoteCores) {
                when (val l = listCore(dav, core)) {
                    is DavOk -> l.value
                    is DavFailure -> return l
                }
            } else {
                emptyMap()
            }
            updateFlags(core, listing)
            val stems = games.map { it.saveStem }.toSet()
            for (name in listing.keys) {
                val parsed = SaveKinds.parseName(name)
                if (parsed != null && parsed.stem !in stems) orphans.add("$core/$name")
            }
            for (game in games) {
                if (paused(game)) {
                    pausedGames.add(game.title)
                    continue
                }
                val plan = planGame(game, run, { key ->
                    listing[key.fileName]?.let { RemoteLookup.Found(it) } ?: RemoteLookup.Absent
                }, guardStates = false)
                if (run.gameStarted) return null
                if (plan == null) continue
                for (k in plan.keys) {
                    val item = PlannedFile(game, k.key)
                    when (k.action) {
                        FileAction.PULL_NEW, FileAction.PULL, FileAction.REMOTE_WINS -> restoreList.add(item)
                        FileAction.PUSH_NEW, FileAction.PUSH, FileAction.LOCAL_WINS -> upload.add(item)
                        FileAction.RECORD_BASE -> same.add(item)
                        FileAction.ASK -> conflicts.add(conflictOf(game, k, k.reason))
                        FileAction.NOTHING -> {}
                    }
                }
            }
        }
        for (core in remoteCores) {
            if (core in byCore.keys) continue
            val l = listCore(dav, core)
            if (l is DavOk) {
                for (name in l.value.keys) if (SaveKinds.parseName(name) != null) orphans.add("$core/$name")
            }
        }
        return DavOk(FirstSyncPlan(restoreList, upload, same, conflicts, orphans, paused = pausedGames))
    }

    companion object {
        /** How long an exit push or a resolve waits for a running sync. */
        const val EXIT_LOCK_WAIT_MS = 30_000L

        /** How long the launch check waits for a running sync before giving up ("not checked"). */
        const val LAUNCH_LOCK_WAIT_MS = 300L

        /** The whole launch check: one deadline for every request and the lock wait. */
        const val LAUNCH_BUDGET_MS = 2_000L

        private const val MAX_NAME_TRIES = 10

        private const val CHANGED_MEANWHILE = "this device's save changed meanwhile"

        /** Actions that replace an existing save on one side (the shrink guard looks at these). */
        private val REPLACING = setOf(FileAction.PUSH, FileAction.LOCAL_WINS, FileAction.PULL, FileAction.REMOTE_WINS)

        private val PULLING = setOf(FileAction.PULL, FileAction.PULL_NEW, FileAction.REMOTE_WINS)

        /** What [pushSnapshot] may find; anything else is left for the eject. */
        private val SNAPSHOT = setOf(FileAction.NOTHING, FileAction.RECORD_BASE, FileAction.PUSH, FileAction.PUSH_NEW)

        /** Uploads: held back while the game carries the FRESH_START mark (3.0.20 A). */
        private val PUSHING = setOf(FileAction.PUSH, FileAction.PUSH_NEW, FileAction.LOCAL_WINS)

        private val MOVING = PULLING + PUSHING

        /** The real-time clock beside a save. */
        private const val CLOCK_EXT = "rtc"

        /**
         * 3.0.20: when several reasons apply, the question names the first of this list and adds
         * the others as notes. The content guards and the fresh start explain the most.
         */
        val REASON_ORDER: List<ConflictReason> = listOf(
            ConflictReason.OLD_COPY,
            ConflictReason.FRESH_START,
            ConflictReason.BLANK,
            ConflictReason.SHRINKS,
            ConflictReason.SIZE_CHANGED,
            ConflictReason.STATE_AHEAD,
            ConflictReason.CONCURRENT,
            ConflictReason.UNCHECKED,
            ConflictReason.MANUAL_MODE,
            ConflictReason.CLOCK_SKEW,
            ConflictReason.NEVER_SYNCED,
            ConflictReason.CHANGED_BOTH,
        )
    }
}

/**
 * The cloud push on game exit, as a [SaveEvents] listener. Never blocks the caller (gameLoader):
 * the sync runs through [runAsync] (the network executor), and every error is swallowed.
 */
internal class CloudEvents(
    private val sync: CloudSync,
    private val enabled: () -> Boolean,
    private val runAsync: (() -> Unit) -> Unit,
    /** The status bar's cloud icon (null: not tracked). */
    private val status: CloudStatusMachine? = null,
    /** G5: the game's cloud sync is paused (checked again when the queued push runs). */
    private val paused: (LibraryGame) -> Boolean = { false },
    /**
     * The game as it is NOW (its current save stem): a Clean Up between the eject and this queued push may have
     * renamed it, and a push under the old hashed stem would upload the wrong name. Null = gone.
     */
    private val resolve: (LibraryGame) -> LibraryGame? = { it },
    /** Sync mode MANUAL: nothing is pushed, but the game is remembered as not sent ([CloudSync.noteUnsent]). */
    private val manual: () -> Boolean = { false },
    /**
     * How each queued push ended, called once for each on the thread it ran on. Null: it did not run (the mode
     * changed, a pause, the game is gone, the queue is closed); the game then keeps its unsent mark. One that threw
     * is a failure, not null.
     */
    private val onPushEnded: (LibraryGame, SyncOutcome?) -> Unit = { _, _ -> },
) : SaveEvents {
    override fun gameExited(queuedGame: LibraryGame) {
        if (!try { enabled() } catch (e: Exception) { false }) {
            if (try { manual() } catch (e: Exception) { false }) sync.noteUnsent(queuedGame)
            return
        }
        // 3.0.20 (E): the eject state of this game waits until this save push has run.
        sync.exitPushQueued(queuedGame)
        try {
            runAsync {
                var game = queuedGame
                var outcome: SyncOutcome? = null
                try {
                    game = resolve(queuedGame) ?: return@runAsync
                    // The push may wait behind other work: a switch to MANUAL or OFF, or a pause,
                    // made since it was queued cancels it (SYNC NOW does not go through here).
                    if (!enabled() || paused(game)) return@runAsync
                    // Renamed since: the mark goes on the name a later run looks for.
                    if (game.primaryKey != queuedGame.primaryKey) sync.moveUnsent(queuedGame, game)
                    outcome = if (status == null) sync.syncGame(game)
                    else status.tracked({ sync.pendingConflicts().size }) { sync.syncGame(game) }
                } catch (e: Exception) {
                    // Never into the eject path, but it is a failure (M3): the game is still unsent and is tried again.
                    outcome = SyncOutcome.Unreachable(DavFailure.Protocol(0, e.javaClass.simpleName))
                } finally {
                    sync.exitPushFinished(queuedGame)
                    ended(game, outcome)
                }
            }
        } catch (e: Exception) {
            // the executor refused the task (shutting down): nothing to do
            sync.exitPushFinished(queuedGame)
            ended(queuedGame, null)
        }
    }

    private fun ended(game: LibraryGame, outcome: SyncOutcome?) {
        try {
            onPushEnded(game, outcome)
        } catch (e: Exception) {
            // the glue's bookkeeping never reaches the eject path
        }
    }
}
