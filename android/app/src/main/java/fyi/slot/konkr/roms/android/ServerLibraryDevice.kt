package fyi.slot.konkr.roms.android

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import fyi.slot.konkr.RomFolders
import fyi.slot.konkr.roms.ROM_SLOT_SYSTEMS
import fyi.slot.konkr.roms.RomHash
import fyi.slot.konkr.roms.RomLocalFile
import fyi.slot.konkr.roms.RomTargets
import fyi.slot.konkr.saves.android.AndroidSaves
import java.util.Locale

/** Where a server path lives on this device: a granted tree plus the path under it. */
internal class DeviceSpot(val tree: String, val rel: String) {
    val target: String get() = RomTargets.saf(tree, rel)
}

/**
 * The Server Library's view of this device's ROM folders (40-app.md 4.1, 6.5): which tree holds a system, how a server path
 * maps into it, a listing of what is there, free space, and local renames for conflicts. Thin glue over
 * [DocumentsContract]; the decisions are all in the pure classes. CI-unverified (no Android classes locally).
 *
 * Folder rule (RomFolders): a system's own folder replaces the All Systems folders for that system; an All Systems folder
 * holds one sub-folder per system (matched case-insensitively).
 */
internal class ServerLibraryDevice(private val ctx: Context) {
    private val resolver = ctx.contentResolver
    private val files = RomRuntime.files(ctx)

    private class Root(val tree: String, val prefix: String)

    private fun prefs() = ctx.getSharedPreferences(AndroidSaves.PREFS, Context.MODE_PRIVATE)

    private fun ownTree(sys: String): String? {
        val s = RomFolders.System.of(sys.uppercase(Locale.ROOT)) ?: return null
        return prefs().getString(RomFolders.key(s), null)?.takeIf { it.isNotEmpty() }
    }

    private fun allTrees(): List<String> {
        val p = prefs()
        return (listOfNotNull(p.getString(RomFolders.ALL, null)) + RomFolders.parseMore(p.getString(RomFolders.MORE, null)))
            .filter { it.isNotEmpty() }.distinct()
    }

    private fun childDirName(tree: String, name: String): String? {
        val uri = Uri.parse(tree)
        val root = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        for (c in children(uri, DocumentsContract.getDocumentId(root))) {
            if (c.dir && c.name.equals(name, ignoreCase = true)) return c.name
        }
        return null
    }

    /** The folders that hold [sys] today (for listing). */
    private fun rootsFor(sys: String): List<Root> {
        val own = ownTree(sys)
        if (own != null) return listOf(Root(own, ""))
        val out = ArrayList<Root>()
        for (t in allTrees()) {
            val name = try { childDirName(t, sys) } catch (e: Exception) { null } ?: continue
            out.add(Root(t, "$name/"))
        }
        return out
    }

    /**
     * The slot systems whose folder on this device holds at least one file or folder (hidden names aside): a system's
     * own ROM folder, else its sub-folder of an All Systems folder. The Server Library lists these even when the
     * server has nothing for them yet (test4), so Sync This System can upload them. Never throws.
     */
    fun deviceSystems(): List<String> {
        val out = java.util.TreeSet<String>()
        val trees = allTrees()
        val tops = HashMap<String, List<Child>>()
        for (sys in ROM_SLOT_SYSTEMS) {
            try {
                val own = ownTree(sys)
                if (own != null) {
                    val u = Uri.parse(own)
                    if (children(u, DocumentsContract.getTreeDocumentId(u)).any { !it.name.startsWith(".") }) out.add(sys)
                    continue
                }
                for (t in trees) {
                    val u = Uri.parse(t)
                    val top = tops.getOrPut(t) {
                        try { children(u, DocumentsContract.getTreeDocumentId(u)) } catch (e: Exception) { emptyList() }
                    }
                    val dir = top.firstOrNull { it.dir && it.name.equals(sys, ignoreCase = true) } ?: continue
                    if (children(u, dir.id).any { !it.name.startsWith(".") }) { out.add(sys); break }
                }
            } catch (e: Exception) {
                fyi.slot.konkr.SlotLog.w(RomRuntime.TAG, "Server Library: cannot look at the $sys folder: " + e.javaClass.simpleName)
            }
        }
        return out.toList()
    }

