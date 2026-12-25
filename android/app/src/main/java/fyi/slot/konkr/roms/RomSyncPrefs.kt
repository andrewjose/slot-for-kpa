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
        const val K_REMOTE_REPORT = "remote_report"
        const val K_DEVICE_RULES = "device_rules"
        const val K_LAST_CHECK = "last_check_ms"
        const val K_PUSH_ANSWERED = "push_answered"
        internal const val K_MODE = "mode_"
        internal const val K_PUSH_SNOOZE = "push_snooze_"
        internal const val K_NEEDS_YOU = "needs_you"
        const val K_LAST_FAIL = "last_fail_ms"
        const val K_LAST_FAIL_CAUSE = "last_fail_cause"
        internal const val K_OWN_DIR = "own_dir_"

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

    /**
     * Answer Debug Requests: the PC may ask for this device's status and Debug Log. OFF until the player turns it on,
     * on each device by itself (this file is not in Settings Backup).
     */
    var remoteReport: Boolean
        get() = store.getBoolean(K_REMOTE_REPORT, false)
        set(v) = store.putBoolean(K_REMOTE_REPORT, v)

    /** The device ignore rules, one per line (20-ignore.md). */
    var deviceRules: String
        get() = store.getString(K_DEVICE_RULES).orEmpty()
        set(v) = store.putString(K_DEVICE_RULES, v)

    /** When the last automatic or manual pass ran (epoch ms), or null. */
    var lastCheckMs: Long?
        get() = store.getString(K_LAST_CHECK)?.toLongOrNull()
        set(v) { if (v == null) store.remove(K_LAST_CHECK) else store.putString(K_LAST_CHECK, v.toString()) }

    /** The games ROM Sync left alone (different here and on the server), as of the last pass with a complete list. */
    var needsYou: List<RomNeedsYou>
        get() = store.getString(K_NEEDS_YOU).orEmpty().split('\n').filter { it.isNotEmpty() }
            .map { RomNeedsYou(it.substringBefore('\t'), it.substringAfter('\t', "")) }
        set(v) {
            if (v.isEmpty()) store.remove(K_NEEDS_YOU)
            else store.putString(K_NEEDS_YOU, v.distinctBy { romKey(it.path) }.joinToString("\n") { it.path + "\t" + it.reason })
        }

    /** Adds [more] (a plan of some games only). */
    @Synchronized fun addNeedsYou(more: List<RomNeedsYou>) {
        if (more.isNotEmpty()) needsYou = more + needsYou
    }

    /** The person decided about [paths]. */
    @Synchronized fun decided(paths: Collection<String>) {
        val keys = paths.mapTo(HashSet()) { romKey(it) }
        val now = needsYou
        val left = now.filter { romKey(it.path) !in keys }
        if (left.size != now.size) needsYou = left
    }

    /** When the last check got no fresh list, or null when the latest one did. */
    val lastFailMs: Long? get() = store.getString(K_LAST_FAIL)?.toLongOrNull()
    val lastFailCause: RomFailCause? get() = RomFailCause.parse(store.getString(K_LAST_FAIL_CAUSE))

    /** A check ended: [cause] null when the list was fresh. */
    fun noteCheck(cause: RomFailCause?, nowMs: Long) {
        if (cause == null) {
            store.remove(K_LAST_FAIL)
            store.remove(K_LAST_FAIL_CAUSE)
        } else {
            store.putString(K_LAST_FAIL, nowMs.toString())
            store.putString(K_LAST_FAIL_CAUSE, cause.name)
        }
    }

    /** By shelf: the server folder that uses a system's own ROM folder itself (`own_dir_<shelf>`). */
    fun mainDirs(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (shelf in RomSystems.SHELVES) store.getString(K_OWN_DIR + shelf)?.let { out[shelf] = it }
        return out
    }

    fun setMainDirs(dirs: Map<String, String>) {
        for ((shelf, dir) in dirs) if (store.getString(K_OWN_DIR + shelf) != dir) store.putString(K_OWN_DIR + shelf, dir)
    }

    /**
     * The mode of [dir] (any case): the stored one, else the one stored for slot's own name of its shelf (a server
     * folder `genesis` follows what was chosen for `md`), else the D3 default.
     */
    fun mode(dir: String): RomMode {
        val d = dir.lowercase(Locale.ROOT)
        return parsePref(store.getString(K_MODE + d))
            ?: RomSystems.platformOf(d)?.let { parsePref(store.getString(K_MODE + it)) }
            ?: RomUiText.defaultMode(d)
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

    /** 3d: the stored "Not now" of [system] (as `<until>:<file set>`), or null. */
    fun pushSnooze(system: String): RomPushSnooze? {
        val v = store.getString(K_PUSH_SNOOZE + system.lowercase(Locale.ROOT)) ?: return null
        val until = v.substringBefore(':').toLongOrNull() ?: return null
        return RomPushSnooze(until, v.substringAfter(':', ""))
    }

    /** "Not now" was answered for [ask] at [nowMs]. */
    fun snoozePush(ask: RomFirstPush, nowMs: Long) {
        store.putString(K_PUSH_SNOOZE + ask.system.lowercase(Locale.ROOT),
            (nowMs + RomPushSnooze.MS).toString() + ":" + RomPushSnooze.fileSet(ask.files))
    }

    /** The questions Check Now may raise: those not snoozed by "Not now". */
    fun dueAsks(asks: List<RomFirstPush>, nowMs: Long): List<RomFirstPush> =
        asks.filter { !RomPushSnooze.holds(pushSnooze(it.system), it.files, nowMs) }
}
