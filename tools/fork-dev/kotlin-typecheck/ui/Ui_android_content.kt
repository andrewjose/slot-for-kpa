@file:Suppress("unused", "UNUSED_PARAMETER")

package android.content
open class Context {
    open val resources: android.content.res.Resources = android.content.res.Resources()
    fun getSharedPreferences(name: String, mode: Int): SharedPreferences = SharedPreferences()
    fun <T> getSystemService(c: Class<T>): T? = null
    fun registerReceiver(r: Any?, f: IntentFilter): Intent? = null
    companion object { const val MODE_PRIVATE = 0 }
}
class SharedPreferences {
    fun getInt(k: String, d: Int) = d
    fun getBoolean(k: String, d: Boolean) = d
    fun edit(): Editor = Editor()
    class Editor { fun putInt(k: String, v: Int) = this; fun putBoolean(k: String, v: Boolean) = this; fun apply() {} }
}
class Intent { fun getIntExtra(k: String, d: Int) = d; companion object { const val ACTION_BATTERY_CHANGED = "b" } }
class IntentFilter(a: String)
