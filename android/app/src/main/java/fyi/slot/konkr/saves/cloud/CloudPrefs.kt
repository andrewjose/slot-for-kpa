package fyi.slot.konkr.saves.cloud

/** The little key-value surface CloudPrefs needs. The Android glue backs it
 *  with the private SharedPreferences file [CloudPrefs.FILE]; JVM tests use a fake. */
interface KeyValueStore {
    fun getString(key: String): String?
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putString(key: String, value: String?)
    fun putBoolean(key: String, value: Boolean)
    fun remove(key: String)

    /** [putString] (null removes) that is on the storage when it returns, for what must survive a kill right after. */
    fun putStringNow(key: String, value: String?) = putString(key, value)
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
 * How much the app talks to the server on its own.
 * OFF: nothing at all (SYNC NOW refuses too). MANUAL: only SYNC NOW, TEST CONNECTION and the
 * choose-saves dialogs talk to the server. AUTOMATIC: also the check before a launch, the push
 * after an eject, restore offers at launch and the background sync after a library scan.
 */
enum class SyncMode {
    OFF, MANUAL, AUTOMATIC;

    /** The next mode in the 3-way row. */
    fun next(): SyncMode = values()[(ordinal + 1) % values().size]

    companion object {
        fun parse(text: String?): SyncMode? = values().firstOrNull { it.name == text }
    }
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
        const val K_MODE = "syncMode"
        const val K_PRESET = "presetApplied"
        const val K_WAIT = "waitBeforeLaunch"
        const val K_STATUS = "lastStatus"
        const val K_PRECOND = "preconditions"
        const val K_PAUSED = "pausedGames"
        const val K_CLOCK_WARNING = "clockWarning"
        const val K_CLOCK_SKEW = "clockSkewMs"
        const val K_STORAGE_WARNING = "storageWarning"
        const val K_SYNC_TIMEOUT = "syncTimeoutMs"
        const val K_LAUNCH_BUDGET = "launchBudgetMs"
        const val K_LAUNCH_CHECK = "lastLaunchCheck"
        const val K_SYNC_NOTES = "syncNotes"
        const val K_FIRST_SYNC = "firstSyncDone"
        const val K_AUTO_ASKED = "autoAsked"
        const val K_TAILSCALE = "startTailscale"
        const val K_RESET = "resetPending"
        const val K_UNCOPIED = "uncopiedGames"
        /** Lines kept in [syncNotes]. */
        const val SYNC_NOTES = 6
    }

    /**
     * Whether the first sync with this server is over. Null = never stored (an install from before the flag): the
     * engine then goes by the sync bases. When the account changes store FALSE, before the new address: with null, a base
     * of the old server that was not cleared yet (a crash, a failed write) would say that the first sync is over.
     */
    var firstSyncDone: Boolean?
        get() = when (store.getString(K_FIRST_SYNC)) {
            "true" -> true
            "false" -> false
            else -> null
        }
        set(value) = if (value == null) store.remove(K_FIRST_SYNC) else store.putString(K_FIRST_SYNC, value.toString())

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

    /**
     * Sync Mode. Stored under [K_MODE]. Migration: with no stored mode, an install from before
     * 3.0.18 keeps what it had (the old on/off toggle: ON means AUTOMATIC, OFF stays OFF);
     * a setup that never had the toggle reads as MANUAL until something is stored: a new setup stores
     * AUTOMATIC with its account ([startAutomatic]), an older one is asked once ([autoAsked]).
     */
    var mode: SyncMode
        get() = SyncMode.parse(store.getString(K_MODE))
            ?: if (hasLegacyEnabled()) {
                if (store.getBoolean(K_ENABLED, false)) SyncMode.AUTOMATIC else SyncMode.OFF
            } else SyncMode.MANUAL
        set(value) {
            store.putString(K_MODE, value.name)
            store.remove(K_ENABLED)
        }

    // The old toggle was a boolean: present when it reads the same for two opposite defaults.
    private fun hasLegacyEnabled(): Boolean =
        store.getBoolean(K_ENABLED, false) || !store.getBoolean(K_ENABLED, true)

    /** Some mode was stored, by this version or by the old on/off toggle. */
    private val modeStored: Boolean get() = SyncMode.parse(store.getString(K_MODE)) != null || hasLegacyEnabled()

    /**
     * T2: a new setup syncs by itself. Call when the server address is filled in for the first time: stores
     * AUTOMATIC, unless a mode was stored before. That one is the player's own and is never changed.
     */
    fun startAutomatic() {
        if (!modeStored) {
            mode = SyncMode.AUTOMATIC
            autoAsked = true
        }
    }

    /** T2: KEEP SAVES IN SYNC? was answered (either way), or the player chose a mode by hand. It is not asked again. */
    var autoAsked: Boolean
        get() = store.getBoolean(K_AUTO_ASKED, false)
        set(value) = store.putBoolean(K_AUTO_ASKED, value)

