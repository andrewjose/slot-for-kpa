package fyi.slot.konkr.roms.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.RomRequestProcessor

/**
 * The automatic pass (40-app.md 6.1): fetch the server's requests, plan every non-off system and enqueue its
 * transfers (through [RomSyncHooks.automaticPass], which `RomUi` sets), then hand the queue to [RomTransferService]
 * and finish the job at once. The pass runs on its own thread; the job never waits for the transfers.
 */
class RomSyncJobService : JobService() {
    private val tag = "RomSyncJobService"

    override fun onStartJob(params: JobParameters): Boolean {
        val ctx = applicationContext
        val t = Thread({
            try {
                pass(ctx)
            } catch (e: Throwable) {
                Log.w(tag, "automatic pass failed: " + e.javaClass.simpleName)
            } finally {
                jobFinished(params, false)
            }
        }, "slot-rom-pass")
        t.priority = Thread.MIN_PRIORITY
        t.start()
        return true
    }

    /** Android is stopping the job (constraints no longer met): nothing to roll back, the queue keeps its state. */
    override fun onStopJob(params: JobParameters): Boolean = false

    private fun pass(ctx: Context) {
        val api = RomRuntime.api(ctx) ?: return
        val prefs = RomRuntime.cloudPrefs(ctx)
        val host = RomSyncHooks.requestHost
        if (host != null) {
            val p = RomRequestProcessor(api, prefs.deviceName, RomRuntime.tracker(ctx), host) { RomRuntime.waitReason(ctx) }
            p.refresh()
        }
        RomSyncHooks.automaticPass?.invoke(ctx)
        if (RomRuntime.queue(ctx).pending() > 0) RomTransferService.start(ctx, false)
    }
}

/** Scheduling of [RomSyncJobService] (40-app.md 6.1): periodic every 6 h with 1 h flex, not persisted across reboots. */
internal object RomSyncJobs {
    /** `"SLRT"`. */
    const val JOB_ID = 0x534c5254
    const val PERIOD_MS = 6L * 60 * 60 * 1000
    const val FLEX_MS = 60L * 60 * 1000

    /** (Re)schedules the job with the current Wi-Fi-only and charging-only choices. Call it at every app start. */
    fun schedule(ctx: Context) {
        try {
            val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, RomSyncJobService::class.java))
                .setPeriodic(PERIOD_MS, FLEX_MS)
                .setRequiredNetworkType(if (RomRuntime.wifiOnly(ctx)) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
                .setRequiresCharging(RomRuntime.chargingOnly(ctx))
                .setPersisted(false)
                .build()
            js.schedule(info)
        } catch (e: Exception) {
            Log.w("RomSyncJobs", "schedule failed: " + e.javaClass.simpleName)
        }
    }

    fun cancel(ctx: Context) {
        try {
            (ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).cancel(JOB_ID)
        } catch (e: Exception) {
            Log.w("RomSyncJobs", "cancel failed: " + e.javaClass.simpleName)
        }
    }
}
