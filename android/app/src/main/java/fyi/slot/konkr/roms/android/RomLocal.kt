package fyi.slot.konkr.roms.android

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import fyi.slot.konkr.RomFolders
import fyi.slot.konkr.roms.RomLocalFile
import fyi.slot.konkr.roms.RomPartSweep
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomTargets
import fyi.slot.konkr.roms.ROM_SLOT_SYSTEMS
import fyi.slot.konkr.roms.romFolderFor
import java.io.File
import java.util.Locale

/**
 * Where one system's ROMs live on this device. [tree] is a granted document tree (a system's own ROM folder or an
 * All Systems folder), [prefix] the sub-folder of it that holds the system ("" for the system's own folder),
 * [filePath] the real folder when `MANAGE_EXTERNAL_STORAGE` is granted and the tree is a real path (40-app.md 6.5:
 * the File form is used then, else SAF).
 */
internal class RomSystemFolder(val dir: String, val tree: String, val prefix: String, val filePath: File?) {
    /** The target string ([RomTargets]) of the file [rest] (the server path without its first segment). */
    fun target(rest: String): String {
        // Server paths become local paths here: never one that could leave the folder (FIX-KOTLIN G).
        require(RomSyncPlan.safePath(rest)) { "unsafe path" }
        val fp = filePath
        if (fp != null) return RomTargets.file(File(fp, rest).path)
        val rel = if (prefix.isEmpty()) rest else "$prefix/$rest"
        return RomTargets.saf(tree, rel)
    }
}

/**
 * Local file access of ROM Sync (thin Android glue; CI-unverified): finds each system's folder, lists its files for
 * the planner, renames and deletes. Every function works on the target strings of [RomTargets] (a real path, or
 * `content://tree` + newline + relative path), except [delete], which also takes a plain document uri.
 */
internal object RomLocal {
    private val DIRS: List<String> = ROM_SLOT_SYSTEMS.sorted()

    /** The real folder of a tree uri, only when the app may use File paths for it. */
    fun treeFile(tree: Uri): File? {
        if (Build.VERSION.SDK_INT < 30 || !Environment.isExternalStorageManager()) return null
        return try {
            val id = DocumentsContract.getTreeDocumentId(tree)
            val volume = id.substringBefore(':')
            val rel = id.substringAfter(':', "")
            val base = if (volume == "primary") Environment.getExternalStorageDirectory() else File("/storage/$volume")
            val f = if (rel.isEmpty()) base else File(base, rel)
            if (f.isDirectory) f else null
        } catch (e: Exception) {
            null
        }
    }

    fun canRead(ctx: Context, tree: String): Boolean {
        val t = Uri.parse(tree)
        return ctx.contentResolver.persistedUriPermissions.any { it.uri == t && it.isReadPermission }
    }

    /** (document id, display name, is directory, size, last modified ms) of the children of [parentId]. */
    private class Child(val id: String, val name: String, val dir: Boolean, val size: Long, val mtime: Long)

