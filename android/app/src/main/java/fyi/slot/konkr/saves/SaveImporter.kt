package fyi.slot.konkr.saves

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Called after a game's save was written to its location: the glue writes the WP5 launch marker
 * (RetroArchStorage.adoptMarker for a folder or with-ROMs location, markStateStale for
 * PRIVATE_ONLY, see [SaveLocation.kind]) so the next launch uses the new save without asking.
 * [written] are the files that actually went in: only their extras (.nv, .mcr...) are adopted
 * over slot.'s private copies at that launch (review N2). May throw; the caller catches it and
 * reports it.
 */
internal fun interface AdoptMarker {
    fun mark(game: LibraryGame, location: SaveLocation, written: List<SaveKey>)
}

/**
 * Replaces one save file in a [SaveLocation] so that a failed write never leaves a cut-off file
 * behind for the next launch to load. A SAF write opens the file with "wt" (truncate), so a write
 * that fails half-way leaves a short file; the file's previous content (read into memory first)
 * is then written back. When the folder had no such file, the private working copy is what the
 * next launch would otherwise use, so that is written back instead.
 */
internal object SaveWrites {
    /** Null when [bytes] went in; otherwise what went wrong, and whether the old content is back. */
    fun replace(location: SaveLocation, key: SaveKey, bytes: ByteArray): String? {
        val path = try {
            location.path(key)
        } catch (e: IllegalArgumentException) {
            return "unsafe path"
        }
        val previous: ByteArray? = try {
            location.store.read(path)
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            return "unsafe path"
        } ?: privateCopy(location, key)
        val error = try {
            if (location.store.write(path, bytes)) null else "could not be written"
        } catch (e: IOException) {
            e.message ?: "write failed"
        } catch (e: IllegalArgumentException) {
            return "unsafe path"
        } ?: return null
        if (previous == null) return "$error (a partly written file may be left)"
        val putBack = try {
            location.store.write(path, previous)
        } catch (e: IOException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
        return if (putBack) "$error (the previous file was put back)"
        else "$error (the previous file could not be put back)"
    }

    private fun privateCopy(location: SaveLocation, key: SaveKey): ByteArray? = try {
        val file = File(location.privateDir, key.fileName)
        if (file.isFile && file.length() in 1L..SaveKinds.MAX_SAVE.toLong()) file.readBytes() else null
    } catch (e: IOException) {
        null
    }
}

/**
 * What [LooseSaves.scan] found beside the ROMs. [zip] is an in-memory slot. saves archive of the
 * matched files (each under its game's own core and save stem, source "loose"), so the normal
 * import plan and apply read it like a zip the player picked: [opener].
 */
internal class LooseScan(
    val zip: ByteArray,
    /** Save files put in [zip]. */
    val found: Int,
    /** Files whose name fits several library games: left out, never guessed. */
    val ambiguous: List<String>,
    /**
     * Files named like a library game whose ROM is in ANOTHER folder (review N1): left out, a
     * save only belongs to a ROM in the folder it sits in.
     */
    val otherFolder: List<String>,
    /** Unreadable or too large files, and folders that could not be listed. */
    val warnings: List<String>,
) {
    val opener: () -> InputStream get() = { ByteArrayInputStream(zip) }
}

/**
 * Import Saves > FOUND BESIDE YOUR GAMES: plain RetroArch saves sitting beside the ROMs (no core
 * folder, named after the ROM: "Tetris.srm"), matched by file name with [LibraryIndex.matchLoose]
 * to the library games whose ROM sits in that same folder, the same matching Export uses for
 * them. Reads only.
 */
internal object LooseSaves {
    /**
     * The most save data one scan keeps in memory; the rest is reported in [LooseScan.warnings].
     * The files are read whole and the archive of them is in memory too, hence 16 MiB (was 64).
     */
    const val MAX_BYTES: Long = 16L * 1024 * 1024

