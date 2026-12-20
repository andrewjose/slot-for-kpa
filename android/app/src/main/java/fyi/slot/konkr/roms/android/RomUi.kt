package fyi.slot.konkr.roms.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import fyi.slot.konkr.RomFolders
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.SlotModalDialog
import fyi.slot.konkr.SlotToast
import fyi.slot.konkr.SlotTransitions
import fyi.slot.konkr.roms.IgnoreRules
import fyi.slot.konkr.roms.ROM_SLOT_SYSTEMS
import fyi.slot.konkr.roms.RomAction
import fyi.slot.konkr.roms.RomCleanUp
import fyi.slot.konkr.roms.RomClass
import fyi.slot.konkr.roms.RomFirstPush
import fyi.slot.konkr.roms.RomHash
import fyi.slot.konkr.roms.RomHostResult
import fyi.slot.konkr.roms.RomIndexData
import fyi.slot.konkr.roms.RomIndexEntry
import fyi.slot.konkr.roms.RomJson
import fyi.slot.konkr.roms.RomLocalFile
import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.roms.RomOp
import fyi.slot.konkr.roms.RomPlan
import fyi.slot.konkr.roms.RomPlanInput
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.roms.RomReqEntry
import fyi.slot.konkr.roms.RomRequestHost
import fyi.slot.konkr.roms.RomRequestProcessor
import fyi.slot.konkr.roms.RomRootStatus
import fyi.slot.konkr.roms.RomRun
import fyi.slot.konkr.roms.RomServerFile
import fyi.slot.konkr.roms.RomServerIndexCache
import fyi.slot.konkr.roms.RomSetStore
import fyi.slot.konkr.roms.RomStatusHub
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomSyncPrefs
import fyi.slot.konkr.roms.RomSyncStore
import fyi.slot.konkr.roms.RomSystemRow
import fyi.slot.konkr.roms.RomSystemStatus
import fyi.slot.konkr.roms.RomTargets
import fyi.slot.konkr.roms.RomTime
import fyi.slot.konkr.roms.RomUiText
import fyi.slot.konkr.roms.RomUnit
import fyi.slot.konkr.roms.RomUnits
import fyi.slot.konkr.roms.romKey
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavFetched
import fyi.slot.konkr.saves.cloud.DavIndexQuery
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.android.SharedPrefsStore
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** What the ROM Sync page shows (read on a background thread). */
internal class RomPageData(
    val rows: List<RomSystemRow>,
    val removedCount: Int,
    val localOnlyCount: Int,
    val pending: List<RomReqEntry>,
    val serverLine: String,
)

/** A plan with what it was built from: where each system lives and which local file each path is. */
internal class RomPlanned(
    val plan: RomPlan,
    val input: RomPlanInput,
    val folders: Map<String, RomSystemFolder>,
    val server: RomIndexData?,
)

/** `getStringSet` / `putStringSet` of a SharedPreferences file (the Server Library reads `push_answered` as a set). */
private class PrefsSetStore(private val p: SharedPreferences) : RomSetStore {
    override fun getSet(key: String): Set<String> = HashSet(p.getStringSet(key, emptySet()) ?: emptySet())
    override fun putSet(key: String, value: Set<String>) { p.edit().putStringSet(key, HashSet(value)).apply() }
}

/**
 * ROM Sync's wiring (40-app.md 2, WP-12): owns the settings ([prefs]), the state folder ([store]), the hooks the
 * transfer side calls ([RomSyncHooks]), the planning glue (scan, plan, enqueue) and the three Library pages. It
 * reuses the Cloud Saves account ([cloudPrefs]) and has no account of its own. Every failure is logged and swallowed
 * like CloudUi; credentials are never logged.
 *
 * Threads: the UI thread only builds dialogs. Network, scanning and planning run on a single thread
 * ("slot-rom-ui"); the transfers run in RomTransferService.
 *
 * CI-unverified: this Android class is not compiled or run locally.
 */