    /** T2: ask KEEP SAVES IN SYNC? at the next idle shelf: a server is set, the mode is MANUAL, no answer yet. */
    val shouldAskAutomatic: Boolean get() = configured && mode == SyncMode.MANUAL && !autoAsked

    /** T3: slot asks Tailscale to connect when the server needs it. */
    var startTailscale: Boolean
        get() = store.getBoolean(K_TAILSCALE, true)
        set(value) = store.putBoolean(K_TAILSCALE, value)

    /**
     * The account changed and the old server's bases, marks and known saves are not cleared yet. Stored before the
     * new address, so that a restart in between finishes the clearing before any engine runs.
     */
    var resetPending: Boolean
        get() = store.getBoolean(K_RESET, false)
        set(value) = if (value) store.putBoolean(K_RESET, true) else store.remove(K_RESET)

    /** Sync is not OFF (SYNC NOW may run). */
    val enabled: Boolean get() = mode != SyncMode.OFF

    /** The app may talk to the server on its own (launch check, exit push, background sync). */
    val automatic: Boolean get() = mode == SyncMode.AUTOMATIC

    /** The one-time personal preset ([CloudPreset]) was already applied (or skipped). */
    var presetApplied: Boolean
        get() = store.getBoolean(K_PRESET, false)
        set(value) = store.putBoolean(K_PRESET, value)

    /** Wait for Cloud Check. ON where it was never stored; a stored OFF stays. */
    var waitBeforeLaunch: Boolean
        get() = store.getBoolean(K_WAIT, true)
        set(value) = store.putBoolean(K_WAIT, value)

    /**
     * The longest one sync run (SYNC NOW or a background sync, saves or states) may take, in ms;
     * 0 = no cap. Only the values of [SyncTimeouts.CHOICES] are accepted; default 2 min.
     */
    var syncTimeoutMs: Long
        get() = store.getString(K_SYNC_TIMEOUT)?.toLongOrNull()?.takeIf { it in SyncTimeouts.CHOICES } ?: SyncTimeouts.DEFAULT
        set(value) = store.putString(K_SYNC_TIMEOUT, (if (value in SyncTimeouts.CHOICES) value else SyncTimeouts.DEFAULT).toString())

    /**
     * 3.0.20 (G): the launch check's whole budget in ms (OPTIONS > LAUNCH CHECK BUDGET): only the
     * values of [LaunchBudget.CHOICES] are accepted; default 10 s (2 s before 3.0.21). Private, not exported.
     */
    var launchBudgetMs: Long
        get() = LaunchBudget.valid(store.getString(K_LAUNCH_BUDGET)?.toLongOrNull())
        set(value) = store.putString(K_LAUNCH_BUDGET, LaunchBudget.valid(value).toString())

    /** 3.0.20 (G): the Cloud Saves page's "Last launch check ..." line ("" = none yet). */
    var lastLaunchCheck: String
        get() = store.getString(K_LAUNCH_CHECK).orEmpty()
        set(value) = store.putString(K_LAUNCH_CHECK, value)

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

    /**
     * 3.0.18 (G5): games whose cloud sync is PAUSED, keyed like their saves (core folder + save
     * stem, exact case), one `core<TAB>stem` per line under [K_PAUSED]. Private like the rest of
     * this file: never exported ([exportableSettings] leaves it out). Pausing only makes every
     * sync skip the game; nothing is deleted or reset.
     */
    fun isPaused(core: String, stem: String): Boolean = ids(K_PAUSED).contains(pauseId(core, stem))

    /** Pauses or resumes one game. Names with a tab or line break cannot be stored (false). */
    fun setPaused(core: String, stem: String, paused: Boolean): Boolean = setId(K_PAUSED, core, stem, paused)

    /**
     * ST10: the save of this game could not be copied to the save folder after it was played: the file there is
     * older than what the player has. Nothing of the game is synced until a later copy works. Stored before
     * [setUncopied] returns: Android often ends slot right after an eject.
     */
    fun isUncopied(core: String, stem: String): Boolean = ids(K_UNCOPIED).contains(pauseId(core, stem))

    fun setUncopied(core: String, stem: String, uncopied: Boolean): Boolean = setId(K_UNCOPIED, core, stem, uncopied, now = true)

    /** The game loader and the network threads both write these lists. */
    @Synchronized
    private fun setId(key: String, core: String, stem: String, on: Boolean, now: Boolean = false): Boolean {
        if ((core + stem).any { it == '\t' || it == '\n' || it == '\r' } || core.isEmpty() || stem.isEmpty()) return false
        val ids = LinkedHashSet(ids(key))
        val changed = if (on) ids.add(pauseId(core, stem)) else ids.remove(pauseId(core, stem))
        if (changed) {
            val list = ids.joinToString("\n").ifEmpty { null }
            if (now) store.putStringNow(key, list) else store.putString(key, list)
        }
        return true
    }

    /** How many games are paused (the page mentions it). */
    val pausedCount: Int get() = ids(K_PAUSED).size

