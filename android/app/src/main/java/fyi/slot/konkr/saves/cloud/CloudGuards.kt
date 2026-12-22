package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.BackupInfo
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.BackupSource
import fyi.slot.konkr.saves.BackupsApi
import fyi.slot.konkr.saves.Candidate
import fyi.slot.konkr.saves.CurrentSave
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.RestoreResult
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.SaveLocator
import fyi.slot.konkr.saves.SaveRestore
import fyi.slot.konkr.saves.SaveSource
import fyi.slot.konkr.saves.sha256Hex
import java.io.IOException
import kotlin.math.abs

/*
 * Cloud Saves safeguards (3.0.18, G1-G6, approved by Andrew 2026-12-13). Pure Kotlin/JDK, no
 * Android types; every rule here is a small function with named thresholds so the tests pin it.
 *
 *  G1 [ShrinkGuard]   a sync that would replace a save by a much smaller one asks instead.
 *  G2 [PreviousSave]  RESTORE PREVIOUS: the newest "cloud" backup (taken before every cloud
 *                     download) goes back, through the normal restore (which backs up first).
 *  G3 [UploadCheck]   after an upload the server's copy is compared with this device's.
 *  G4 [ClockCheck]    the device clock against the server's Date header; over 2 minutes apart,
 *                     newest-wins never decides.
 *  G5 (pause)         lives in CloudPrefs (storage) and the engines (skips).
 *  G6 [StorageCheck]  RFC 4331 quota (or a listing sum) against named limits.
 *
 * 3.0.20 (stage 1 safety, after the 3.0.19 robustness review):
 *  B  [BlankGuard]    a copy that is (almost) one byte value never replaces one that is not.
 *  C  [SizeGuard]     any size change of the main save on a replace asks.
 *  ST4 [StateSides]   a save does not replace one that was played on from a save state.
 *  G  [LaunchBudget]  the launch check's time budget (OPTIONS > LAUNCH CHECK BUDGET).
 */

// ---------------------------------------------------------------------------------------------
// G1: shrink guard
// ---------------------------------------------------------------------------------------------

internal object ShrinkGuard {
    /** The ratio rule only applies to an old save of at least this size (1 KiB). */
    const val MIN_OLD_BYTES = 1024L

    /** The new save is "much smaller" below this percentage of the old one. */
    const val MIN_PERCENT = 50L

    /** A save under this many bytes replacing one of at least this size is always suspicious. */
    const val TINY_BYTES = 16L

    /**
     * Save states (compressed, their size moves with the game's RAM contents): only the "tiny"
     * rule, with a higher floor, since no core writes a valid state under 1 KiB.
     */
    const val STATE_TINY_BYTES = 1024L

    /**
     * True when replacing a save of [oldSize] bytes by one of [newSize] bytes must be asked
     * about. Unknown sizes (< 0) and zero (no save: never replaced, only copied across) are
     * never "shrinking".
     */
    fun shrinks(oldSize: Long, newSize: Long): Boolean {
        if (oldSize <= 0L || newSize <= 0L) return false
        if (oldSize >= MIN_OLD_BYTES && newSize * 100L < oldSize * MIN_PERCENT) return true
        return newSize < TINY_BYTES && oldSize >= TINY_BYTES
    }

    /** The save states' rule: a state under [STATE_TINY_BYTES] never replaces a bigger one. */
    fun stateShrinks(oldSize: Long, newSize: Long): Boolean =
        oldSize > 0L && newSize > 0L && newSize < STATE_TINY_BYTES && oldSize >= STATE_TINY_BYTES
}

// ---------------------------------------------------------------------------------------------
// 3.0.20 B: blank guard
// ---------------------------------------------------------------------------------------------

internal object BlankGuard {
    /** A copy "looks blank" when at least this percentage of its bytes are one value (0x00, 0xFF, ...). */
    const val SAME_BYTE_PERCENT = 98L

    /**
     * Shorter copies are never called blank: a save of a few bytes says nothing (the shrink
     * guard's "tiny" rule and the size guard cover those).
     */
    const val MIN_BYTES = 16

