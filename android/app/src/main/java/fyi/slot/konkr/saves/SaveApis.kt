package fyi.slot.konkr.saves

import java.io.File

/*
 * The seams of the save features (export/import, backups, mirror, and later cloud sync).
 * Packages are written against these types only; they are frozen once WP1 is committed
 * (later work may add members, never change or remove one).
 */

// ---------------------------------------------------------------------------------------------
// Where a game's saves live
// ---------------------------------------------------------------------------------------------

/** How the folder that holds a game's saves was chosen. */
internal enum class SaveLocationKind {
    /** The player chose a save folder; saves are in `<folder>/<Core>/`. */
    FOLDER,

    /** No save folder chosen: the ROM folder is used (`<system folder>/<Core>/`). */
    WITH_ROMS,

    /** No folder at all: only the app's private working copy exists. */
    PRIVATE_ONLY,
}

/** [SaveLocation.root] of a game whose saves are in slot.'s own storage. */
internal const val PRIVATE_ROOT = "private"

/**
 * Where one game's saves are NOW.
 *
 * @property store the folder tree that holds the synced copy (a SAF tree or a File tree).
 *   For [SaveLocationKind.PRIVATE_ONLY] it is the private store itself.
 * @property coreDir the folder inside [store] that holds `<stem>.<ext>`: the core's folder
 *   name ("mGBA"), or "" for loose saves sitting directly in the store.
 * @property privateDir the app-private folder with the game's working copy
 *   (`filesDir/Saves/<Core>`); the core reads and writes `<stem>.<ext>` there.
 * @property root which real folder [store] is, for telling whether the saves of a game moved; "" when unknown.
 */
internal class SaveLocation(
    val store: SaveStore,
    val coreDir: String,
    val privateDir: File,
    val kind: SaveLocationKind,
    val root: String = if (kind == SaveLocationKind.PRIVATE_ONLY) PRIVATE_ROOT else store.identity,
) {
    /** The path of file [name] inside [store]. */
    fun path(name: String): String = SaveStorePaths.join(coreDir, name)

    /** The file for [key] inside [store] (the key's core is not used: [coreDir] decides). */
    fun path(key: SaveKey): String = path(key.fileName)
}

/** Finds where a game's saves are right now (the player may change folders at any time). */
internal interface SaveLocator {
    /** Null when the game has no usable location (folder missing, no permission). */
    fun location(game: LibraryGame): SaveLocation?
}

// ---------------------------------------------------------------------------------------------
// Save sources: where a save can be fetched from when the local one is missing
// ---------------------------------------------------------------------------------------------

/**
 * One available copy of a game's save.
 *
 * @property source the [SaveSource.name] that produced it ("mirror", "backup", later "cloud").
 * @property key identifies the game (core + stem) and its main file: "srm", or for a core that writes none the first
 *   of [SaveKinds.mainExts] the copy has.
 * @property sha256 content hash of that main file, "" when unknown.
 * @property mtime when that copy was made or last changed, milliseconds, 0 unknown.
 * @property size size of the primary file.
 * @property ref opaque handle only the producing [SaveSource] understands (a backup folder id, a remote path).
 * @property label what dialogs show ("slot.'s mirror", "backup of 2026-12-01 10:10").
 */
internal data class Candidate(
    val source: String,
    val key: SaveKey,
    val sha256: String,
    val mtime: Long,
    val size: Long,
    val ref: String,
    val label: String,
)

/** A place a save can come from besides the local one. */
internal interface SaveSource {
    /** Short stable name: "mirror", "backup", "cloud". */
    val name: String

    /** The newest copy this source has for the game of [key] (core + stem; ext ignored), or null. */
    fun latest(key: SaveKey): Candidate?

    /**
     * All files of [candidate] by extension ("srm" -> bytes, "rtc" -> bytes, ...). Empty when gone. Throws when one of
     * them is there and could not be had: a part of a save is never restored.
     */
    fun fetch(candidate: Candidate): Map<String, ByteArray>
}

/** Precedence over [SaveSource]s: local first (the caller's job), then the list order. */
internal object SaveSources {
    /** First candidate found, asking [sources] in order. A failing source is skipped. */
    fun firstCandidate(sources: List<SaveSource>, key: SaveKey): Candidate? {
        for (source in sources) {
            val found = try {
                source.latest(key)
            } catch (e: Exception) {
                null
            }
            if (found != null) return found
        }
        return null
    }
}

// ---------------------------------------------------------------------------------------------
// Backups
// ---------------------------------------------------------------------------------------------

/** Why a backup was taken. [tag] is what the backup folder name and meta.json carry. */
internal enum class BackupReason(val tag: String, val automatic: Boolean) {
    MANUAL("manual", false),
    IMPORT("import", true),
    RESTORE("restore", true),
    RESET("reset", true),
    EXIT("exit", true),
    CLOUD("cloud", true);

    companion object {
        fun fromTag(tag: String): BackupReason? = values().firstOrNull { it.tag == tag }
    }
}

/**
 * One backup: `_backups/<core>/<stem>/<folder>/`. [folder] is "<yyyyMMdd-HHmmss>-<reason>" and
 * never changes (renaming edits only the label in meta.json).
 */
