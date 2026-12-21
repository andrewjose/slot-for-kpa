package fyi.slot.konkr.roms.android

import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.widget.Toast
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.SlotModalDialog
import fyi.slot.konkr.SlotToast
import fyi.slot.konkr.roms.RomCleanUp
import fyi.slot.konkr.roms.RomCleanUpItem
import fyi.slot.konkr.roms.RomCleanUpResult
import fyi.slot.konkr.roms.RomHash
import fyi.slot.konkr.roms.RomIndexEntry
import fyi.slot.konkr.roms.RomLocalNow
import fyi.slot.konkr.roms.RomTargets
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomSyncStore
import fyi.slot.konkr.roms.RomServerIndexCache
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Library > Clean Up ROMs (action 63, 40-app.md 5): a thin SlotModalDialog wrapper over [RomCleanUp].
 * All decisions live in [RomCleanUp]; this class only fetches, shows cards and deletes files.
 *
 * Wiring (done by RomUi, WP-12): [store] is the `files/rom-sync/` state folder, [serverKey] the
 * server base URL recorded in the sync index, [fetchListing] returns a fresh complete
 * `/roms/index.json?include_ignored=1` as a cache object (null when the server cannot be reached),
 * [isIgnored] applies the layered ignore rules, [rescan] triggers the library rescan.
 * CI-unverified: this Android class is not compiled or run locally.
 */