    /** True when [bytes] is at least [MIN_BYTES] long and >= [SAME_BYTE_PERCENT]% one byte value. */
    fun looksBlank(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_BYTES) return false
        val counts = IntArray(256)
        var top = 0
        for (b in bytes) {
            val c = ++counts[b.toInt() and 0xff]
            if (c > top) top = c
        }
        return top.toLong() * 100L >= bytes.size.toLong() * SAME_BYTE_PERCENT
    }

    /**
     * True when replacing [old] by [new] must be asked: the new copy looks blank and the old one
     * does not (a fresh or wiped save would otherwise overwrite real progress).
     */
    fun blanks(old: ByteArray, new: ByteArray): Boolean = looksBlank(new) && !looksBlank(old)
}

// ---------------------------------------------------------------------------------------------
// 3.0.20 C: size guard
// ---------------------------------------------------------------------------------------------

internal object SizeGuard {
    /** The rule applies once the old copy has at least this many bytes (smaller ones: G1's tiny rule). */
    const val MIN_OLD_BYTES = 16L

    /**
     * True when a replace of the MAIN save (.srm) of [oldSize] bytes by one of [newSize] bytes
     * must be asked: a core writes its save at one fixed size, so any change means another core,
     * another game revision, or a damaged file. Unknown sizes (< 0) never trigger it.
     */
    fun changes(oldSize: Long, newSize: Long): Boolean =
        oldSize >= MIN_OLD_BYTES && newSize >= 0L && newSize != oldSize
}

// ---------------------------------------------------------------------------------------------
// ST4: a save and its state are one thing
// ---------------------------------------------------------------------------------------------

/**
 * Who was played on from a save state since the last sync ([ConflictReason.STATE_AHEAD]).
 *
 * @property localAhead the eject state here goes with the save here and is not the last synced one. Null: it could
 *   not be read; no save is then replaced on this device.
 * @property cloudAhead the server's eject state is not the last synced one. Null: not known (not asked, or the server
 *   did not say); the save goes on as if it were not.
 */
internal data class StateSides(val localAhead: Boolean?, val cloudAhead: Boolean?) {
    companion object {
        val NEITHER = StateSides(localAhead = false, cloudAhead = false)
    }
}

// ---------------------------------------------------------------------------------------------
// 3.0.20 G: launch check budget
// ---------------------------------------------------------------------------------------------

/**
 * 5d: what one game launch has spent of its LAUNCH CHECK BUDGET, over all its checks, so that a dead
 * server holds the launch for one budget and not one per check. Only time spent on the server counts:
 * a check calls `stop` when it turns to the player. One thread (the game loader).
 */
internal class LaunchMeter(private val nano: () -> Long = System::nanoTime) {
    var spentMs = 0L
        private set

    fun leftMs(budgetMs: Long): Long = (budgetMs - spentMs).coerceAtLeast(0L)

    fun <T> charge(check: (stop: () -> Unit) -> T): T {
        val start = nano()
        var end: Long? = null
        try {
            return check { if (end == null) end = nano() }
        } finally {
            spentMs += ((end ?: nano()) - start).coerceAtLeast(0L) / 1_000_000L
        }
    }
}

internal object LaunchBudget {
    /** OPTIONS > LAUNCH CHECK BUDGET cycles these (ms). */
    val CHOICES: List<Long> = listOf(2_000L, 5_000L, 10_000L, 20_000L)
    /** 10 s since 3.0.21 (Andrew, 2026-12-14); 2 s before. A stored 2/5/10/20 s choice is kept. */
    const val DEFAULT: Long = 10_000L

    fun next(current: Long): Long {
        val i = CHOICES.indexOf(current)
        return CHOICES[(i + 1) % CHOICES.size]
    }

    /** A stored value, or [DEFAULT] for anything that is not one of [CHOICES]. */
    fun valid(ms: Long?): Long = ms?.takeIf { it in CHOICES } ?: DEFAULT

    fun text(ms: Long): String = "${ms / 1000} s"

