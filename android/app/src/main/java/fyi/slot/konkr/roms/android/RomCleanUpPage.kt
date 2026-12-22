package fyi.slot.konkr.roms.android

import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.RomBindings
import fyi.slot.konkr.roms.RomCleanUp
import fyi.slot.konkr.roms.RomCleanUpItem
import fyi.slot.konkr.roms.RomCleanUpResult
import fyi.slot.konkr.roms.RomHash
import fyi.slot.konkr.roms.RomIndexEntry
import fyi.slot.konkr.roms.RomLocalNow
import fyi.slot.konkr.roms.RomPages
import fyi.slot.konkr.roms.RomRemoveReport
import fyi.slot.konkr.roms.RomTicks
import fyi.slot.konkr.roms.RomTargets
import fyi.slot.konkr.roms.RomUiText
import fyi.slot.konkr.roms.RomSyncStore
import fyi.slot.konkr.roms.RomServerIndexCache
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageHost

/**
 * Library > ROM Sync > Clean Up ROMs (action 63, 40-app.md 5): a thin slot-page wrapper over [RomCleanUp].
 * All decisions live in [RomCleanUp] and the pages in [RomPages]; this class only fetches and deletes files.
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
        if (alive()) SlotNotice.show(text)
    }

    /**
     * Opens the page: a busy line while the listing is checked on [worker], then the result in its place. [then]
     * runs once, when the window is gone (also when the player gave up during the check).
     */
    fun show(then: () -> Unit = {}) {
        if (!alive()) { then(); return }
        val host = SlotPageHost(activity, onClosed = then)
        val checking = RomPages.cleanUpBusy(RomUiText.CHECKING_SERVER)
        host.open(checking)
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
                toast(RomUiText.cleanUpCheckFailed())
                ui { if (host.isCurrent(checking)) host.close() }
                return@execute
            }
            ui { if (alive() && host.isCurrent(checking)) present(host, result) }
        }
    }

    private fun present(host: SlotPageHost, result: RomCleanUpResult) {
        when (result) {
            is RomCleanUpResult.Unavailable -> host.replace(RomPages.cleanUpMessage(result.reason))
            is RomCleanUpResult.Ready ->
                if (result.suspect.isEmpty()) host.replace(ready(host, result))
                // 3a: stands in front of the list when the server's ROM drive looks unplugged. BACK is first.
                else host.replace(RomPages.cleanUpWarning(result.suspect) { replace(ready(host, result)) })
        }
    }

    private fun ready(host: SlotPageHost, result: RomCleanUpResult.Ready): SlotPage {
        if (result.items.isEmpty()) return RomPages.cleanUpMessage(
            (if (result.unreadable.isEmpty()) RomCleanUp.EMPTY_TEXT else RomUiText.NOTHING_TO_REMOVE) +
                RomUiText.unreadableNote(result.unreadable) + RomUiText.keptNote(result.kept))
        return RomPages.cleanUpList(RomTicks(result.items), result.kept, result.unreadable) { chosen ->
            open(RomPages.cleanUpConfirm(chosen) { remove(host, chosen) })
        }
    }

    /** Deletes [chosen] on [worker] behind a page that can't be left, then shows what was done. */
    private fun remove(host: SlotPageHost, chosen: List<RomCleanUpItem>) {
        val removing = RomPages.cleanUpBusy(RomUiText.REMOVING)
        host.replace(removing)
        host.busy = true
        worker.execute {
            var report: RomRemoveReport? = null
            try {
                val index = store.loadIndex(serverKey()).value
                report = RomCleanUp.remove(chosen, index, store, localNow = { localNow(it) }, rootReadable = rootCheck()) { deleteLocal(it) }
                rescan()
            } catch (e: Exception) {
                Log.e(TAG, "Clean Up ROMs removal failed", e)
                toast(RomUiText.cleanUpRemoveFailed())
            } finally {
                val done = report
                ui {
                    host.busy = false
                    when {
                        !host.isCurrent(removing) -> if (done != null) toast(RomUiText.removalText(done))
                        done != null -> host.replace(RomPages.cleanUpResult(done))
                        else -> host.close()
                    }
                }
            }
        }
    }

    /**
     * The planner's root-status guard (RomSyncCore.plan) for Clean Up: a system's ROM folder counts only when it is
     * there, its folder grant is still held and it lists at least one entry. Folders are looked up once per call.
     */
    private fun rootCheck(): (String) -> Boolean {
        val folders = try {
            RomRuntime.core(activity).deviceFolders(store.loadServerIndex().value?.data(), false).folders
        } catch (e: Exception) {
            emptyMap<String, RomSystemFolder>()
        }
        val bound = folders.mapValues { it.value.bound }
        val seen = HashMap<String, Boolean>()
        return { sys ->
            seen.getOrPut(sys) {
                // after a server rename the index still names the old folder: check the shelf's folder
                val f = RomBindings.cleanUpFolder(sys, bound)?.let { folders[it.dir] }
                f != null && try { RomLocal.canRead(activity, f.tree) && RomLocal.hasEntries(activity, f) } catch (e: Exception) { false }
            }
        }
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
