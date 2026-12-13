package fyi.slot.konkr.saves

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Reads a game's save files as they are right now: the file in the game's [SaveLocation] and the
 * app's private working copy, per extension. Empty files count as absent (an empty save is never
 * worth keeping). A file over [SaveKinds.MAX_SAVE] throws [IOException]: nothing that big is ever
 * backed up, mirrored or restored.
 */
internal object CurrentSave {
    /**
     * @param preferPrivate true right after an eject (the private copy is the authoritative bytes);
     *   false before a change to the folder copy (Restore, Import, Back up now).
     * @param only when set, only these extensions are read.
     * @return extension -> bytes, in [SaveKinds.extsFor] order; empty when the game has no save.
     */
    fun read(
        game: LibraryGame,
        location: SaveLocation,
        preferPrivate: Boolean,
        only: Set<String>? = null,
    ): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        for (ext in SaveKinds.extsFor(game.core)) {
            if (only != null && ext !in only) continue
            val bytes = if (preferPrivate) {
                readPrivate(game, location, ext) ?: readFolder(game, location, ext)
            } else {
                readFolder(game, location, ext) ?: readPrivate(game, location, ext)
            }
            if (bytes != null) out[ext] = bytes
        }
        return out
    }

    private fun readFolder(game: LibraryGame, location: SaveLocation, ext: String): ByteArray? {
        val path = location.path(game.key(ext))
        val entry = location.store.stat(path) ?: return null
        if (entry.isDir) return null
        val bytes = location.store.read(path) ?: throw IOException("cannot read $path (too large or unreadable)")
        return bytes.takeIf { it.isNotEmpty() }
    }

    private fun readPrivate(game: LibraryGame, location: SaveLocation, ext: String): ByteArray? {
        val file = File(location.privateDir, game.key(ext).fileName)
        if (!file.isFile) return null
        if (file.length() > SaveKinds.MAX_SAVE) throw IOException("${file.name} is too large")
        return file.readBytes().takeIf { it.isNotEmpty() }
    }
}

/**
 * [BackupsApi] over a [SaveStore] [store] whose root contains the `_backups` folder:
 *
 *     _backups/<core>/<stem>/<yyyyMMdd-HHmmss>-<reason>/{<stem>.<ext>..., meta.json}
 *
 * meta.json is written last, so a folder without it is an unfinished backup and is ignored.
 * The folder name never changes; a label lives only in meta.json. Times come from [clock]
 * (UTC in folder names). Retention (automatic backups only, manual ones are never pruned):
 * the newest [keepAuto] and no more than [maxAutoBytes] in total per game; the backup just
 * taken always stays. An automatic backup identical to the newest backup is skipped.
 *
 * The only deletions are `deleteTree` calls on one backup folder or an automatic backup to prune.
 */
