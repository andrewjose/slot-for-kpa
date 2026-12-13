package fyi.slot.konkr.saves

import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * A folder with RetroArch-style saves sitting beside ROMs (no core folder): [dir] inside [store].
 * [romUris] are the document URIs of the library games whose ROM sits in this very folder (same
 * tree, same dir); a loose save only ever matches one of those (review N1).
 */
internal class LooseFolder(val store: SaveStore, val dir: String, val romUris: Set<String>) {
    /** True when [game]'s ROM sits in this folder. */
    fun holds(game: LibraryGame): Boolean = game.uri in romUris
}

/** One state file of a game. [fileName] is "Game.state.auto" or "Game.state1". */
internal class StateData(val fileName: String, val bytes: ByteArray, val mtime: Long)

/** Where a game's states are; only asked when states are exported. */
internal fun interface StateProvider {
    fun states(game: LibraryGame): List<StateData>
}

internal data class ExportOptions(val includeStates: Boolean = false)

internal data class ExportResult(
    val saves: Int,
    val states: Int,
    val bytes: Long,
    val fromFolder: Int,
    val fromLoose: Int,
    val fromPrivate: Int,
    /** Loose files whose name fits several games: left out, never guessed. */
    val ambiguousLoose: List<String>,
    /** Everything else worth telling the player (unreadable, too large, unsafe name). */
    val warnings: List<String>,
    val manifest: ArchiveManifest,
)

/**
 * Writes the saves of every library game to a zip. Per game and file the source is, in order:
 * the game's location (its core folder), a loose save beside the ROMs, the app's private working
 * copy. Saves only unless [ExportOptions.includeStates]. Reads only; changes nothing.
 *
 * @param saveNamesTsv the text of Saves/SaveNames.tsv, stored as information.
 */
internal class SaveExporter(
    private val index: LibraryIndex,
    private val locator: SaveLocator,
    private val clock: () -> Long,
    private val appVersion: String,
    private val deviceName: String,
    private val saveNamesTsv: () -> String? = { null },
    private val loose: List<LooseFolder> = emptyList(),
    private val states: StateProvider? = null,
) {
    private class Found(val bytes: ByteArray, val mtime: Long, val source: String)

    private class LooseFile(val store: SaveStore, val path: String, val mtime: Long)

    fun export(out: OutputStream, options: ExportOptions = ExportOptions()): ExportResult {
        val warnings = ArrayList<String>()
        val ambiguous = ArrayList<String>()
        val looseFiles = scanLoose(ambiguous, warnings)
        val writer = SaveArchiveWriter(out)
        writer.addSaveNames(saveNamesTsv() ?: "")
        var saves = 0
        var stateCount = 0
        var bytes = 0L
        var fromFolder = 0
        var fromLoose = 0
        var fromPrivate = 0
        val includeStates = options.includeStates && states != null

        for (game in index.games) {
            val location = try {
                locator.location(game)
            } catch (e: Exception) {
                null
            }
            if (location == null) {
                warnings.add("${game.title}: no save location, skipped")
                continue
            }
            for (key in game.allKeys()) {
                val found = find(game, key, location, looseFiles, warnings) ?: continue
                if (found.bytes.isEmpty()) continue
                if (!writer.addSave(key, found.bytes, found.mtime, found.source, game.platform, game.filename)) {
                    warnings.add("${key.path}: not exported (unsafe or duplicate name)")
                    continue
                }
                saves++
                bytes += found.bytes.size
                when (found.source) {
                    "folder" -> fromFolder++
                    "loose" -> fromLoose++
                    else -> fromPrivate++
                }
            }
            if (includeStates) {
                val list = try {
                    states!!.states(game)
                } catch (e: Exception) {
                    warnings.add("${game.title}: states could not be read")
                    emptyList()
                }
                for (state in list) {
                    if (writer.addState(game.core, state.fileName, state.bytes, state.mtime, game.platform, game.filename)) {
                        stateCount++
                        bytes += state.bytes.size
                    } else {
                        warnings.add("${game.core}/${state.fileName}: state not exported")
                    }
                }
            }
        }
        val manifest = writer.finish(
            SaveArchiveWriter.isoTime(clock()), appVersion, deviceName, includeStates,
        )
        return ExportResult(saves, stateCount, bytes, fromFolder, fromLoose, fromPrivate, ambiguous, warnings, manifest)
    }

    private fun find(
        game: LibraryGame,
        key: SaveKey,
        location: SaveLocation,
        looseFiles: Map<String, LooseFile>,
        warnings: MutableList<String>,
    ): Found? {
        val tag = if (location.kind == SaveLocationKind.PRIVATE_ONLY) "private" else "folder"
        try {
            val path = location.path(key)
            val bytes = location.store.read(path)
            if (bytes != null) return Found(bytes, location.store.stat(path)?.mtime ?: 0L, tag)
            if (location.store.exists(path)) {
                warnings.add("${key.path}: too large or unreadable, skipped")
                return null
            }
        } catch (e: IOException) {
            warnings.add("${key.path}: could not be read (${e.message})")
            return null
        } catch (e: IllegalArgumentException) {
            warnings.add("${key.path}: unsafe path, skipped")
            return null
        }
        looseFiles[looseKey(game, key.ext)]?.let { file ->
            try {
                val bytes = file.store.read(file.path)
                if (bytes != null) return Found(bytes, file.mtime, "loose")
                warnings.add("${file.path}: too large or unreadable, skipped")
            } catch (e: IOException) {
                warnings.add("${file.path}: could not be read (${e.message})")
            }
        }
        val priv = File(location.privateDir, key.fileName)
        if (priv.isFile) {
            if (priv.length() > SaveKinds.MAX_SAVE) {
                warnings.add("${key.path}: private copy too large, skipped")
                return null
            }
            try {
                return Found(priv.readBytes(), priv.lastModified(), "private")
            } catch (e: IOException) {
                warnings.add("${key.path}: private copy could not be read (${e.message})")
            }
        }
        return null
    }

    private fun looseKey(game: LibraryGame, ext: String): String = game.uri + "|" + ext

    /** Loose saves beside the ROMs, matched to library games; ambiguous names are reported only. */
    private fun scanLoose(ambiguous: MutableList<String>, warnings: MutableList<String>): Map<String, LooseFile> {
        val found = LinkedHashMap<String, LooseFile>()
        for (folder in loose) {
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
                // A name that fits games only in other folders is not this folder's save.
                if (match.games.isEmpty()) continue
                if (match.games.size != 1) {
                    ambiguous.add(path)
                    continue
                }
                val game = match.games[0]
                if (match.ext !in SaveKinds.extsFor(game.core)) continue
                found.putIfAbsent(looseKey(game, match.ext), LooseFile(folder.store, path, entry.mtime))
            }
        }
        return found
    }
}
