package fyi.slot.konkr.roms.android

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.RomRunPause
import fyi.slot.konkr.roms.RomRunResult
import fyi.slot.konkr.roms.RomRunState
import fyi.slot.konkr.roms.RomTransferEngine
import fyi.slot.konkr.sync.NotifierOwners
import fyi.slot.konkr.sync.SyncActivity
import fyi.slot.konkr.sync.SyncBoard
import fyi.slot.konkr.sync.SyncWork
import fyi.slot.konkr.sync.android.SyncNotifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The transfer service (40-app.md 6.2): a plain foreground service (targetSdk 32: no service type), one worker thread
 * "slot-rom-sync". Thin: everything that decides anything is [RomTransferEngine] (pure, unit-tested); this class owns
 * the Wi-Fi and wake locks and the thread. Its notification is slot's one sync notification ([SyncNotifier], T8),
 * whose line comes from [SyncActivity]. It stops itself
 * when the queue has nothing left to run (stopSelfResult with the last start id, so a START that arrives as a run
 * ends is never lost). The run itself is [RomQueueRunner] (shared with the job's fallback). If Android kills it, the
 * queue file and the part files stay; the next app start or job resumes.
 *
 * Actions (intent action strings below): START (with [EXTRA_MANUAL]), PAUSE, RESUME, CANCEL (current file),
 * CANCEL_ALL.
 */
class RomTransferService : Service() {
    companion object {
        private const val TAG = "RomTransferService"
        const val ACTION_START = "fyi.slot.konkr.roms.START"
        const val ACTION_PAUSE = "fyi.slot.konkr.roms.PAUSE"
        const val ACTION_RESUME = "fyi.slot.konkr.roms.RESUME"
        const val ACTION_CANCEL = "fyi.slot.konkr.roms.CANCEL"
        const val ACTION_CANCEL_ALL = "fyi.slot.konkr.roms.CANCEL_ALL"
        const val EXTRA_MANUAL = "manual"

        /** Starts (or nudges) the service; [manual] means Andrew asked for these transfers just now. */
        fun start(ctx: Context, manual: Boolean) {
            ctx.startForegroundService(Intent(ctx, RomTransferService::class.java).setAction(ACTION_START).putExtra(EXTRA_MANUAL, manual))
        }

        /**
         * Pause, Resume or Cancel from the UI. Cancel and Cancel All act at once through [RomRuntime] (shared flags and
         * the queue itself, test4 7d), so they also reach a job's fallback runner when the service is not running.
         */
        fun send(ctx: Context, action: String) {
            if (action == ACTION_CANCEL) { RomRuntime.cancelCurrent(ctx); return }
            if (action == ACTION_CANCEL_ALL) { RomRuntime.cancelAll(ctx); return }
            if (!running.get()) {
                if (action == ACTION_PAUSE) RomRuntime.userPaused = true
                if (action == ACTION_RESUME) RomRuntime.userPaused = false
                return
            }
            ctx.startService(Intent(ctx, RomTransferService::class.java).setAction(action))
        }

        private val running = AtomicBoolean(false)
    }

    @Volatile private var engine: RomTransferEngine? = null
    @Volatile private var stopRequested = false
    /** The newest start id; the worker stops the service only with [stopSelfResult] of the id it has seen. */
    @Volatile private var lastStartId = 0
    private var worker: Thread? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    /** The worker's own entry on [SyncActivity], so the notification has words before the first transfer. */
    private var startToken: SyncBoard.Token? = null
    /** Guarded by [endLock]: once true, a late worker of this instance leaves a newer service's notification alone. */
    private var destroyed = false
    private val endLock = Any()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val idle = running.compareAndSet(false, true)
        val token = if (idle) SyncActivity.begin(SyncWork.RomCheck).also { startToken = it } else null
        // A foreground service must call startForeground within seconds of startForegroundService.
        if (!SyncNotifier.foreground(this, NotifierOwners.Owner.ROM) && token != null) {
            token.end()
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_PAUSE -> RomRuntime.userPaused = true
            ACTION_RESUME -> RomRuntime.userPaused = false
            // From the notification's Cancel button (the UI calls RomRuntime directly).
            ACTION_CANCEL -> RomRuntime.cancelCurrent(this)
            ACTION_CANCEL_ALL -> RomRuntime.cancelAll(this)
            else -> {
                if (intent?.getBooleanExtra(EXTRA_MANUAL, false) == true) RomRuntime.manualRun = true
            }
        }
        if (token != null) {
            stopRequested = false
            val t = Thread({ work(token) }, "slot-rom-sync")
            t.priority = Thread.MIN_PRIORITY
            worker = t
            t.start()
        }
        SyncNotifier.refresh() // Pause or Resume may have changed
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopRequested = true // the engine requeues the current file (its part stays); not a Cancel
        releaseLocks()
        startToken?.end()
        synchronized(endLock) {
            destroyed = true
            SyncNotifier.end(this, NotifierOwners.Owner.ROM)
        }
        // Only here: until the service is really gone a new START must not spawn a second worker.
        running.set(false)
        super.onDestroy()
    }

    // ------------------------------------------------------------------------------------ worker thread

    /**
     * Runs the queue until it is empty and no newer start arrived. The service stops itself with
     * [stopSelfResult] of the last start id the worker has seen: a START that came in meanwhile makes it false, and
     * the worker runs again instead of leaving that work behind. [running] is cleared only in [onDestroy].
     */
    private fun work(token: SyncBoard.Token) {
        val ctx = applicationContext
        val runner = RomQueueRunner(
            ctx,
            stopRequested = { stopRequested },
            onState = { state -> if (state == RomRunState.RUNNING) acquireLocks() else releaseLocks() },
            onEngine = { e -> engine = e },
        )
        var stopped = false
        try {
            while (!stopRequested) {
                val seen = lastStartId
                val before = RomRunPause.mark(RomRuntime.queue(ctx).snapshot())
                val result = runner.run()
                if (stopRequested) break
                if (result == null) {
                    // A job's fallback runner holds the queue; it runs what is queued. Nothing for us to do.
                    if (stopSelfResult(seen)) { stopped = true; break }
                    sleepQuietly(1_000L)
                    continue
                }
                RomRuntime.manualRun = false
                // runnable, not pending: a held sheet or update stays queued without anything to run
                if (result == RomRunResult.IDLE && RomRuntime.queue(ctx).hasRunnable()) {
                    // A run that moved nothing would only repeat itself at once: wait a moment first.
                    val pause = RomRunPause.afterRun(before, RomRunPause.mark(RomRuntime.queue(ctx).snapshot()))
                    if (pause > 0) sleepQuietly(pause)
                    if (stopRequested) break
                    continue
                }
                releaseLocks()
                if (stopSelfResult(seen)) { stopped = true; break }
                // a START arrived while this run ended: run again
            }
        } catch (t: Throwable) {
            Log.w(TAG, "transfer thread stopped: " + t.javaClass.simpleName)
        } finally {
            engine = null
            RomRuntime.manualRun = false
            releaseLocks()
            // Before the notification is left: one that stays for the keep-alive must not show this entry.
            token.end()
            if (!stopped) {
                // An error or a stop from outside: never leave a foreground service without a worker.
                try { stopSelf() } catch (_: Exception) {}
            }
            // The last owner removes the notification; with the keep-alive still up, this one only detaches.
            synchronized(endLock) { if (!destroyed) SyncNotifier.end(this, NotifierOwners.Owner.ROM) }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    // ------------------------------------------------------------------------------------------ locks

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "slot:rom-sync").also { it.setReferenceCounted(false) }
            }
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "slot:rom-sync").also { it.setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
            if (wakeLock?.isHeld == false) wakeLock?.acquire(6 * 60 * 60 * 1000L)
        } catch (e: Exception) {
            Log.w(TAG, "locks not acquired: " + e.javaClass.simpleName)
        }
    }

    private fun releaseLocks() {
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
    }
}
