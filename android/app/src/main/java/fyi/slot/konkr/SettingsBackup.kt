package fyi.slot.konkr

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import fyi.slot.konkr.SlotLog as Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Copies slot.'s settings and controls files before a version switch, so an
 * older version that drops settings only a newer one knows cannot cost the
 * player their setup: the copies are timestamped and never overwritten.
 *
 * Two places: filesDir/backups (always; private, survives the update because
 * the package stays) and `backups/` inside the chosen save folder (best
 * effort; readable from a file manager). The newest KEEP of each are kept.
 */
internal object SettingsBackup {
    private const val TAG = "SlotBackup"
    const val FOLDER = "backups"
    private const val KEEP = 10 * 2 // ten switches, two files each
    private val FILES = listOf(SlotOrientation.SETTINGS_FILE, "slot-konkr-controls.json")

    internal data class Result(val copied: Int, val folderCopied: Boolean)

    /** Throws when the private copy cannot be made: the caller must not go on. */
    fun run(context: Context, saveTree: Uri?, now: Long = System.currentTimeMillis()): Result {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val dir = File(context.filesDir, FOLDER).apply { mkdirs() }
        var copied = 0
        val written = ArrayList<Pair<String, File>>()
        for (name in FILES) {
            val source = File(context.filesDir, name)
            if (!source.isFile) continue
            val target = File(dir, PreviousVersions.backupName(stamp, name))
            source.copyTo(target, overwrite = false)
            require(target.length() == source.length()) { "Backup of $name is short" }
            written.add(name to target)
            copied++
        }
        PreviousVersions.prune(dir.list()?.toList().orEmpty(), KEEP).forEach { File(dir, it).delete() }
        val folderCopied = saveTree != null && written.isNotEmpty() && copyToFolder(context, saveTree, written)
        Log.i(TAG, "Settings backup before a version switch: $copied files, save folder=$folderCopied")
        return Result(copied, folderCopied)
    }

    private fun copyToFolder(context: Context, tree: Uri, files: List<Pair<String, File>>): Boolean = try {
        val resolver = context.contentResolver
        // The folder itself, also when it is a folder inside a tree (saves/ next to the games).
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, RetroArchStorage.rootId(tree))
        val folder = child(context, tree, root, FOLDER)
            ?: DocumentsContract.createDocument(resolver, root, DocumentsContract.Document.MIME_TYPE_DIR, FOLDER)
            ?: error("No backups folder")
        val stamp = files.first().second.name.substring(0, 15)
        for ((name, file) in files) {
            val target = DocumentsContract.createDocument(resolver, folder, "application/json",
                PreviousVersions.backupName(stamp, name)) ?: error("No backup document")
            resolver.openOutputStream(target, "wt")?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("No backup stream")
        }
        true
    } catch (error: Exception) {
        Log.w(TAG, "Couldn't copy the backup to the save folder", error)
        false
    }

    private fun child(context: Context, tree: Uri, parent: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,
            DocumentsContract.getDocumentId(parent))
        context.contentResolver.query(children, arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == name) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                }
            }
        }
        return null
    }
}
