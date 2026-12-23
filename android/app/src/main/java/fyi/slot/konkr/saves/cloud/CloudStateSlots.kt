package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.AtomicText
import fyi.slot.konkr.saves.LibraryGame
import java.io.File
import java.io.IOException

/*
 * Cloud MANUAL save states (3.0.19): the Polaroids you take yourself (RetroArch's manual slots
 * ".state", ".state1" .. ".state9" in the states folder, each with its ".png" picture) go to the
 * save server too, next to the eject state of 3.0.18.
 *
 * Why not "slot number N on the server": the slot a Polaroid lands in is a per-device accident
 * (the first free one), so slot 3 here and slot 3 there are different states, and a "newer wins"
 * per slot number would throw one of them away. Instead every manual state is an IMMUTABLE
 * OBJECT named after its content:
 *
 *   slot-saves/_states/<Core>/<stem>.m-<first 24 hex of sha256>.state        the state file
 *   slot-saves/_states/<Core>/<stem>.m-<24 hex>.state.meta                    sidecar (StateMeta)
 *   slot-saves/_states/<Core>/<stem>.m-<24 hex>.state.png                     picture (best effort)
 *
 * Because an object never changes, there is nothing to conflict on: upload is create-only, a
 * second device that holds the same content just finds it there, and the client never
 * overwrites, deletes or moves anything (as before). Sync is a set union:
 *   - upload each local manual state the server does not have;
 *   - download each server one this device does not have and has never had;
 *   - uploads are limited only by the per-game size cap (every local state the server lacks goes
 *     up, newest first, so nothing outside the newest 10 is left unsent); downloads are limited to
 *     the NEWEST [ManualLimits.WANTED] of the union (the Polaroid ring keeps 10 per game, so older
 *     ones would be evicted at once);
 *   - a download is skipped ("waiting") while importing it would push a local Polaroid that the
 *     server does not have out of the ring ([ManualDecide.pullEvictsUnsent]);
 *   - a download is only taken when the sidecar names THIS ROM ([RomIdentity]) and this core, and
 *     the device clock is right (the "made" time orders the union; it is clamped to the server's
 *     time so a state from a device with a wrong clock can never claim to be the newest);
 *   - a state this device once had (uploaded, downloaded, or seen on both sides: the index's
 *     "known" list) and no longer has was deleted or evicted here on purpose: it is not
 *     downloaded again, which is also how deleting a Polaroid "sticks" without a server DELETE.
 *
 * A downloaded state is written into a manual slot file of the states folder; the launch import
 * that already exists for states RetroArch writes (RetroArchStorage.importManualStates) turns it
 * into a Polaroid at the next launch. Nothing here touches the save, the resume state, or a
 * running game.
 *
 * Pairing: unlike the eject state, a manual state is never resumed by itself; the player picks
 * it from the Polaroids, exactly as for a Polaroid taken on this device, so it is not gated on
 * the save it was taken with (the sidecar records that save for information only). Loading one
 * moves the game to that moment, and the next eject saves that moment's battery data: the save
 * server versions the save it replaces (RESTORE PREVIOUS), as for any other roll-back.
 */

/** Limits for manual states. */
internal object ManualLimits {
    /** Polaroids kept per game (slot-store RING_MAX) = manual states synced per game. */
    const val WANTED: Int = 10

    /** Everything the server holds for one game under `_states/` (the eject state, manual states, sidecars, pictures). */
    const val MAX_GAME_TOTAL_BYTES: Long = 64L * 1024 * 1024

    /** Room reserved for the sidecar and picture of a state not yet uploaded. */
    const val OVERHEAD_BYTES: Long = 256L * 1024

    /** Largest picture sent or taken. */
    const val MAX_THUMB_BYTES: Int = 512 * 1024

    /** Content hashes remembered per game ("known"). */
    const val KNOWN_PER_GAME: Int = 60
}

/** Server names of manual states. */
internal object ManualLayout {
    const val MARK = ".m-"
    const val EXT = "state"
    const val HEX = 24

    fun objectName(stem: String, sha: String): String = "$stem$MARK${sha.take(HEX)}.$EXT"

