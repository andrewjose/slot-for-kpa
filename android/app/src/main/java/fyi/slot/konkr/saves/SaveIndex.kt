package fyi.slot.konkr.saves

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What slot. remembers about one save file between runs. The cloud fields are the three-way
 * base of cloud sync (the content hash and etag at the last successful sync).
 */
internal data class SaveIndexEntry(
    val key: SaveKey,
    val mirrorSha: String? = null,
    val mirroredAt: Long = 0,
    val cloudBaseSha: String? = null,
    val cloudEtag: String? = null,
    val cloudSyncedAt: Long = 0,
)

/**
 * The persistent per-file record, a tab-separated text file (filesDir/SaveIndex/index.tsv):
 * `core, stem, ext, mirrorSha, mirroredAt, cloudBaseSha, cloudEtag, cloudSyncedAt`, empty
 * text for an unset string, 0 for an unset time, one header line. Every change rewrites the
 * whole file through a temporary file and a rename, so a crash leaves the old file or the new
 * one. A line that does not parse is skipped when loading (the rest survive). Thread-safe.
 *
 * Open one with [SaveIndex.open]; there should be one instance per file.
 */
internal class SaveIndex private constructor(private val file: File) {
    private val lock = Any()
    private val entries = LinkedHashMap<SaveKey, SaveIndexEntry>()

    /** The last write failure's message, null after a successful write. */
    @Volatile var lastWriteError: String? = null
        private set

    fun get(key: SaveKey): SaveIndexEntry? = synchronized(lock) { entries[key] }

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
     * Forgets the cloud three-way base of every entry (the account changed: the base described
     * the old server) with ONE rewrite of the file. Returns how many entries had one.
     */
    fun clearCloudBases(): Int = synchronized(lock) {
        var cleared = 0
        for ((key, e) in entries.entries.toList()) {
            if (e.cloudBaseSha == null && e.cloudEtag == null && e.cloudSyncedAt == 0L) continue
            entries[key] = e.copy(cloudBaseSha = null, cloudEtag = null, cloudSyncedAt = 0L)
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
            val tmp = File(parent, file.name + ".tmp")
            tmp.writeText(render(entries.values), Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            lastWriteError = null
            return true
        } catch (e: IOException) {
            lastWriteError = e.message ?: e.javaClass.simpleName
            return false
        }
    }

    companion object {
        const val HEADER = "#slot-save-index 1"

        /** Loads [file] (missing or unreadable means empty; bad lines are skipped). */
        fun open(file: File): SaveIndex {
            val index = SaveIndex(file)
            val text = try {
                if (file.isFile) file.readText(Charsets.UTF_8) else ""
            } catch (e: IOException) {
                ""
            }
            for (entry in parse(text)) index.entries[entry.key] = entry
            return index
        }

        private fun clean(value: String?): Boolean =
            value == null || value.none { it == '\t' || it == '\n' || it == '\r' }

        internal fun storable(e: SaveIndexEntry): Boolean =
            e.key.stem.isNotEmpty() && e.key.ext.isNotEmpty() &&
                clean(e.key.core) && clean(e.key.stem) && clean(e.key.ext) &&
                clean(e.mirrorSha) && clean(e.cloudBaseSha) && clean(e.cloudEtag)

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
            }
            return sb.toString()
        }

        /** Parses the file's text; header, comment and malformed lines are skipped, a later line for the same key wins. */
        internal fun parse(text: String): List<SaveIndexEntry> {
            val out = LinkedHashMap<SaveKey, SaveIndexEntry>()
            for (raw in text.lineSequence()) {
                val line = raw.removeSuffix("\r")
                if (line.isEmpty() || line.startsWith("#")) continue
                val p = line.split('\t')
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
