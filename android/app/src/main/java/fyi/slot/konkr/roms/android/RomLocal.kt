package fyi.slot.konkr.roms.android

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import fyi.slot.konkr.RomFolders
import fyi.slot.konkr.roms.RomBindings
import fyi.slot.konkr.roms.RomBoundFolder
import fyi.slot.konkr.roms.RomBinding
import fyi.slot.konkr.roms.RomGather
import fyi.slot.konkr.roms.RomGathered
import fyi.slot.konkr.roms.RomLocalFile
import fyi.slot.konkr.roms.RomPartSweep
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomTargets
import fyi.slot.konkr.roms.RomSyncPrefs
import java.io.File
import java.util.Locale

/**
 * Where one server folder lives on this device ([bound]); [filePath] is the real folder when `MANAGE_EXTERNAL_STORAGE`
 * is granted and the tree is a real path (40-app.md 6.5: the File form is used then, else SAF).
 */
internal class RomSystemFolder(val bound: RomBoundFolder, val filePath: File?) {
    val dir: String get() = bound.dir
    val tree: String get() = bound.tree
    val prefix: String get() = bound.prefix

    /** False for a path that lies in another server folder's sub-folder. */
    fun keeps(rest: String): Boolean = bound.keeps(rest)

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

/** This device's ROM folders for one server listing. */
internal class RomDeviceFolders(
    /** By server folder (lower case). */
    val folders: Map<String, RomSystemFolder>,
    /** Shelves whose ROM folder can't be read now. */
    val unreadable: Set<String>,
    val notes: List<String>,
    private val binding: RomBinding,
    private val extra: Map<String, RomSystemFolder>,
    /** Server folder to the name on this device, where they differ. */
    val deviceDirs: Map<String, String>,
) {
    /** [RomGather.gather] over these folders. */
    fun gather(ctx: Context, wanted: Collection<String>, inLocal: (String) -> Boolean): RomGathered =
        RomGather.gather(binding, wanted, inLocal) { b ->
            val f = folders[b.dir] ?: extra[b.dir]
            if (f == null) null else RomLocal.scanOrNull(ctx, f)
        }
}

/**
 * Local file access of ROM Sync (thin Android glue; CI-unverified): finds each system's folder, lists its files for
 * the planner, renames and deletes. Every function works on the target strings of [RomTargets] (a real path, or
 * `content://tree` + newline + relative path), except [delete], which also takes a plain document uri.
 */
internal object RomLocal {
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

    private fun children(ctx: Context, tree: Uri, parentId: String): List<Child> =
        childrenOrNull(ctx, tree, parentId) ?: emptyList()

    /** Null when the provider gives no answer: not the same as an empty folder. */
    private fun childrenOrNull(ctx: Context, tree: Uri, parentId: String): List<Child>? {
        val out = ArrayList<Child>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val c = ctx.contentResolver.query(uri, cols, null, null, null) ?: return null
        c.use {
            while (it.moveToNext()) {
                val mime = it.getString(2) ?: ""
                out.add(Child(it.getString(0), it.getString(1) ?: "", mime == DocumentsContract.Document.MIME_TYPE_DIR,
                    if (it.isNull(3)) 0L else it.getLong(3), if (it.isNull(4)) 0L else it.getLong(4)))
            }
        }
        return out
    }

    /** The sub-folder names of a tree, or null when it can't be read (access lost, card out). */
    private fun subDirs(ctx: Context, uri: String): List<String>? = try {
        if (!canRead(ctx, uri)) null
        else {
            val tree = Uri.parse(uri)
            childrenOrNull(ctx, tree, DocumentsContract.getTreeDocumentId(tree))?.filter { it.dir }?.map { it.name }
        }
    } catch (e: Exception) {
        null
    }

