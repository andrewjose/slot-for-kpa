package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.KeyValueStore
import java.util.Locale

/**
 * ROM Sync's own settings (40-app.md 2): per-system mode, the device ignore rules, Wi-Fi-only, charging-only and the
 * first-push answers. They live in SharedPreferences file `slot-roms` (not in SettingsBackup, like `slot-cloud`).
 * The account is NOT here: ROM Sync uses the Cloud Saves account.
 */
/** A string-set store (SharedPreferences `getStringSet`), because the Server Library reads `push_answered` as a set. */
internal interface RomSetStore {
    fun getSet(key: String): Set<String>
    fun putSet(key: String, value: Set<String>)
}

internal class MemoryRomSetStore : RomSetStore {
    private val map = HashMap<String, Set<String>>()
    override fun getSet(key: String): Set<String> = map[key] ?: emptySet()
    override fun putSet(key: String, value: Set<String>) { map[key] = HashSet(value) }
}

internal class RomSyncPrefs(private val store: KeyValueStore, private val sets: RomSetStore = MemoryRomSetStore()) {
    companion object {
        /** The same names as `RomRuntime.K_WIFI_ONLY` / `K_CHARGING_ONLY` (the transfer side reads them directly). */
        const val K_WIFI_ONLY = "wifi_only"
        const val K_CHARGING_ONLY = "charging_only"
        const val K_DEVICE_RULES = "device_rules"
        const val K_LAST_CHECK = "last_check_ms"
        const val K_PUSH_ANSWERED = "push_answered"
        internal const val K_MODE = "mode_"

        /** The values the Server Library reads: auto, on-demand, off. */
        fun prefValue(m: RomMode): String = when (m) {
            RomMode.AUTO -> "auto"
            RomMode.ON_DEMAND -> "on-demand"
            RomMode.OFF -> "off"
        }

        fun parsePref(s: String?): RomMode? = when (s) {
            "auto" -> RomMode.AUTO
            "on-demand" -> RomMode.ON_DEMAND
            "off" -> RomMode.OFF
            else -> null
        }
    }

    /** D10: Wi-Fi only defaults ON. */
    var wifiOnly: Boolean
        get() = store.getBoolean(K_WIFI_ONLY, true)
        set(v) = store.putBoolean(K_WIFI_ONLY, v)

    /** D10: charging only defaults OFF. */
    var chargingOnly: Boolean
        get() = store.getBoolean(K_CHARGING_ONLY, false)
        set(v) = store.putBoolean(K_CHARGING_ONLY, v)

    /** The device ignore rules, one per line (20-ignore.md). */
    var deviceRules: String
        get() = store.getString(K_DEVICE_RULES).orEmpty()
        set(v) = store.putString(K_DEVICE_RULES, v)

    /** When the last automatic or manual pass ran (epoch ms), or null. */
    var lastCheckMs: Long?
        get() = store.getString(K_LAST_CHECK)?.toLongOrNull()
        set(v) { if (v == null) store.remove(K_LAST_CHECK) else store.putString(K_LAST_CHECK, v.toString()) }

    /** The mode of [dir] (any case): the stored one, else the D3 default. */
    fun mode(dir: String): RomMode {
        val d = dir.lowercase(Locale.ROOT)
        return parsePref(store.getString(K_MODE + d)) ?: RomUiText.defaultMode(d)
    }

    fun setMode(dir: String, mode: RomMode) {
        store.putString(K_MODE + dir.lowercase(Locale.ROOT), prefValue(mode))
    }

    /** Cycles the card of [dir] and returns the new mode. */
    fun cycle(dir: String): RomMode {
        val next = RomUiText.nextMode(mode(dir))
        setMode(dir, next)
        return next
    }

    /** Systems whose first-push question was answered with Upload or Keep on this device only (string set, lower case). */
    fun pushAnswered(): Set<String> = sets.getSet(K_PUSH_ANSWERED).map { it.lowercase(Locale.ROOT) }.toSet()

    fun setPushAnswered(systems: Set<String>) {
        sets.putSet(K_PUSH_ANSWERED, systems.map { it.lowercase(Locale.ROOT) }.toSet())
    }
}
