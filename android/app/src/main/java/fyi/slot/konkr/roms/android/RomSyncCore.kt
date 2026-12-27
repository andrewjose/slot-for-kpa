package fyi.slot.konkr.roms.android

import android.content.Context
import android.content.SharedPreferences
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.IgnoreRules
import fyi.slot.konkr.roms.IgnoreSet
import fyi.slot.konkr.roms.RomAction
import fyi.slot.konkr.roms.RomCancelFlags
import fyi.slot.konkr.roms.RomPcList
import fyi.slot.konkr.roms.RomPcRefresh
import fyi.slot.konkr.roms.RomPcRules
import fyi.slot.konkr.roms.RomQState
import fyi.slot.konkr.roms.skipped
import fyi.slot.konkr.roms.RomFailCause
import fyi.slot.konkr.roms.RomPassResult
import fyi.slot.konkr.roms.RomSystems
import fyi.slot.konkr.roms.RomTransferEngine
import fyi.slot.konkr.roms.RomTransferGate
import fyi.slot.konkr.roms.RomClass
import fyi.slot.konkr.roms.RomFirstPush
import fyi.slot.konkr.roms.RomHash
import fyi.slot.konkr.roms.RomHostResult
import fyi.slot.konkr.roms.RomIndexData
import fyi.slot.konkr.roms.RomJson
import fyi.slot.konkr.roms.RomLocalFile
import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.roms.RomNeedsYou
import fyi.slot.konkr.roms.RomOp
import fyi.slot.konkr.roms.RomPartSweep
import fyi.slot.konkr.roms.RomPlan
import fyi.slot.konkr.roms.RomPlanInput
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.roms.RomReportResult
import fyi.slot.konkr.roms.RomRefreshReport
import fyi.slot.konkr.roms.RomRequestHost
import fyi.slot.konkr.roms.RomRequestProcessor
import fyi.slot.konkr.roms.RomRootStatus
import fyi.slot.konkr.roms.RomRun
import fyi.slot.konkr.roms.RomServerFile
import fyi.slot.konkr.roms.RomServerIndexCache
import fyi.slot.konkr.roms.serverShelfDirs
import fyi.slot.konkr.roms.RomSetStore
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
import fyi.slot.konkr.roms.romApplyHashNote
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.WebDavApi
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavFetched
import fyi.slot.konkr.saves.cloud.DavIndexQuery
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.android.SharedPrefsStore
import fyi.slot.konkr.sync.SyncActivity
import fyi.slot.konkr.sync.SyncWork
import java.io.File
import java.util.Locale

/** What the ROM Sync page shows (read on a background thread). */
internal class RomPageData(
    val rows: List<RomSystemRow>,
    val removedCount: Int,
    val localOnlyCount: Int,
    val pending: List<fyi.slot.konkr.roms.RomReqEntry>,
    val serverLine: String,
    val folderNotes: List<String> = emptyList(),
    val needsYou: List<RomNeedsYou> = emptyList(),
)

/** A plan with what it was built from: where each system lives and which local file each path is. */
internal class RomPlanned(
    val plan: RomPlan,
    val input: RomPlanInput,
    val folders: Map<String, RomSystemFolder>,
    val server: RomIndexData?,
    val device: RomDeviceFolders,
    /** When the local scan behind [input] began. */
    val started: String = "",
)

/** `getStringSet` / `putStringSet` of a SharedPreferences file (the Server Library reads `push_answered` as a set). */
private class PrefsSetStore(private val p: SharedPreferences) : RomSetStore {
    override fun getSet(key: String): Set<String> = HashSet(p.getStringSet(key, emptySet()) ?: emptySet())
    override fun putSet(key: String, value: Set<String>) { p.edit().putStringSet(key, HashSet(value)).apply() }
}

