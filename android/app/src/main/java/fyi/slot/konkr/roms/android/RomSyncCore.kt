package fyi.slot.konkr.roms.android

import android.content.Context
import android.content.SharedPreferences
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.IgnoreRules
import fyi.slot.konkr.roms.IgnoreSet
import fyi.slot.konkr.roms.ROM_SLOT_SYSTEMS
import fyi.slot.konkr.roms.RomAction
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
import fyi.slot.konkr.roms.RomPartSweep
import fyi.slot.konkr.roms.RomPlan
import fyi.slot.konkr.roms.RomPlanInput
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.roms.RomRequestHost
import fyi.slot.konkr.roms.RomRequestProcessor
import fyi.slot.konkr.roms.RomRootStatus
import fyi.slot.konkr.roms.RomRun
import fyi.slot.konkr.roms.RomServerFile
import fyi.slot.konkr.roms.RomServerIndexCache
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
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavFetched
import fyi.slot.konkr.saves.cloud.DavIndexQuery
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.android.SharedPrefsStore
import java.util.Locale

/** What the ROM Sync page shows (read on a background thread). */
internal class RomPageData(
    val rows: List<RomSystemRow>,
    val removedCount: Int,
    val localOnlyCount: Int,
    val pending: List<fyi.slot.konkr.roms.RomReqEntry>,
    val serverLine: String,
)

/** A plan with what it was built from: where each system lives and which local file each path is. */
internal class RomPlanned(
    val plan: RomPlan,
    val input: RomPlanInput,
    val folders: Map<String, RomSystemFolder>,
    val server: RomIndexData?,
)

/** What an automatic pass did, for the UI to report ([RomUi]); the background never shows anything. */
internal class RomPassResult(
    val queued: Int,
    /** False when the server could not be reached and nothing was cached. */
    val reachable: Boolean,
    /** False when the plan used a stored listing (the refresh failed). */
    val listingOk: Boolean,
    val askFirstPush: List<RomFirstPush>,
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

    @Volatile var stats: Map<String, RomSystemStatus> = emptyMap()
        private set

    private var processorObj: RomRequestProcessor? = null
    @Volatile private var lastSweepMs = 0L

    /** Shown by the UI when a conflict copy could not be moved aside (null in the background: logged only). */
    @Volatile var onMessage: ((String) -> Unit)? = null

    /** The Cloud Saves account, read fresh each time (the page may have just changed it). */
    val cloudPrefs: CloudPrefs get() = RomRuntime.cloudPrefs(ctx)

    /** True when a Cloud Saves server is set up (ROM Sync has no server of its own). */
    fun configured(): Boolean {
        val p = cloudPrefs
        return p.url.isNotBlank() && p.user.isNotBlank()
    }

    private fun message(text: String) {
        val m = onMessage
        if (m != null) try { m(text) } catch (e: Exception) { Log.w(TAG, "message not shown") } else Log.w(TAG, text)
    }

    private fun nowIso(): String = RomTime.iso(System.currentTimeMillis())

    fun ignoreSet(): IgnoreSet = IgnoreRules.layered(serverRules(), prefs.deviceRules)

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
    fun listing(): Pair<RomServerIndexCache?, Boolean> {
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
        if (stored != null && !fyi.slot.konkr.roms.RomCleanUp.isStale(stored.fetched, System.currentTimeMillis() - (24L * 3600_000L - 5L * 60_000L))) {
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
    fun plan(run: RomRun, systems: List<String>?, unitIds: Set<String>?, cache: RomServerIndexCache?, listingOk: Boolean): RomPlanned = synchronized(lock) {
        val data = try { cache?.data() } catch (e: Exception) { null }
        val folders = RomLocal.folders(ctx, RomRuntime.romRoots(ctx))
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
            // The server is still hashing its files: whether a file is new is not known yet (the plan defers it too).
            if (data != null && !data.complete) newHere = 0
            rows.add(RomSystemRow(d, prefs.mode(d), units, here, newHere, known))
        }
        val line = if (cache == null) "No server list yet. Tap Check Now."
            else "Server list from " + cache.fetched.substringBefore('T') + (if (data != null && !data.complete) " (server is still checking its files; new-here counts wait)" else "")
        return RomPageData(rows, removed.paths.size, localOnly.paths.size, processor()?.pendingConfirmations() ?: emptyList(), line)
    }

    private companion object {
        const val TAG = "RomSyncCore"
    }
}
