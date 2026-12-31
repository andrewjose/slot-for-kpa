package fyi.slot.konkr

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioTimestamp
import android.media.PlaybackParams
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.SystemClock
import android.os.BatteryManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.IntentFilter
import android.provider.MediaStore
import android.util.AtomicFile
import java.security.MessageDigest
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import android.content.Intent
import android.content.ActivityNotFoundException
import android.graphics.Color
import android.graphics.Bitmap
import android.widget.ImageView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.EditText
import android.net.Uri
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import java.net.Inet4Address
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import android.provider.DocumentsContract
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.Choreographer
import android.os.Bundle
import fyi.slot.konkr.sync.android.SyncNowUi
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotNoticeBanner
import fyi.slot.konkr.ui.Notice
import fyi.slot.konkr.ui.NoticeKind
import fyi.slot.konkr.ui.ShellNotices
import fyi.slot.konkr.ui.CopyCounts
import fyi.slot.konkr.ui.Emulator
import fyi.slot.konkr.ui.RaSignInForm
import fyi.slot.konkr.ui.RomFolderState
import fyi.slot.konkr.ui.ShellPages
import fyi.slot.konkr.ui.ShellText
import fyi.slot.konkr.ui.SlotAsk
import fyi.slot.konkr.ui.SlotPageHost
import fyi.slot.konkr.ui.VersionRow
import fyi.slot.konkr.ui.toast
import fyi.slot.konkr.saves.LaunchWindow
import fyi.slot.konkr.saves.android.SaveBackupsCloud
import fyi.slot.konkr.saves.android.SaveUi
import fyi.slot.konkr.roms.RomTransferGate
import fyi.slot.konkr.saves.android.LibraryCache
import fyi.slot.konkr.roms.android.RomDeleteUi
import fyi.slot.konkr.roms.android.RomUi
import fyi.slot.konkr.saves.cloud.CloudRuns
import fyi.slot.konkr.saves.cloud.android.CloudUi
import fyi.slot.konkr.setup.SetupFolder
import fyi.slot.konkr.setup.android.SetupUi
import fyi.slot.konkr.saves.cloud.android.LaunchGo
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** Android owns EGL, lifecycle and physical input; Rust owns Slot rendering. */
open class MainActivity : Activity() {
    // dp/sp follow the screen height so Android screens keep the KONKR's look.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        SlotUi.panelDensityOverride(newBase)?.let(::applyOverrideConfiguration)
    }

    companion object {
        /** MENU > Keep Screen On, for slot.'s other windows. */
        @Volatile internal var keepScreenOn = false
        /** A next pass this close still counts as running. */
        private const val LABELS_SOON_MS = 5_000L
        private const val LABELS_UNVALIDATED_RECHECK_MS = 60_000L
        init { System.loadLibrary("slot_android") }
        private const val TAG = "SlotKonkr"
        /** [followSaveNames] again when a cloud run was under way. */
        private const val NAMES_AGAIN_MS = 10_000L
        // Same bits as slot_retro::sensors.
        private const val SENSOR_ACCELEROMETER = 1
        private const val SENSOR_GYROSCOPE = 2
        private const val SENSOR_LIGHT = 4
        private const val FOLDER_REQUEST = 4701
        private const val BIOS_REQUEST = 4702
        // 4703 / 4704 and 4720..4731: save and save state folders (SaveFolders).
        private const val THEME_REQUEST = 4705
        private const val WALLPAPER_REQUEST = 4706
        private val WALLPAPER_TARGET_NAME = Regex("[A-Za-z]{1,16}\\.png")
        private const val LABEL_REQUEST = 4707
        private const val STUDIO_PICTURE_REQUEST = 4712
        private const val PREFS = "slot_konkr_library"
        /** The notice topic of a copy to a newly chosen save folder. */
        private const val FOLDER_COPY = "folder-copy"
        private const val ROM_ROOT = "rom_root_uri"
        private const val BIOS_ROOT = "bios_root_uri"
        private const val SAVE_ROOT = SaveFolders.SAVE_ROOT
        private const val SHARE_GBA_SAVES = "share_gba_saves"
        /** The version that told of saves under a coded name (Clean Up Save Names). */
        private const val OLD_NAMES_TOLD = "old_save_names_told"
        private const val STATE_ROOT = SaveFolders.STATE_ROOT
        private const val ROM_CACHE_NAME = "rom-library-cache-v1.json"
        private const val ROM_CACHE_SCHEMA = 1
        private const val ROM_CACHE_MAX_BYTES = RomLibrary.CACHE_MAX_BYTES
        private val BUTTONS = setOf(
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1,
            KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_SELECT,
            KeyEvent.KEYCODE_BUTTON_MODE,
            // Stick clicks: Boktai's sun, like mGBA's R3 / L3.
            KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR
        )
        private val DPAD_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN
        )
    }

    external fun nativeSurfaceCreated(): Boolean
    external fun nativeSurfaceChanged(width: Int, height: Int)
    external fun nativeSetPanelSize(width: Int, height: Int)
    external fun nativeSetDevice(name: String, model: String)
    external fun nativeDrawFrame(vsyncFrameNs: Long)
    // Beta9 optional actual display present timestamp via EGL. Read-only.
    external fun nativeEglPresentationReset()
    external fun nativeEglPresentationTick(pressedNs: Long)
    external fun nativeEglPresentationReport(): String
    external fun nativeKey(code: Int, pressed: Boolean)
    /** A key of a controller: Settings > Controls picks its port and button. */
    external fun nativePadKey(device: Int, code: Int, pressed: Boolean, stick: Boolean)
    external fun nativePadAnalog(device: Int, lx: Float, ly: Float, rx: Float, ry: Float)
    /** Every controller connected now, as [{"id","name","fp"}]. */
    external fun nativeControllers(json: String)
    external fun nativeSetBundledBios(present: Boolean)
    /** Directory of the bundled koko shader set (personal build), or null when there is none. */
    external fun nativeSetShaderRoot(path: String?)
    external fun nativeResetInput()
    external fun nativeExternalReturn()
    external fun nativePerformanceStats(): String?
    external fun nativeEmulationDiagnostics(): String?
    external fun nativeShelfIndicatorFlags(): Int
    external fun nativeSetShelfStatus(code: Int)
    external fun nativeSetScanProgress(done: Int, total: Int)
    external fun nativeSetLibrary(json: String): Int
    external fun nativeConfigure(dataDir: String, libraryDir: String,
        isRetroidPocketClassic: Boolean)
    external fun nativePollLaunchUri(): String?
    external fun nativePollHandoff(): String?
    /** The Save Backups menu's game (JSON: uri, platform, core, file, playing), once (UI action 58). */
    external fun nativePollSaveMenu(): String?
    external fun nativePollShellPage(): String?
    external fun nativeGameReady(uri: String, path: String)
    external fun nativeGameError(uri: String, message: String)
    external fun nativeExitGame()
    external fun nativeSuspend()
    /** Audio focus for the game: 0 lost / headphones pulled, 1 lost for a
     *  moment, 2 back (native pauses into the game menu, and plays on
     *  after a passing loss). */
    external fun nativeAudioFocus(change: Int)
    external fun nativeIsPlaying(): Boolean
    /** A lower-screen panel button (LowerScreenPanel; native TOUCH_ACTIONS). */
    external fun nativeTouchAction(action: Int, pressed: Boolean)
    /** The lower screen as a mouse or light gun (pointer_input.rs). */
    external fun nativePointerMode(mode: Int)
    external fun nativePointerMotion(dx: Int, dy: Int)
    external fun nativePointerAim(x: Int, y: Int, offscreen: Boolean)
    external fun nativePointerButtons(buttons: Int)
    external fun nativePointerAvailable(): Int
    /** Settings > Gameplay > Lower Screen (Thor). */
    external fun nativeLowerScreenEnabled(): Boolean
    private val lowerScreen by lazy { LowerScreenPanel(this) }
    external fun nativeCarouselQuiet(): Boolean
    external fun nativeWarmRomCandidate(): String?
    external fun nativeCanRefreshLibrary(): Boolean
    external fun nativeAudioClockCounters(): LongArray
    external fun nativeAudioSampleRate(): Int
    // RETROARCH pacing: panel refresh (mHz) and AudioTrack fill for rate control.
    external fun nativeSetDisplayRefresh(millihz: Int)
    external fun nativeSetMaxRefresh(millihz: Int)
    external fun nativeHighRefreshWanted(): Boolean
    external fun nativeSetAudioOutputDepth(queuedFrames: Int, capacityFrames: Int)
    external fun nativeAudioQueuedShorts(): Int
    external fun nativeSetMgbaLinkRecoveryEnabled(enabled: Boolean)
    external fun nativeDisplaySyncEnabled(): Boolean
    // Frame Pacing NATIVE: the game wants the swap-paced loop (RetroArch's own).
    external fun nativeRaSwapLoop(): Boolean
    external fun nativeAudioSpeedPermille(): Int
    // 0 muted, 1 Android stretch, 2 raised pitch, 3 slot's stretch. True: mode 3 overran.
    external fun nativeFastAudioMode(mode: Int): Boolean
    external fun nativeFfAudioState(): Int
    external fun nativeReadAudioInto(samples: ShortArray): Int
    external fun nativePollMessage(): String?
    external fun nativePollRaNotice(): String?
    external fun nativeRaStatus(): String?
    external fun nativeRaNetworkAvailable()
    external fun nativeRaAccountConfigured()
    external fun nativeRaPrefetchHash(hash: String, console: Int)
    external fun nativeRaFlushReady(): Boolean
    external fun nativeRaStopReady(): Boolean
    external fun nativeSystemStatus(clock: String, batteryPercent: Int, charging: Boolean)
    external fun nativePollUiAction(): Int
    external fun nativeResetSettings()
    external fun nativeTakeScreenshot(): ByteArray?
    external fun nativeUpdateStatus(status: Int, installed: String, available: String, automatic: Boolean)
    external fun nativeReloadVisualAssets()
    external fun nativePollCartLabelUri(): String?
    external fun nativeWallpaperTarget(): String?
    external fun nativeReloadCartLabel(uri: String)
    /** An automatic label was saved: the shelf redraws that cart on its render workers (cheap, no GL-thread decode). */
    external fun nativeLabelChanged(uri: String)
    private external fun nativeAppsChanged()
    /** The SELECT menu's R1: the game whose label to rescrape, as JSON {"uri","platform"}, once. */
    external fun nativePollRescrape(): String?
    /** The SELECT menu's L1: the game to delete from this device, as JSON {"uri","platform"}, once. */
    external fun nativePollDeleteRom(): String?
    external fun nativeStudioArt(uri: String, real: ByteArray?, logo: ByteArray?, kind: Int, name: String)
    external fun nativePollCartSfx(): Int
    external fun nativePollRumbleStrength(): Int
    external fun nativeSensorsAvailable(mask: Int)
    external fun nativeSensorsWanted(): Int
    external fun nativeSensorEvent(sensor: Int, x: Float, y: Float, z: Float, timestampNs: Long)
    external fun nativeCoreForUri(uri: String): String
    /** The name a ROM's saves go by: its file stem, with a tag when another system ([Systems.saveSystem])
     *  has that name in the same folders. `core`: a RetroArch core folder. Null only when the native side
     *  cannot make the string. A launch asks this; it remembers. */
    external fun nativeSaveStem(storage: String, core: String, system: String, uri: String, stem: String): String?
    /** [nativeSaveStem] without remembering anything. For the save library (backups, export,
     *  import): only a launch registers. */
    external fun nativeSaveStemPeek(storage: String, core: String, system: String, uri: String, stem: String): String?
    /** After a scan: slot.'s own files of an older version get the save name's id (save_names.rs `rekey`); how
     *  many games had some, -1 on an error. `libraryJson`: AndroidSaves.namesJson. */
    external fun nativeSaveNamesRekey(storage: String, libraryJson: String): Int
    /** After a scan: a cart that stands for a copy now takes over the copy's core, options, label and shell where it
     *  has none (library.rs `take_over`). `pairsJson`: [[shown, copy]]. */
    external fun nativeCopiesTakenOver(storage: String, pairsJson: String)
    /** Library > Saves > Clean Up Save Names, step 1: a JSON array of the saves that still have a "Name [hash]"
     *  name of an older version. Never writes. */
    external fun nativeSaveNamesPlan(storage: String, libraryJson: String): String
    /** Step 2: edits SaveNames.tsv for fixes whose files the caller already copied; returns the changed URIs. */
    external fun nativeSaveNamesApply(storage: String, fixesJson: String): String
    external fun nativePollSaveFlush(): String?
    external fun nativeSetShareSaves(enabled: Boolean)
    /** Share Core Saves (not GBA): "" or the other core whose save moved on too. */
    external fun nativeShareConflict(saves: String, stem: String, core: String, ext: String, rom: String): String
    external fun nativeShareResolve(saves: String, stem: String, core: String, ext: String, rom: String,
                                    keepOther: Boolean): Boolean
    external fun nativeSetNextResumeMode(mode: Int)
    // The renderer requests LAN only when Host/Join is selected. It never
    // touches WifiManager, Android UI or permissions from the GL thread.
    external fun nativeLinkPeerRomDecision(choice: Int)
    external fun nativeLinkPeerLabel(): String?
    // Internet Multiplayer: the room-code message to hand to the share sheet.
    external fun nativeLinkShareText(): String?
    external fun nativeLinkNetworkReady(ipv4: String)
    external fun nativeLinkNetworkError(reason: String)
    external fun nativeLinkNeedsMulticast(): Boolean
    external fun nativeLinkActive(): Boolean

    private var pendingCartLabelUri: String? = null
    private lateinit var cartSounds: CartSounds
    private val scanner = Executors.newSingleThreadExecutor()
    /** `key` is the ROM folders' layout (RomFolders.layoutKey). */
    private data class PendingLibraryIndex(
        val key: String, val json: String, val prepared: String,
        val serial: Int, val quiet: Boolean,
        /** The ROM folder was over slot.'s bounds: some games were skipped. */
        val partial: Boolean = false
    )
    private var pendingLibraryIndex: PendingLibraryIndex? = null
    private lateinit var taskIndicators: SlotShelfTaskIndicators
    private lateinit var libraryRefreshIndicator: SlotLibraryRefreshIndicator
    private lateinit var autoLabelIndicator: SlotAutoLabelIndicator
    private val raLoginWorker = Executors.newSingleThreadExecutor()
    private val screenshotWorker = Executors.newSingleThreadExecutor()
    private val raSmartWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "slot-ra-smart-cache").apply { priority = Thread.MIN_PRIORITY }
    }
    private val raSmartRunning = AtomicBoolean(false)
    private val gameLoader = Executors.newSingleThreadExecutor()
    // Optional I/O must never delay a real ROM launch or pending save exports.
    private val romWarmWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-kpa-rom-warm").apply { priority = Thread.MIN_PRIORITY }
    }
    private val warmedCandidate = java.util.concurrent.atomic.AtomicReference<String?>(null)
    /** Cart Studio's art requests: one cart's real label and logo at a time. */
    private val studioArtWorker = Executors.newSingleThreadExecutor()
    private val autoLabelsWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-kpa-auto-labels").apply { priority = Thread.MIN_PRIORITY }
    }
    private val autoLabelsRunning = AtomicBoolean(false)
    private val autoLabelsRestartRequested = AtomicBoolean(false)
    /** The network was away since the last pass: what failed on it is tried again at once. */
    private val autoLabelsNetworkLost = AtomicBoolean(false)
    /** Back in front or a network seen: what found no network is tried at once. */
    private val autoLabelsRetryOffline = AtomicBoolean(false)
    /** One next pass at a time, however many things start one in between. */
    private val autoLabelsAgain = Runnable { startAutoCartLabels(LabelPassGate.Reason.TIMER) }
    /** No pass without a reason: the network's callbacks come in bursts. */
    private val autoLabelGate = LabelPassGate()
    private val autoLabelsRefused = Runnable { autoLabelGate.takeRefused()?.let { startAutoCartLabels(it) } }
    /** Labels saved before this run of passes, for its "N LABELS ADDED". */
    @Volatile private var autoLabelsChainBase = -1
    /** Last pulse's game state: leaving a game resumes the label passes. */
    private var autoLabelsWasPlaying = false
    // Fresh automatic labels, once per cart, handed to the shelf a few per UI
    // pulse (nativeLabelChanged only marks the cart's face stale; the redraw
    // happens on the render workers). See docs/late-labels.md.
    private val autoLabelUpdates = LabelPublishQueue()
    private val activeTargets = ConcurrentHashMap<String, RetroArchStorage.Target>()
    /** elapsedRealtime of the last launch step (queued, then prepared) until the game is
     *  PLAYING, else 0. Import and restore wait while it is recent ([LaunchWindow]).
     *  activeTargets cannot say this: it keeps the last game after eject (save exports). */
    @Volatile private var launchPreparingAt = 0L
    /** A check before a launch runs or its question is open: that can take longer than [LaunchWindow] allows. */
    @Volatile private var launchChecking = false
    /** The [launchPreparingAt] of a launch that never reached PLAYING and was given up. UI thread. */
    private var launchGivenUp = 0L
    /**
     * Games playing without their folders (one couldn't be read), by uri: nothing is copied for them. [saveIsHere]:
     * they have no save folder, only the states folder failed.
     */
    private val folderlessGames = ConcurrentHashMap<String, Folderless>()
    private class Folderless(val core: String, val saveIsHere: Boolean)
    /** Exports of an eject or a sleep that are queued: their uploads are still to come. */
    private val leavingExports = AtomicInteger()

    /** elapsedRealtime the GL thread entered the frame it is in, 0 between frames. */
    @Volatile private var frameSince = 0L

    /** A game is loaded or on its way. Any thread. */
    private fun launchBusy(): Boolean = launchChecking ||
        LaunchWindow.busy(nativeIsPlaying(), launchPreparingAt, SystemClock.elapsedRealtime(), frameSince = frameSince)

    /** On the game loader: the launch goes on, however long [step] takes. */
    private fun <T> launchStep(step: () -> T): T {
        launchChecking = true
        try {
            return step()
        } finally {
            launchPreparingAt = SystemClock.elapsedRealtime()
            launchChecking = false
        }
    }

    /** One check before a launch. An error means START. */
    private fun launchCheck(what: String, check: () -> LaunchGo): LaunchGo = launchStep {
        try {
            check()
        } catch (error: Exception) {
            Log.w(TAG, "$what skipped", error)
            LaunchGo.START
        }
    }
    private val uiHandler = Handler(Looper.getMainLooper())
    /** Export / Import Saves, Save Backups, restore on launch, saves next to the games (saves/). */
    private val saveUi by lazy {
        SaveUi(this, gameLoader, uiHandler,
            { launchBusy() },
            { nativeCoreForUri(it) },
            { dir, core, system, uri, stem -> nativeSaveStemPeek(dir, core, system, uri, stem) },
            { json -> nativeSaveNamesPlan(filesDir.absolutePath, json) },
            { json -> nativeSaveNamesApply(filesDir.absolutePath, json) })
    }
    /** Cloud Saves (3.0.17 G): the page, the check before a launch, the push after an eject
     *  and the sync after a library scan. Never syncs while a game runs or launches. */
    private val cloudUi by lazy {
        CloudUi(this, gameLoader, uiHandler,
            { launchBusy() },
            saveUi,
            gameRuns = { LaunchWindow.over(nativeIsPlaying(), launchChecking) },
            pauseGame = { pause -> nativeAudioFocus(if (pause) 1 else 2) },
            ejectGame = { nativeExitGame() })
    }

    /** ROM Sync (WP-12): the settings page, the Server Library entry, Clean Up ROMs, the hooks and the status icon. */
    private val romUi by lazy {
        RomUi(this, gameLoader, uiHandler,
            { launchBusy() },
            cloudUi.prefs,
            { romRoots() },
            { scanLibrary(romRoots(), quiet = true) },
            { cloudUi.showPage() },
            chooseRomFolder = { openRomFolderPicker() })
    }
    /** MENU > Sync Now: saves, save states and ROMs in one run. */
    private val syncNow by lazy { SyncNowUi(this, cloudUi, romUi, uiHandler) { nativeIsPlaying() } }
    /** The SELECT menu's L1: deletes a game's files from this device, after asking. */
    private val romDeleteUi by lazy {
        RomDeleteUi(this, romUi,
            index = { lastIndex() },
            isPlaying = { launchBusy() },
            hasUnsentSave = { cloudUi.hasUnsentSave(it) },
            rescan = { scanLibrary(romRoots(), quiet = true) })
    }
    /** Guided setup from the server: its pages, over Cloud Saves' account and ROM Sync's queue. */
    private val setupUi by lazy {
        SetupUi(this, uiHandler, cloudUi, romUi,
            romFolder = {
                val all = getSharedPreferences(PREFS, MODE_PRIVATE).getString(ROM_ROOT, null)
                SetupFolder(all != null, all != null && canReadFolder(all))
            },
            anyRomFolder = { romRoots().isNotEmpty() },
            chooseRomFolder = { openRomFolderPicker() },
            libraryBusy = { pendingLibraryIndex != null || scanSerial.get() != libraryReadySerial })
    }
    /** The last scan whose library is stored ([libraryReady]). */
    @Volatile private var libraryReadySerial = 0
    /** [romUi] has started (its hooks are set): the triggers before that are its own start check. */
    private var romStarted = false

    // Audio focus while a game is in (review 2026-11-29): a call, another
    // app's audio or pulled headphones pause the game instead of playing
    // over them.
    private val audioManager by lazy { getSystemService(android.media.AudioManager::class.java) }
    private val audioFocusRequest by lazy {
        android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setOnAudioFocusChangeListener({ change -> onAudioFocusChange(change) }, uiHandler)
            .build()
    }
    @Volatile private var holdsAudioFocus = false
    /** Asked for once for this game (or since the last return to slot.). */
    private var audioFocusTaken = false
    private var noisyRegistered = false
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY) nativeAudioFocus(0)
        }
    }

    private fun onAudioFocusChange(change: Int) {
        when (change) {
            android.media.AudioManager.AUDIOFOCUS_LOSS -> {
                holdsAudioFocus = false
                nativeAudioFocus(0)
            }
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> nativeAudioFocus(1)
            android.media.AudioManager.AUDIOFOCUS_GAIN -> nativeAudioFocus(2)
            // LOSS_TRANSIENT_CAN_DUCK: Android lowers the game; play on.
        }
    }

    private fun takeAudioFocus() {
        audioFocusTaken = true
        if (holdsAudioFocus) return
        holdsAudioFocus = try {
            audioManager?.requestAudioFocus(audioFocusRequest) ==
                android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (error: Exception) { Log.w(TAG, "Audio focus not taken", error); false }
    }

    private fun releaseAudioFocus() {
        audioFocusTaken = false
        if (!holdsAudioFocus) return
        holdsAudioFocus = false
        try { audioManager?.abandonAudioFocusRequest(audioFocusRequest) } catch (_: Exception) {}
    }
    private val slotUpdater: SlotUpdater by lazy {
        SlotUpdater(this) { status, version ->
            if (!isDestroyed) {
                val automatic = getSharedPreferences("slot-updater-v1", MODE_PRIVATE)
                    .getBoolean("enabled", true)
                nativeUpdateStatus(status,
                    packageManager.getPackageInfo(packageName, 0).versionName.orEmpty(),
                    version, automatic)
            }
        }
    }
    private val audioRunning = AtomicBoolean(false)
    // Each AudioTrack worker owns a unique generation; a stopped or crashed
    // worker must never resume because a newer game has set audioRunning=true.
    private val audioWorkerGeneration = AtomicInteger(0)
    private val audioRetryNotBeforeMs = java.util.concurrent.atomic.AtomicLong(0L)
    // A single pending wakeup is enough. GLSurfaceView never waits for audio.
    private var lastEmulationReportPollAt = 0L
    @Volatile private var diagnosticAudioUnderruns = 0
    // Prevent an empty-read 8ms sleep from missing a freshly produced frame.
    private val audioFrameSignal = java.util.concurrent.Semaphore(0)
    // Invoked on GLSurfaceView's GL thread after a real core frame has
    // queued PCM but BEFORE Run-Ahead's speculative frames and GLES
    // presentation, so the audio worker can write during them.
    private val earlyPcmWakes = AtomicInteger(0)
    @Suppress("unused")
    private fun onNativePcmReady() {
        if (audioRunning.get() && audioFrameSignal.availablePermits() == 0) {
            audioFrameSignal.release()
            earlyPcmWakes.incrementAndGet()
        }
    }
    private val vibrator by lazy { getSystemService(VIBRATOR_SERVICE) as? Vibrator }
    private var lastRumbleAt = 0L
    // Tilt, gyro and solar cartridges: the core switches sensors on and
    // Android listens only while it wants them, like RetroArch.
    private val sensorManager by lazy { getSystemService(SENSOR_SERVICE) as? SensorManager }
    private val sensorTypes = listOf(
        SENSOR_ACCELEROMETER to Sensor.TYPE_ACCELEROMETER,
        SENSOR_GYROSCOPE to Sensor.TYPE_GYROSCOPE,
        SENSOR_LIGHT to Sensor.TYPE_LIGHT,
    )
    private var sensorsListening = 0
    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val sensor = sensorTypes.firstOrNull { it.second == event.sensor.type }?.first ?: return
            val v = event.values
            // Differentiate motion using the sample time, not the UI thread's
            // delivery time: Android can deliver several readings together.
            nativeSensorEvent(sensor, v[0], v.getOrElse(1) { 0f }, v.getOrElse(2) { 0f }, event.timestamp)
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
    }
    @Volatile private var resumed = false
    private val raSmartForeground = java.lang.Object()
    private var carouselDozing = false
    private var lastCarouselHeartbeat = 0L
    // A key may still be queued for the GL thread while the shelf reports
    // quiet: keep rendering every frame until the engine has consumed it.
    private var carouselAwakeUntil = 0L
    private var returnFromSlotChild = false
    private lateinit var performanceHud: TextView
    private lateinit var shelfStatus: SlotStatusIndicators
    private var lastPerfPoll = 0L
    @Volatile private var displaySyncApplied = false
    // Frame Pacing NATIVE: render continuously and let the blocking buffer
    // swap pace the core, as RetroArch does.
    @Volatile private var raSwapLoopApplied = false
    // Last D-pad hat position (-1, 0, 1) of each controller reporting one.
    private val hats = HashMap<Int, IntArray>()
    // Controllers last sent to slot. (nativeControllers), by device id.
    private val knownControllers = HashSet<Int>()
    private val controllerListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) { Log.i(TAG, "Input device added: id=$deviceId"); pushControllers() }
        override fun onInputDeviceRemoved(deviceId: Int) { Log.i(TAG, "Input device removed: id=$deviceId"); pushControllers() }
        override fun onInputDeviceChanged(deviceId: Int) { Log.i(TAG, "Input device changed: id=$deviceId"); pushControllers() }
    }
    private var stickForwarded = false
    @Volatile private var latestVsyncFrameNs = 0L
    // Beta10 read-only Choreographer delivery telemetry (UI thread).
    // These are UI callbacks, never confirmed display-present timestamps.
    @Volatile private var latestVsyncSequence = 0L
    private var previousUiVsyncFrameNs = 0L
    private val uiVsyncCallbacks = java.util.concurrent.atomic.AtomicLong(0L)
    private val uiVsyncOver25ms = java.util.concurrent.atomic.AtomicLong(0L)
    private val uiVsyncOver40ms = java.util.concurrent.atomic.AtomicLong(0L)
    // RA cached game details can be ready before Slot's seating/CRT sequence
    // has set PLAYING=true. Hold that notice, then reveal it on actual gameplay.
    // Distinguish that legitimate startup from a stale notice after eject.
    private var raLaunchPending = false
    private var raLaunchRequestedAt = 0L
    private var raWasPlaying = false
    private var raPendingGameNotice: RaAchievementOverlay.Notice? = null

    // Only attached while Frame Pacing RESPONSIVE runs a solo game: NATIVE
    // and the shelf render continuously.
    private val vsyncCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!displaySyncApplied || raSwapLoopApplied || !resumed || isDestroyed) return
            recordVsync(frameTimeNanos)
            view.requestRender()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private fun recordVsync(frameTimeNanos: Long) {
        // One fixed-time record per scheduler VSync; avoid allocations,
        // network calls, EGL queries and render-policy changes.
        val previous = previousUiVsyncFrameNs
        if (previous > 0L && frameTimeNanos > previous) {
            val uiGap = frameTimeNanos - previous
            if (uiGap > 25_000_000L) uiVsyncOver25ms.incrementAndGet()
            if (uiGap > 40_000_000L) uiVsyncOver40ms.incrementAndGet()
        }
        previousUiVsyncFrameNs = frameTimeNanos
        latestVsyncFrameNs = frameTimeNanos
        latestVsyncSequence++
        uiVsyncCallbacks.incrementAndGet()
    }
    // RETROARCH pacing clocks the core from the panel, so it needs the
    // current refresh rate (it can change with the display mode).
    private fun publishDisplayRefresh() {
        val hz = display?.refreshRate ?: 0f
        nativeSetDisplayRefresh(if (hz > 0f) (hz * 1000f).toInt() else 0)
        // Black Frame Insertion is offered when the panel can go at least
        // twice as fast as the game: its fastest mode at this resolution.
        val fastest = fastestDisplayMode()?.refreshRate ?: 0f
        nativeSetMaxRefresh(if (fastest > 0f) (fastest * 1000f).toInt() else 0)
    }

    private fun fastestDisplayMode(): android.view.Display.Mode? = try {
        display?.let { d ->
            val now = d.mode
            d.supportedModes.filter {
                it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight
            }.maxByOrNull { it.refreshRate }
        }
    } catch (_: Exception) { null }

    /** A game with Black Frame Insertion on asks Android for the panel's
     *  fastest refresh (120Hz on a 120Hz screen); otherwise its default. */
    private var highRefreshApplied = false
    private fun updateRefreshPreference() {
        val wanted = nativeHighRefreshWanted()
        if (wanted == highRefreshApplied) return
        highRefreshApplied = wanted
        try {
            val params = window.attributes
            params.preferredDisplayModeId = if (wanted) fastestDisplayMode()?.modeId ?: 0 else 0
            window.attributes = params
            Log.i(TAG, "Display mode for Black Frame Insertion: ${if (wanted) "fastest" else "default"}")
        } catch (error: Exception) {
            Log.w(TAG, "Display mode unchanged", error)
        }
        // The pacing reads the new rate once the mode has switched.
        uiHandler.postDelayed({ publishDisplayRefresh() }, 400L)
        uiHandler.postDelayed({ publishDisplayRefresh() }, 1500L)
    }
    private fun updateDisplaySyncMode() {
        if (!::view.isInitialized) return
        val enabled = resumed && nativeIsPlaying() && nativeDisplaySyncEnabled()
        val swapLoop = enabled && nativeRaSwapLoop()
        if (enabled == displaySyncApplied && swapLoop == raSwapLoopApplied) return
        if (enabled) publishDisplayRefresh()
        // Diagnostic-only event: a switch from continuous GL rendering to
        // Choreographer during the first 100ms of gameplay could explain
        // an isolated startup hitch. Do not change frame scheduling here.
        Log.i(TAG, "Game display pacing transition: " +
            (if (swapLoop) "Swap-paced" else if (enabled) "Choreographer" else "Continuous") +
            ", playing=${nativeIsPlaying()}")
        displaySyncApplied = enabled
        raSwapLoopApplied = swapLoop
        if (enabled && !swapLoop) {
            view.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
            Choreographer.getInstance().removeFrameCallback(vsyncCallback)
            Choreographer.getInstance().postFrameCallback(vsyncCallback)
        } else {
            Choreographer.getInstance().removeFrameCallback(vsyncCallback)
            previousUiVsyncFrameNs = 0L
            view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
    }

    // The engine still runs every frame while animating, scrolling, playing,
    // or preparing cartridge art. A settled shelf is refreshed at 4 Hz for
    // clocks, library scans and asynchronous UI changes.
    private fun wakeCarouselRender() {
        if (!::view.isInitialized || !resumed) return
        carouselAwakeUntil = SystemClock.uptimeMillis() + 500L
        if (carouselDozing) {
            carouselDozing = false
            view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        view.requestRender()
    }

    private fun updateCarouselPacing() {
        if (!::view.isInitialized || !resumed) return
        val canDoze = !displaySyncApplied && !nativeIsPlaying() && nativeCarouselQuiet()
            && SystemClock.uptimeMillis() >= carouselAwakeUntil
        if (!canDoze) {
            if (carouselDozing) wakeCarouselRender()
            return
        }
        if (!carouselDozing) {
            carouselDozing = true
            lastCarouselHeartbeat = SystemClock.uptimeMillis()
            view.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastCarouselHeartbeat >= 250L) {
            lastCarouselHeartbeat = now
            view.requestRender()
        }
    }

    private fun publishAutoLabelsWhenIdle() {
        if (nativeIsPlaying()) return
        // A few carts per UI pulse, whether or not the carousel is quiet: the
        // native side does no decoding here (it re-renders on its workers),
        // so a label no longer waits for 3.2 s without scrolling.
        val batch = autoLabelUpdates.drain()
        if (batch.isEmpty()) return
        batch.forEach(::nativeLabelChanged)
        wakeCarouselRender()
    }

    private fun updateRomWarmCandidate() {
        val next = if (nativeIsPlaying()) null else nativeWarmRomCandidate()
        if (warmedCandidate.getAndSet(next) == next || next == null) return
        try {
            romWarmWorker.execute {
                RomWarmCache.prepare(applicationContext, next) {
                    resumed && !nativeIsPlaying() && warmedCandidate.get() == next
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { /* shutting down */ }
    }

    private var audioThread: Thread? = null
    private var raConnectivity: ConnectivityManager? = null
    private var activeRaPanel: Pair<RaPanelDialog, String>? = null
    private fun refreshRaConnectivityOnScreen() {
        // ConnectivityManager may call us from a binder thread: touch views
        // only on main, and reuse the already scanned account snapshot.
        runOnUiThread {
            val (panel, user) = activeRaPanel ?: return@runOnUiThread
            if (panel.isShowing()) {
                RaDiagnostics.lastSnapshot(user)?.let { snapshot ->
                    panel.update(retroAchievementsStatus(), hasValidatedInternet(), snapshot)
                }
            }
        }
    }
    private var linkMulticastLock: WifiManager.MulticastLock? = null

    /** The LAN need not have Internet: the two handhelds only need the same Wi-Fi.
     *  Resolve the actual interface's IPv4 address, never use the default
     *  network's mobile/VPN address or a hardcoded 10.42.0.1 Linux radio. */
    private fun linkWifiAddress(): String? {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        for (network in cm.allNetworks) {
            val capabilities = cm.getNetworkCapabilities(network) ?: continue
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val links = cm.getLinkProperties(network) ?: continue
            val interfaceName = links.interfaceName ?: continue
            val iface = try {
                java.net.NetworkInterface.getByName(interfaceName)
            } catch (error: java.net.SocketException) {
                Log.w(TAG, "Link Wi-Fi could not inspect interface $interfaceName", error)
                null
            } ?: continue
            val addresses = try {
                if (!iface.isUp) continue
                val values = mutableSetOf<String>()
                val registered = iface.inetAddresses
                while (registered.hasMoreElements()) {
                    val address = registered.nextElement()
                    if (address is Inet4Address) values.add(address.hostAddress)
                }
                values
            } catch (error: java.net.SocketException) {
                Log.w(TAG, "Link Wi-Fi interface $interfaceName unavailable", error)
                continue
            }
            for (address in links.linkAddresses) {
                val ip = address.address
                if (ip is Inet4Address && !ip.isLoopbackAddress &&
                    !ip.isLinkLocalAddress && !ip.isMulticastAddress &&
                    !ip.isAnyLocalAddress && addresses.contains(ip.hostAddress)) {
                    Log.i(TAG, "Link Wi-Fi selected: interface=$interfaceName ipv4=${ip.hostAddress}")
                    return ip.hostAddress
                }
            }
            Log.w(TAG, "Link Wi-Fi skipped stale address on interface=$interfaceName")
        }
        Log.w(TAG, "Link Wi-Fi could not find a live interface with a matching IPv4 address")
        return null
    }

    private fun releaseLinkMulticast() {
        val current = linkMulticastLock
        linkMulticastLock = null
        try { if (current?.isHeld == true) current.release() }
        catch (error: RuntimeException) { Log.w(TAG, "Link multicast release failed", error) }
        releaseLinkLowLatency()
    }

    private var linkLowLatencyLock: WifiManager.WifiLock? = null

    /** Wi-Fi power save holds packets for the next beacon (~100 ms), which
     *  stalls a lockstep link and pushes its input delay up. Keep the radio
     *  awake only while a Link session plays. */
    private fun holdLinkLowLatency(active: Boolean) {
        if (!active) { releaseLinkLowLatency(); return }
        if (linkLowLatencyLock != null) return
        try {
            val manager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val lock = manager.createWifiLock(
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "slot-konkr-link")
            lock.setReferenceCounted(false)
            lock.acquire()
            linkLowLatencyLock = lock
            Log.i(TAG, "Link Wi-Fi low latency on")
        } catch (error: RuntimeException) {
            Log.w(TAG, "Link Wi-Fi low latency unavailable", error)
        }
    }

    private fun releaseLinkLowLatency() {
        val current = linkLowLatencyLock ?: return
        linkLowLatencyLock = null
        try { if (current.isHeld) current.release() }
        catch (error: RuntimeException) { Log.w(TAG, "Link Wi-Fi lock release failed", error) }
    }

    /** The peer has proven possession of an installation-bound Ed25519 key
     * before this UI appears. A14 never trusts IPs or legacy lab flags.
     * Keys are remembered only by Rust after a verified ROM exchange.
     */
    /** Internet host: hand the room code to WhatsApp, SMS or anything else.
     *  The code is also copied, so it can be pasted by hand. The room stays
     *  open while slot. is in the background (see Rust Input::Suspend). */
    private fun shareLinkCode() {
        val text = nativeLinkShareText() ?: return
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("slot. room code", text))
        } catch (error: Exception) {
            Log.w(TAG, "Cannot copy the room code", error)
        }
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(send, "Send the room code"))
        } catch (error: Exception) {
            Log.w(TAG, "No app can share the room code", error)
            toast(ShellNotices.codeCopied())
        }
    }

    private fun showPeerCartridgeConsent() {
        if (!resumed || isDestroyed || isFinishing) {
            nativeLinkPeerRomDecision(0)
            return
        }
        val answered = AtomicBoolean(false)
        fun reply(choice: Int) {
            if (answered.compareAndSet(false, true)) nativeLinkPeerRomDecision(choice)
        }
        try {
            val peer = nativeLinkPeerLabel().orEmpty().take(36)
                .ifBlank { "UNRECOGNIZED DEVICE" }
            // However the window goes, unanswered is "no".
            SlotPageHost(this, onClosed = { reply(0) }).open(ShellPages.linkShare(peer) { reply(it) })
        } catch (error: Exception) {
            Log.w(TAG, "Cannot show Slot peer permission", error)
            reply(0)
        }
    }

    private fun requestLinkWifi() {
        if (!resumed) {
            nativeLinkNetworkError("Return to slot. before starting Multiplayer.")
            return
        }
        val address = linkWifiAddress()
        if (address == null) {
            nativeLinkNetworkError("Connect both consoles to the same Wi-Fi.")
            return
        }
        try {
            releaseLinkMulticast()
            val manager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val lock = manager.createMulticastLock("slot-konkr-multiplayer")
            lock.setReferenceCounted(false)
            lock.acquire()
            linkMulticastLock = lock
            // Lock must be held before the Rust discovery worker starts.
            nativeLinkNetworkReady(address)
        } catch (error: Exception) {
            releaseLinkMulticast()
            Log.w(TAG, "Unable to acquire LAN discovery lock", error)
            nativeLinkNetworkError("Couldn't search for other consoles on this Wi-Fi.")
        }
    }
    private val raConnectivityCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Signals only that a network appeared. Rust still verifies RA HTTPS.
            if (!isDestroyed) {
                nativeRaNetworkAvailable()
                startRaSmartCache()
                startAutoCartLabels(autoLabelGate.networkReason())
                refreshRaConnectivityOnScreen()
                syncNetworkBack()
            }
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (!isDestroyed) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    startRaSmartCache()
                    startAutoCartLabels(autoLabelGate.networkReason())
                }
                refreshRaConnectivityOnScreen()
                syncNetworkChanged()
            }
        }
        override fun onLost(network: Network) {
            if (!isDestroyed) {
                autoLabelsNetworkLost.set(true)
                autoLabelGate.networkLost()
                refreshRaConnectivityOnScreen()
                syncNetworkLost()
            }
        }
    }
    /** The default network does not report a VPN that slot. is left out of (Tailscale's split tunnel): watched by itself. */
    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = syncNetworkBack()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = syncNetworkChanged()
        override fun onLost(network: Network) = syncNetworkLost()
    }
    private var vpnConnectivity: ConnectivityManager? = null

    // Cloud Saves and ROM Sync hear of the network on the UI thread, where both are first built.
    private fun syncNetworkBack() {
        uiHandler.post {
            if (!isDestroyed) {
                cloudUi.onNetwork()
                romUi.onNetwork()
            }
        }
    }

    /** Capabilities change all the time; Cloud Saves ignores what did not change. */
    private fun syncNetworkChanged() {
        uiHandler.post { if (!isDestroyed) cloudUi.onNetwork() }
    }

    private fun syncNetworkLost() {
        uiHandler.post { if (!isDestroyed) cloudUi.onNetworkLost() }
    }

    private fun startVpnWatch() {
        try {
            val manager = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            // A request leaves out VPNs and other apps' networks unless told not to.
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .setIncludeOtherUidNetworks(true)
                .build()
            manager.registerNetworkCallback(request, vpnCallback)
            vpnConnectivity = manager
        } catch (error: Exception) {
            Log.w(TAG, "VPN callback unavailable", error)
        }
    }
    private val pulse = object : Runnable {
        override fun run() {
            // No 100ms UI supervision after the Activity loses foreground.
            if (!resumed || isDestroyed) return
            // Changed ROM indexes are applied only when the GL engine is
            // back on its idle carousel, never during a game or its launch.
            publishPendingLibraryIfIdle()
            RomTransferGate.playing = launchBusy()
            // In front [playing] says it all; this one is for a game loaded in the background.
            if (!RomTransferGate.playing) RomTransferGate.gameLoaded = false
            tellIdleShelf()
            pollSystemStatus()
            if (::shelfStatus.isInitialized) {
                val flags = nativeShelfIndicatorFlags()
                shelfStatus.refresh(flags)
                if (::taskIndicators.isInitialized) {
                    taskIndicators.setLightTheme(flags and 16 != 0)
                }
                // Library feedback and START are rendered inside Slot's
                // GL carousel, not overlaid by an Android TextView.
            }
            pollRumble()
            updateSensors()
            updateDisplaySyncMode()
            updateRefreshPreference()
            updateCarouselPacing()
            publishAutoLabelsWhenIdle()
            val labelsPlaying = nativeIsPlaying()
            if (autoLabelsWasPlaying && !labelsPlaying) {
                // Back on the carousel after a game: carry on where the
                // label passes stopped (Siham 2026-11-04).
                startAutoCartLabels(LabelPassGate.Reason.GAME_ENDED)
                // The game is over, however it ended: what waited for it runs.
                RomTransferGate.gameLoaded = false
                cloudUi.onGameEnded()
                romUi.onGameEnded()
            }
            autoLabelsWasPlaying = labelsPlaying
            // A core that did not start: what waited for the launch runs.
            val launching = launchPreparingAt
            if (launching > 0L && launching != launchGivenUp && !launchBusy()) {
                launchGivenUp = launching
                cloudUi.onGameEnded()
                romUi.onGameEnded()
            }
            // A game in: hold the audio focus, unless another app took it
            // for good (then not until the next game or the next return).
            // Back on the shelf: give it back.
            if (labelsPlaying) {
                if (!audioFocusTaken) takeAudioFocus()
            } else releaseAudioFocus()
            if (::autoLabelIndicator.isInitialized) {
                if (nativeIsPlaying()) {
                    autoLabelIndicator.hide()
                } else if (autoLabelsRunning.get()) {
                    // The scanner only writes one immutable, lock-free
                    // snapshot. No Handler post or UI work per cartridge.
                    val progress = AutoCartLabelDiagnostics.snapshot()
                    if (progress.total > 0) {
                        autoLabelIndicator.progress(
                            progress.checked, progress.total, progress.saved)
                    }
                } else {
                    autoLabelIndicator.tick()
                }
            }
            updateRomWarmCandidate()
            if (resumed && nativeIsPlaying()) {
                if (!audioRunning.get()) startAudio()
            } else if (audioRunning.get()) {
                stopAudio()
            }
            drainPendingSaveFlush()
            nativePollHandoff()?.let { handoff ->
                // "<system>\n<uri>": PSP games go to PPSSPP, N64 games to Joey64,
                // PS2 games to ARMSX2, Saturn games to YabaSanshiro 2, Dreamcast
                // games to Flycast. "APP\n<component>" is a marked app.
                val system = handoff.substringBefore('\n', Systems.PSP)
                val uri = Uri.parse(handoff.substringAfter('\n'))
                if (system == AppShelf.HANDOFF) {
                    // Before the games: the last branch below opens PPSSPP.
                    if (!AppShelf.launch(this@MainActivity, handoff.substringAfter('\n'))) {
                        toast(ShellNotices.appNotOpened())
                        refreshAppShelf()
                    }
                } else if (system == Systems.SATURN) {
                    if (!YabaSanshiroHandoff.launch(this@MainActivity, uri)) {
                        emulatorMissing(Emulator.YABASANSHIRO)
                    }
                } else if (system == Systems.DREAMCAST) {
                    if (!FlycastHandoff.launch(this@MainActivity, uri)) {
                        emulatorMissing(Emulator.FLYCAST)
                    }
                } else if (system == Systems.N64) {
                    if (!Joey64Handoff.launch(this@MainActivity, uri)) {
                        emulatorMissing(Emulator.JOEY64)
                    }
                } else if (system == Systems.PS2) {
                    if (!Armsx2Handoff.launch(this@MainActivity, uri)) {
                        emulatorMissing(Emulator.ARMSX2)
                    }
                } else if (!PspHandoff.launch(this@MainActivity, uri)) {
                    emulatorMissing(Emulator.PPSSPP)
                }
            }
            val request = nativePollLaunchUri()
            if (request != null) {
                raLaunchPending = true
                raLaunchRequestedAt = SystemClock.elapsedRealtime()
                raPendingGameNotice = null
                loadGameFromSaf(request)
            }
            when (val action = nativePollUiAction()) {
                1 -> chooseRomFolder()
                2 -> refreshLibrary()
                3 -> {
                    try {
                        // Dialog.show() returns before Android's first
                        // composited frame. The RA dialog's dismiss callback,
                        // not this call, owns closing the native Slot Menu.
                        openRetroAchievementsAccount()
                    } catch (error: Exception) {
                        nativeExternalReturn()
                        Log.e(TAG, "Unable to open RetroAchievements", error)
                        toast(ShellNotices.raNotOpened())
                    }
                }
                4 -> openBiosFolderPicker()
                5 -> chooseSharedFolder(states = false)
                6 -> chooseSharedFolder(states = true)
                7 -> openVisualPicker(THEME_REQUEST)
                8 -> openVisualPicker(WALLPAPER_REQUEST)
                9 -> resetVisualFile(THEME_REQUEST)
                10 -> resetVisualFile(WALLPAPER_REQUEST)
                11 -> openCartLabelPicker()
                12 -> removeSelectedCartLabel()
                30 -> requestStudioArt()
                32 -> requestStudioGameArt(1)
                33 -> requestStudioPicture()
                15 -> {
                    try {
                        returnFromSlotChild = true
                        startActivity(Intent(this@MainActivity, AppsActivity::class.java))
                        SlotTransitions.open(this@MainActivity)
                    } catch (error: Exception) {
                        returnFromSlotChild = false
                        nativeExternalReturn()
                        Log.w(TAG, "Cannot open Apps", error)
                        toast(ShellNotices.appsNotOpened())
                    }
                }
                16 -> requestLinkWifi()
                17 -> toggleShareGbaSaves()
                18 -> showPeerCartridgeConsent()
                23 -> shareLinkCode()
                64 -> nativePollShellPage()?.let(::showShellPage)
                40 -> saveScreenshot()
                50 -> askRedoAllLabels()
                51 -> askResetSettings()
                52 -> restartSlot()
                53 -> saveDebugLog()
                41, 42, 43 -> {
                    applyOrientation(SlotOrientation.fromAction(action))
                    // Next launch starts this way up from its first frame.
                    SlotOrientation.useLauncher(this@MainActivity, portrait = action == 42)
                }
                19 -> slotUpdater.check(true)
                20 -> slotUpdater.openNotes()
                21 -> {
                    if (!nativeIsPlaying()) {
                        if (slotUpdater.isPersonalBuild()) confirmPublicUpdate() else installUpdate()
                    }
                }
                54 -> if (!nativeIsPlaying()) showPreviousVersions()
                // SELECT menu R1: rescrape this game's label (3.0.21).
                60 -> try { startLabelRescrape() } catch (error: Exception) {
                    Log.e(TAG, "Cannot rescrape the label", error)
                }
                // SELECT menu L1: delete this game from this device.
                66 -> try { startRomDelete() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open the delete question", error)
                }
                // Saves (3.0.17): Library > Export Saves / Import Saves, and a
                // game's Save Backups (shelf Select menu Y, or the pause menu).
                55 -> try { saveUi.exportSaves() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open Export Saves", error)
                }
                // Library > Saves > Clean Up Save Names (3.0.19).
                59 -> try { saveUi.cleanUpSaveNames() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open Clean Up Save Names", error)
                }
                56 -> try { saveUi.importSaves() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open Import Saves", error)
                }
                // Library > ROM Sync, Server Library, Clean Up ROMs (WP-12).
                61 -> try { romUi.showSettings() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open ROM Sync", error)
                }
                62 -> try { romUi.showServerLibrary() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open the Server Library", error)
                }
                63 -> try { romUi.showCleanUp() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open Clean Up ROMs", error)
                }
                // Library > Set Up From Server (round B, G).
                65 -> try { setupUi.open() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open the setup", error)
                }
                // MENU > Sync Now.
                67 -> try { syncNow.open() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open Sync Now", error)
                }
                // Library > Cloud Saves (3.0.17 G).
                57 -> try { cloudUi.showPage() } catch (error: Exception) {
                    Log.e(TAG, "Cannot open Cloud Saves", error)
                }
                58 -> {
                    // Take the payload even if the dialog cannot open, so a
                    // stale game is never shown by a later request.
                    val payload = nativePollSaveMenu()
                    // 3.0.18 (G5): the CLOUD SYNC: ON / PAUSED row needs the cloud glue hooked in.
                    try { cloudUi.hookSaveBackups() } catch (error: Exception) {
                        Log.w(TAG, "Cloud sync row for Save Backups unavailable", error)
                    }
                    try {
                        // The pause menu stays under the dialog and never sets
                        // external_pending, so nothing to hand back on close.
                        saveUi.showSaveBackups(payload, onClosed = {})
                    } catch (error: Exception) {
                        Log.e(TAG, "Cannot open Save Backups", error)
                    }
                }
                22 -> {
                    val enabled = slotUpdater.toggle()
                    slotUpdater.refreshVisibleStatus()
                    if (enabled) slotUpdater.check(false)
                }
            }
            // Multicast is required during discovery, not for ongoing TCP
            // emulation. Release on success, cancellation and timeout.
            if (linkMulticastLock != null && !nativeLinkNeedsMulticast()) {
                releaseLinkMulticast()
            }
            if (resumed) holdLinkLowLatency(nativeLinkActive())
            val nowPerf = android.os.SystemClock.uptimeMillis()
            if (resumed && nowPerf - lastEmulationReportPollAt >= 1_000L) {
                lastEmulationReportPollAt = nowPerf
                val playing = nativeIsPlaying()
                EmulationDiagnostics.report(playing,
                    if (playing) nativeEmulationDiagnostics() else null,
                    if (playing) nativeAudioQueuedShorts() else 0,
                    if (playing) nativeAudioSampleRate() else 0,
                    diagnosticAudioUnderruns)
            }
            if (resumed && nowPerf - lastPerfPoll >= 250) {
                lastPerfPoll = nowPerf
                val value = nativePerformanceStats()
                performanceHud.visibility = if (value.isNullOrBlank()) View.GONE else View.VISIBLE
                if (!value.isNullOrBlank() && performanceHud.text.toString() != value) {
                    performanceHud.text = value
                }
            }
            nativePollMessage()?.let { message ->
                // Keep the complete diagnostic in Logcat; the notice sorts
                // out its kind and time (ui/SlotNotice).
                Log.w(TAG, message)
                SlotNotice.show(message)
            }
            // RetroArch-like achievement widget: cached official badge and
            // original Slot label font. Foreground-only, in our Activity frame,
            // never a system Toast that Android may place at screen bottom.
            if (resumed) {
                val gameActive = nativeIsPlaying()
                // On a real game start, flush any cached early RA status.
                // Only a PLAYING -> stopped edge means a game was ejected.
                // Earlier Beta19 incorrectly treated loading as ejected.
                if (gameActive && !raWasPlaying) {
                    // PLAYING now covers it (import/restore guard).
                    launchPreparingAt = 0L
                    raLaunchPending = false
                    raPendingGameNotice?.let { raAchievementOverlay.push(it) }
                    raPendingGameNotice = null
                } else if (!gameActive && raWasPlaying) {
                    raLaunchPending = false
                    raPendingGameNotice = null
                    raAchievementOverlay.dismissGameLaunchNotices()
                } else if (!gameActive && raLaunchPending &&
                    SystemClock.elapsedRealtime() - raLaunchRequestedAt > 12_000L) {
                    // Failed or cancelled launches must not preserve a stale
                    // pre-launch notice indefinitely.
                    raLaunchPending = false
                    raPendingGameNotice = null
                }
                raWasPlaying = gameActive
                repeat(4) {
                    val raw = nativePollRaNotice() ?: return@repeat
                    try {
                        val notice = JSONObject(raw)
                        val title = notice.optString("title", "").take(100)
                        val detail = notice.optString("detail", "").take(160)
                        if (title.isNotBlank()) {
                            val earned = notice.optBoolean("earned", false)
                            // This line is only for a recognized game's launch
                            // notification. Never decorate unlock/error notices.
                            val isGameReady = !earned &&
                                detail.startsWith("You have ") &&
                                detail.contains(" achievements unlocked")
                            val uiNotice = RaAchievementOverlay.Notice(
                                title = title,
                                detail = detail,
                                earned = earned,
                                badge = notice.optString("badge", "").takeIf { it.isNotBlank() },
                                onlineMode = if (isGameReady) hasValidatedInternet() else null
                            )
                            if (isGameReady && !gameActive) {
                                // During the cartridge seating/CRT animation,
                                // native RA's cached game can already be ready.
                                // Don't discard that valid launch notification.
                                // But never display an old status after ejection.
                                if (raLaunchPending) raPendingGameNotice = uiNotice
                            } else {
                                raAchievementOverlay.push(uiNotice)
                            }
                        }
                    } catch (_: Exception) {
                        Log.w(TAG, "Ignoring malformed RetroAchievements notice")
                    }
                }
                // Ejection cleanup is edge-triggered above, not performed
                // every idle/loading poll (which suppressed RA in Beta19).
            }
            // The Thor's lower screen: its touch panel while a game plays.
            checkScreenTimeout()
            // Thor first: other devices skip the native polls (review 2026-11-30).
            lowerScreen.update(lowerScreen.onThor && !isDestroyed && resumed &&
                nativeIsPlaying() && nativeLowerScreenEnabled())
            if (!isDestroyed && resumed) uiHandler.postDelayed(this, 100L)
        }
    }
    private fun emulatorMissing(emulator: Emulator) {
        SlotPageHost(this).open(ShellPages.missingEmulator(emulator) { url ->
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (error: Exception) {
                Log.w(TAG, "Cannot open $url", error)
                toast(ShellNotices.storeNotOpened())
            }
        })
    }

    /** A page the Rust side asks for (UI action 64): "kind␟detail[␟flag]", see runtime.rs. */
    private fun showShellPage(payload: String) {
        val parts = payload.split('\u001f')
        val detail = parts.getOrElse(1) { "" }
        val page = when (parts[0]) {
            "game" -> ShellPages.gameFailed(detail,
                refresh = { refreshLibrary() },
                romFolder = { chooseRomFolder() },
                saveFolder = { chooseSharedFolder(states = false) })
            "core" -> ShellPages.coreFailed(detail, parts.getOrNull(2) == "bios") { openBiosFolderPicker() }
            "settings" -> ShellPages.settingsRepaired(detail)
            else -> return
        }
        SlotPageHost(this).open(page)
    }

    /**
     * The shelf with nothing on it: no game, start screen, page or settings screen. Cloud Saves then asks its one
     * question and makes its notification channel. A page is a dialog (it takes the window focus); the settings
     * screen is the renderer's, which is quiet only on the bare shelf.
     */
    private fun tellIdleShelf() {
        if (startupSplash != null || !mayShowPage() || !hasWindowFocus() || !nativeCarouselQuiet()) return
        try {
            // The setup's welcome comes before Cloud Saves' own question, never over it.
            if (setupUi.onShelfIdle()) return
            cloudUi.onShelfIdle()
        } catch (error: Exception) {
            Log.w(TAG, "Cloud question on the shelf skipped", error)
        }
    }

    /**
     * Whether a page that nobody just asked for (a worker's result) may come up: never over a game or a
     * launch, where it would take the controller.
     */
    private fun mayShowPage(): Boolean = resumed && !isDestroyed && !isFinishing &&
        !launchBusy()

    // Runs on the main thread, queueing real storage I/O on gameLoader.
    // Called at the 100ms foreground pulse AND after the final suspend save,
    // so stopping the UI timer cannot strand an export until next resume.
    private fun drainPendingSaveFlush() {
        // Flush requests before accepting a new ROM launch to preserve
        // save-before-load ordering on the single storage worker.
        var completed = nativePollSaveFlush()
        while (completed != null) {
            try {
                val payload = JSONObject(completed)
                val uri = payload.getString("uri")
                val core = Systems.folderForKey(payload.getString("core"))
                val target = activeTargets[uri]
                // Ejected: the disc is not read any more.
                if (payload.optBoolean("exited")) RomTransferGate.gameLoaded = false
                val leaving = payload.optBoolean("exited") || payload.optBoolean("suspended")
                val folderless = folderlessGames[uri]?.takeIf { it.core == core }
                if (leaving && folderless != null) {
                    leavingExports.incrementAndGet()
                    gameLoader.execute {
                        try {
                            tellLeft(payload, stateWritten = false, saveCopied = folderless.saveIsHere)
                        } finally { leavingExports.decrementAndGet() }
                    }
                } else if (target != null && target.core == core) {
                    if (leaving) leavingExports.incrementAndGet()
                    gameLoader.execute {
                      try {
                        val stamp = payload.optString("manual_stamp", "")
                        val deleted = payload.optString("deleted_stamp", "")
                        var export = RetroArchStorage.ExportResult()
                        val failures = if (stamp.isNotEmpty()) {
                            RetroArchStorage.exportManualState(this@MainActivity, target, stamp)
                        } else if (deleted.isNotEmpty()) {
                            RetroArchStorage.deleteManualState(this@MainActivity, target, deleted)
                        } else {
                            export = RetroArchStorage.exportAfterSave(this@MainActivity, target,
                                payload.optString("mirrored_core", ""))
                            export.failures
                        }
                        if (failures.isNotEmpty()) {
                            runOnUiThread {
                                if (!isDestroyed) {
                                    Log.w(TAG, "Save export warnings: " + failures.joinToString(" | "))
                                    val onlyMirrors = failures.all {
                                        it.startsWith("Shared GBA save sync deferred") ||
                                            it.startsWith("Shared save sync deferred")
                                    }
                                    toast(if (onlyMirrors) ShellNotices.otherCoreCopyLater()
                                        else ShellNotices.saveCopyFailed())
                                }
                            }
                        }
                        // Only with both copies in their folders (ST10).
                        if (leaving) tellLeft(payload,
                            export.stateWritten(payload.optBoolean("state", false)), export.saveCopied)
                      } finally {
                        if (leaving) leavingExports.decrementAndGet()
                      }
                    }
                }
            } catch (error: Exception) {
                Log.e(TAG, "Invalid save sync notification", error)
            }
            completed = nativePollSaveFlush()
        }
    }

    /**
     * On the game loader, after the export of an eject or a sleep: slot.'s mirror and optional backup, then Cloud
     * Saves, which notes the state and sends both.
     */
    private fun tellLeft(payload: JSONObject, stateWritten: Boolean, saveCopied: Boolean) {
        val uri = payload.getString("uri")
        val coreKey = payload.getString("core")
        val exited = payload.optBoolean("exited")
        if (exited) {
            try {
                saveUi.onGameExited(uri, coreKey)
            } catch (error: Exception) {
                Log.w(TAG, "Save exit hook failed", error)
            }
        }
        try {
            if (exited) cloudUi.onGameEjected(uri, coreKey, stateWritten, saveCopied)
            // Asleep or in the background with the game loaded (ST9).
            else cloudUi.onGameSuspended(uri, coreKey, stateWritten, saveCopied)
        } catch (error: Exception) {
            Log.w(TAG, "Cloud exit or sleep hook failed", error)
        }
    }

    private val scanSerial = AtomicInteger()
    private var lastStatusPoll: Long = -15000L
    // Fixed native shelf states mirror SHELF_STATUS_TEXT in runtime.rs.
    private val shelfNone = 0
    private val shelfScanning = 1
    /** Carts on the shelf, from the last library handed to the renderer. */
    private var shelfCarts = 0
    private val shelfEmpty = 2
    private val shelfImportError = 3
    private val shelfPermissionExpired = 4
    private val shelfReadError = 5
    private val shelfPickerError = 6
    private val shelfPermissionError = 7

    private lateinit var view: SlotPresenter
    private var startupSplash: View? = null
    private lateinit var raAchievementOverlay: RaAchievementOverlay

    /** Turns the window as Interface > Orientation says. */
    private fun applyOrientation(orientation: Int) {
        if (requestedOrientation != orientation) requestedOrientation = orientation
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only the device going to sleep sends this, not slot. leaving the screen.
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        // Interface > Orientation, before anything is drawn: the RG Rotate
        // and the like open straight in portrait instead of turning.
        applyOrientation(SlotOrientation.saved(filesDir))
        SlotOrientation.useLauncher(this, SlotOrientation.saved(filesDir) ==
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        // Until the first scan, or whatever comes in its place below, has settled the save names.
        CloudRuns.control.holdForNames()
        // The personal build's own wallpaper, on a fresh install only.
        PersonalDefaults.seed(this)
        getSystemService(InputManager::class.java)
            ?.registerInputDeviceListener(controllerListener, Handler(Looper.getMainLooper()))
        // A staged sign-out must finish before any native HTTP worker is started.
        val cleanSignOut = RaAccount.finishPendingSignOut(filesDir)
        // Device-specific *initial preference* only. Existing persisted
        // global/per-cartridge choices are never rewritten.
        // The Retroid Pocket Classic reports its maker as "Moorechip"
        // (getprop ro.product.manufacturer, Siham 2026-11-04): go by the model.
        val retroidPocketClassic = Build.MODEL.contains("Retroid Pocket Classic", ignoreCase = true)
        Log.i(TAG, "Device: model=${Build.MODEL} manufacturer=${Build.MANUFACTURER} " +
            "retroid_pocket_classic=$retroidPocketClassic")
        nativeConfigure(filesDir.absolutePath, applicationInfo.nativeLibraryDir, retroidPocketClassic)
        // Debug Log (Settings > Interface): its folder and the session header.
        Log.start(this)
        // Cloud Saves: the stored password never reaches the debug log or logcat.
        try { Log.setSecrets(CloudUi.storedSecrets(this)) } catch (_: Exception) {}
        nativeSetDevice(SlotDevice.displayName(Build.MANUFACTURER, Build.MODEL), Build.MODEL)
        refreshAppShelf()
        // The slot. canvas takes the display's shape (3:2 on the KONKR, 16:9,
        // 4:3...) before the renderer builds its first face.
        windowManager.maximumWindowMetrics.bounds.let { panel ->
            Log.i(TAG, "Panel ${panel.width()}x${panel.height()}")
            nativeSetPanelSize(panel.width(), panel.height())
        }
        // App-private A12 A/B marker; no save or ROM folders are touched.
        val a12Recovery = !File(filesDir, "a12-mgba-legacy-pacing.flag").exists()
        nativeSetMgbaLinkRecoveryEnabled(a12Recovery)
        Log.i(TAG, "A12 recovery mode: " + if (a12Recovery) "a11" else "legacy")
        nativeSetShareSaves(getSharedPreferences(PREFS, MODE_PRIVATE)
            .getBoolean(SHARE_GBA_SAVES, false))
        if (cleanSignOut && RaAccount.configuredUser(filesDir) != null) nativeRaAccountConfigured()
        cartSounds = CartSounds(this)
        val renderer = object : GLSurfaceView.Renderer {
            var ready = false
            private var probeStartNs = 0L
            private var lastDrawNs = 0L
            private var callbacks = 0
            private var gapOver25ms = 0
            private var gapOver40ms = 0
            private var gapUsMax = 0L
            private var nativeUsMax = 0L
            private var nativeOver16ms = 0
            private var nativeOver33ms = 0
            private var vsyncAgeTotalUs = 0L
            private var vsyncAgeMaxUs = 0L
            private var vsyncAgeCount = 0
            private val glPacingCorrelation = FramePacingCorrelation()
            fun resetTiming() {
                probeStartNs = 0L; lastDrawNs = 0L; callbacks = 0
                gapOver25ms = 0; gapOver40ms = 0; gapUsMax = 0L
                nativeUsMax = 0L; nativeOver16ms = 0; nativeOver33ms = 0
                vsyncAgeTotalUs = 0L; vsyncAgeMaxUs = 0L; vsyncAgeCount = 0
                glPacingCorrelation.reset()
                previousUiVsyncFrameNs = 0L
                latestVsyncFrameNs = 0L
                uiVsyncCallbacks.set(0L); uiVsyncOver25ms.set(0L); uiVsyncOver40ms.set(0L)
            }
            override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
                // This GL thread asks for more CPU while a cart goes in
                // (Android 13+, LaunchBoost); a new one starts over.
                LaunchBoost.reset()
                LaunchBoost.join(this@MainActivity)
                // The GL thread runs the core: give it Android's render-thread
                // priority so background work never delays a frame.
                try {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_DISPLAY)
                } catch (error: Exception) {
                    Log.w(TAG, "GL thread display priority unavailable", error)
                }
                resetTiming()
                nativeEglPresentationReset()
                ready = nativeSurfaceCreated()
                glPacingCorrelation.reset()
                if (!ready) Log.e(TAG, "Slot GLES initialization failed")
                else runOnUiThread {
                    // The engine is new: tell it every controller.
                    pushControllers()
                    // Wait for the renderer to exist before revealing the shelf.
                    uiHandler.postDelayed({ hideSlotStartupSplash() }, 650L)
                }
            }
            override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
                if (ready) nativeSurfaceChanged(width, height)
            }
            override fun onDrawFrame(gl: GL10?) {
                val a12StartedNs = SystemClock.elapsedRealtimeNanos()
                // Beta8 observer: age of last Choreographer timestamp
                // when GL starts, not a measured display-present time.
                val vsyncStamp = latestVsyncFrameNs
                if (nativeIsPlaying() && vsyncStamp > 0) {
                    val ageUs = (System.nanoTime() - vsyncStamp) / 1000L
                    if (ageUs in 0L..200_000L) {
                        vsyncAgeTotalUs += ageUs
                        vsyncAgeMaxUs = maxOf(vsyncAgeMaxUs, ageUs)
                        vsyncAgeCount++
                    }
                }
                // Press read by this callback, timed to its display present.
                var pressedNs = 0L
                if (nativeIsPlaying()) pressedNs = EmulationDiagnostics.frame()
                var a12NativeUs = 0L
                if (ready) {
                    val beginNativeNs = SystemClock.elapsedRealtimeNanos()
                    // Swap-paced loop: this call's start time, right after
                    // the previous blocking swap, stands in for the VSync.
                    frameSince = SystemClock.elapsedRealtime()
                    nativeDrawFrame(if (raSwapLoopApplied) System.nanoTime()
                        else if (displaySyncApplied) latestVsyncFrameNs else 0L)
                    frameSince = 0L
                    a12NativeUs = (SystemClock.elapsedRealtimeNanos() - beginNativeNs) / 1000L
                    if (nativeIsPlaying()) LaunchBoost.frame(a12NativeUs * 1000L)
                    // Notify the existing AudioTrack worker that libretro
                    // may have produced samples. Never block GL on audio.
                    if (audioRunning.get() && nativeIsPlaying() &&
                        audioFrameSignal.availablePermits() == 0
                    ) audioFrameSignal.release()
                    // Drain on the render thread for frame-accurate insert/eject clicks.
                    var kind = nativePollCartSfx()
                    while (kind != 0) {
                        cartSounds.play(kind)
                        kind = nativePollCartSfx()
                    }
                } else {
                    GLES20.glClearColor(0f, 0f, 0f, 1f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                }
                // RetroArch's GPU Hard Sync in the swap-paced loop: queue only
                // a finished picture, so the compositor never waits on our GPU.
                if (raSwapLoopApplied) GLES20.glFinish()
                // Beta9: record the ID of the frame swapped AFTER this
                // callback and query earlier EGL presentation timestamps.
                // Driver can report unsupported; no rendering changes.
                if (ready && displaySyncApplied && nativeIsPlaying()) {
                    nativeEglPresentationTick(pressedNs)
                }
                // Diagnostic-only. EGL swaps after this callback returns:
                // callback gaps are not true presentation timestamps.
                if (ready && nativeIsPlaying()) {
                    if (probeStartNs == 0L) probeStartNs = a12StartedNs
                    var correlationGlGapUs = 0L
                    if (lastDrawNs != 0L) {
                        val gapUs = (a12StartedNs - lastDrawNs) / 1000L
                        correlationGlGapUs = gapUs
                        gapUsMax = maxOf(gapUsMax, gapUs)
                        if (gapUs > 25_000L) gapOver25ms++
                        if (gapUs > 40_000L) gapOver40ms++
                    }
                    lastDrawNs = a12StartedNs
                    glPacingCorrelation.record(correlationGlGapUs, a12NativeUs,
                        if (displaySyncApplied) latestVsyncSequence else 0L)
                    callbacks++
                    nativeUsMax = maxOf(nativeUsMax, a12NativeUs)
                    if (a12NativeUs > 16_667L) nativeOver16ms++
                    if (a12NativeUs > 33_333L) nativeOver33ms++
                    val spanNs = SystemClock.elapsedRealtimeNanos() - probeStartNs
                    if (spanNs >= 5_000_000_000L) {
                        val fpsX10 = callbacks.toLong() * 10_000_000_000L / spanNs
                        Log.i(TAG, "GL callback pacing: callbacks=$callbacks fps_x10=$fpsX10 " +
                            "gap_over_25ms=$gapOver25ms gap_over_40ms=$gapOver40ms " +
                            "gap_us_max=$gapUsMax native_us_max=$nativeUsMax " +
                            "native_over_16ms=$nativeOver16ms native_over_33ms=$nativeOver33ms " +
                            "vsync_gl_age_mean_us=${if (vsyncAgeCount > 0) vsyncAgeTotalUs / vsyncAgeCount else -1} " +
                            "vsync_gl_age_max_us=$vsyncAgeMaxUs " +
                            "early_pcm_wakes_5s=${earlyPcmWakes.getAndSet(0)}")
                        val frameCorrelation = glPacingCorrelation.snapshotAndReset()
                        Log.i(TAG, "GL vsync correlation: scheduler=ui " +
                            "ui_vsync_callbacks=${uiVsyncCallbacks.getAndSet(0L)} " +
                            "ui_vsync_over25=${uiVsyncOver25ms.getAndSet(0L)} " +
                            "ui_vsync_over40=${uiVsyncOver40ms.getAndSet(0L)} " +
                            "gl_gap_over25=${frameCorrelation.slowGaps} " +
                            "gl_gap_prior_native_over16=${frameCorrelation.slowGapsAfterExpensiveNative} " +
                            "gl_gap_prior_native_normal=${frameCorrelation.slowGapsAfterNormalNative} " +
                            "gl_gap_current_native_over16=${frameCorrelation.slowGapsWithExpensiveCurrentNative} " +
                            "gl_reused_vsync=${frameCorrelation.glCallbacksWithRepeatedVsync} " +
                            "ui_vsync_without_gl=${frameCorrelation.vsyncCallbacksWithoutGl} " +
                            "not_actual_present_time=true")
                        if (displaySyncApplied) {
                            Log.i(TAG, nativeEglPresentationReport())
                        }
                        probeStartNs = a12StartedNs
                        callbacks = 0
                        gapOver25ms = 0
                        gapOver40ms = 0
                        gapUsMax = 0L
                        nativeUsMax = 0L
                        nativeOver16ms = 0
                        nativeOver33ms = 0
                        vsyncAgeTotalUs = 0L
                        vsyncAgeMaxUs = 0L
                        vsyncAgeCount = 0
                    }
                } else {
                    probeStartNs = 0L
                    lastDrawNs = 0L
                    glPacingCorrelation.reset()
                    uiVsyncCallbacks.getAndSet(0L)
                    uiVsyncOver25ms.getAndSet(0L)
                    uiVsyncOver40ms.getAndSet(0L)
                }
            }
        }
        // Drop the preferences of two beta experiments (controlled-EGL
        // presenter, latch wait), both measured worse than the plain loop.
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .remove("development_presenter").remove("latch_wait_v3").apply()
        view = SlotPresenter(this, renderer)
        val frame = FrameLayout(this)
        frame.addView(view.surfaceView, FrameLayout.LayoutParams(-1, -1))
        shelfStatus = SlotStatusIndicators(this, frame)
        // ROM Sync: hooks, the 6 h job and a quick request check, once the window is up.
        uiHandler.post {
            try {
                romUi.start()
                romStarted = true
            } catch (error: Exception) { Log.w(TAG, "ROM Sync start failed", error) }
        }
        taskIndicators = SlotShelfTaskIndicators(this, frame)
        libraryRefreshIndicator = taskIndicators.library
        autoLabelIndicator = taskIndicators.labels
        // There is no Android status view: the native Slot renderer owns all
        // shelf messages and controller hints, even during ROM rescanning.
        performanceHud = TextView(this).apply {
            typeface = SlotUi.font(this@MainActivity)
            textSize = 10.5f
            letterSpacing = .05f
            setTextColor(Color.argb(230, 242, 242, 245))
            // Subtle translucent HUD; keep the game visible behind it.
            setBackgroundColor(Color.argb(166, 23, 22, 25))
            setPadding(10, 5, 10, 5)
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        frame.addView(performanceHud,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = (12 * resources.displayMetrics.density).toInt()
                bottomMargin = (12 * resources.displayMetrics.density).toInt()
            })
        raAchievementOverlay = RaAchievementOverlay(this, frame)
        showSlotStartupSplash(frame)
        setContentView(frame)
        SlotNoticeBanner.attach(this)
        immersive()
        uiHandler.post(pulse)
        if (!cleanSignOut) {
            uiHandler.postDelayed({
                toast("Last RA sign-out unfinished. Unlocks safe.")
            }, 800L)
        }
        startRaNetworkWatch()
        startVpnWatch()
        startRaSmartCache()
        // Stage BIOS files before the first queued ROM launch, using the same
        // worker that loads ROMs; no race between BIOS import and core startup.
        // A personal build's bundled BIOS (assets/bios/) goes in first.
        gameLoader.execute {
            try {
                val added = BiosLibrary.seedBundled(this)
                if (added.isNotEmpty()) Log.i(TAG, "Bundled BIOS installed: $added")
                // A public build has none: a missing-BIOS error says where to get one.
                nativeSetBundledBios(BiosLibrary.hasBundled(this))
            } catch (error: Exception) {
                Log.e(TAG, "Bundled BIOS failed", error)
            }
            // Koko shaders (personal build only); own try so neither side hides the other.
            try {
                nativeSetShaderRoot(ShaderLibrary.seedKoko(this)?.absolutePath)
            } catch (error: Throwable) { // incl. UnsatisfiedLinkError: never block startup
                Log.e(TAG, "Koko shader root failed", error)
            }
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).getString(BIOS_ROOT, null)
            ?.let { savedBios ->
                val uri = Uri.parse(savedBios)
                if (contentResolver.persistedUriPermissions.any { perm ->
                        perm.uri == uri && perm.isReadPermission
                    }) {
                    importBiosFolder(uri, persistSelection = false)
                } else {
                    Log.w(TAG, "BIOS folder access expired; choose it again")
                }
            }
        val roots = romRoots()
        val key = RomFolders.layoutKey(roots)
        if (key == null || !roots.all { canReadFolder(it.uri) }) scanner.execute { settleNamesUnscanned() }
        if (key != null) {
            if (roots.all { canReadFolder(it.uri) }) {
                if (restoreCachedLibrary(key)) {
                    // Use the same fast cached boot as before; verify the SAF
                    // tree off-thread behind the splash with no UI delay.
                    scanLibrary(roots, quiet = true)
                } else scanLibrary(roots)
            } else {
                nativeSetShelfStatus(shelfPermissionExpired)
            }
        } else {
            // The native first-run keycap appears on an empty shelf.
            nativeSetShelfStatus(shelfNone)
        }
    }

    /** The unmodified, original Slot v1.5.0 firmware bootlogo.bmp is a 24-bit BMP.
     *  Decode its BGR rows explicitly: Android BitmapFactory does not promise BMP support.
     *  This is an in-app startup screen, never a device/firmware boot partition write.
     */
    private fun readOriginalSlotBootLogo(): Bitmap? = try {
        val bytes = assets.open("slot-bootlogo.bmp").use { it.readBytes() }
        if (bytes.size < 54 || bytes[0] != 'B'.code.toByte() ||
            bytes[1] != 'M'.code.toByte()) {
            null
        } else {
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val offset = data.getInt(10)
            val width = data.getInt(18)
            val height = data.getInt(22)
            val planes = data.getShort(26).toInt() and 0xffff
            val bitDepth = data.getShort(28).toInt() and 0xffff
            val compression = data.getInt(30)
            val stride = if (width > 0) ((width.toLong() * 3L + 3L) / 4L) * 4L else 0L
            if (width <= 0 || height <= 0 || width > 2048 || height > 2048 ||
                planes != 1 || bitDepth != 24 || compression != 0 ||
                offset < 54 || offset.toLong() + stride * height > bytes.size) {
                null
            } else {
                val pixels = IntArray(width * height)
                for (y in 0 until height) {
                    val row = offset + ((height - 1 - y) * stride).toInt()
                    for (x in 0 until width) {
                        val at = row + x * 3
                        val b = bytes[at].toInt() and 0xff
                        val g = bytes[at + 1].toInt() and 0xff
                        val r = bytes[at + 2].toInt() and 0xff
                        pixels[y * width + x] = Color.rgb(r, g, b)
                    }
                }
                Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            }
        }
    } catch (error: Exception) {
        Log.w(TAG, "Original Slot boot logo could not be loaded", error)
        null
    }

    private fun showSlotStartupSplash(frame: FrameLayout) {
        // Use the original approved Slot. v1 wordmark as a VectorDrawable.
        // The old 960x640 bitmap was enlarged from a 196x75 firmware logo and
        // looks soft at KONKR resolution. Preserve the original image as a
        // fallback, without touching firmware assets or the emulation UI.
        val vectorLogo = try {
            getDrawable(R.drawable.slot_boot_wordmark_vector)
        } catch (error: Exception) {
            Log.w(TAG, "Vector Slot boot wordmark unavailable", error)
            null
        }
        val fallbackBitmap = if (vectorLogo == null) try {
            assets.open("slot-bootlogo-kpa-960x640.png").use(BitmapFactory::decodeStream)
        } catch (error: Exception) {
            Log.w(TAG, "Original Slot boot logo fallback unavailable", error)
            null
        } else null
        if (vectorLogo == null && fallbackBitmap == null) return

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(11, 14, 17))
            isFocusable = false
            isClickable = false
        }
        val image = ImageView(this).apply {
            if (vectorLogo != null) setImageDrawable(vectorLogo)
            else setImageBitmap(fallbackBitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "slot. boot logo"
        }
        overlay.addView(image, FrameLayout.LayoutParams(-1, -1))
        // "AJ EDITION" under the wordmark (placed from the vector's frame).
        if (vectorLogo != null) {
            overlay.addView(BootEditionTag(this), FrameLayout.LayoutParams(-1, -1))
        }
        frame.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        startupSplash = overlay
    }

    private fun hideSlotStartupSplash() {
        val splash = startupSplash ?: return
        splash.animate().alpha(0f).setDuration(220L).withEndAction {
            (splash.parent as? FrameLayout)?.removeView(splash)
            startupSplash = null
        }.start()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        SlotBuildBehavior.emulatorButton(keyCode)?.let { button ->
            EmulationDiagnostics.input(keyCode, true, event, button)
            if (event.repeatCount == 0) {
                warmedCandidate.set(null)
                wakeCarouselRender()
                nativeKey(button, true)
            }
            return true
        }
        if (isRetroidSlotKey(keyCode, event)) {
            // The Retroid's round centre key sends BACK: there it is the
            // slot. button, with the KONKR top key's exact behaviour.
            if (event.repeatCount == 0) {
                EmulationDiagnostics.input(keyCode, true, event, KeyEvent.KEYCODE_BUTTON_MODE)
                warmedCandidate.set(null)
                // Stage the key before waking a dozing shelf: no stale frame.
                nativeKey(KeyEvent.KEYCODE_BUTTON_MODE, true)
                wakeCarouselRender()
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            onBackPressed()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_MODE && event.repeatCount == 0) {
            Log.i(TAG, "KONKR MENU BTN_MODE down: Android code=" + keyCode +
                " scan=" + event.scanCode + " device=" + event.deviceId)
        }
        // START / SELECT on the shelf are now rendered by Slot itself.
        // Log any otherwise unrecognized physical key so the KONKR's top-round
        // key can be mapped from real device evidence, not a guessed keycode.
        if (!readsKey(keyCode)) {
            if (event.repeatCount == 0) {
                Log.i(TAG, "Unmapped hardware key down: code=" + keyCode +
                    " name=" + KeyEvent.keyCodeToString(keyCode) +
                    " device=" + event.deviceId + " scan=" + event.scanCode)
            }
            return super.onKeyDown(keyCode, event)
        }
        if (event.repeatCount == 0) {
            EmulationDiagnostics.input(keyCode, true, event, keyCode)
            warmedCandidate.set(null)
            wakeCarouselRender()
            sendKey(event, keyCode, true, fromStick(event))
        }
        return true
    }

    /** A controller's own device, or null for a key that has none (virtual). */
    private fun controllerOf(event: InputEvent): InputDevice? {
        val device = event.device ?: return null
        return if (device.isVirtual || event.deviceId <= 0) null else device
    }

    private fun isController(device: InputDevice): Boolean {
        val sources = device.sources
        return !device.isVirtual && (
            (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (sources and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD)
    }

    /** Tell slot. every controller connected now. The handheld's own input
     *  devices are all one controller, "builtin"; any other is known by its
     *  descriptor, which stays the same when it reconnects. */
    private fun pushControllers() {
        val list = JSONArray()
        val identity = StringBuilder()
        knownControllers.clear()
        for (id in InputDevice.getDeviceIds()) {
            val device = InputDevice.getDevice(id) ?: continue
            if (!isController(device)) continue
            knownControllers.add(id)
            identity.append("Controller id=").append(id)
                .append(" name=").append(device.name)
                .append(" vendor/product=").append(Integer.toHexString(device.vendorId))
                .append(':').append(Integer.toHexString(device.productId))
                .append(" isExternal=").append(device.isExternal)
                .append(" builtin=").append(isBuiltIn(device))
                .append(" fp=").append(device.descriptor.orEmpty().take(8))
                .append('\n')
            list.put(JSONObject()
                .put("id", id)
                .put("name", device.name ?: "Controller")
                .put("fp", if (isBuiltIn(device)) "builtin" else device.descriptor)
                // L3 / R3 (stick clicks): the Hotkeys page offers them only if present.
                .put("sticks", device.hasKeys(KeyEvent.KEYCODE_BUTTON_THUMBL,
                    KeyEvent.KEYCODE_BUTTON_THUMBR).all { it })
                // C and Z (six-button pads): Systems' Controls offer a C / Z row.
                .put("cz", device.hasKeys(KeyEvent.KEYCODE_BUTTON_C,
                    KeyEvent.KEYCODE_BUTTON_Z).all { it }))
        }
        // One Debug Log line per controller, only when the list changes.
        val text = identity.toString()
        if (text != lastControllerLog) {
            lastControllerLog = text
            val lines = text.lineSequence().filter { it.isNotEmpty() }.toList()
            // An empty list is logged too: it is how a dropped controller shows.
            if (lines.isEmpty()) Log.i(TAG, "Controllers: none")
            else lines.forEach { Log.i(TAG, it) }
        }
        nativeControllers(list.toString())
    }

    private var lastControllerLog = ""

    /** The handheld's own controls. Some report as external: the KONKR's
     *  are an internal USB "Microsoft X-box 360 pad" (045e:028e, dumpsys
     *  input 2026-11-06), and a Retroid's may be too. Anbernic's (the RG
     *  Rotate's) is an external "Retrogame_Joypad" (Siham 2026-11-15). */
    private fun isBuiltIn(device: InputDevice): Boolean =
        !device.isExternal ||
            (device.vendorId == 0x045e && device.productId == 0x028e) ||
            device.name.orEmpty().contains("Retroid", ignoreCase = true) ||
            device.name.orEmpty().equals("Retrogame_Joypad", ignoreCase = true)

    /** A key (or hat direction) of a controller: to Settings > Controls. */
    private fun sendKey(event: InputEvent, code: Int, pressed: Boolean, stick: Boolean = false) {
        val device = controllerOf(event)
        if (device == null) {
            nativeKey(code, pressed)
            return
        }
        if (event.deviceId !in knownControllers && isController(device)) {
            // A key from a controller slot.'s list did not hold (a dropped or stale list).
            Log.i(TAG, "Key from unlisted controller id=${event.deviceId} name=${device.name} " +
                "isExternal=${device.isExternal} known=$knownControllers")
            pushControllers()
        }
        nativePadKey(event.deviceId, code, pressed, stick)
    }

    /** A D-pad key Android made from a controller's left stick. */
    private fun fromStick(event: KeyEvent): Boolean =
        (event.flags and KeyEvent.FLAG_FALLBACK) != 0 &&
            event.keyCode in DPAD_KEYS

    /** Keys slot. reads: its own, plus any gamepad button a controller may
     *  send instead (C, Z, 1-16...), which Settings > Controls can map. */
    private fun readsKey(keyCode: Int): Boolean =
        keyCode in BUTTONS || KeyEvent.isGamepadButton(keyCode)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::view.isInitialized) requestUnbufferedJoystick()
    }

    // Android batches joystick motion to the next UI frame; RetroArch's
    // input queue reads it as soon as it arrives. Do the same for a D-pad
    // that reports as a hat. The request only counts once the views are in
    // the window and follows the focused view, so it is renewed whenever
    // the window gains focus, on both the game view and the window root.
    private fun requestUnbufferedJoystick() {
        for (target in listOf<View>(view.surfaceView, window.decorView)) {
            target.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_NONE)
            target.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_JOYSTICK)
        }
    }

    // A D-pad reporting as a hat (ABS_HAT0X/Y) reaches Android as joystick
    // motion, which the framework only turns into DPAD keys afterwards.
    // RetroArch reads the hat axes itself: so does slot., with no detour.
    // The last stick position sent per device: left x, y, right x, y.
    private val sticksSent = HashMap<Int, FloatArray>()

    /** A controller's two sticks for a DualShock game (nativePadAnalog). */
    private fun sendSticks(event: MotionEvent, device: InputDevice) {
        fun stick(axis: Int): Float {
            val range = device.getMotionRange(axis, event.source) ?: return 0f
            val value = event.getAxisValue(axis)
            return if (Math.abs(value) <= range.flat) 0f else value.coerceIn(-1f, 1f)
        }
        // The right stick is Z/RZ on most pads, RX/RY on some.
        val rightOnR = device.getMotionRange(MotionEvent.AXIS_Z) == null &&
            device.getMotionRange(MotionEvent.AXIS_RX) != null
        val now = floatArrayOf(
            stick(MotionEvent.AXIS_X), stick(MotionEvent.AXIS_Y),
            stick(if (rightOnR) MotionEvent.AXIS_RX else MotionEvent.AXIS_Z),
            stick(if (rightOnR) MotionEvent.AXIS_RY else MotionEvent.AXIS_RZ),
        )
        val last = sticksSent[event.deviceId]
        if (last != null && last.indices.all { Math.abs(last[it] - now[it]) < 0.004f }) return
        sticksSent[event.deviceId] = now
        nativePadAnalog(event.deviceId, now[0], now[1], now[2], now[3])
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val device = event.device
        if (event.action == MotionEvent.ACTION_MOVE && device != null &&
            event.isFromSource(InputDevice.SOURCE_JOYSTICK)
        ) sendSticks(event, device)
        if (event.action != MotionEvent.ACTION_MOVE ||
            !event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
            device?.getMotionRange(MotionEvent.AXIS_HAT_X) == null
        ) return super.onGenericMotionEvent(event)
        fun axis(value: Float) = if (value <= -0.5f) -1 else if (value >= 0.5f) 1 else 0
        val x = axis(event.getAxisValue(MotionEvent.AXIS_HAT_X))
        val y = axis(event.getAxisValue(MotionEvent.AXIS_HAT_Y))
        val hat = hats.getOrPut(event.deviceId) { IntArray(2) }
        val hatX = hat[0]
        val hatY = hat[1]
        if (x != hatX || y != hatY) {
            EmulationDiagnostics.hat(event, (x != 0 && x != hatX) || (y != 0 && y != hatY))
            warmedCandidate.set(null)
            wakeCarouselRender()
            if (x != hatX) {
                if (hatX < 0) sendKey(event, KeyEvent.KEYCODE_DPAD_LEFT, false)
                if (hatX > 0) sendKey(event, KeyEvent.KEYCODE_DPAD_RIGHT, false)
                if (x < 0) sendKey(event, KeyEvent.KEYCODE_DPAD_LEFT, true)
                if (x > 0) sendKey(event, KeyEvent.KEYCODE_DPAD_RIGHT, true)
                hat[0] = x
            }
            if (y != hatY) {
                if (hatY < 0) sendKey(event, KeyEvent.KEYCODE_DPAD_UP, false)
                if (hatY > 0) sendKey(event, KeyEvent.KEYCODE_DPAD_DOWN, false)
                if (y < 0) sendKey(event, KeyEvent.KEYCODE_DPAD_UP, true)
                if (y > 0) sendKey(event, KeyEvent.KEYCODE_DPAD_DOWN, true)
                hat[1] = y
            }
        }
        // A stick on the same device still goes through Android's own
        // stick-to-DPAD conversion; the hat state above is idempotent.
        // That conversion only releases a direction once it sees the stick
        // back under the threshold, so the first event after a move is
        // forwarded too, or the direction stays held.
        val stickMoved = Math.abs(event.getAxisValue(MotionEvent.AXIS_X)) >= 0.5f ||
            Math.abs(event.getAxisValue(MotionEvent.AXIS_Y)) >= 0.5f
        val forward = stickMoved || stickForwarded
        stickForwarded = stickMoved
        return if (forward) super.onGenericMotionEvent(event) else true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        SlotBuildBehavior.emulatorButton(keyCode)?.let { button ->
            EmulationDiagnostics.input(keyCode, false, event, button)
            warmedCandidate.set(null)
            wakeCarouselRender()
            nativeKey(button, false)
            return true
        }
        if (isRetroidSlotKey(keyCode, event)) {
            EmulationDiagnostics.input(keyCode, false, event, KeyEvent.KEYCODE_BUTTON_MODE)
            warmedCandidate.set(null)
            wakeCarouselRender()
            nativeKey(KeyEvent.KEYCODE_BUTTON_MODE, false)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) return true
        if (keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            Log.i(TAG, "KONKR MENU BTN_MODE up: Android code=" + keyCode)
        }
        if (!readsKey(keyCode)) return super.onKeyUp(keyCode, event)
        EmulationDiagnostics.input(keyCode, false, event, keyCode)
        warmedCandidate.set(null)
        wakeCarouselRender()
        sendKey(event, keyCode, false, fromStick(event))
        return true
    }

    /** BACK from a Retroid's built-in controller, not the navigation bar. */
    private fun isRetroidSlotKey(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_BACK) return false
        val device = event.device ?: return false
        return !device.isVirtual && device.name.contains("Retroid", ignoreCase = true)
    }

    @Deprecated("Android 12 back key")
    override fun onBackPressed() {
        warmedCandidate.set(null)
        wakeCarouselRender()
        if (nativeIsPlaying()) {
            nativeExitGame()
        } else {
            nativeKey(KeyEvent.KEYCODE_BUTTON_B, true)
            nativeKey(KeyEvent.KEYCODE_BUTTON_B, false)
        }
    }

    private enum class SharedGbaChoice { MGBA, GPSP, CANCEL }

    /** Three-way conflict arbitration. Nothing is written to either
     * cartridge while the page is open; Cancel must abort ROM launch.
     */
    private fun askSharedGbaConflict(): SharedGbaChoice =
        // Cancel is first: an accidental A never changes SRAM.
        SlotAsk.blocking(this, none = SharedGbaChoice.CANCEL) { answer ->
            ShellPages.sharedSaveConflict(
                cancel = { answer(SharedGbaChoice.CANCEL) },
                keepMgba = { answer(SharedGbaChoice.MGBA) },
                keepGpsp = { answer(SharedGbaChoice.GPSP) })
        }

    /** Share Core Saves, two cores whose saves both moved on (GB/GBC, NES,
     *  SNES, Mega Drive). True: keep the other core's; false: this one's;
     *  null: cancelled, the game doesn't start and nothing changes. */
    private fun askCoreSaveConflict(core: String, other: String): Boolean? =
        SlotAsk.blocking<Boolean?>(this, none = null) { answer ->
            ShellPages.coreSaveConflict(core, other,
                cancel = { answer(null) }, keepThis = { answer(false) }, keepOther = { answer(true) })
        }

    /** Issue #116. Null: cancelled (B), the game doesn't start. */
    private fun askFolderSave(): RetroArchStorage.FolderSaveChoice? =
        SlotAsk.blocking<RetroArchStorage.FolderSaveChoice?>(this, none = null) { answer ->
            ShellPages.folderSaveChanged(
                useFolder = { answer(RetroArchStorage.FolderSaveChoice.USE_FOLDER) },
                resume = { answer(RetroArchStorage.FolderSaveChoice.RESUME) })
        }

    private enum class CoreStateChoice { EXISTING, SHARED, CANCEL }

    /** This question is deliberately rare: only Share Saves ON, actual core
     *  change, and an existing destination-core auto-state. The ROM loader
     *  worker waits while the UI thread remains free to handle the answer.
     */
    private fun askCoreSwitchResume(core: String): CoreStateChoice =
        SlotAsk.blocking(this, none = CoreStateChoice.CANCEL) { answer ->
            ShellPages.coreState(core,
                cancel = { answer(CoreStateChoice.CANCEL) },
                inGameSave = { answer(CoreStateChoice.SHARED) },
                state = { answer(CoreStateChoice.EXISTING) })
        }

    /** On the game loader: no game came of this launch. */
    private fun tellLaunchStopped() {
        try {
            cloudUi.onLaunchStopped()
            romUi.onGameEnded()
        } catch (error: Exception) {
            Log.w(TAG, "Sync not told that the launch stopped", error)
        }
    }

    private fun loadGameFromSaf(rawUri: String) {
        val uri = try { Uri.parse(rawUri) } catch (_: Exception) {
            nativeGameError(rawUri, "Invalid ROM URI")
            return
        }
        val queuedAt = SystemClock.elapsedRealtime()
        launchPreparingAt = queuedAt
        LaunchBoost.loadUp()
        gameLoader.execute {
            // A launch that stops here never reaches PLAYING: import and restore need not wait
            // out LaunchWindow for it (review L2).
            fun stopLaunch(message: String) {
                launchPreparingAt = 0L
                nativeGameError(rawUri, message)
                tellLaunchStopped()
            }
            LaunchBoost.join(this@MainActivity)
            LaunchBoost.loadUp()
            val launchStart = SystemClock.elapsedRealtime()
            val queueWait = launchStart - queuedAt
            if (queueWait > 20) {
                Log.i(TAG, "Slot launch queue delay: ${queueWait}ms (waiting for preceding save exports)")
            }
            // Which step failed, for the message on screen (runtime.rs).
            var step = "rom"
            try {
                // Document-provider IDs may contain the complete tree path:
                // keep only the terminal basename before using it for a
                // RetroArch save target, never a provider path or colon prefix.
                val name = uri.lastPathSegment.orEmpty().substringAfterLast('/')
                // SAF ZIPs contain an actual cartridge, not a libretro ZIP
                // input. Inspect the embedded extension before selecting a
                // core, a save target or a private cache extension.
                val ext = if (RomSource.isContainer(name)) {
                    contentResolver.openInputStream(uri)?.use { input ->
                        RomSource.inspect(input, name).extension
                    } ?: error("Cannot inspect cartridge ZIP")
                } else name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
                require(ext in Systems.ROM_EXTENSIONS) { "Unsupported ROM type" }
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest(rawUri.toByteArray(Charsets.UTF_8))
                    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
                val dir = File(cacheDir, "rom-cache").apply { mkdirs() }
                // A disc (hundreds of MB) is read where it is, through an
                // open file descriptor; a cartridge is copied into the cache.
                val disc = Systems.isDisc(ext)
                if (disc && !DiscSource.canOpenByPath()) askAllFilesAccess()
                // A multi-disc game: all its discs linked, behind a playlist.
                val discSet = if (disc) DiscGroups.discsOf(filesDir, rawUri) else null
                require(ext != "m3u" || discSet != null) { "This playlist's discs weren't found" }
                val target = when {
                    discSet != null -> DiscSource.linkSet(this, discSet.discs, digest)
                    disc -> DiscSource.link(this, uri, digest, ext)
                    else -> File(dir, "$digest.$ext")
                }
                // Always open via Android SAF; no assumptions about physical filesystem paths.
                // A cached cartridge is reused only while the ROM document
                // still has the size and date it was copied at.
                val romStamp = if (disc) null else RomWarmCache.sourceStamp(this, uri)
                if (!disc && !RomWarmCache.isFresh(target, romStamp)) {
                    val temp = File(dir, "$digest.tmp")
                    try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            RomSource.useRom(input, name) { raw, embeddedExt ->
                                require(embeddedExt == ext) { "ZIP cartridge type changed" }
                                temp.outputStream().buffered().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    var copied = 0L
                                    while (true) {
                                        val n = raw.read(buffer)
                                        if (n < 0) break
                                        copied += n
                                        require(copied <= RomSource.maxRomBytes(ext)) {
                                            "ROM exceeds ${RomSource.maxRomBytes(ext) shr 20} MiB"
                                        }
                                        output.write(buffer, 0, n)
                                    }
                                    require(copied >= RomSource.MIN_ROM_BYTES) { "ROM too small" }
                                }
                            }
                        } ?: error("Cannot read this ROM")
                        check(temp.renameTo(target)) { "Cannot cache ROM" }
                        RomWarmCache.markFresh(target, romStamp)
                    } finally { temp.delete() }
                    RomWarmCache.trim(dir, target)
                }
                step = "saves"
                val romReadyAt = SystemClock.elapsedRealtime()
                val savedCore = nativeCoreForUri(rawUri)
                // The native pick when it runs this system, else its default core.
                val core = Systems.coreFolder(savedCore, ext)
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                // A system's own save / state folder, else the all-systems one.
                val read = { key: String -> prefs.getString(key, null) }
                val saveSetting = SaveFolders.resolve(read, SAVE_ROOT, ext, core)
                val stateSetting = SaveFolders.resolve(read, STATE_ROOT, ext, core)
                // The name first: the folder can depend on it.
                val named = RetroArchStorage.target(this, rawUri, core, null, null,
                    scannedFileName = when {
                        RomSource.isContainer(name) -> RomSource.archiveSaveFilename(name, ext)
                        // One memory card for all the discs, named after
                        // the game as RetroArch names an .m3u's.
                        discSet != null -> LibraryCache.discFileName(discSet.title)
                        else -> null
                    },
                    saveStem = { stem -> nativeSaveStem(filesDir.absolutePath, core,
                        Systems.saveSystem(ext, ""), rawUri, stem)?.also {
                            check(it.isNotEmpty()) { "This game's save from before the update couldn't be brought along. Nothing was lost; free some space and try again" }
                        } ?: stem })
                tellTakenOver()
                // With the ROMs (the default): the system folder of the ROM folder, when slot. may write
                // there; for a game with copies, that of the first one (AndroidSaveLocator.home).
                var home: String? = null
                if (saveSetting == SaveFolders.WITH_ROMS || stateSetting == SaveFolders.WITH_ROMS) {
                    val game = saveUi.saves.gameForLaunch(rawUri, name, ext, core, named.stem)
                    home = game?.let { saveUi.saves.locator.homeAtLaunch(it) }
                    if (home == null) tellRomFolderReadOnly(uri)
                    if (home != null && saveSetting == SaveFolders.WITH_ROMS && game != null) {
                        saveUi.saves.bringDownloaded(game)
                        val kept = saveUi.saves.keepOtherSaves(game)
                        if (kept != null) runOnUiThread { toast(ShellNotices.otherSaveKept(kept)) }
                    }
                }
                val withRoms = { folder: String? -> if (folder == SaveFolders.WITH_ROMS) home else folder }
                val storage = SlotBuildBehavior.storagePolicy(packageName, withRoms(saveSetting),
                    withRoms(stateSetting), prefs.getBoolean(SHARE_GBA_SAVES, false))
                val shared = named.copy(savesTree = storage.savesRoot?.let(Uri::parse),
                    statesTree = storage.statesRoot?.let(Uri::parse), shareGbaSaves = storage.shareGbaSaves)
                if (discSet != null) DiscGroups.adoptDiscSave(shared.saveLocal, discSet.discs.map { it.second })
                // No save anywhere for this game but slot.'s mirror or a
                // backup has one: offer it (3.0.17). Never stops a launch.
                // BACK on one of its questions returns to the shelf (C8), and the
                // later checks are not asked. An error means start.
                if (launchCheck("Restore on launch") {
                        saveUi.restoreOnLaunch(rawUri, name, ext, core, shared.stem, shared.shareGbaSaves)
                    } == LaunchGo.BACK) {
                    stopLaunch("Save choice cancelled")
                    return@execute
                }
                // A save that never left slot. (a crash, an empty battery) goes to the save folder first, so
                // that the cloud check sees it.
                try {
                    if (RetroArchStorage.copyOwnBack(this, shared) { kept -> cloudUi.copyingBack(rawUri, name, ext, core, shared.stem, kept) }) {
                        cloudUi.saveCopiedBack(core, shared.stem)
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "slot.'s newer save not copied to the folder yet", error)
                }
                // Cloud Saves (3.0.17 G): a newer or missing save from the
                // cloud, within the LAUNCH CHECK BUDGET. Only BACK stops a launch.
                if (launchCheck("Cloud check before launch") {
                        cloudUi.beforeLaunch(rawUri, name, ext, core, shared.stem, shared.shareGbaSaves)
                    } == LaunchGo.BACK) {
                    stopLaunch("Save choice cancelled")
                    return@execute
                }
                // Cloud save states (3.0.18): within what is left of the same budget.
                if (launchCheck("Cloud state check before launch") {
                        cloudUi.states.beforeLaunch(rawUri, name, ext, core, shared.stem, shared.shareGbaSaves,
                            SystemClock.elapsedRealtime() - cloudUi.launchSpentMs())
                    } == LaunchGo.BACK) {
                    stopLaunch("Save choice cancelled")
                    return@execute
                }
                // A save folder that can't be read no longer stops the game
                // (backport of upstream 39db0c3): it starts with slot.'s own
                // saves, and nothing is copied to the folder this time, so a
                // save there that slot. couldn't read is never overwritten.
                // A save put in the folder outside slot. while slot. would
                // resume its own state: the player chooses (upstream #116).
                var folderChoice: RetroArchStorage.FolderSaveChoice? = null
                var startedFrom = emptyList<fyi.slot.konkr.saves.StartedFile>()
                val folderFailed = try {
                    var importing = true
                    var conflictResolved = false
                    while (importing) {
                        try {
                            startedFrom = RetroArchStorage.importBeforeLaunch(this@MainActivity, shared, folderChoice) { kept ->
                                cloudUi.afterImport(rawUri, name, ext, core, shared.stem, shared.shareGbaSaves, kept)
                            }
                            importing = false
                        } catch (error: RetroArchStorage.FolderSaveChanged) {
                            folderChoice = launchStep { askFolderSave() }
                            if (folderChoice == null) {
                                stopLaunch("Save choice cancelled")
                                return@execute
                            }
                        } catch (error: RetroArchStorage.SaveConflict) {
                            // Asked once, as before: still in conflict, the
                            // folder is treated as unreadable below.
                            if (conflictResolved) throw error
                            conflictResolved = true
                            Log.w(TAG, "Conflicting mGBA/gpSP SRAM needs explicit choice", error)
                            when (val choice = launchStep { askSharedGbaConflict() }) {
                                SharedGbaChoice.CANCEL -> {
                                    stopLaunch("Shared save selection cancelled")
                                    return@execute
                                }
                                SharedGbaChoice.MGBA, SharedGbaChoice.GPSP -> {
                                    val source = if (choice == SharedGbaChoice.MGBA)
                                        "mGBA" else "gpSP"
                                    RetroArchStorage.resolveSharedGbaConflict(
                                        this@MainActivity, shared, source)
                                }
                            }
                        }
                    }
                    false
                } catch (error: Exception) {
                    if (shared.savesTree == null && shared.statesTree == null) throw error
                    Log.e(TAG, "Save folder unreadable; starting with slot.'s own saves", error)
                    RetroArchStorage.dropOlderImport(this@MainActivity, shared)
                    true
                }
                if (folderFailed) {
                    runOnUiThread {
                        if (!isDestroyed) toast(ShellNotices.saveFolderUnreadable())
                    }
                }
                if (!folderFailed && ext != "gba" && prefs.getBoolean(SHARE_GBA_SAVES, false)) {
                    // Two cores' saves that both moved on: the player chooses
                    // before either is touched (gb_core_switch decides by
                    // content; a plain newer save is carried at load).
                    val savesDir = File(filesDir, "Saves").absolutePath
                    val other = nativeShareConflict(savesDir, shared.stem, core, ext, target.absolutePath)
                    if (other.isNotEmpty()) {
                        val keepOther = launchStep { askCoreSaveConflict(core, other) }
                        if (keepOther == null) {
                            stopLaunch("Shared save selection cancelled")
                            return@execute
                        }
                        if (!nativeShareResolve(savesDir, shared.stem, core, ext, target.absolutePath, keepOther)) {
                            stopLaunch("Couldn't copy the chosen save; both are unchanged")
                            return@execute
                        }
                    }
                }
                if (!folderFailed) cloudUi.afterImport(rawUri, name, ext, core, shared.stem, shared.shareGbaSaves, startedFrom)
                step = "core"
                // Share Saves never silently chooses an old same-core state
                // over freshly imported cross-core SRAM. A direct same-core
                // launch has no dialogue and behaves exactly as before.
                // Up to 3.2.0 it was kept by the ROM's address.
                val lastCore = "last_gba_core_${shared.privateId}"
                val previous = if (ext == "gba")
                    prefs.getString(lastCore, null) ?: prefs.getString("last_gba_core_$digest", null) else null
                val switched = !folderFailed && ext == "gba" && shared.shareGbaSaves &&
                    previous != null && previous != core
                var resumeChoice = -1 // Existing default Slot behavior.
                if (switched) {
                    val exists = RetroArchStorage.hasCoreAutoState(this@MainActivity, shared)
                    if (RetroArchStorage.shouldOfferCoreResume(
                            shared.shareGbaSaves, previous, core, exists)) {
                        when (launchStep { askCoreSwitchResume(core) }) {
                            CoreStateChoice.CANCEL -> {
                                stopLaunch("Core switch cancelled")
                                return@execute
                            }
                            CoreStateChoice.EXISTING -> {
                                // Do not delete the one-shot SRAM guard until
                                // an explicitly requested external RetroArch
                                // state has actually been decoded and staged.
                                // Existing protected generations remain higher
                                // priority than stale external auto-states.
                                RetroArchStorage.importExplicitExistingState(
                                    this@MainActivity, shared)
                                val lower = RetroArchStorage.coreLower(core)
                                // The previous SRAM-first attempt may have
                                // allocated a generation but never written a
                                // state (e.g. Android killed the app before
                                // Save & Eject). Explicitly choosing the OLD
                                // state must not be masked by that empty
                                // redirect. Completed generations stay valid.
                                val genIndex = File(filesDir,
                                    "Saves/${shared.privateId}.$lower.state-generation.active")
                                if (genIndex.isFile) {
                                    val name = genIndex.readText()
                                    val valid = name.startsWith("${shared.privateId}.$lower.gen-") &&
                                        name.matches(Regex("[a-zA-Z0-9.-]{1,180}"))
                                    val genState = File(filesDir, "Saves/$name.state")
                                    if (!valid) error("Invalid protected state generation")
                                    if (!genState.isFile) {
                                        if (!genIndex.delete()) {
                                            error("Cannot select existing state over empty generation")
                                        }
                                        val hold = File(filesDir,
                                            "Saves/${shared.privateId}.$lower.state-export-protected")
                                        if (hold.isFile && !hold.delete()) {
                                            error("Cannot clear empty generation export guard")
                                        }
                                    }
                                }
                                val skipped = File(filesDir,
                                    "Saves/${shared.privateId}.$lower.skip-resume.once")
                                if (skipped.isFile && !skipped.delete()) {
                                    error("Cannot restore existing state while SRAM guard is active")
                                }
                                resumeChoice = 1
                            }
                            CoreStateChoice.SHARED -> {
                                val lower = RetroArchStorage.coreLower(core)
                                RetroArchStorage.stage(File(filesDir,
                                    "Saves/${shared.privateId}.$lower.skip-resume.once"), byteArrayOf(1))
                                resumeChoice = 0
                            }
                        }
                    } else {
                        // No old state on the new core: start from shared
                        // SRAM, not a state from the previous emulator.
                        resumeChoice = 0
                    }
                }
                if (folderFailed) {
                    activeTargets.remove(rawUri)
                    // What is played now stays in slot. only: Cloud Saves must hear so at the eject.
                    folderlessGames[rawUri] = Folderless(core, saveIsHere = shared.savesTree == null)
                } else {
                    folderlessGames.remove(rawUri)
                    activeTargets[rawUri] = shared
                }
                val readyAt = SystemClock.elapsedRealtime()
                Log.i(TAG, "Slot launch preparation: ROM cache=${romReadyAt - launchStart}ms, " +
                    "RetroArch import=${readyAt - romReadyAt}ms, total=${readyAt - launchStart}ms")
                nativeSetNextResumeMode(resumeChoice)
                // Prepared, not PLAYING yet: import and restore still wait.
                launchPreparingAt = SystemClock.elapsedRealtime()
                nativeGameReady(rawUri, target.absolutePath)
                if (ext == "gba") prefs.edit().putString(lastCore, core).apply()
            } catch (error: Exception) {
                Log.e(TAG, "Could not prepare ROM ($step)", error)
                launchPreparingAt = 0L
                nativeGameError(rawUri, "$step: " + (error.message ?: "Cannot open ROM"))
                tellLaunchStopped()
            }
        }
    }

    private fun publishSensors() {
        val manager = sensorManager
        val mask = sensorTypes.sumOf { (bit, type) ->
            if (manager?.getDefaultSensor(type) != null) bit else 0
        }
        nativeSensorsAvailable(mask)
    }

    private fun updateSensors() {
        val wanted = if (resumed && nativeIsPlaying()) nativeSensorsWanted() else 0
        if (wanted == sensorsListening) return
        val manager = sensorManager ?: return
        manager.unregisterListener(sensorListener)
        for ((bit, type) in sensorTypes) {
            if (wanted and bit == 0) continue
            val sensor = manager.getDefaultSensor(type) ?: continue
            manager.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorsListening = wanted
        Log.i(TAG, "Sensors listening: $wanted")
    }

    private fun stopSensors() {
        if (sensorsListening == 0) return
        sensorManager?.unregisterListener(sensorListener)
        sensorsListening = 0
    }

    private fun pollRumble() {
        if (!resumed || !nativeIsPlaying()) return
        val strength = nativePollRumbleStrength()
        if (strength <= 4096) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRumbleAt < 100L) return
        lastRumbleAt = now
        val device = vibrator ?: return
        if (!device.hasVibrator()) return
        try {
            val intensity = (strength / 257).coerceIn(10, 255)
            device.vibrate(VibrationEffect.createOneShot(45L, intensity))
        } catch (error: RuntimeException) {
            Log.w(TAG, "KONKR rumble unavailable", error)
        }
    }

    private fun startAudio() {
        if (SystemClock.elapsedRealtime() < audioRetryNotBeforeMs.get()) return
        if (!audioRunning.compareAndSet(false, true)) return
        val myGeneration = audioWorkerGeneration.incrementAndGet()
        audioFrameSignal.drainPermits()
        audioThread = Thread({
            // Android's streaming AudioTrack is fed from this app-owned
            // worker. Prefer the platform's documented audio scheduling
            // priority so transient GL/Wi-Fi activity cannot preempt the
            // PCM writer unnecessarily. Do NOT change the playback buffer
            // or add latency to hide actual missing linked game frames.
            try {
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_AUDIO)
                Log.i(TAG, "Audio worker: THREAD_PRIORITY_AUDIO enabled")
            } catch (error: Exception) {
                Log.w(TAG, "Audio priority unavailable; using default worker priority", error)
            }
            var player: AudioTrack? = null
            // F9: the worker owns one reusable PCM buffer (8192 bytes). A
            // JNI read supplies the valid sample count; only that prefix is
            // submitted to AudioTrack, including on a short final read.
            val samples = ShortArray(4096)
            // Do not start the PCM output clock while no libretro samples
            // exist. On the first chunk, preload into AudioTrack then play.
            var awaitingFirstPcm = false
            var rate = 0
            var requestedSpeed = 0
            var stretchUnsupported = false
            // Slot's own stretch stands in for Android's until it cannot keep up.
            var slotStretchOverran = false
            var slotStretching = false
            val ffBurst = FfAudioBurst()
            var observedUnderruns = 0
            var audioProbeAt = 0L
            var emptyAudioReads = 0
            var playedShorts = 0L
            var audioBufferBytes = 0
            // Android's fast mixer (low-latency output) cannot time-stretch,
            // so Fast Forward runs on an ordinary track instead.
            var playerLowLatency = false
            // Diagnostic only: how fast AudioTrack's own playback-head clock
            // advances relative to submitted PCM. No buffer or DSP changes.
            var playbackHeadAtProbe = 0L
            // Read-only beta8 AudioTrack output headroom probe. Capacity is
            // not occupancy; use cumulative submitted frames - playback head.
            var submittedFramesSinceTrackCreate = 0L
            var minimumOutputFrames = Long.MAX_VALUE
            var maximumOutputFrames = 0L
            var outputDepthSamples = 0
            // Native PCM FIFO loss, sampled on this SAME 5s window.
            // These observations never alter the AudioTrack write path.
            var nativeClockBaseline = LongArray(0)
            // Beta9: AudioTrack's hardware timestamp describes its playback
            // clock independently of the emulation and GLSurfaceView clocks.
            val hardwareTimestamp = AudioTimestamp()
            var priorHardwareFrame = -1L
            var priorHardwareTimeNs = -1L
            try {
                while (audioRunning.get() &&
                    audioWorkerGeneration.get() == myGeneration) {
                    val wanted = nativeAudioSampleRate()
                    if (wanted <= 0) {
                        player?.pause()
                        SystemClock.sleep(35)
                        continue
                    }
                    val lowLatency = nativeAudioSpeedPermille() <= 1000
                    // Fast Forward just ended: say what became of its sound, before the track is replaced.
                    if (lowLatency) ffBurst.finish()?.let { Log.i(TAG, it) }
                    if (player == null || rate != wanted || lowLatency != playerLowLatency) {
                        player?.release()
                        val minBytes = AudioTrack.getMinBufferSize(
                            wanted, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
                        )
                        if (minBytes <= 0) {
                            SystemClock.sleep(100)
                            continue
                        }
                        // Preserve the validated low-latency legacy AudioTrack buffer.
                        val bufferBytes = maxOf(16384, minBytes * 2)
                        audioBufferBytes = bufferBytes
                        nativeSetAudioOutputDepth(0, bufferBytes / 4)
                        Log.i(TAG, "Audio diagnostic: rate=$wanted Hz, " +
                            "minBuffer=$minBytes bytes, allocated=$bufferBytes bytes")
                        player = AudioTrack.Builder()
                            .setAudioAttributes(AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_GAME)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                            .setAudioFormat(AudioFormat.Builder()
                                .setSampleRate(wanted)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                            .setBufferSizeInBytes(bufferBytes)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .apply {
                                // Like RetroArch's audio at the panel rate: skip
                                // the normal mixer's extra buffering.
                                if (lowLatency) setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                            }
                            .build()
                        playerLowLatency = lowLatency
                        // Rate control must target the buffer Android really gave us.
                        val capacityFrames = player.bufferCapacityInFrames
                        if (capacityFrames > 0 && capacityFrames != bufferBytes / 4) {
                            audioBufferBytes = capacityFrames * 4
                            nativeSetAudioOutputDepth(0, capacityFrames)
                        }
                        Log.i(TAG, "Audio output: low_latency_requested=$lowLatency " +
                            "performance_mode=${player.performanceMode} " +
                            "capacity_frames=$capacityFrames")
                        rate = wanted
                        requestedSpeed = 0
                        observedUnderruns = 0
                        diagnosticAudioUnderruns = 0
                        emptyAudioReads = 0
                        playedShorts = 0L
                        audioProbeAt = SystemClock.elapsedRealtime()
                        awaitingFirstPcm = true
                        playbackHeadAtProbe = 0L
                        submittedFramesSinceTrackCreate = 0L
                        minimumOutputFrames = Long.MAX_VALUE
                        maximumOutputFrames = 0L
                        outputDepthSamples = 0
                        nativeClockBaseline = nativeAudioClockCounters()
                        priorHardwareFrame = -1L
                        priorHardwareTimeNs = -1L
                    } else if (!awaitingFirstPcm &&
                        player.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        // A paused legacy buffer is reused when the next game has
                        // the same sample rate; it still must be resumed.
                        player.play()
                    }
                    val speed = nativeAudioSpeedPermille().coerceIn(1000, 6000)
                    // A low-latency track always plays at 1x and may refuse
                    // playback parameters; Fast Forward recreates the track.
                    if (slotStretching && speed > 1000 && !playerLowLatency &&
                        nativeFastAudioMode(3)) {
                        Log.w(TAG, "FF audio: slot stretch overran; falling back to a raised pitch")
                        slotStretchOverran = true
                        requestedSpeed = 0
                    }
                    if (speed != requestedSpeed && !playerLowLatency) {
                        requestedSpeed = speed
                        slotStretching = false
                        var stretched = false
                        if (!stretchUnsupported) try {
                            // Android time-stretches at the selected speed while preserving
                            // the ORIGINAL sample pitch (not chipmunk audio).
                            // If the Audio HAL cannot stretch, mute rather
                            // than silently playing an incorrect-pitch stream.
                            val params = PlaybackParams()
                                .setSpeed(speed / 1000f)
                                .setPitch(1.0f)
                                .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_MUTE)
                            player.playbackParams = params
                            stretched = true
                            nativeFastAudioMode(1)
                            Log.i(TAG, "FF audio: speed=${speed / 1000f}x, pitch=1.0x")
                        } catch (error: Exception) {
                            // 3.0.21 (Andrew's Odin, 2026-12-15): some devices refuse the
                            // stretch with "arguments out of range", which used to leave FF
                            // silent while the setting read On. Do not retry it every speed.
                            stretchUnsupported = true
                            Log.w(TAG, "Pitch-preserving FF unsupported at ${speed / 1000f}x; " +
                                "falling back to slot stretch", error)
                        }
                        if (!stretched && !slotStretchOverran) {
                            // Slot shortens the PCM itself, so the track stays at 1x.
                            try { player.setPlaybackRate(rate) } catch (_: Exception) { }
                            nativeFastAudioMode(3)
                            slotStretching = true
                            Log.i(TAG, "FF audio: speed=${speed / 1000f}x, slot stretch")
                        } else if (!stretched) {
                            // The plain resampler works on every device: the sped-up PCM
                            // plays at N times the rate, so it keeps up, with a raised pitch.
                            val pitched = (rate.toLong() * speed / 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            val status = try { player.setPlaybackRate(pitched) } catch (_: Exception) { AudioTrack.ERROR }
                            if (status == AudioTrack.SUCCESS) {
                                nativeFastAudioMode(2)
                                Log.i(TAG, "FF audio: speed=${speed / 1000f}x, pitch raised (no stretch)")
                            } else {
                                Log.w(TAG, "FF audio: playback rate $pitched Hz refused ($status); silent fallback")
                                nativeFastAudioMode(0)
                                try { player.setPlaybackRate(rate) } catch (_: Exception) { }
                            }
                        }
                    }
                    val sampleCount = nativeReadAudioInto(samples)
                    if (sampleCount < 0 || sampleCount > samples.size) {
                        throw IllegalStateException("Invalid native PCM read count: $sampleCount")
                    }
                    EmulationDiagnostics.audio(samples, sampleCount)
                    if (speed > 1000) ffBurst.read(speed, nativeFfAudioState(), samples, sampleCount)
                    if (sampleCount == 0) {
                        emptyAudioReads++
                        // Event-driven wakeup instead of sleeping blindly for 8ms:
                        // GLSurfaceView signals after each libretro callback.
                        // The 30ms timeout is a safety fallback for paused frames.
                        try {
                            audioFrameSignal.tryAcquire(30, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                        audioFrameSignal.drainPermits()
                        continue
                    }
                    audioFrameSignal.drainPermits()
                    // Immutable reference for the inlined PCM writer. Avoid
                    // capturing a mutable nullable AudioTrack in hot-path lambdas.
                    val track = player ?: continue
                    // Observe output depth BEFORE writing: post-write depth
                    // alone hides a playback starvation just before a fresh
                    // libretro chunk arrives. This is a read-only sample.
                    if (!awaitingFirstPcm) {
                        val headBefore = track.playbackHeadPosition.toLong() and 0xffffffffL
                        val depthBefore = (submittedFramesSinceTrackCreate - headBefore)
                            .coerceIn(0L, audioBufferBytes.toLong() / 4L)
                        minimumOutputFrames = minOf(minimumOutputFrames, depthBefore)
                        maximumOutputFrames = maxOf(maximumOutputFrames, depthBefore)
                        outputDepthSamples++
                        // RETROARCH dynamic rate control reads this fill level.
                        nativeSetAudioOutputDepth(depthBefore.toInt(), audioBufferBytes / 4)
                    }
                    // WRITE_BLOCKING can still return a positive *partial*
                    // count (e.g. on a route change). Never silently discard
                    // that PCM suffix, as it would insert an audible gap.
                    // The helper inlines the lambda: no new hot-path objects.
                    // A WRITE_BLOCKING write before play() must never be
                    // larger than the dormant track can hold: an oversized
                    // first burst could deadlock waiting for a playback clock
                    // we have intentionally not started yet. At most 2048
                    // interleaved shorts (~15.6ms at 65,536Hz stereo) are
                    // preloaded; remaining samples are drained AFTER play().
                    val firstLength = if (awaitingFirstPcm) {
                        minOf(sampleCount, 2048)
                    } else sampleCount
                    val firstWritten = AudioWritePolicy.writeComplete(
                        samples, start = 0, length = firstLength
                    ) { offset, remaining ->
                        track.write(samples, offset, remaining, AudioTrack.WRITE_BLOCKING)
                            .also { if (it < 0) throw IllegalStateException("AudioTrack write failed: $it") }
                    }
                    if (awaitingFirstPcm && firstWritten > 0) {
                        track.play()
                        awaitingFirstPcm = false
                        audioProbeAt = SystemClock.elapsedRealtime()
                        playbackHeadAtProbe =
                            track.playbackHeadPosition.toLong() and 0xffffffffL
                    }
                    val written = if (firstWritten == firstLength &&
                        sampleCount > firstLength && audioRunning.get()) {
                        firstWritten + AudioWritePolicy.writeComplete(
                            samples, start = firstLength,
                            length = sampleCount - firstLength
                        ) { offset, remaining ->
                            track.write(samples, offset, remaining, AudioTrack.WRITE_BLOCKING)
                                .also { if (it < 0) throw IllegalStateException("AudioTrack write failed: $it") }
                        }
                    } else firstWritten
                    if (written < sampleCount && audioRunning.get()) {
                        Log.w(TAG, "AudioTrack incomplete PCM write: " +
                            "$written/${sampleCount} shorts")
                    }
                    playedShorts += written.toLong()
                    submittedFramesSinceTrackCreate += written.toLong() / 2L
                    // Sampling after each successful PCM submission is
                    // diagnostic only. No changed writes, latency or clock.
                    val outputHead = track.playbackHeadPosition.toLong() and 0xffffffffL
                    if (speed > 1000) ffBurst.wrote(written, outputHead)
                    val outputDepth = (submittedFramesSinceTrackCreate - outputHead)
                        .coerceIn(0L, audioBufferBytes.toLong() / 4L)
                    minimumOutputFrames = minOf(minimumOutputFrames, outputDepth)
                    maximumOutputFrames = maxOf(maximumOutputFrames, outputDepth)
                    outputDepthSamples++
                    // Diagnostic only; do not modify audio queue, buffer size or
                    // event-driven wakeup. A rise here distinguishes Android
                    // playback underruns from mGBA mixer discontinuities.
                    val probeNow = SystemClock.elapsedRealtime()
                    if (probeNow - audioProbeAt >= 5_000L) {
                        val underflows = player.underrunCount
                        diagnosticAudioUnderruns = underflows
                        if (underflows > observedUnderruns) {
                            Log.i(TAG, "AudioTrack underruns: +${underflows - observedUnderruns}" +
                                " over 5s (total=$underflows, rate=$wanted Hz)")
                        }
                        if (underflows > observedUnderruns) {
                            Log.i(TAG, "Audio diagnostic: rate=$wanted, " +
                                "bufferBytes=$audioBufferBytes, " +
                                "writtenShorts=$playedShorts over 5s, " +
                                "emptyReads=$emptyAudioReads, " +
                                "underrunDelta=${underflows - observedUnderruns}")
                        }
                        val spanMs = (probeNow - audioProbeAt).coerceAtLeast(1L)
                        val expected = wanted.toLong() * 2L * spanMs / 1000L
                        val nativeClockNow = nativeAudioClockCounters()
                        val nativeWindow = AudioClockWindow.between(
                            nativeClockBaseline, nativeClockNow)
                        nativeClockBaseline = nativeClockNow
                        // Report the exact source of FIFO sample loss. This
                        // is one 5s log line, never a per-audio-read probe.
                        if (nativeWindow != null) {
                            Log.i(TAG, "Audio FIFO loss: " +
                                "overflow_events=${nativeWindow.fifoOverflowEvents} " +
                                "dropped_shorts=${nativeWindow.fifoDroppedShorts} " +
                                "queued_now_shorts=${nativeAudioQueuedShorts()}")
                        }
                        val playbackHead = player.playbackHeadPosition.toLong() and 0xffffffffL
                        // Playback position is 32-bit and can wrap. Count actual
                        // advanced frames, not wall-clock guesses. On certain HALs
                        // this freezes during underrun, which is useful evidence.
                        val playbackFrames = (playbackHead - playbackHeadAtProbe) and 0xffffffffL
                        playbackHeadAtProbe = playbackHead
                        // Report even when there are no underruns, to isolate
                        // PCM producer starvation from AudioTrack HAL behaviour.
                        var hardwareRatePpm = Double.NaN
                        var hardwareSpanMs = 0L
                        if (track.getTimestamp(hardwareTimestamp)) {
                            if (priorHardwareFrame >= 0L &&
                                hardwareTimestamp.framePosition > priorHardwareFrame &&
                                hardwareTimestamp.nanoTime > priorHardwareTimeNs) {
                                val hardwareFrames = hardwareTimestamp.framePosition - priorHardwareFrame
                                val hardwareNs = hardwareTimestamp.nanoTime - priorHardwareTimeNs
                                hardwareSpanMs = hardwareNs / 1_000_000L
                                hardwareRatePpm = (
                                    hardwareFrames.toDouble() * 1_000_000_000.0 /
                                    hardwareNs.toDouble() / wanted.toDouble() - 1.0
                                ) * 1_000_000.0
                            }
                            priorHardwareFrame = hardwareTimestamp.framePosition
                            priorHardwareTimeNs = hardwareTimestamp.nanoTime
                        }
                        Log.i(TAG, "AudioTrack hardware clock: " +
                            "rate_delta_ppm=${if (hardwareRatePpm.isFinite()) hardwareRatePpm else -1.0} " +
                            "hardware_span_ms=$hardwareSpanMs")
                        Log.i(TAG, "AudioTrack queue depth: " +
                            "sample_count=$outputDepthSamples " +
                            "minimum_ms=${if (minimumOutputFrames == Long.MAX_VALUE) -1.0 else minimumOutputFrames * 1000.0 / wanted} " +
                            "maximum_ms=${maximumOutputFrames * 1000.0 / wanted} " +
                            "buffer_capacity_ms=${audioBufferBytes * 250.0 / wanted}")
                        Log.i(TAG, "A12 PCM pacing: rate=$wanted span_ms=$spanMs " +
                            "written_shorts=$playedShorts expected_shorts=$expected " +
                            "playback_frames=$playbackFrames submitted_frames=${playedShorts / 2L} " +
                            "speed_permille=$requestedSpeed " +
                            "empty_reads=$emptyAudioReads queued_shorts=${nativeAudioQueuedShorts()} " +
                            "underruns=${underflows - observedUnderruns}")
                        observedUnderruns = underflows
                        playedShorts = 0L
                        minimumOutputFrames = Long.MAX_VALUE
                        maximumOutputFrames = 0L
                        outputDepthSamples = 0
                        emptyAudioReads = 0
                        audioProbeAt = probeNow
                    }
                }
            } catch (error: Exception) {
                if (audioRunning.get() && audioWorkerGeneration.get() == myGeneration) {
                    // A fatal negative write, route loss or stream exception
                    // gets a bounded 1s recovery delay. No UI-thread join or
                    // expanded PCM buffers; the existing heartbeat restarts it.
                    audioRetryNotBeforeMs.set(SystemClock.elapsedRealtime() + 1_000L)
                    Log.e(TAG, "Android AudioTrack error; worker will recover", error)
                }
            } finally {
                runCatching { player?.stop() }.onFailure {
                    Log.w(TAG, "AudioTrack stop cleanup failed", it)
                }
                runCatching { player?.release() }.onFailure {
                    Log.w(TAG, "AudioTrack release cleanup failed", it)
                }
                if (audioWorkerGeneration.get() == myGeneration) {
                    audioRunning.set(false)
                    audioThread = null
                }
            }
        }, "SlotKONKR-Audio").apply { isDaemon = true; start() }
    }

    private fun stopAudio() {
        audioWorkerGeneration.incrementAndGet() // revoke previous thread ownership
        audioRunning.set(false)
        // Unblock the audio worker if it is waiting on a video frame.
        audioFrameSignal.release()
        audioThread?.interrupt()
        audioThread = null
    }

    /**
     * Read SAF ROM fingerprints exclusively off UI/audio/GL threads. Only
     * the complete ROM MD5 is forwarded to the native RA preparation queue.
     */
    private fun startRaSmartCache() {
        if (isDestroyed || RaAccount.configuredUser(filesDir) == null) return
        if (!raSmartRunning.compareAndSet(false, true)) return
        try {
            raSmartWorker.execute {
                try {
                    val manager = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val caps = manager?.getNetworkCapabilities(manager.activeNetwork)
                    if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true)
                        return@execute
                    RaSmartCache.indexAndPrefetch(applicationContext, filesDir,
                        isPlaying = { nativeIsPlaying() },
                        awaitForeground = {
                            // While Android is asleep, keep already submitted HTTP
                            // cache downloads going, but park the SAF indexer.
                            synchronized(raSmartForeground) {
                                while (!resumed && !Thread.currentThread().isInterrupted) {
                                    raSmartForeground.wait()
                                }
                            }
                            if (Thread.currentThread().isInterrupted)
                                throw InterruptedException()
                        },
                        submit = { hash, console -> nativeRaPrefetchHash(hash, console) })
                } catch (_: Exception) {
                    Log.w(TAG, "RA Smart Cache indexing postponed")
                } finally {
                    raSmartRunning.set(false)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            raSmartRunning.set(false)
        }
    }

    /** Label passes run on the carousel, never in a game. */
    private fun autoLabelsMayRun(): Boolean =
        resumed && !isDestroyed && !nativeIsPlaying()

    /**
     * Without a validated network a personal build still labels its pocket carts, from the
     * scans and lists it holds (label worker only).
     */
    private fun labelPocketCartsOffline() {
        if (!HomeCartLabels.hasBundledLabels(applicationContext)) return
        for (pass in 1..20) {
            val more = HomeCartLabels.fill(applicationContext, { autoLabelsMayRun() },
                { uri -> autoLabelUpdates.add(uri) }, pocketOnly = true)
            if (!more || HomeCartLabels.nextDelayMs() > 0L) break
        }
    }

    /** A start the gate refused is asked again once its gap is over. */
    private fun scheduleRefusedLabels() {
        val wait = autoLabelGate.refusedWaitMs(android.os.SystemClock.elapsedRealtime()) ?: return
        uiHandler.removeCallbacks(autoLabelsRefused)
        uiHandler.postDelayed(autoLabelsRefused, wait)
    }

    private fun startAutoCartLabels(reason: LabelPassGate.Reason) {
        if (!autoLabelsMayRun()) return
        if (!autoLabelGate.shouldStart(reason, android.os.SystemClock.elapsedRealtime())) {
            scheduleRefusedLabels()
            return
        }
        if (reason == LabelPassGate.Reason.FOREGROUND || reason == LabelPassGate.Reason.NETWORK_SEEN ||
            reason == LabelPassGate.Reason.NETWORK_BACK) autoLabelsRetryOffline.set(true)
        if (!autoLabelsRunning.compareAndSet(false, true)) {
            // A short Studio visit may return before the previous worker exits.
            autoLabelsRestartRequested.set(true)
            if (!autoLabelsRunning.compareAndSet(false, true)) return
        }
        autoLabelsRestartRequested.set(false)
        try {
            autoLabelsWorker.execute {
                var anotherBatch = false
                var noNetwork = false
                val offlineBefore = LabelNet.offlineCount()
                autoLabelGate.began()
                val passStarted = LabelTiming.clock()
                var adoptMs = 0L
                fun adopt() {
                    val start = LabelTiming.clock()
                    adoptMovedLabels()
                    adoptMs += LabelTiming.clock() - start
                }
                // How long until the earliest cart of any pass is due.
                var waitMs = Long.MAX_VALUE
                if (autoLabelsChainBase < 0) {
                    autoLabelsChainBase = AutoCartLabelDiagnostics.snapshot().saved
                }
                try {
                    // Moved ROMs get their labels back first: it needs no network.
                    adopt()
                    val manager = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val caps = manager?.getNetworkCapabilities(manager.activeNetwork)
                    if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) {
                        Log.i("SlotAutoLabels", "Deferred: Android default Internet network is not validated")
                        autoLabelsNetworkLost.set(true)
                        noNetwork = true
                        // The network's callback is the usual wake-up; this is for a missed one.
                        anotherBatch = true
                        waitMs = LABELS_UNVALIDATED_RECHECK_MS
                        labelPocketCartsOffline()
                        return@execute
                    }
                    if (autoLabelsNetworkLost.getAndSet(false)) AutoCartLabels.networkBack()
                    if (autoLabelsRetryOffline.getAndSet(false)) AutoCartLabels.offlineBack()
                    // Exactly the production 1.2.0 callback: enqueue a
                    // successful saved label for an idle carousel repaint.
                    // Status/UI snapshots are completely separate.
                    val keepGoing = { autoLabelsMayRun() }
                    // The network is validated: carts that ran out of tries
                    // during an earlier outage get a fresh (bounded) budget.
                    val rearmed = AutoCartLabels.rearmExhausted()
                    if (rearmed > 0) Log.i("SlotAutoLabels", "Retry budget renewed for $rearmed carts")
                    // A game's "Rescrape label" (SELECT menu, R1): only that
                    // game, before the library's passes.
                    AutoCartLabels.runRescrapes(applicationContext, keepGoing,
                        onSaved = { uri -> autoLabelUpdates.add(uri) },
                        onDone = { _, _, saved, removed ->
                            uiHandler.post { toastRescrapeResult(saved, removed) }
                        })
                    HomeCartLabels.announce(applicationContext)
                    if (AutoCartLabels.fill(applicationContext,
                            shouldContinue = keepGoing,
                            onSaved = { uri -> autoLabelUpdates.add(uri) }))
                        waitMs = minOf(waitMs, AutoCartLabels.nextBatchDelayMs())
                    // NES, Super Nintendo and Mega Drive labels from ScreenScraper.
                    if (HomeCartLabels.fill(applicationContext,
                            shouldContinue = keepGoing,
                            onSaved = { uri -> autoLabelUpdates.add(uri) }))
                        waitMs = minOf(waitMs, HomeCartLabels.nextDelayMs())
                    // PlayStation and TurboGrafx-CD covers (libretro-thumbnails).
                    if (DiscLabels.fill(applicationContext,
                            shouldContinue = keepGoing,
                            onSaved = { uri -> autoLabelUpdates.add(uri) }))
                        waitMs = minOf(waitMs, DiscLabels.nextDelayMs())
                    anotherBatch = waitMs != Long.MAX_VALUE
                    // The labels just saved go into the label cache's index.
                    if (keepGoing()) adopt()
                } catch (error: Exception) {
                    Log.w("SlotAutoLabels", "Automatic artwork deferred", error)
                } catch (error: LinkageError) {
                    // A label helper that can't load (ExceptionInInitializerError)
                    // must cost the labels, never the app.
                    Log.e("SlotAutoLabels", "Automatic artwork unavailable", error)
                } finally {
                    val ended = android.os.SystemClock.elapsedRealtime()
                    autoLabelGate.ended(ended, if (anotherBatch) ended + waitMs else null, noNetwork,
                        offline = LabelNet.offlineCount() != offlineBefore)
                    Log.i(LabelTiming.TAG, LabelTiming.pass(reason.name, LabelTiming.clock() - passStarted,
                        adoptMs, if (anotherBatch) waitMs else -1L))
                    scheduleRefusedLabels()
                    autoLabelsRunning.set(false)
                    val recheck = autoLabelsRestartRequested.getAndSet(false)
                    val report = AutoCartLabelDiagnostics.snapshot()
                    val added = (report.saved - autoLabelsChainBase.coerceAtLeast(0)).coerceAtLeast(0)
                    // Only waiting for a next try: nothing runs, so no indicator stays up.
                    if (anotherBatch && !recheck && waitMs > LABELS_SOON_MS) {
                        Log.i("SlotAutoLabels", "Labels waiting: next try in ${waitMs / 1000}s")
                        autoLabelsChainBase = -1
                        uiHandler.post {
                            if (::autoLabelIndicator.isInitialized) {
                                if (added > 0 && resumed && !isDestroyed && !nativeIsPlaying())
                                    autoLabelIndicator.finished(added)
                                else autoLabelIndicator.hide()
                            }
                        }
                    }
                    if (!anotherBatch && !recheck) autoLabelsChainBase = -1
                    if (!anotherBatch && !recheck && report.total > 0) {
                        Log.i("SlotAutoLabels",
                            "ART_SUMMARY examined=${report.checked}/${report.total} " +
                                "saved=${report.saved} not_found=${report.notFound} " +
                                "network_error=${report.networkError} " +
                                "invalid_artwork=${report.invalidArtwork} " +
                                "other_error=${report.otherError}")
                        uiHandler.post {
                            if (::autoLabelIndicator.isInitialized) {
                                if (resumed && !isDestroyed && !nativeIsPlaying())
                                    autoLabelIndicator.finished(added)
                                else autoLabelIndicator.hide()
                            }
                        }
                    } else if (!anotherBatch && !recheck && report.total == 0) {
                        // No indexed ROMs or network yet: never leave an
                        // old spinner visible while the worker is stopped.
                        uiHandler.post {
                            if (::autoLabelIndicator.isInitialized) autoLabelIndicator.hide()
                        }
                    }
                    // A rescrape cut short mid-pass is queued again and needs its own start.
                    if ((anotherBatch || recheck || LabelRescrape.pending()) && autoLabelsMayRun()) {
                        // A pause between bounded batches prevents continuous
                        // ROM reads and leaves the carousel's render thread free.
                        // Wait until the earliest bounded network/DAT
                        // retry is due. Fresh unchecked ROMs follow one
                        // second after the previous batch.
                        // A queued "Rescrape label" doesn't wait for a retry backoff.
                        uiHandler.removeCallbacks(autoLabelsAgain)
                        uiHandler.postDelayed(autoLabelsAgain,
                            // Without a network a queued rescrape waits too (no 1 s loop).
                            if (recheck || !anotherBatch || (LabelRescrape.pending() && !noNetwork)) 1_000L
                            else maxOf(1_000L, waitMs))
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            autoLabelsRunning.set(false)
        }
    }

    /** The label cache (label worker only): a failure costs the hand-over, not the passes. */
    private fun adoptMovedLabels() {
        try {
            AutoCartLabels.adopt(applicationContext) { uri -> autoLabelUpdates.add(uri) }
        } catch (error: Exception) {
            Log.w("SlotAutoLabels", "Moved labels not adopted", error)
        }
    }

    /** Android-confirmed internet access, not Wi-Fi enabled or cached RA metadata.
     * Snapshotted when the game-ready notice is queued; no HTTP request on UI.
     */
    private fun hasValidatedInternet(): Boolean = try {
        val manager = raConnectivity
            ?: (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager)
        val capabilities = manager?.getNetworkCapabilities(manager.activeNetwork)
        capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    } catch (_: RuntimeException) {
        false
    }

    private fun startRaNetworkWatch() {
        try {
            val manager = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            manager.registerDefaultNetworkCallback(raConnectivityCallback)
            raConnectivity = manager
        } catch (error: Exception) {
            // No background polling fallback: the HTTP engine already retries
            // with bounded exponential backoff when notifications are unavailable.
            Log.w(TAG, "RA network reconnect callback unavailable")
        }
    }

    /** Snapshot provided by the native renderer, never a network operation. */
    private fun retroAchievementsStatus(): String {
        val raw = nativeRaStatus() ?: return "Preparing"
        return try {
            when (JSONObject(raw).optString("state", "Disabled")) {
                "Ready" -> "Online"
                "Syncing" -> "Preparing"
                "Offline" -> "Offline"
                "Attention" -> "Needs attention"
                else -> "Inactive"
            }
        } catch (_: Exception) { "Unknown" }
    }

    private fun refreshRaPanel(panel: RaPanelDialog, username: String) {
        scanner.execute {
            val hasPrevious = RaDiagnostics.lastSnapshot(username) != null
            val snapshot = RaDiagnostics.inspect(
                filesDir, username,
                onRulesReady = if (hasPrevious) null else { partial ->
                    runOnUiThread {
                        if (!isDestroyed) panel.update(retroAchievementsStatus(), hasValidatedInternet(), partial)
                    }
                }
            )
            runOnUiThread {
                if (!isDestroyed) panel.update(retroAchievementsStatus(), hasValidatedInternet(), snapshot)
            }
        }
    }

    /**
     * Confirm flush of earned awards, then await BOTH account-scoped native
     * workers before revoking credentials. Keep Slot running throughout.
     */
    private fun confirmRaSignOut(panel: RaPanelDialog, username: String) {
        if (nativeIsPlaying()) {
            toast("Eject your game before signing out.")
            return
        }
        scanner.execute {
            val pending = RaDiagnostics.pendingForSignOut(filesDir, username)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val message = when {
                    pending == null ->
                        "Couldn't check for unlocks waiting to sync. They stay on this console. " +
                            "Sign in as $username again to sync them."
                    pending > 0 ->
                        "$pending unlocks are waiting to sync for $username. " +
                            "They stay on this console. Sign in again to sync them; " +
                            "very old unlocks may expire."
                    else ->
                        "Sign out of $username? Your unlocks and downloaded game data stay on this console."
                }
                var problem: String? = null
                SlotPageHost(this).open(ShellPages.raSignOut(message, { problem }) {
                    val unsaved = runCatching {
                        JSONObject(nativeRaStatus() ?: "{}").optBoolean("unsaved", false)
                    }.getOrDefault(false)
                    if (unsaved) {
                        problem = ShellText.RA_UNSAVED
                    } else {
                        close()
                        flushRaBeforeSignOut(panel, username, 0)
                    }
                })
            }
        }
    }

    /** Try up to ~2.5s without blocking the UI or the game/emulator threads. */
    private fun flushRaBeforeSignOut(panel: RaPanelDialog, username: String, attempt: Int) {
        if (isDestroyed || nativeIsPlaying()) return
        if (attempt >= 25) {
            toast("Unlocks still saving. Sign-out cancelled.")
            return
        }
        view.queueEvent {
            val ready = nativeRaFlushReady()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (ready) {
                    stopRaBeforeSignOut(panel, username, 0)
                } else {
                    uiHandler.postDelayed({
                        flushRaBeforeSignOut(panel, username, attempt + 1)
                    }, 100L)
                }
            }
        }
    }

    /**
     * Native stop is asynchronous: wait for the evaluator AND for any HTTPS
     * request already in progress, before deleting the old session token.
     * On failure/timeout, leave the account configured and its awards intact.
     */
    private fun stopRaBeforeSignOut(panel: RaPanelDialog, username: String, attempt: Int) {
        if (isDestroyed || nativeIsPlaying()) return
        if (attempt >= 150) {
            toast("Couldn't sign out. Restart slot. and try again.")
            return
        }
        view.queueEvent {
            val ready = nativeRaStopReady()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (!ready) {
                    uiHandler.postDelayed({
                        stopRaBeforeSignOut(panel, username, attempt + 1)
                    }, 100L)
                    return@runOnUiThread
                }
                // The old-account workers have acknowledged termination.
                // Retain cached awards and game data for later sync.
                val success = RaAccount.beginSignOut(filesDir, username)
                    && RaAccount.finishPendingSignOut(filesDir)
                if (success) {
                    panel.dismiss()
                    toast("Signed out of RA. Unlocks kept.")
                    openRetroAchievementsAccount()
                } else {
                    toast("Sign-out unfinished. Unlocks kept.")
                }
            }
        }
    }

    /** The account panel uses the exact Slot label font instead of Android's AlertDialog. */
    private fun openRetroAchievementsAccount() {
        val existing = RaAccount.configuredUser(filesDir)
        if (existing != null) {
            lateinit var panel: RaPanelDialog
            panel = RaPanelDialog(
                activity = this, username = existing,
                onRefresh = { refreshRaPanel(panel, existing) },
                onSignOut = { confirmRaSignOut(panel, existing) },
                onDismiss = {
                    activeRaPanel = null
                    nativeExternalReturn()
                }
            )
            activeRaPanel = panel to existing
            panel.show()
            // Show last known values immediately when reopening the dashboard.
            // They are refreshed safely in the background on every opening.
            RaDiagnostics.lastSnapshot(existing)?.let {
                panel.update(retroAchievementsStatus(), hasValidatedInternet(), it)
            }
            refreshRaPanel(panel, existing)
            // Badge downloads continue in the native HTTP worker; update this
            // read-only dashboard automatically without requiring a new tap.
            val liveUpdates = object : Runnable {
                override fun run() {
                    if (isDestroyed || !panel.isShowing()) return
                    refreshRaPanel(panel, existing)
                    uiHandler.postDelayed(this, 15_000L)
                }
            }
            uiHandler.postDelayed(liveUpdates, 15_000L)
            return
        }

        // A successful login transitions directly to the RA dashboard.
        var openingDashboard = false
        val form = RaSignInForm()
        val host = SlotPageHost(this, onClosed = {
            if (!openingDashboard && !isDestroyed) nativeExternalReturn()
        })
        lateinit var page: fyi.slot.konkr.ui.SlotPage
        page = ShellPages.raSignIn(form) {
            val name = form.username.trim()
            val secret = form.password
            if (name.isEmpty() || secret.isEmpty()) {
                form.problem = ShellText.RA_NEEDS_BOTH
            } else {
                form.password = "" // Don't leave credentials in the form.
                form.problem = null
                form.signing = true
                update()
                busy = true
                raLoginWorker.execute {
                    var result: RaAccount.Result? = null
                    try {
                        result = RaAccount.authenticateAndSave(filesDir, name, secret)
                    } finally {
                        runOnUiThread {
                            if (isDestroyed) return@runOnUiThread
                            form.signing = false
                            if (host.isCurrent(page)) host.busy = false
                            when (val done = result) {
                                is RaAccount.Result.Connected -> {
                                    openingDashboard = true
                                    host.close()
                                    nativeRaAccountConfigured()
                                    startRaSmartCache()
                                    openRetroAchievementsAccount()
                                    toast("Signed in as " + done.username +
                                        ". Preparing achievements…")
                                }
                                is RaAccount.Result.Failed -> {
                                    form.problem = done.message
                                    if (host.isCurrent(page)) host.update()
                                }
                                null -> if (host.isCurrent(page)) host.update()
                            }
                        }
                    }
                }
            }
        }
        host.open(page)
    }

    private fun pollSystemStatus() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatusPoll < 15000L) return
        lastStatusPoll = now
        // PR #2 by Its-TroyM: JNI passes locale-independent 24h ASCII;
        // Slot's native saved preference handles 12h AM/PM presentation.
        val clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT)
            .format(java.util.Date())
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) (100 * level / scale).coerceIn(0, 100)
            else -1
        val state = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        // Some handhelds (the Retroid Pocket Classic) report NOT_CHARGING or
        // DISCHARGING while on a weak USB port: plugged in counts as charging.
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = state == BatteryManager.BATTERY_STATUS_CHARGING ||
            state == BatteryManager.BATTERY_STATUS_FULL || plugged != 0
        nativeSystemStatus(clock, percent, charging)

    }

    /** OFF is the safe default, including upgrades from pre-option builds.
     *  Never merge mGBA/gpSP state files; enabling opt-in affects only the
     *  next ROM launch and refuses genuine two-core SRAM conflicts.
     */
    private fun toggleShareGbaSaves() {
        if (nativeIsPlaying()) {
            toast(ShellNotices.ejectFirst())
            return
        }
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val enabled = !prefs.getBoolean(SHARE_GBA_SAVES, false)
        if (!prefs.edit().putBoolean(SHARE_GBA_SAVES, enabled).commit()) {
            toast(ShellNotices.settingNotSaved())
            return
        }
        nativeSetShareSaves(enabled)
        toast(ShellNotices.shareCoreSaves(enabled))
    }

    private fun refreshLibrary() {
        val roots = romRoots()
        if (roots.isEmpty()) {
            // The picker covers slot at once: a toast stays over it, the banner would not.
            ShellNotices.noRomFolder().let {
                SlotToast.makeText(this, "${it.title}\n${it.hint}", Toast.LENGTH_SHORT).show()
            }
            openRomFolderPicker()
            return
        }
        roots.firstOrNull { !canReadFolder(it.uri) }?.let { root ->
            val which = root.system?.let { "${it.label} ROM folder" } ?: "ROM folder"
            ShellNotices.folderAccessExpired(which).let {
                SlotToast.makeText(this, "${it.title}\n${it.hint}", Toast.LENGTH_SHORT).show()
            }
            openRomFolderPicker(root.system)
            return
        }
        scanLibrary(roots)
    }

    /** Every ROM folder: each system's own, then All Systems. */
    private fun romRoots(): List<RomFolders.Root> {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val own = RomFolders.System.entries.mapNotNull { system ->
            prefs.getString(RomFolders.key(system), null)?.let { system to it }
        }.toMap()
        return RomFolders.roots(prefs.getString(ROM_ROOT, null), own,
            RomFolders.parseMore(prefs.getString(RomFolders.MORE, null)))
    }

    /** Told once a run: the ROM folder was chosen before slot. kept saves
     *  with the ROMs, so it may only read there. */
    @Volatile private var romFolderReadOnlyTold = false

    private fun tellRomFolderReadOnly(game: Uri) {
        if (romFolderReadOnlyTold || saveUi.saves.locator.canWrite(game)) return
        romFolderReadOnlyTold = true
        runOnUiThread { toast(ShellNotices.romFolderReadOnly()) }
    }

    /** Asked once a run: discs need All files access (DiscSource.realPath). */
    @Volatile private var allFilesAsked = false

    private fun askAllFilesAccess() {
        if (allFilesAsked || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        allFilesAsked = true
        runOnUiThread {
            SlotPageHost(this).open(ShellPages.allowDiscs {
                val intent = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName"))
                try {
                    startActivity(intent)
                } catch (error: ActivityNotFoundException) {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            })
        }
    }

    private fun canReadFolder(uri: String): Boolean {
        val tree = Uri.parse(uri)
        return contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
    }

    /** A chosen ROM folder's short name. */
    private fun romFolderName(uri: String?): String? = uri?.let {
        try {
            RomFolders.shortName(DocumentsContract.getTreeDocumentId(Uri.parse(it)))
        } catch (error: IllegalArgumentException) {
            null
        }
    }

    /** The folder pages' window: it stays up under a system picker, and follows what was picked. */
    private var folderHost: SlotPageHost? = null

    private fun newFolderHost() = SlotPageHost(this).also { folderHost = it }

    private var folderPickerAt = 0L

    /** From a folder page, which stays up: a double press must not open two pickers. */
    private fun pickOnce(open: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (now - folderPickerAt < 1_000L) return
        folderPickerAt = now
        open()
    }

    private fun romFolderState(): RomFolderState {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val all = prefs.getString(ROM_ROOT, null)
        val more = RomFolders.parseMore(prefs.getString(RomFolders.MORE, null))
        return RomFolderState(
            folders = (listOfNotNull(all) + more).map { romFolderName(it) ?: "unavailable" },
            hasAll = all != null,
            more = more.isNotEmpty(),
            own = RomFolders.System.entries.filter { prefs.getString(RomFolders.key(it), null) != null }
                .map { it.short })
    }

    /** Library > ROM Folder: one folder for every system, or a
     *  folder of one system's own. The first time, straight to the picker. */
    private fun chooseRomFolder() {
        val now = romFolderState()
        if (!now.hasAll && !now.more && now.own.isEmpty()) {
            openRomFolderPicker()
            return
        }
        val host = newFolderHost()
        host.open(ShellPages.romFolders(::romFolderState,
            pickAll = { pickOnce { openRomFolderPicker() } },
            addFolder = { pickOnce { openRomFolderPicker(more = true) } },
            remove = { chooseRomFolderToRemove(host) },
            oneSystem = { chooseRomSystem(host) }))
    }

    /** Library > ROM Folder > Remove a Folder: one of the All Systems
     *  folders leaves the library (its games leave the shelves; saves and
     *  states are not touched). Removing the first one makes the next first. */
    private fun chooseRomFolderToRemove(host: SlotPageHost) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val all = prefs.getString(ROM_ROOT, null)
        val more = RomFolders.parseMore(prefs.getString(RomFolders.MORE, null))
        val folders = listOfNotNull(all) + more
        host.open(ShellPages.removeRomFolder(folders.map { it to (romFolderName(it) ?: "Unavailable folder") }) {
            folder ->
            val left = folders.filter { it != folder }
            val saved = prefs.edit().apply {
                if (left.isEmpty()) remove(ROM_ROOT) else putString(ROM_ROOT, left.first())
                putString(RomFolders.MORE, RomFolders.encodeMore(left.drop(1)))
            }.commit()
            toast(if (saved) ShellNotices.folderRemoved(romFolderName(folder) ?: "That folder")
                else ShellNotices.settingNotSaved())
            if (saved) rescanRomFolders()
        })
    }

    /** Which system gets a ROM folder of its own. */
    private fun chooseRomSystem(host: SlotPageHost) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val systems = RomFolders.System.entries
        host.open(ShellPages.chooseSystem("rom-systems", systems.map { it.name to it.label }) { key ->
            val system = systems.first { it.name == key }
            if (prefs.getString(RomFolders.key(system), null) == null) pickOnce { openRomFolderPicker(system) }
            else chooseRomSystemFolder(host, system)
        })
    }

    /** A system that already has its own ROM folder: choose another one,
     *  or go back to the All Systems folder. */
    private fun chooseRomSystemFolder(host: SlotPageHost, system: RomFolders.System) {
        host.open(ShellPages.systemFolder("rom-folder-${system.name}", "${system.short} ROM FOLDER",
            current = {
                romFolderName(getSharedPreferences(PREFS, MODE_PRIVATE).getString(RomFolders.key(system), null))
            },
            another = { pickOnce { openRomFolderPicker(system) } },
            useAll = {
                val saved = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .remove(RomFolders.key(system)).commit()
                toast(if (saved) ShellNotices.usesAllSystems(system.label)
                    else ShellNotices.settingNotSaved())
                if (saved) rescanRomFolders()
            }))
    }

    /** After the ROM folders change: the new library, or the first-run shelf. */
    private fun rescanRomFolders() {
        val roots = romRoots()
        if (roots.isEmpty()) nativeSetShelfStatus(shelfNone) else scanLibrary(roots)
        romUi.onFoldersChanged()
        setupUi.onFoldersChanged()
    }

    /** A chosen folder's short name, or null when it isn't a folder tree. */
    private fun folderName(uri: String?): String? = uri?.let {
        if (it == SaveFolders.WITH_ROMS) return@let "with the ROMs"
        try {
            SaveFolders.shortName(RetroArchStorage.rootId(Uri.parse(it)))
        } catch (error: IllegalArgumentException) {
            null
        }
    }

    private fun saveFolderSummary(states: Boolean): String {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val base = SaveFolders.base(states)
        return ShellText.saveFolderSummary(states,
            folderName(prefs.getString(base, null) ?: SaveFolders.WITH_ROMS),
            SaveFolders.Console.entries
                .filter { prefs.getString(SaveFolders.key(base, it), null) != null }.map { it.short })
    }

    /** Library > Save Folder / Save State Folder: one folder for every
     *  system, or a folder of one system's own. Each folder keeps
     *  RetroArch's per-core subfolders. */
    private fun chooseSharedFolder(states: Boolean) {
        SlotBuildBehavior.externalFolderRestrictionMessage(packageName)?.let { restriction ->
            toast(restriction)
            return
        }
        val host = newFolderHost()
        host.open(ShellPages.saveFolder(states, { saveFolderSummary(states) },
            allSystems = { pickOnce { openSharedFolderPicker(SaveFolders.requestCode(states, null)) } },
            oneSystem = { chooseFolderConsole(host, states) },
            withRoms = {
                // Each system's folder of the ROM folder, in its core's folder
                // (gba/mGBA/): the default. A system's own folder still wins.
                val saved = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .remove(SaveFolders.base(states)).commit()
                toast(if (saved) ShellNotices.savesWithRoms(states)
                    else ShellNotices.settingNotSaved())
            },
            // 3.0.17: a saves/ folder beside the ROM folder. SaveUi asks for
            // the parent folder, shows its copy plan and copies (never moves);
            // it replaces the whole-folder transfer, so none is started here.
            nextToGames = {
                try {
                    saveUi.startSiblingFlow { folder ->
                        // On the game loader, before SaveUi's copy.
                        val saved = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putString(SAVE_ROOT, folder.toString()).commit()
                        if (saved) Log.i(TAG, "Save folder set next to the games: $folder")
                        else Log.w(TAG, "Couldn't save the save folder next to the games")
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "Cannot open the saves folder next to the games", error)
                }
            }))
    }

    /** Which system gets a folder of its own. */
    private fun chooseFolderConsole(host: SlotPageHost, states: Boolean) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val base = SaveFolders.base(states)
        val consoles = SaveFolders.Console.entries
        val id = if (states) "state-systems" else "save-systems"
        host.open(ShellPages.chooseSystem(id, consoles.map { it.name to it.label }) { key ->
            val console = consoles.first { it.name == key }
            if (prefs.getString(SaveFolders.key(base, console), null) == null) {
                pickOnce { openSharedFolderPicker(SaveFolders.requestCode(states, console)) }
            } else chooseConsoleFolder(host, states, console)
        })
    }

    /** A system that already has its own folder: choose another one, or go
     *  back to the all-systems folder. */
    private fun chooseConsoleFolder(host: SlotPageHost, states: Boolean, console: SaveFolders.Console) {
        val kind = if (states) "SAVE STATE" else "SAVE"
        val id = (if (states) "state" else "save") + "-folder-${console.name}"
        host.open(ShellPages.systemFolder(id, "${console.short} $kind FOLDER",
            current = {
                folderName(getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getString(SaveFolders.key(SaveFolders.base(states), console), null))
            },
            another = { pickOnce { openSharedFolderPicker(SaveFolders.requestCode(states, console)) } },
            useAll = {
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                val saved = prefs.edit()
                    .remove(SaveFolders.key(SaveFolders.base(states), console)).commit()
                toast(if (saved) ShellNotices.usesAllSystems(console.label)
                    else ShellNotices.settingNotSaved())
                // As choosing a folder does: the system's files go to it.
                val all = prefs.getString(SaveFolders.base(states), null)
                if (saved && all != null && all != SaveFolders.WITH_ROMS) transferToFolder(Uri.parse(all), states, console)
            }))
    }

    private fun openSharedFolderPicker(requestCode: Int) {
        check(SaveFolders.request(requestCode) != null)
        SlotBuildBehavior.externalFolderRestrictionMessage(packageName)?.let { restriction ->
            toast(restriction)
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, requestCode)
        } catch (error: ActivityNotFoundException) {
            toast(ShellNotices.noFolderPicker())
        }
    }

    private fun openBiosFolderPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, BIOS_REQUEST)
        } catch (error: ActivityNotFoundException) {
            toast(ShellNotices.noFolderPicker())
        }
    }

    /** Runs sequentially with ROM materialization, never on the UI/GL thread. */
    private fun importBiosFolder(uri: Uri, persistSelection: Boolean, quietRetries: Int = 3) {
        gameLoader.execute {
            try {
                BiosLibrary.importFrom(this, uri)
                // Restoring the already selected BIOS at startup is silent.
                // Only the first explicit selection ever shows 'BIOS ready'.
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                val firstExplicitImport = persistSelection &&
                    !prefs.contains(BIOS_ROOT)
                if (persistSelection) {
                    prefs.edit().putString(BIOS_ROOT, uri.toString()).apply()
                }
                if (firstExplicitImport) runOnUiThread {
                    if (!isDestroyed) {
                        toast(ShellNotices.biosReady())
                    }
                }
            } catch (error: Exception) {
                Log.e(TAG, "BIOS folder import failed", error)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (!persistSelection) {
                        // Silent startup restore: right after a reboot (slot.
                        // as home app) the storage provider may not be ready
                        // yet. The previously staged BIOS copy is kept, so
                        // retry quietly instead of showing an error.
                        if (quietRetries > 0) {
                            uiHandler.postDelayed({
                                if (!isDestroyed) importBiosFolder(uri, false, quietRetries - 1)
                            }, 5_000L)
                        }
                    } else {
                        toast(ShellNotices.biosFailed())
                    }
                }
            }
        }
    }

    /** The All Systems ROM folder, or `system`'s own. */
    private fun openRomFolderPicker(system: RomFolders.System? = null, more: Boolean = false) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            // Writing too: saves and states go with the ROMs by default.
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, system?.let(RomFolders::requestCode)
                ?: if (more) RomFolders.REQUEST_MORE else FOLDER_REQUEST)
        } catch (error: ActivityNotFoundException) {
            nativeSetShelfStatus(shelfPickerError)
            Log.w(TAG, "Android folder picker unavailable", error)
        }
    }

    private fun openVisualPicker(kind: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (kind == THEME_REQUEST) "text/plain" else "image/png"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, kind)
        } catch (error: ActivityNotFoundException) {
            toast(ShellNotices.noFilePicker())
        }
    }

    /** The Screenshot hotkey (Siham 2026-11-09): the PNG Rust read from the
     * screen, filed where Android keeps its own, Pictures/Screenshots. */
    /** Settings > Interface > Save Log: the Debug Log into logs/ of the
     *  chosen save folder (seen on the PC like the saves), else Android's
     *  share sheet. */
    private fun saveDebugLog() {
        val folder = getSharedPreferences(PREFS, MODE_PRIVATE).getString(SAVE_ROOT, null)
            ?.takeIf { it.startsWith("content://") }
        screenshotWorker.execute {
            Log.flush()
            try { Thread.sleep(200) } catch (_: InterruptedException) {}
            val copied = folder != null && Log.copyTo(this, Uri.parse(folder))
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                when {
                    copied -> toast(ShellNotices.logSaved(romFolderName(folder!!) ?: "your save folder"))
                    !Log.share(this) -> toast(ShellNotices.noDebugLog())
                }
            }
        }
    }

    private fun saveScreenshot() {
        val png = nativeTakeScreenshot() ?: return
        screenshotWorker.execute {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                .format(java.util.Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "slot_$stamp.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/Screenshots")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val saved = runCatching {
                val uri = contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("No media entry")
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(png) }
                        ?: error("No media stream")
                    contentResolver.update(uri, ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }, null, null)
                } catch (error: Exception) {
                    contentResolver.delete(uri, null, null)
                    throw error
                }
            }.onFailure { Log.w(TAG, "Cannot save screenshot", it) }.isSuccess
            runOnUiThread {
                if (!isDestroyed) toast(ShellNotices.screenshot(saved))
            }
        }
    }

    private fun visualFile(kind: Int): File {
        if (kind == THEME_REQUEST) return File(filesDir, "Config/theme.txt")
        // While the Shelf wallpaper is picked, import/delete acts on the
        // current shelf's own file (GBA.png, GB.png, GBC.png, Recents.png,
        // Favorites.png); otherwise on the single custom wallpaper.
        val target = nativeWallpaperTarget()
            ?.takeIf { WALLPAPER_TARGET_NAME.matches(it) } ?: "user.png"
        return File(filesDir, "Wallpapers/$target")
    }

    private fun resetVisualFile(kind: Int) {
        val file = visualFile(kind)
        if (file.exists() && !file.delete()) {
            toast(ShellNotices.wallpaperNotRemoved())
            return
        }
        nativeReloadVisualAssets()
    }

    private fun importVisualFile(kind: Int, uri: Uri) {
        // Read on studioArtWorker, never the UI thread (a cloud file can
        // take seconds); the toast is posted back (review 2026-11-29).
        try { studioArtWorker.execute {
            try {
                val maxBytes = if (kind == THEME_REQUEST) 64 * 1024 else 6 * 1024 * 1024
                val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                    val output = ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    while (true) {
                        val count = stream.read(chunk)
                        if (count < 0) break
                        if (output.size() + count > maxBytes) {
                            throw IllegalArgumentException("Selected file is too large")
                        }
                        output.write(chunk, 0, count)
                    }
                    output.toByteArray()
                } ?: throw IllegalArgumentException("Selected file could not be opened")
                if (kind == WALLPAPER_REQUEST) {
                    val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
                    require(bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(png)) {
                        "Wallpaper must be a PNG up to 4096 × 4096."
                    }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096) {
                        "Wallpaper must be a PNG up to 4096 × 4096."
                    }
                }
                val target = visualFile(kind)
                target.parentFile?.mkdirs()
                val atomic = AtomicFile(target)
                val output = atomic.startWrite()
                try {
                    output.write(bytes)
                    atomic.finishWrite(output)
                } catch (error: Exception) {
                    atomic.failWrite(output)
                    throw error
                }
                nativeReloadVisualAssets()
                runOnUiThread { toast(ShellNotices.wallpaperUpdated()) }
            } catch (error: Exception) {
                Log.e(TAG, "Cannot import Slot visual file", error)
                runOnUiThread { toast(ShellNotices.fileNotImported(
                    error.message?.takeIf { it.startsWith("Wallpaper must") })) }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) { /* closing */ }
    }

    /** The update download and the system installer, only after the player's A on Install. */
    private fun installUpdate() {
        slotUpdater.downloadAndInstall { apk -> launchInstaller(apk) }
    }

    private fun launchInstaller(apk: File) {
        if (!isDestroyed && resumed && !nativeIsPlaying()) {
            try {
                slotUpdater.startInstaller(apk)
            } catch (error: Exception) {
                Log.w(TAG, "User-confirmed installer not available", error)
                SlotPageHost(this).open(ShellPages.allowUpdates {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")))
                    } catch (error: Exception) {
                        Log.w(TAG, "Cannot open the install setting", error)
                        toast(ShellText.ALLOW_UPDATES)
                    }
                })
            }
        }
    }

    /** A personal build (own BIOS and wallpaper packed in) is about to be replaced by the public APK. */
    private fun confirmPublicUpdate() {
        SlotPageHost(this).open(ShellPages.personalBuild { installUpdate() })
    }

    /**
     * Settings > Interface > Previous Versions (action 54): the older releases Android will install over
     * this one (re-stamped by rollback-apk.yml), from the cached index or a
     * fresh one. Picking one asks first; nothing installs on its own.
     */
    private fun showPreviousVersions() = loadPreviousVersions(SlotPageHost(this), refresh = false)

    private fun loadPreviousVersions(host: SlotPageHost, refresh: Boolean) {
        val loading = ShellPages.versionsLoading()
        host.open(loading)
        slotUpdater.previousVersions(refresh) { entries, fresh ->
            // Left while it loaded: nothing comes up.
            if (!host.isCurrent(loading)) return@previousVersions
            if (isDestroyed || nativeIsPlaying()) {
                host.close()
                return@previousVersions
            }
            val installed = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
            val message = when {
                entries == null -> "The list could not be loaded. Check the connection and try again."
                entries.isEmpty() -> "Nothing else can be installed over $installed right now. " +
                    "Rollbacks start with ${PreviousVersions.FIRST_ROLLBACK_VERSION}: older " +
                    "releases cannot update themselves after a rollback, so they are not " +
                    "offered. Android only accepts a higher build number, so after going back " +
                    "only newer versions are listed; a new release adds more."
                else -> "You have $installed. Pick a version to switch to" +
                    (if (fresh || refresh) "." else " (list from the last 7 days).")
            }
            val rows = entries.orEmpty().mapIndexed { i, entry ->
                VersionRow("$i", entry.versionName + if (entry.latest) "  (latest)" else "", entry.date)
            }
            host.replace(ShellPages.versions(message, rows,
                pick = { key -> confirmRollback(host, entries!![key.toInt()], installed) },
                refresh = { loadPreviousVersions(host, true) }))
        }
    }

    private fun confirmRollback(host: SlotPageHost, entry: PreviousVersions.Entry, installed: String) {
        val personal = slotUpdater.isPersonalBuild()
        host.open(ShellPages.switchVersion(entry.versionName,
            PreviousVersions.confirmMessage(entry, installed, personal)) {
            val progress = ShellPages.downloading(entry.versionName)
            replace(progress)
            // B may have left the progress page; the download goes on either way.
            val done = { if (host.isCurrent(progress)) host.close() }
            val tree = getSharedPreferences(PREFS, MODE_PRIVATE).getString(SAVE_ROOT, null)
                ?.takeIf { it.startsWith("content://") }?.let { Uri.parse(it) }
            screenshotWorker.execute {
                val backup = runCatching { SettingsBackup.run(this@MainActivity, tree) }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (backup.isFailure) {
                        Log.w(TAG, "Settings backup failed; not switching", backup.exceptionOrNull())
                        done()
                        toast(ShellNotices.settingsBackupFailed())
                        return@runOnUiThread
                    }
                    slotUpdater.downloadRollback(entry,
                        onVerified = { apk ->
                            done()
                            launchInstaller(apk)
                        },
                        onFailed = {
                            done()
                            if (!isDestroyed) toast(ShellNotices.downloadFailed(entry.versionName))
                        })
                }
            }
        })
    }

    /** Settings > Reset to Fresh Install: ask, then the native side resets and asks for a restart (52). */
    private fun askResetSettings() {
        // A slot page reads A / B as the shelf does, so Swap Menu A/B applies to this destructive question too.
        // Cancel is first and selected (Andrew, 2026-12-21, in place of his RESET first of 2026-12-15). The saves are
        // backed up automatically before a reset either way.
        val host = SlotPageHost(this)
        host.open(ShellPages.reset(
            reset = { startReset(host) },
            exportFirst = {
                try {
                    saveUi.exportSaves(then = { askResetSettings() })
                } catch (error: Exception) {
                    Log.e(TAG, "Cannot open Export Saves", error)
                    askResetSettings()
                }
            }))
    }

    /** An automatic "reset" backup of each game's save first, on the storage worker (at most 30 s); the reset
     *  follows either way. The page stays, deaf to keys: a reset under way can't be called off. */
    private fun startReset(host: SlotPageHost) {
        host.replace(ShellPages.resetting())
        host.busy = true
        try {
            gameLoader.execute {
                try {
                    try {
                        val made = saveUi.backUpAllBeforeReset(30_000L)
                        Log.i(TAG, "Reset to Fresh Install: $made save backups made first")
                        runOnUiThread {
                            if (!isDestroyed) toast(ShellNotices.resetBackups(made))
                        }
                    } catch (error: Exception) {
                        Log.w(TAG, "Save backups before reset failed", error)
                    }
                    nativeResetSettings()
                } finally {
                    runOnUiThread { host.close() }
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Save backups before reset skipped", error)
            nativeResetSettings()
            host.close()
        }
    }

    /** Starts slot. again from its launcher, so the fresh settings load as on a first start. */
    private fun restartSlot() {
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.component
        if (launch == null) {
            // Android gives nothing to start again: closing slot. is all there is to do.
            SlotPageHost(this).open(ShellPages.resetDone {
                finishAffinity()
                finishSaveExports()
                Runtime.getRuntime().exit(0)
            })
            return
        }
        startActivity(Intent.makeRestartActivityTask(launch))
        finishAffinity()
        finishSaveExports()
        Runtime.getRuntime().exit(0)
    }

    /**
     * gameLoader also runs the save exports to RetroArch's folders: let a
     * queued or running one finish (up to 3 s) rather than interrupting it
     * half written (review 2026-11-29).
     */
    private fun finishSaveExports() {
        gameLoader.shutdown()
        val done = try {
            gameLoader.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!done) {
            Log.w(TAG, "Save export still running after 3 s; stopping it")
            gameLoader.shutdownNow()
        }
    }

    /** Library > Redo All Labels: keep the labels he picked, or not. */
    private fun askRedoAllLabels() {
        val picks = CartLabelReset.pickedCount(filesDir)
        if (isDestroyed || isFinishing) return
        SlotPageHost(this).open(ShellPages.redoLabels(picks) { keep -> redoAllLabels(keepPicks = keep) })
    }

    private fun redoAllLabels(keepPicks: Boolean) {
        // On the label worker: never under a pass that is writing labels.
        autoLabelsWorker.execute {
            val result = try {
                // This session's finished and failed carts are tried again.
                AutoCartLabels.forgetTries()
                HomeCartLabels.forgetTries()
                DiscLabels.forgetTries()
                CartLabelReset.reset(filesDir, keepPicks)
            } catch (error: Exception) {
                Log.e(TAG, "Redo All Labels failed", error); null
            }
            uiHandler.post {
                if (result == null) {
                    toast(ShellNotices.labelsNotRedone())
                    return@post
                }
                // Redrawn on the render workers (hundreds of carts at once).
                result.uris.forEach(::nativeLabelChanged)
                toast(ShellNotices.redoingLabels(result.removed, result.kept))
                startAutoCartLabels(LabelPassGate.Reason.REDO)
            }
        }
    }

    /** The SELECT menu's R1: rescrape the selected game's label only (3.0.21). */
    private fun startLabelRescrape() {
        val payload = nativePollRescrape() ?: return
        val (uri, platform) = try {
            val json = org.json.JSONObject(payload)
            json.optString("uri") to json.optString("platform")
        } catch (_: Exception) { return }
        if (nativeIsPlaying()) return
        fun say(notice: Notice) = toast(notice)
        when (LabelRescrape.refusal(filesDir, uri, platform, false)) {
            LabelRescrape.Refusal.USER_PICK ->
                say(ShellNotices.labelKept())
            LabelRescrape.Refusal.UNSUPPORTED ->
                say(ShellNotices.labelNotRescrapable())
            null -> {
                if (!hasValidatedInternet()) {
                    say(ShellNotices.labelNeedsInternet())
                } else if (AutoCartLabels.rescrapeOne(applicationContext, uri, platform, false)) {
                    say(Notice.guess("Rescraping label\u2026").copy(topic = "label-rescrape"))
                    startAutoCartLabels(LabelPassGate.Reason.RESCRAPE)
                } else say(ShellNotices.labelRescrapeFailed())
            }
        }
    }

    /** The SELECT menu's L1. Nothing is deleted before the player says so on its own page. */
    private fun startRomDelete() {
        val payload = nativePollDeleteRom() ?: return
        val (uri, platform) = try {
            val json = JSONObject(payload)
            json.optString("uri") to json.optString("platform")
        } catch (_: Exception) { return }
        if (uri.isNotEmpty()) romDeleteUi.show(uri, platform)
    }

    private fun toastRescrapeResult(saved: Boolean, removed: Boolean) {
        if (isDestroyed || isFinishing) return
        toast(ShellNotices.labelRescraped(saved, removed))
    }

    private fun cartLabelFile(romUri: String): File =
        CartLabelPaths.file(filesDir, romUri)

    private var pendingStudioPictureUri: String? = null

    /** X on a cart opened the native Cart Studio: fetch its pictures. */
    private fun requestStudioArt() {
        val uri = nativePollCartLabelUri() ?: return
        studioArtWorker.execute {
            val art = ownStudioArt(uri)
            nativeStudioArt(uri, art.first, art.second, 0, "")
        }
    }

    /** A cart's own real label (as the automatic labels prepare it) and logo. */
    private fun ownStudioArt(uri: String): Pair<ByteArray?, ByteArray?> =
            try {
                val platform = CartStudioCatalog.games(applicationContext).firstOrNull { it.uri == uri }
                // The names Search game... searches, for the systems it may borrow from.
                val group = if (platform?.platform in Systems.HOME_PLATFORMS) listOfNotNull(platform?.platform)
                    else listOf(Systems.GB, Systems.GBC, Systems.GBA)
                group.forEach { SlotArtSet.writeNames(applicationContext, it) }
                when {
                    // Not a Studio cart: a disc's cover, if it has one.
                    platform == null -> DiscLabels.studio(applicationContext, uri)
                    platform.platform in Systems.HOME_PLATFORMS -> HomeCartLabels.studioArt(applicationContext, uri)
                    else -> AutoCartLabels.studioArt(applicationContext, platform)
                }
            } catch (error: Exception) {
                Log.w(TAG, "Cart Studio art unavailable", error)
                null to null
            }

    /** Search game... picked a game (kind 1): that game's label for the cart. */
    private fun requestStudioGameArt(kind: Int) {
        val request = nativePollCartLabelUri() ?: return
        val parts = request.split('\t')
        if (parts.size < 4) return
        val (uri, platform, crc, name) = parts
        studioArtWorker.execute {
            var real: ByteArray? = null
            var logo: ByteArray? = null
            try {
                // A disc: the picked box art's cover (the "crc" is its name).
                if (platform in ArtCatalogs.thumbRepos.keys) {
                    real = DiscLabels.studioCover(platform, crc)
                    nativeStudioArt(uri, real, null, kind, name)
                    return@execute
                }
                val target = CartStudioCatalog.games(applicationContext).firstOrNull { it.uri == uri }
                val entries = SlotArtSet.entries(applicationContext, platform, crc)
                if (target != null && entries != null) {
                    logo = entries.firstOrNull { it.type == "wheel" }
                        ?.let { SlotArtSet.file(applicationContext, it) }?.let(SlotArtSet::toPng)
                    real = if (target.platform in Systems.HOME_PLATFORMS) {
                        HomeCartLabels.studioGameLabel(applicationContext, uri, entries)
                    } else {
                        entries.firstOrNull { it.type == "support-texture" }
                            ?.let { SlotArtSet.file(applicationContext, it) }?.let(SlotArtSet::toPng)
                            ?.let { AutoCartLabels.cropPhysicalCartLabel(it, target.platform) }
                    }
                }
            } catch (error: Exception) {
                Log.w(TAG, "Another game's label unavailable", error)
            }
            nativeStudioArt(uri, real, logo, kind, name)
        }
    }

    /** Picture...: the Android picker, for the cart being edited. */
    private fun requestStudioPicture() {
        val uri = nativePollCartLabelUri() ?: return
        pendingStudioPictureUri = uri
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        @Suppress("DEPRECATION")
        try {
            returnFromSlotChild = true
            startActivityForResult(intent, STUDIO_PICTURE_REQUEST)
        } catch (error: Exception) {
            returnFromSlotChild = false
            pendingStudioPictureUri = null
            nativeExternalReturn()
            nativeStudioArt(uri, null, null, 2, "")
            toast(ShellNotices.noPictures())
        }
    }

    /** A picture the player chose: at most 2048 px, as PNG; opaque in the
     *  first slot (a whole label), with transparency in the second (a logo). */
    private fun studioPicture(cart: String, picture: Uri) {
        studioArtWorker.execute {
            var opaque: ByteArray? = null
            var transparent: ByteArray? = null
            try {
                val bytes = contentResolver.openInputStream(picture)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > 24 * 1024 * 1024) error("Picture too large")
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                }
                if (bytes != null) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                        BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 })
                    if (bitmap != null) {
                        try {
                            val pixels = IntArray(bitmap.width * bitmap.height)
                            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                            val clear = bitmap.hasAlpha() && pixels.any { (it ushr 24) < 250 }
                            val out = java.io.ByteArrayOutputStream()
                            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                                if (clear) transparent = out.toByteArray() else opaque = out.toByteArray()
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            } catch (error: Exception) {
                Log.w(TAG, "Cart Studio picture unreadable", error)
            }
            nativeStudioArt(cart, opaque, transparent, 2, "")
        }
    }

    private fun setStudioOverrides(json: String): Int =
        nativeSetLibrary(CartStudioCatalog.withOverrides(this, json)).also {
            if (it >= 0) shelfCarts = it
        }

    private fun openCartLabelPicker() {
        val selected = nativePollCartLabelUri()
        if (selected.isNullOrBlank()) {
            toast(ShellNotices.selectGameFirst())
            return
        }
        pendingCartLabelUri = selected
        openVisualPicker(LABEL_REQUEST)
    }

    private fun removeSelectedCartLabel() {
        val selected = nativePollCartLabelUri() ?: return
        val file = cartLabelFile(selected)
        if (file.exists() && !file.delete()) {
            toast(ShellNotices.labelNotRemoved())
            return
        }
        CartLabelReset.pickedMarker(file).delete()
        CartLabelPaths.markBorrowed(file, false)
        nativeReloadCartLabel(selected)
        toast(ShellNotices.labelRemoved())
    }

    private fun importCartLabel(source: Uri, romUri: String) {
        // Read on studioArtWorker, never the UI thread (a cloud file can
        // take seconds); the toast is posted back (review 2026-11-29).
        try { studioArtWorker.execute {
            try {
                // Only standalone PNG artwork: not a ROM/BIOS folder or a
                // serialized game state. Decode bounds before storing it.
                val bytes = contentResolver.openInputStream(source)?.use { stream ->
                    val output = ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    while (true) {
                        val count = stream.read(chunk)
                        if (count < 0) break
                        if (output.size() + count > 2 * 1024 * 1024) {
                            throw IllegalArgumentException("Cartridge label exceeds 2 MiB")
                        }
                        output.write(chunk, 0, count)
                    }
                    output.toByteArray()
                } ?: throw IllegalArgumentException("Cannot open label image")
                val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
                require(bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(signature)) {
                    "Labels must be a PNG up to 2048 × 2048."
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                require(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048) {
                    "Labels must be a PNG up to 2048 × 2048."
                }
                val target = cartLabelFile(romUri)
                target.parentFile?.mkdirs()
                val atomic = AtomicFile(target)
                val output = atomic.startWrite()
                try {
                    output.write(bytes)
                    atomic.finishWrite(output)
                } catch (error: Exception) {
                    atomic.failWrite(output)
                    throw error
                }
                // His own pick: Redo All Labels can keep it; and not another
                // game's label any more, so the shelf drops the file name.
                CartLabelReset.pickedMarker(target).writeBytes(ByteArray(0))
                CartLabelPaths.markBorrowed(target, false)
                nativeReloadCartLabel(romUri)
                runOnUiThread { toast(ShellNotices.labelUpdated()) }
            } catch (error: Exception) {
                Log.e(TAG, "Could not import cartridge label", error)
                runOnUiThread { toast(ShellNotices.labelNotImported(
                    error.message?.takeIf { it.startsWith("Labels must") })) }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) { /* closing */ }
    }

    @Deprecated("Android 12 SAF activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // Export / Import Saves and the folder next to the games (4760-4762).
        // Only its own codes reach SaveUi: no other result waits on its setup.
        if (requestCode in SaveUi.EXPORT_REQUEST..SaveUi.PARENT_TREE_REQUEST) {
            try {
                saveUi.onActivityResult(requestCode, resultCode, data)
            } catch (error: Exception) {
                Log.e(TAG, "Save feature result failed", error)
            }
            return
        }
        if (requestCode == STUDIO_PICTURE_REQUEST) {
            val cart = pendingStudioPictureUri
            pendingStudioPictureUri = null
            val picture = data?.data
            if (cart != null) {
                if (resultCode == RESULT_OK && picture != null) studioPicture(cart, picture)
                else nativeStudioArt(cart, null, null, 2, "")
            }
            return
        }
        if (requestCode == LABEL_REQUEST) {
            val selected = pendingCartLabelUri
            pendingCartLabelUri = null
            if (resultCode == RESULT_OK && selected != null) {
                data?.data?.let { importCartLabel(it, selected) }
            }
            return
        }
        if (requestCode == THEME_REQUEST || requestCode == WALLPAPER_REQUEST) {
            if (resultCode == RESULT_OK) data?.data?.let { importVisualFile(requestCode, it) }
            return
        }
        val folderRequest = SaveFolders.request(requestCode)
        val romSystem = RomFolders.request(requestCode)
        if ((requestCode !in setOf(FOLDER_REQUEST, BIOS_REQUEST, RomFolders.REQUEST_MORE) &&
                folderRequest == null && romSystem == null) || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // The page the picker was opened from shows the new folder (after this has stored it).
        uiHandler.post { folderHost?.update() }
        try {
            // A ROM folder is written too (saves With the ROMs), when the
            // picker granted it; else read-only, as before.
            val romFolder = requestCode == FOLDER_REQUEST || requestCode == RomFolders.REQUEST_MORE ||
                romSystem != null
            val writable = folderRequest != null || romFolder
            val flags = if (writable) {
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            } else {
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            try {
                contentResolver.takePersistableUriPermission(uri, flags)
            } catch (error: SecurityException) {
                if (!romFolder) throw error
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (romSystem != null) {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(RomFolders.key(romSystem), uri.toString()).apply()
                toast(ShellNotices.folderGivesSystem(romSystem.label))
                rescanRomFolders()
                return
            }
            when (requestCode) {
                FOLDER_REQUEST -> {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(ROM_ROOT, uri.toString()).apply()
                    rescanRomFolders()
                }
                RomFolders.REQUEST_MORE -> {
                    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                    val folder = uri.toString()
                    val more = RomFolders.parseMore(prefs.getString(RomFolders.MORE, null))
                    if (folder == prefs.getString(ROM_ROOT, null) || folder in more) {
                        toast(ShellNotices.folderAlreadyInLibrary())
                    } else {
                        prefs.edit().putString(RomFolders.MORE, RomFolders.encodeMore(more + folder)).apply()
                        toast(ShellNotices.folderAdded(romFolderName(folder) ?: "The folder"))
                        rescanRomFolders()
                    }
                }
                BIOS_REQUEST -> importBiosFolder(uri, persistSelection = true)
                else -> folderRequest?.let { request ->
                    val key = SaveFolders.key(SaveFolders.base(request.states), request.console)
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(key, uri.toString()).apply()
                    val states = request.states
                    val what = if (states) "states" else "saves"
                    toast(Notice(NoticeKind.PROGRESS, "Copying $what to the folder", topic = FOLDER_COPY))
                    transferToFolder(uri, states, request.console)
                }
            }
        } catch (error: SecurityException) {
            if (requestCode == FOLDER_REQUEST || requestCode == RomFolders.REQUEST_MORE || romSystem != null) {
                nativeSetShelfStatus(shelfPermissionError)
            } else {
                toast(ShellNotices.noFolderAccess())
            }
            Log.e(TAG, "Android folder permission error", error)
        }
    }

    /** A newly chosen save or state folder gets everything slot. keeps of
     *  that kind (RetroArchStorage.planTransfer / applyTransfer), on the game
     *  loader so no launch imports from or exports to the folder meanwhile.
     *  Where the folder already holds a different copy, the player chooses. */
    private fun transferToFolder(root: Uri, states: Boolean, console: SaveFolders.Console?) {
        val noun = if (states) "state" else "save"
        gameLoader.execute {
            val result = try {
                // A system's own folder gets that system's files; the All
                // Systems folder those of systems without their own.
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                val base = SaveFolders.base(states)
                val own = SaveFolders.Console.entries
                    .filter { prefs.getString(SaveFolders.key(base, it), null) != null }.toSet()
                val library = SaveFolders.libraryConsoles(cachedLibraryEntries())
                val plan = RetroArchStorage.planTransfer(applicationContext, root, states) { core, name ->
                    SaveFolders.transfers(console, own,
                        SaveFolders.consolesOf(core, SaveFolders.stemOf(name, states), library))
                }
                val keepSlot = plan.different.isEmpty() ||
                    askTransferConflict(states, plan.different.map {
                        if (states) it.name.substringBefore(".state") else it.name.substringBeforeLast('.')
                    }.distinct().size)
                RetroArchStorage.applyTransfer(applicationContext, plan, keepSlot)
            } catch (error: Exception) {
                Log.e(TAG, "Folder transfer failed", error)
                null
            }
            val moved = result?.let { it.copied + it.replaced } ?: 0
            val counts = result
                ?.takeIf { it.copied + it.replaced + it.kept + it.failed > 0 }
                ?.let { CopyCounts(moved, it.replaced, it.kept, it.failed) }
            val text = when {
                result == null -> "Couldn't copy your ${noun}s to the folder. Your ${noun}s are safe in slot."
                result.copied + result.replaced + result.kept == 0 && result.failed == 0 ->
                    if (result.same > 0) ShellNotices.savesAlreadyCopied(noun).title else "No ${noun}s to copy yet."
                else -> buildString {
                    append("Copied $moved file${if (moved == 1) "" else "s"} to the folder.")
                    if (result.replaced > 0) append(" The folder's old copies were kept as .before-transfer files.")
                    if (result.kept > 0) append(" The folder's ${noun}s were kept; slot.'s are beside them as .slot files.")
                    if (result.failed > 0) append(" ${result.failed} couldn't be copied and stay in slot.")
                }
            }
            uiHandler.post {
                SlotNotice.clear(FOLDER_COPY)
                // Over a game or a launch it stays a notice; the page is for a player who can read it now.
                if (counts != null && mayShowPage()) {
                    val host = folderHost?.takeIf { it.isShowing } ?: SlotPageHost(this)
                    host.open(ShellPages.copied(states, counts))
                } else toast(text)
            }
        }
    }

    /** Which copy a folder keeps for games it already holds differently:
     *  true for slot.'s. The other is always kept beside it. Called from the
     *  game loader, which waits while the UI thread shows the choice. */
    private fun askTransferConflict(states: Boolean, games: Int): Boolean {
        // No answer keeps the folder's: nothing is lost either way.
        val keepSlot = SlotAsk.blocking(this, none = false, timeoutMs = 300_000L) { answer ->
            ShellPages.transferConflict(states, games, keepSlot = { answer(true) }, keepFolder = { answer(false) })
        }
        // Stopped while waiting (slot. is closing): copy nothing at all, as before.
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        return keepSlot
    }

    /** Every cached library game's file name, ROM extension and shelf, for
     *  telling which system a private save belongs to; empty without one. */
    private fun cachedLibraryEntries(): List<SaveFolders.Game> = try {
        val file = File(filesDir, ROM_CACHE_NAME)
        if (!file.isFile || file.length() !in 1L..ROM_CACHE_MAX_BYTES.toLong()) emptyList()
        else {
            val games = JSONObject(file.readText(Charsets.UTF_8)).optJSONArray("games")
            (0 until (games?.length() ?: 0)).mapNotNull { i ->
                games?.optJSONObject(i)?.let {
                    SaveFolders.Game(it.optString("filename"), it.optString("rom_ext"),
                        it.optString("platform"))
                }
            }
        }
    } catch (error: Exception) {
        Log.w(TAG, "No library to sort saves by system", error)
        emptyList()
    }

    /** Every entry of a stored index: the carts, then the copies that don't show ([RomCopies]). */
    private fun indexOf(cache: JSONObject): String? {
        val games = cache.optJSONArray("games") ?: return null
        val hidden = cache.optJSONArray("hidden") ?: return games.toString()
        for (i in 0 until hidden.length()) games.put(hidden.get(i))
        return games.toString()
    }

    /** Read only a cache that belongs to these ROM folders (layout key), hidden copies and all. */
    private fun cachedLibraryGames(key: String): String? {
        val file = File(filesDir, ROM_CACHE_NAME)
        if (!file.isFile || file.length() !in 1L..ROM_CACHE_MAX_BYTES.toLong()) return null
        return try {
            val metadata = JSONObject(file.readText(Charsets.UTF_8))
            if (metadata.optInt("schema") != ROM_CACHE_SCHEMA ||
                metadata.optString("root") != key) null
            else indexOf(metadata)
        } catch (error: Exception) {
            Log.w(TAG, "Invalid ROM cache; scanning without replacing it first", error)
            null
        }
    }

    /** The entries of the last stored index, whichever ROM folders it was for. */
    private fun lastIndex(): JSONArray? = try {
        val file = File(filesDir, ROM_CACHE_NAME)
        if (!file.isFile || file.length() !in 1L..ROM_CACHE_MAX_BYTES.toLong()) null
        else indexOf(JSONObject(file.readText(Charsets.UTF_8)))?.let(::JSONArray)
    } catch (_: Exception) {
        null
    }

    /** Reuse cached labels immediately without rescanning on the UI thread. */
    private fun restoreCachedLibrary(key: String): Boolean {
        val games = cachedLibraryGames(key) ?: return false
        return try {
            val count = setStudioOverrides(RomCopies.part(JSONArray(games), hidden = false).toString())
            if (count < 0) return false
            nativeSetShelfStatus(if (count == 0) shelfEmpty else shelfNone)
            Log.i(TAG, "Restored $count cached ROMs without SAF rescan")
            true
        } catch (error: Exception) {
            Log.w(TAG, "Cached library unavailable; scanning", error)
            false
        }
    }

    /** AtomicFile retains the previous library if the write fails. */
    private fun storeCachedLibrary(key: String, json: String) {
        val all = JSONArray(json)
        val payload = JSONObject()
            .put("schema", ROM_CACHE_SCHEMA)
            .put("root", key)
            .put("games", RomCopies.part(all, hidden = false))
            .put("hidden", RomCopies.part(all, hidden = true))
            .toString().toByteArray(Charsets.UTF_8)
        if (payload.size > ROM_CACHE_MAX_BYTES) {
            Log.w(TAG, "ROM library cache exceeds safe limit")
            return
        }
        val atomic = AtomicFile(File(filesDir, ROM_CACHE_NAME))
        val stream = atomic.startWrite()
        try {
            stream.write(payload)
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
    }

    /** The scanner never publishes directly. This method runs on the UI
     * thread only. Rust also rechecks the idle state at the exact GL swap,
     * guarding against a cartridge inserted between the two callbacks.
     */
    private fun publishPendingLibraryIfIdle() {
        val next = pendingLibraryIndex ?: return
        if (scanSerial.get() != next.serial) {
            pendingLibraryIndex = null
            libraryRefreshIndicator.hide()
            return
        }
        if (!resumed || !nativeCanRefreshLibrary()) return
        if (RomFolders.layoutKey(romRoots()) != next.key) {
            pendingLibraryIndex = null
            libraryRefreshIndicator.hide()
            return
        }
        pendingLibraryIndex = null
        libraryRefreshIndicator.show()
        val count = try { nativeSetLibrary(next.prepared) } catch (error: Exception) {
            Log.e(TAG, "Changed ROM library could not be applied", error)
            -1
        }
        if (count < 0) {
            libraryRefreshIndicator.hide()
            nativeSetShelfStatus(shelfImportError)
            scanner.execute { libraryReady(next.serial, changed = false) }
            return
        }
        shelfCarts = count
        nativeSetShelfStatus(if (count == 0) shelfEmpty else shelfNone)
        // Index persistence and RA diagnostics remain on background workers.
        scanner.execute {
            if (scanSerial.get() != next.serial) return@execute
            try {
                storeCachedLibrary(next.key, next.json)
                startRaSmartCache()
                startAutoCartLabels(LabelPassGate.Reason.LIBRARY)
            } catch (error: Exception) {
                Log.w(TAG, "ROM cache write failed; displayed shelf is intact", error)
            }
            libraryReady(next.serial, changed = true)
        }
        if (next.partial) {
            // Even after a quiet scan: the player should know why some
            // games are missing (upstream #122).
            toast(ShellNotices.libraryTooBig(count))
        } else if (!next.quiet) {
            toast(ShellNotices.gamesReady(count))
        }
        // Brief subtle spinner only for a changed library; never for
        // unchanged boot scans and never while a game is active.
        uiHandler.postDelayed({
            if (::libraryRefreshIndicator.isInitialized && !isDestroyed &&
                pendingLibraryIndex == null) libraryRefreshIndicator.hide()
        }, 700L)
    }

    /** Scans every ROM folder (romRoots) into one library. */
    private fun scanLibrary(roots: List<RomFolders.Root>, quiet: Boolean = false) {
        val key = RomFolders.layoutKey(roots) ?: return
        val serial = scanSerial.incrementAndGet()
        pendingLibraryIndex = null
        if (::libraryRefreshIndicator.isInitialized) libraryRefreshIndicator.hide()
        if (!quiet) nativeSetShelfStatus(shelfScanning)
        // Refresh Library over a shelf of carts: the scan shows top right in
        // the task rail; on an empty shelf the renderer draws it centred.
        val inRail = !quiet && shelfCarts > 0
        if (inRail && ::libraryRefreshIndicator.isInitialized) libraryRefreshIndicator.showScan(0, 0)
        var lastReport = 0L
        val progress: ((Int, Int) -> Unit)? = if (quiet) null else { done, total ->
            val now = SystemClock.uptimeMillis()
            if (now - lastReport >= 100L || (total > 0 && done >= total)) {
                lastReport = now
                runOnUiThread {
                    if (!isDestroyed && scanSerial.get() == serial) {
                        nativeSetScanProgress(done, total)
                        if (inRail) libraryRefreshIndicator.showScan(done, total)
                    }
                }
            }
        }
        scanner.execute {
            try {
                val previous = cachedLibraryGames(key)
                val found = scanRoots(roots, previous, progress)
                if (scanSerial.get() != serial) return@execute
                val content = RomContent(File(filesDir, "rom-copies.tsv"), RomFiles(this))
                val before = lastIndex()
                val all = RomCopies.mark(JSONArray(found.json), before, roots.map { it.uri }, content::same)
                content.save()
                val shown = RomCopies.part(all, hidden = false)
                val result = RomLibrary.ScanResult(all.toString(), shown.length(), found.truncated)
                Log.i(TAG, "Library scan: " + roots.joinToString { root ->
                    "${root.system?.short ?: "All Systems"}=${romFolderName(root.uri) ?: "?"}"
                } + " -> ${result.count} games" + (if (result.truncated) " (incomplete)" else "") +
                    ": " + RomFolders.countsByPlatform(shown.toString()) +
                    (if (all.length() > shown.length()) "; ${all.length() - shown.length()} copies hidden" else ""))
                if (scanSerial.get() != serial) return@execute
                // A bounded/incomplete SAF scan is not evidence that a ROM
                // was removed: every earlier cart was kept. What it found is
                // added (upstream #122: a fresh install with a folder over
                // the bounds kept its empty shelf); with nothing new, the
                // shelf stays as it is.
                val partial = result.truncated
                if (partial && (result.count == 0 ||
                        (previous != null && RomLibrary.sameIndex(previous, result.json)))) {
                    Log.w(TAG, "Incomplete SAF ROM listing: retaining existing index")
                    settleNamesUnscanned()
                    libraryReady(serial, changed = false)
                    runOnUiThread {
                        if (!isDestroyed && scanSerial.get() == serial && !quiet) {
                            libraryRefreshIndicator.hide()
                            nativeSetShelfStatus(shelfNone)
                            toast(ShellNotices.someGamesSkipped())
                        }
                    }
                    return@execute
                }
                // Before the library is used: a sync must not write under a new id first.
                followSaveNames(result.json, complete = !partial && !(content.unfinished && content.compared > 0))
                val pairs = RomCopies.newPairs(before, all)
                if (pairs.isNotEmpty()) nativeCopiesTakenOver(filesDir.absolutePath,
                    JSONArray(pairs.map { JSONArray(listOf(it.first, it.second)) }).toString())
                // Many copies are compared over several scans; each one keeps what it read.
                if (content.unfinished && content.compared > 0) uiHandler.postDelayed({
                    if (!isDestroyed && resumed && scanSerial.get() == serial && !launchBusy() && pendingLibraryIndex == null)
                        scanLibrary(romRoots(), quiet = true)
                }, 5_000L)
                if (previous != null && RomLibrary.sameIndex(previous, result.json)) {
                    Log.i(TAG, "ROM library unchanged: " + result.count +
                        " carts; no renderer rebuild")
                    libraryReady(serial, changed = false)
                    runOnUiThread {
                        if (!isDestroyed && scanSerial.get() == serial && !quiet) {
                            libraryRefreshIndicator.hide()
                            nativeSetShelfStatus(if (result.count == 0) shelfEmpty else shelfNone)
                            toast(ShellNotices.libraryUpToDate())
                        }
                    }
                    return@execute
                }
                // Process artwork metadata before handing a changed index
                // to the UI. No game/ROM bytes or state files are touched.
                val prepared = CartStudioCatalog.withOverrides(this, shown.toString())
                runOnUiThread {
                    if (isDestroyed || scanSerial.get() != serial) return@runOnUiThread
                    pendingLibraryIndex = PendingLibraryIndex(
                        key, result.json, prepared, serial, quiet, partial = partial)
                    publishPendingLibraryIfIdle()
                }
            } catch (error: Exception) {
                Log.e(TAG, "SAF ROM scan failed; previous cache retained", error)
                settleNamesUnscanned()
                libraryReady(serial, changed = false)
                runOnUiThread {
                    if (!isDestroyed && scanSerial.get() == serial && !quiet) {
                        libraryRefreshIndicator.hide()
                        nativeSetShelfStatus(shelfReadError)
                    }
                }
            } finally {
                // However it ended, the cloud must not wait for good. A newer scan has its own end.
                if (scanSerial.get() == serial) CloudRuns.control.namesDone()
            }
        }
    }

    /** [followSaveNames] where no scan can say what is there now: for the games of the stored index. On the scanner. */
    private fun settleNamesUnscanned() {
        try {
            if (!CloudRuns.control.namesPending) return // a scan of this start did it
            lastIndex()?.let { followSaveNames(RomCopies.unread(it).toString(), complete = false) }
        } catch (error: Exception) {
            Log.w(TAG, "Private files not renamed without a scan", error)
        } finally {
            CloudRuns.control.namesDone()
        }
    }

    /**
     * On the scanner: slot.'s own files that an older version kept by the ROM's address follow the save name, and a save
     * that 3.2.0 kept as "Game (folder)" takes the game's name, before a sync can look at it. Safe while a
     * game runs: a name that was launched is left alone. Then, once a version, how many saves still have a coded name.
     *
     * No cloud run is under way meanwhile: none starts before the first time ([RunControl.holdForNames]). Later one can
     * be, and then this is done after it.
     */
    private fun followSaveNames(gamesJson: String, complete: Boolean) {
        try {
            val names = saveUi.saves.namesJson(gamesJson)
            val cloud = cloudUi.let { saveUi.cloud } // set when it is made
            val moved = CloudRuns.control.exclusive {
                nativeSaveNamesRekey(filesDir.absolutePath, names).also { tellTakenOver(cloud) }
            }
            if (moved == null) {
                val serial = scanSerial.get()
                uiHandler.postDelayed({
                    if (!isDestroyed && scanSerial.get() == serial) scanner.execute { followSaveNames(gamesJson, complete) }
                }, NAMES_AGAIN_MS)
                return
            }
            CloudRuns.control.namesDone()
            if (moved != 0) Log.i(TAG, "Private files of $moved games follow their save names")
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
            if (!complete || prefs.getString(OLD_NAMES_TOLD, null) == version) return
            val old = JSONArray(nativeSaveNamesPlan(filesDir.absolutePath, names)).length()
            if (old == 0) return
            runOnUiThread {
                if (isDestroyed || launchBusy()) return@runOnUiThread // the next scan says it
                prefs.edit().putString(OLD_NAMES_TOLD, version).apply()
                toast(ShellNotices.oldSaveNames(old))
            }
        } catch (error: Exception) {
            Log.w(TAG, "Private files not renamed after the scan", error)
        }
    }

    /** Other saves of games that were saved as "Game (folder)" are in Save Backups now: said once for each. */
    private fun tellTakenOver(cloud: SaveBackupsCloud? = cloudUi.let { saveUi.cloud }) {
        val kept = saveUi.saves.settleTakenOver { core, name -> cloud?.forgetState(core, name) }
        if (kept > 0) runOnUiThread { if (!isDestroyed) toast(ShellNotices.olderSavesKept(kept)) }
    }

    /**
     * B1, on the scanner: the library of scan [serial] is the stored one now ([changed]: it was just replaced).
     * Cloud Saves then fetches the saves of downloaded games and syncs. A changed library that waits for a game
     * to end delays this with it.
     */
    private fun libraryReady(serial: Int, changed: Boolean) {
        if (scanSerial.get() != serial) return
        libraryReadySerial = serial
        try {
            cloudUi.onLibraryReady(changed)
        } catch (error: Exception) {
            Log.w(TAG, "Cloud sync after the library scan skipped", error)
        }
    }

    /** Each folder's games, kept by RomFolders.shelve, as one library.
     *  The All Systems folder alone scans exactly as before. Progress
     *  counts on across the folders. */
    private fun scanRoots(roots: List<RomFolders.Root>, previous: String?,
                          progress: ((Int, Int) -> Unit)?): RomLibrary.ScanResult {
        if (roots.size == 1 && roots[0].system == null) {
            return RomLibrary.scan(this, Uri.parse(roots[0].uri), previous, progress)
        }
        val own = roots.mapNotNull { it.system }.toSet()
        val parts = ArrayList<String>()
        var truncated = false
        var before = 0
        for (root in roots) {
            val offset = before
            val part = RomLibrary.scan(this, Uri.parse(root.uri), previous,
                progress?.let { report -> { done: Int, total: Int ->
                    report(offset + done, if (total == 0) 0 else offset + total)
                } }, { platform, colorOnly -> RomFolders.shelve(root, platform, colorOnly, own) },
                tgcdTree = root.system == RomFolders.System.TGCD, keepPrevious = false,
                pspTree = root.system == RomFolders.System.PSP,
                ps2Tree = root.system == RomFolders.System.PS2,
                saturnTree = root.system == RomFolders.System.SATURN,
                dreamcastTree = root.system == RomFolders.System.DREAMCAST)
            truncated = truncated || part.truncated
            parts.add(part.json)
            before += part.count
        }
        // A partial read never removes a cart: the last index's carts that
        // no folder reached stay, after the ones found (upstream #122).
        if (truncated && previous != null) parts.add(previous)
        val merged = JSONArray(RomFolders.merge(parts))
        // The library's bound (RomLibrary.indexEntries) holds across folders:
        // over it, the first MAX_ROMS stay rather than an empty shelf.
        if (merged.length() <= RomLibrary.MAX_ROMS)
            return RomLibrary.ScanResult(merged.toString(), merged.length(), truncated)
        val capped = JSONArray()
        for (i in 0 until RomLibrary.MAX_ROMS) capped.put(merged.get(i))
        return RomLibrary.ScanResult(capped.toString(), capped.length(), truncated = true)
    }

    override fun onDestroy() {
        try { unregisterReceiver(screenOffReceiver) } catch (_: Exception) {}
        RomTransferGate.playing = false
        RomTransferGate.gameLoaded = false
        lowerScreen.hide()
        getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(controllerListener)
        releaseLinkMulticast()
        Choreographer.getInstance().removeFrameCallback(vsyncCallback)
        raConnectivity?.let { manager ->
            try { manager.unregisterNetworkCallback(raConnectivityCallback) }
            catch (_: Exception) { /* Callback may have already been removed. */ }
        }
        raConnectivity = null
        vpnConnectivity?.let { manager ->
            try { manager.unregisterNetworkCallback(vpnCallback) }
            catch (_: Exception) { /* Callback may have already been removed. */ }
        }
        vpnConnectivity = null
        scanSerial.incrementAndGet()
        pendingLibraryIndex = null
        if (::libraryRefreshIndicator.isInitialized) libraryRefreshIndicator.hide()
        scanner.shutdownNow()
        raLoginWorker.shutdownNow()
        raSmartWorker.shutdownNow()
        finishSaveExports()
        // After the last export's hook.
        cloudUi.close()
        romWarmWorker.shutdownNow()
        autoLabelsWorker.shutdownNow()
        screenshotWorker.shutdownNow()
        studioArtWorker.shutdownNow()
        uiHandler.removeCallbacks(pulse)
        synchronized(raSmartForeground) { raSmartForeground.notifyAll() }
        if (::raAchievementOverlay.isInitialized) raAchievementOverlay.destroy()
        if (::shelfStatus.isInitialized) shelfStatus.close()
        stopAudio()
        if (::view.isInitialized) view.close()
        cartSounds.release()
        super.onDestroy()
    }

    override fun onPause() {
        resumed = false
        // ROM Sync (test5): the pulse that sets this stops with the Activity, so a game left mid-play must not keep
        // transfers "Paused while playing"; onResume's pulse sets it again.
        RomTransferGate.playing = false
        // A loaded game's disc is read in place: ROM updates wait, in the background too.
        RomTransferGate.gameLoaded = nativeIsPlaying()
        // Debug Log: write it out, and mirror it to the save folder's logs/.
        val logFolder = getSharedPreferences(PREFS, MODE_PRIVATE).getString(SAVE_ROOT, null)
        screenshotWorker.execute { Log.mirror(applicationContext, logFolder) }
        releaseAudioFocus()
        if (noisyRegistered) {
            try { unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
            noisyRegistered = false
        }
        lowerScreen.hide()
        warmedCandidate.set(null)
        uiHandler.removeCallbacks(pulse)
        stopSensors()
        carouselDozing = false
        // Rust nativeSuspend aborts discovery/linked play; never keep a
        // multicast lock across Android background sleep.
        releaseLinkMulticast()
        if (::shelfStatus.isInitialized) shelfStatus.onPause()
        if (::autoLabelIndicator.isInitialized) autoLabelIndicator.hide()
        Choreographer.getInstance().removeFrameCallback(vsyncCallback)
        if (displaySyncApplied) {
            view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            displaySyncApplied = false
            raSwapLoopApplied = false
        }
        stopAudio()
        cartSounds.pause()
        // Preserve SRAM and automatic resume state while the GL context is still current.
        val complete = CountDownLatch(1)
        view.queueEvent { try { nativeSuspend() } finally { complete.countDown() } }
        try {
            if (!complete.await(2, TimeUnit.SECONDS)) Log.w(TAG, "Suspend save timed out")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        view.onPause()
        // The final SRAM write above can enqueue a RetroArch/Sync export.
        drainPendingSaveFlush()
        // After the export is queued: this may hold the keep-alive service.
        try {
            cloudUi.onBackground(leaving = { leavingExports.get() > 0 })
            romUi.onBackground()
        } catch (error: Exception) {
            Log.w(TAG, "Sync not told that slot. left the screen", error)
        }
        nativeResetInput()
        super.onPause()
    }

    /** singleTask (upstream #109): a second launch, or Home with slot. as the
     *  home app, brings this instance back instead of opening a copy. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    // Screen Timeout (Andrew, 2026-12-01): Settings > Interface. With a
    // time set, no button or touch for that long pauses the game, dims the
    // screen to nothing and lets Android sleep it (the window stops holding
    // it awake). Any button or touch wakes it, and is not passed on. Off
    // leaves everything to Android as before.
    external fun nativeScreenTimeoutMinutes(): Int
    // MENU > Keep Screen On: until the device next sleeps.
    external fun nativeKeepScreenOn(): Boolean
    external fun nativeClearKeepScreenOn()
    private val screenOffReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            nativeClearKeepScreenOn()
            keepScreenOn = false
        }
    }
    private var lastInputAt = SystemClock.elapsedRealtime()
    private var screenAsleep = false
    private var screenHeldAwake = false

    /** Something was pressed or touched: restart the idle clock. Returns
     *  true when it only woke the screen (the press is then dropped). */
    internal fun noteInput(): Boolean {
        lastInputAt = SystemClock.elapsedRealtime()
        if (!screenAsleep) return false
        wakeScreen()
        return true
    }

    private fun wakeScreen() {
        screenAsleep = false
        val params = window.attributes
        params.screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = params
        holdScreenAwake(true)
    }

    private fun holdScreenAwake(on: Boolean) {
        if (on == screenHeldAwake) return
        screenHeldAwake = on
        if (on) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // With the timeout Off the Thor's panel holds its screens on while a
        // game plays, as it always did.
        lowerScreen.keepAwake(on || nativeScreenTimeoutMinutes() <= 0)
    }

    /** The 100 ms pulse: sleep the screen once nothing has been touched for
     *  the chosen time. A game pauses into its menu first (the same pause an
     *  audio-focus loss gives). */
    private fun checkScreenTimeout() {
        val minutes = nativeScreenTimeoutMinutes()
        keepScreenOn = nativeKeepScreenOn()
        if (keepScreenOn) {
            if (screenAsleep) wakeScreen()
            holdScreenAwake(true)
            lastInputAt = SystemClock.elapsedRealtime()
            return
        }
        if (minutes <= 0) {
            if (screenAsleep) wakeScreen()
            holdScreenAwake(false)
            return
        }
        if (screenAsleep) return
        // Held on while counting, so Android's own (shorter) timeout can't
        // beat this one.
        holdScreenAwake(true)
        if (SystemClock.elapsedRealtime() - lastInputAt < minutes * 60_000L) return
        if (nativeIsPlaying()) nativeAudioFocus(0)
        screenAsleep = true
        val params = window.attributes
        params.screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
        window.attributes = params
        holdScreenAwake(false)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && noteInput()) return true
        if (event.action == KeyEvent.ACTION_UP && screenAsleep) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && noteInput()) return true
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        // A stick drifting at rest is not input: only a firm push or the pad.
        val firm = listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z,
            MotionEvent.AXIS_RZ, MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y)
            .any { Math.abs(event.getAxisValue(it)) > 0.6f }
        if (firm && noteInput()) return true
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onResume() {
        super.onResume()
        // Back from a sleep or another app: the idle clock starts afresh.
        lastInputAt = SystemClock.elapsedRealtime()
        if (screenAsleep) wakeScreen()
        if (returnFromSlotChild) {
            // Clear the preserved native menu ONLY after Apps/Studio has
            // finished and the shelf itself is about to be visible again.
            returnFromSlotChild = false
            nativeExternalReturn()
        }
        resumed = true
        // Controllers may have come or gone while slot. was away.
        pushControllers()
        publishSensors()
        publishDisplayRefresh()
        synchronized(raSmartForeground) { raSmartForeground.notifyAll() }
        carouselDozing = false
        view.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        uiHandler.removeCallbacks(pulse)
        uiHandler.post(pulse)
        if (::shelfStatus.isInitialized) shelfStatus.onResume()
        // Android's quick settings may return without a fresh onAvailable().
        // Waking a retry is safe even when no network is present.
        nativeRaNetworkAvailable()
        if (RaAccount.configuredUser(filesDir) != null) {
            nativeRaAccountConfigured()
            startRaSmartCache()
        }
        startAutoCartLabels(LabelPassGate.Reason.FOREGROUND)
        slotUpdater.onForeground()
        lastStatusPoll = -15000L
        cartSounds.resume()
        if (!noisyRegistered) {
            registerReceiver(noisyReceiver,
                IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            noisyRegistered = true
        }
        view.onResume()
        // Marks made in the Apps drawer, apps installed or removed meanwhile.
        refreshAppShelf()
        updateDisplaySyncMode()
        immersive()
        try {
            cloudUi.onForeground()
            if (romStarted) romUi.onForeground()
        } catch (error: Exception) {
            Log.w(TAG, "Sync not told that slot. is back", error)
        }
    }

    private fun refreshAppShelf() {
        AppShelf.refresh(this) { nativeAppsChanged() }
    }

    private fun immersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }
}