internal class RomUi(
    private val activity: Activity,
    private val gameLoader: Executor,
    private val uiHandler: Handler,
    private val isPlaying: () -> Boolean,
    private val cloudPrefs: CloudPrefs,
    /** Every ROM folder the library scans (MainActivity.romRoots). */
    private val romRoots: () -> List<RomFolders.Root>,
    /** Asks the library to rescan (a quiet scan on its own thread). */
    private val rescan: () -> Unit,
    /** Opens the Cloud Saves page (UI action 57). */
    private val openCloudSaves: () -> Unit,
) : RomRequestHost {
    private val ctx: Context = activity.applicationContext

    private val rawPrefs = ctx.getSharedPreferences(RomRuntime.PREFS_FILE, Context.MODE_PRIVATE)
    val prefs = RomSyncPrefs(SharedPrefsStore(rawPrefs), PrefsSetStore(rawPrefs))
    val store = RomSyncStore(RomRuntime.stateDir(ctx))

    private val net: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-rom-ui").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
    }

    @Volatile private var stats: Map<String, RomSystemStatus> = emptyMap()
    private var processorObj: RomRequestProcessor? = null

    private val cleanUp: RomCleanUpPage by lazy {
        RomCleanUpPage(
            activity, gameLoader, uiHandler, store,
            { cloudPrefs.url },
            { fetchListing() },
            { path -> ignoreSet().check(path, false).ignored },
            { rescan() },
        )
    }

    private val settings: RomSettingsPage by lazy { RomSettingsPage(activity, this) }

    /** True when a Cloud Saves server is set up (ROM Sync has no server of its own). */
    fun configured(): Boolean = cloudPrefs.url.isNotBlank() && cloudPrefs.user.isNotBlank()

    // ------------------------------------------------------------------------------------------ app start

    /** Called once from MainActivity: sets the hooks, schedules the job, answers waiting requests. Never throws. */
    fun start() {
        try {
            RomStatusHub.source = { RomRuntime.live.get() }
            RomStatusHub.enabled = { configured() }
            RomSyncHooks.requestHost = this
            RomSyncHooks.automaticPass = { _ -> automaticPass(manual = false) }
            RomSyncHooks.systemStatus = { stats }
            RomSyncHooks.batchFinished = { touched -> onBatchFinished(touched) }
            ServerLibraryHooks.onOpened = { _ -> onServerLibraryOpened() }
            RomSyncJobs.schedule(ctx)
            if (!configured()) return
            net.execute {
                try {
                    refreshRequests()
                    val last = prefs.lastCheckMs
                    val due = last == null || System.currentTimeMillis() - last > RomSyncJobs.PERIOD_MS
                    if (due && RomRuntime.waitReason(ctx) == null && !isPlaying()) automaticPass(manual = false)
                    ui { askPendingRequest() }
                } catch (e: Exception) {
                    Log.w(TAG, "start check failed: " + e.javaClass.simpleName)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ROM Sync start failed: " + e.javaClass.simpleName)
        }
    }

    /**
     * The request check for the Server Library (it calls this on open and every 30 s once
     * `ServerLibraryHooks.onOpened = { romUi.onServerLibraryOpened() }` is set; see the WP-12 notes).
     */
    fun onServerLibraryOpened() {
        try { refreshRequests() } catch (e: Exception) { Log.w(TAG, "request check failed: " + e.javaClass.simpleName) }
    }

    private fun onBatchFinished(touched: Set<String>) {
        Log.i(TAG, "batch finished: " + touched.joinToString(","))
        ui { rescan() }
    }

    // ------------------------------------------------------------------------------------------ small helpers

    fun ui(block: () -> Unit) {
        if (Looper.myLooper() === Looper.getMainLooper()) block() else uiHandler.post { block() }
    }

    private fun alive(): Boolean = !activity.isDestroyed && !activity.isFinishing

    fun toast(text: String) = ui {
        if (alive()) SlotToast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }

    fun runNet(block: () -> Unit) {
        net.execute {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "background step failed: " + e.javaClass.simpleName)
            }
        }
    }

    private fun nowIso(): String = RomTime.iso(System.currentTimeMillis())

    fun ignoreSet() = IgnoreRules.layered(serverRules(), prefs.deviceRules)

    fun serverRules(): String = try {
        store.loadServerIndex().value?.data()?.serverRules.orEmpty()
    } catch (e: Exception) {
        ""
    }

    // ------------------------------------------------------------------------------------------ the three pages

    /** UI action 61: Settings > Library > ROM Sync. */
    fun showSettings() {
        if (!configured()) { notConfigured(); return }
        settings.show()
    }

    /** UI action 62: the Server Library (WP-13's activity, found by name so both branches merge cleanly). */
    fun showServerLibrary() {
        if (!configured()) { notConfigured(); return }
        try {
            val cls = Class.forName("fyi.slot.konkr.roms.android.ServerLibraryActivity")
            activity.startActivity(Intent(activity, cls))
            SlotTransitions.open(activity)
        } catch (e: ClassNotFoundException) {
            toast("The Server Library is not in this build.")
        } catch (e: Exception) {
            Log.w(TAG, "Cannot open the Server Library: " + e.javaClass.simpleName)
            toast("Couldn't open the Server Library.")
        }
    }

    /** UI action 63: Library > Clean Up ROMs (WP-14's page). */
    fun showCleanUp() {
        if (!configured()) { notConfigured(); return }
        cleanUp.show()
    }

    /** The shared "Set up Cloud Saves first" message with a button to the Cloud Saves page (action 57). */
    fun notConfigured() = ui {
        if (alive()) {
            val d = SlotModalDialog(activity, RomUiText.TITLE, RomUiText.NOT_CONFIGURED)
            d.addButton("OPEN CLOUD SAVES") { d.dismiss(); openCloudSaves() }
            d.addButton("CLOSE") { d.dismiss() }
            d.show()
        }
    }

    // ------------------------------------------------------------------------------------------ server listing

    private fun parseCache(body: ByteArray, etag: String?): RomServerIndexCache? = try {
        RomServerIndexCache(etag, nowIso(), RomJson.obj(RomJson.parse(String(body, Charsets.UTF_8)), "index"))
    } catch (e: Exception) {
        null
    }

    /**
     * `GET /roms/index.json?units=1&include_ignored=1` (conditional on the stored copy). The result's `fetched` is
     * now (UTC ISO-8601); null when the server cannot be reached or answers something unusable. Does not store it.
     */
    fun fetchListing(): RomServerIndexCache? {
        val api = RomRuntime.api(ctx) ?: return null
        val prior = try { store.loadServerIndex().value } catch (e: Exception) { null }
        val r = api.index(DavIndexQuery(includeIgnored = true, units = true), prior?.etag)
        if (r !is DavOk) {
            if (r is DavFailure) Log.w(TAG, "listing failed: " + r.javaClass.simpleName + " " + r.status)
            return null
        }
        return when (val v = r.value) {
            is DavFetched.NotModified -> prior?.let { RomServerIndexCache(it.etag, nowIso(), it.body) }
            is DavFetched.Changed -> parseCache(v.bytes, v.etag)
        }
    }

    /** The listing to plan with: a fresh one (stored), else the stored copy marked not ok. Pair(cache, ok). */
    private fun listing(): Pair<RomServerIndexCache?, Boolean> {
        val fresh = fetchListing()
        if (fresh != null) {
            try { store.saveServerIndex(fresh) } catch (e: Exception) { Log.w(TAG, "cannot store the listing") }
            return Pair(fresh, true)
        }
        val old = try { store.loadServerIndex().value } catch (e: Exception) { null }
        return Pair(old, false)
    }

    /** A stored listing fetched less than five minutes ago, else a fresh one. */
    private fun recentListing(): Pair<RomServerIndexCache?, Boolean> {
        val stored = try { store.loadServerIndex().value } catch (e: Exception) { null }
        if (stored != null && !RomCleanUp.isStale(stored.fetched, System.currentTimeMillis() - (24L * 3600_000L - 5L * 60_000L))) {
            return Pair(stored, true)
        }
        return listing()
    }

    // ------------------------------------------------------------------------------------------ planning

    private fun sheetTexts(files: List<RomLocalFile>): Map<String, String> {
        val out = HashMap<String, String>()
        val rf = RomRuntime.files(ctx)
        for (f in files) {
            val ext = f.path.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext != "m3u" && ext != "cue" && ext != "gdi" && ext != "ccd" && ext != "mds") continue
            if (f.size > 262144L) continue
            try {
                val t = RomTargets.parse(f.ref)
                val h = rf.sinkFor(f.ref).openRead(t.name) ?: continue
                h.use { out[f.path] = String(it.readAt(0L, f.size.toInt()), Charsets.UTF_8) }
            } catch (e: Exception) {
                // an unreadable sheet only means its units are grouped by name
            }
        }
        return out
    }

    private fun localHash(f: RomLocalFile): String? = try {
        val t = RomTargets.parse(f.ref)
        RomRuntime.files(ctx).sinkFor(f.ref).openRead(t.name)?.use { RomHash.contentHash(it) }
    } catch (e: Exception) {
        null
    }

    /**
     * Builds the planner input and runs the plan. [systems] null: every system (modes decide); [unitIds] set: an
     * explicit get of those units (works in every mode).
     */
    fun plan(run: RomRun, systems: List<String>?, unitIds: Set<String>?, cache: RomServerIndexCache?, listingOk: Boolean): RomPlanned {
        val data = try { cache?.data() } catch (e: Exception) { null }
        val folders = RomLocal.folders(ctx, romRoots())
        val serverDirs = data?.files?.map { it.path.substringBefore('/').lowercase(Locale.ROOT) }?.toSet() ?: emptySet<String>()
        val all = LinkedHashSet<String>()
        all.addAll(folders.keys)
        all.addAll(serverDirs)
        val wanted: List<String> = if (unitIds != null && data != null) {
            data.units.filter { it.id in unitIds }.map { it.system.lowercase(Locale.ROOT) }.distinct()
        } else {
            systems?.map { it.lowercase(Locale.ROOT) } ?: all.toList()
        }
        val modes = HashMap<String, RomMode>()
        for (d in all) modes[d] = prefs.mode(d)
        val explicit = unitIds != null
        val local = ArrayList<RomLocalFile>()
        val roots = HashMap<String, RomRootStatus>()
        var free = -1L
        for (d in wanted) {
            val f = folders[d] ?: continue
            if (!explicit && modes[d] == RomMode.OFF) continue
            roots[d] = RomRootStatus(RomLocal.canRead(ctx, f.tree))
            try { local.addAll(RomLocal.scan(ctx, f)) } catch (e: Exception) { roots[d] = RomRootStatus(false) }
            val fb = try { RomRuntime.files(ctx).sinkFor(f.target("x")).freeBytes() } catch (e: Exception) { -1L }
            if (fb >= 0 && (free < 0 || fb < free)) free = fb
        }
        val input = RomPlanInput(
            run = run,
            systems = wanted,
            index = data,
            listingOk = listingOk,
            local = local,
            localSheets = sheetTexts(local),
            state = store.loadIndex(cloudPrefs.url).value,
            removedHere = store.loadRemoved().value,
            localOnly = store.loadLocalOnly().value,
            pushAnswered = prefs.pushAnswered(),
            ignore = IgnoreRules.layered(data?.serverRules ?: "", prefs.deviceRules),
            modes = modes,
            rootStatus = roots,
            device = cloudPrefs.deviceName,
            freeBytes = free,
            localHash = { f -> localHash(f) },
        )
        val plan = if (unitIds != null) RomSyncPlan.planGet(input, unitIds) else RomSyncPlan.plan(input)
        applyPlanState(plan, input)
        updateStats(input, plan, data)
        return RomPlanned(plan, input, folders, data)
    }

    /** Records what the plan learned: bases of identical files, cached hashes, files found removed. */
    private fun applyPlanState(plan: RomPlan, input: RomPlanInput) {
        try {
            val idx = input.state
            var changed = false
            val localByKey = HashMap<String, RomLocalFile>()
            for (f in input.local) localByKey[romKey(f.path)] = f
            for (b in plan.newBases) {
                val l = localByKey[romKey(b.path)] ?: continue
                val cur = idx.get(b.path)
                idx.put(RomIndexEntry(b.path, l.ref, l.size, l.mtime, b.hash, b.hash, cur?.origin ?: "matched", cur?.synced))
                changed = true
            }
            for (n in plan.hashNotes) {
                val cur = idx.get(n.path) ?: continue
                if (cur.base == null) continue
                idx.put(cur.copy(hash = n.hash, size = n.size, mtime = n.mtime, local = localByKey[romKey(n.path)]?.ref ?: cur.local))
                changed = true
            }
            if (changed) store.saveIndex(idx)
            if (plan.newlyRemoved.isNotEmpty()) {
                val removed = input.removedHere
                val stamp = nowIso()
                for (e in plan.newlyRemoved) removed.record(e.copy(removed = stamp))
                store.saveRemoved(removed)
            }
        } catch (e: Exception) {
            Log.w(TAG, "plan state not saved: " + e.javaClass.simpleName)
        }
    }

    private fun updateStats(input: RomPlanInput, plan: RomPlan, data: RomIndexData?) {
        try {
            val out = LinkedHashMap<String, RomSystemStatus>()
            for (d in input.systems) {
                val units = data?.units?.count { it.system.equals(d, true) } ?: 0
                val paths = input.local.filter { it.path.substringBefore('/').equals(d, true) }.map { it.path }
                val here = RomUnits.group(paths, input.localSheets).size
                val newPaths = plan.classes.filter { it.cls == RomClass.NEW_HERE && it.path.substringBefore('/').equals(d, true) }.map { it.path }
                val newHere = RomUnits.group(newPaths, emptyMap()).size
                val removed = input.removedHere.paths.values.count { it.path.substringBefore('/').equals(d, true) }
                out[d.uppercase(Locale.ROOT)] = RomSystemStatus(RomUiText.modeWire(input.modes[d] ?: RomMode.ON_DEMAND), units, here, newHere, removed)
            }
            stats = out
        } catch (e: Exception) {
            Log.w(TAG, "stats not updated")
        }
    }

    // ------------------------------------------------------------------------------------------ enqueue

    /**
     * Turns a plan into queue items (40-app.md 6.3). Conflict renames happen first; a rename that fails leaves that
     * file alone and nothing is queued for it (never download over a copy that could not be moved). Returns the
     * number of items queued.
     */
    fun enqueue(p: RomPlanned, requestId: String?, filter: (RomAction) -> Boolean = { true }): Int {
        val plan = p.plan
        val queue = RomRuntime.queue(ctx)
        val serverFiles = HashMap<String, RomServerFile>()
        p.server?.files?.forEach { serverFiles[romKey(it.path)] = it }
        val localByKey = HashMap<String, RomLocalFile>()
        for (f in p.input.local) localByKey[romKey(f.path)] = f
        val blockedGets = HashSet<String>()
        val blockedPushes = HashSet<String>()
        val movedTo = HashMap<String, String>()
        for (a in plan.actions) {
            if (a.op != RomOp.CONFLICT) continue
            for ((from, to) in a.moves) {
                val f = localByKey[romKey(from)] ?: continue
                val folder = p.folders[from.substringBefore('/').lowercase(Locale.ROOT)]
                if (folder == null) {
                    blockedGets.add(romKey(from)); blockedPushes.add(romKey(to))
                    continue
                }
                val toTarget = folder.target(to.substringAfter('/'))
                if (RomLocal.move(ctx, f.ref, toTarget)) {
                    movedTo[romKey(to)] = toTarget
                    try {
                        if (p.input.state.remove(from) != null) store.saveIndex(p.input.state)
                    } catch (e: Exception) {
                        // the index is rebuilt by the next pass
                    }
                } else {
                    blockedGets.add(romKey(from)); blockedPushes.add(romKey(to))
                    toast("Couldn't move " + from.substringAfterLast('/') + " aside; it was left alone.")
                }
            }
        }
        var n = 0
        val added = nowIso()
        for (a in plan.actions) {
            if (!filter(a)) continue
            val folder = p.folders[a.path.substringBefore('/').lowercase(Locale.ROOT)]
            if (a.op == RomOp.GET || a.op == RomOp.UPDATE) {
                if (romKey(a.path) in blockedGets || folder == null) continue
                val s = serverFiles[romKey(a.path)]
                queue.add(RomQueueItem("", if (a.op == RomOp.GET) "get" else "update", a.path, a.unit, a.size,
                    s?.etag, s?.hash, folder.target(a.path.substringAfter('/')), requestId = requestId, added = added))
                n++
            } else if (a.op == RomOp.PUSH) {
                if (romKey(a.path) in blockedPushes) continue
                val target = movedTo[romKey(a.path)] ?: localByKey[romKey(a.path)]?.ref ?: continue
                queue.add(RomQueueItem("", "push", a.path, null, a.size, null, null, target, requestId = requestId, added = added))
                n++
            }
        }
        return n
    }

    /** Starts the transfer service for what was queued. */
    fun startTransfers(manual: Boolean) {
        try {
            if (RomRuntime.queue(ctx).pending() > 0) RomTransferService.start(ctx, manual)
        } catch (e: Exception) {
            Log.w(TAG, "cannot start the transfer service: " + e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------------------------------ passes

    /**
     * The automatic pass (40-app.md 6.1): fetch the listing, plan every non-off system, enqueue. [manual] is Check
     * Now: it starts the service as Andrew's own run (Wi-Fi-only and charging-only do not apply once) and asks the
     * first-push question; a background pass never asks, it just does not push for that system yet.
     */
    fun automaticPass(manual: Boolean): Int {
        if (!configured()) return 0
        val (cache, ok) = listing()
        if (cache == null) {
            if (manual) toast("The server can't be reached.")
            return 0
        }
        val p = plan(RomRun.AUTO, null, null, cache, ok)
        val n = enqueue(p, null)
        prefs.lastCheckMs = System.currentTimeMillis()
        if (manual) {
            if (p.plan.askFirstPush.isNotEmpty()) ui { askFirstPush(p.plan.askFirstPush, 0) }
            else if (n == 0) toast(if (ok) "Nothing to transfer." else "The server list is out of date; only safe downloads were planned.")
        }
        startTransfers(manual)
        return n
    }

    /** Check Now (ROM Sync page): a pass on the net thread, then a refresh of the request queue. */
    fun checkNow(then: () -> Unit) {
        runNet {
            try {
                refreshRequests()
                automaticPass(manual = true)
            } finally {
                ui { then() }
            }
        }
    }

    /** The first-push question (30-operations.md 7.3), one system at a time; answering re-runs the pass. */
    private fun askFirstPush(asks: List<RomFirstPush>, i: Int) {
        if (i >= asks.size) { runNet { automaticPass(manual = true) }; return }
        if (!alive()) return
        val a = asks[i]
        val text = a.system.uppercase(Locale.ROOT) + ": " + a.files.size + " file(s) on this device are not on the server (" +
            RomSyncPlan.fmt(a.bytes) + "). Upload them so your other devices can get them?"
        val d = SlotModalDialog(activity, "UPLOAD NEW ROMS?", text, messageLines = 4)
        val answer = { ans: RomSyncPlan.FirstPushAnswer ->
            d.dismiss()
            runNet {
                val lo = store.loadLocalOnly().value
                val answered = prefs.pushAnswered().toMutableSet()
                RomSyncPlan.applyFirstPush(a, ans, lo, answered)
                store.saveLocalOnly(lo)
                prefs.setPushAnswered(answered)
                ui { askFirstPush(asks, i + 1) }
            }
        }
        d.addButton("NOT NOW") { answer(RomSyncPlan.FirstPushAnswer.NOT_NOW) }
        d.addButton("UPLOAD THEM") { answer(RomSyncPlan.FirstPushAnswer.UPLOAD) }
        d.addButton("KEEP THEM ON THIS DEVICE ONLY") { answer(RomSyncPlan.FirstPushAnswer.KEEP_LOCAL) }
        d.show()
    }

    // ------------------------------------------------------------------------------------------ requests (RomRequestHost)

    /** One processor for the app's lifetime (it remembers the request file's ETag). */
    @Synchronized fun processor(): RomRequestProcessor? {
        processorObj?.let { return it }
        val api = RomRuntime.api(ctx) ?: return null
        val p = RomRequestProcessor(api, cloudPrefs.deviceName, RomRuntime.tracker(ctx), this) { RomRuntime.waitReason(ctx) }
        processorObj = p
        return p
    }

    /** Reads this device's request queue and starts what is new (40-app.md 7). */
    fun refreshRequests() {
        val p = processor() ?: return
        val report = p.refresh()
        if (report.started > 0) startTransfers(false)
        p.clearFinished()
    }

    /** Shows the first request that waits for Do It or Dismiss, when slot is in front and no game runs. */
    fun askPendingRequest() {
        if (!alive() || isPlaying()) return
        val p = processor() ?: return
        val e = p.pendingConfirmations().firstOrNull() ?: return
        val d = SlotModalDialog(activity, "REQUEST FROM ANOTHER MACHINE", e.summary, messageLines = 4)
        d.addButton("DO IT") { d.dismiss(); runNet { p.confirm(e.id); startTransfers(false) } }
        d.addButton("DISMISS") { d.dismiss(); runNet { p.dismiss(e.id) } }
        d.show()
    }

    private fun cachedData(): RomIndexData? = try { store.loadServerIndex().value?.data() } catch (e: Exception) { null }

    override fun units(): List<RomUnit> = cachedData()?.units ?: emptyList()

    override fun getUnits(unitIds: Set<String>, requestId: String, dryRun: Boolean): RomHostResult {
        try {
            val (cache, ok) = recentListing()
            if (cache == null) return RomHostResult(0, 0, "the server list is not available")
            val p = plan(RomRun.SYNC, null, unitIds, cache, ok)
            val acts = p.plan.actions.filter { it.op == RomOp.GET || it.op == RomOp.UPDATE }
            if (dryRun) return RomHostResult(acts.size, acts.sumOf { it.size })
            val n = enqueue(p, requestId) { it.op == RomOp.GET || it.op == RomOp.UPDATE }
            return RomHostResult(n, acts.sumOf { it.size })
        } catch (e: Exception) {
            Log.w(TAG, "request get failed: " + e.javaClass.simpleName)
            return RomHostResult(0, 0, "could not plan on this device")
        }
    }

    override fun bulk(op: String, system: String?, requestId: String, dryRun: Boolean): RomHostResult {
        try {
            if (system != null && prefs.mode(system) == RomMode.OFF) {
                return RomHostResult(0, 0, "ROM Sync is off for " + system.uppercase(Locale.ROOT) +
                    " on this device. Turn it on in Settings > Library > ROM Sync.")
            }
            val (cache, ok) = recentListing()
            if (cache == null) return RomHostResult(0, 0, "the server list is not available")
            val p = plan(RomRun.SYNC, system?.let { listOf(it) }, null, cache, ok)
            val keep: (RomAction) -> Boolean = if (op == "missing") {
                { a -> a.op == RomOp.GET && p.plan.classOf(a.path) == RomClass.MISSING }
            } else {
                { a -> a.op == RomOp.GET || a.op == RomOp.UPDATE || a.op == RomOp.PUSH }
            }
            val acts = p.plan.actions.filter(keep)
            if (dryRun) return RomHostResult(acts.size, acts.sumOf { it.size })
            val n = enqueue(p, requestId, keep)
            return RomHostResult(n, acts.sumOf { it.size })
        } catch (e: Exception) {
            Log.w(TAG, "request bulk failed: " + e.javaClass.simpleName)
            return RomHostResult(0, 0, "could not plan on this device")
        }
    }

    // ------------------------------------------------------------------------------------------ data for the page

    /** The ROM Sync page's data. Scans the ROM folders: call it off the UI thread. */
    fun pageData(): RomPageData {
        val cache = try { store.loadServerIndex().value } catch (e: Exception) { null }
        val data = try { cache?.data() } catch (e: Exception) { null }
        val folders = try { RomLocal.folders(ctx, romRoots()) } catch (e: Exception) { emptyMap<String, RomSystemFolder>() }
        val serverDirs = data?.files?.map { it.path.substringBefore('/').lowercase(Locale.ROOT) }?.toSet() ?: emptySet<String>()
        val removed = store.loadRemoved().value
        val localOnly = store.loadLocalOnly().value
        val state = store.loadIndex(cloudPrefs.url).value
        val dirs = java.util.TreeSet<String>()
        dirs.addAll(folders.keys)
        dirs.addAll(serverDirs)
        val serverKeys = HashSet<String>()
        data?.files?.forEach { serverKeys.add(romKey(it.path)) }
        val rows = ArrayList<RomSystemRow>()
        for (d in dirs) {
            val known = d in ROM_SLOT_SYSTEMS
            val units = data?.units?.count { it.system.equals(d, true) } ?: 0
            var here = 0
            var newHere = 0
            val f = folders[d]
            if (f != null) {
                try {
                    val local = RomLocal.scan(ctx, f)
                    here = RomUnits.group(local.map { it.path }, emptyMap()).size
                    val fresh = local.filter { romKey(it.path) !in serverKeys && state.get(it.path)?.base == null && !localOnly.has(it.path) }
                    newHere = RomUnits.group(fresh.map { it.path }, emptyMap()).size
                } catch (e: Exception) {
                    Log.w(TAG, "scan failed for $d")
                }
            }
            rows.add(RomSystemRow(d, prefs.mode(d), units, here, newHere, known))
        }
        val line = if (cache == null) "No server list yet. Tap Check Now." else "Server list from " + cache.fetched.substringBefore('T')
        return RomPageData(rows, removed.paths.size, localOnly.paths.size, processor()?.pendingConfirmations() ?: emptyList(), line)
    }

    private companion object {
        const val TAG = "RomUi"
    }
}
