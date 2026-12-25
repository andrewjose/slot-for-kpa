package fyi.slot.konkr.roms.android

import android.app.Activity
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.RomDelete
import fyi.slot.konkr.roms.RomDeleteAsk
import fyi.slot.konkr.roms.RomDeleteCart
import fyi.slot.konkr.roms.RomDeleteChoice
import fyi.slot.konkr.roms.RomDeleteFile
import fyi.slot.konkr.roms.RomDeleteMapped
import fyi.slot.konkr.roms.RomDeletePages
import fyi.slot.konkr.roms.RomDeleteRecords
import fyi.slot.konkr.roms.RomDeleteSource
import fyi.slot.konkr.roms.RomDeleteTicks
import fyi.slot.konkr.roms.RomDeleteWork
import fyi.slot.konkr.roms.RomDoc
import fyi.slot.konkr.roms.RomHash
import fyi.slot.konkr.roms.RomIndexData
import fyi.slot.konkr.roms.RomLocalFile
import fyi.slot.konkr.roms.RomQState
import fyi.slot.konkr.roms.RomServerCopy
import fyi.slot.konkr.roms.RomSource
import fyi.slot.konkr.roms.RomSystems
import fyi.slot.konkr.roms.RomTargets
import fyi.slot.konkr.roms.RomTime
import fyi.slot.konkr.roms.ServerCopy
import fyi.slot.konkr.roms.romKey
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageHost
import org.json.JSONArray
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The SELECT menu's L1: deletes the files of a game from this device (docs/test21-spec/SPEC.md 2). Which files, and
 * whether there is another copy, is decided in [RomDelete] and [ServerCopy]; this class reads the folders, shows the
 * pages and deletes. The server is only ever read: nothing there is deleted or changed.
 *
 * Everything but the pages runs on ROM Sync's own thread ([RomUi.runNet]).
 * CI-unverified: this Android class is not run locally.
 */
