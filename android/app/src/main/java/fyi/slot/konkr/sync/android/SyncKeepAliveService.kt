package fyi.slot.konkr.sync.android

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.sync.HoldCount
import fyi.slot.konkr.sync.NotifierOwners

/**
 * Keeps the process working while uploads run after slot left the screen (spec T8). The holds are counted; the
 * service ends at zero, and after ten minutes at the latest. [hold] is for `onPause`: Android 12+ refuses to start a
 * foreground service later from the background, and then the upload simply runs unprotected.
 */
internal object SyncKeepAlive {
    private const val TAG = "SyncKeepAlive"
    val holds = HoldCount()
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var app: Context? = null
    /** Set and read on the main thread only. */
    var service: SyncKeepAliveService? = null

    /** Once, before the first [hold]. */
    fun init(context: Context) {
        app = context.applicationContext
        SyncNotifier.attach(context)
    }

    /**
     * Counts one hold, to be matched by one [release] whatever this returns. False: the service was not started (no
     * [init], no channel yet, so never over the permission question, or Android refused).
     */
    fun hold(reason: String): Boolean {
        holds.hold(SystemClock.elapsedRealtime())
        val context = app ?: return false
        if (!SyncNotifier.hasChannel(context)) return false
        return try {
            context.startForegroundService(Intent(context, SyncKeepAliveService::class.java))
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException is one.
            Log.w(TAG, "not allowed from the background ($reason)")
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "refused ($reason)")
            false
        }
    }

    fun release() {
        holds.release()
        // Never stopService here: a service stopped before its startForeground ends the app.
        handler.post { service?.finishIfIdle() }
    }
}

/** Not exported; started only by [SyncKeepAlive]. It does no work itself. */
class SyncKeepAliveService : Service() {
    private var lastStartId = 0
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val limit = Runnable {
        SyncKeepAlive.holds.clear()
        finishIfIdle()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // First of all, also when everything was released meanwhile: startForegroundService requires it.
        if (!SyncNotifier.foreground(this, NotifierOwners.Owner.KEEP_ALIVE)) {
            stopSelf()
            return START_NOT_STICKY
        }
        SyncKeepAlive.service = this
        handler.removeCallbacks(limit)
        val remaining = SyncKeepAlive.holds.remaining(SystemClock.elapsedRealtime())
        if (remaining > 0) {
            acquireLocks()
            handler.postDelayed(limit, remaining)
        } else {
            SyncKeepAlive.holds.clear()
            finishIfIdle()
        }
        return START_NOT_STICKY
    }

    /** Main thread. */
    fun finishIfIdle() {
        if (SyncKeepAlive.holds.held(SystemClock.elapsedRealtime())) return
        handler.removeCallbacks(limit)
        releaseLocks()
        SyncNotifier.end(this, NotifierOwners.Owner.KEEP_ALIVE)
        // False when a newer start is on its way; its onStartCommand takes over.
        stopSelfResult(lastStartId)
    }

    override fun onDestroy() {
        handler.removeCallbacks(limit)
        releaseLocks()
        SyncNotifier.end(this, NotifierOwners.Owner.KEEP_ALIVE)
        if (SyncKeepAlive.service === this) SyncKeepAlive.service = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "slot:sync").also { it.setReferenceCounted(false) }
            }
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "slot:sync").also { it.setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
            // Acquired again on each start, so the timeout covers the newest hold.
            wakeLock?.acquire(HoldCount.MAX_MS)
        } catch (e: Exception) {
            Log.w("SyncKeepAlive", "locks not acquired: " + e.javaClass.simpleName)
        }
    }

    private fun releaseLocks() {
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
    }
}
