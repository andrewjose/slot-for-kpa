package fyi.slot.konkr.saves.android

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import fyi.slot.konkr.RetroArchStorage
import fyi.slot.konkr.saves.SaveStore
import fyi.slot.konkr.saves.SaveStorePaths
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/** Document-id helpers that need no Android classes (unit-tested). */
internal object SafIds {
    const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
    private val SD_VOLUME = Regex("[0-9a-fA-F]{4}-[0-9a-fA-F]{4}")

    /**
     * The document id of [path] below [rootId] when it can be built without listing folders:
     * only for ExternalStorageProvider (stable hierarchical ids "primary:Folder/File"), only on
     * the internal volume or an SD card, and only for plain names. Null otherwise (the caller
     * lists folders instead). [path] is "" for the root itself.
     */
    fun directId(authority: String?, rootId: String, path: String): String? {
        if (authority != EXTERNAL_STORAGE) return null
        val volume = rootId.substringBefore(':', "")
        if (volume != "primary" && !volume.matches(SD_VOLUME)) return null
        if (rootId.any { it == '\\' || it.code < 32 } ||
            rootId.split('/').any { it == "." || it == ".." }) return null
        if (path.isEmpty()) return rootId
        if (path.any { it == '\\' || it.code < 32 }) return null
        if (path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return if (rootId.endsWith(":") || rootId.endsWith("/")) rootId + path else "$rootId/$path"
    }

    /** "a/b/c" -> ("a/b", "c"); "c" -> ("", "c"). */
    fun split(path: String): Pair<String, String> {
        val slash = path.lastIndexOf('/')
        return if (slash < 0) "" to path else path.substring(0, slash) to path.substring(slash + 1)
    }
}

/**
 * A [SaveStore] over a SAF tree. [root] is either a tree URI (ACTION_OPEN_DOCUMENT_TREE result) or
 * a document URI inside a tree (the With-the-ROMs folder, the sibling saves folder): the same two
 * shapes RetroArchStorage.rootId accepts. Only DocumentsContract / ContentResolver are used.
 *
 *  - ExternalStorageProvider trees are addressed directly ("primary:Saves/mGBA/Game.srm") so a
 *    folder with every game's saves is never listed to find one file; other providers list.
 *  - SAF renames a clash to "name (1)", so every create is preceded by an exists-check and the
 *    name the provider returned is verified.
 *  - Writes open the file with mode "wt" and are read back. SAF has no rename, so a write that
 *    fails half-way can leave a short file: callers back the old one up first.
 *  - mtime comes from COLUMN_LAST_MODIFIED (0 when the provider has none). [setMtime] stays false.
 *  - Never deletes except [deleteTree] under "_backups/", plus the empty entry that a create that the
 *    provider renamed left behind (it was created a moment ago by this call).
 *
 * Calls block; run them on MainActivity.gameLoader. Provider failures surface as [IOException].
 */
internal class SafSaveStore(
    private val resolver: ContentResolver,
    private val root: Uri,
) : SaveStore {
    override val identity: String = root.toString()
    private val authority: String? = root.authority
    private val rootId: String = RetroArchStorage.rootId(root)

    /**
     * The provider's folder listing is known to be complete: ExternalStorageProvider on the internal volume or an SD
     * card, and no other.
     */
    val listsWhole: Boolean get() = SafIds.directId(authority, rootId, "") != null

    private class Doc(
        val id: String,
        val uri: Uri,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val mtime: Long,
    )

    private class Lookup(val doc: Doc?, val definitelyMissing: Boolean)

    private fun docUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(root, id)

    private fun rootDoc(): Doc = Doc(rootId, docUri(rootId), "", true, 0L, 0L)

    private fun row(c: Cursor): Doc? {
        val id = c.getString(0) ?: return null
        val name = c.getString(1) ?: return null
        val dir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
        val size = if (c.isNull(3)) 0L else c.getLong(3)
        val mtime = if (c.isNull(4)) 0L else c.getLong(4)
        return Doc(id, docUri(id), name, dir, if (dir) 0L else size, mtime)
    }

    private fun queryUri(uri: Uri, id: String): Lookup = try {
        val doc = resolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            if (c.moveToFirst()) row(c) else null
        }
        // An empty answer is not proof of absence on every provider: the caller lists then.
        Lookup(doc, false)
    } catch (e: FileNotFoundException) {
        Lookup(null, true)
    } catch (e: IllegalArgumentException) {
        // ExternalStorageProvider wraps a missing child in an IllegalArgumentException.
        Lookup(null, RetroArchStorage.isMissingDirectDocument(e, id))
    }