/**
 * ROM Sync's planning side without any UI (FIX-KOTLIN E): listing, scan, plan, enqueue, the request host and the
 * page data. It holds only the APPLICATION context, so [RomSyncJobService] and [RomTransferService] can build it in a
 * cold process (no Activity, nothing leaked) through [RomRuntime.core]; [RomUi] uses the same instance and adds the
 * dialogs. Every step that changes the plan state runs under one lock, so a background pass and a pass from the page
 * never interleave. Never logs credentials.
 *
 * CI-unverified: this Android class is not compiled or run locally (type-checked against hand-written stubs only).
 */
internal class RomSyncCore(context: Context) : RomRequestHost {
    private val ctx: Context = context.applicationContext

    private val rawPrefs = ctx.getSharedPreferences(RomRuntime.PREFS_FILE, Context.MODE_PRIVATE)
    val prefs = RomSyncPrefs(SharedPrefsStore(rawPrefs), PrefsSetStore(rawPrefs))
    val store = RomSyncStore(RomRuntime.stateDir(ctx))

    private val lock = Any()

    /** This device's list on the PC, its last good copy. */
    private val pcRules = RomPcRules(File(RomRuntime.stateDir(ctx), "pc-rules.json"))

    fun pcList(): RomPcList? = pcRules.load()

    fun pcRulesText(): String = pcList()?.text.orEmpty()

    /** Reads the list again (off the UI thread); a failure keeps the copy. */
    fun refreshPcRules(api: WebDavApi): RomPcRefresh = pcRules.refresh(api, cloudPrefs.deviceName)

    /**
     * Takes what the rules now skip out of the queue, and stops it if it is running. Nothing is deleted: part files,
     * games on the device and games on the PC stay. Returns how many items left.
     */
    fun dropIgnoredFromQueue(): Int = try {
        val set = ignoreSet()
        val ignored: (String) -> Boolean = { set.check(it, false).ignored }
        val queue = RomRuntime.queue(ctx)
        for (i in queue.snapshot()) if (i.state == RomQState.RUNNING && ignored(i.path)) RomCancelFlags.request(i.id)
        val gone = queue.dropIgnored(ignored)
        RomRuntime.tracker(ctx).skipped(gone)
        gone.size
    } catch (e: Exception) {
        Log.w(TAG, "queue not checked against the rules: " + e.javaClass.simpleName)
        0
    }

    @Volatile var stats: Map<String, RomSystemStatus> = emptyMap()
        private set

    private var processorObj: RomRequestProcessor? = null
    /** The account and the device name [processorObj] was made for. */
    private var processorFor: List<String> = emptyList()

    /** A debug report went out: RomUi says so when slot is in front. Any thread. */
    @Volatile var reportSent: (() -> Unit)? = null
    @Volatile private var lastSweepMs = 0L

    /** The Cloud Saves account, read fresh each time (the page may have just changed it). */
    val cloudPrefs: CloudPrefs get() = RomRuntime.cloudPrefs(ctx)

    /**
     * True when a Cloud Saves server is set up AND Cloud Saves is not Off (ROM Sync has no server of its own; Off means
     * the app does not talk to the server at all, test4 7g).
     */
    fun configured(): Boolean {
        val p = cloudPrefs
        return p.configured && p.url.isNotBlank() && p.user.isNotBlank()
    }

    private fun nowIso(): String = RomTime.iso(System.currentTimeMillis())

    fun ignoreSet(): IgnoreSet = IgnoreRules.deviceLayered(serverRules(), prefs.deviceRules, pcRulesText())

