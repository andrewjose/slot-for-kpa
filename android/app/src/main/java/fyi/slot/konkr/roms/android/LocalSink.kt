package fyi.slot.konkr.roms.android

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import fyi.slot.konkr.roms.FileLocalSink
import fyi.slot.konkr.roms.LocalSink
import fyi.slot.konkr.roms.RomFiles
import fyi.slot.konkr.roms.RomReadHandle
import fyi.slot.konkr.roms.RomTargets
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * The SAF backend of [LocalSink] (40-app.md 6.5): one folder of a granted document tree. [dirs] are the folders under
 * the tree root, created on demand by the first write. Thin glue over [DocumentsContract]; every rule (part names,
 * replace order, crash repair) is the one [FileLocalSink] implements and its tests cover. Not unit-testable off the
 * device (no Android classes locally).
 */
internal class SafLocalSink(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val dirs: List<String>,
) : LocalSink {
    private var folder: Uri? = null

    private fun rootDoc(): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    /** The id and size of the child called [name] under [parent], or null. */
    private fun findChild(parent: Uri, name: String): Pair<Uri, Long>? {
        val parentId = DocumentsContract.getDocumentId(parent)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val c = resolver.query(children, cols, null, null, null) ?: return null
        // Case-insensitive like the planner (romKey): an exact name wins, else the first that differs only in case,
        // so an UPDATE of Game.chd replaces a local game.chd instead of creating a second file.
        var loose: Pair<Uri, Long>? = null
        c.use {
            while (it.moveToNext()) {
                val n = it.getString(1) ?: continue
                if (n == name) {
                    val size = if (it.isNull(2)) -1L else it.getLong(2)
                    return DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0)) to size
                }
                if (loose == null && n.equals(name, ignoreCase = true)) {
                    val size = if (it.isNull(2)) -1L else it.getLong(2)
                    loose = DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0)) to size
                }
            }
        }
        return loose
    }

    /** The target folder, walking [dirs] from the tree root; created when [create] is true. */
    private fun folder(create: Boolean): Uri? {
        folder?.let { return it }
        var cur = rootDoc()
        for (d in dirs) {
            val hit = findChild(cur, d)
            cur = if (hit != null) {
                hit.first
            } else {
                if (!create) return null
                DocumentsContract.createDocument(resolver, cur, DocumentsContract.Document.MIME_TYPE_DIR, d)
                    ?: throw IOException("cannot create the folder $d")
            }
        }
        folder = cur
        return cur
    }

    private fun child(name: String): Pair<Uri, Long>? {
        val f = folder(false) ?: return null
        return findChild(f, name)
    }

    override fun exists(name: String): Boolean = child(name) != null

    override fun size(name: String): Long = child(name)?.second ?: -1L

    override fun openAppend(name: String): OutputStream {
        val existing = child(name)?.first
        val uri = existing ?: run {
            val f = folder(true) ?: throw IOException("no folder")
            DocumentsContract.createDocument(resolver, f, "application/octet-stream", name)
                ?: throw IOException("cannot create $name")
        }
        return resolver.openOutputStream(uri, "wa") ?: throw IOException("cannot open $name for writing")
    }

    override fun openRead(name: String): RomReadHandle? {
        val uri = child(name)?.first ?: return null
        val pfd: ParcelFileDescriptor = resolver.openFileDescriptor(uri, "r") ?: return null
        val input = FileInputStream(pfd.fileDescriptor)
        val ch: FileChannel = input.channel
        val len = pfd.statSize
        return object : RomReadHandle {
            override val size: Long = if (len >= 0) len else ch.size()
            override fun readAt(offset: Long, length: Int): ByteArray {
                val buf = ByteBuffer.allocate(length)
                var pos = offset
                while (buf.hasRemaining()) {
                    val n = ch.read(buf, pos)
                    if (n < 0) throw IOException("short read")
                    pos += n
                }
                return buf.array()
            }
            override fun close() {
                try { input.close() } catch (_: IOException) {}
                try { pfd.close() } catch (_: IOException) {}
            }
        }
    }

    private fun rename(uri: Uri, newName: String): Uri =
        DocumentsContract.renameDocument(resolver, uri, newName) ?: throw IOException("cannot rename to $newName")

    private fun remove(uri: Uri) {
        if (!DocumentsContract.deleteDocument(resolver, uri)) throw IOException("cannot delete")
    }

    override fun finish(partName: String, finalName: String, replace: Boolean) {
        val part = child(partName)?.first ?: throw IOException("the part file is missing")
        val target = child(finalName)?.first
        if (target == null) {
            rename(part, finalName)
            return
        }
        if (!replace) throw IOException("the target already exists")
        val oldName = RomTargets.oldName(finalName)
        child(oldName)?.first?.let { remove(it) }
        val old = rename(target, oldName)
        try {
            rename(part, finalName)
        } catch (e: IOException) {
            try { rename(old, finalName) } catch (_: IOException) {}
            throw e
        }
        remove(old)
    }

    override fun delete(name: String) {
        child(name)?.first?.let { remove(it) }
    }

    override fun repair(finalName: String): Boolean {
        val old = child(RomTargets.oldName(finalName))?.first ?: return false
        return if (child(finalName) == null) {
            rename(old, finalName)
            true
        } else {
            remove(old)
            true
        }
    }

    /** Free space of the volume this tree lives on, from the document id (`primary:path` or `<uuid>:path`), else -1. */
    override fun freeBytes(): Long {
        return try {
            val id = DocumentsContract.getTreeDocumentId(tree)
            val volume = id.substringBefore(':')
            val rel = id.substringAfter(':', "")
            val base = if (volume == "primary") Environment.getExternalStorageDirectory() else File("/storage/$volume")
            var d: File? = if (rel.isEmpty()) base else File(base, rel)
            while (d != null && !d.exists()) d = d.parentFile
            if (d == null) -1L else StatFs(d.path).availableBytes
        } catch (e: Exception) {
            -1L
        }
    }
}

/** Hands out the File sink for plain paths and the SAF sink for `content://` targets ([RomTargets]). */
internal class AndroidRomFiles(private val context: Context) : RomFiles {
    override fun sinkFor(target: String): LocalSink {
        val t = RomTargets.parse(target)
        if (!t.saf) return FileLocalSink(File(t.root))
        val dirs = if (t.dir.isEmpty()) emptyList() else t.dir.split('/').filter { it.isNotEmpty() }
        return SafLocalSink(context.contentResolver, Uri.parse(t.root), dirs)
    }

    override fun mtimeOf(target: String): Long {
        val t = try { RomTargets.parse(target) } catch (e: IllegalArgumentException) { return 0L }
        if (!t.saf) return File(target).lastModified()
        return try {
            val tree = Uri.parse(t.root)
            var cur = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val segs = t.rel.split('/').filter { it.isNotEmpty() }
            for ((i, seg) in segs.withIndex()) {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(cur))
                val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                var next: Uri? = null
                var mtime = 0L
                context.contentResolver.query(children, cols, null, null, null)?.use {
                    while (it.moveToNext()) {
                        val n = it.getString(1) ?: continue
                        val exact = n == seg
                        if (exact || (next == null && n.equals(seg, ignoreCase = true))) {
                            next = DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0))
                            mtime = if (it.isNull(2)) 0L else it.getLong(2)
                            if (exact) break
                        }
                    }
                }
                cur = next ?: return 0L
                if (i == segs.size - 1) return mtime
            }
            0L
        } catch (e: Exception) {
            0L
        }
    }
}
