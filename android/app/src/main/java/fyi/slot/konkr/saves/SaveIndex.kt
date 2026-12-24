package fyi.slot.konkr.saves

import java.io.File
import java.io.IOException

/**
 * What slot. remembers about one save file between runs. The cloud fields are the three-way
 * base of cloud sync (the content hash and etag at the last successful sync), and [cloudRoot] is the folder
 * ([SaveLocation.root]) that held this content then: a file of another folder says nothing about what was changed
 * since. [SaveIndex.UNKNOWN_ROOT]: a base of 3.2.0 or older whose folder is not known.
 */
internal data class SaveIndexEntry(
    val key: SaveKey,
    val mirrorSha: String? = null,
    val mirroredAt: Long = 0,
    val cloudBaseSha: String? = null,
    val cloudEtag: String? = null,
    val cloudSyncedAt: Long = 0,
    val cloudRoot: String? = null,
)

/**
 * The persistent per-file record, a tab-separated text file (filesDir/SaveIndex/index.tsv):
 * `core, stem, ext, mirrorSha, mirroredAt, cloudBaseSha, cloudEtag, cloudSyncedAt`, empty
 * text for an unset string, 0 for an unset time, one header line. Every change rewrites the
 * whole file through a temporary file and a rename, so a crash leaves the old file or the new
 * one. A line that does not parse is skipped when loading (the rest survive). Thread-safe.
 *
 * [SaveIndexEntry.cloudRoot] has a line of its own (`#root, core, stem, ext, root`), for 3.2.0 skips a line with more
 * than its 8 fields and would forget every base after going back; a line with a # it only drops.
 *
 * Open one with [SaveIndex.open]; there should be one instance per file.
 */
internal class SaveIndex private constructor(private val file: File) {
    private val lock = Any()
    private val entries = LinkedHashMap<SaveKey, SaveIndexEntry>()

    /** [noteRoot] changed something that is not written yet. */
    private var rootsNoted = false

    /** The last write failure's message, null after a successful write. */
    @Volatile var lastWriteError: String? = null
        private set

    fun get(key: SaveKey): SaveIndexEntry? = synchronized(lock) { entries[key] }

    /** A save file of [game] (not its clock) was synced with the server before. */
    fun synced(game: LibraryGame): Boolean = SaveKinds.mainExts(game.core).any { get(game.key(it))?.cloudBaseSha != null }

    /** A snapshot of all entries. */
    fun all(): List<SaveIndexEntry> = synchronized(lock) { entries.values.toList() }

    /**
     * Applies [change] to the entry of [key] (a blank one when it has none), stores and
     * persists it, and returns the new entry. Keys that cannot be written to the file (a tab or
     * newline in a part) are not stored; the unchanged-blank entry is returned.
     */
    fun update(key: SaveKey, change: (SaveIndexEntry) -> SaveIndexEntry): SaveIndexEntry =
        synchronized(lock) {
            val old = entries[key] ?: SaveIndexEntry(key)
            val new = change(old).copy(key = key)
            if (!storable(new)) return@synchronized old
            entries[key] = new
            persist()
            new
        }

    /**
     * The synced content [sha] of [key] is what [root] holds. Only while that still is the base. Written with the next
     * change or by [flushRoots]: a whole run can find this for every game.
     */
    fun noteRoot(key: SaveKey, sha: String, root: String): Unit = synchronized(lock) {
        val e = entries[key] ?: return@synchronized
        if (e.cloudBaseSha != sha || e.cloudRoot == root || root.isEmpty() || !clean(root)) return@synchronized
        entries[key] = e.copy(cloudRoot = root)
        rootsNoted = true
    }

    fun flushRoots(): Unit = synchronized(lock) { if (rootsNoted) persist() }

    /**
     * Forgets the cloud three-way base of every entry (the account changed: the base described
     * the old server) with ONE rewrite of the file. Returns how many entries had one.
     */
    fun clearCloudBases(): Int = synchronized(lock) {
        var cleared = 0
        for ((key, e) in entries.entries.toList()) {
            if (e.cloudBaseSha == null && e.cloudEtag == null && e.cloudSyncedAt == 0L) continue
            entries[key] = e.copy(cloudBaseSha = null, cloudEtag = null, cloudSyncedAt = 0L, cloudRoot = null)
            cleared++
        }
        if (cleared > 0) persist()
        cleared
    }

    /** Forgets [key]; true when it was there. */
    fun remove(key: SaveKey): Boolean = synchronized(lock) {
        val had = entries.remove(key) != null
        if (had) persist()
        had
    }

