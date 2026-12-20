package fyi.slot.konkr.roms.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import fyi.slot.konkr.roms.RomFiles
import fyi.slot.konkr.roms.RomLiveState
import fyi.slot.konkr.roms.RomQueue
import fyi.slot.konkr.roms.RomRequestHost
import fyi.slot.konkr.roms.RomRequestTracker
import fyi.slot.konkr.roms.RomSystemStatus
import fyi.slot.konkr.roms.RomWait
import fyi.slot.konkr.roms.RomWaitPolicy
import fyi.slot.konkr.roms.RomTransferGate
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.WebDavApi
import fyi.slot.konkr.saves.cloud.WebDavClient
import fyi.slot.konkr.saves.cloud.android.SharedPrefsStore
import java.io.File

/**
 * Hooks the UI layer (WP-12 `RomUi`) sets at app start. Until it does, the service and the job still run what is in
 * the queue; they just plan nothing new and answer no requests. All are called on background threads.
 */
internal object RomSyncHooks {
    /** Plans every non-off system and enqueues its transfers (an automatic pass); runs on the job thread. */
    @Volatile var automaticPass: ((Context) -> Unit)? = null

    /** Matches and enqueues for requests from other machines (40-app.md 7). */
    @Volatile var requestHost: RomRequestHost? = null

    /** Per-system numbers for `systems` in the status file. */
    @Volatile var systemStatus: (() -> Map<String, RomSystemStatus>)? = null

    /** A batch finished: these system folders got new files (rescan them). */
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
    private var trackerObj: RomRequestTracker? = null
    val live = RomLiveState()

    @Volatile var userPaused: Boolean = false

    /** True for a run Andrew started himself (Wi-Fi-only and charging-only do not apply to it). */
    @Volatile var manualRun: Boolean = false

    fun stateDir(ctx: Context): File = File(ctx.filesDir, "rom-sync")

    @Synchronized fun queue(ctx: Context): RomQueue =
        queueObj ?: RomQueue(File(stateDir(ctx), "queue.json")).also { queueObj = it }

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

    /** Why transfers must wait now, or null ([RomWaitPolicy]). */
    fun waitReason(ctx: Context): RomWait? = RomWaitPolicy.reason(
        userPaused = userPaused,
        playing = RomTransferGate.playing,
        wifiOnly = wifiOnly(ctx),
        onUnmetered = onUnmetered(ctx),
        chargingOnly = chargingOnly(ctx),
        charging = isCharging(ctx),
        manual = manualRun,
    )

    fun appVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()
    } catch (e: Exception) {
        ""
    }
}