internal class RomDeleteUi(
    private val activity: Activity,
    private val romUi: RomUi,
    /** The library's stored index, hidden copies included; null when there is none. */
    private val index: () -> JSONArray?,
    /** A game runs or is being launched. */
    private val isPlaying: () -> Boolean,
    private val hasUnsentSave: (String) -> Boolean,
    /** A quiet library scan. */
    private val rescan: () -> Unit,
) {
    private val ctx = activity.applicationContext
    private val core get() = romUi.core
    private val source = Folders()

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    private class Stopped : Exception()

    /** What the last page was about: exactly this is deleted, or nothing. */
    private class Checked(
        val files: List<RomDeleteFile>,
        val mapped: List<RomDeleteMapped>,
        /** Server paths that a file which stays on this device has. */
        val staying: Set<String>,
        val data: RomIndexData?,
        /** The copy that the question said stays, or null. */
        val stays: String?,
    )

    /** The game at [uri], a cart of the shelf [platform]. UI thread. */
    fun show(uri: String, platform: String) {
        if (!alive()) return
        if (isPlaying()) { SlotNotice.show(RomDeletePages.PLAYING); return }
        val host = SlotPageHost(activity)
        step(host, RomDeletePages.LOOKING) { stopped ->
            val library = index()?.let { RomDelete.library(it) }.orEmpty()
            val copies = RomDelete.copies(library, uri)
            if (copies.isEmpty()) return@step RomDeletePages.message(RomDeletePages.NOT_IN_LIBRARY)
            val choices = copies.mapIndexedNotNull { i, cart ->
                when (val work = work(listOf(cart), library)) {
                    is RomDeleteWork.Ready -> RomDeleteChoice(cart, work.files.size, work.bytes, shown = i == 0)
                    // a copy that was removed by hand since the last scan is no copy
                    is RomDeleteWork.Refused ->
                        if (i > 0 && work.why == RomDelete.GONE) null
                        else RomDeleteChoice(cart, 0, 0L, shown = i == 0, problem = work.why)
                }
            }
            val only = choices.singleOrNull()
            when {
                only == null -> RomDeletePages.pick(RomDeleteTicks(copies[0].title, choices)) { chosen ->
                    check(host, chosen, platform)
                }
                only.problem != null -> {
                    if (only.problem == RomDelete.GONE) romUi.ui { rescan() }
                    RomDeletePages.message(only.problem)
                }
                else -> look(host, copies.take(1), platform, stopped)
            }
        }
    }

    /**
     * Shows [label] while [work] runs, then the page it gives, in its place. B stops waiting: its result is dropped.
     * The argument of [work] says whether that happened.
     */
    private fun step(host: SlotPageHost, label: String, work: (() -> Boolean) -> SlotPage) {
        val stop = AtomicBoolean(false)
        val waiting = RomDeletePages.busy(label) { stop.set(true) }
        host.open(waiting)
        romUi.runNet {
            val next = try {
                if (stop.get()) return@runNet
                work { stop.get() || !alive() }
            } catch (e: Stopped) {
                return@runNet
            } catch (e: Exception) {
                Log.e(TAG, "Delete: the files could not be checked", e)
                RomDeletePages.message(RomDeletePages.FAILED)
            }
            romUi.ui { if (alive() && host.isCurrent(waiting)) host.replace(next) }
        }
    }

    private fun check(host: SlotPageHost, chosen: List<RomDeleteCart>, platform: String) =
        step(host, RomDeletePages.CHECKING) { stopped -> look(host, chosen, platform, stopped) }

    /** The question about [chosen], or why it can't be asked. */
    private fun look(host: SlotPageHost, chosen: List<RomDeleteCart>, platform: String, stopped: () -> Boolean): SlotPage {
        val library = index()?.let { RomDelete.library(it) }.orEmpty()
        val files = when (val work = work(chosen, library)) {
            is RomDeleteWork.Refused -> return RomDeletePages.message(work.why)
            is RomDeleteWork.Ready -> work.files
        }
        val all = RomDelete.copies(library, chosen[0].uri)
        val picked = chosen.mapTo(HashSet()) { it.uri }
        val going = files.mapTo(HashSet()) { it.place }
        val stays = all.firstOrNull { it.uri !in picked && RomDelete.stays(it, library, source, going) }
        if (stopped()) throw Stopped()

        val url = core.cloudPrefs.url
        val fresh = if (core.configured()) core.fetchListing() else null
        val cache = fresh ?: try { core.store.loadServerIndex().value } catch (e: Exception) { null }
        val data = try { cache?.data() } catch (e: Exception) { null }
        if (stopped()) throw Stopped()
        val checked = map(files, platform, data, stays?.uri)
        val state = core.store.loadIndex(url).value
        val server = ServerCopy.of(url.isNotBlank(), data, fresh != null, checked.mapped,
            hash = { hash(it.local, stopped) },
            moved = { m ->
                val e = m.path?.let { state.get(it) }
                e?.base != null && e.mtime > 0L && m.local != null && m.local.mtime > 0L && e.mtime != m.local.mtime
            })
        if (stopped()) throw Stopped()
        if (transferring(checked)) return RomDeletePages.message(RomDelete.TRANSFERRING)
        val ask = RomDeleteAsk(
            title = chosen[0].title.ifEmpty { chosen[0].filename },
            files = files.size,
            bytes = files.sumOf { it.doc.size.coerceAtLeast(0L) },
            folders = chosen.map { RomDeletePages.folderText(it.uri) },
            copies = all.size,
            stays = stays?.let { RomDeletePages.folderText(it.uri) },
            shown = chosen.any { it.copyOf.isEmpty() },
            server = server,
            unsent = chosen.any { hasUnsentSave(it.uri) },
        )
        return RomDeletePages.confirm(ask) { delete(host, chosen, checked) }
    }

    /** [RomDelete.work], and every file may be deleted by slot. */
    private fun work(chosen: List<RomDeleteCart>, library: List<RomDeleteCart>): RomDeleteWork {
        val work = RomDelete.work(chosen, library, source)
        if (work is RomDeleteWork.Ready && work.files.any { writable(it.doc.uri) == null }) {
            return RomDeleteWork.Refused(RomDeletePages.READ_ONLY)
        }
        return work
    }

    // ------------------------------------------------------------------------------------------ server paths

    /** Finds the server path of each file by scanning the folders of its shelf as ROM Sync does. */
    private fun map(files: List<RomDeleteFile>, platform: String, data: RomIndexData?, stays: String?): Checked {
        val shelves = LinkedHashSet<String>()
        RomSystems.platformOf(platform)?.let { shelves.add(it) }
        for (f in files) for (seg in f.place.substringAfter(':').split('/').dropLast(1)) {
            RomSystems.platformOf(seg)?.let { shelves.add(it) }
        }
        val storage = Environment.getExternalStorageDirectory().path
        val got = core.deviceFolders(data, false).gather(ctx, shelves.flatMap { RomSystems.names(it) }) { true }
        val byPlace = HashMap<String, RomLocalFile>()
        // the synced folders win over the ones that are only looked at
        for (l in got.siblings + got.local) byPlace[RomDelete.placeOfRef(l.ref, storage)] = l
        val going = files.mapTo(HashSet()) { it.place }
        val staying = byPlace.filterKeys { it !in going }.values.mapTo(HashSet()) { romKey(it.path) }
        return Checked(files, files.map { RomDeleteMapped(it, byPlace[it.place]) }, staying, data, stays)
    }

    private fun hash(file: RomLocalFile?, stopped: () -> Boolean): String? {
        if (file == null) return null
        return try {
            RomRuntime.files(ctx).sinkFor(file.ref).openRead(RomTargets.parse(file.ref).name)?.use { open ->
                RomHash.contentHash(object : RomSource {
                    override val size: Long get() = open.size
                    override fun readAt(offset: Long, length: Int): ByteArray {
                        if (stopped()) throw Stopped()
                        return open.readAt(offset, length)
                    }
                })
            }
        } catch (e: Stopped) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** The queue items of [checked]'s files: by their target here, or by a path no other file here has. */
    private fun items(checked: Checked) = RomRuntime.queue(ctx).snapshot().filter { it.state != RomQState.DONE }.let { open ->
        val storage = Environment.getExternalStorageDirectory().path
        val places = checked.files.mapTo(HashSet()) { it.place }
        val paths = RomDeleteRecords(checked.mapped, checked.data, checked.staying).all - checked.staying
        open.filter { romKey(it.path) in paths || RomDelete.placeOfRef(it.target, storage) in places }
    }

    private fun transferring(checked: Checked): Boolean = items(checked).any { it.state == RomQState.RUNNING }

    // ------------------------------------------------------------------------------------------ deleting

    /** UI thread, from DELETE. */
    private fun delete(host: SlotPageHost, chosen: List<RomDeleteCart>, checked: Checked) {
        val running = RomDeletePages.deleting()
        host.replace(running)
        host.busy = true
        romUi.runNet {
            var refused: String? = RomDeletePages.FAILED
            var left = 0
            try {
                refused = refusal(chosen, checked)
                if (refused == null) {
                    left = remove(checked)
                    romUi.ui { if (alive()) rescan() }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Delete failed", e)
                refused = RomDeletePages.FAILED
            } finally {
                val why = refused
                val failed = left
                romUi.ui {
                    host.busy = false
                    when {
                        why != null && host.isCurrent(running) -> host.replace(RomDeletePages.message(why))
                        why != null -> SlotNotice.show(why)
                        else -> {
                            host.close()
                            SlotNotice.show(if (failed == 0) RomDeletePages.DONE else RomDeletePages.failed(failed, checked.files.size))
                        }
                    }
                }
            }
        }
    }

    /** Everything again, right before the first file goes. Null: go. Waiting transfers of the files are dropped here. */
    private fun refusal(chosen: List<RomDeleteCart>, checked: Checked): String? {
        val library = index()?.let { RomDelete.library(it) }.orEmpty()
        val uris = chosen.map { it.uri }
        val now = uris.mapNotNull { uri -> library.firstOrNull { it.uri == uri } }
        if (now.size != uris.size) return RomDelete.CHANGED
        when (val work = work(now, library)) {
            is RomDeleteWork.Refused -> return work.why
            is RomDeleteWork.Ready -> if (!RomDelete.same(checked.files, work.files)) return RomDelete.CHANGED
        }
        val open = items(checked)
        if (open.any { it.state == RomQState.RUNNING }) return RomDelete.TRANSFERRING
        val queue = RomRuntime.queue(ctx)
        // A failed one goes too: it may be tried again by itself, and would fetch the game back.
        for (i in open) if (i.state == RomQState.FAILED) queue.remove(i.id) else RomRuntime.cancelItem(ctx, i.id)
        if (transferring(checked)) return RomDelete.TRANSFERRING // one started meanwhile
        if (isPlaying()) return RomDeletePages.PLAYING
        return RomDelete.stayedAway(checked.stays, library, source, checked.files.mapTo(HashSet()) { it.place })
    }

    /** Records, then deletes. Returns how many files are left. */
    private fun remove(checked: Checked): Int {
        val records = RomDeleteRecords(checked.mapped, checked.data, checked.staying)
        records.before(core.store, RomTime.iso(System.currentTimeMillis()))
        val gone = RomDelete.run(checked.files) { deleteFile(it.doc) }
        try {
            val paths = records.after(core.store, gone)
            if (paths.isNotEmpty()) core.prefs.decided(paths)
        } catch (e: Exception) {
            // The files are gone all the same: a record too many is read only when its file is absent.
            Log.w(TAG, "Delete: the sync index was not updated", e)
        }
        Log.i(TAG, "Deleted ${gone.size} of ${checked.files.size} files from this device")
        return checked.files.size - gone.size
    }

    /** True when the file is gone. Never a folder: deleting one takes everything in it. */
    private fun deleteFile(doc: RomDoc): Boolean {
        val ref = writable(doc.uri) ?: return false
        if (doc.dir || source.isFolder(doc.uri) != false) return false
        if (RomLocal.delete(ctx, ref)) return true
        val entries = source.folderOf(doc.uri)?.let { source.list(it) } ?: return false
        return entries.none { it.uri == doc.uri }
    }

    private fun treeOf(uri: String): String = uri.substringBefore("/document/")

    /** What [RomLocal.delete] takes for the file: its address with a write grant, its path with All files access, or null. */
    private fun writable(uri: String): String? {
        val tree = Uri.parse(treeOf(uri))
        if (ctx.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }) return uri
        val root = RomLocal.treeFile(tree) ?: return null
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val id = DocumentsContract.getDocumentId(Uri.parse(uri))
        val base = if (rootId.endsWith(":")) rootId else "$rootId/"
        if (!id.startsWith(base)) return null
        val rel = id.substring(base.length)
        if (rel.isEmpty() || rel.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return File(root, rel).path
    }

    /** The folders as the document provider lists them. Only where document ids are paths, as on Android's own storage. */
    private inner class Folders : RomDeleteSource {
        override fun folderOf(uri: String): String? = try {
            val doc = Uri.parse(uri)
            val id = DocumentsContract.getDocumentId(doc)
            val root = DocumentsContract.getTreeDocumentId(doc)
            val parent = if ('/' in id) id.substringBeforeLast('/') else if (':' in id) id.substringBefore(':') + ":" else null
            if (parent == null || !(parent == root || parent.startsWith(if (root.endsWith(":")) root else "$root/"))) null
            else DocumentsContract.buildDocumentUriUsingTree(Uri.parse(treeOf(uri)), parent).toString()
        } catch (e: IllegalArgumentException) {
            null
        }

        override fun list(folder: String): List<RomDoc>? = try {
            val at = Uri.parse(folder)
            val tree = Uri.parse(treeOf(folder))
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(at))
            ctx.contentResolver.query(children, cols, null, null, null)?.use {
                val out = ArrayList<RomDoc>()
                while (it.moveToNext()) {
                    val mime = it.getString(2)
                    out.add(RomDoc(DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0)).toString(), it.getString(1) ?: "",
                        if (it.isNull(3)) -1L else it.getLong(3), if (it.isNull(4)) 0L else it.getLong(4),
                        // of no known type: treated as a folder, which is never deleted
                        dir = mime == null || mime == DocumentsContract.Document.MIME_TYPE_DIR))
                }
                out
            }
        } catch (e: Exception) {
            Log.w(TAG, "Delete: a folder can't be listed: " + e.javaClass.simpleName)
            null
        }

        override fun read(file: RomDoc): ByteArray? = try {
            ctx.contentResolver.openInputStream(Uri.parse(file.uri))?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (out.size() <= RomDelete.MAX_SHEET) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                if (out.size() > RomDelete.MAX_SHEET) null else out.toByteArray()
            }
        } catch (e: Exception) {
            null
        }

        /** Null when it can't be told. */
        fun isFolder(uri: String): Boolean? = try {
            ctx.contentResolver.query(Uri.parse(uri), arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use {
                if (!it.moveToFirst()) null else it.getString(0)?.let { m -> m == DocumentsContract.Document.MIME_TYPE_DIR }
            }
        } catch (e: Exception) {
            null
        }
    }

    private companion object {
        const val TAG = "RomDelete"
    }
}
