package fyi.slot.konkr.roms.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.RomCurrent
import fyi.slot.konkr.roms.RomIndexRecorder
import fyi.slot.konkr.roms.RomLive
import fyi.slot.konkr.roms.RomLiveText
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.roms.RomRequestProcessor
import fyi.slot.konkr.roms.RomRunResult
import fyi.slot.konkr.roms.RomRunState
import fyi.slot.konkr.roms.RomStatus
import fyi.slot.konkr.roms.RomStatusWriter
import fyi.slot.konkr.roms.RomSyncStore
import fyi.slot.konkr.roms.RomTransferEngine
import fyi.slot.konkr.roms.RomTransferListener
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The transfer service (40-app.md 6.2): a plain foreground service (targetSdk 32: no service type), channel
 * `rom_sync`, one worker thread "slot-rom-sync". Thin: everything that decides anything is [RomTransferEngine]
 * (pure, unit-tested); this class owns the notification, the Wi-Fi and wake locks and the thread. It stops itself
 * when the queue has nothing left to run. If Android kills it, the queue file and the part files stay; the next app
 * start or job resumes.
 *
 * Actions (intent action strings below): START (with [EXTRA_MANUAL]), PAUSE, RESUME, CANCEL (current file),
 * CANCEL_ALL.
 */
