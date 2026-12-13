package fyi.slot.konkr.saves

import java.io.IOException
import java.io.InputStream

/**
 * Called after a game's save was written to its location: the glue writes the WP5 launch marker
 * (RetroArchStorage.adoptMarker for a folder or with-ROMs location, markStateStale for
 * PRIVATE_ONLY, see [SaveLocation.kind]) so the next launch uses the new save without asking.
 * May throw; the importer catches it and reports it.
 */
internal fun interface AdoptMarker {
    fun mark(game: LibraryGame, location: SaveLocation)
}

internal enum class GameImportStatus {
    /** Every planned file was written. */
    IMPORTED,

    /** The automatic backup failed, so nothing of this game was touched. */
    SKIPPED_BACKUP_FAILED,

    /** The game has no usable save location now. */
    SKIPPED_NO_LOCATION,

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
    val failed: List<GameImportResult> get() = games.filter { it.status == GameImportStatus.FAILED }
}

/**
 * Applies an [ImportPlan] under a [ConflictPolicy]. Per game: an automatic "import" backup first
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

    /** @throws ArchiveException when the zip cannot be read again; nothing has been written then. */
    fun apply(opener: () -> InputStream, plan: ImportPlan, policy: ConflictPolicy): ImportResult {
        val items = plan.itemsToWrite(policy)
        if (items.isEmpty()) return ImportResult(emptyList())
        val data = HashMap<String, ByteArray>()
        SaveArchiveReader.readEntries(opener, plan.contents, items.map { it.entry.path }.toSet()) { entry, bytes ->
            data[entry.path] = bytes
        }
        val perGame = LinkedHashMap<String, MutableList<PlanItem>>()
        for (item in items) perGame.getOrPut(item.game!!.uri) { ArrayList() }.add(item)

        val results = ArrayList<GameImportResult>()
        for (list in perGame.values) {
            val game = list[0].game!!
            val exts = SaveKinds.extsFor(game.core)
            val ordered = list.sortedBy { exts.indexOf(it.key!!.ext) }
            results.add(importGame(game, ordered, data))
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
            try {
                if (!location.store.write(location.path(key), bytes)) {
                    failure = "${key.fileName}: could not be written"
                    break
                }
                written.add(key)
            } catch (e: IOException) {
                failure = "${key.fileName}: ${e.message ?: "write failed"}"
                break
            } catch (e: IllegalArgumentException) {
                failure = "${key.fileName}: unsafe path"
                break
            }
        }
        var message = failure
        if (written.isNotEmpty()) {
            try {
                adopt.mark(game, location)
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
}
