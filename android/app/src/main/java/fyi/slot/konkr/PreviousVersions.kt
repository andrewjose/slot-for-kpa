package fyi.slot.konkr

import org.json.JSONObject

/**
 * Previous Versions (About): going back to an older slot AJ release.
 *
 * Android refuses an APK with a lower versionCode than the installed one, so
 * rollback-apk.yml publishes older releases re-stamped with a HIGHER
 * versionCode and the same signing key, plus an index (rollbacks.json) on the
 * release "rollbacks". Everything here is pure (no Android classes) so the
 * index parsing, the version rules and the personal-build check are
 * regression tested; SlotUpdater does the networking and MainActivity the
 * dialogs. Never installs anything by itself.
 */
internal object PreviousVersions {
    const val RELEASE_TAG = "rollbacks"
    const val INDEX_NAME = "rollbacks.json"
    private const val BASE = "https://github.com/andrewjose/slot-for-kpa/releases/download/$RELEASE_TAG/"
    const val INDEX_URL = BASE + INDEX_NAME
    const val INDEX_MAX_BYTES = 64 * 1024
    const val CACHE_MS = 7L * 24 * 60 * 60 * 1000
    const val MAX_APK = 150L * 1024 * 1024
    private const val SCHEMA = 1
    private const val MAX_ENTRIES = 12

    internal data class Entry(
        /** The release's own version, e.g. 3.0.5. */
        val versionName: String,
        val originalTag: String,
        /** What the installed app reports after this APK goes in. */
        val stampedName: String,
        val versionCode: Long,
        /** The latest release re-stamped, so a rolled-back app can step forward. */
        val latest: Boolean,
        val apk: String,
        val sha256: String,
        val size: Long,
        val date: String,
        val note: String,
    ) {
        val url: String get() = BASE + apk
    }

    private val SHA = Regex("[0-9a-f]{64}")
    private val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")

    /** The entries of an index, or an empty list for anything malformed or
     *  of another schema. A bad entry is skipped, never trusted: the APK file
     *  name must be the one rollback-apk.yml writes for that version and code
     *  (slot-aj-<version>-rb<code>.apk), so the index can only ever name
     *  files of the rollbacks release. */
    fun parseIndex(text: String): List<Entry> {
        val root = try { JSONObject(text) } catch (_: Exception) { return emptyList() }
        if (root.optInt("schema", -1) != SCHEMA) return emptyList()
        val array = root.optJSONArray("entries") ?: return emptyList()
        val out = ArrayList<Entry>()
        for (i in 0 until minOf(array.length(), MAX_ENTRIES)) {
            val o = array.optJSONObject(i) ?: continue
            val version = o.optString("versionName")
            val tag = o.optString("originalTag")
            val code = o.optLong("versionCode", 0)
            val apk = o.optString("apk")
            val sha = o.optString("sha256").lowercase()
            val size = o.optLong("size", 0)
            val stamped = o.optString("stampedName")
            if (SlotUpdatePolicy.parse(version) == null) continue
            if (SlotUpdatePolicy.tagVersion(tag) != version) continue
            if (code <= 0 || code > Int.MAX_VALUE) continue
            if (apk != "slot-aj-$version-rb$code.apk") continue
            if (!SHA.matches(sha) || size !in 1024..MAX_APK) continue
            if (stamped.isBlank() || stamped.length > 48 || !stamped.all { it.code in 32..126 }) continue
            val date = o.optString("date").takeIf { DATE.matches(it) } ?: ""
            out.add(Entry(version, tag, stamped, code, o.optBoolean("latest"), apk, sha, size, date,
                clean(o.optString("note"))))
        }
        return out
    }

    private fun clean(text: String): String =
        text.filter { it.code in 32..126 }.trim().take(120)

    /** What to list for an app with this versionCode: only APKs Android will
     *  accept (a higher code): the re-stamped latest release first, then the
     *  previous ones newest version first (their codes fall with age, so only
     *  entries newer than the installed rollback remain after one). */
    fun offered(entries: List<Entry>, installedCode: Long): List<Entry> =
        entries.filter { it.versionCode > installedCode }.sortedWith(
            compareByDescending<Entry> { it.latest }.thenByDescending { it.versionCode })