    fun serverRules(): String = try {
        store.loadServerIndex().value?.data()?.serverRules.orEmpty()
    } catch (e: Exception) {
        ""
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
    fun fetchListing(): RomServerIndexCache? = fetch().first

    /** [fetchListing] with the failure behind a null (null failure: an unusable answer). */
    private fun fetch(): Pair<RomServerIndexCache?, DavFailure?> {
        val api = RomRuntime.api(ctx) ?: return Pair(null, null)
        return asCheck { fetchFrom(api) }
    }

    private fun fetchFrom(api: WebDavApi): Pair<RomServerIndexCache?, DavFailure?> {
        val prior = try { store.loadServerIndex().value } catch (e: Exception) { null }
        val r = api.index(DavIndexQuery(includeIgnored = true, units = true), prior?.etag)
        if (r !is DavOk) {
            if (r is DavFailure) Log.w(TAG, "listing failed: " + r.javaClass.simpleName + " " + r.status)
            return Pair(null, r as? DavFailure)
        }
        // Every listing brings this device's list along. Never read and unreadable now: not a usable check, so
        // nothing the list might skip starts downloading.
        val pc = refreshPcRules(api)
        if (!pc.known) return Pair(null, pc.failure)
        return Pair(when (val v = r.value) {
            is DavFetched.NotModified -> prior?.let { RomServerIndexCache(it.etag, nowIso(), it.body) }
            is DavFetched.Changed -> parseCache(v.bytes, v.etag)
        }, null)
    }

    /**
     * [block] is a pass or a listing: the status icon shows CHECKING ([RomRuntime.checking]) and the ROM Sync page's
     * NOW row and the notification say "Checking ROMs" (T6). Both end however [block] ends. They nest.
     */
    private inline fun <T> asCheck(block: () -> T): T {
        RomRuntime.checking.incrementAndGet()
        val token = SyncActivity.begin(SyncWork.RomCheck)
        try {
            return block()
        } finally {
            token.end()
            RomRuntime.checking.decrementAndGet()
        }
    }

    private class Listing(val cache: RomServerIndexCache?, val fresh: Boolean, val cause: RomFailCause?)

    private fun check(): Listing {
        val (fresh, failure) = fetch()
        if (fresh != null) {
            try { store.saveServerIndex(fresh) } catch (e: Exception) { Log.w(TAG, "cannot store the listing") }
            prefs.noteCheck(null, System.currentTimeMillis())
            return Listing(fresh, true, null)
        }
        val cause = RomFailCause.of(failure, cloudPrefs.url, RomRuntime.networks(ctx))
        prefs.noteCheck(cause, System.currentTimeMillis())
        val old = try { store.loadServerIndex().value } catch (e: Exception) { null }
        return Listing(old, false, cause)
    }

    /** The listing to plan with: a fresh one (stored), else the stored copy marked not ok. Pair(cache, ok). */
    fun listing(): Pair<RomServerIndexCache?, Boolean> = check().let { Pair(it.cache, it.fresh) }

    /** A stored listing fetched less than five minutes ago, else a fresh one. */
    private fun recentListing(): Pair<RomServerIndexCache?, Boolean> {
        val stored = try { store.loadServerIndex().value } catch (e: Exception) { null }
        if (stored != null && fyi.slot.konkr.roms.RomCleanUp.isRecent(stored.fetched, System.currentTimeMillis())) {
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

    private fun readHash(f: RomLocalFile): String? = try {
        val t = RomTargets.parse(f.ref)
        RomRuntime.files(ctx).sinkFor(f.ref).openRead(t.name)?.use { RomHash.contentHash(it) }
    } catch (e: Exception) {
        null
    }

    /** The planner's hash: a file the index has no base for (ELSEWHERE ones) is read once, then cached. */
    fun planHash(f: RomLocalFile, state: fyi.slot.konkr.roms.RomSyncIndex): String? =
        if (state.get(f.path)?.base != null) readHash(f) else RomRuntime.hashes(ctx).of(f) { readHash(f) }

    /** The device folders for the listing [data]; [fresh]: it is fresh (with a complete one, main folders are chosen). */
    fun deviceFolders(data: RomIndexData?, fresh: Boolean): RomDeviceFolders = RomLocal.folders(
        ctx, RomRuntime.romRoots(ctx), serverShelfDirs(data?.files ?: emptyList()), fresh && data?.complete == true, prefs)

    /**
     * Builds the planner input and runs the plan. [systems] null: every system (modes decide); [unitIds] set: an
     * explicit get of those units (works in every mode).
     */
    fun plan(run: RomRun, systems: List<String>?, unitIds: Set<String>?, cache: RomServerIndexCache?, listingOk: Boolean): RomPlanned = synchronized(lock) {
        val started = nowIso()
        val data = try { cache?.data() } catch (e: Exception) { null }
        val device = deviceFolders(data, listingOk)
        val folders = device.folders
        val serverDirs = serverShelfDirs(data?.files ?: emptyList())
        val all = LinkedHashSet<String>()
        all.addAll(folders.keys)
        all.addAll(serverDirs)
        val explicit = unitIds != null
        val asked: List<String> = if (unitIds != null && data != null) {
            data.units.filter { it.id in unitIds }.map { it.system.lowercase(Locale.ROOT) }.distinct()
        } else {
            systems?.map { it.lowercase(Locale.ROOT) } ?: all.toList()
        }
        // A shelf whose folder can't be read is not planned at all. A pass also leaves out systems with no folder:
        // there is nowhere to put their downloads. An explicit get keeps them (nothing is queued for them).
        val wanted = asked.filter { RomSystems.platformOf(it) !in device.unreadable && (explicit || it in folders) }
        val modes = HashMap<String, RomMode>()
        for (d in all + asked) modes[d] = prefs.mode(d)
        val got = device.gather(ctx, wanted) { explicit || modes[it] != RomMode.OFF }
        val local = got.local
        var free = -1L
        for (d in wanted) {
            val f = folders[d] ?: continue
            if (!explicit && modes[d] == RomMode.OFF) continue
            val fb = try { RomRuntime.files(ctx).sinkFor(f.target("x")).freeBytes() } catch (e: Exception) { -1L }
            if (fb >= 0 && (free < 0 || fb < free)) free = fb
        }
        val state = store.loadIndex(cloudPrefs.url).value
        val input = RomPlanInput(
            run = run,
            systems = wanted,
            index = data,
            listingOk = listingOk,
            local = local,
            localSheets = sheetTexts(local),
            state = state,
            removedHere = store.loadRemoved().value,
            localOnly = store.loadLocalOnly().value,
            pushAnswered = prefs.pushAnswered(),
            ignore = IgnoreRules.deviceLayered(data?.serverRules ?: "", prefs.deviceRules, pcRulesText()),
            modes = modes,
            rootStatus = got.rootStatus,
            device = cloudPrefs.deviceName,
            freeBytes = free,
            localHash = { f -> planHash(f, state) },
            listingFetched = cache?.fetched,
            siblings = got.siblings,
            deviceDirs = device.deviceDirs,
        )
        val plan = if (unitIds != null) RomSyncPlan.planGet(input, unitIds) else RomSyncPlan.plan(input)
        RomRuntime.hashes(ctx).save()
        applyPlanState(plan, input)
        updateStats(asked, input, plan, data)
        RomPlanned(plan, input, folders, data, device, started)
    }

    /**
     * Records what the plan learned: bases of identical files, cached hashes, files found removed. Each change is
     * applied to the current state file under the store's lock (test4, 7a), never by saving the plan's own copy,
     * which may be minutes old by now (a transfer may have recorded entries meanwhile).
     */
    private fun applyPlanState(plan: RomPlan, input: RomPlanInput) {
        try {
            val localByKey = HashMap<String, RomLocalFile>()
            for (f in input.local) localByKey[romKey(f.path)] = f
            if (plan.newBases.isNotEmpty() || plan.newEtags.isNotEmpty() || plan.hashNotes.isNotEmpty()) {
                store.editIndex(cloudPrefs.url) { idx ->
                    var changed = RomSyncPlan.applyMatches(idx, plan, { localByKey[romKey(it)] })
                    for (n in plan.hashNotes) {
                        val cur = idx.get(n.path) ?: continue
                        if (cur.base == null) continue
                        val next = romApplyHashNote(cur, n, localByKey[romKey(n.path)]?.ref)
                        if (next != cur) { idx.put(next); changed = true }
                    }
                    changed
                }
            }
            if (plan.newlyRemoved.isNotEmpty()) {
                val stamp = nowIso()
                store.editRemoved { removed ->
                    for (e in plan.newlyRemoved) removed.record(e.copy(removed = stamp))
                    true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "plan state not saved: " + e.javaClass.simpleName)
        }
    }

    private fun updateStats(systems: List<String>, input: RomPlanInput, plan: RomPlan, data: RomIndexData?) {
        try {
            val out = LinkedHashMap<String, RomSystemStatus>()
            for (d in systems) {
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
     * Turns a plan into queue items (40-app.md 6.3). Nothing here renames a file: a plan made here is not confirmed by
     * the person, so a game that differs is NEEDS_YOU ([RomPlanInput.confirmConflicts]) and only the Server Library's
     * dialogs keep both. Returns the number of items queued. [own]: the player asked for these ([RomRuntime.own]).
     */
    fun enqueue(p: RomPlanned, requestId: String?, own: Boolean = false, filter: (RomAction) -> Boolean = { true }): Int = synchronized(lock) {
        val plan = p.plan
        val queue = RomRuntime.queue(ctx)
        val serverFiles = HashMap<String, RomServerFile>()
        p.server?.files?.forEach { serverFiles[romKey(it.path)] = it }
        val localByKey = HashMap<String, RomLocalFile>()
        for (f in p.input.local) localByKey[romKey(f.path)] = f
        var n = 0
        val added = nowIso()
        for (a in plan.actions) {
            if (!filter(a)) continue
            val folder = p.folders[a.path.substringBefore('/').lowercase(Locale.ROOT)]
            if (a.op == RomOp.GET || a.op == RomOp.UPDATE) {
                if (folder == null || !RomSyncPlan.safePath(a.path)) continue
                if (!folder.keeps(a.path.substringAfter('/'))) continue
                val s = serverFiles[romKey(a.path)]
                if (own) RomRuntime.own.add(if (a.op == RomOp.GET) "get" else "update", a.path)
                if (queue.addFor(RomQueueItem("", if (a.op == RomOp.GET) "get" else "update", a.path, a.unit, a.size,
                        s?.etag, s?.hash, folder.target(a.path.substringAfter('/')), added = added), requestId, p.started)) n++
            } else if (a.op == RomOp.PUSH) {
                val target = localByKey[romKey(a.path)]?.ref ?: continue
                if (own) RomRuntime.own.add("push", a.path)
                if (queue.addFor(RomQueueItem("", "push", a.path, null, a.size, null, null, target, added = added), requestId)) n++
            }
        }
        n
    }

    /** Starts the transfer service for what was queued (from an Activity or the service itself; see [RomSyncJobService] for jobs). */
    fun startTransfers() {
        try {
            if (RomRuntime.queue(ctx).pending() > 0) RomTransferService.start(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "cannot start the transfer service: " + e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------------------------------ passes

    /**
     * The automatic pass (40-app.md 6.1): fetch the listing, plan every non-off system, enqueue, sweep old part
     * files. [start]: start the transfer service afterwards (false when the caller runs the queue itself). With a
     * fresh list, files that failed on the network go back to the queue (T4).
     */
    fun pass(manual: Boolean, start: Boolean): RomPassResult {
        if (!configured()) return RomPassResult(0, false, false)
        return asCheck {
            resumeSpacePaused()
            val listed = check()
            val cache = listed.cache ?: return RomPassResult(0, false, false, cause = listed.cause)
            val queue = RomRuntime.queue(ctx)
            dropIgnoredFromQueue()
            if (listed.fresh) queue.requeueNetworkFailures()
            val p = plan(RomRun.AUTO, null, null, cache, listed.fresh)
            val n = enqueue(p, null, own = manual)
            if (listed.fresh && p.server?.complete == true) {
                val settled = p.plan.classes.filter { it.cls == RomClass.SAME || it.cls == RomClass.SAME_UNVERIFIED }.map { it.path } +
                    p.plan.needsYou.map { it.path }
                if (queue.dropSettled(settled) > 0 && queue.snapshot().none { it.state == RomQState.FAILED && it.error != "Cancelled" }) {
                    RomRuntime.live.update { it.copy(failedSinceOpened = false) }
                }
            }
            // only a fresh list is a check (V11): after an old one the next trigger tries again
            if (listed.fresh) prefs.lastCheckMs = System.currentTimeMillis()
            // an old or incomplete list says nothing about differences: what was found before stays listed
            if (listed.fresh && p.server?.complete == true) prefs.needsYou = p.plan.needsYou + prefs.needsYou.filter {
                prefs.mode(it.path.substringBefore('/')) == RomMode.OFF
            }
            sweepParts(p.folders.values)
            if (start) startTransfers()
            result(n, p, listed)
        }
    }

    private fun result(queued: Int, p: RomPlanned, listed: Listing): RomPassResult {
        val data = p.server
        // a system this device skips as a whole (PS2 on a small handheld) is not nagged about
        val set = ignoreSet()
        val kept = data?.files.orEmpty().filter { !set.check(it.path, false).ignored }
        val serverDirs = serverShelfDirs(kept).filter { RomSystems.platformOf(it) != null }.sorted()
        val unreadable = serverDirs.filter {
            prefs.mode(it) != RomMode.OFF &&
                (RomSystems.platformOf(it) in p.device.unreadable || p.input.rootStatus[it]?.readable == false)
        }
        val noFolder = serverDirs.filter { prefs.mode(it) == RomMode.AUTO && it !in p.folders && it !in unreadable &&
            RomSystems.platformOf(it) !in p.device.unreadable }
        val first = p.plan.deferredDownloads.firstOrNull()
        return RomPassResult(
            queued = queued,
            reachable = true,
            listingOk = listed.fresh,
            // 3d: a system answered "Not now" is left alone here. Sync This System plans on its own and still asks.
            askFirstPush = prefs.dueAsks(p.plan.askFirstPush, System.currentTimeMillis()),
            cause = listed.cause,
            noFolder = noFolder,
            unreadable = unreadable,
            blocked = p.plan.blocked,
            neededBytes = if (first == null) 0L else first.size + RomSyncPlan.SPACE_MARGIN,
            freeBytes = if (p.plan.freeBytes < 0) -1L else p.plan.freeBytes - p.plan.neededBytes,
            anyFolder = RomRuntime.romRoots(ctx).isNotEmpty(),
            needsYou = p.plan.needsYou.size,
            allOff = serverDirs.isNotEmpty() && serverDirs.all { prefs.mode(it) == RomMode.OFF },
        )
    }

    /** T4: items paused for lack of space continue once they fit. */
    fun resumeSpacePaused(): Int = try {
        RomRuntime.queue(ctx).resumeSpacePaused(RomTransferEngine.SPACE_MARGIN) { i ->
            try { RomRuntime.files(ctx).sinkFor(i.target).freeBytes() } catch (e: Exception) { -1L }
        }
    } catch (e: Exception) {
        0
    }

    /** At most once a day: removes part files older than 7 days that no queued item will resume (I). */
    private fun sweepParts(folders: Collection<RomSystemFolder>) {
        val now = System.currentTimeMillis()
        if (now - lastSweepMs < 24L * 3600_000L) return
        lastSweepMs = now
        try {
            val keep = RomPartSweep.keepOf(RomRuntime.queue(ctx).snapshot())
            var n = 0
            for (f in folders) n += RomLocal.sweepParts(ctx, f, now, keep)
            if (n > 0) Log.i(TAG, "removed $n old part file(s)")
        } catch (e: Exception) {
            Log.w(TAG, "part sweep skipped: " + e.javaClass.simpleName)
        }
    }

    /** Applies a first-push answer (30-operations.md 7.3) to local-only and the prefs. */
    fun answerFirstPush(a: RomFirstPush, ans: RomSyncPlan.FirstPushAnswer) = synchronized(lock) {
        val answered = prefs.pushAnswered().toMutableSet()
        store.editLocalOnly { lo ->
            RomSyncPlan.applyFirstPush(a, ans, lo, answered)
            ans == RomSyncPlan.FirstPushAnswer.KEEP_LOCAL
        }
        prefs.setPushAnswered(answered)
        if (ans == RomSyncPlan.FirstPushAnswer.NOT_NOW) prefs.snoozePush(a, System.currentTimeMillis())
    }

    // ------------------------------------------------------------------------------------------ requests (RomRequestHost)

    /**
     * One processor (it remembers the request file's ETag) for as long as the account and the device name stay the
     * same: a request read from one server must not send a debug report to another.
     */
    @Synchronized fun processor(): RomRequestProcessor? {
        val c = cloudPrefs
        val now = listOf(c.url, c.user, c.password, c.deviceName)
        processorObj?.let { if (processorFor == now) return it }
        val api = RomRuntime.api(ctx) ?: return null
        val p = RomRequestProcessor(api, c.deviceName, RomRuntime.tracker(ctx), this) { RomRuntime.waitReason(ctx) }
        processorObj = p
        processorFor = now
        return p
    }

    /**
     * Reads this device's request queue and starts what is new (40-app.md 7). [start]: start the service for it.
     * False: the queue could not be read, or a debug report could not be sent yet.
     */
    fun refreshRequests(start: Boolean = true): Boolean {
        val report = refreshRequestsReport(start)
        return report.error == null && !report.reportWaits
    }

    /** [refreshRequests] with what it found (Sync Now words its line from it). */
    fun refreshRequestsReport(start: Boolean): RomRefreshReport {
        val nothing = RomRefreshReport(0, 0, null)
        if (!configured()) return nothing // Cloud Saves Off: no request check either (test4, 7g)
        val p = processor() ?: return nothing
        val report = p.refresh()
        if (report.started > 0 && start) startTransfers()
        p.clearFinished()
        return report
    }

    override fun queueItems(): List<RomQueueItem> = RomRuntime.queue(ctx).snapshot()

    /** Off, or while a game runs, nothing is collected and nothing is sent. */
    override fun report(requestId: String, logs: Boolean): RomReportResult {
        if (!prefs.remoteReport || !configured()) return RomReportResult.OFF
        if (RomTransferGate.playing) return RomReportResult.retry("a game is running")
        val r = try {
            RemoteReportSender(ctx, this).send(requestId, logs)
        } catch (e: Exception) {
            Log.w(TAG, "debug report failed: " + e.javaClass.simpleName)
            return RomReportResult.failed("it could not be made on this device")
        }
        Log.i(TAG, "debug report: " + r.kind.name.lowercase(Locale.ROOT) + (if (r.error.isEmpty()) "" else ", " + r.error))
        if (r.kind == RomReportResult.Kind.SENT) {
            try { reportSent?.invoke() } catch (e: Exception) { Log.w(TAG, "debug report sent, not said: " + e.javaClass.simpleName) }
        }
        return r
    }

    /** The least free space of the ROM folders, or -1. */
    fun freeBytes(data: RomIndexData?): Long = try {
        deviceFolders(data, false).folders.values
            .map { f -> try { RomRuntime.files(ctx).sinkFor(f.target("x")).freeBytes() } catch (e: Exception) { -1L } }
            .filter { it >= 0L }.minOrNull() ?: -1L
    } catch (e: Exception) {
        -1L
    }

    fun cachedData(): RomIndexData? = try { store.loadServerIndex().value?.data() } catch (e: Exception) { null }

    override fun units(): List<RomUnit> = cachedData()?.units ?: emptyList()

    override fun getUnits(unitIds: Set<String>, requestId: String, dryRun: Boolean): RomHostResult {
        try {
            val (cache, ok) = recentListing()
            if (cache == null) return RomHostResult(0, 0, "the server list is not available")
            val p = plan(RomRun.SYNC, null, unitIds, cache, ok)
            if (cache.data().units.any { it.id in unitIds && RomSystems.platformOf(it.system) in p.device.unreadable }) {
                return RomHostResult(0, 0, "the ROM folder can't be read on this device")
            }
            val acts = p.plan.actions.filter { it.op == RomOp.GET || it.op == RomOp.UPDATE }
            val left = p.plan.needsYou
            if (acts.isEmpty() && left.isNotEmpty()) {
                if (!dryRun) prefs.addNeedsYou(left)
                return RomHostResult(0, 0, DIFFERS)
            }
            if (dryRun) return RomHostResult(acts.size, acts.sumOf { it.size })
            prefs.addNeedsYou(left)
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
                    " on this device. Turn it on in Library > ROM Sync > Sync Settings.")
            }
            val (cache, ok) = recentListing()
            if (cache == null) return RomHostResult(0, 0, "the server list is not available")
            val p = plan(RomRun.SYNC, system?.let { listOf(it) }, null, cache, ok)
            if (system != null && RomSystems.platformOf(system) in p.device.unreadable) {
                return RomHostResult(0, 0, "the ROM folder can't be read on this device")
            }
            val keep: (RomAction) -> Boolean = if (op == "missing") {
                { a -> a.op == RomOp.GET && p.plan.classOf(a.path) == RomClass.MISSING }
            } else {
                { a -> a.op == RomOp.GET || a.op == RomOp.UPDATE || a.op == RomOp.PUSH }
            }
            val dirs = p.server?.files.orEmpty().map { it.path.substringBefore('/') }.distinct()
                .filter { RomSystems.platformOf(it) != null }
            if (system == null && dirs.isNotEmpty() && dirs.all { prefs.mode(it) == RomMode.OFF }) {
                return RomHostResult(0, 0, "ROM Sync is off for every system on this device")
            }
            val acts = p.plan.actions.filter(keep)
            if (dryRun) return RomHostResult(acts.size, acts.sumOf { it.size })
            prefs.addNeedsYou(p.plan.needsYou)
            val n = enqueue(p, requestId, filter = keep)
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
        val device = try { deviceFolders(data, false) } catch (e: Exception) { null }
        val folders = device?.folders.orEmpty()
        val serverDirs = serverShelfDirs(data?.files ?: emptyList())
        val removed = store.loadRemoved().value
        val localOnly = store.loadLocalOnly().value
        val state = store.loadIndex(cloudPrefs.url).value
        val dirs = java.util.TreeSet<String>()
        dirs.addAll(folders.keys)
        dirs.addAll(serverDirs)
        val serverKeys = HashSet<String>()
        data?.files?.forEach { serverKeys.add(romKey(it.path)) }
        val rows = ArrayList<RomSystemRow>()
        val ignore = ignoreSet().session()
        for (d in dirs) {
            val known = RomSystems.platformOf(d) != null
            val units = data?.units?.count { it.system.equals(d, true) } ?: 0
            var here = 0
            var newHere = 0
            val f = folders[d]
            if (f != null) {
                try {
                    val local = RomLocal.scan(ctx, f)
                    here = RomUnits.group(local.map { it.path }, emptyMap()).size
                    val fresh = local.filter { romKey(it.path) !in serverKeys && state.get(it.path)?.base == null && !localOnly.has(it.path) &&
                        !ignore.check(it.path, false).ignored }
                    newHere = RomUnits.group(fresh.map { it.path }, emptyMap()).size
                } catch (e: Exception) {
                    Log.w(TAG, "scan failed for $d")
                }
            }
            // The server is still hashing its files: whether a file is new is not known yet (the plan defers it too).
            if (data != null && !data.complete) newHere = 0
            rows.add(RomSystemRow(d, prefs.mode(d), units, here, newHere, known))
        }
        val line = if (RomRuntime.romRoots(ctx).isEmpty()) RomUiText.NO_FOLDER_LINE
            else if (cache == null) "No server list yet. Press Sync Now."
            else "Server list from " + cache.fetched.substringBefore('T') + (if (data != null && !data.complete) " (server is still checking its files; new-here counts wait)" else "")
        return RomPageData(rows, removed.paths.size, localOnly.paths.size, processor()?.pendingConfirmations() ?: emptyList(), line,
            device?.notes.orEmpty(), prefs.needsYou)
    }

    private companion object {
        const val TAG = "RomSyncCore"
        const val DIFFERS = "different on this device; nothing was changed. Decide there: Library > ROM Sync > Sync Settings > Needs You"
    }
}
