package fyi.slot.konkr.roms.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import fyi.slot.konkr.RomFolders
import fyi.slot.konkr.saves.android.AndroidSaves
import fyi.slot.konkr.roms.RomFiles
import fyi.slot.konkr.roms.RomHashCache
import fyi.slot.konkr.roms.RomWork
import fyi.slot.konkr.roms.RomWorkState
import fyi.slot.konkr.saves.cloud.ReachNetwork
import fyi.slot.konkr.roms.RomLiveState
import fyi.slot.konkr.roms.RomQueue
import fyi.slot.konkr.roms.RomRequestTracker
import fyi.slot.konkr.roms.cancelled
import fyi.slot.konkr.roms.RomWait
import fyi.slot.konkr.roms.RomWaitPolicy
import fyi.slot.konkr.roms.RomTransferGate
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.WebDavApi
import fyi.slot.konkr.saves.cloud.WebDavClient
import fyi.slot.konkr.saves.cloud.android.SharedPrefsStore
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The one hook only the UI can serve: a batch finished, rescan the library. Planning, requests and the status numbers
 * come from [RomRuntime.core] (application context only), so the job and the service work in a cold process with no
 * Activity (FIX-KOTLIN E). [RomUi] sets this through a weak reference, so a destroyed Activity is never kept alive.
 */
internal object RomSyncHooks {
    /** A batch finished: these system folders got new files (rescan them). Called on a background thread. */
    @Volatile var batchFinished: ((Set<String>) -> Unit)? = null
}

/** Shared per-process objects of ROM Sync's transfer side. Preference keys are the ones `RomSyncPrefs` (WP-12) must use. */
internal object RomRuntime {
    const val TAG = "RomSync"

    /** SharedPreferences file `slot-roms` (40-app.md 2) and the two gates this side reads. */
    const val PREFS_FILE = "slot-roms"
    const val K_WIFI_ONLY = "wifi_only"
    const val K_CHARGING_ONLY = "charging_only"

    private var queueObj: RomQueue? = null
    private var coreObj: RomSyncCore? = null

    /** Held by whoever runs the queue (the service's worker or a job's fallback runner): never two engines at once. */
    val queueGate = AtomicBoolean(false)
    private var trackerObj: RomRequestTracker? = null
    val live = RomLiveState()

    /** Passes running now (a check of the server counts as ROM work). */
    val checking = AtomicInteger(0)

    private var hashObj: RomHashCache? = null

    @Synchronized fun hashes(ctx: Context): RomHashCache =
        hashObj ?: RomHashCache(File(stateDir(ctx), "hashes.json")).also { hashObj = it }

    /**
     * For a status icon, read only and cheap after the first call (memory; the first one reads the queue file): is ROM
     * work running, waiting or failed. NONE while no server is set up. Never throws.
     */
    fun work(ctx: Context): RomWork = try {
        val c = core(ctx)
        if (!c.configured()) RomWork(RomWorkState.NONE)
        else {
            val (open, failed) = queue(ctx).counts()
            RomWork.of(live.get(), checking.get() > 0, open, failed, c.prefs.lastFailMs != null)
        }
    } catch (e: Exception) {
        RomWork(RomWorkState.NONE)
    }

