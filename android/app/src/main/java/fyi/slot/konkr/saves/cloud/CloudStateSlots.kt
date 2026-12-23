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
 *
 * Round B (unified manual states): the objects stay as they are; [SlotTable], one small file per game,
 * says which object each of the ten slots holds, and [SlotSync] plans a three-way sync per slot from it
 * (bottom of this file). Pure logic; [ManualStateSync] runs it.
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

    /** The game's [SlotTable]: "<stem>.slots". */
    fun tablePath(core: String, stem: String): String = "${StateLayout.coreDir(core)}/$stem.${SlotTable.EXT}"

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

    /** The identity last seen at [uri], whatever the file is now (or whether it is still there). */
    @Synchronized fun lastKnown(uri: String): String? {
        ensure()
        return map[uri]?.id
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

// -- unified manual states (round B) --------------------------------------------------------------

/** One line of the slot table: slot [slot] (0..9) was given the state [sha24] by [device] at [setAtMs] (server time). */
internal data class SlotEntry(val slot: Int, val sha24: String, val madeMs: Long, val device: String, val setAtMs: Long)

/** What reading `<stem>.slots` gave. */
internal sealed class SlotTableRead {
    /** There is no table (404). */
    object Absent : SlotTableRead()

    data class Ok(val table: SlotTable) : SlotTableRead()

    /** Torn, oversized or of another version: ignored, and never written over. */
    data class Unreadable(val why: String) : SlotTableRead()
}

/**
 * The slot table of one game, `slot-saves/_states/<Core>/<stem>.slots`:
 *
 *   slot-state-slots 1
 *   <slot 0..9> TAB <sha24> TAB <made ms> TAB <device> TAB <set-at ms>
 *
 * Newest first per slot, at most [PER_SLOT] lines per slot: the first is the slot's head (what the slot holds on
 * every device), the rest its history. Created with If-None-Match, changed with If-Match only. Immutable here.
 */
internal class SlotTable private constructor(private val slots: Map<Int, List<SlotEntry>>) {
    fun head(slot: Int): SlotEntry? = slots[slot]?.firstOrNull()

    /** The slot's entries, head first. */
    fun entries(slot: Int): List<SlotEntry> = slots[slot].orEmpty()

    /** Every state the table names, heads and history. */
    fun named(): Set<String> = slots.values.flatMapTo(HashSet()) { l -> l.map { it.sha24 } }

    /** This table with [e] as the head of its slot; the head it had becomes history. */
    fun withHead(e: SlotEntry): SlotTable {
        val line = e.copy(sha24 = SlotDecide.key(e.sha24), madeMs = maxOf(0L, e.madeMs), device = StateMeta.clean(e.device), setAtMs = maxOf(0L, e.setAtMs))
        require(valid(line)) { "slot entry" }
        return SlotTable(slots + (e.slot to (listOf(line) + entries(e.slot).filter { it.sha24 != line.sha24 }).take(PER_SLOT)))
    }

    fun format(): String = buildString {
        append(HEADER).append('\n')
        for (slot in SLOTS) for (e in entries(slot)) {
            append(e.slot).append('\t').append(e.sha24).append('\t').append(e.madeMs).append('\t').append(e.device).append('\t').append(e.setAtMs).append('\n')
        }
    }

    override fun equals(other: Any?) = other is SlotTable && other.format() == format()
    override fun hashCode() = format().hashCode()
    override fun toString() = format()

    companion object {
        const val EXT = "slots"
        const val HEADER = "slot-state-slots 1"
        const val PER_SLOT = 10

        /** Larger than any table this app writes. A download is capped at one byte more. */
        const val MAX_BYTES = 32 * 1024
        val SLOTS = 0..9
        val EMPTY = SlotTable(emptyMap())

        private fun valid(e: SlotEntry) = e.slot in SLOTS && e.madeMs >= 0 && e.setAtMs >= 0 &&
            e.sha24.length == ManualLayout.HEX && e.sha24.all { it in '0'..'9' || it in 'a'..'f' }

        /** Strict: one line that is not understood makes the whole file unreadable, so nothing in it is ever lost by a rewrite. */
        fun parse(bytes: ByteArray): SlotTableRead {
            if (bytes.size > MAX_BYTES) return SlotTableRead.Unreadable("too large")
            val text = String(bytes, Charsets.UTF_8)
            if (!text.endsWith("\n")) return SlotTableRead.Unreadable("cut off")
            val lines = text.dropLast(1).split('\n')
            if (lines[0] != HEADER) return SlotTableRead.Unreadable("not a slot table of this version")
            val slots = LinkedHashMap<Int, ArrayList<SlotEntry>>()
            for (line in lines.drop(1)) {
                val f = line.split('\t')
                val e = if (f.size != 5) null else {
                    val made = f[2].toLongOrNull()
                    val setAt = f[4].toLongOrNull()
                    // One digit only, so that "+3" or "03" is not read as something format() would write differently.
                    if (f[0].length != 1 || made == null || setAt == null) null
                    else SlotEntry(f[0][0] - '0', f[1], made, f[3], setAt).takeIf { valid(it) }
                }
                val of = e?.let { slots.getOrPut(it.slot) { ArrayList() } }
                if (e == null || of == null || of.size >= PER_SLOT || of.any { it.sha24 == e.sha24 }) return SlotTableRead.Unreadable("a line is damaged")
                of.add(e)
            }
            return SlotTableRead.Ok(SlotTable(slots))
        }
    }
}

/**
 * The state index line of a slot's base, what both sides held in the slot at its last sync:
 * `X TAB core TAB stem TAB slot TAB sha`. (`S` is the unsent eject state.) 3.2.0 skips such a line and drops it at
 * its next write, so after a rollback the game starts again as a first unified sync.
 */
internal data class SlotBaseLine(val core: String, val stem: String, val slot: Int, val sha: String) {
    /** Null when a field would break the line. */
    fun format(): String? = "$LETTER\t$core\t$stem\t$slot\t$sha".takeIf { parse(it.split('\t')) == this && it.none { c -> c == '\n' || c == '\r' } }

    companion object {
        const val LETTER = "X"

        /** [p]: the line split at tabs. Null for any other line. */
        fun parse(p: List<String>): SlotBaseLine? {
            if (p.size != 5 || p[0] != LETTER || p[1].isEmpty() || p[2].isEmpty() || p[4].isEmpty()) return null
            val slot = p[3].singleOrNull()?.let { it - '0' }?.takeIf { it in SlotTable.SLOTS } ?: return null
            return SlotBaseLine(p[1], p[2], slot, p[4])
        }
    }
}

/** What one slot needs ([SlotDecide.decide]). */
internal enum class SlotStep {
    /** Both sides agree and the base says so, or both are empty. */
    NONE,

    /** Both sides hold the same: only the base is to be written. */
    RECORD,

    /** The cloud's state goes into this slot (same slot, or an empty one). */
    PULL,

    /** This device's state becomes the slot's head. */
    PUSH,

    /** Both changed. */
    ASK,

    /** Deleted here: nothing happens on either side, until another state becomes the slot's head. */
    FORGOTTEN,
}

/** The three-way rule for one slot. Contents are compared by their first 24 hex digits, all that the table holds. */
internal object SlotDecide {
    fun key(sha: String): String = sha.take(ManualLayout.HEX)

    private fun same(a: String?, b: String?) = a != null && b != null && key(a) == key(b)

    /** [local]: the content here; [base]: what both sides held at the last sync; [head]: the table's. Null = none. */
    fun decide(local: String?, base: String?, head: String?): SlotStep = when {
        local == null && head == null -> SlotStep.NONE
        local == null -> if (same(base, head)) SlotStep.FORGOTTEN else SlotStep.PULL
        same(local, head) -> if (same(base, head)) SlotStep.NONE else SlotStep.RECORD
        head == null -> SlotStep.PUSH // an empty cloud slot never empties one here
        same(local, base) -> SlotStep.PULL
        same(base, head) -> SlotStep.PUSH
        else -> SlotStep.ASK
    }

    /**
     * May the content of a slot be replaced? Only when the slot is unchanged since its Polaroid was linked AND its content
     * is on the server now ([onServer], by [key]). Null = yes, else why not. For pulls, swaps and a restore into a chosen slot.
     */
    fun whyNotReplace(local: SlotLocal, onServer: (String) -> Boolean): SlotWait? = when {
        local.sha == null -> SlotWait.UNREADABLE
        !local.unchanged -> SlotWait.NOT_IMPORTED
        !onServer(key(local.sha)) -> SlotWait.NOT_SENT
        else -> null
    }
}

/**
 * One manual slot file on this device. EVERY file that exists is given, also one that is too large, one that could not
 * be read ([sha] null) and a second copy of the same content: a slot that is left out counts as empty.
 */
internal data class SlotLocal(
    val sha: String?,
    val size: Long,
    val madeMs: Long,
    /** The file still is what its Polaroid link says ([LocalManualStates.install]'s rule); false without a link. */
    val unchanged: Boolean,
)

/** Which ROM a state on the server was made with, seen from this device. */
internal enum class SlotRom { SAME, OTHER, UNKNOWN }

/** One manual state object on the server that has a valid sidecar. */
internal data class SlotRemote(
    val sha: String,
    val size: Long,
    val madeMs: Long,
    val rom: SlotRom,
    /** The sidecar has a `slot=`: a build that knows the table uploaded it. False: 3.2.0 or older did. */
    val slotAware: Boolean = false,
)

/** Why something waits for a later run or for the player. */
internal enum class SlotWait {
    /** A game is running. */
    PLAYING,

    /** This device's clock is off. */
    CLOCK_OFF,

    /** This run only downloads. */
    NO_PUSH,

    /** The slot file could not be read. */
    UNREADABLE,

    /** The slot file has no Polaroid yet, or was changed since: the next launch imports it. */
    NOT_IMPORTED,

    /** The slot's content is not on the server now. */
    NOT_SENT,

    /** ... because the game's share of the server is full. */
    OVER_CAP,

    /** Over [StateLimits.MAX_STATE_BYTES]. */
    TOO_BIG,

    /** The cloud's state was made with another ROM. */
    OTHER_ROM,

    /** The ROMs cannot be compared (no identity here or in the sidecar). */
    ROM_UNKNOWN,

    /** The table names a state that the server does not list with a valid sidecar. */
    HEAD_MISSING,

    /** Taking it would push a Polaroid that only this device has out of the ring. */
    WOULD_EVICT,
}

internal enum class SlotChoice { KEEP_CLOUD, KEEP_DEVICE, KEEP_BOTH, LATER }

/** The player's answer to a [SlotAsk]; it counts only while both sides still hold what the question showed. */
internal data class SlotAnswer(val localSha: String, val headSha: String, val choice: SlotChoice)

/** Everything a plan is made from. */
internal data class SlotInput(
    val local: Map<Int, SlotLocal>,
    /** slot -> sha of the `X` lines. */
    val bases: Map<Int, String>,
    val table: SlotTableRead,
    val remote: List<SlotRemote>,
    /** The index's known contents (`M` lines): had here once. */
    val known: Set<String>,
    val serverBytes: Long,
    val device: String,
    /** The server's time. */
    val nowMs: Long,
    val canPush: Boolean = true,
    /** Nothing may be put into a slot now: [SlotWait.PLAYING] or [SlotWait.CLOCK_OFF]. */
    val pullBlocked: SlotWait? = null,
    val answers: Map<Int, SlotAnswer> = emptyMap(),
    /** This game's first unified sync here: a clash moves to a free slot instead of asking. */
    val first: Boolean = bases.isEmpty(),
    /** The index's `E` lines: contents that were deleted here, also when their slot was used again since. */
    val deleted: Set<String> = emptySet(),
)

/** The slot file [from] goes to slot [to]; [swap]: [to] holds [other], which goes to [from]. Then base of [to] = [sha], [from] has none. */
internal data class SlotMove(val from: Int, val to: Int, val sha: String, val swap: Boolean = false, val other: String? = null)

/** The object [sha] goes into [slot]; [replaces]: the content that must still be there, null = the slot must be empty. Then its base = [sha]. */
internal data class SlotPull(val slot: Int, val sha: String, val size: Long, val madeMs: Long, val replaces: String?)

/** Both sides changed [slot]. [freeSlot]: where KEEP BOTH would put this device's state; null = KEEP BOTH is not offered. */
internal data class SlotAsk(val slot: Int, val localSha: String, val headSha: String, val freeSlot: Int?)

/** [slot] null: a state that has no slot yet. */
internal data class SlotWaiting(val slot: Int?, val sha: String?, val why: SlotWait)

/** What to do for one game; see [SlotSync] for the order. */
internal data class SlotPlan(
    /** Contents to upload as objects (create-only), newest first. */
    val uploads: List<ManualItem> = emptyList(),
    /** Contents that do not fit the game's share of the server. */
    val overCap: List<ManualItem> = emptyList(),
    /** The table to write, null = it stays as it is. */
    val table: SlotTable? = null,
    /** Bases to write once the table is written AND the moves are done. */
    val bases: Map<Int, String> = emptyMap(),
    val moves: List<SlotMove> = emptyList(),
    val pulls: List<SlotPull> = emptyList(),
    val asks: List<SlotAsk> = emptyList(),
    val waiting: List<SlotWaiting> = emptyList(),
    /** Slots whose state was deleted here and stays deleted here. */
    val forgotten: Set<Int> = emptySet(),
    /** States of older builds that no slot is free for: shown as "Other states" only. */
    val unplaced: List<String> = emptyList(),
    /** The table could not be read: only [uploads] and [overCap] are filled. */
    val unreadable: String? = null,
    /**
     * Slots that both sides still have changed but that are not in [asks]: it cannot be asked or done now, or an answer
     * is being carried out. A question already listed for one stays; none of these is a new question.
     */
    val held: List<SlotAsk> = emptyList(),
)

/**
 * The plan of one game's unified sync. The engine runs it like this:
 *
 *  1. plan; upload [SlotPlan.uploads]; list the server again and plan again. A slot is only pushed, moved or replaced
 *     when its content is on the server NOW, so the second plan holds the real work (and the real [SlotPlan.waiting]).
 *  2. write [SlotPlan.table] (create-only, else If-Match). 412: read it again and plan again, once; nothing was changed here yet.
 *  3. [SlotPlan.moves] in order; 4. write [SlotPlan.bases]; 5. [SlotPlan.pulls]. A move or a pull checks its slots again
 *     just before, and writes its base just after. A failed move ends the run. The bases never go before the moves: a
 *     base can be that of the state a move brings, and a stop in between would make the old content look like a change.
 *
 * A stop between any two of these is picked up by the next plan: the table already says where a state belongs.
 */
internal object SlotSync {
    fun plan(input: SlotInput): SlotPlan = Planner(input).plan()

    private class Planner(val i: SlotInput) {
        private val key = SlotDecide::key
        private val cur = HashMap(i.local.filterKeys { it in SlotTable.SLOTS })
        private val base = HashMap(i.bases)
        private val remote = i.remote.associateBy { key(it.sha) }
        private val known = (i.known + i.deleted).mapTo(HashSet()) { key(it) }

        /** Deleted here for sure: an empty slot whose base says what it held, now or at an earlier run. */
        private val deleted = (i.deleted + i.bases.filterKeys { it !in i.local }.values).mapTo(HashSet()) { key(it) }
        private val before = (i.table as? SlotTableRead.Ok)?.table ?: SlotTable.EMPTY
        private var table = before

        private val bases = LinkedHashMap<Int, String>()
        private val moves = ArrayList<SlotMove>()
        private val pulls = ArrayList<SlotPull>()
        private val asks = ArrayList<SlotAsk>()
        private val held = ArrayList<SlotAsk>()
        private val waiting = ArrayList<SlotWaiting>()
        private val forgotten = LinkedHashSet<Int>()

        /** Slots that are settled for this plan. */
        private val done = HashSet<Int>()

        /** The object half is the union's rule: what goes up, what does not fit, and which states of the server are new here. */
        private val items = ManualDecide.plan(
            i.local.values.filter { it.sha != null }.map { ManualItem(it.sha!!, it.size, it.madeMs) },
            i.remote.filter { r -> r.rom == SlotRom.SAME || i.local.values.any { it.sha == r.sha } }.map { ManualItem(it.sha, it.size, it.madeMs) },
            i.known + i.deleted,
            i.serverBytes,
        )

        private fun head(slot: Int): String? = table.head(slot)?.sha24
        private fun step(slot: Int) = SlotDecide.decide(cur[slot]?.sha, base[slot], head(slot))
        private fun onServer(k: String) = k in remote
        private fun freeSlot(): Int? = SlotTable.SLOTS.firstOrNull { it !in cur && head(it) == null && it !in done }

        private fun wait(slot: Int, why: SlotWait) {
            waiting.add(SlotWaiting(slot, cur[slot]?.sha ?: head(slot), why))
            done.add(slot)
        }

        fun plan(): SlotPlan {
            val uploads = if (i.canPush) items.push else emptyList()
            (i.table as? SlotTableRead.Unreadable)?.let { return SlotPlan(uploads, items.overCap, unreadable = it.why) }
            for ((slot, l) in cur.toSortedMap()) if (l.sha == null) wait(slot, SlotWait.UNREADABLE)
            matchByContent()
            for (slot in SlotTable.SLOTS) if (slot !in done) settle(slot)
            val unplaced = placeOthers()
            ring()
            val free = freeSlot()
            return SlotPlan(
                uploads, items.overCap, table.takeIf { it != before }, bases, moves, pulls,
                asks.map { it.copy(freeSlot = free) }, waiting, forgotten, unplaced,
                held = held.map { it.copy(freeSlot = free) },
            )
        }

        // -- a state that is here under another number than in the cloud

        /**
         * A state that no sync has tied to its slot yet and that is the head of another slot goes there: the first unified
         * sync (every device numbered the same states its own way), and a KEEP BOTH that was stopped half-way. A free slot
         * is a plain move. When the slots are each other's, they swap: both contents are on the server, and nothing is
         * named or downloaded twice. Every move settles its target, so this ends.
         */
        private fun matchByContent() {
            while (true) {
                val plain = pairs().firstOrNull { (_, to) -> to !in cur }
                val (from, to) = plain ?: pairs().firstOrNull { (from, to) -> base[from] == null && cur.containsKey(to) } ?: return
                val a = cur.getValue(from)
                val b = cur[to]
                val why = i.pullBlocked?.takeIf { it == SlotWait.PLAYING } ?: SlotDecide.whyNotReplace(a, ::onServer) ?: b?.let { SlotDecide.whyNotReplace(it, ::onServer) }
                if (why != null) {
                    // The target waits too: pulling into it would make a second copy of what is about to move there.
                    wait(from, why)
                    done.add(to)
                    continue
                }
                move(from, to)
            }
        }

        private fun pairs(): Sequence<Pair<Int, Int>> = SlotTable.SLOTS.asSequence().filter { from ->
            val s = step(from)
            from !in done && from in cur && (s == SlotStep.ASK || (s == SlotStep.PUSH && base[from] == null))
        }.flatMap { from ->
            val k = key(cur.getValue(from).sha!!)
            SlotTable.SLOTS.asSequence().filter { to ->
                to != from && to !in done && base[to] == null && head(to) == k && cur[to]?.sha?.let(key) != k
            }.map { from to it }
        }

        private fun move(from: Int, to: Int) {
            val a = cur.getValue(from)
            val b = cur[to]
            moves.add(SlotMove(from, to, a.sha!!, b != null, b?.sha))
            cur[to] = a
            if (b != null) cur[from] = b else cur.remove(from)
            base.remove(from)
            base[to] = a.sha
            done.add(to)
        }

        // -- one slot

        private fun settle(slot: Int) {
            when (step(slot)) {
                SlotStep.NONE -> {}
                SlotStep.RECORD -> bases[slot] = cur.getValue(slot).sha!!
                SlotStep.FORGOTTEN -> forgotten.add(slot)
                SlotStep.PUSH -> push(slot)
                SlotStep.PULL -> {
                    val k = head(slot)!!
                    if (slot !in cur && deletedHere(slot, k)) {
                        // From now on the base says so.
                        bases[slot] = remote[k]?.sha ?: k
                        forgotten.add(slot)
                    } else {
                        pull(slot)
                    }
                }
                SlotStep.ASK -> clash(slot)
            }
        }

        /**
         * [k] is the head of the empty [slot] and was here once. Deleted here, only not with this slot number? Not when the
         * table has it in another slot too: then it was replaced there, and somebody put it into this slot since (a restore
         * from Cloud Copies). A first sync cannot tell the two apart, and a delete must stay one.
         */
        private fun deletedHere(slot: Int, k: String): Boolean = k in known && cur.values.none { it.sha?.let(key) == k } &&
            (i.first || k in deleted || SlotTable.SLOTS.none { s -> s != slot && table.entries(s).any { it.sha24 == k } })

        private fun notSent(l: SlotLocal): SlotWait? = when {
            onServer(key(l.sha!!)) -> null
            l.size > StateLimits.MAX_STATE_BYTES -> SlotWait.TOO_BIG
            items.overCap.any { it.sha == l.sha } -> SlotWait.OVER_CAP
            else -> SlotWait.NOT_SENT
        }

        private fun setHead(slot: Int, sha: String) {
            val made = remote[key(sha)]?.madeMs ?: 0L
            table = table.withHead(SlotEntry(slot, sha, made, i.device, i.nowMs))
        }

        private fun push(slot: Int) {
            val l = cur.getValue(slot)
            val why = if (!i.canPush) SlotWait.NO_PUSH else notSent(l)
            if (why != null) return wait(slot, why)
            setHead(slot, l.sha!!)
            bases[slot] = l.sha
        }

        /** Why the cloud's state of [slot] cannot be taken now. */
        private fun whyNotTake(slot: Int): SlotWait? {
            val r = remote[head(slot)!!]
            return when {
                r == null -> SlotWait.HEAD_MISSING
                r.rom == SlotRom.OTHER -> SlotWait.OTHER_ROM
                r.rom == SlotRom.UNKNOWN -> SlotWait.ROM_UNKNOWN
                r.size > StateLimits.MAX_STATE_BYTES -> SlotWait.TOO_BIG
                else -> i.pullBlocked
            }
        }

        private fun pull(slot: Int) {
            val l = cur[slot]
            val why = whyNotTake(slot) ?: l?.let { SlotDecide.whyNotReplace(it, ::onServer) }
            if (why != null) return wait(slot, why)
            val r = remote.getValue(head(slot)!!)
            pulls.add(SlotPull(slot, r.sha, r.size, r.madeMs, l?.sha))
            done.add(slot)
        }

        private fun clash(slot: Int) {
            val l = cur.getValue(slot)
            val k = head(slot)!!
            fun hold() {
                held.add(SlotAsk(slot, l.sha!!, remote[k]?.sha ?: k, null))
            }
            // Neither a question nor a move while one side could not be kept or taken.
            (whyNotTake(slot) ?: notSent(l))?.let {
                hold()
                return wait(slot, it)
            }
            val answer = i.answers[slot]?.takeIf { key(it.localSha) == key(l.sha!!) && key(it.headSha) == k }?.choice
            val free = freeSlot()
            when {
                // The pull can still be refused, or fail: the question stands until it has happened.
                answer == SlotChoice.KEEP_CLOUD -> {
                    hold()
                    pull(slot)
                }
                answer == SlotChoice.KEEP_DEVICE -> push(slot)
                free != null && (answer == SlotChoice.KEEP_BOTH || (answer == null && i.first)) -> {
                    val why = if (!i.canPush) SlotWait.NO_PUSH else SlotDecide.whyNotReplace(l, ::onServer)
                    if (why != null) {
                        hold()
                        return wait(slot, why)
                    }
                    setHead(free, l.sha!!)
                    move(slot, free)
                    // Nobody asked for the cloud's state here: one that was deleted here stays deleted.
                    if (answer == null && k in deleted) settle(slot) else pull(slot)
                }
                else -> asks.add(SlotAsk(slot, l.sha!!, remote.getValue(k).sha, null))
            }
        }

        // -- states that no table names

        /**
         * What a 3.2.0 device uploaded (no `slot=` in its sidecar) gets a free slot in the table, and comes here by the
         * normal rule. An object of a build that knows the table is left alone: it belongs to a question that is still
         * open there, or to a slot's older history. Without any table everything counts. A slot is kept free for each
         * open question's KEEP BOTH.
         */
        private fun placeOthers(): List<String> {
            val named = table.named()
            val left = ArrayList<String>()
            for (item in items.pull) {
                val r = remote.getValue(key(item.sha))
                if (key(item.sha) in named || (r.slotAware && i.table is SlotTableRead.Ok)) continue
                val why = i.pullBlocked ?: SlotWait.NO_PUSH.takeIf { !i.canPush }
                if (why != null) {
                    waiting.add(SlotWaiting(null, item.sha, why))
                    continue
                }
                val free = SlotTable.SLOTS.filter { it !in cur && head(it) == null && it !in done }
                if (free.size <= asks.size) {
                    left.add(item.sha)
                    continue
                }
                setHead(free.first(), item.sha)
                pull(free.first())
            }
            return left
        }

        /** Every pull becomes a new Polaroid, also one into a used slot: none may push out what only this device has. */
        private fun ring() {
            val here = i.local.values.map { ManualItem(it.sha ?: "", it.size, it.madeMs) }
            if (!ManualDecide.pullEvictsUnsent(here, pulls.size, i.remote.mapTo(HashSet()) { it.sha })) return
            for (p in pulls) waiting.add(SlotWaiting(p.slot, p.sha, SlotWait.WOULD_EVICT))
            pulls.clear()
        }
    }
}