    /**
     * How long the launch check waits for a running sync: half of the budget (1 s at the 2 s choice, 5 s at
     * the 10 s default), never more than what is left. Automatic syncs run often now, and the run stops
     * between games once a launch is queued, so this normally outlasts the one request in flight.
     */
    fun lockWaitMs(budgetMs: Long): Long = budgetMs * 50L / 100L

    /**
     * 5d: the limits of a request made with [leftMs] of the launch's budget. Never 0 (that would mean no
     * limit): a spent budget fails at once, which the launch treats like an unreachable server.
     */
    fun timeoutsLeft(leftMs: Long): DavTimeouts {
        val ms = leftMs.coerceIn(1L, CHOICES.last()).toInt()
        return DavTimeouts(connectMillis = ms, readMillis = ms, totalMillis = ms.toLong())
    }

    /** Time limits of one request inside the budget: connect and read capped at [budgetMs], total [budgetMs]. */
    fun timeouts(budgetMs: Long): DavTimeouts {
        val ms = valid(budgetMs).toInt()
        return DavTimeouts(connectMillis = ms, readMillis = ms, totalMillis = ms.toLong())
    }
}

// ---------------------------------------------------------------------------------------------
// G2: restore the previous save
// ---------------------------------------------------------------------------------------------

/**
 * RESTORE PREVIOUS: the save this device had before the last cloud download replaced it. Every
 * download (PULL, REMOTE_WINS, Keep cloud, the launch pull) takes a [BackupReason.CLOUD] backup
 * first, so the newest such backup is that copy (a REMOTE_WINS also keeps it in `_replaced/`;
 * the backup holds the same bytes). The restore goes through [SaveRestore], which backs up the
 * current save first, so this can be undone too. Nothing is deleted.
 */
internal object PreviousSave {
    sealed class Result {
        /** There is no "cloud" backup that differs from the current save. */
        object NoPrevious : Result()

        data class Done(val info: BackupInfo, val warning: String?) : Result()

        data class Failed(val message: String) : Result()
    }

    /**
     * The newest [BackupReason.CLOUD] backup (not the private-copy twin) with a main save that
     * differs from [currentSha] (the save the game has now), or null. [list] is newest first.
     */
    fun pick(list: List<BackupInfo>, currentSha: String?): BackupInfo? =
        list.asSequence()
            .filter { it.reason == BackupReason.CLOUD && !it.privateCopy }
            .firstOrNull { info ->
                val srm = info.files.firstOrNull { it.ext == SaveKinds.PRIMARY_EXT }
                srm != null && srm.sha256 != currentSha
            }

    /** The sha256 of the game's main save as it is now (folder first), or null. */
    fun currentSha(game: LibraryGame, locator: SaveLocator): String? = try {
        val location = locator.location(game)
        if (location == null) {
            null
        } else {
            CurrentSave.read(game, location, preferPrivate = false, only = setOf(SaveKinds.PRIMARY_EXT))[SaveKinds.PRIMARY_EXT]
                ?.let { sha256Hex(it) }
        }
    } catch (e: IOException) {
        null
    }

    /** What [restore] would put back for [game], without changing anything (for the question). */
    fun find(game: LibraryGame, backups: BackupsApi, locator: SaveLocator): BackupInfo? =
        pick(backups.list(game), currentSha(game, locator))

    /** The [Candidate] for [info] (a [BackupSource] reference, as the Save Backups menu builds it). */
    fun candidate(game: LibraryGame, info: BackupInfo, label: String): Candidate? {
        val srm = info.files.firstOrNull { it.ext == SaveKinds.PRIMARY_EXT } ?: return null
        return Candidate(
            source = BackupSource.NAME,
            key = game.primaryKey,
            sha256 = srm.sha256,
            mtime = info.createdMs,
            size = srm.size,
            ref = info.id.path,
            label = label,
        )
    }