    /** Rewrites the file now (normally every change already did). Returns true on success. */
    fun flush(): Boolean = synchronized(lock) { persist() }

    private fun persist(): Boolean {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("cannot create ${parent.path}")
            }
            AtomicText.write(file, render(entries.values))
            lastWriteError = null
            rootsNoted = false
            return true
        } catch (e: IOException) {
            lastWriteError = e.message ?: e.javaClass.simpleName
            return false
        }
    }

    companion object {
        const val HEADER = "#slot-save-index 1"

        /** [SaveIndexEntry.cloudRoot] of a base whose folder nothing tells. */
        const val UNKNOWN_ROOT = "?"

        private const val ROOT = "#root"

        /**
         * Loads [file] (missing or unreadable means empty; bad lines are skipped). [lastRoot]: for a base without a
         * folder (from 3.2.0), the one where slot. last saw that file, or null. Asked once: what is seen there later
         * can already be another folder.
         */
        fun open(file: File, lastRoot: ((SaveKey) -> String?)? = null): SaveIndex {
            val index = SaveIndex(file)
            val text = try {
                if (file.isFile) file.readText(Charsets.UTF_8).also { AtomicText.noteEmpty(file, it) } else ""
            } catch (e: IOException) {
                ""
            }
            for (entry in parse(text)) index.entries[entry.key] = entry
            if (lastRoot != null) for ((key, e) in index.entries.entries.toList()) {
                if (e.cloudBaseSha == null || e.cloudRoot != null) continue
                index.entries[key] = e.copy(cloudRoot = lastRoot(key)?.takeIf { it.isNotEmpty() && clean(it) } ?: UNKNOWN_ROOT)
                index.rootsNoted = true
            }
            index.flushRoots()
            return index
        }

        private fun clean(value: String?): Boolean =
            value == null || value.none { it == '\t' || it == '\n' || it == '\r' }

        internal fun storable(e: SaveIndexEntry): Boolean =
            e.key.stem.isNotEmpty() && e.key.ext.isNotEmpty() &&
                clean(e.key.core) && clean(e.key.stem) && clean(e.key.ext) &&
                clean(e.mirrorSha) && clean(e.cloudBaseSha) && clean(e.cloudEtag) && clean(e.cloudRoot)

        internal fun render(entries: Collection<SaveIndexEntry>): String {
            val sb = StringBuilder(HEADER).append('\n')
            for (e in entries) {
                sb.append(e.key.core).append('\t').append(e.key.stem).append('\t').append(e.key.ext)
                    .append('\t').append(e.mirrorSha.orEmpty())
                    .append('\t').append(e.mirroredAt)
                    .append('\t').append(e.cloudBaseSha.orEmpty())
                    .append('\t').append(e.cloudEtag.orEmpty())
                    .append('\t').append(e.cloudSyncedAt)
                    .append('\n')
                if (e.cloudBaseSha != null && e.cloudRoot != null) {
                    sb.append(ROOT).append('\t').append(e.key.core).append('\t').append(e.key.stem).append('\t').append(e.key.ext)
                        .append('\t').append(e.cloudRoot).append('\n')
                }
            }
            return sb.toString()
        }

        /** Parses the file's text; header, comment and malformed lines are skipped, a later line for the same key wins. */
        internal fun parse(text: String): List<SaveIndexEntry> {
            val out = LinkedHashMap<SaveKey, SaveIndexEntry>()
            for (raw in text.lineSequence()) {
                val line = raw.removeSuffix("\r")
                val p = line.split('\t')
                if (p.size == 5 && p[0] == ROOT) {
                    val key = SaveKey(p[1], p[2], p[3])
                    out[key]?.let { out[key] = it.copy(cloudRoot = p[4].ifEmpty { null }) }
                    continue
                }
                if (line.isEmpty() || line.startsWith("#")) continue
                if (p.size != 8) continue
                if (p[1].isEmpty() || p[2].isEmpty()) continue
                val mirroredAt = p[4].toLongOrNull() ?: continue
                val syncedAt = p[7].toLongOrNull() ?: continue
                val key = SaveKey(p[0], p[1], p[2])
                out[key] = SaveIndexEntry(
                    key = key,
                    mirrorSha = p[3].ifEmpty { null },
                    mirroredAt = mirroredAt,
                    cloudBaseSha = p[5].ifEmpty { null },
                    cloudEtag = p[6].ifEmpty { null },
                    cloudSyncedAt = syncedAt,
                )
            }
            return out.values.toList()
        }
    }
}