    /** Every network of the device, for [fyi.slot.konkr.saves.cloud.Reach] (all of them: slot may be outside a VPN). */
    fun networks(ctx: Context): List<ReachNetwork> = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        cm.allNetworks.mapNotNull { n ->
            cm.getNetworkCapabilities(n)?.let {
                ReachNetwork(
                    wifi = it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    cellular = it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    ethernet = it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                    vpn = it.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                )
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    @Volatile var userPaused: Boolean = false

    /** The engine of whoever runs the queue now (service worker or job fallback), or null. Set by [RomQueueRunner]. */
    @Volatile var activeEngine: fyi.slot.konkr.roms.RomTransferEngine? = null

    /**
     * Cancel the file being transferred now (test4, 7d): a shared flag the runner's engine reads between pieces, so it
     * works whether the service or a job's fallback runner holds the queue. The part file stays. Never throws.
     */
    fun cancelCurrent(ctx: Context): Boolean {
        val engine = activeEngine ?: return false
        val id = engine.currentId
        if (id != null) {
            cancelItem(ctx, id)
            return true
        }
        // 3e: waiting to retry after a network problem. Only flag it: the engine marks it Cancelled and keeps it in
        // the list (cancelItem would drop a waiting item from the queue).
        val waiting = engine.waitingId ?: return false
        fyi.slot.konkr.roms.RomCancelFlags.request(waiting)
        return true
    }

    /**
     * Cancel one queue item ([id]). Running: the shared flag stops it between pieces (its part stays). Not running
     * (queued, for example after it stepped aside for smaller files, or paused): it leaves the queue at once, so the
     * flag can never be dropped as stale when it starts again (review fix 2). Returns true when something was cancelled.
     */
    fun cancelItem(ctx: Context, id: String): Boolean {
        fyi.slot.konkr.roms.RomCancelFlags.request(id)
        val q = queue(ctx)
        val cur = q.get(id) ?: return false
        own.remove(cur) // queued again later, it keeps to Wi-Fi Only like any other file
        if (cur.state == fyi.slot.konkr.roms.RomQState.RUNNING) return true
        // A finished item is not touched; anything waiting is dropped (the engine also stops if it just picked it).
        if (cur.state == fyi.slot.konkr.roms.RomQState.DONE || cur.state == fyi.slot.konkr.roms.RomQState.FAILED) {
            fyi.slot.konkr.roms.RomCancelFlags.consume(id)
            return false
        }
        if (q.remove(id)) tracker(ctx).cancelled(listOf(cur))
        return true
    }

    /** Cancel All (test4, 7d): clears the queue here and now, cancels the running file, and stops a pending re-plan. */
    fun cancelAll(ctx: Context): Int {
        fyi.slot.konkr.roms.RomCancelFlags.cancelAll()
        own.clear()
        cancelCurrent(ctx)
        val gone = queue(ctx).clearUnfinished()
        tracker(ctx).cancelled(gone)
        return gone.size
    }

    /** What Andrew asked for himself (Wi-Fi-only and charging-only do not apply to those files). */
    val own = fyi.slot.konkr.roms.RomOwnRun()

    fun stateDir(ctx: Context): File = File(ctx.filesDir, "rom-sync")

    @Synchronized fun queue(ctx: Context): RomQueue =
        queueObj ?: RomQueue(File(stateDir(ctx), "queue.json")).also { queueObj = it }

    /** The planning side, built from the application context on first use (any process state, no Activity). */
    @Synchronized fun core(ctx: Context): RomSyncCore =
        coreObj ?: RomSyncCore(ctx.applicationContext).also { coreObj = it }

    /**
     * Every ROM folder the library scans, read from the library's own preferences exactly like
     * `MainActivity.romRoots()` (file [AndroidSaves.PREFS], key [RomFolders.ALL], one key per system, and the more
     * All Systems folders), so a cold process sees the same folders without an Activity.
     */
    fun romRoots(ctx: Context): List<RomFolders.Root> {
        val p = ctx.getSharedPreferences(AndroidSaves.PREFS, Context.MODE_PRIVATE)
        val own = HashMap<RomFolders.System, String>()
        for (system in RomFolders.System.values()) {
            val v = p.getString(RomFolders.key(system), null)
            if (v != null) own[system] = v
        }
        return RomFolders.roots(p.getString(RomFolders.ALL, null), own, RomFolders.parseMore(p.getString(RomFolders.MORE, null)))
    }

    @Synchronized fun tracker(ctx: Context): RomRequestTracker =
        trackerObj ?: RomRequestTracker(File(stateDir(ctx), "requests.json")).also { trackerObj = it }

    fun cloudPrefs(ctx: Context): CloudPrefs =
        CloudPrefs(SharedPrefsStore(ctx.getSharedPreferences(CloudPrefs.FILE, Context.MODE_PRIVATE)), Build.MODEL ?: "")

    /** The WebDAV client for the Cloud Saves server, or null when no server is set up. */
    fun api(ctx: Context): WebDavApi? {
        val p = cloudPrefs(ctx)
        if (p.url.isBlank()) return null
        return WebDavClient(p.url, p.user, p.password)
    }

    fun files(ctx: Context): RomFiles = AndroidRomFiles(ctx)

    fun wifiOnly(ctx: Context): Boolean = ctx.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).getBoolean(K_WIFI_ONLY, true)

    fun chargingOnly(ctx: Context): Boolean = ctx.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).getBoolean(K_CHARGING_ONLY, false)

    fun onUnmetered(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    fun isCharging(ctx: Context): Boolean {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return false
        return bm.isCharging
    }

    /** Why transfers must wait now, or null ([RomWaitPolicy]). The files of [own] pass the Wi-Fi and charger ones. */
    fun waitReason(ctx: Context): RomWait? = RomWaitPolicy.reason(
        userPaused = userPaused,
        playing = RomTransferGate.playing,
        wifiOnly = wifiOnly(ctx),
        onUnmetered = onUnmetered(ctx),
        chargingOnly = chargingOnly(ctx),
        charging = isCharging(ctx),
        manual = false,
    )

    fun appVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()
    } catch (e: Exception) {
        ""
    }
}