class RomTransferService : Service() {
    companion object {
        private const val TAG = "RomTransferService"
        const val CHANNEL = "rom_sync"
        const val NOTIFICATION_ID = 0x534c52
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

        /** Pause, Resume or Cancel from the UI. Does nothing when the service is not running. */
        fun send(ctx: Context, action: String) {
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
    private var worker: Thread? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "ROM Sync", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A foreground service must call startForeground within seconds of startForegroundService.
        startForeground(NOTIFICATION_ID, buildNotification(RomRuntime.live.get()))
        when (intent?.action) {
            ACTION_PAUSE -> RomRuntime.userPaused = true
            ACTION_RESUME -> RomRuntime.userPaused = false
            ACTION_CANCEL -> engine?.cancelCurrent()
            ACTION_CANCEL_ALL -> {
                RomRuntime.queue(this).clearUnfinished()
                engine?.cancelCurrent()
            }
            else -> {
                if (intent?.getBooleanExtra(EXTRA_MANUAL, false) == true) RomRuntime.manualRun = true
            }
        }
        if (running.compareAndSet(false, true)) {
            stopRequested = false
            val t = Thread({ work() }, "slot-rom-sync")
            t.priority = Thread.MIN_PRIORITY
            worker = t
            t.start()
        }
        notifyNow()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopRequested = true
        releaseLocks()
        running.set(false)
        super.onDestroy()
    }

    // ------------------------------------------------------------------------------------ worker thread

    private fun work() {
        try {
            val api = RomRuntime.api(this)
            if (api == null) {
                RomRuntime.live.update { it.copy(state = RomRunState.ERROR, reason = "no server set up") }
                return
            }
            val prefs = RomRuntime.cloudPrefs(this)
            val queue = RomRuntime.queue(this)
            val files = RomRuntime.files(this)
            val tracker = RomRuntime.tracker(this)
            val store = RomSyncStore(RomRuntime.stateDir(this))
            val recorder = RomIndexRecorder(store, prefs.url) { System.currentTimeMillis() }
            val writer = RomStatusWriter(api, prefs.deviceName, { System.currentTimeMillis() })
            val host = RomSyncHooks.requestHost
            val processor = host?.let { RomRequestProcessor(api, prefs.deviceName, tracker, it) { RomRuntime.waitReason(this) } }
            val touched = LinkedHashSet<String>()
            var batchTotal = queue.pending()
            var finished = 0

            fun publish(state: RomRunState, reason: String?, force: Boolean) {
                try {
                    val l = RomRuntime.live.get()
                    val cur = engine?.currentId?.let { id -> queue.get(id) }
                    val current = cur?.let { RomCurrent(it.path, it.op, l.done, l.total, it.requestId) }
                    val free = cur?.let { try { files.sinkFor(it.target).freeBytes() } catch (e: Exception) { -1L } } ?: -1L
                    val systems = try { RomSyncHooks.systemStatus?.invoke() ?: emptyMap() } catch (e: Exception) { emptyMap() }
                    val snap = RomStatus.snapshot(prefs.deviceName, RomRuntime.appVersion(this), System.currentTimeMillis(), state, reason,
                        queue.snapshot(), current, cur?.id, tracker.statusRows(), free, systems)
                    writer.publish(snap, force)
                } catch (e: Exception) {
                    Log.w(TAG, "status write skipped: " + e.javaClass.simpleName)
                }
            }

            val listener = object : RomTransferListener {
                override fun onState(state: RomRunState, reason: String?) {
                    RomRuntime.live.update { it.copy(state = state, reason = reason, count = batchTotal, index = (finished + 1).coerceAtMost(batchTotal.coerceAtLeast(1))) }
                    if (state == RomRunState.RUNNING) acquireLocks() else releaseLocks()
                    notifyNow()
                    publish(state, reason, false)
                }

                override fun onProgress(item: RomQueueItem, done: Long, total: Long) {
                    RomRuntime.live.update { it.copy(path = item.path, op = item.op, done = done, total = total) }
                    notifyThrottled()
                    publish(RomRunState.RUNNING, null, false)
                }

                override fun onItemDone(item: RomQueueItem) {
                    finished++
                    touched.add(item.path.substringBefore('/'))
                    try { recorder.record(item, files.mtimeOf(item.target)) } catch (e: Exception) { Log.w(TAG, "index not updated: " + e.javaClass.simpleName) }
                    processor?.onQueue(queue.snapshot())
                }

                override fun onItemFailed(item: RomQueueItem, error: String) {
                    finished++
                    RomRuntime.live.update { it.copy(failedSinceOpened = true) }
                    processor?.onQueue(queue.snapshot())
                }

                override fun onItemDropped(item: RomQueueItem, reason: String) {
                    finished++
                    item.requestId?.let { processor?.onItemsDropped(it, reason) }
                }
            }

            queue.recover()
            processor?.let { p ->
                try { p.refresh(); batchTotal = queue.pending() } catch (e: Exception) { Log.w(TAG, "requests not read: " + e.javaClass.simpleName) }
            }
            val e = RomTransferEngine(
                api, files, queue, listener,
                sleep = { ms -> sleepInterruptibly(ms) },
                waitReason = { RomRuntime.waitReason(this) },
                stopRequested = { stopRequested },
            )
            engine = e
            val result = e.run()
            val state = when (result) {
                RomRunResult.AUTH -> RomRunState.ERROR
                RomRunResult.NO_SPACE -> RomRunState.ERROR
                RomRunResult.WAITING -> RomRuntime.live.get().state
                else -> RomRunState.IDLE
            }
            RomRuntime.live.update { it.copy(state = state, path = null, done = 0, total = 0) }
            processor?.onQueue(queue.snapshot())
            try { processor?.clearFinished() } catch (ex: Exception) { Log.w(TAG, "requests not cleared: " + ex.javaClass.simpleName) }
            publish(state, RomRuntime.live.get().reason, true)
            if (touched.isNotEmpty()) {
                try { RomSyncHooks.batchFinished?.invoke(touched) } catch (ex: Exception) { Log.w(TAG, "rescan hook failed: " + ex.javaClass.simpleName) }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "transfer thread stopped: " + t.javaClass.simpleName)
        } finally {
            engine = null
            RomRuntime.manualRun = false
            releaseLocks()
            running.set(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun sleepInterruptibly(ms: Long) {
        var left = ms
        while (left > 0 && !stopRequested) {
            val step = minOf(left, 1_000L)
            try { Thread.sleep(step) } catch (e: InterruptedException) { return }
            left -= step
        }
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

    // ------------------------------------------------------------------------------------ notification

    private fun action(code: Int, label: String, action: String): Notification.Action {
        val pi = PendingIntent.getService(this, code, Intent(this, RomTransferService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(null as android.graphics.drawable.Icon?, label, pi).build()
    }

    private fun buildNotification(l: RomLive): Notification {
        val paused = RomRuntime.userPaused
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(if (l.op == "push") android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download)
            .setContentTitle("ROM Sync")
            .setContentText(RomLiveText.notification(l))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
        if (l.state == RomRunState.RUNNING && l.total > 0) {
            val scaled = (l.done * 1000L / l.total).toInt().coerceIn(0, 1000)
            b.setProgress(1000, scaled, false)
        }
        b.addAction(if (paused) action(1, "Resume", ACTION_RESUME) else action(2, "Pause", ACTION_PAUSE))
        b.addAction(action(3, "Cancel", ACTION_CANCEL))
        return b.build()
    }

    private fun notifyNow() {
        lastNotify = System.currentTimeMillis()
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, buildNotification(RomRuntime.live.get()))
        } catch (e: Exception) {
            Log.w(TAG, "notification not updated: " + e.javaClass.simpleName)
        }
    }

    private fun notifyThrottled() {
        if (System.currentTimeMillis() - lastNotify >= 1_000L) notifyNow()
    }
}