    fun scan(index: LibraryIndex, folders: List<LooseFolder>, clock: () -> Long = System::currentTimeMillis,
             maxBytes: Long = MAX_BYTES): LooseScan {
        val ambiguous = ArrayList<String>()
        val otherFolder = ArrayList<String>()
        val warnings = ArrayList<String>()
        val out = ByteArrayOutputStream()
        val writer = SaveArchiveWriter(out)
        writer.addSaveNames("")
        var found = 0
        var total = 0L
        var full = false
        for (folder in folders) {
            if (full) break
            val entries = try {
                folder.store.list(folder.dir)
            } catch (e: Exception) {
                warnings.add("${folder.dir}: could not be listed")
                continue
            }
            for (entry in entries) {
                if (entry.isDir) continue
                val match = index.matchLoose(entry.name, folder::holds) ?: continue
                val path = SaveStorePaths.join(folder.dir, entry.name)
                if (match.games.isEmpty()) {
                    otherFolder.add(path)
                    continue
                }
                if (match.games.size != 1) {
                    ambiguous.add(path)
                    continue
                }
                val game = match.games[0]
                if (match.ext !in SaveKinds.extsFor(game.core)) continue
                if (total + entry.size > maxBytes) {
                    warnings.add("$path: left out, the scan holds at most ${maxBytes / (1024 * 1024)} MiB")
                    full = true
                    break
                }
                val bytes = try {
                    folder.store.read(path)
                } catch (e: IOException) {
                    warnings.add("$path: could not be read (${e.message})")
                    continue
                } catch (e: IllegalArgumentException) {
                    warnings.add("$path: unsafe path")
                    continue
                }
                if (bytes == null) {
                    warnings.add("$path: too large or unreadable")
                    continue
                }
                if (bytes.isEmpty()) continue
                // Under the game's own core and stem: the plan matches it exactly, and a second
                // file for the same game (another folder) is refused as a duplicate name.
                if (!writer.addSave(game.key(match.ext), bytes, entry.mtime, "loose", game.platform, game.filename)) {
                    warnings.add("$path: another file beside the ROMs is already used for ${game.title}")
                    continue
                }
                found++
                total += bytes.size
            }
        }
        writer.finish(SaveArchiveWriter.isoTime(clock()), "slot.", "this device", false)
        return LooseScan(out.toByteArray(), found, ambiguous, otherFolder, warnings)
    }
}

internal enum class GameImportStatus {
    /** Every planned file was written. */
    IMPORTED,

    /** The automatic backup failed, so nothing of this game was touched. */
    SKIPPED_BACKUP_FAILED,

    /** The game has no usable save location now. */
    SKIPPED_NO_LOCATION,

    /** A save differs from what the plan saw (or cannot be read again): nothing of this game was touched. */
    SKIPPED_CHANGED,

