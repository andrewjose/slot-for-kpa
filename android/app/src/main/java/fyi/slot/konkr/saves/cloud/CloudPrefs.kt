package fyi.slot.konkr.saves.cloud

/** The little key-value surface CloudPrefs needs. The Android glue backs it
 *  with the private SharedPreferences file [CloudPrefs.FILE]; JVM tests use a fake. */
interface KeyValueStore {
    fun getString(key: String): String?
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putString(key: String, value: String?)
    fun putBoolean(key: String, value: Boolean)
    fun remove(key: String)
}

/** A plain in-memory store (tests, previews). */
class MemoryKeyValueStore : KeyValueStore {
    private val map = HashMap<String, Any>()
    override fun getString(key: String): String? = map[key] as? String
    override fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
    override fun putString(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
    override fun putBoolean(key: String, value: Boolean) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
}

/**
 * Cloud Saves settings. Lives only in the private `slot-cloud` preferences
 * file: never in the settings JSON that SettingsBackup copies to the save
 * folder, and never in Export. The password in particular must not leave
 * this store; [exportableSettings] is the only view meant for anything that
 * can be copied, and it leaves the password out.
 */
class CloudPrefs(private val store: KeyValueStore, private val defaultDeviceName: String = "") {
    companion object {
        /** SharedPreferences file name the glue opens (MODE_PRIVATE). */
        const val FILE = "slot-cloud"
        const val K_URL = "url"
        const val K_USER = "user"
        const val K_PASSWORD = "password"
        const val K_DEVICE = "deviceName"
        const val K_ENABLED = "enabled"
        const val K_WAIT = "waitBeforeLaunch"
        const val K_STATUS = "lastStatus"
        const val K_PRECOND = "preconditions"
    }

    /** Server address, stored trimmed; trailing slashes are dropped. */
    var url: String
        get() = store.getString(K_URL).orEmpty()
        set(value) = store.putString(K_URL, value.trim().trimEnd('/'))

    var user: String
        get() = store.getString(K_USER).orEmpty()
        set(value) = store.putString(K_USER, value.trim())

    /** Stored as typed (no trimming: a password may contain spaces). */
    var password: String
        get() = store.getString(K_PASSWORD).orEmpty()
        set(value) = store.putString(K_PASSWORD, value)

    /** Shown in version names and logs; falls back to the device model. */
    var deviceName: String
        get() = store.getString(K_DEVICE)?.takeIf { it.isNotBlank() } ?: defaultDeviceName
        set(value) = store.putString(K_DEVICE, value.trim())

    var enabled: Boolean
        get() = store.getBoolean(K_ENABLED, false)
        set(value) = store.putBoolean(K_ENABLED, value)

    var waitBeforeLaunch: Boolean
        get() = store.getBoolean(K_WAIT, false)
        set(value) = store.putBoolean(K_WAIT, value)

    /** One line for the Cloud Saves page ("Synced 12:30, 2 up, 1 down" or the last error). */
    var lastStatus: String
        get() = store.getString(K_STATUS).orEmpty()
        set(value) = store.putString(K_STATUS, value)

    /**
     * What the precondition probe found for the saved server ([PreconditionProbe] name), null
     * when not probed. Reset whenever the server address or user changes.
     */
    internal var preconditions: PreconditionProbe?
        get() = PreconditionProbe.parse(store.getString(K_PRECOND))
        set(value) {
            if (value == null || value == PreconditionProbe.UNKNOWN) store.remove(K_PRECOND)
            else store.putString(K_PRECOND, value.name)
        }

    /** True when a sync can be attempted: on, with a server address and a user. */
    val configured: Boolean get() = enabled && url.isNotEmpty() && user.isNotEmpty()

    /** The strings to hand to SlotLog.setSecrets / Redact.apply. */
    fun secrets(): List<String> = listOf(password).filter { it.isNotEmpty() }

    /**
     * Everything except the password, for anything that could be copied or
     * shown. Nothing in the app writes this to the save folder today; this is
     * the safe shape should that ever be needed.
     */
    fun exportableSettings(): Map<String, String> = linkedMapOf(
        K_URL to url,
        K_USER to user,
        K_DEVICE to deviceName,
        K_ENABLED to enabled.toString(),
        K_WAIT to waitBeforeLaunch.toString(),
    )

    /** Forget the account (sign out), keeping device name and the toggles. */
    fun clearCredentials() {
        store.remove(K_URL); store.remove(K_USER); store.remove(K_PASSWORD); store.remove(K_PRECOND)
    }
}