    fun path(core: String, stem: String, sha: String): String = "${StateLayout.coreDir(core)}/${objectName(stem, sha)}"

    fun metaPath(core: String, stem: String, sha: String): String = path(core, stem, sha) + StateLayout.META_SUFFIX

    fun thumbPath(core: String, stem: String, sha: String): String = path(core, stem, sha) + ".png"

    /** A game whose manual states can be synced: the same rule as the eject state, and a safe object name. */
    fun syncable(game: LibraryGame): Boolean =
        StateLayout.syncable(game) && WebDavClient.safeSegment(objectName(game.saveStem, "0".repeat(HEX)) + StateLayout.META_SUFFIX)

    /** The first [HEX] hex digits of the sha in [name] when it names a manual state of [stem]'s state file, else null. */
    fun shaPrefixOf(stem: String, name: String): String? {
        val head = stem + MARK
        val tail = ".$EXT"
        if (!name.startsWith(head) || !name.endsWith(tail) || name.length != head.length + HEX + tail.length) return null
        val hex = name.substring(head.length, head.length + HEX)
        return hex.takeIf { h -> h.all { it in '0'..'9' || it in 'a'..'f' } }
    }

    /** The game (save stem) whose manual state file [name] is, or null for anything else. */
    fun stemOf(name: String): String? {
        val stem = name.dropLast(MARK.length + HEX + 1 + EXT.length)
        return stem.takeIf { it.isNotEmpty() && shaPrefixOf(it, name) != null }
    }

    /** Is [name] any file of this game under `_states/` (the eject state, a manual state, a sidecar or a picture)? */
    fun belongsTo(stem: String, name: String): Boolean {
        val auto = StateLayout.fileName(stem)
        if (name == auto || name == auto + StateLayout.META_SUFFIX) return true
        // "<stem>.m-<24 hex>.state" plus ".meta" / ".png": exact shape, so "Zelda.m-x" games never count for "Zelda".
        val base = name.removeSuffix(StateLayout.META_SUFFIX).removeSuffix(".png")
        return shaPrefixOf(stem, base) != null
    }
}

/** One manual state as the planner sees it. [madeMs] 0 = unknown. */
internal data class ManualItem(val sha: String, val size: Long, val madeMs: Long)

/** What a manual sync of one game will do. */
internal data class ManualPlan(
    /** On this device, not on the server: upload (newest first). */
    val push: List<ManualItem>,
    /** On the server, not here, never had here: download (newest first). */
    val pull: List<ManualItem>,
    /** Not uploaded: the game's states on the server would pass [ManualLimits.MAX_GAME_TOTAL_BYTES]. */
    val overCap: List<ManualItem>,
    /** Seen on both sides: remember them as known (deleting one here later must not bring it back). */
    val both: List<ManualItem>,
    /** Server states older than the newest [ManualLimits.WANTED] of the union: left alone. */
    val tooOld: Int,
    /** Server states this device once had and no longer has: left alone (deleted or evicted here). */
    val forgotten: Int,
    /** Local or remote states over [StateLimits.MAX_STATE_BYTES]: left alone. */
    val tooBig: Int,
    /** Local states older than the newest [ManualLimits.WANTED] of the union: uploaded (when the cap allows) but never pulled elsewhere. */
    val outsideWindow: Int = 0,
)

