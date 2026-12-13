package fyi.slot.konkr.saves.testutil

import fyi.slot.konkr.saves.AdoptMarker
import fyi.slot.konkr.saves.ArchiveManifest
import fyi.slot.konkr.saves.BackupId
import fyi.slot.konkr.saves.BackupInfo
import fyi.slot.konkr.saves.BackupOutcome
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.BackupsApi
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.SaveEvents
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.SaveLocation
import fyi.slot.konkr.saves.SaveLocator
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun testGame(
    file: String,
    core: String,
    stem: String = file.substringBeforeLast('.'),
    platform: String = "GBA",
    uri: String = "content://roms/$file",
): LibraryGame = LibraryGame(uri, file, file.substringAfterLast('.').lowercase(), platform, core, stem)

/** A locator whose answers the test can change between export and import. */
internal class FakeLocator : SaveLocator {
    val map = HashMap<String, SaveLocation>()
    override fun location(game: LibraryGame): SaveLocation? = map[game.uri]
}

/** Records calls; [outcome] decides per game; remembers what the destination held when asked. */
internal class FakeBackups(
    private val peek: (LibraryGame) -> ByteArray? = { null },
) : BackupsApi {
    val calls = ArrayList<Pair<LibraryGame, BackupReason>>()
    val seenAtCall = HashMap<String, ByteArray?>()
    var outcome: (LibraryGame) -> BackupOutcome = { BackupOutcome.NothingToBackUp }

    override fun before(game: LibraryGame, reason: BackupReason, label: String?): BackupOutcome {
        calls.add(game to reason)
        seenAtCall[game.uri] = peek(game)
        return outcome(game)
    }

    override fun list(game: LibraryGame): List<BackupInfo> = emptyList()
    override fun read(id: BackupId): Map<String, ByteArray>? = null
    override fun rename(id: BackupId, label: String): Boolean = false
    override fun delete(id: BackupId): Boolean = false
}

internal class RecordingEvents : SaveEvents {
    val imported = ArrayList<Pair<LibraryGame, List<SaveKey>>>()
    override fun importDone(game: LibraryGame, keys: List<SaveKey>) {
        imported.add(game to keys)
    }
}

internal class RecordingAdopt : AdoptMarker {
    val marked = ArrayList<Pair<LibraryGame, SaveLocation>>()
    /** The keys each [mark] call was given, in the same order as [marked]. */
    val writtenKeys = ArrayList<List<SaveKey>>()
    var failWith: Exception? = null
    override fun mark(game: LibraryGame, location: SaveLocation, written: List<SaveKey>) {
        failWith?.let { throw it }
        marked.add(game to location)
        writtenKeys.add(written)
    }
}

/** A zip made by hand, so tests can put in names and manifests the writer would never produce. */
internal fun rawZip(files: List<Pair<String, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        for ((name, bytes) in files) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

internal fun opener(zip: ByteArray): () -> InputStream = { ByteArrayInputStream(zip) }

internal fun manifestBytes(m: ArchiveManifest): ByteArray = m.toJson().toByteArray(Charsets.UTF_8)
