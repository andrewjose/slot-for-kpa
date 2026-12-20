package fyi.slot.konkr.roms.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.RomJobSpec
import fyi.slot.konkr.roms.RomTransferGate

/**
 * The automatic pass (40-app.md 6.1): fetch the server's requests, plan every non-off system and enqueue its
 * transfers, then hand the queue to [RomTransferService]. Everything comes from [RomRuntime.core] (application
 * context only), so the job works in a cold process with no Activity (FIX-KOTLIN E).
 *
 * Android 12+ may refuse `startForegroundService` from a background job (ForegroundServiceStartNotAllowedException,
 * an IllegalStateException). Then the job runs the queue itself on its own thread with [RomQueueRunner] and calls
 * [jobFinished] when the queue is done; [onStopJob] stops that run (the queue and part files keep their state) and
 * asks for a reschedule while work is left.
 *
 * CI-unverified: this Android class is not compiled or run locally (type-checked against hand-written stubs only).
 */
class RomSyncJobService : JobService() {
    private val tag = "RomSyncJobService"
    @Volatile private var stop = false

    override fun onStartJob(params: JobParameters): Boolean {
        val ctx = applicationContext
        stop = false
        val t = Thread({
            var reschedule = false
            try {
                reschedule = pass(ctx)
            } catch (e: Throwable) {
                Log.w(tag, "automatic pass failed: " + e.javaClass.simpleName)
            } finally {
                jobFinished(params, reschedule && !stop)
            }
        }, "slot-rom-pass")
        t.priority = Thread.MIN_PRIORITY
        t.start()
        return true
    }

    /** Android is stopping the job (constraints no longer met, or its time is up): stop a fallback run; reschedule if work is left. */
    override fun onStopJob(params: JobParameters): Boolean {
        stop = true
        return try { RomRuntime.queue(applicationContext).pending() > 0 } catch (e: Exception) { false }
    }

    /** Returns true when work is left that a reschedule should pick up. */
    private fun pass(ctx: Context): Boolean {
        val core = RomRuntime.core(ctx)
        if (!core.configured()) return false
        // A game is running: no scan, no hashing, no planning now (test4, 7b). Ask for a retry later (job backoff).
        if (RomTransferGate.playing) {
            Log.i(tag, "a game is running; the automatic pass waits")
            return true
        }
        try { core.refreshRequests(start = false) } catch (e: Exception) { Log.w(tag, "requests not read: " + e.javaClass.simpleName) }
        core.pass(manual = false, start = false)
        val queue = RomRuntime.queue(ctx)
        if (queue.pending() == 0 || stop) return false
        try {
            RomTransferService.start(ctx, false)
            return false
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (Android 12+): run the queue inside this job instead.
            Log.w(tag, "foreground service not allowed from the background; running the queue in the job")
        } catch (e: SecurityException) {
            Log.w(tag, "foreground service refused; running the queue in the job")
        }
        val result = RomQueueRunner(ctx, stopRequested = { stop }).run()
        if (result == null) return false // the service already runs the queue
        return stop && queue.pending() > 0
    }
}

/** Scheduling of [RomSyncJobService] (40-app.md 6.1): periodic every 6 h with 1 h flex, not persisted across reboots. */
internal object RomSyncJobs {
    /** `"SLRT"`. */
    const val JOB_ID = 0x534c5254
    const val PERIOD_MS = 6L * 60 * 60 * 1000
    const val FLEX_MS = 60L * 60 * 1000

    /**
     * (Re)schedules the job with the current Wi-Fi-only and charging-only choices. Call it at every app start: it
     * leaves a pending job alone when it already has these settings (test4, 7c), so the 6-hour period is not restarted.
     */
    fun schedule(ctx: Context) {
        try {
            val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val wanted = RomJobSpec(PERIOD_MS, FLEX_MS, RomRuntime.wifiOnly(ctx), RomRuntime.chargingOnly(ctx))
            val pending = try { js.getPendingJob(JOB_ID) } catch (e: Exception) { null }
            val have = pending?.takeIf { it.service?.className == RomSyncJobService::class.java.name && it.isPeriodic }?.let {
                val unmetered = it.requiredNetwork?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
                RomJobSpec(it.intervalMillis, it.flexMillis, unmetered, it.isRequireCharging)
            }
            if (!RomJobSpec.needsSchedule(have, wanted)) return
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
