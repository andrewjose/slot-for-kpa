package fyi.slot.konkr.roms.android

import android.content.Context
import android.os.SystemClock
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.RomBoardToken
import fyi.slot.konkr.roms.RomCancelFlags
import fyi.slot.konkr.roms.RomCurrent
import fyi.slot.konkr.roms.RomIndexRecorder
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.roms.RomRequestProcessor
import fyi.slot.konkr.roms.RomRescanRule
import fyi.slot.konkr.roms.RomRunResult
import fyi.slot.konkr.roms.RomRunState
import fyi.slot.konkr.roms.RomStatus
import fyi.slot.konkr.roms.RomStatusWriter
import fyi.slot.konkr.roms.RomSystems
import fyi.slot.konkr.saves.cloud.PullWanted
import fyi.slot.konkr.sync.SyncActivity
import java.io.File
import fyi.slot.konkr.roms.RomSyncStore
import fyi.slot.konkr.roms.RomTransferEngine
import fyi.slot.konkr.roms.RomTransferGate
import fyi.slot.konkr.roms.RomTransferListener

/**
 * Runs the transfer queue once to the end (FIX-KOTLIN E): the body the foreground service's worker runs, shared with
 * [RomSyncJobService]'s fallback when Android refuses to start a foreground service from the background. Everything
 * it needs comes from the application context ([RomRuntime]), so it works in a cold process.
 *
 * Only one runner at a time ([RomRuntime.queueGate]); [run] returns null at once when another one holds the queue.
 * After a run in which items asked for a re-plan (a file appeared or changed on the device, or the server has the
 * path now), one automatic pass re-plans them and the queue runs once more.
 */
