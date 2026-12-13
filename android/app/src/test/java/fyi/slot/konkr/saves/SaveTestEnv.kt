package fyi.slot.konkr.saves

import org.junit.rules.TemporaryFolder
import java.io.File

/** A locator that always answers [location] (or null), so a test can move the save folder. */
internal class FixedLocator(var location: SaveLocation?) : SaveLocator {
    override fun location(game: LibraryGame): SaveLocation? = location
}

/** A scratch install: save folder, private Saves/<Core>, backups root, mirror and index. */
internal class SaveTestEnv(tmp: TemporaryFolder, kind: SaveLocationKind = SaveLocationKind.FOLDER) {
    val game = LibraryGame("content://rom/Game.gba", "Game.gba", "gba", "GBA", "mGBA", "Game")
    val folderRoot: File = tmp.newFolder("saves")
    val privateDir: File = tmp.newFolder("files", "Saves", "mGBA")
    val folderStore = FileSaveStore(folderRoot)
    val location = SaveLocation(folderStore, "mGBA", privateDir, kind)
    val locator = FixedLocator(location)
    val backupsRoot: File = tmp.newFolder("backups-root")
    val backupsStore = FileSaveStore(backupsRoot)
    val mirrorStore = FileSaveStore(tmp.newFolder("SaveMirror"))
    val index = SaveIndex.open(File(tmp.newFolder("SaveIndex"), "index.tsv"))

    var now = 1_800_000_000_000L
    val clock: () -> Long = { now.also { now += 5_000 } }

    fun backups(keepAuto: Int = 10, maxBytes: Long = SaveBackups.MAX_AUTO_BYTES) =
        SaveBackups(backupsStore, locator, clock, keepAuto, maxBytes)

    fun mirror() = SaveMirror(mirrorStore, index, clock)

    fun putFolder(ext: String, text: String) {
        folderStore.write("mGBA/Game.$ext", text.toByteArray())
    }

    fun putPrivate(ext: String, text: String) {
        File(privateDir, "Game.$ext").writeBytes(text.toByteArray())
    }

    fun folderText(ext: String): String? = folderStore.read("mGBA/Game.$ext")?.let { String(it) }
}
