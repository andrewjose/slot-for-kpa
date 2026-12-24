package fyi.slot.konkr.saves

/** The outcome of [SaveRestore.restore]. */
internal sealed class RestoreResult {
    /** [keys] are in place. [warning] is set when the adopt marker could not be written
     *  (the next launch may then ask about the folder save). */
    data class Done(val keys: List<SaveKey>, val warning: String? = null) : RestoreResult()

    /** Nothing was changed, or (when [partial]) some files were written; the current save was backed up first. */
    data class Failed(val message: String, val partial: Boolean = false) : RestoreResult()
}

/**
 * Puts a save copy back: back up the current save (reason "restore"), write the candidate's
 * files to the game's location, write the adopt marker, then fire [SaveEvents.restoreDone]
 * (the mirror listens there). Because the current save is backed up first, a restore is itself
 * revertable. Never deletes. Callers run it on MainActivity.gameLoader and not while the game runs.
 *
 * @param adoptMarker writes WP5's marker for the game ("the next launch uses the folder's
 *   save"): for FOLDER/WITH_ROMS `RetroArchStorage.adoptMarker(files, uri, core)`, for
 *   PRIVATE_ONLY it writes the private copy's state-stale marker (`markStateStale`) instead.
 *   It receives the location so it can tell which, and the keys that are in place now (only those extras
 *   are adopted at the next launch); for PRIVATE_ONLY only the ones that were not there before. Called after ALL
 *   the files are in place.
 */
internal class SaveRestore(
    private val backups: BackupsApi,
    private val locator: SaveLocator,
    private val events: SaveEvents,
    private val adoptMarker: (LibraryGame, SaveLocation, List<SaveKey>) -> Unit,
) {
    fun restore(game: LibraryGame, candidate: Candidate, source: SaveSource): RestoreResult {
        if (candidate.key.core != game.core || candidate.key.stem != game.saveStem) {
            return RestoreResult.Failed("the copy belongs to another game")
        }
        val location = try {
            locator.location(game)
        } catch (e: Exception) {
            null
        } ?: return RestoreResult.Failed("no save location for ${game.title}")

        // Fetch BEFORE backing up: taking the backup may prune the very backup being restored.
        val fetched = try {
            source.fetch(candidate)
        } catch (e: Exception) {
            return RestoreResult.Failed("the copy could not be read: ${e.message ?: e.javaClass.simpleName}")
        }
        val allowed = SaveKinds.extsFor(game.core)
        val files = LinkedHashMap<String, ByteArray>()
        for (ext in allowed) {
            val bytes = fetched[ext] ?: continue
            if (bytes.isEmpty() || bytes.size > SaveKinds.MAX_SAVE) continue
            files[ext] = bytes
        }
        // A clock alone is no save; the extras of a core that writes no .srm are.
        if (SaveKinds.mainExts(game.core).none { it in files }) return RestoreResult.Failed("the copy has no save file")
        val main = files[candidate.key.ext] ?: return RestoreResult.Failed("the copy changed since it was listed")
        if (candidate.sha256.isNotEmpty() && sha256Hex(main) != candidate.sha256) {
            return RestoreResult.Failed("the copy changed since it was listed")
        }

        val outcome = try {
            backups.before(game, BackupReason.RESTORE)
        } catch (e: Exception) {
            BackupOutcome.Failed(e.message ?: "backup failed")
        }
        if (outcome is BackupOutcome.Failed) {
            return RestoreResult.Failed("could not back up the current save first: ${outcome.message}")
        }

        val written = ArrayList<SaveKey>()
        val changed = ArrayList<SaveKey>()
        for ((ext, bytes) in files) { // srm first (extsFor order)
            val key = game.key(ext)
            // D1: a download passes the .srm that is here along with a new clock. A file that is right is not written again.
            val same = try {
                location.store.read(location.path(key))?.contentEquals(bytes) == true
            } catch (e: Exception) {
                false
            }
            if (same) {
                written.add(key)
                continue
            }
            // A failed write puts the file's previous content back (no cut-off save is left).
            val error = SaveWrites.replace(location, key, bytes)
            if (error != null) {
                return RestoreResult.Failed("could not write ${key.fileName}: $error", partial = changed.isNotEmpty())
            }
            written.add(key)
            changed.add(key)
        }

        var warning: String? = (outcome as? BackupOutcome.Created)?.warning
        try {
            adoptMarker(game, location, if (location.kind == SaveLocationKind.PRIVATE_ONLY) changed.toList() else written.toList())
        } catch (e: Exception) {
            val w = "the restored save may not be picked up on the next launch: ${e.message}"
            warning = if (warning == null) w else "$warning; $w"
        }
        try {
            events.restoreDone(game, written)
        } catch (e: Exception) {
            // listeners must not throw; a failing one never undoes the restore
        }
        return RestoreResult.Done(written, warning)
    }

    /**
     * Writes only [files] (by extension, never the .srm) beside the game's save, which stays as it is and is not adopted
     * by the next launch: for a save that has an open question. The caller has backed up the current files.
     */
    fun restoreExtras(game: LibraryGame, files: Map<String, ByteArray>): RestoreResult {
        val location = try {
            locator.location(game)
        } catch (e: Exception) {
            null
        } ?: return RestoreResult.Failed("no save location for ${game.title}")
        val allowed = SaveKinds.extsFor(game.core) - SaveKinds.PRIMARY_EXT
        if (files.isEmpty() || files.any { (ext, bytes) -> ext !in allowed || bytes.isEmpty() || bytes.size > SaveKinds.MAX_SAVE }) {
            return RestoreResult.Failed("not a save file of ${game.title}")
        }
        val written = ArrayList<SaveKey>()
        for ((ext, bytes) in files) {
            val key = game.key(ext)
            val error = SaveWrites.replace(location, key, bytes)
            if (error != null) {
                return RestoreResult.Failed("could not write ${key.fileName}: $error", partial = written.isNotEmpty())
            }
            written.add(key)
        }
        try {
            events.restoreDone(game, written)
        } catch (e: Exception) {
            // as above
        }
        return RestoreResult.Done(written)
    }
}