    private fun displayName(ctx: Context, uri: String): String? = try {
        val tree = Uri.parse(uri)
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        ctx.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    /**
     * The device folder of every server folder ([RomFolderBinding][fyi.slot.konkr.roms.RomFolderBinding]); the sync
     * passes, the Server Library and Clean Up all use this. [serverDirs] from `serverShelfDirs`; [listingComplete] only
     * for a fresh and complete listing, which may then choose a system's main folder (stored in [prefs]).
     */
    fun folders(
        ctx: Context, roots: List<RomFolders.Root>, serverDirs: Set<String>, listingComplete: Boolean, prefs: RomSyncPrefs,
    ): RomDeviceFolders {
        val own = LinkedHashMap<String, String>()
        for (r in roots) {
            val shelf = r.system?.platform?.lowercase(Locale.ROOT) ?: continue
            if (shelf !in own) own[shelf] = r.uri
        }
        val ownNames = HashMap<String, String>()
        for ((shelf, uri) in own) displayName(ctx, uri)?.let { ownNames[shelf] = it }
        val safe = RomBindings.bind(serverDirs, listingComplete, own, roots.filter { it.system == null }.map { it.uri },
            { subDirs(ctx, it) }, prefs.mainDirs(), ownNames)
        val binding = safe.binding
        if (listingComplete) prefs.setMainDirs(binding.mainDirs)
        fun system(b: RomBoundFolder): RomSystemFolder {
            val tf = treeFile(Uri.parse(b.tree))
            return RomSystemFolder(b, if (b.prefix.isEmpty()) tf else tf?.let { File(it, b.prefix) })
        }
        val folders = LinkedHashMap<String, RomSystemFolder>()
        for ((d, b) in binding.folders) folders[d] = system(b)
        val extra = binding.unsynced.associate { it.dir to system(it) }
        return RomDeviceFolders(folders, safe.unreadable, binding.notes, binding, extra,
            RomBindings.deviceDirs(binding.folders.values + binding.unsynced, ownNames))
    }

    /** True when the system's folder holds at least one file or folder (hidden names aside). Never throws. */
    fun hasEntries(ctx: Context, f: RomSystemFolder): Boolean = try {
        val fp = f.filePath
        if (fp != null) fp.listFiles()?.any { !it.name.startsWith(".") && (!it.isDirectory || f.keeps(it.name + "/x")) } == true
        else {
            val tree = Uri.parse(f.tree)
            var id: String? = DocumentsContract.getTreeDocumentId(tree)
            for (seg in f.prefix.split('/').filter { it.isNotEmpty() }) {
                id = id?.let { pick(children(ctx, tree, it), seg, dirOnly = true)?.id }
            }
            id != null && children(ctx, tree, id).any { !it.name.startsWith(".") && (!it.dir || f.keeps(it.name + "/x")) }
        }
    } catch (e: Exception) {
        false
    }

    /** [scan], or null when the folder can't be read. A folder not created yet is empty, not unreadable. */
    fun scanOrNull(ctx: Context, f: RomSystemFolder): List<RomLocalFile>? = try {
        if (!canRead(ctx, f.tree)) null else scan(ctx, f)
    } catch (e: Exception) {
        null
    }

    /**
     * Every file under the system's folder as the planner sees it (`<dir>/<relative path>`), hidden files and other
     * server folders' sub-folders skipped. Throws when the tree can't be listed.
     */
    fun scan(ctx: Context, f: RomSystemFolder): List<RomLocalFile> {
        val out = ArrayList<RomLocalFile>()
        val fp = f.filePath
        if (fp != null) {
            walkFiles(fp, f, "", out)
            return out
        }
        val tree = Uri.parse(f.tree)
        var id = DocumentsContract.getTreeDocumentId(tree)
        if (childrenOrNull(ctx, tree, id) == null) throw java.io.IOException("cannot list the ROM folder")
        if (f.prefix.isNotEmpty()) {
            for (seg in f.prefix.split('/').filter { it.isNotEmpty() }) {
                val next = pick(children(ctx, tree, id), seg, dirOnly = true) ?: return out
                id = next.id
            }
        }
        walkDocs(ctx, tree, id, f, "", out)
        return out
    }

    private fun walkFiles(dir: File, f: RomSystemFolder, rel: String, out: MutableList<RomLocalFile>) {
        val list = dir.listFiles() ?: return
        for (x in list) {
            if (x.name.startsWith(".")) continue
            val r = if (rel.isEmpty()) x.name else rel + "/" + x.name
            if (x.isDirectory) {
                if (f.keeps("$r/x")) walkFiles(x, f, r, out)
            } else out.add(RomLocalFile(f.dir + "/" + r, x.length(), x.lastModified(), RomTargets.file(x.path)))
        }
    }

    private fun walkDocs(ctx: Context, tree: Uri, id: String, f: RomSystemFolder, rel: String, out: MutableList<RomLocalFile>) {
        for (c in children(ctx, tree, id)) {
            if (c.name.startsWith(".")) continue
            val r = if (rel.isEmpty()) c.name else rel + "/" + c.name
            if (c.dir) {
                if (f.keeps("$r/x")) walkDocs(ctx, tree, c.id, f, r, out)
            } else {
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
            if (fp != null) {
                if (f.bound.exclude.isEmpty()) return RomPartSweep.sweepDir(fp, nowMs, keep)
                // the excluded sub-folders belong to other server folders: sweep the rest only
                val children = fp.listFiles() ?: return 0
                var n = 0
                for (c in children) {
                    if (c.isDirectory) {
                        if (!c.name.startsWith(".") && f.keeps(c.name + "/x")) n += RomPartSweep.sweepDir(c, nowMs, keep)
                    } else {
                        val fin = RomPartSweep.finalNameOf(c.name) ?: continue
                        if (RomPartSweep.stale(c.name, c.lastModified(), nowMs, f.target(fin), keep) && c.delete()) n++
                    }
                }
                return n
            }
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
                if (!c.name.startsWith(".") && f.keeps((if (rel.isEmpty()) c.name else rel + "/" + c.name) + "/x")) n += sweepDocs(ctx, tree, c.id, f, if (rel.isEmpty()) c.name else rel + "/" + c.name, nowMs, keep, depth + 1)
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