internal object ManualDecide {
    /**
     * @param local the manual slot files here ([ManualItem.madeMs] = file time).
     * @param remote the server's manual states with a valid sidecar ([ManualItem.madeMs] = when made).
     * @param known contents this device has uploaded, downloaded or seen on both sides before.
     * @param serverBytes what the server already holds for this game under `_states/`.
     */
    fun plan(local: List<ManualItem>, remote: List<ManualItem>, known: Set<String>, serverBytes: Long): ManualPlan {
        val remoteBySha = remote.associateBy { it.sha }
        val localBySha = local.associateBy { it.sha }
        // The union, ordered newest first: a content's time is the server's when it has it.
        val all = LinkedHashMap<String, ManualItem>()
        for (l in local) all[l.sha] = remoteBySha[l.sha] ?: l
        for (r in remote) all.putIfAbsent(r.sha, r)
        val ordered = all.values.sortedWith(compareByDescending<ManualItem> { it.madeMs }.thenBy { it.sha })
        var tooBig = 0
        val usable = ordered.filter {
            if (it.size > StateLimits.MAX_STATE_BYTES) {
                tooBig++
                false
            } else {
                true
            }
        }
        val wanted = usable.take(ManualLimits.WANTED).map { it.sha }.toSet()
        val tooOld = remote.count { it.sha !in wanted && it.size <= StateLimits.MAX_STATE_BYTES }

        val push = ArrayList<ManualItem>()
        val overCap = ArrayList<ManualItem>()
        var bytes = serverBytes
        for (item in usable) {
            // Every local state the server lacks goes up, not only the newest window: otherwise an older
            // Polaroid that is later evicted from the ring would never have been saved anywhere.
            if (item.sha !in localBySha || item.sha in remoteBySha) continue
            val mine = localBySha.getValue(item.sha)
            if (bytes + mine.size + ManualLimits.OVERHEAD_BYTES > ManualLimits.MAX_GAME_TOTAL_BYTES) {
                overCap.add(mine)
            } else {
                push.add(mine)
                bytes += mine.size + ManualLimits.OVERHEAD_BYTES
            }
        }
        val pull = usable.filter { it.sha in wanted && it.sha in remoteBySha && it.sha !in localBySha && it.sha !in known }
        val forgotten = usable.count { it.sha in wanted && it.sha in remoteBySha && it.sha !in localBySha && it.sha in known }
        val both = usable.filter { it.sha in localBySha && it.sha in remoteBySha }.map { localBySha.getValue(it.sha) }
        val outside = usable.count { it.sha !in wanted && it.sha in localBySha }
        return ManualPlan(push, pull, overCap, both, tooOld, forgotten, tooBig, outside)
    }

    /**
     * True when putting [pullCount] more states into the device's Polaroid ring ([ManualLimits.WANTED]
     * per game) would evict a local state that the server does not hold: the oldest local states go
     * first. [onServer] = contents the server has now (a pushed state counts). What this device once saw there does
     * not count: the player removes old ones when the game's share is full. Evaluate AFTER the uploads of the same run.
     */
    fun pullEvictsUnsent(local: List<ManualItem>, pullCount: Int, onServer: Set<String>): Boolean {
        val evicted = local.size + pullCount - ManualLimits.WANTED
        if (evicted <= 0) return false
        val oldestFirst = local.sortedWith(compareBy<ManualItem> { it.madeMs }.thenBy { it.sha })
        return oldestFirst.take(evicted).any { it.sha !in onServer }
    }
}

/**
 * Which ROM a manual state belongs to: the same file name does not mean the same game (a hack, a
 * translation, another region, an in-place patch). The identity is a sha256 that is ["none"] when
 * unknown:
 *  - a cartridge ROM up to [FULL_LIMIT] (64 MiB): the FULL content, cached persistently by
 *    uri + size + modification time ([RomIdentityCache]), so an in-place patch gets a new identity
 *    and the file is only read again when it changed;
 *  - anything bigger (disc images: CHD, ISO, PBP): its size plus the first and last [SAMPLE] bytes and
 *    [MIDDLE_CHUNKS] chunks spread over the file (a CHD header carries the content hashes), same cache;
 *  - a descriptor (.cue, .m3u, .gdi) names other files (the data tracks) that cannot be reached from
 *    here: its identity is unknown (null), so such a game never pulls manual states.
 */
internal object RomIdentity {
    const val NONE = "none"
    const val SAMPLE = 256 * 1024
    const val FULL_LIMIT = 64L * 1024 * 1024
    const val MIDDLE_CHUNKS = 16
    const val MIDDLE_CHUNK_BYTES = 64 * 1024
    private const val FP_CHUNKS = 16
    private const val FP_CHUNK_BYTES = 4 * 1024

    private val DESCRIPTORS = setOf("cue", "m3u", "gdi")

    fun isDescriptor(ext: String) = ext.lowercase() in DESCRIPTORS

