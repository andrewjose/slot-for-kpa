package fyi.slot.konkr

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import fyi.slot.konkr.SlotLog as Log

/**
 * Copied from slot. upstream (LaunchBoost.kt), logging through android.util.Log.
 * Asks Android for more CPU while a cart goes in: Android's own
 * performance hint (ADPF) for slot.'s screen thread and the thread that
 * prepares the game: a work time reported well over the frame's target,
 * the public way to say the load just went up. Android 13 and later; elsewhere, or when
 * the device offers no hints, nothing happens and nothing changes.
 */
internal object LaunchBoost {
    private const val TAG = "SlotKonkr"
    private const val FRAME_NS = 16_666_667L
    private const val LOAD_UP_FRAMES = 4L
    private val tids = linkedSetOf<Int>()
    private var session: PerformanceHintManager.Session? = null

    /** The calling thread takes part (the screen's, the game loader). */
    @Synchronized
    fun join(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!tids.add(Process.myTid())) return
        try {
            val manager = context.getSystemService(PerformanceHintManager::class.java) ?: return
            session?.close()
            session = manager.createHintSession(tids.toIntArray(), FRAME_NS)
        } catch (error: RuntimeException) {
            session = null
            Log.w(TAG, "Performance hints unavailable", error)
        }
    }

    /** A cart is going in: more CPU now, if Android offers it. */
    @Synchronized
    fun loadUp() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        try {
            session?.reportActualWorkDuration(FRAME_NS * LOAD_UP_FRAMES)
        } catch (error: RuntimeException) {
            session = null
        }
    }

    /** A game frame's own work, from the screen thread, every frame a
     *  game plays: Android then keeps a heavy core (Geolith) on a CPU and
     *  at a speed that hold its 60 frames, the way ADPF is meant to be fed
     *  (slot. upstream). Cheap, and nothing when hints are unavailable. */
    @Synchronized
    fun frame(workNs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || workNs <= 0L) return
        try {
            session?.reportActualWorkDuration(workNs)
        } catch (error: RuntimeException) {
            session = null
        }
    }

    /** The thread that joined is gone (a new GL surface thread): start over. */
    @Synchronized
    fun reset() {
        try { session?.close() } catch (_: RuntimeException) { }
        session = null
        tids.clear()
    }
}