    private fun children(id: String): List<Doc> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(root, id)
        val out = ArrayList<Doc>()
        val cursor = resolver.query(uri, COLUMNS, null, null, null)
            ?: throw IOException("cannot list the folder")
        cursor.use { c ->
            while (c.moveToNext()) row(c)?.let { out.add(it) }
        }
        return out
    }

    /** The document at [path] (a file or a folder), or null when it does not exist. */
    private fun resolve(path: String): Doc? {
        if (path.isEmpty()) return rootDoc()
        val id = SafIds.directId(authority, rootId, path)
        if (id != null) {
            val found = queryUri(docUri(id), id)
            if (found.doc != null) return found.doc
            if (found.definitelyMissing) return null
        }
        var current = rootDoc()
        for (segment in path.split('/')) {
            if (!current.isDir) return null
            current = children(current.id).firstOrNull { it.name == segment } ?: return null
        }
        return current
    }

    private fun fail(what: String, e: RuntimeException): IOException =
        IOException("$what: ${e.message ?: e.javaClass.simpleName}", e)

    /** The document URI of [path] inside this tree (for pointing a setting at a folder), or null. */
    fun documentUri(path: String): Uri? {
        SaveStorePaths.normalize(path)
        return try {
            resolve(path)?.uri
        } catch (e: IOException) {
            null
        } catch (e: RuntimeException) {
            null
        }
    }

    override fun list(dir: String): List<SaveStore.Entry> {
        SaveStorePaths.normalize(dir)
        try {
            val folder = resolve(dir) ?: return emptyList()
            if (!folder.isDir) return emptyList()
            return children(folder.id)
                .map { SaveStore.Entry(it.name, it.isDir, it.size, it.mtime) }
                .sortedBy { it.name }
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw fail("cannot list $dir", e)
        }
    }

    private fun readUri(uri: Uri, limit: Int): ByteArray? {
        val stream: InputStream? = try {
            resolver.openInputStream(uri)
        } catch (e: FileNotFoundException) {
            return null
        }
        if (stream == null) throw IOException("cannot open the file")
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            var tooBig = false
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > limit) {
                    tooBig = true
                    break
                }
                out.write(buffer, 0, n)
            }
            if (tooBig) null else out.toByteArray()
        }
    }

    override fun read(path: String, limit: Int): ByteArray? {
        SaveStorePaths.normalize(path)
        try {
            val doc = resolve(path) ?: return null
            if (doc.isDir) return null
            if (doc.size > limit) return null
            return readUri(doc.uri, limit)
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw fail("cannot read $path", e)
        }
    }

    /**
     * H7: returns only once the bytes are on the storage, not just in Android's memory: the cloud sync then stores
     * that this device has them, and a battery that dies in between would leave the old file (or half of one) here
     * next to a record that says otherwise.
     */
    private fun writeTo(uri: Uri, bytes: ByteArray, path: String) {
        val file = resolver.openFileDescriptor(uri, "wt") ?: throw IOException("cannot open $path for writing")
        file.use {
            // Not closed by itself: the descriptor is still needed for the sync, and [file] closes it.
            val out = FileOutputStream(it.fileDescriptor)
            out.write(bytes)
            out.flush()
            try {
                Os.fsync(it.fileDescriptor)
            } catch (e: ErrnoException) {
                // A provider that hands out a pipe (a network folder) has nothing to sync; anything else is a failed write.
                if (e.errno != OsConstants.EINVAL && e.errno != OsConstants.ENOTSUP && e.errno != OsConstants.EROFS) {
                    throw IOException("$path could not be stored: ${e.message}", e)
                }
            }
        }
        val back = readUri(uri, bytes.size)
        if (back == null || !back.contentEquals(bytes)) throw IOException("$path did not read back the same")
    }

    override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean {
        require(path.isNotEmpty()) { "empty path" }
        SaveStorePaths.normalize(path)
        try {
            val existing = resolve(path)
            if (existing != null) {
                if (existing.isDir) throw IOException("is a folder: $path")
                if (createOnly) return false
                writeTo(existing.uri, bytes, path)
                return true
            }
            val (parent, name) = SafIds.split(path)
            val folder = ensureDir(parent)
            val created = DocumentsContract.createDocument(resolver, folder.uri, MIME_FILE, name)
                ?: throw IOException("cannot create $path")
            val actual = queryUri(created, "").doc?.name
            if (actual != null && actual != name) {
                // The provider renamed it ("name (1)"): something with this name exists that the
                // lookup did not see. Remove the empty entry made a moment ago and report.
                try {
                    DocumentsContract.deleteDocument(resolver, created)
                } catch (e: Exception) {
                    // best effort
                }
                throw IOException("$path already exists in a form the provider hides")
            }
            writeTo(created, bytes, path)
            return true
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw fail("cannot write $path", e)
        }
    }

    private fun ensureDir(dir: String): Doc {
        if (dir.isEmpty()) return rootDoc()
        val existing = resolve(dir)
        if (existing != null) {
            if (existing.isDir) return existing
            throw IOException("not a folder: $dir")
        }
        val (parent, name) = SafIds.split(dir)
        val folder = ensureDir(parent)
        val created = DocumentsContract.createDocument(
            resolver, folder.uri, DocumentsContract.Document.MIME_TYPE_DIR, name,
        ) ?: throw IOException("cannot create folder $dir")
        val made = queryUri(created, "").doc
        if (made != null && made.name != name) {
            try {
                DocumentsContract.deleteDocument(resolver, created)
            } catch (e: Exception) {
                // best effort
            }
            throw IOException("cannot create folder $dir")
        }
        return made ?: Doc(DocumentsContract.getDocumentId(created), created, name, true, 0L, 0L)
    }

    override fun mkdirs(dir: String): Boolean {
        SaveStorePaths.normalize(dir)
        return try {
            ensureDir(dir)
            true
        } catch (e: IOException) {
            false
        } catch (e: RuntimeException) {
            false
        }
    }

    override fun exists(path: String): Boolean {
        SaveStorePaths.normalize(path)
        try {
            return resolve(path) != null
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw fail("cannot look up $path", e)
        }
    }

    override fun stat(path: String): SaveStore.Entry? {
        SaveStorePaths.normalize(path)
        if (path.isEmpty()) return SaveStore.Entry("", true, 0, 0)
        try {
            val doc = resolve(path) ?: return null
            return SaveStore.Entry(doc.name, doc.isDir, doc.size, doc.mtime)
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw fail("cannot look up $path", e)
        }
    }

    override fun deleteTree(path: String): Boolean {
        SaveStorePaths.requireBackupsPath(path)
        try {
            val doc = resolve(path) ?: return false
            return DocumentsContract.deleteDocument(resolver, doc.uri)
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw fail("cannot remove $path", e)
        }
    }

    private companion object {
        const val MIME_FILE = "application/octet-stream"
        val COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
    }
}