internal data class BackupId(val core: String, val stem: String, val folder: String) {
    val path: String get() = "${SaveStorePaths.BACKUPS_DIR}/$core/$stem/$folder"
}

/** One file inside a backup. */
internal data class BackupFile(val ext: String, val size: Long, val sha256: String)

/**
 * A backup as the list shows it. [createdMs] is when it was taken; [label] is "" when unnamed.
 * [privateCopy] marks the second backup [BackupsApi.before] takes when slot.'s private working
 * copy differed from the folder's: it holds the private copy's files and restores like any other.
 */
internal data class BackupInfo(
    val id: BackupId,
    val reason: BackupReason,
    val label: String,
    val createdMs: Long,
    val files: List<BackupFile>,
    val privateCopy: Boolean = false,
) {
    val manual: Boolean get() = reason == BackupReason.MANUAL
    val totalSize: Long get() = files.sumOf { it.size }

    /** The game's main save file in this backup ([SaveKinds.mainExts]); null: it holds none. */
    val main: BackupFile? get() = SaveKinds.mainExts(id.core).firstNotNullOfOrNull { ext -> files.firstOrNull { it.ext == ext } }

    /** What restores this backup ([BackupSource]); null when it holds no save. */
    fun candidate(label: String): Candidate? = main?.let {
        Candidate(BackupSource.NAME, SaveKey(id.core, id.stem, it.ext), it.sha256, createdMs, it.size, id.path, label)
    }
}

/** Result of asking for a backup before something changes a save. */
internal sealed class BackupOutcome {
    /**
     * A backup was written. [warning] is set when the main backup was written but the second
     * one of slot.'s private working copy was not (review L3): it is safe to go on.
     */
    data class Created(val id: BackupId, val warning: String? = null) : BackupOutcome()

    /** Nothing needed backing up: the game has no save yet, or an identical backup is already the newest. */
    object NothingToBackUp : BackupOutcome()

    /** The backup could not be taken; the caller must not go on with the change. */
    data class Failed(val message: String) : BackupOutcome()

    /** True for [Created] and [NothingToBackUp]: it is safe to go on. */
    val safeToContinue: Boolean get() = this !is Failed
}

/** Per-game save backups. Implemented over a [SaveStore] (SaveBackups). */
internal interface BackupsApi {
    /**
     * Backs up the game's current save (its location's file, else the private working copy)
     * for [reason], before the caller changes it. [label] names a manual backup.
     * Manual backups are never pruned; automatic ones are. When the private working copy
     * differs from the folder's, it is kept too, as a second backup ([BackupInfo.privateCopy]).
     */
    fun before(game: LibraryGame, reason: BackupReason, label: String? = null): BackupOutcome

    /**
     * Keeps [files] (extension -> bytes, not read from the game's location) as an automatic
     * backup of [game] with [label], e.g. a copy found in the games folder that changed outside
     * slot. (review N3). Pruned like other automatic backups. Implementations that cannot do it
     * say so with [BackupOutcome.Failed].
     */
    fun keep(game: LibraryGame, files: Map<String, ByteArray>, reason: BackupReason, label: String): BackupOutcome =
        BackupOutcome.Failed("keeping a copy is not supported here")

    /** The game's backups, newest first. */
    fun list(game: LibraryGame): List<BackupInfo>

    /** The files of backup [id] by extension, or null when it is gone or unreadable. */
    fun read(id: BackupId): Map<String, ByteArray>?

    /** Changes the label only (the folder name stays). True on success. */
    fun rename(id: BackupId, label: String): Boolean

    /** Removes that one backup folder. True when it was removed. */
    fun delete(id: BackupId): Boolean
}

// ---------------------------------------------------------------------------------------------
// Events
// ---------------------------------------------------------------------------------------------

/** What to do at launch about the game's save. */
internal sealed class LaunchDecision {
    /** Launch normally. */
    object Proceed : LaunchDecision()

    /** No local save, but [candidate] exists: ask the player whether to use it. */
    data class Offer(val candidate: Candidate) : LaunchDecision()
}

/**
 * The single hook other features listen on. Every method has an empty default so a listener
 * overrides only what it needs. Called on MainActivity.gameLoader; implementations must not
 * throw (a failing listener never breaks a launch, an exit or an import).
 */
internal interface SaveEvents {
    /** The game was ejected and its save was flushed to the folder. */
    fun gameExited(game: LibraryGame) {}

    /** A restore wrote [keys] for [game] (the new files are in place). */
    fun restoreDone(game: LibraryGame, keys: List<SaveKey>) {}

    /** An import wrote [keys] for [game] (called once per touched game). */
    fun importDone(game: LibraryGame, keys: List<SaveKey>) {}

    /** Asked just before a launch finds no local save; [LaunchDecision.Offer] makes the UI ask. */
    fun beforeLaunch(game: LibraryGame): LaunchDecision = LaunchDecision.Proceed
}

/** A [SaveEvents] that does nothing. */
internal object NoSaveEvents : SaveEvents