internal class RomCleanUpPage(
    private val activity: Activity,
    /** The background thread for the server fetch and the deletes ("slot-rom-ui", RomUi's own executor). */
    private val worker: Executor,
    private val uiHandler: Handler,
    private val store: RomSyncStore,
    private val serverKey: () -> String,
    private val fetchListing: () -> RomServerIndexCache?,
    private val isIgnored: (String) -> Boolean,
    private val rescan: () -> Unit,
) {
    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) block() else uiHandler.post { block() }
    }

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    private fun toast(text: String) = ui {
        if (alive()) SlotToast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }

    /** Opens the page: checks the listing on [worker], then shows the dialog on the UI thread. */
    fun show(then: () -> Unit = {}) {
        toast("Checking the server...")
        worker.execute {
            val result: RomCleanUpResult
            try {
                val index = store.loadIndex(serverKey()).value
                val cache = store.loadServerIndex().value
                result = RomCleanUp.load(index, cache, System.currentTimeMillis(), fetchListing, isIgnored, localNow = { localNow(it) },
                    rootReadable = rootCheck())
                if (result is RomCleanUpResult.Ready && result.refreshed) store.saveServerIndex(result.cache)
            } catch (e: Exception) {
                Log.e(TAG, "Clean Up ROMs check failed", e)
                toast("Something went wrong checking the server. Nothing was removed.")
                ui { then() }
                return@execute
            }
            ui { if (alive()) present(result, then) else then() }
        }
    }

    private fun present(result: RomCleanUpResult, then: () -> Unit) {
        when (result) {
            is RomCleanUpResult.Unavailable -> message("CLEAN UP ROMS", result.reason, then)
            is RomCleanUpResult.Ready ->
                if (result.suspect.isEmpty()) ready(result, then) else warn(result, then)
        }
    }

    private fun ready(result: RomCleanUpResult.Ready, then: () -> Unit) {
        if (result.items.isEmpty()) message("CLEAN UP ROMS",
            (if (result.unreadable.isEmpty()) RomCleanUp.EMPTY_TEXT else "Nothing to remove right now.") +
                unreadableNote(result.unreadable) + keptNote(result.kept), then)
        else list(result.items, result.kept, result.unreadable, then)
    }

    /** 3a: stands in front of the list when the server's ROM drive looks unplugged. BACK is first (the safe action). */
    private fun warn(result: RomCleanUpResult.Ready, then: () -> Unit) {
        var showAnyway = false
        val d = SlotModalDialog(activity, "CHECK THE SERVER", RomCleanUp.suspectText(result.suspect),
            onDismiss = { if (!showAnyway) then() })
        d.addButton("BACK") { d.dismiss() }
        d.addButton("SHOW ANYWAY") {
            showAnyway = true
            d.dismiss()
            if (alive()) ready(result, then) else then()
        }
        d.show()
    }

    private fun message(title: String, text: String, then: () -> Unit) {
        val d = SlotModalDialog(activity, title, text, onDismiss = then)
        d.addButton("OK") { d.dismiss() }
        d.show()
    }

    /** test5: games the server no longer has but that changed here; never offered for removal. */
    private fun keptNote(kept: List<RomCleanUpItem>): String =
        if (kept.isEmpty()) "" else "\n\nKept (" + RomCleanUp.KEPT_TEXT.lowercase() + "): " +
            kept.take(5).joinToString(", ") { it.title } + (if (kept.size > 5) " and ${kept.size - 5} more" else "") + "."

    /** test5 round 2: systems whose ROM folder here is missing or unreadable; their games are not checked. */
    private fun unreadableNote(systems: List<String>): String =
        if (systems.isEmpty()) "" else "\n\nNot checked: the ROM folder for " + systems.joinToString(", ") { it.uppercase(Locale.ROOT) } +
            " can't be read right now (card removed or folder access lost), so nothing there is listed."

    /**
     * The planner's root-status guard (RomSyncCore.plan) for Clean Up: a system's ROM folder counts only when it is
     * there, its folder grant is still held and it lists at least one entry. Folders are looked up once per call.
     */
    private fun rootCheck(): (String) -> Boolean {
        val folders = try { RomLocal.folders(activity, RomRuntime.romRoots(activity)) } catch (e: Exception) { emptyMap() }
        val seen = HashMap<String, Boolean>()
        return { sys ->
            seen.getOrPut(sys) {
                val f = folders[sys.lowercase(Locale.ROOT)]
                f != null && try { RomLocal.canRead(activity, f.tree) && RomLocal.hasEntries(activity, f) } catch (e: Exception) { false }
            }
        }
    }

    private fun list(items: List<RomCleanUpItem>, kept: List<RomCleanUpItem>, unreadable: List<String>, then: () -> Unit) {
        val selected = BooleanArray(items.size)
        val d = SlotModalDialog(activity, "NO LONGER ON THE SERVER",
            "These games came from the server and it no longer has them. Tick what to remove from this device." +
                unreadableNote(unreadable) + keptNote(kept),
            messageLines = if (kept.isEmpty() && unreadable.isEmpty()) 3 else 6, scrollButtons = true, onDismiss = then)
        val cards = ArrayList<SlotModalDialog.Card>()
        items.forEachIndexed { i, item ->
            val card = d.addCard(cardLines(item, false)) {
                selected[i] = !selected[i]
                cards[i].setLine(0, cardLines(item, selected[i])[0])
            }
            cards.add(card)
        }
        d.addButton("REMOVE SELECTED") {
            val chosen = items.filterIndexed { i, _ -> selected[i] }
            if (chosen.isEmpty()) d.setError("Tick at least one game first.") else {
                d.setError("")
                confirm(chosen, d)
            }
        }
        d.addButton("KEEP ALL") { d.dismiss() }
        d.show()
    }

    private fun cardLines(item: RomCleanUpItem, ticked: Boolean): List<String> {
        val synced = item.lastSynced?.substringBefore('T') ?: "unknown"
        return listOf(
            (if (ticked) "[x] " else "[ ] ") + item.title,
            "${item.system.uppercase()} \u00b7 ${RomSyncPlan.fmt(item.bytes)} \u00b7 ${item.files.size} file(s) \u00b7 last synced $synced")
    }

    private fun confirm(chosen: List<RomCleanUpItem>, parent: SlotModalDialog) {
        val c = SlotModalDialog(activity, "REMOVE FROM THIS DEVICE", RomCleanUp.confirmText(chosen))
        // The safe action comes first.
        c.addButton("CANCEL") { c.dismiss() }
        c.addButton("REMOVE") {
            c.setBusy(true)
            worker.execute {
                try {
                    val index = store.loadIndex(serverKey()).value
                    val report = RomCleanUp.remove(chosen, index, store, localNow = { localNow(it) }, rootReadable = rootCheck()) { deleteLocal(it) }
                    val keptText = if (report.kept.isEmpty()) "" else
                        " Kept ${report.kept.size} ${if (report.kept.size == 1) "game" else "games"} changed on this device since the list; their files were not deleted."
                    val notDeleted = report.failedPaths.size - report.keptFiles
                    val text = (if (notDeleted <= 0)
                        "Removed ${report.removedFiles} file(s), freed ${RomSyncPlan.fmt(report.freedBytes)}."
                    else "Removed ${report.removedFiles} file(s); $notDeleted could not be deleted and stay listed.") + keptText
                    toast(text)
                    rescan()
                } catch (e: Exception) {
                    Log.e(TAG, "Clean Up ROMs removal failed", e)
                    toast("Something went wrong. Some files may not have been removed.")
                }
                ui { c.setBusy(false); c.dismiss(); parent.dismiss() }
            }
        }
        c.show()
    }

    /** The device copy of [e] now (test5): size, mtime and a lazy hash; null when the entry has no local reference. */
    private fun localNow(e: RomIndexEntry): RomLocalNow? {
        val ref = e.local ?: return null
        val files = RomRuntime.files(activity)
        val sink = files.sinkFor(ref)
        val name = RomTargets.parse(ref).name
        return RomLocalNow(sink.size(name), files.mtimeOf(ref)) { sink.openRead(name)?.use { RomHash.contentHash(it) } }
    }

    /** True when the file is gone afterwards (deleted now or already absent). Never throws. */
    private fun deleteLocal(e: RomIndexEntry): Boolean {
        val ref = e.local ?: return true
        // The index stores target strings (a real path, or tree uri + newline + relative path), see RomTargets.
        return RomLocal.delete(activity, ref)
    }

    private companion object {
        const val TAG = "RomCleanUp"
    }
}