    /** The head/tail identity (kept for tests and CHD): sha256 of size + the first and last [SAMPLE] bytes. */
    fun of(size: Long, head: ByteArray, tail: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update("slot-rom 1|$size|".toByteArray(Charsets.UTF_8))
        md.update(head)
        md.update(tail)
        return hex(md.digest())
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /**
     * The identity of one ROM file, or null when it cannot be known (then the game never pulls manual states):
     * a descriptor, an unreadable or changing file, a run that was stopped while hashing (nothing is cached then),
     * and any image above [FULL_LIMIT] that is not a CHD (a sample cannot tell two same-size ISO/PBP patches apart;
     * a CHD carries content checksums in its header, which the sample includes). [open] streams the whole file,
     * [readAt] reads a chunk (clamped to the file). [mtime] 0 = unknown: the cache key is then the size plus a
     * fingerprint of the first and last 64 KiB, so the file is not hashed again on every sync.
     */
    fun identify(
        uri: String, ext: String, size: Long, mtime: Long, cache: RomIdentityCache?,
        open: () -> java.io.InputStream, readAt: (offset: Long, len: Int) -> ByteArray,
        cancelled: () -> Boolean = { CancelScope.stopped() != null },
    ): String? {
        if (isDescriptor(ext) || size <= 0L) return null
        val big = size > FULL_LIMIT
        if (big && !ext.equals("chd", ignoreCase = true)) return null
        val stamp = if (mtime > 0L) mtime else fingerprint(size, readAt)
        if (cancelled()) return null
        (if (mtime > 0L) cache?.get(uri, size, stamp) else cache?.sessionGet(uri, size, stamp))?.let { return it }
        val md = java.security.MessageDigest.getInstance("SHA-256")
        if (!big) {
            md.update("slot-rom 2|full|$size|".toByteArray(Charsets.UTF_8))
            open().use { input ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    if (cancelled()) return null
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    md.update(buf, 0, n)
                }
                if (total != size) return null // the file changed while it was read
            }
        } else {
            md.update("slot-rom 2|sampled|$size|".toByteArray(Charsets.UTF_8))
            md.update(readAt(0, minOf(size, SAMPLE.toLong()).toInt()))
            md.update(readAt(maxOf(0L, size - SAMPLE), minOf(size, SAMPLE.toLong()).toInt()))
            for (i in 1..MIDDLE_CHUNKS) {
                if (cancelled()) return null
                md.update(readAt(size * i / (MIDDLE_CHUNKS + 1), MIDDLE_CHUNK_BYTES))
            }
        }
        val id = hex(md.digest())
        if (mtime > 0L) cache?.put(uri, size, stamp, id) else cache?.sessionPut(uri, size, stamp, id)
        return id
    }

    /** A cheap stand-in for an unknown mtime (only valid for one app session): 63 bits of sha-256 over the size, the first and last 64 KiB and 16 x 4 KiB spread across the file. */
    private fun fingerprint(size: Long, readAt: (Long, Int) -> ByteArray): Long {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update("fp|$size|".toByteArray(Charsets.UTF_8))
        val n = minOf(size, 64L * 1024).toInt()
        md.update(readAt(0, n))
        md.update(readAt(maxOf(0L, size - n), n))
        for (i in 1..FP_CHUNKS) md.update(readAt(size * i / (FP_CHUNKS + 1), FP_CHUNK_BYTES))
        val d = md.digest()
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (d[i].toLong() and 0xff)
        return (v and Long.MAX_VALUE).coerceAtLeast(1L)
    }
}

/** uri -> (size, mtime, identity), kept in [file] (tab separated, null = memory only): the identity is recomputed only when size or mtime changed. */
internal class RomIdentityCache(private val file: File?) {
    private class Entry(val size: Long, val mtime: Long, val id: String)

    private val map = LinkedHashMap<String, Entry>()
    private var loaded = false

    private fun ensure() {
        if (loaded) return
        loaded = true
        try {
            if (file != null && file.isFile) {
                for (line in file.readLines(Charsets.UTF_8)) {
                    val p = line.split('\t')
                    if (p.size == 4) {
                        val size = p[1].toLongOrNull() ?: continue
                        val mtime = p[2].toLongOrNull() ?: continue
                        map[p[0]] = Entry(size, mtime, p[3])
                    }
                }
            }
        } catch (e: IOException) {
            // recomputed when needed
        }
    }

