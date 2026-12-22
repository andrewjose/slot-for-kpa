package fyi.slot.konkr.sync.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import fyi.slot.konkr.SlotLog as Log

/** The uploads still owed after the keep-alive ended (spec T8, "Left over"). */
internal object SyncUploads {
    /**
     * Sends what is owed, blocking, on the job's thread. True: nothing is left. False: try again later (the job backs
     * off). Null, as in a new process: the job does nothing and the marks wait for the next start.
     */
    @Volatile var run: (() -> Boolean)? = null

    /** `"SLRU"`. */
    private const val JOB_ID = 0x534c5255

    /** One shot, any network, not persisted. A job already waiting is left alone. */
    fun schedule(context: Context) {
        try {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (js.getPendingJob(JOB_ID) != null) return
            js.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, SyncUploadJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(false)
                    .build()
            )
        } catch (e: Exception) {
            Log.w("SyncUploads", "schedule failed: " + e.javaClass.simpleName)
        }
    }

    fun cancel(context: Context) {
        try {
            (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).cancel(JOB_ID)
        } catch (e: Exception) {
            Log.w("SyncUploads", "cancel failed: " + e.javaClass.simpleName)
        }
    }
}

/** Not exported; only JobScheduler binds it. */
class SyncUploadJob : JobService() {
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        val run = SyncUploads.run ?: return false
        stopped = false
        val thread = Thread({
            var done = false
            try {
                done = run()
            } catch (e: Throwable) {
                Log.w("SyncUploadJob", "uploads failed: " + e.javaClass.simpleName)
            } finally {
                if (!stopped) jobFinished(params, !done)
            }
        }, "slot-sync-upload")
        thread.priority = Thread.MIN_PRIORITY
        thread.start()
        return true
    }

    /** Android stops the job (network gone, time up): the run goes on as long as the process does; ask again. */
    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        return true
    }
}