    /** True when some ROM folder is chosen for [sys] (own or All Systems). */
    fun hasFolder(sys: String): Boolean = ownTree(sys) != null || allTrees().isNotEmpty()

    /** Where the server path [path] (`<system>/<rest>`) goes on this device, or null when no ROM folder is chosen. */
    fun spotFor(path: String): DeviceSpot? {
        val sys = path.substringBefore('/')
        val rest = path.substringAfter('/', "")
        if (rest.isEmpty()) return null
        ownTree(sys)?.let { return DeviceSpot(it, rest) }
        val trees = allTrees()
        if (trees.isEmpty()) return null
        for (t in trees) {
            val name = try { childDirName(t, sys) } catch (e: Exception) { null }
            if (name != null) return DeviceSpot(t, "$name/$rest")
        }
        return DeviceSpot(trees[0], "$sys/$rest")
    }

    fun targetFor(path: String): String? = spotFor(path)?.target

    /** Free bytes where [path] would go; negative when unknown or when no folder is chosen. */
    fun freeBytesFor(path: String): Long {
        val t = targetFor(path) ?: return -1L
        return try { files.sinkFor(t).freeBytes() } catch (e: Exception) { -1L }
    }

    private class Child(val id: String, val name: String, val dir: Boolean, val size: Long, val mtime: Long)