    /**
     * Puts back [expected] (what the player confirmed; re-checked so a newer download in between
     * is not skipped silently) through [restore] with [source] (the app's BackupSource).
     * Call on the thread that owns save I/O, never while a game runs.
     */
    fun restore(
        game: LibraryGame,
        expected: BackupInfo,
        backups: BackupsApi,
        locator: SaveLocator,
        restore: SaveRestore,
        source: SaveSource,
    ): Result {
        val now = find(game, backups, locator) ?: return Result.NoPrevious
        if (now.id != expected.id) return Result.Failed("the saves changed meanwhile; open it again")
        val candidate = candidate(game, now, "save from before the cloud download")
            ?: return Result.NoPrevious
        return when (val r = restore.restore(game, candidate, source)) {
            is RestoreResult.Done -> Result.Done(now, r.warning)
            is RestoreResult.Failed -> Result.Failed(r.message)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// G3: verify after upload
// ---------------------------------------------------------------------------------------------

internal object UploadCheck {
    /**
     * What the ETag alone says about an upload of content [localSha]: true (the server's
     * `"sha256-<hex>"` ETag matches), false (it names another content), null (an opaque or
     * missing ETag: a GET must compare the bytes).
     */
    fun byEtag(localSha: String, etag: String?): Boolean? =
        CloudLayout.shaFromEtag(etag)?.let { it == localSha.lowercase() }

    /**
     * A save state upload, checked from one PROPFIND of the file (no download): the size must
     * be [localSize]; a `sha256-` ETag must name [localSha]; when the PUT returned an ETag
     * ([putEtag]) the file must still carry it. Returns null when it checks out, else why not.
     */
    fun stateProblem(localSha: String, localSize: Long, putEtag: String?, seen: DavEntry): String? {
        if (seen.isDir) return "the server shows a folder"
        if (seen.size >= 0L && seen.size != localSize) return "the server holds ${seen.size} bytes, not $localSize"
        if (putEtag != null && seen.etag != null && seen.etag != putEtag) return "the server's copy changed right after the upload"
        if (byEtag(localSha, seen.etag) == false) return "the server's copy has other content"
        return null
    }
}

// ---------------------------------------------------------------------------------------------
// G4: clock check
// ---------------------------------------------------------------------------------------------

internal object ClockCheck {
    /** Device and server clocks further apart than this (2 minutes) break newest-wins. */
    const val MAX_SKEW_MS = 120_000L

    /**
     * Server time minus device time, from the server's `Date` header ([serverDateMs], 0 = none)
     * and the device clock just before ([sentAtMs]) and after ([receivedAtMs]) the request: the
     * midpoint is the best guess of when the server stamped it. Null when there is no Date.
     */
    fun skewMs(serverDateMs: Long, sentAtMs: Long, receivedAtMs: Long): Long? {
        if (serverDateMs <= 0L) return null
        return serverDateMs - (sentAtMs + (receivedAtMs - sentAtMs) / 2)
    }

    fun skewed(skewMs: Long?): Boolean = skewMs != null && abs(skewMs) > MAX_SKEW_MS

    /** OPTIONS (it carries a Date like every answer) timed with [clock]. */
    fun measure(dav: WebDavApi, clock: () -> Long): DavResult<Long?> {
        val sent = clock()
        return when (val r = dav.options()) {
            is DavOk -> DavOk(skewMs(r.value.serverDateMs, sent, clock()))
            is DavFailure -> r
        }
    }

    /** "3 min" / "2 h" / "4 days": the size of the gap for the player. */
    fun gapText(skewMs: Long): String {
        val min = abs(skewMs) / 60_000L
        return when {
            min < 120L -> "$min min"
            min < 48L * 60L -> "${min / 60L} h"
            else -> "${min / (24L * 60L)} days"
        }
    }

    /** The warning for the status line and the sync report, or null when the clocks agree. */
    fun warning(skewMs: Long?): String? {
        if (skewMs == null || !skewed(skewMs)) return null
        val way = if (skewMs > 0L) "behind" else "ahead of"
        return "This device's clock is ${gapText(skewMs)} $way the server's: fix the date and time " +
            "(set it automatically). Until then a save changed on both sides always asks."
    }
}

// ---------------------------------------------------------------------------------------------
// G6: server size
// ---------------------------------------------------------------------------------------------

/**
 * How full the server is. [usedBytes] / [availableBytes] null = unknown. [fromListing]: the
 * server does not report RFC 4331 quota (rclone), so [usedBytes] is the sum of the file sizes
 * under `slot-saves/`; [partial]: that walk stopped at [StorageCheck.MAX_LIST_FOLDERS] folders
 * (a lower bound).
 */
internal data class StorageUse(
    val usedBytes: Long?,
    val availableBytes: Long?,
    val fromListing: Boolean = false,
    val partial: Boolean = false,
)

internal object StorageCheck {
    /** Warn when the server holds more than this (1 GiB). */
    const val USED_WARN_BYTES = 1L shl 30

    /** Warn when less than this is free (500 MiB). */
    const val AVAILABLE_MIN_BYTES = 500L shl 20

    /** Warn when less than this percentage of (used + available) is free. */
    const val AVAILABLE_MIN_PERCENT = 10L

    /** The listing fallback looks at no more folders than this. */
    const val MAX_LIST_FOLDERS = 400

    /** The warning text, or null when the numbers are fine or unknown. */
    fun warning(use: StorageUse?): String? {
        if (use == null) return null
        val used = use.usedBytes
        val free = use.availableBytes
        val reasons = ArrayList<String>()
        if (used != null && used > USED_WARN_BYTES) {
            reasons.add("it holds ${sizeText(used)}${if (use.fromListing && use.partial) " or more" else ""}")
        }
        if (free != null && free < AVAILABLE_MIN_BYTES) reasons.add("only ${sizeText(free)} is free")
        if (free != null && used != null && used + free > 0L && free * 100L < (used + free) * AVAILABLE_MIN_PERCENT &&
            free >= AVAILABLE_MIN_BYTES
        ) {
            reasons.add("less than $AVAILABLE_MIN_PERCENT% of its space is free")
        }
        if (reasons.isEmpty()) return null
        return "Save server: ${reasons.joinToString(", ")}. Prune old copies with " +
            "tools/save-server/prune_versions.py on the server (dry run first), or move its data folder to a bigger disk."
    }

    /** "1.2 GiB", "480 MiB", "12 KiB". */
    fun sizeText(bytes: Long): String = when {
        bytes >= (1L shl 30) -> String.format(java.util.Locale.US, "%.1f GiB", bytes / (1L shl 30).toDouble())
        bytes >= (1L shl 20) -> "${bytes shr 20} MiB"
        bytes >= 1024L -> "${bytes shr 10} KiB"
        else -> "$bytes B"
    }

    /**
     * The quota when the server reports it (save_server.py does), else the sum of the file sizes
     * under `slot-saves/` (depth-1 listings, at most [MAX_LIST_FOLDERS] folders). A failure of
     * the listing itself is returned as is.
     */
    fun measure(dav: WebDavApi): DavResult<StorageUse> {
        val q = dav.quota()
        if (q is DavOk && (q.value.usedBytes != null || q.value.availableBytes != null)) {
            return DavOk(StorageUse(q.value.usedBytes, q.value.availableBytes))
        }
        var total = 0L
        var folders = 0
        val queue = ArrayDeque<String>()
        queue.add(CloudLayout.ROOT)
        while (queue.isNotEmpty()) {
            if (folders >= MAX_LIST_FOLDERS) return DavOk(StorageUse(total, null, fromListing = true, partial = true))
            val dir = queue.removeFirst()
            folders++
            when (val r = dav.propfind(dir, 1)) {
                is DavOk -> for (e in r.value) {
                    if (e.path == dir) continue
                    if (e.isDir) queue.add(e.path) else if (e.size > 0L) total += e.size
                }
                is DavFailure.NotFound -> if (dir == CloudLayout.ROOT) return DavOk(StorageUse(0L, null, fromListing = true))
                is DavFailure -> if (dir == CloudLayout.ROOT) return r
            }
        }
        return DavOk(StorageUse(total, null, fromListing = true))
    }
}