internal class SaveBackups(
    private val store: SaveStore,
    private val locator: SaveLocator,
    private val clock: () -> Long = System::currentTimeMillis,
    private val keepAuto: Int = KEEP_AUTO,
    private val maxAutoBytes: Long = MAX_AUTO_BYTES,
) : BackupsApi {

    override fun before(game: LibraryGame, reason: BackupReason, label: String?): BackupOutcome {
        val location = try {
            locator.location(game)
        } catch (e: Exception) {
            null
        } ?: return BackupOutcome.Failed("no save location for ${game.title}")
        val files = try {
            CurrentSave.read(game, location, preferPrivate = false)
        } catch (e: IOException) {
            return BackupOutcome.Failed(e.message ?: "cannot read the save")
        } catch (e: IllegalArgumentException) {
            return BackupOutcome.Failed(e.message ?: "unsafe save path")
        }
        if (files.isEmpty()) return BackupOutcome.NothingToBackUp

        val shas = files.mapValues { sha256Hex(it.value) }
        val existing = listByKey(game.core, game.saveStem)
        if (reason.automatic) {
            val newest = existing.firstOrNull()
            if (newest != null && newest.files.associate { it.ext to it.sha256 } == shas) {
                return BackupOutcome.NothingToBackUp
            }
        }

        return try {
            val now = clock()
            val dir = "${SaveStorePaths.BACKUPS_DIR}/${game.core}/${game.saveStem}"
            var stamp = now
            var folder = "${STAMP.format(Instant.ofEpochMilli(stamp))}-${reason.tag}"
            var guard = 0
            while (store.exists("$dir/$folder")) {
                if (++guard > 1000) return BackupOutcome.Failed("too many backups in one second")
                stamp += 1000
                folder = "${STAMP.format(Instant.ofEpochMilli(stamp))}-${reason.tag}"
            }
            val id = BackupId(game.core, game.saveStem, folder)
            for ((ext, bytes) in files) {
                if (!store.write("${id.path}/${game.key(ext).fileName}", bytes)) {
                    return BackupOutcome.Failed("cannot write the backup")
                }
            }
            val meta = JSONObject()
                .put("version", 1)
                .put("reason", reason.tag)
                .put("label", cleanLabel(label))
                .put("createdMs", now)
                .put("files", JSONArray().also { arr ->
                    for ((ext, bytes) in files) {
                        arr.put(JSONObject().put("ext", ext).put("size", bytes.size).put("sha256", shas.getValue(ext)))
                    }
                })
            if (!store.write("${id.path}/$META", meta.toString().toByteArray(Charsets.UTF_8))) {
                return BackupOutcome.Failed("cannot write the backup")
            }
            if (reason.automatic) prune(game, keep = id)
            BackupOutcome.Created(id)
        } catch (e: IOException) {
            BackupOutcome.Failed(e.message ?: "cannot write the backup")
        } catch (e: IllegalArgumentException) {
            BackupOutcome.Failed(e.message ?: "unsafe backup path")
        }
    }

    override fun list(game: LibraryGame): List<BackupInfo> = listByKey(game.core, game.saveStem)

    /** The backups of the game with save folder [core] and stem [stem], newest first. */
    fun listByKey(core: String, stem: String): List<BackupInfo> {
        if (!validPart(core) || !validPart(stem)) return emptyList()
        val dir = "${SaveStorePaths.BACKUPS_DIR}/$core/$stem"
        val out = ArrayList<BackupInfo>()
        try {
            for (entry in store.list(dir)) {
                if (!entry.isDir) continue
                readInfo(BackupId(core, stem, entry.name))?.let { out.add(it) }
            }
        } catch (e: IOException) {
            return emptyList()
        } catch (e: IllegalArgumentException) {
            return emptyList()
        }
        return out.sortedWith(compareByDescending<BackupInfo> { it.createdMs }.thenByDescending { it.id.folder })
    }

    override fun read(id: BackupId): Map<String, ByteArray>? {
        if (!validId(id)) return null
        return try {
            val info = readInfo(id) ?: return null
            val out = LinkedHashMap<String, ByteArray>()
            for (f in info.files) {
                val bytes = store.read("${id.path}/${id.stem}.${f.ext}") ?: return null
                if (sha256Hex(bytes) != f.sha256) return null
                out[f.ext] = bytes
            }
            out.takeIf { it.isNotEmpty() }
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    override fun rename(id: BackupId, label: String): Boolean {
        if (!validId(id)) return false
        return try {
            val meta = readMeta(id) ?: return false
            meta.put("label", cleanLabel(label))
            store.write("${id.path}/$META", meta.toString().toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    override fun delete(id: BackupId): Boolean {
        if (!validId(id)) return false
        return try {
            store.deleteTree(id.path)
        } catch (e: IOException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    // -- internals ---------------------------------------------------------------------------

    private fun prune(game: LibraryGame, keep: BackupId) {
        val auto = listByKey(game.core, game.saveStem).filter { !it.manual }
        var total = 0L
        var kept = 0
        for (info in auto) { // newest first
            val isNew = info.id == keep
            val fits = kept < keepAuto && total + info.totalSize <= maxAutoBytes
            if (isNew || fits) {
                kept++
                total += info.totalSize
            } else {
                delete(info.id)
            }
        }
    }

    private fun readMeta(id: BackupId): JSONObject? {
        val bytes = store.read("${id.path}/$META", META_LIMIT) ?: return null
        return try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            null
        }
    }

    private fun readInfo(id: BackupId): BackupInfo? {
        val meta = readMeta(id) ?: return null
        return try {
            val reason = BackupReason.fromTag(meta.getString("reason")) ?: return null
            val arr = meta.getJSONArray("files")
            val files = ArrayList<BackupFile>()
            for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                files.add(BackupFile(f.getString("ext"), f.getLong("size"), f.getString("sha256")))
            }
            BackupInfo(id, reason, meta.optString("label", ""), meta.getLong("createdMs"), files)
        } catch (e: Exception) {
            null
        }
    }

    private fun validPart(p: String): Boolean =
        p.isNotEmpty() && p != "." && p != ".." && p.none { it == '/' || it == '\\' || it == '\u0000' }

    private fun validId(id: BackupId): Boolean =
        validPart(id.core) && validPart(id.stem) && validPart(id.folder)

    private fun cleanLabel(label: String?): String =
        (label ?: "").filter { !it.isISOControl() }.trim().take(MAX_LABEL)

    companion object {
        const val KEEP_AUTO = 10
        const val MAX_AUTO_BYTES = 64L * 1024 * 1024
        const val MAX_LABEL = 80
        private const val META = "meta.json"
        private const val META_LIMIT = 64 * 1024
        private val STAMP: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
    }
}