    /** Identities of ROMs whose provider gives no mtime: kept in memory only (hashed once per app session, never persisted). */
    private val session = HashMap<String, Entry>()

    @Synchronized fun sessionGet(uri: String, size: Long, stamp: Long): String? =
        session[uri]?.takeIf { it.size == size && it.mtime == stamp }?.id

    @Synchronized fun sessionPut(uri: String, size: Long, stamp: Long, id: String) {
        session[uri] = Entry(size, stamp, id)
    }

    @Synchronized fun get(uri: String, size: Long, mtime: Long): String? {
        ensure()
        val e = map[uri] ?: return null
        return e.id.takeIf { e.size == size && e.mtime == mtime }
    }

    @Synchronized fun put(uri: String, size: Long, mtime: Long, id: String) {
        ensure()
        if (uri.any { it == '\t' || it == '\n' || it == '\r' }) return
        map[uri] = Entry(size, mtime, id)
        if (file == null) return
        try {
            AtomicText.write(file, map.entries.joinToString("\n", postfix = "\n") { (u, e) -> "$u\t${e.size}\t${e.mtime}\t${e.id}" })
        } catch (e: IOException) {
            // memory still holds it
        }
    }
}

/** A manual slot file on this device ("" .. "9" is the number after ".state"). */
internal data class LocalSlot(val suffix: String, val size: Long, val mtime: Long)

/** The manual slot files of a game on this device. All calls run through the engine's [LocalIo]. */
internal interface LocalManualStates {
    /** The game's manual slot files that exist and are not empty (`.state`, `.state1` .. `.state9`). */
    fun list(game: LibraryGame): List<LocalSlot>

    /** Copies the slot file [suffix] into [dest]; false when it is gone. */
    fun copyTo(game: LibraryGame, suffix: String, dest: File): Boolean

    /** Copies the slot's picture into [dest]; false when it has none. */
    fun thumbTo(game: LibraryGame, suffix: String, dest: File): Boolean

    /**
     * Puts [src] (sha [sha]) into a manual slot and returns its suffix, or null when there is no
     * room: a free slot first, else the slot of the oldest Polaroid that is unchanged since it was
     * linked AND whose content (by its sha) is [onServer]: seen in the server's current listing, not only
     * at some time (the Polaroid itself stays in slot.'s own history). The slot file gets [madeMs] as its modification time when that is
     * known and the store allows it, so the Polaroid made from it sorts where the state was really
     * taken and a pull never shows as the newest. Throws [IOException] when writing fails.
     */
    fun install(game: LibraryGame, src: File, thumb: File?, sha: String, onServer: (String) -> Boolean, madeMs: Long = 0L): String?

    /**
     * The identity ([RomIdentity.of]) of the game's ROM file, or null when it cannot be read. A pulled state
     * is only taken when its sidecar has the same one.
     */
    fun romIdentity(game: LibraryGame): String?

    /** Whether [src] is a state this app can load (the container decodes): a truncated slot is never uploaded. */
    fun isUsable(src: File): Boolean
}

/** Which manual slot a downloaded state goes into (pure, so JVM tests cover it). */
internal object ManualSlotPick {
    /** RetroArch's manual slots in order: ".state", ".state1" .. ".state9". */
    val SUFFIXES: List<String> = listOf(".state") + (1..9).map { ".state$it" }

    /**
     * @param present the slots that hold a file.
     * @param linkStamp slot -> the stamp of the Polaroid it was linked to when last synced (a slot
     *   without a link holds something slot. has not imported yet and is never replaced).
     * @param unchangedSinceLink the slot still holds exactly what its link says.
     * @param isOnServer the slot's current content is on the server now.
     */
    fun pick(
        present: Set<String>,
        linkStamp: Map<String, String>,
        unchangedSinceLink: (String) -> Boolean,
        isOnServer: (String) -> Boolean,
    ): String? =
        SUFFIXES.firstOrNull { it !in present }
            ?: linkStamp.entries.filter { it.key in present }
                .sortedBy { it.value }
                .firstOrNull { unchangedSinceLink(it.key) && isOnServer(it.key) }?.key
}