    private fun children(tree: Uri, docId: String): List<Child> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val out = ArrayList<Child>()
        val c = resolver.query(uri, cols, null, null, null) ?: return out
        c.use {
            while (it.moveToNext()) {
                val id = it.getString(0) ?: continue
                val name = it.getString(1) ?: continue
                out.add(Child(id, name, it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                    if (it.isNull(3)) 0L else it.getLong(3), if (it.isNull(4)) 0L else it.getLong(4)))
            }
        }
        return out
    }

    private fun walk(tree: String, treeUri: Uri, docId: String, relDir: String, prefix: String, sys: String,
                     out: MutableList<RomLocalFile>, depth: Int) {
        if (depth > 8) return
        for (c in children(treeUri, docId)) {
            if (c.name.startsWith(".")) continue // part files, .slot-old and other hidden names
            if (c.dir) {
                walk(tree, treeUri, c.id, "$relDir${c.name}/", prefix, sys, out, depth + 1)
            } else {
                val rest = relDir + c.name
                out.add(RomLocalFile("$sys/$rest", c.size, c.mtime, RomTargets.saf(tree, prefix + rest)))
            }
        }
    }

    /** Every ROM file of [sys] on this device as `RomLocalFile` (path in server form, ref = its SAF target). */
    fun scan(sys: String): List<RomLocalFile> {
        val out = ArrayList<RomLocalFile>()
        for (r in rootsFor(sys)) {
            try {
                val treeUri = Uri.parse(r.tree)
                var id = DocumentsContract.getTreeDocumentId(treeUri)
                if (r.prefix.isNotEmpty()) {
                    // the system folder under an All Systems tree
                    val name = r.prefix.trimEnd('/')
                    val hit = children(treeUri, id).firstOrNull { it.dir && it.name == name } ?: continue
                    id = hit.id
                }
                walk(r.tree, treeUri, id, "", r.prefix, sys, out, 0)
            } catch (e: Exception) {
                fyi.slot.konkr.SlotLog.w(RomRuntime.TAG, "Server Library: cannot list a ROM folder for $sys", e)
            }
        }
        return out
    }

    /** Hash of a local file for the planner (full sha256 up to 64 MiB, sampled above), or null when unreadable. */
    fun hashOf(f: RomLocalFile): String? = try {
        val t = RomTargets.parse(f.ref)
        files.sinkFor(f.ref).openRead(t.name)?.use { RomHash.contentHash(it) }
    } catch (e: Exception) {
        null
    }

    /** The text of a small sheet file (`.m3u`, `.cue`, `.gdi`), or null. */
    fun sheetText(f: RomLocalFile): String? = try {
        if (f.size > 262144L) null else {
            val t = RomTargets.parse(f.ref)
            files.sinkFor(f.ref).openRead(t.name)?.use { String(it.readAt(0L, f.size.toInt()), Charsets.UTF_8) }
        }
    } catch (e: Exception) {
        null
    }

    // --- local renames for conflicts (30-operations.md 6) ---------------------------------------------------------

    private fun findDoc(tree: Uri, relPath: String): Pair<String, String>? {
        // returns (document id, parent document id) of the file or folder at relPath
        var parent = DocumentsContract.getTreeDocumentId(tree)
        var cur = parent
        for (seg in relPath.split('/').filter { it.isNotEmpty() }) {
            val hit = children(tree, cur).firstOrNull { it.name == seg } ?: return null
            parent = cur
            cur = hit.id
        }
        return cur to parent
    }

    /** True when something already sits at [relPath] under [tree], matched in any case (like RomLocal.move's check). */
    private fun existsAnyCase(tree: Uri, relPath: String): Boolean {
        var cur = DocumentsContract.getTreeDocumentId(tree)
        for (seg in relPath.split('/').filter { it.isNotEmpty() }) {
            val list = children(tree, cur)
            val hit = list.firstOrNull { it.name == seg } ?: list.firstOrNull { it.name.equals(seg, ignoreCase = true) } ?: return false
            cur = hit.id
        }
        return true
    }

    private fun ensureDir(tree: Uri, relDir: String): String {
        var cur = DocumentsContract.getTreeDocumentId(tree)
        for (seg in relDir.split('/').filter { it.isNotEmpty() }) {
            val hit = children(tree, cur).firstOrNull { it.name == seg }
            cur = if (hit != null) hit.id else {
                val made = DocumentsContract.createDocument(resolver,
                    DocumentsContract.buildDocumentUriUsingTree(tree, cur), DocumentsContract.Document.MIME_TYPE_DIR, seg)
                    ?: throw java.io.IOException("cannot create the folder $seg")
                DocumentsContract.getDocumentId(made)
            }
        }
        return cur
    }

    /**
     * Moves the device's file at server path [from] to [to] (a rename in place, or a move into a new folder).
     * Returns true when it is done; false leaves the file where it was (the caller then skips that conflict). Refuses
     * when anything already exists at [to] (any case): a rename never replaces or merges with another file (test4, 7e).
     */
    fun rename(from: String, to: String): Boolean {
        return try {
            val a = spotFor(from) ?: return false
            val b = spotFor(to) ?: return false
            if (a.tree != b.tree) return false
            val tree = Uri.parse(a.tree)
            if (existsAnyCase(tree, b.rel)) return false
            val (docId, parentId) = findDoc(tree, a.rel) ?: return false
            val dstDir = b.rel.substringBeforeLast('/', "")
            val srcDir = a.rel.substringBeforeLast('/', "")
            val dstName = b.rel.substringAfterLast('/')
            var doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            if (dstDir != srcDir) {
                val dstParent = ensureDir(tree, dstDir)
                val moved = DocumentsContract.moveDocument(resolver, doc,
                    DocumentsContract.buildDocumentUriUsingTree(tree, parentId),
                    DocumentsContract.buildDocumentUriUsingTree(tree, dstParent)) ?: return false
                doc = moved
            }
            if (a.rel.substringAfterLast('/') != dstName) {
                DocumentsContract.renameDocument(resolver, doc, dstName) ?: return false
            }
            true
        } catch (e: Exception) {
            fyi.slot.konkr.SlotLog.w(RomRuntime.TAG, "Server Library: rename failed", e)
            false
        }
    }
}
