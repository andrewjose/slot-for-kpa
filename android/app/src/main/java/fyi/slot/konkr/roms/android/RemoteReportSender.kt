package fyi.slot.konkr.roms.android

import android.content.Context
import android.os.Build
import fyi.slot.konkr.SlotLog
import fyi.slot.konkr.roms.RemoteCloudStored
import fyi.slot.konkr.roms.RemoteFacts
import fyi.slot.konkr.roms.RemoteReport
import fyi.slot.konkr.roms.RemoteRoms
import fyi.slot.konkr.roms.RemoteScrub
import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.roms.RomReportResult
import fyi.slot.konkr.roms.RomSystems
import fyi.slot.konkr.roms.serverShelfDirs
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.CloudStatusHub
import fyi.slot.konkr.saves.cloud.Reach
import java.util.TimeZone

/**
 * Collects what [RemoteReport] masks and sends: the status of Cloud Saves and ROM Sync and the Debug Log's files. In a
 * cold process (the 6 h job) there is no CloudUi, so only the stored lines are given. Off the UI thread; one use.
 *
 * CI-unverified: this Android class is not compiled or run locally (type-checked against hand-written stubs only).
 */
internal class RemoteReportSender(private val ctx: Context, private val core: RomSyncCore) {

    fun send(requestId: String, logs: Boolean): RomReportResult {
        val api = RomRuntime.api(ctx) ?: return RomReportResult.failed("no server is set up")
        val account = core.cloudPrefs
        val scrub = RemoteScrub(account.logSecrets(), account.user, Reach.hostOf(account.url))
        return RemoteReport.send(api, facts(account), requestId, if (logs) logFiles() else emptyList(), scrub)
    }

    private fun logFiles(): List<Pair<String, ByteArray>> = try {
        SlotLog.flush()
        Thread.sleep(FLUSH_MS) // the log's own thread writes the buffer out
        SlotLog.files(ctx).map { it.name to it.readBytes() }
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        emptyList()
    } catch (e: java.io.IOException) {
        SlotLog.w(TAG, "the log could not be read: " + e.javaClass.simpleName)
        emptyList()
    }

    private fun facts(account: CloudPrefs): RemoteFacts {
        val now = System.currentTimeMillis()
        return RemoteFacts(
            device = account.deviceName,
            nowMs = now,
            utcOffsetMin = TimeZone.getDefault().getOffset(now) / 60_000,
            appVersion = RomRuntime.appVersion(ctx),
            model = Build.MANUFACTURER + " " + Build.MODEL,
            androidApi = Build.VERSION.SDK_INT,
            stored = RemoteCloudStored(
                mode = account.mode.name,
                configured = account.configured,
                lastStatus = account.lastStatus,
                lastLaunchCheck = account.lastLaunchCheck,
                notes = account.syncNotes.split('\n').filter { it.isNotEmpty() },
                paused = account.pausedCount,
                clockSkewMs = account.clockSkewMs,
            ),
            cloud = CloudStatusHub.report(),
            roms = roms(),
            requests = RomRuntime.tracker(ctx).statusRows(),
        )
    }

    private fun roms(): RemoteRoms {
        val prefs = core.prefs
        val data = core.cachedData()
        // Every folder of the server, and what else is not Off here.
        val dirs = serverShelfDirs(data?.files ?: emptyList()) + RomSystems.SHELVES.filter { prefs.mode(it) != RomMode.OFF }
        return RemoteRoms(
            configured = core.configured(),
            live = RomRuntime.live.get(),
            wait = RomRuntime.waitReason(ctx),
            queue = RomRuntime.queue(ctx).snapshot(),
            needsYou = prefs.needsYou,
            modes = dirs.sorted().associateWith { prefs.mode(it) },
            wifiOnly = prefs.wifiOnly,
            chargingOnly = prefs.chargingOnly,
            lastCheckMs = prefs.lastCheckMs,
            lastFailMs = prefs.lastFailMs,
            lastFailCause = prefs.lastFailCause,
            freeBytes = core.freeBytes(data),
        )
    }

    private companion object {
        const val TAG = "RemoteReport"
        const val FLUSH_MS = 200L
    }
}
