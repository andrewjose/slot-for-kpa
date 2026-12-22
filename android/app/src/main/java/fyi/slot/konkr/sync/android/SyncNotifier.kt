package fyi.slot.konkr.sync.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.roms.android.RomRuntime
import fyi.slot.konkr.roms.android.RomTransferService
import fyi.slot.konkr.sync.NotifierOwners
import fyi.slot.konkr.sync.NotifyThrottle
import fyi.slot.konkr.sync.SyncActivity
import fyi.slot.konkr.sync.SyncText
import fyi.slot.konkr.sync.SyncWork

/**
 * The one sync notification (spec T8): title `slot. sync`, one line from [SyncActivity], silent (no sound, vibration,
 * pop-up or badge), updated in place, gone when the last service that shows it ends. It is posted only for a
 * foreground service; errors, questions and "done" never come here.
 */
internal object SyncNotifier {
    private const val TAG = "SyncNotifier"
    const val CHANNEL = "sync"
    const val ID = 0x534c53
    private const val OLD_ROM_CHANNEL = "rom_sync"

    val owners = NotifierOwners()
    private val throttle = NotifyThrottle()
    private val lock = Any()
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val trailing = Runnable { refresh() }
    @Volatile private var app: Context? = null

    /** Keeps the application context and has [SyncActivity] changes redraw the notification. */
    fun attach(context: Context) {
        app = context.applicationContext
        SyncActivity.onChange = { refresh() }
    }

    /**
     * Creates the channel and deletes the old ROM one. On Android 13+ the first channel makes Android ask for the
     * notification permission, so call this only on the idle shelf, with a server set and after KEEP SAVES IN SYNC is
     * answered, never with a game loaded.
     */
    fun createChannel(context: Context) {
        attach(context)
        val nm = manager(context) ?: return
        try {
            val channel = NotificationChannel(CHANNEL, "Sync", NotificationManager.IMPORTANCE_LOW)
            channel.setSound(null, null)
            channel.enableVibration(false)
            channel.enableLights(false)
            channel.setShowBadge(false)
            nm.createNotificationChannel(channel)
        } catch (e: Exception) {
            Log.w(TAG, "channel not created: " + e.javaClass.simpleName)
            return
        }
        try {
            nm.deleteNotificationChannel(OLD_ROM_CHANNEL)
        } catch (e: Exception) {
            // Android refuses while a foreground service still uses it; the next call deletes it.
            Log.w(TAG, "old channel kept: " + e.javaClass.simpleName)
        }
    }

    fun hasChannel(context: Context): Boolean =
        try { manager(context)?.getNotificationChannel(CHANNEL) != null } catch (e: Exception) { false }

    /**
     * [service] enters the foreground with the sync notification; call it in every onStartCommand. False when Android
     * refused. A missing channel is created here, because startForeground without one ends the app.
     */
    fun foreground(service: Service, owner: NotifierOwners.Owner): Boolean {
        attach(service)
        if (!hasChannel(service)) createChannel(service)
        synchronized(lock) {
            val wasOwner = owners.has(owner)
            owners.add(owner)
            return try {
                service.startForeground(ID, build(service))
                throttle.sent(SystemClock.elapsedRealtime())
                true
            } catch (e: Exception) {
                Log.w(TAG, "foreground refused: " + e.javaClass.simpleName)
                if (!wasOwner) owners.remove(owner)
                false
            }
        }
    }

    /** [service] is done: the last one removes the notification, another detaches. Safe to call twice. */
    fun end(service: Service, owner: NotifierOwners.Owner) {
        val left = synchronized(lock) {
            val how = owners.remove(owner)
            try {
                if (how == NotifierOwners.End.REMOVE) service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
                if (how == NotifierOwners.End.DETACH) service.stopForeground(Service.STOP_FOREGROUND_DETACH)
            } catch (e: Exception) {
                Log.w(TAG, "foreground not left: " + e.javaClass.simpleName)
            }
            how == NotifierOwners.End.DETACH
        }
        if (left) refresh()
    }

    /** Redraws from [SyncActivity], from any thread. Does nothing while no service shows the notification. */
    fun refresh() {
        val context = app ?: return
        synchronized(lock) {
            handler.removeCallbacks(trailing)
            if (owners.isEmpty()) return
            val now = SystemClock.elapsedRealtime()
            val wait = throttle.delay(now)
            if (wait > 0) {
                handler.postDelayed(trailing, wait)
                return
            }
            try {
                manager(context)?.notify(ID, build(context))
                throttle.sent(now)
            } catch (e: Exception) {
                Log.w(TAG, "notification not updated: " + e.javaClass.simpleName)
            }
        }
    }

    private fun manager(context: Context): NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun build(context: Context): Notification {
        val work = SyncActivity.current()
        val up = work is SyncWork.Upload || (work is SyncWork.RomTransfer && work.upload)
        val down = work is SyncWork.Download || (work is SyncWork.RomTransfer && !work.upload)
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(
                when {
                    up -> android.R.drawable.stat_sys_upload
                    down -> android.R.drawable.stat_sys_download
                    else -> android.R.drawable.stat_notify_sync
                }
            )
            .setContentTitle("slot. sync")
            .setContentText(work?.let { SyncText.line(it) } ?: SyncText.HELD)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
        // Pause and Cancel only while the line is about ROMs, and only with the ROM service there to get them.
        if (work is SyncWork.RomTransfer && owners.has(NotifierOwners.Owner.ROM)) {
            work.permille?.let { builder.setProgress(1000, it, false) }
            builder.addAction(
                if (RomRuntime.userPaused) romAction(context, 1, "Resume", RomTransferService.ACTION_RESUME)
                else romAction(context, 2, "Pause", RomTransferService.ACTION_PAUSE)
            )
            builder.addAction(romAction(context, 3, "Cancel", RomTransferService.ACTION_CANCEL))
        }
        return builder.build()
    }

    private fun romAction(context: Context, code: Int, label: String, action: String): Notification.Action {
        val intent = PendingIntent.getService(
            context, code, Intent(context, RomTransferService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null as android.graphics.drawable.Icon?, label, intent).build()
    }
}