    /** Why releases before this one are never offered: older apps cannot read
     *  a stamped versionName, so a rollback to them could never update again. */
    const val FIRST_ROLLBACK_VERSION = "3.0.12"

    /** The update a rolled-back (stamped) app is offered for the release the
     *  checker found. */
    internal sealed class UpdateChoice {
        /** Install this re-stamp of the release (the original has a lower code). */
        data class Stamp(val entry: Entry) : UpdateChoice()
        /** The index predates the release: its own APK has a code above every stamp. */
        object Raw : UpdateChoice()
        /** The index covers the release and nothing installable is left. */
        object None : UpdateChoice()
    }

    fun updateChoice(entries: List<Entry>, version: String, installedCode: Long): UpdateChoice {
        stampOf(entries, version, installedCode)?.let { return UpdateChoice.Stamp(it) }
        val indexNewest = entries.map { it.versionName }.reduceOrNull { a, b ->
            if (SlotUpdatePolicy.newer(b, a)) b else a }
        // The release is newer than anything the index knows: a normal release
        // code is at least the next multiple of 1000, above every stamp (999 cap).
        if (indexNewest != null && SlotUpdatePolicy.newer(version, indexNewest)) return UpdateChoice.Raw
        return UpdateChoice.None
    }

    /** Whether a cached index is due for a refresh (manual refresh ignores this). */
    fun stale(now: Long, fetchedAt: Long): Boolean =
        fetchedAt <= 0 || now < fetchedAt || now - fetchedAt >= CACHE_MS

    /** versionName of a re-stamped APK ("3.0.5 (rollback from 3.0.7)"). */
    fun isStamped(versionName: String): Boolean =
        versionName.contains(" (rollback from ") || versionName.endsWith(" (re-stamped)")

    /** The plain version inside a (possibly stamped) versionName. */
    fun baseVersion(versionName: String): String = versionName.substringBefore(" (").trim()

    /**
     * The re-stamped copy of a release the app may install over a stamped
     * build: the update the checker found (a plain version) is only
     * installable through its re-stamp, because the original has a lower code.
     */
    fun stampOf(entries: List<Entry>, version: String, installedCode: Long): Entry? =
        entries.firstOrNull { it.latest && it.versionName == version && it.versionCode > installedCode }

    /**
     * A personal build is the CI APK plus the owner's BIOS and wallpaper
     * (the assets/bios and assets/personal folders, added outside CI). The public APK has
     * neither, so the update check must not replace one unasked.
     */
    fun isPersonalBuild(biosAssets: Collection<String>?, personalAssets: Collection<String>?): Boolean =
        !biosAssets.isNullOrEmpty() || !personalAssets.isNullOrEmpty()

    /** One row of the list, short enough for a 720 px dialog. */
    fun label(entry: Entry): String {
        val base = entry.versionName + if (entry.latest) "  (latest)" else ""
        return (base + if (entry.date.isNotEmpty()) "  " + entry.date else "").take(48)
    }

    /** The confirmation text; the app adds the personal-build line itself. */
    fun confirmMessage(entry: Entry, installedName: String, personal: Boolean): String {
        val lines = ArrayList<String>()
        lines.add("${baseVersion(installedName)} to ${entry.versionName}" +
            if (entry.date.isNotEmpty()) " (${entry.date})" else "")
        if (entry.note.isNotEmpty()) lines.add(entry.note)
        lines.add("Your settings are copied to a backup first. A version older than the " +
            "one you had may drop settings that only the newer one knows.")
        if (personal) {
            lines.add("This is your personal build: the public one has no bundled BIOS or " +
                "personal wallpaper.")
        }
        return lines.joinToString("\n")
    }

    /** Backup file name for a settings file: settings-20261208-143005 + the
     *  original name, e.g. 20261208-143005-slot-konkr-settings.json. */
    fun backupName(stamp: String, file: String): String = "$stamp-$file"

    /** Of these backup file names, the ones to delete so the newest `keep`
     *  stay (names sort by their leading timestamp). */
    fun prune(names: List<String>, keep: Int): List<String> =
        names.filter { Regex("\\d{8}-\\d{6}-.+").matches(it) }.sorted().dropLast(keep)
}