    /** Writing failed part-way; [GameImportResult.written] lists what did go in. */
    FAILED,
}

internal data class GameImportResult(
    val game: LibraryGame,
    val status: GameImportStatus,
    val written: List<SaveKey>,
    val message: String = "",
    val backup: BackupOutcome? = null,
)

internal data class ImportResult(val games: List<GameImportResult>) {
    val filesWritten: Int get() = games.sumOf { it.written.size }
    val gamesImported: Int get() = games.count { it.written.isNotEmpty() }
    val skipped: List<GameImportResult>
        get() = games.filter {
            it.status == GameImportStatus.SKIPPED_BACKUP_FAILED || it.status == GameImportStatus.SKIPPED_NO_LOCATION
        }
    val changed: List<GameImportResult> get() = games.filter { it.status == GameImportStatus.SKIPPED_CHANGED }
    val failed: List<GameImportResult> get() = games.filter { it.status == GameImportStatus.FAILED }
}

/**
 * Applies an [ImportPlan] under a [ConflictPolicy]. Per game: the destinations are read again, and
 * a game with one that no longer matches the plan is skipped whole; then an automatic "import" backup
 * (a failed backup skips that game and reports it), then the files go to the game's CURRENT
 * location (.srm first, then .rtc and the extras), then [AdoptMarker], then
 * [SaveEvents.importDone]. Never deletes anything. The caller makes sure no game is running.
 */
internal class SaveImporter(
    private val locator: SaveLocator,
    private val backups: BackupsApi,
    private val adopt: AdoptMarker,
    private val events: SaveEvents = NoSaveEvents,
) {
    /** Reads and checks [opener]'s zip against [index] and [locator]; changes nothing. */
    fun plan(
        opener: () -> InputStream,
        index: LibraryIndex,
        extraKnownCores: Collection<String> = emptyList(),
    ): ImportPlan {
        val cores = index.games.map { it.core } + extraKnownCores
        val contents = SaveArchiveReader.inspect(opener, cores)
        return ImportPlanner(index, locator).plan(contents)
    }

    /**
     * Reads the zip again in passes of whole games, at most [batchBytes] of save data each (a
     * game bigger than that is a pass of its own), and imports each pass before reading the
     * next, so the saves are never all in memory at once (usually one pass is enough).
     *
     * @throws ArchiveException when the zip cannot be read again in the first pass; nothing has
     *   been written then. When a later pass fails, the games already imported stay imported and
     *   the rest are reported as [GameImportStatus.FAILED].
     */
    fun apply(
        opener: () -> InputStream,
        plan: ImportPlan,
        policy: ConflictPolicy,
        batchBytes: Long = BATCH_BYTES,
    ): ImportResult {
        val items = plan.itemsToWrite(policy)
        if (items.isEmpty()) return ImportResult(emptyList())
        val perGame = LinkedHashMap<String, MutableList<PlanItem>>()
        for (item in items) perGame.getOrPut(item.game!!.uri) { ArrayList() }.add(item)

        val batches = ArrayList<List<List<PlanItem>>>()
        var current = ArrayList<List<PlanItem>>()
        var currentBytes = 0L
        for (list in perGame.values) {
            val gameBytes = list.sumOf { it.entry.size }
            if (current.isNotEmpty() && currentBytes + gameBytes > batchBytes) {
                batches.add(current)
                current = ArrayList()
                currentBytes = 0L
            }
            current.add(list)
            currentBytes += gameBytes
        }
        if (current.isNotEmpty()) batches.add(current)

        val results = ArrayList<GameImportResult>()
        for ((n, batch) in batches.withIndex()) {
            val data = HashMap<String, ByteArray>()
            val wanted = batch.flatten().map { it.entry.path }.toSet()
            try {
                SaveArchiveReader.readEntries(opener, plan.contents, wanted) { entry, bytes ->
                    data[entry.path] = bytes
                }
            } catch (e: ArchiveException) {
                if (n == 0) throw e
                val why = "the archive could not be read again: ${e.message ?: "error"}"
                for (rest in batches.subList(n, batches.size)) {
                    for (list in rest) results.add(GameImportResult(list[0].game!!, GameImportStatus.FAILED, emptyList(), why))
                }
                break
            }
            for (list in batch) {
                val game = list[0].game!!
                val exts = SaveKinds.extsFor(game.core)
                val ordered = list.sortedBy { exts.indexOf(it.key!!.ext) }
                results.add(importGame(game, ordered, data))
            }
        }
        return ImportResult(results)
    }

    private fun importGame(game: LibraryGame, items: List<PlanItem>, data: Map<String, ByteArray>): GameImportResult {
        val location: SaveLocation? = try {
            locator.location(game)
        } catch (e: Exception) {
            null
        }
        if (location == null) {
            return GameImportResult(game, GameImportStatus.SKIPPED_NO_LOCATION, emptyList(), "no save location")
        }
        // All of them before the backup and any write, so .srm and .rtc stay consistent.
        val stale = items.firstOrNull { changedSincePlan(location, it) }
        if (stale != null) {
            val why = "${stale.key!!.fileName} changed or could not be read since the list was shown"
            return GameImportResult(game, GameImportStatus.SKIPPED_CHANGED, emptyList(), why)
        }
        val backup: BackupOutcome = try {
            backups.before(game, BackupReason.IMPORT)
        } catch (e: Exception) {
            BackupOutcome.Failed(e.message ?: "backup failed")
        }
        if (!backup.safeToContinue) {
            val why = (backup as? BackupOutcome.Failed)?.message ?: "backup failed"
            return GameImportResult(game, GameImportStatus.SKIPPED_BACKUP_FAILED, emptyList(), why, backup)
        }
        val written = ArrayList<SaveKey>()
        var failure = ""
        for (item in items) {
            val key = item.key!!
            val bytes = data[item.entry.path]
            if (bytes == null) {
                failure = "${key.fileName}: not read from the archive"
                break
            }
            val error = SaveWrites.replace(location, key, bytes)
            if (error != null) {
                failure = "${key.fileName}: $error"
                break
            }
            written.add(key)
        }
        var message = failure
        (backup as? BackupOutcome.Created)?.warning?.let { w ->
            message = if (message.isEmpty()) w else "$message; $w"
        }
        if (written.isNotEmpty()) {
            try {
                adopt.mark(game, location, written.toList())
            } catch (e: Exception) {
                message = (if (message.isEmpty()) "" else "$message; ") +
                    "launch marker not written (${e.message ?: "error"})"
            }
            try {
                events.importDone(game, written.toList())
            } catch (e: Exception) {
                // a listener must never break an import
            }
        }
        val status = if (failure.isEmpty()) GameImportStatus.IMPORTED else GameImportStatus.FAILED
        return GameImportResult(game, status, written, message, backup)
    }

    /** True when [item]'s destination is not what the plan saw, or cannot be read to tell. */
    private fun changedSincePlan(location: SaveLocation, item: PlanItem): Boolean {
        val now = try {
            existingSave(location, item.key!!, strict = true)
        } catch (e: Exception) {
            return true
        } ?: return item.cls != ImportClass.NEW
        return now.bytes == null || now.sha256 != item.destSha
    }

    companion object {
        /** The most save data one pass over the zip holds in memory. */
        const val BATCH_BYTES: Long = 8L * 1024 * 1024
    }
}
