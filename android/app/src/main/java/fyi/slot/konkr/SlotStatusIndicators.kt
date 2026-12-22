package fyi.slot.konkr

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.graphics.PathParser
import fyi.slot.konkr.saves.cloud.CloudIndicator
import fyi.slot.konkr.roms.RomIndicator
import fyi.slot.konkr.roms.RomStatusHub
import fyi.slot.konkr.roms.android.RomRuntime
import fyi.slot.konkr.saves.cloud.CloudStatusHub
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Upper status indicators that follow the exact native Slot footer lifecycle.
 *
 * No package polling, Wi-Fi queries or network IO occurs on the GL thread.
 * Every glyph is a vector line icon drawn with the weight of the footer
 * battery and clock; a stopped integration is dimmed instead of badged.
 *
 * - No radios disabled indicators.
 * - No uninstalled app indicator.
 * - No RA indicator when the RA account/service is disabled.
 * - BasicSync uses its supported STATE_CHANGED / REQUEST_STATE contract.
 * - Syncthing uses its local health endpoint off the UI and GL threads.
 * - SleepManager 0.7.3+ exposes a read-only ContentProvider Status API v1.
 *   Older versions without that API retain the previous best-effort fallback.
 */
internal class SlotStatusIndicators(
    private val host: Activity,
    frame: FrameLayout
) {
    private val scale = SlotUi.canvasScale(host).coerceIn(1f, 4f)
    // 20 on the 24 line (Siham 2026-11-09): the glyphs stand about as tall as
    // the clock's digits and the battery, centred on the same line.
    private val iconSize = (ICON * scale).roundToInt()
    private val spacing = (5f * scale).roundToInt()
    private val margin = (24f * scale).roundToInt()
    // Move only the shelf status row up; preserve its horizontal padding.
    private val statusTop = ((12f + (24f - ICON) / 2f) * scale).roundToInt()
    private val left = LinearLayout(host).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        isClickable = false
        isFocusable = false
    }
    private val right = LinearLayout(host).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        isClickable = false
        isFocusable = false
    }
    private val sleep = StatusGlyph(host, StatusGlyph.MOON)
    private val basicsync = StatusGlyph(host, StatusGlyph.SYNC)
    private val syncthing = StatusGlyph(host, StatusGlyph.SYNCTHING)
    private val ra = StatusGlyph(host, StatusGlyph.TROPHY)
    private val cloud = StatusGlyph(host, StatusGlyph.CLOUD_DONE)
    private val roms = StatusGlyph(host, StatusGlyph.ROM_DOWN)
    private val wifi = StatusGlyph(host, StatusGlyph.WIFI)
    private val bluetooth = StatusGlyph(host, StatusGlyph.BLUETOOTH)
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-status-health").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
        }
    }
    // Wi-Fi/Bluetooth state are binder calls into system_server. Right after
    // a wake, Wi-Fi restarting can hold them for seconds: never on the UI
    // thread, or every key press queues up behind them.
    private val radioWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-status-radios").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
        }
    }
    private val radioBusy = AtomicBoolean(false)
    private var lastRadioPoll = 0L
    @Volatile private var radioWifiEnabled = false
    @Volatile private var radioWifiLevel = 0
    @Volatile private var radioBluetoothOn = false
    private val healthBusy = AtomicBoolean(false)
    private val sleepStatusBusy = AtomicBoolean(false)
    private val wifiManager = host.applicationContext.getSystemService(Context.WIFI_SERVICE)
        as WifiManager
    private val connections = host.getSystemService(Context.CONNECTIVITY_SERVICE)
        as ConnectivityManager
    private val bluetoothManager = host.getSystemService(Context.BLUETOOTH_SERVICE)
        as BluetoothManager
    @Volatile private var syncthingRunning = false
    @Volatile private var basicRunning = false
    @Volatile private var basicStateKnown = false
    private var lastStatePoll = 0L
    private var lastRomPoll = 0L
    private val romBusy = AtomicBoolean(false)
    private var lastHealthPoll = 0L
    private var lastBasicRequest = 0L
    private var lastBasicResponse = 0L
    private var raAccountConfigured = false
    private var installedSleep = false
    @Volatile private var observedSleepRunning = false
    @Volatile private var sleepApiKnown = false
    private var lastSleepStatusQuery = 0L
    private var sleepStatusObserver: ContentObserver? = null
    private var installedBasic = false
    private var installedSyncthing = false
    private var bluetoothPermissionAsked = false
    private var subscribed = false

    private fun add(layout: LinearLayout, child: View) {
        layout.addView(child, LinearLayout.LayoutParams(iconSize, iconSize).apply {
            rightMargin = spacing
        })
    }

    init {
        // All shelf icons remain white in both themes: they sit on the
        // wallpaper, not on the themed footer band.
        add(left, sleep)
        add(left, basicsync)
        add(left, syncthing)
        add(left, ra)
        add(right, roms)
        add(right, cloud)
        add(right, wifi)
        add(right, bluetooth)
        frame.addView(left, FrameLayout.LayoutParams(-2, iconSize, Gravity.TOP or Gravity.START).apply {
            leftMargin = margin
            topMargin = statusTop
        })
        frame.addView(right, FrameLayout.LayoutParams(-2, iconSize, Gravity.TOP or Gravity.END).apply {
            rightMargin = margin - spacing
            topMargin = statusTop
        })
    }

    /** Settings > Status Bar (2026-11-09): the icons at the top or on the
     * bar, level with its clock. Sharing the clock's line it reads as a
     * phone's: the apps after the clock on the left, Wi-Fi and Bluetooth
     * before the battery on the right; the renderer gives both widths. */
    private var placed = -1L
    private fun place(bottom: Boolean, grouped: Boolean, clockW: Int, batteryW: Int) {
        val key = (if (bottom) 2L else 0L) or (if (grouped) 1L else 0L) or
            (clockW.toLong() shl 2) or (batteryW.toLong() shl 12)
        if (key == placed) return
        placed = key
        val vertical = if (bottom) Gravity.BOTTOM else Gravity.TOP
        // The clock and battery's own inset (slot-ui footer_margin).
        val metrics = host.resources.displayMetrics
        val canvasW = maxOf(metrics.widthPixels, metrics.heightPixels) / scale
        val edge = if (canvasW < 640f) 12f else 24f
        fun FrameLayout.LayoutParams.line() {
            topMargin = if (bottom) 0 else statusTop
            bottomMargin = if (bottom) barLine else 0
        }
        left.layoutParams = (left.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = vertical or Gravity.START
            leftMargin = ((edge + if (grouped) clockW + SHARED_GAP else 0f) * scale).roundToInt()
            line()
        }
        right.layoutParams = (right.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = vertical or Gravity.END
            rightMargin = ((edge + if (grouped) batteryW + SHARED_GAP else 0f) * scale).roundToInt() - spacing
            line()
        }
    }
    /** From the bottom of the screen to the bottom of an icon centred on the
     * bar's clock line (17 to the line's bottom). */
    private val barLine = ((17f + (24f - ICON) / 2f) * scale).roundToInt()

    /**
     * Read-only SleepManager events are cheap notifications; actual provider
     * queries are handled by the existing low-priority status worker.
     */
    private fun registerSleepStatusObserver() {
        if (sleepStatusObserver != null) return
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                requestSleepStatus(force = true)
            }
        }
        runCatching {
            host.contentResolver.registerContentObserver(
                SleepManagerStatusClient.URI, false, observer
            )
        }.onSuccess {
            sleepStatusObserver = observer
        }
    }

    private fun requestSleepStatus(force: Boolean = false) {
        if (!installedSleep || !subscribed) return
        val now = SystemClock.elapsedRealtime()
        // API v1 requires no polling. Retry the legacy fallback at a modest
        // interval until a newer SleepManager gets installed.
        if (!force && sleepApiKnown) return
        if (!force && lastSleepStatusQuery != 0L &&
            now - lastSleepStatusQuery < 15000L) return
        if (!sleepStatusBusy.compareAndSet(false, true)) return
        lastSleepStatusQuery = now
        worker.execute {
            try {
                val status = SleepManagerStatusClient.read(host)
                if (status != null) {
                    sleepApiKnown = true
                    observedSleepRunning = status.enabled && status.serviceRunning
                } else {
                    sleepApiKnown = false
                    // SleepManager <=0.7.2 has no status provider.
                    // This negative observation is never authoritative.
                    observedSleepRunning = sleepObservedRunning()
                }
            } catch (error: Exception) {
                Log.w("SlotStatus", "SleepManager status check failed", error)
            } finally {
                sleepStatusBusy.set(false)
            }
        }
    }

    private val basicReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != "com.chiller3.basicsync.STATE_CHANGED") return
            val state = intent.getStringExtra("run_state") ?: return
            basicRunning = state == "RUNNING"
            basicStateKnown = true
            lastBasicResponse = SystemClock.elapsedRealtime()
        }
    }

    fun onResume() {
        if (subscribed) return
        val filter = IntentFilter("com.chiller3.basicsync.STATE_CHANGED")
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                host.registerReceiver(basicReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                host.registerReceiver(basicReceiver, filter)
            }
            subscribed = true
            lastBasicRequest = 0
            lastStatePoll = 0
            lastSleepStatusQuery = 0L
            sleepApiKnown = false // refresh after returning from background
            registerSleepStatusObserver()
        } catch (_: RuntimeException) {
            subscribed = false
        }
    }

    fun onPause() {
        sleepStatusObserver?.let { observer ->
            runCatching { host.contentResolver.unregisterContentObserver(observer) }
        }
        sleepStatusObserver = null
        left.visibility = View.GONE
        right.visibility = View.GONE
        if (subscribed) {
            runCatching { host.unregisterReceiver(basicReceiver) }
            subscribed = false
        }
    }

    fun close() {
        onPause()
        worker.shutdownNow()
        radioWorker.shutdownNow()
    }

    private fun installed(pkg: String): Boolean = try {
        @Suppress("DEPRECATION")
        host.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) { false }
      catch (_: RuntimeException) { false }

    private fun refreshInstalled() {
        // Presence means an account is registered. Network status only belongs
        // in the actual game-launch notice, not on this top-shelf icon.
        raAccountConfigured = RaAccount.configuredUser(host.filesDir) != null
        installedSleep = installed("com.med.sleepmanager")
        if (installedSleep) {
            requestSleepStatus()
        } else {
            observedSleepRunning = false
            sleepApiKnown = false
            lastSleepStatusQuery = 0L
        }
        installedBasic = installed("com.chiller3.basicsync")
        installedSyncthing = listOf(
            "com.github.catfriend1.syncthingfork",
            "com.github.catfriend1.syncthingfork.debug",
            "com.github.catfriend1.syncthingandroid",
            "com.github.catfriend1.syncthingandroid.debug"
        ).any(::installed)
    }

    private fun requestBasic(now: Long) {
        if (!installedBasic || !subscribed || now - lastBasicRequest < 15000L) return
        lastBasicRequest = now
        runCatching {
            host.sendBroadcast(
                Intent("com.chiller3.basicsync.REQUEST_STATE")
                    .setPackage("com.chiller3.basicsync")
            )
        }
    }

    private fun probeSyncthing(now: Long) {
        if (!installedSyncthing || now - lastHealthPoll < 10000L
            || !healthBusy.compareAndSet(false, true)) return
        lastHealthPoll = now
        worker.execute {
            try {
                val connection = (URL("http://127.0.0.1:8384/rest/noauth/health")
                    .openConnection() as HttpURLConnection).apply {
                    connectTimeout = 350
                    readTimeout = 350
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                }
                syncthingRunning = try {
                    connection.responseCode == HttpURLConnection.HTTP_OK
                } finally { connection.disconnect() }
            } catch (_: Exception) {
                syncthingRunning = false
            } finally { healthBusy.set(false) }
        }
    }

    private fun sleepObservedRunning(): Boolean {
        if (!installedSleep) return false
        // Legacy fallback only for SleepManager without the public API.
        // Modern Android can hide other apps' services: negative != disabled.
        return try {
            val mgr = host.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            @Suppress("DEPRECATION")
            mgr.getRunningServices(100).any {
                it.service.packageName == "com.med.sleepmanager" &&
                    it.service.className.endsWith("SleepManagerService")
            }
        } catch (_: RuntimeException) { false }
    }

    /** -127 is Android's "no reading"; 0 or above is not a real signal. */
    private fun validRssi(rssi: Int) = rssi in -126..-1

    /** Reads radio state off the UI thread; refresh() shows the last result. */
    private fun pollRadios(now: Long, wantWifi: Boolean, wantBt: Boolean) {
        if (now - lastRadioPoll < 1000L || !radioBusy.compareAndSet(false, true)) return
        lastRadioPoll = now
        try {
            radioWorker.execute {
                try {
                    val wifiEnabled = wantWifi && wifiManager.isWifiEnabled
                    var level = 0
                    if (wifiEnabled) {
                        val network = connections.activeNetwork
                        val caps = network?.let(connections::getNetworkCapabilities)
                        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                        // Some handhelds hand back the network without its
                        // signal (Andrew 2026-11-28: connected, every arc
                        // dim). Ask the Wi-Fi service then; connected with
                        // no reading at all shows full rather than "none".
                        var rssi = (caps?.transportInfo as? WifiInfo)?.rssi ?: INVALID_RSSI
                        if (onWifi && !validRssi(rssi)) {
                            @Suppress("DEPRECATION")
                            rssi = try { wifiManager.connectionInfo?.rssi ?: INVALID_RSSI }
                                catch (_: RuntimeException) { INVALID_RSSI }
                        }
                        level = when {
                            !onWifi -> 0
                            !validRssi(rssi) -> 4
                            rssi >= -60 -> 4
                            rssi >= -70 -> 3
                            rssi >= -80 -> 2
                            else -> 1
                        }
                    }
                    val btOn = wantBt && try {
                        bluetoothManager.adapter?.isEnabled == true
                    } catch (_: SecurityException) { false }
                    radioWifiLevel = level
                    radioWifiEnabled = wifiEnabled
                    radioBluetoothOn = btOn
                } catch (error: RuntimeException) {
                    Log.w("SlotStatus", "Radio status check failed", error)
                } finally {
                    radioBusy.set(false)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            radioBusy.set(false)
        }
    }

    private fun show(view: StatusGlyph, visible: Boolean, running: Boolean = true) {
        val next = if (visible) View.VISIBLE else View.GONE
        if (view.visibility != next) view.visibility = next
        view.alpha = if (running) 1f else STOPPED_ALPHA
    }

    /**
     * Called only on the main thread from the existing 100ms Slot pulse.
     * Filesystem package scans and health probing are
     * throttled; a hidden indicator never triggers extra health traffic.
     */
    fun refresh(flags: Int) {
        // Radio and integration glyphs stay pure white on ALL themes.
        // The library/label task captions still follow Slot's native ink.
        val visible = flags and 1 != 0
        if (!visible) {
            left.visibility = View.GONE
            right.visibility = View.GONE
            return
        }
        val integrations = flags and 8 != 0
        val runningOnly = flags and 128 != 0
        place(flags and 32 != 0, flags and 64 != 0, (flags shr 10) and 0xff, (flags shr 18) and 0xff)
        val darkInk = flags and 256 != 0
        for (glyph in listOf(sleep, basicsync, syncthing, ra, roms, cloud, wifi, bluetooth)) glyph.darkInk = darkInk
        val radios = flags and 6 != 0
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatePoll >= 3000L || lastStatePoll == 0L) {
            lastStatePoll = now
            if (integrations) {
                refreshInstalled()
                requestBasic(now)
                probeSyncthing(now)
            }
        }

        if (integrations) {
            // Apps: ALL dims a stopped app, RUNNING hides it.
            show(sleep, installedSleep && (!runningOnly || observedSleepRunning), observedSleepRunning)
            val basicUp = basicRunning && basicStateKnown && now - lastBasicResponse < 45000L
            show(basicsync, installedBasic && (!runningOnly || basicUp), basicUp)
            // BasicSync and Syncthing-Fork may expose a local Syncthing
            // daemon on the same default port. A healthy port owned by
            // BasicSync is NOT proof the Fork itself is running.
            // When BasicSync is also installed, its own daemon may own
            // port 8384. Attribute that health check to Syncthing-Fork
            // only after BasicSync has explicitly reported NOT RUNNING.
            val forkHealthAttributable = !installedBasic ||
                (basicStateKnown && !basicRunning &&
                    now - lastBasicResponse < 45000L)
            val syncthingUp = syncthingRunning && forkHealthAttributable
            show(syncthing, installedSyncthing && (!runningOnly || syncthingUp), syncthingUp)
            // Only the account's configured/unconfigured state matters here.
            // Display the SAME trophy online and offline.
            show(ra, raAccountConfigured)
        } else {
            for (v in listOf(sleep, basicsync, syncthing, ra)) v.visibility = View.GONE
        }

        if (radios) {
            val wantWifi = flags and 2 != 0
            val wantBt = flags and 4 != 0
            val btGranted = host.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            if (wantBt && !btGranted && !bluetoothPermissionAsked) {
                bluetoothPermissionAsked = true
                host.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 4710)
            }
            pollRadios(now, wantWifi, wantBt && btGranted)
            val wifiEnabled = wantWifi && radioWifiEnabled
            wifi.visibility = if (wifiEnabled) View.VISIBLE else View.GONE
            if (wifiEnabled) wifi.level = radioWifiLevel
            val btOn = wantBt && btGranted && radioBluetoothOn
            bluetooth.visibility = if (btOn) View.VISIBLE else View.GONE
        } else {
            wifi.visibility = View.GONE
            bluetooth.visibility = View.GONE
        }
        updateCloud(now)
        updateRoms(now)
        for (group in listOf(left, right)) {
            group.visibility = if ((0 until group.childCount)
                    .any { group.getChildAt(it).visibility == View.VISIBLE }) View.VISIBLE else View.GONE
        }
    }

    /**
     * The cloud-saves icon (CloudStatusHub, written by the sync code on its network thread).
     * Hidden while sync is OFF or no server is set; otherwise (CloudIndicator, T6):
     * dots filling in while something moves or is still owed, a check, a cross (errors or a refused login), the
     * cloud-off glyph (no network or server unreachable: a cloud with a slash), an exclamation mark (something waits
     * for the player), or a plain cloud (Manual: not sent yet). Reads one state in memory: no IO.
     */
    private fun updateCloud(now: Long) {
        val state = CloudStatusHub.indicator()
        if (state == CloudIndicator.HIDDEN) {
            cloud.visibility = View.GONE
            return
        }
        cloud.glyph = when (state) {
            CloudIndicator.SYNCING -> StatusGlyph.CLOUD_SYNCING
            CloudIndicator.ERROR -> StatusGlyph.CLOUD_ERROR
            CloudIndicator.UNREACHABLE -> StatusGlyph.CLOUD_UNREACHABLE
            CloudIndicator.ATTENTION -> StatusGlyph.CLOUD_ATTENTION
            CloudIndicator.NOT_SENT -> StatusGlyph.CLOUD_PLAIN
            else -> StatusGlyph.CLOUD_DONE
        }
        // Syncing: 0..3 dots lit, one step every 250 ms (the 100 ms pulse redraws it).
        cloud.level = if (state == CloudIndicator.SYNCING) ((now / 250L) % 4L).toInt()
            else StatusGlyph.MAX_LEVEL
        cloud.visibility = View.VISIBLE
    }

    /**
     * The ROM Sync icon (RomStatusHub, written by the transfer thread): hidden when idle, a down arrow with a
     * filling bar while downloading, an up arrow while uploading, an arrow with dots while the server is checked,
     * a pause bar while paused or waiting, a cross after a failure until the Transfers page is opened. Reads
     * volatile copies: no IO here; the queue is looked at once a second on the worker.
     */
    private fun updateRoms(now: Long) {
        RomStatusHub.checking = RomRuntime.checking.get() > 0
        if (now - lastRomPoll >= 1000L && romBusy.compareAndSet(false, true)) {
            lastRomPoll = now
            try {
                worker.execute {
                    try {
                        RomStatusHub.work = RomRuntime.work(host.applicationContext)
                    } finally {
                        romBusy.set(false)
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                romBusy.set(false) // closing
            }
        }
        val state = RomStatusHub.indicator()
        if (state == RomIndicator.HIDDEN) {
            roms.visibility = View.GONE
            return
        }
        roms.glyph = when (state) {
            RomIndicator.UPLOADING -> StatusGlyph.ROM_UP
            RomIndicator.CHECKING -> StatusGlyph.ROM_CHECKING
            RomIndicator.PAUSED -> StatusGlyph.ROM_PAUSED
            RomIndicator.FAILED -> StatusGlyph.ROM_FAILED
            else -> StatusGlyph.ROM_DOWN
        }
        roms.level = when (state) {
            RomIndicator.DOWNLOADING -> RomStatusHub.barLevel()
            RomIndicator.CHECKING -> ((now / 250L) % 4L).toInt()
            else -> StatusGlyph.MAX_LEVEL
        }
        roms.visibility = View.VISIBLE
    }

    private companion object {
        /** WifiInfo's "no signal reading". */
        const val INVALID_RSSI = -127
        const val STOPPED_ALPHA = 0.4f
        /** Between the icons and the clock or battery sharing their line. */
        const val SHARED_GAP = 10f
        /** The icons' square, in canvas pixels. */
        const val ICON = 20f
    }
}

/**
 * Line icons on a 24px grid, stroked with the weight of the footer clock and
 * battery. A faint offset shadow keeps the white glyph legible on a pale
 * wallpaper. Neither colour changes when the shelf switches Dark/Light.
 * Only the Wi-Fi glyph has a level: unlit arcs are drawn at 15%, unshadowed.
 */
internal class StatusGlyph(context: Context, glyph: Glyph) : View(context) {
    /** Stroked paths, filled paths, and the minimum level each one needs. */
    class Glyph(val strokes: List<Pair<String, Int>>, val fills: List<Pair<String, Int>>) {
        internal val strokePaths = strokes.map { (d, l) -> PathParser.createPathFromPathData(d) to l }
        internal val fillPaths = fills.map { (d, l) -> PathParser.createPathFromPathData(d) to l }
    }

    /** The picture; the cloud icon swaps it as its state changes. */
    var glyph: Glyph = glyph
        set(value) {
            if (field !== value) { field = value; invalidate() }
        }

    var level = MAX_LEVEL
        set(value) {
            if (field != value) { field = value; invalidate() }
        }
    /** Black, shadowless, on a light console bar (icons on the bar). */
    var darkInk = false
        set(value) {
            if (field != value) { field = value; invalidate() }
        }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.save()
        canvas.scale(width / 24f, height / 24f)
        if (darkInk) {
            layer(canvas, Color.BLACK, 1f, STROKE)
        } else {
            canvas.save()
            canvas.translate(0f, SHADOW_DY)
            layer(canvas, Color.BLACK, SHADOW_ALPHA, STROKE + SHADOW_SPREAD, shadow = true)
            canvas.restore()
            layer(canvas, Color.WHITE, 1f, STROKE)
        }
        canvas.restore()
    }

    private fun layer(canvas: Canvas, color: Int, opacity: Float, stroke: Float,
                      shadow: Boolean = false) {
        ink.color = color
        ink.strokeWidth = stroke
        // Unlit arcs: faint and shadowless, so the lit ones stand out on a
        // busy wallpaper (Andrew 2026-11-28: weak Wi-Fi was hard to read).
        fun alpha(minLevel: Int) = when {
            level >= minLevel -> (255 * opacity).roundToInt()
            shadow -> 0
            else -> (255 * opacity * INACTIVE).roundToInt()
        }
        ink.style = Paint.Style.STROKE
        for ((path, minLevel) in glyph.strokePaths) {
            ink.alpha = alpha(minLevel)
            canvas.drawPath(path, ink)
        }
        // The shadow of a filled dot is spread like a stroke.
        ink.style = if (color == Color.BLACK) Paint.Style.FILL_AND_STROKE else Paint.Style.FILL
        ink.strokeWidth = stroke - STROKE
        for ((path, minLevel) in glyph.fillPaths) {
            ink.alpha = alpha(minLevel)
            canvas.drawPath(path, ink)
        }
    }

    companion object {
        const val MAX_LEVEL = 4
        private const val STROKE = 1.9f
        private const val SHADOW_DY = 0.9f
        private const val SHADOW_SPREAD = 0.9f
        private const val SHADOW_ALPHA = 0.38f
        private const val INACTIVE = 0.15f

        private fun dot(x: Float, y: Float, r: Float) =
            "M$x ${y - r}a$r $r 0 1 1 0 ${2 * r}a$r $r 0 1 1 0 ${-2 * r}Z"

        val WIFI = Glyph(
            strokes = listOf(
                "M2.99 8.95A13.2 13.2 0 0 1 21.01 8.95" to 3,
                "M5.93 12.09A8.9 8.9 0 0 1 18.07 12.09" to 2,
                "M8.86 15.24A4.6 4.6 0 0 1 15.14 15.24" to 1
            ),
            fills = listOf(dot(12f, 18.6f, 1.7f) to 1)
        )
        val BLUETOOTH = Glyph(
            // Sits on the Wi-Fi dot's baseline rather than the grid centre.
            strokes = listOf("M7.2 9.4L16.6 16.4L12 20V5.6L16.6 9.2L7.2 16.2" to 0),
            fills = emptyList()
        )
        val MOON = Glyph(
            strokes = listOf("M17.9 14.6A7.1 7.1 0 1 1 10.2 5.1A5.6 5.6 0 0 0 17.9 14.6Z" to 0),
            fills = emptyList()
        )
        val SYNC = Glyph(
            strokes = listOf(
                "M5.6 11A6.6 6.6 0 0 1 16.9 7.1L18.4 8.6" to 0,
                "M18.4 4.9V8.6H14.7" to 0,
                "M18.4 13A6.6 6.6 0 0 1 7.1 16.9L5.6 15.4" to 0,
                "M5.6 19.1V15.4H9.3" to 0
            ),
            fills = emptyList()
        )
        val SYNCTHING = Glyph(
            strokes = listOf(
                "M5.4 12a6.6 6.6 0 1 0 13.2 0a6.6 6.6 0 1 0 -13.2 0" to 0,
                "M12 12L12 5.4M12 12L17.7 15.3M12 12L6.3 15.3" to 0
            ),
            fills = listOf(
                dot(12f, 5.4f, 2.1f) to 0, dot(17.7f, 15.3f, 2.1f) to 0,
                dot(6.3f, 15.3f, 2.1f) to 0, dot(12f, 12f, 1.5f) to 0
            )
        )
        // ROM Sync icons (WP-12). The download arrow sits over a four-segment bar that fills with the file's
        // progress (levels 1..4; unlit segments are drawn faint like the Wi-Fi arcs).
        val ROM_DOWN = Glyph(
            strokes = listOf(
                "M12 3.5V13.5M7.5 9.2L12 13.7L16.5 9.2" to 0,
                "M4.5 19.5H7.7" to 1, "M8.7 19.5H11.7" to 2, "M12.7 19.5H15.7" to 3, "M16.7 19.5H19.5" to 4
            ),
            fills = emptyList()
        )
        val ROM_UP = Glyph(
            strokes = listOf("M12 20.5V10.5M7.5 14.8L12 10.3L16.5 14.8" to 0, "M4.5 4.5H19.5" to 0),
            fills = emptyList()
        )
        /** The server is being checked: the arrow, and dots that light up like the cloud's in place of the bar. */
        val ROM_CHECKING = Glyph(
            strokes = listOf("M12 3.5V13.5M7.5 9.2L12 13.7L16.5 9.2" to 0),
            fills = listOf(dot(7f, 19f, 1.3f) to 1, dot(12f, 19f, 1.3f) to 2, dot(17f, 19f, 1.3f) to 3)
        )
        val ROM_PAUSED = Glyph(
            strokes = listOf("M9 5.5V18.5M15 5.5V18.5" to 0),
            fills = emptyList()
        )
        val ROM_FAILED = Glyph(
            strokes = listOf("M6.5 6.5L17.5 17.5M17.5 6.5L6.5 17.5" to 0),
            fills = emptyList()
        )
        // Cloud-saves icon (Feather's cloud outline on the 24 grid) with one mark inside.
        private const val CLOUD = "M18 10h-1.26A8 8 0 1 0 9 20h9a5 5 0 0 0 0-10z"
        /** Three dots light up one after the other (level 1..3). */
        val CLOUD_SYNCING = Glyph(
            strokes = listOf(CLOUD to 0),
            fills = listOf(dot(8f, 15.6f, 1.2f) to 1, dot(12f, 15.6f, 1.2f) to 2, dot(16f, 15.6f, 1.2f) to 3)
        )
        /** Nothing inside: Manual, and something here has not been sent. */
        val CLOUD_PLAIN = Glyph(strokes = listOf(CLOUD to 0), fills = emptyList())
        val CLOUD_DONE = Glyph(
            strokes = listOf(CLOUD to 0, "M8.9 15.2L11.2 17.5L15.4 12.9" to 0),
            fills = emptyList()
        )
        /** Cross inside the cloud: the server answered but refused, or the last sync had errors. */
        val CLOUD_ERROR = Glyph(
            strokes = listOf(CLOUD to 0, "M9.4 12.2L14.6 17.4M14.6 12.2L9.4 17.4" to 0),
            fills = emptyList()
        )
        /** Feather's "cloud-off": the cloud broken by a slash, the server could not be reached. */
        val CLOUD_UNREACHABLE = Glyph(
            strokes = listOf(
                "M22.61 16.95A5 5 0 0 0 18 10h-1.26a8 8 0 0 0-7.05-6M5 5a8 8 0 0 0 4 15h9a5 5 0 0 0 1.7-.3" to 0,
                "M1 1L23 23" to 0
            ),
            fills = emptyList()
        )
        /** Exclamation mark: something waits for the player (Library > Saves > Cloud Saves). */
        val CLOUD_ATTENTION = Glyph(
            strokes = listOf(CLOUD to 0, "M12.5 11.6V15" to 0),
            fills = listOf(dot(12.5f, 17.5f, 1.15f) to 0)
        )
        val TROPHY = Glyph(
            strokes = listOf(
                "M8 4.8H16V10A4 4 0 0 1 8 10Z" to 0,
                "M8 6.6H5.4V7.6A3 3 0 0 0 8.4 10.6" to 0,
                "M16 6.6H18.6V7.6A3 3 0 0 1 15.6 10.6" to 0,
                "M12 14V17" to 0,
                "M8.6 19.2H15.4" to 0
            ),
            fills = emptyList()
        )
    }
}
