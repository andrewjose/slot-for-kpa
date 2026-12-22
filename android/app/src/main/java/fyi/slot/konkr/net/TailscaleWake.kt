package fyi.slot.konkr.net

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import fyi.slot.konkr.SlotLog as Log

/**
 * Asks the Tailscale app to connect (docs/onboarding/SPEC.md T3). Best effort: Tailscale does not document this for
 * other apps, it cannot sign in, and it cannot approve the VPN the first time. The `<queries>` entry in the manifest is
 * needed: without it Android drops the broadcast and says nothing.
 */
internal object TailscaleWake {
    private const val TAG = "SlotCloud"
    private const val APP = "com.tailscale.ipn"
    private const val CONNECT = "com.tailscale.ipn.CONNECT_VPN"

    fun installed(context: Context): Boolean = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(APP, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    } catch (e: RuntimeException) {
        false
    }

    /** The quiet way: a broadcast to Tailscale's receiver, which starts the VPN in the background. False: not sent. */
    fun connect(context: Context): Boolean {
        if (!installed(context)) return false
        return try {
            context.sendBroadcast(Intent(CONNECT).setComponent(ComponentName(APP, "$APP.IPNReceiver")))
            Log.i(TAG, "Tailscale asked to connect")
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Tailscale could not be asked: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * The same through Tailscale's own activity, which also wakes a stopped app. It takes the front for a moment, so
     * only after the player pressed a row. Older versions don't have it.
     */
    fun connectInFront(context: Context): Boolean = start(context, Intent(CONNECT).setComponent(ComponentName(APP, "$APP.AutomationActivity")))

    /** Opens the Tailscale app. */
    fun open(context: Context): Boolean {
        val intent = try {
            context.packageManager.getLaunchIntentForPackage(APP)
        } catch (e: RuntimeException) {
            null
        }
        return intent != null && start(context, intent)
    }

    private fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: RuntimeException) {
        Log.w(TAG, "Tailscale could not be opened: ${e.javaClass.simpleName}")
        false
    }
}

/** How often slot may ask Tailscale to connect without the player: once each time slot is in front, and once in 5 minutes. */
internal class TailscaleLimit(private val clock: () -> Long) {
    private var usedThisSession = false
    private var lastMs: Long? = null

    @Synchronized
    fun foreground() {
        usedThisSession = false
    }

    /** True: ask now (and it counts). */
    @Synchronized
    fun take(): Boolean {
        val now = clock()
        val last = lastMs
        if (usedThisSession || (last != null && now - last in 0 until GAP_MS)) return false
        usedThisSession = true
        lastMs = now
        return true
    }

    companion object {
        const val GAP_MS = 5L * 60 * 1000
    }
}
