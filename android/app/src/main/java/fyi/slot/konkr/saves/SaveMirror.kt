package fyi.slot.konkr.saves

import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The private mirror: the latest save of every game kept in app-private storage,
 * `<store>/<Core>/<stem>.<ext>`, with its hash and time recorded in [index]
 * ([SaveIndexEntry.mirrorSha], [SaveIndexEntry.mirroredAt]). [store] is a FileSaveStore over
 * `filesDir/SaveMirror`. It never deletes. Empty and over-size saves are never mirrored, so a
 * broken save cannot replace a good mirror.
 */
internal class SaveMirror(
    private val store: SaveStore,
    private val index: SaveIndex,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Mirrors [files] (extension -> bytes) of [game]. Files whose content is already mirrored are
     * not rewritten. Returns the number of files that are in the mirror afterwards (written or
     * already identical).
     */
    fun update(game: LibraryGame, files: Map<String, ByteArray>): Int {
        var ok = 0
        // srm first, so the primary save is the first thing in place.
        for (ext in SaveKinds.extsFor(game.core)) {
            val bytes = files[ext] ?: continue
            val key = game.key(ext)
            if (!key.isSafe || bytes.isEmpty() || bytes.size > SaveKinds.MAX_SAVE) continue
            val path = SaveStorePaths.join(key.core, key.fileName)
            val sha = sha256Hex(bytes)
            try {
                val same = index.get(key)?.mirrorSha == sha && store.exists(path)
                if (!same) {
                    if (!store.write(path, bytes)) continue
                    index.update(key) { it.copy(mirrorSha = sha, mirroredAt = clock()) }
                }
                ok++
            } catch (e: IOException) {
                // a failing mirror never breaks the caller
            }
        }
        return ok
    }

    /** One mirrored file, or null. */
    fun read(key: SaveKey): ByteArray? {
        if (!key.isSafe) return null
        return try {
            store.read(SaveStorePaths.join(key.core, key.fileName))
        } catch (e: IOException) {
            null
        }
    }

    /** All mirrored files of the game ([core], [stem]) by extension. */
    fun files(core: String, stem: String): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        for (ext in SaveKinds.extsFor(core)) {
            val bytes = read(SaveKey(core, stem, ext)) ?: continue
            if (bytes.isNotEmpty()) out[ext] = bytes
        }
        return out
    }

    /** When the srm of [key] was last mirrored, 0 when unknown. */
    fun mirroredAt(key: SaveKey): Long = index.get(key.withExt(SaveKinds.PRIMARY_EXT))?.mirroredAt ?: 0L
}

/** The mirror as a [SaveSource]. */
internal class MirrorSource(private val mirror: SaveMirror) : SaveSource {
    override val name: String = NAME

    override fun latest(key: SaveKey): Candidate? {
        val primary = key.withExt(SaveKinds.PRIMARY_EXT)
        val bytes = mirror.read(primary)?.takeIf { it.isNotEmpty() } ?: return null
        return Candidate(
            source = NAME,
            key = primary,
            sha256 = sha256Hex(bytes),
            mtime = mirror.mirroredAt(primary),
            size = bytes.size.toLong(),
            ref = primary.path,
            label = "slot.'s mirror",
        )
    }

    override fun fetch(candidate: Candidate): Map<String, ByteArray> {
        if (candidate.source != NAME || !candidate.key.isSafe) return emptyMap()
        return mirror.files(candidate.key.core, candidate.key.stem)
    }

    companion object {
        const val NAME = "mirror"
    }
}

/** The newest backup that holds a save, as a [SaveSource]. */
internal class BackupSource(private val backups: SaveBackups) : SaveSource {
    override val name: String = NAME

    override fun latest(key: SaveKey): Candidate? {
        val info = backups.listByKey(key.core, key.stem)
            .firstOrNull { b -> b.files.any { it.ext == SaveKinds.PRIMARY_EXT } } ?: return null
        val srm = info.files.first { it.ext == SaveKinds.PRIMARY_EXT }
        return Candidate(
            source = NAME,
            key = key.withExt(SaveKinds.PRIMARY_EXT),
            sha256 = srm.sha256,
            mtime = info.createdMs,
            size = srm.size,
            ref = info.id.path,
            label = "backup of ${LABEL_TIME.format(Instant.ofEpochMilli(info.createdMs))} UTC",
        )
    }

    override fun fetch(candidate: Candidate): Map<String, ByteArray> {
        if (candidate.source != NAME) return emptyMap()
        val parts = candidate.ref.split('/')
        if (parts.size != 4 || parts[0] != SaveStorePaths.BACKUPS_DIR) return emptyMap()
        return backups.read(BackupId(parts[1], parts[2], parts[3])) ?: emptyMap()
    }

    companion object {
        const val NAME = "backup"
        private val LABEL_TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC)
    }
}