    /** The child called [name]: an exact match wins, else one that differs only in case (the planner's romKey rule). */
    private fun pick(list: List<Child>, name: String, dirOnly: Boolean = false): Child? {
        val c = if (dirOnly) list.filter { it.dir } else list
        return c.firstOrNull { it.name == name } ?: c.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    private fun children(ctx: Context, tree: Uri, parentId: String): List<Child> {
        val out = ArrayList<Child>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val c = ctx.contentResolver.query(uri, cols, null, null, null) ?: return out
        c.use {
            while (it.moveToNext()) {
                val mime = it.getString(2) ?: ""
                out.add(Child(it.getString(0), it.getString(1) ?: "", mime == DocumentsContract.Document.MIME_TYPE_DIR,
                    if (it.isNull(3)) 0L else it.getLong(3), if (it.isNull(4)) 0L else it.getLong(4)))
            }
        }
        return out
    }

    /**
     * The folder of every system slot has a shelf for: a system's own ROM folder first, else a sub-folder of an All
     * Systems folder whose name matches (any case), else (nothing there yet) the lower-case name under the first All
     * Systems folder (70-open-choices.md 22). Systems with no ROM folder at all are left out. The rule is
     * [romFolderFor]; the Server Library uses this same function (test5), so both see the same files.
     */
    fun folders(ctx: Context, roots: List<RomFolders.Root>): Map<String, RomSystemFolder> {
        val out = LinkedHashMap<String, RomSystemFolder>()
        val allRoots = roots.filter { it.system == null }.map { it.uri }
        val subDirs = HashMap<String, List<String>>()
        val list: (String) -> List<String> = { uri ->
            subDirs.getOrPut(uri) {
                try {
                    val tree = Uri.parse(uri)
                    children(ctx, tree, DocumentsContract.getTreeDocumentId(tree)).filter { it.dir }.map { it.name }
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }
        for (dir in DIRS) {
            val own = roots.firstOrNull { it.system?.platform?.lowercase(Locale.ROOT) == dir }?.uri
            val (tree, prefix) = romFolderFor(dir, own, allRoots, list) ?: continue
            val tf = treeFile(Uri.parse(tree))
            out[dir] = RomSystemFolder(dir, tree, prefix, if (prefix.isEmpty()) tf else tf?.let { File(it, prefix) })
        }
        return out
    }

    /** True when the system's folder holds at least one file or folder (hidden names aside). Never throws. */
    fun hasEntries(ctx: Context, f: RomSystemFolder): Boolean = try {
        val fp = f.filePath
        if (fp != null) fp.listFiles()?.any { !it.name.startsWith(".") } == true
        else {
            val tree = Uri.parse(f.tree)
            var id: String? = DocumentsContract.getTreeDocumentId(tree)
            for (seg in f.prefix.split('/').filter { it.isNotEmpty() }) {
                id = id?.let { pick(children(ctx, tree, it), seg, dirOnly = true)?.id }
            }
            id != null && children(ctx, tree, id).any { !it.name.startsWith(".") }
        }
    } catch (e: Exception) {
        false
    }

    /** Every file under the system's folder as the planner sees it (`<dir>/<relative path>`), hidden files skipped. */
    fun scan(ctx: Context, f: RomSystemFolder): List<RomLocalFile> {
        val out = ArrayList<RomLocalFile>()
        val fp = f.filePath
        if (fp != null) {
            walkFiles(fp, f.dir, out)
            return out
        }
        val tree = Uri.parse(f.tree)
        var id = DocumentsContract.getTreeDocumentId(tree)
        if (f.prefix.isNotEmpty()) {
            for (seg in f.prefix.split('/').filter { it.isNotEmpty() }) {
                val next = pick(children(ctx, tree, id), seg, dirOnly = true) ?: return out
                id = next.id
            }
        }
        walkDocs(ctx, tree, id, f, "", out)
        return out
    }

    private fun walkFiles(dir: File, serverPath: String, out: MutableList<RomLocalFile>) {
        val list = dir.listFiles() ?: return
        for (x in list) {
            if (x.name.startsWith(".")) continue
            val p = serverPath + "/" + x.name
            if (x.isDirectory) walkFiles(x, p, out)
            else out.add(RomLocalFile(p, x.length(), x.lastModified(), RomTargets.file(x.path)))
        }
    }

    private fun walkDocs(ctx: Context, tree: Uri, id: String, f: RomSystemFolder, rel: String, out: MutableList<RomLocalFile>) {
        for (c in children(ctx, tree, id)) {
            if (c.name.startsWith(".")) continue
            val r = if (rel.isEmpty()) c.name else rel + "/" + c.name
            if (c.dir) walkDocs(ctx, tree, c.id, f, r, out)
            else {
                // a name that is not a plain path segment (control characters, backslash) is left out of sync
                val t = try { f.target(r) } catch (e: IllegalArgumentException) { null }
                if (t != null) out.add(RomLocalFile(f.dir + "/" + r, c.size, c.mtime, t))
            }
        }
    }

    /** The document uri of the file or folder at [rel] under [tree], or null when it does not exist. */
    private fun resolve(ctx: Context, tree: Uri, rel: String): Uri? {
        var id = DocumentsContract.getTreeDocumentId(tree)
        for (seg in rel.split('/').filter { it.isNotEmpty() }) {
            val next = pick(children(ctx, tree, id), seg) ?: return null
            id = next.id
        }
        return DocumentsContract.buildDocumentUriUsingTree(tree, id)
    }

    /** A folder at [rel] under [tree], created (with its parents) when missing. */
    private fun ensureDir(ctx: Context, tree: Uri, rel: String): Uri? {
        var cur = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        for (seg in rel.split('/').filter { it.isNotEmpty() }) {
            val hit = pick(children(ctx, tree, DocumentsContract.getDocumentId(cur)), seg, dirOnly = true)
            cur = if (hit != null) DocumentsContract.buildDocumentUriUsingTree(tree, hit.id)
            else DocumentsContract.createDocument(ctx.contentResolver, cur, DocumentsContract.Document.MIME_TYPE_DIR, seg) ?: return null
        }
        return cur
    }

    /**
     * Moves the local file [fromTarget] to [toTarget] (both from [RomSystemFolder.target]). True when it is there
     * afterwards. A move that cannot be done leaves the file where it was: the caller must then not download over it.
     */
    fun move(ctx: Context, fromTarget: String, toTarget: String): Boolean {
        return try {
            val from = RomTargets.parse(fromTarget)
            val to = RomTargets.parse(toTarget)
            if (!from.saf && !to.saf) {
                val dst = File(toTarget)
                dst.parentFile?.mkdirs()
                return !dst.exists() && File(fromTarget).renameTo(dst)
            }
            if (from.saf != to.saf || from.root != to.root) return false
            val tree = Uri.parse(from.root)
            val src = resolve(ctx, tree, from.rel) ?: return false
            if (resolve(ctx, tree, to.rel) != null) return false
            val fromDir = from.rel.substringBeforeLast('/', "")
            val toDir = to.rel.substringBeforeLast('/', "")
            val toName = to.rel.substringAfterLast('/')
            var cur: Uri = src
            if (fromDir != toDir) {
                val srcParent = ensureDir(ctx, tree, fromDir) ?: return false
                val dstParent = ensureDir(ctx, tree, toDir) ?: return false
                cur = DocumentsContract.moveDocument(ctx.contentResolver, src, srcParent, dstParent) ?: return false
            }
            if (from.rel.substringAfterLast('/') != toName) {
                DocumentsContract.renameDocument(ctx.contentResolver, cur, toName) ?: return false
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Deletes part files (`.<name>.slot-part`) older than 7 days under the system folder [f] whose final file no
     * queued item will resume ([keep], lower-case targets; see [RomPartSweep]). Returns how many went. Never throws.
     */
    fun sweepParts(ctx: Context, f: RomSystemFolder, nowMs: Long, keep: Set<String>): Int {
        return try {
            val fp = f.filePath
            if (fp != null) return RomPartSweep.sweepDir(fp, nowMs, keep)
            val tree = Uri.parse(f.tree)
            var id = DocumentsContract.getTreeDocumentId(tree)
            if (f.prefix.isNotEmpty()) {
                for (seg in f.prefix.split('/').filter { it.isNotEmpty() }) {
                    id = pick(children(ctx, tree, id), seg, dirOnly = true)?.id ?: return 0
                }
            }
            sweepDocs(ctx, tree, id, f, "", nowMs, keep, 0)
        } catch (e: Exception) {
            0
        }
    }

    private fun sweepDocs(ctx: Context, tree: Uri, id: String, f: RomSystemFolder, rel: String, nowMs: Long, keep: Set<String>, depth: Int): Int {
        if (depth > 8) return 0
        var n = 0
        for (c in children(ctx, tree, id)) {
            if (c.dir) {
                if (!c.name.startsWith(".")) n += sweepDocs(ctx, tree, c.id, f, if (rel.isEmpty()) c.name else rel + "/" + c.name, nowMs, keep, depth + 1)
                continue
            }
            val fin = RomPartSweep.finalNameOf(c.name) ?: continue
            val finalRel = if (rel.isEmpty()) fin else "$rel/$fin"
            val key = try { f.target(finalRel) } catch (e: IllegalArgumentException) { continue }
            if (!RomPartSweep.stale(c.name, c.mtime, nowMs, key, keep)) continue
            try {
                if (DocumentsContract.deleteDocument(ctx.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, c.id))) n++
            } catch (e: Exception) {
                // left for the next sweep
            }
        }
        return n
    }

    /** True when the file is gone afterwards (deleted now or already absent). Never throws. */
    fun delete(ctx: Context, ref: String): Boolean {
        return try {
            if (ref.startsWith("content://") && ref.indexOf('\n') < 0) {
                try {
                    DocumentsContract.deleteDocument(ctx.contentResolver, Uri.parse(ref))
                } catch (e: java.io.FileNotFoundException) {
                    true
                }
            } else if (ref.startsWith("content://")) {
                val t = RomTargets.parse(ref)
                val doc = resolve(ctx, Uri.parse(t.root), t.rel) ?: return true
                DocumentsContract.deleteDocument(ctx.contentResolver, doc)
            } else {
                val f = File(ref)
                !f.exists() || f.delete()
            }
        } catch (e: Exception) {
            false
        }
    }
}
