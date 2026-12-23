package fyi.slot.konkr.saves.android

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.Systems
import fyi.slot.konkr.saves.SaveNameMove
import fyi.slot.konkr.saves.SaveNameMoves
import fyi.slot.konkr.saves.cloud.RomIdentity
import fyi.slot.konkr.saves.cloud.RomIdentityCache
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * The Android facts for [SaveNameMoves]. Reads only; runs on the library scanner.
 *
 * @param coreForUri `nativeCoreForUri`.
 * @param rowMoves `nativeSaveNamesMoved(filesDir, libraryJson)`.
 */
internal class AndroidSaveNameMoves(
    private val context: Context,
    private val coreForUri: (String) -> String,
    private val rowMoves: (libraryJson: String) -> String,
) {
    /**
     * The rows to move for [gamesJson], the result of a scan of [roots] (every chosen ROM folder).
     * Nothing when the scan was cut short ([truncated]), a folder cannot be opened, or anything fails.
     */
    fun plan(gamesJson: String, roots: List<String>, truncated: Boolean): List<SaveNameMove> = try {
        if (truncated) emptyList() else find(gamesJson, roots)
    } catch (e: Exception) {
        Log.w(TAG, "Moved ROMs not looked for", e)
        emptyList()
    }

    private fun find(gamesJson: String, roots: List<String>): List<SaveNameMove> {
        val array = JSONArray(gamesJson)
        val entries = LibraryCache.parse(
            array,
            coreFolder = { uri, ext -> Systems.coreFolder(coreForUri(uri), ext) },
            saveStem = { _, _, stem -> stem },
            onePerStem = false,
        )
        val moves = SaveNameMoves.parse(rowMoves(SaveNameMoves.libraryJson(entries)))
        if (moves.isEmpty()) return emptyList()
        val trees = roots.map { Uri.parse(it) }
        if (!trees.all { readable(it) && exists(DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it))) }) {
            return emptyList()
        }
        val library = HashMap<String, String>()
        for (i in 0 until array.length()) {
            val game = array.optJSONObject(i) ?: continue
            library[game.optString("uri")] = game.optString("filename")
        }
        val cache = RomIdentityCache(File(context.filesDir, "SaveCloud/states/rom-identity.tsv"))
        val mounted = context.getSystemService(StorageManager::class.java).storageVolumes
            .filter { it.state == Environment.MEDIA_MOUNTED || it.state == Environment.MEDIA_MOUNTED_READ_ONLY }
            .mapNotNullTo(HashSet()) { it.uuid }
        return SaveNameMoves.accept(moves, library, object : SaveNameMoves.Roms {
            override fun stillThere(oldUri: String): Boolean {
                val uri = Uri.parse(oldUri)
                val tree = DocumentsContract.buildTreeDocumentUri(uri.authority, DocumentsContract.getTreeDocumentId(uri))
                return tree in trees && exists(uri)
            }

            override fun storageMissing(oldUri: String): Boolean {
                val uri = Uri.parse(oldUri)
                return SaveNameMoves.volumeMissing(uri.authority, DocumentsContract.getTreeDocumentId(uri), mounted)
            }

            override fun cachedIdentity(oldUri: String): String? = cache.lastKnown(oldUri)

            override fun identity(newUri: String): String? {
                val game = entries.firstOrNull { it.uri == newUri } ?: return null
                return identify(Uri.parse(newUri), newUri, game.romExt)
            }
        })
    }

    private fun readable(tree: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }

    private fun exists(document: Uri): Boolean = try {
        context.contentResolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.moveToFirst() } == true
    } catch (e: Exception) {
        false
    }

    /** [RomIdentity] of a ROM document, as the states code computes it; nothing is cached. */
    private fun identify(uri: Uri, rawUri: String, ext: String): String? = try {
        var size = -1L
        var mtime = 0L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use {
            if (it.moveToFirst()) {
                if (!it.isNull(0)) size = it.getLong(0)
                if (it.columnCount > 1 && !it.isNull(1)) mtime = it.getLong(1)
            }
        }
        RomIdentity.identify(
            rawUri, ext, size, mtime, null,
            open = { context.contentResolver.openInputStream(uri) ?: throw IOException("cannot open the ROM") },
            readAt = { offset, len ->
                val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("cannot open the ROM")
                pfd.use { fd ->
                    FileInputStream(fd.fileDescriptor).use { input ->
                        val channel = input.channel
                        val buf = java.nio.ByteBuffer.allocate(minOf(len.toLong(), channel.size() - offset).toInt().coerceAtLeast(0))
                        while (buf.hasRemaining()) {
                            if (channel.read(buf, offset + buf.position()) < 0) throw IOException("short read")
                        }
                        buf.array()
                    }
                }
            },
        )
    } catch (e: Exception) {
        Log.w(TAG, "ROM identity not read", e)
        null
    }

    private companion object {
        const val TAG = "SlotSaves"
    }
}