internal class RomQueueRunner(
    private val ctx: Context,
    private val stopRequested: () -> Boolean,
    /** The locks (the service); the job passes nothing. */
    private val onState: (RomRunState) -> Unit = {},
    /** The engine while it runs (null after), so Cancel can reach it. */
    private val onEngine: (RomTransferEngine?) -> Unit = {},
) {
    /** This run on the NOW row and the notification, under the service and under the job's fallback alike. */
    private val activity = RomBoardToken(SyncActivity)

    fun run(): RomRunResult? {
        if (!RomRuntime.queueGate.compareAndSet(false, true)) return null
        var drained = false
        try {
            val cancelGen = RomCancelFlags.allGeneration()
            var result = runOnce()
            // The re-plan scans and hashes: never while a game runs (test4, 7b); the next pass picks those files up.
            // Nor after Cancel All during this run (test4, 7d): the re-plan would queue the cancelled files again.
            if (result.first == RomRunResult.IDLE && result.second && !stopRequested() && !RomTransferGate.playing &&
                RomCancelFlags.allGeneration() == cancelGen) {
                try {
                    RomRuntime.core(ctx).pass(manual = false, start = false)
                } catch (e: Exception) {
                    Log.w(TAG, "re-plan failed: " + e.javaClass.simpleName)
                }
                if (RomRuntime.queue(ctx).pending() > 0 && !stopRequested()) result = runOnce()
            }
            drained = result.first == RomRunResult.IDLE || result.first == RomRunResult.WAITING
            return result.first
        } finally {
            RomRuntime.own.runEnded(RomRuntime.queue(ctx).snapshot(), drained)
            activity.end()
            onEngine(null)
            RomRuntime.activeEngine = null
            RomRuntime.queueGate.set(false)
        }
    }

    /** One engine run. Returns (result, some item asked for a re-plan). */
    private fun runOnce(): Pair<RomRunResult, Boolean> {
        val api = RomRuntime.api(ctx)
        if (api == null || !RomRuntime.core(ctx).configured()) {
            // No server, or Cloud Saves is Off (test4, 7g): nothing talks to the server; the queue keeps its items.
            RomRuntime.live.update { it.copy(state = RomRunState.ERROR, reason = if (api == null) "no server set up" else "Cloud Saves is off") }
            return Pair(RomRunResult.STOPPED, false)
        }
        val prefs = RomRuntime.cloudPrefs(ctx)
        val queue = RomRuntime.queue(ctx)
        val files = RomRuntime.files(ctx)
        val tracker = RomRuntime.tracker(ctx)
        val core = RomRuntime.core(ctx)
        val store = RomSyncStore(RomRuntime.stateDir(ctx))
        val serverKey = prefs.url
        val recorder = RomIndexRecorder(store, serverKey) { System.currentTimeMillis() }
        val writer = RomStatusWriter(api, prefs.deviceName, { System.currentTimeMillis() })
        val processor = RomRequestProcessor(api, prefs.deviceName, tracker, core) { RomRuntime.waitReason(ctx) }
        val touched = LinkedHashSet<String>()
        var batchTotal = queue.pending()
        var finished = 0
        var replans = false
        var engineRef: RomTransferEngine? = null
        // P8: games appear on the shelf while the queue runs; the scan at the end stays.
        val rescanRule = RomRescanRule(SystemClock::elapsedRealtime)

        fun rescanIfDue() {
            if (!rescanRule.due(RomTransferGate.playing || RomTransferGate.gameLoaded)) return
            try { RomSyncHooks.batchFinished?.invoke(LinkedHashSet(touched)) } catch (ex: Exception) { Log.w(TAG, "rescan hook failed: " + ex.javaClass.simpleName) }
        }

        fun publish(state: RomRunState, reason: String?, force: Boolean) {
            try {
                val l = RomRuntime.live.get()
                val cur = engineRef?.currentId?.let { id -> queue.get(id) }
                val current = cur?.let { RomCurrent(it.path, it.op, l.done, l.total, it.requestId) }
                val free = cur?.let { try { files.sinkFor(it.target).freeBytes() } catch (e: Exception) { -1L } } ?: -1L
                val systems = try { core.stats } catch (e: Exception) { emptyMap() }
                val snap = RomStatus.snapshot(prefs.deviceName, RomRuntime.appVersion(ctx), System.currentTimeMillis(), state, reason,
                    queue.snapshot(), current, cur?.id, tracker.statusRows(), free, systems)
                writer.publish(snap, force)
            } catch (e: Exception) {
                Log.w(TAG, "status write skipped: " + e.javaClass.simpleName)
            }
        }

        val listener = object : RomTransferListener {
            override fun onState(state: RomRunState, reason: String?) {
                RomRuntime.live.update { it.copy(state = state, reason = reason, count = batchTotal, index = (finished + 1).coerceAtMost(batchTotal.coerceAtLeast(1))) }
                activity.show(RomRuntime.live.get())
                try { this@RomQueueRunner.onState(state) } catch (e: Exception) { Log.w(TAG, "state hook failed") }
                publish(state, reason, false)
            }

            override fun onProgress(item: RomQueueItem, done: Long, total: Long) {
                RomRuntime.live.update { it.copy(path = item.path, op = item.op, done = done, total = total) }
                activity.show(RomRuntime.live.get())
                publish(RomRunState.RUNNING, null, false)
                rescanIfDue()
            }

            override fun onItemDone(item: RomQueueItem) {
                Log.i(TAG, (if (item.isPush) "uploaded " else "downloaded ") + item.path.substringAfterLast('/'))
                finished++
                touched.add(item.path.substringBefore('/'))
                wantSave(item)
                try { recorder.record(item, files.mtimeOf(item.target)) } catch (e: Exception) { Log.w(TAG, "index not updated: " + e.javaClass.simpleName) }
                processor.onQueue(queue.snapshot())
                rescanRule.itemDone(item, queue.snapshot())
                rescanIfDue()
            }

            override fun onItemFailed(item: RomQueueItem, error: String) {
                finished++
                Log.w(TAG, "transfer failed: ${item.op} ${item.path}: $error")
                // A cancel is Andrew's own choice, not a failure: no cross on the status bar for it.
                if (error != "Cancelled") RomRuntime.live.update { it.copy(failedSinceOpened = true) }
                processor.onQueue(queue.snapshot())
            }

            override fun onItemDropped(item: RomQueueItem, reason: String) {
                finished++
                item.requestId?.let { processor.onItemsDropped(it, reason) }
            }

            override fun onReplan(item: RomQueueItem) {
                replans = true
            }
        }

        queue.recover()
        try {
            processor.refresh()
            batchTotal = queue.pending()
        } catch (e: Exception) {
            Log.w(TAG, "requests not read: " + e.javaClass.simpleName)
        }
        // Files queued before the PC list changed: a resumed queue reads it again (offline keeps the copy).
        try { core.refreshPcRules(api) } catch (e: Exception) { Log.w(TAG, "PC list not read: " + e.javaClass.simpleName) }
        core.dropIgnoredFromQueue()
        batchTotal = queue.pending()
        val e = RomTransferEngine(
            api, files, queue, listener,
            sleep = { ms -> sleepInterruptibly(ms) },
            waitReason = { RomRuntime.waitReason(ctx) },
            own = RomRuntime.own::covers,
            stopRequested = stopRequested,
            baseOf = { path -> try { store.loadIndex(serverKey).value.get(path)?.base } catch (ex: Exception) { null } },
            syncedMtimeOf = { path -> try { store.loadIndex(serverKey).value.get(path)?.mtime } catch (ex: Exception) { null } },
            cancelRequested = { id -> RomCancelFlags.consume(id) },
        )
        engineRef = e
        RomRuntime.activeEngine = e
        onEngine(e)
        val result = e.run()
        engineRef = null
        RomRuntime.activeEngine = null
        onEngine(null)
        val state = when (result) {
            RomRunResult.AUTH -> RomRunState.ERROR
            RomRunResult.NO_SPACE -> RomRunState.ERROR
            RomRunResult.WAITING -> RomRuntime.live.get().state
            else -> RomRunState.IDLE
        }
        RomRuntime.live.update { it.copy(state = state, path = null, done = 0, total = 0) }
        activity.show(RomRuntime.live.get())
        processor.onQueue(queue.snapshot())
        try { processor.clearFinished() } catch (ex: Exception) { Log.w(TAG, "requests not cleared: " + ex.javaClass.simpleName) }
        publish(state, RomRuntime.live.get().reason, true)
        if (touched.isNotEmpty()) {
            try { RomSyncHooks.batchFinished?.invoke(touched) } catch (ex: Exception) { Log.w(TAG, "rescan hook failed: " + ex.javaClass.simpleName) }
        }
        return Pair(result, replans)
    }

    /** G1: a game that just came down has its cloud save looked for, once the library holds it. */
    private fun wantSave(item: RomQueueItem) {
        if (!item.isDownload) return
        try {
            val shelf = RomSystems.platformOf(item.path.substringBefore('/')) ?: return
            val dir = File(ctx.filesDir, "SaveCloud")
            dir.mkdirs()
            PullWanted(File(dir, "pull-wanted.tsv")).add(shelf, item.path)
        } catch (e: Exception) {
            Log.w(TAG, "save not noted: " + e.javaClass.simpleName)
        }
    }

    private fun sleepInterruptibly(ms: Long) {
        var left = ms
        while (left > 0 && !stopRequested()) {
            val step = minOf(left, 1_000L)
            try { Thread.sleep(step) } catch (e: InterruptedException) { return }
            left -= step
        }
    }

    private companion object {
        const val TAG = "RomQueueRunner"
    }
}
