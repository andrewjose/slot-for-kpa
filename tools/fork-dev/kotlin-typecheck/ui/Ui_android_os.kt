@file:Suppress("unused", "UNUSED_PARAMETER")

package android.os
object Build { @JvmField val MODEL: String? = ""; @JvmField val DEVICE: String? = ""; @JvmField val PRODUCT: String? = "" }
class Bundle
class Looper { companion object { @JvmStatic fun getMainLooper() = Looper() } }
class Handler(l: Looper) { fun postDelayed(r: () -> Unit, ms: Long) = true; fun removeCallbacksAndMessages(t: Any?) {} }
object BatteryManager { const val EXTRA_LEVEL = "l"; const val EXTRA_SCALE = "s"; const val EXTRA_PLUGGED = "p" }
object SystemClock { @JvmStatic fun elapsedRealtime(): Long = 0L }
