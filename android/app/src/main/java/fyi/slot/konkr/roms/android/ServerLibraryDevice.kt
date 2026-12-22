package fyi.slot.konkr.roms.android

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import fyi.slot.konkr.roms.RomGathered
import fyi.slot.konkr.roms.RomIndexData
import fyi.slot.konkr.roms.RomLocalFile
import fyi.slot.konkr.roms.RomTargets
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

    /**
     * The one folder of each system (test5): the same [RomLocal.folders] the sync passes use, so the Server Library
     * never lists, uploads from or downloads into another folder than Auto-sync does. Looked up again after
     * [FOLDERS_TTL_MS], so one listing pass asks the folders once and a newly chosen folder counts at the next one.
     */
    @Volatile private var foldersCache: Pair<Long, RomDeviceFolders>? = null

    /** The listing the folders are bound for; null until the screen has one (then the stored copy). */
    @Volatile private var listing: Pair<RomIndexData, Boolean>? = null

    private val core get() = RomRuntime.core(ctx)

    /** The screen's listing: the folders follow its server folder names. [fresh]: just fetched. */
    fun setListing(data: RomIndexData, fresh: Boolean) {
        listing = Pair(data, fresh)
        foldersCache = null
    }

    private fun bound(): RomDeviceFolders {
        val now = System.nanoTime() / 1_000_000L
        val c = foldersCache
        if (c != null && now - c.first < FOLDERS_TTL_MS) return c.second
        val l = listing
        val data = l?.first ?: try { core.store.loadServerIndex().value?.data() } catch (e: Exception) { null }
        return core.deviceFolders(data, l?.second == true).also { foldersCache = now to it }
    }

    private fun folder(sys: String): RomSystemFolder? = bound().folders[sys.lowercase(Locale.ROOT)]

    /** True when the ROM folder of [sys]'s shelf is chosen but can't be read now. */
    fun unreadable(sys: String): Boolean = try {
        fyi.slot.konkr.roms.RomSystems.platformOf(sys) in bound().unreadable
    } catch (e: Exception) {
        true
    }

    /** Server folder to the name on this device, where they differ. */
    fun deviceDirs(): Map<String, String> = try { bound().deviceDirs } catch (e: Exception) { emptyMap() }

    /** The planner's local files, siblings and root states for [systems]: the sync passes' own rule. */
    fun gather(systems: Collection<String>): RomGathered = bound().gather(ctx, systems.map { it.lowercase(Locale.ROOT) }) { true }

    /**
     * The slot systems whose folder on this device holds at least one file or folder (hidden names aside): a system's
     * own ROM folder, else its sub-folder of an All Systems folder. The Server Library lists these even when the
     * server has nothing for them yet (test4), so Sync This System can upload them. Never throws.
     */
    fun deviceSystems(): List<String> {
        val out = java.util.TreeSet<String>()
        val all = try { bound().folders } catch (e: Exception) { return emptyList() }
        for ((sys, f) in all) {
            if (RomLocal.hasEntries(ctx, f)) out.add(sys)
        }
        return out.toList()
    }

    /** True when some ROM folder is chosen for [sys] (own or All Systems). */
    fun hasFolder(sys: String): Boolean = try { folder(sys) != null } catch (e: Exception) { false }

    /** Where the server path [path] (`<system>/<rest>`) goes on this device, or null when no ROM folder is chosen. */
    fun spotFor(path: String): DeviceSpot? {
        val sys = path.substringBefore('/')
        val rest = path.substringAfter('/', "")
        if (rest.isEmpty()) return null
        val f = try { folder(sys) } catch (e: Exception) { null } ?: return null
        // never into the sub-folder that belongs to another server folder
        if (!f.keeps(rest)) return null
        return DeviceSpot(f.tree, if (f.prefix.isEmpty()) rest else f.prefix + "/" + rest)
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

    private companion object {
        const val FOLDERS_TTL_MS = 5_000L
    }
}