    private fun pauseId(core: String, stem: String) = "$core\t$stem"

    private fun ids(key: String): Set<String> =
        store.getString(key).orEmpty().split('\n').filter { it.contains('\t') }.toSet()

    /** G4: the last clock warning for the page ("" when the clocks agree or it is unknown). */
    var clockWarning: String
        get() = store.getString(K_CLOCK_WARNING).orEmpty()
        set(value) = if (value.isEmpty()) store.remove(K_CLOCK_WARNING) else store.putString(K_CLOCK_WARNING, value)

    /**
     * G4: the skew (server minus device, ms) of the last clock check, kept only while it is over
     * [ClockCheck.MAX_SKEW_MS]: the engine is seeded with it, so a launch check that runs before
     * any sync of this app session still refuses newest-wins. Null when the last check was clean
     * or unknown.
     */
    val clockSkewMs: Long?
        get() = store.getString(K_CLOCK_SKEW)?.toLongOrNull()?.takeIf { ClockCheck.skewed(it) }

    /**
     * Keeps a clock check's result: a skew over 2 minutes is stored (with its [clockWarning]);
     * a clean check (within 2 minutes) or one without a server Date clears both.
     */
    fun rememberClockCheck(skewMs: Long?) {
        if (skewMs != null && ClockCheck.skewed(skewMs)) {
            store.putString(K_CLOCK_SKEW, skewMs.toString())
        } else {
            store.remove(K_CLOCK_SKEW)
        }
        clockWarning = ClockCheck.warning(skewMs).orEmpty()
    }

    /** G6: the last server size warning for the page ("" when fine or unknown). */
    var storageWarning: String
        get() = store.getString(K_STORAGE_WARNING).orEmpty()
        set(value) = if (value.isEmpty()) store.remove(K_STORAGE_WARNING) else store.putString(K_STORAGE_WARNING, value)

    /** True when a sync can be attempted (SYNC NOW): not OFF, with a server address and a user. */
    val configured: Boolean get() = enabled && url.isNotEmpty() && user.isNotEmpty()

    /** True when the app may sync by itself: AUTOMATIC and [configured]. */
    val autoConfigured: Boolean get() = automatic && configured

    /** What no text may show: for Redact.apply. */
    fun secrets(): List<String> = listOf(password).filter { it.isNotEmpty() }

    /**
     * For SlotLog.setSecrets: the password and the server's name, so that neither reaches the Debug Log, whoever
     * writes the line (an exception's message names the host too). The pages do show the server.
     */
    fun logSecrets(): List<String> {
        val host = try { java.net.URI(url).host.orEmpty() } catch (e: java.net.URISyntaxException) { "" }
        // A name of three letters or less would blank out half of the log.
        return secrets() + listOf(host).filter { it.length > 3 }
    }

    /**
     * Everything except the password, for anything that could be copied or
     * shown. Nothing in the app writes this to the save folder today; this is
     * the safe shape should that ever be needed.
     */
    fun exportableSettings(): Map<String, String> = linkedMapOf(
        K_URL to url,
        K_USER to user,
        K_DEVICE to deviceName,
        K_MODE to mode.name,
        K_WAIT to waitBeforeLaunch.toString(),
    )

    /**
     * Fills the server address, user and (optional) device name from a bundled preset, once:
     * only while the address is still empty and no preset was applied before. Marks the preset
     * as applied either way so a later deliberate clear is not re-filled. Sets the password too when the
     * (personal-build-only) preset carries one. A new setup, so it syncs by itself ([startAutomatic]). Returns true
     * when something was filled.
     */
    fun applyPreset(preset: CloudPreset?): Boolean {
        if (preset == null || presetApplied) return false // no asset: nothing to remember
        presetApplied = true
        if (url.isNotEmpty()) return false
        startAutomatic()
        url = preset.url
        user = preset.user
        if (preset.password.isNotEmpty()) password = preset.password
        if (preset.deviceName.isNotEmpty() && store.getString(K_DEVICE).isNullOrBlank()) deviceName = preset.deviceName
        return true
    }

    /**
     * What the last syncs replaced or changed, in whole sentences, newest first, one a line: a notice has room only
     * for the fact, the Cloud Saves page's Help has these.
     */
    val syncNotes: String get() = store.getString(K_SYNC_NOTES).orEmpty()

    fun addSyncNotes(time: String, notes: List<String>) {
        if (notes.isEmpty()) return
        val lines = notes.map { time + " " + it.replace('\n', ' ') } + syncNotes.split('\n').filter { it.isNotEmpty() }
        store.putString(K_SYNC_NOTES, lines.take(SYNC_NOTES).joinToString("\n"))
    }

    /** They were about the old server. */
    fun clearSyncNotes() = store.remove(K_SYNC_NOTES)

    /** Forget the account (sign out), keeping device name and the toggles. */
    fun clearCredentials() {
        store.remove(K_URL); store.remove(K_USER); store.remove(K_PASSWORD); store.remove(K_PRECOND)
    }
}
