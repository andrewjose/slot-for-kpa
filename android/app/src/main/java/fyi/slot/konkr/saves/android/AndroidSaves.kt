package fyi.slot.konkr.saves.android

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import fyi.slot.konkr.PrivateId
import fyi.slot.konkr.RetroArchStorage
import fyi.slot.konkr.RomCopies
import fyi.slot.konkr.RomFolders
import fyi.slot.konkr.RomLibrary
import fyi.slot.konkr.SaveFolders
import fyi.slot.konkr.SlotBuildBehavior
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.Systems
import fyi.slot.konkr.saves.AdoptMarker
import fyi.slot.konkr.saves.AtomicText
import fyi.slot.konkr.saves.BackupOutcome
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.BackupSource
import fyi.slot.konkr.saves.CompositeSaveEvents
import fyi.slot.konkr.saves.ExitSnapshotEvents
import fyi.slot.konkr.saves.FileCleanupJournal
import fyi.slot.konkr.saves.FileSaveStore
import fyi.slot.konkr.saves.LaunchRestore
import fyi.slot.konkr.saves.LaunchRestoreEvents
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.LooseFolder
import fyi.slot.konkr.saves.MirrorEvents
import fyi.slot.konkr.saves.MirrorSource
import fyi.slot.konkr.saves.SaveArchiveReader
import fyi.slot.konkr.saves.SaveBackups
import fyi.slot.konkr.saves.SaveExporter
import fyi.slot.konkr.saves.SaveImporter
import fyi.slot.konkr.saves.SaveIndex
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.SaveLocation
import fyi.slot.konkr.saves.SaveLocationKind
import fyi.slot.konkr.saves.SaveLocator
import fyi.slot.konkr.saves.SaveMirror
import fyi.slot.konkr.saves.SaveNameCleanup
import fyi.slot.konkr.saves.SaveRestore
import fyi.slot.konkr.saves.SaveSource
import fyi.slot.konkr.saves.SaveStore
import fyi.slot.konkr.saves.SaveStorePaths
import fyi.slot.konkr.saves.StateData
import fyi.slot.konkr.saves.StateProvider
import fyi.slot.konkr.saves.DownloadedSave
import fyi.slot.konkr.saves.TakenOver
import fyi.slot.konkr.saves.sha256Hex
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

// ---------------------------------------------------------------------------------------------
// Pure helpers (no Android classes at run time): unit-tested.
// ---------------------------------------------------------------------------------------------

/** The Save Backups request Rust leaves for [nativePollSaveMenu]: `{uri, platform, core, file, playing}`. */
internal data class SaveMenuRequest(
    val uri: String,
    val platform: String,
    /** The libretro key of the core ("mgba"), not its folder name. */
    val core: String,
    val file: String,
    val playing: Boolean,
)

internal object SaveMenuPayload {
    /** Null when [json] is missing, damaged or has no uri or core. */
    fun parse(json: String?): SaveMenuRequest? {
        if (json.isNullOrBlank()) return null
        return try {
            val o = JSONObject(json)
            val uri = o.optString("uri")
            val core = o.optString("core")
            if (uri.isEmpty() || core.isEmpty()) null
            else SaveMenuRequest(uri, o.optString("platform"), core, o.optString("file"), o.optBoolean("playing", false))
        } catch (e: JSONException) {
            null
        }
    }
}

/** Builds [LibraryGame]s from the "games" array of the ROM library cache. */
internal object LibraryCache {
    /** A safe save stem: not empty, not "." or "..", no separators or control characters. */
    fun validStem(stem: String): Boolean =
        stem.isNotEmpty() && stem != "." && stem != ".." &&
            stem.none { it == '/' || it == '\\' || it.code < 32 }

    /** The stem a ROM file name gives (what RetroArchStorage.target starts from). */
    fun baseStem(filename: String): String = filename.substringBeforeLast('.', filename).trim().take(200)

    /** B3: the title of an entry that has discs, as `DiscGroups.discsOf` reads it for the launch; else null. */
    fun discTitle(game: JSONObject): String? {
        val discs = game.optJSONArray("discs") ?: return null
        if ((0 until discs.length()).none { discs.optString(it).startsWith("content://") }) return null
        return game.optString("title").takeIf { it.isNotBlank() }
    }

    /** [discTitle] of every entry that has one, by uri. */
    fun discTitles(games: JSONArray): Map<String, String> {
        val out = HashMap<String, String>()
        for (i in 0 until games.length()) {
            val obj = games.optJSONObject(i) ?: continue
            discTitle(obj)?.let { out.putIfAbsent(obj.optString("uri"), it) }
        }
        return out
    }

    /** The file name a disc set is saved under: one memory card for all the discs, named as RetroArch names an .m3u's. */
    fun discFileName(title: String): String? = title.takeIf { it.isNotBlank() }?.let { "$it.m3u" }

    /** The stem the launch starts from: a disc set's title, else the ROM's file name. */
    fun plainStem(filename: String, discTitle: String?): String = baseStem(discTitle?.let(::discFileName) ?: filename)

    /**
     * @param coreFolder the save folder name of the core that runs a game of this uri and ROM
     *   extension, or null when slot. does not manage its saves (PSP, N64, ...).
     * @param saveStem the save name (core, system, uri, plain stem).
     * An entry of a shelf slot. has no core for (PSP, PS2, Saturn, ...) is skipped, whatever its extension.
     * Every copy of a game is in it ([LibraryIndex] has one of them for each save).
     */
    fun parse(
        games: JSONArray,
        coreFolder: (uri: String, ext: String) -> String?,
        saveStem: (core: String, system: String, uri: String, stem: String) -> String,
    ): List<LibraryGame> {
        val out = ArrayList<LibraryGame>()
        for (i in 0 until games.length()) {
            val obj = games.optJSONObject(i) ?: continue
            val uri = obj.optString("uri")
            val filename = obj.optString("filename")
            if (uri.isEmpty() || filename.isEmpty()) continue
            // B3: a PS2 or Saturn CHD has a PlayStation extension: the shelf decides, not the name.
            val platform = obj.optString("platform")
            if (platform.isNotEmpty() && Systems.coreFoldersFor(platform).isEmpty()) continue
            // A ZIP's own extension says nothing about the cart: never file saves by it.
            val ext = obj.optString("rom_ext").lowercase()
                .ifEmpty { filename.substringAfterLast('.', "").lowercase() }
                .let { if (it == "zip") Systems.zippedExtension(platform) else it }
            val core = try {
                coreFolder(uri, ext)
            } catch (e: Exception) {
                null
            }
            if (core.isNullOrEmpty()) continue
            val base = plainStem(filename, discTitle(obj))
            if (!validStem(base)) continue
            val stem = try {
                saveStem(core, Systems.saveSystem(ext, platform), uri, base)
            } catch (e: Exception) {
                base
            }
            if (!validStem(stem)) continue
            out.add(LibraryGame(uri, filename, ext, platform, core, stem, base))
        }
        return out
    }
}

/** Which file names are a game's save states (private States/<Core>/ or a states folder). */
internal object StateNames {
    fun matches(stem: String, name: String): Boolean {
        if (name == "$stem.state" || name == "$stem.state.auto") return true
        if (!name.startsWith("$stem.state")) return false
        val rest = name.substring(stem.length + ".state".length)
        return rest.length == 1 && rest[0] in '1'..'9'
    }
}

/** A [SaveStore] that asks [current] for the store to use on every call (the backups root can change). */
internal class DynamicSaveStore(private val current: () -> SaveStore) : SaveStore {
    override val identity: String get() = current().identity
    override fun list(dir: String): List<SaveStore.Entry> = current().list(dir)
    override fun read(path: String, limit: Int): ByteArray? = current().read(path, limit)
    override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean =
        current().write(path, bytes, createOnly)
    override fun mkdirs(dir: String): Boolean = current().mkdirs(dir)
    override fun exists(path: String): Boolean = current().exists(path)
    override fun deleteTree(path: String): Boolean = current().deleteTree(path)
    override fun stat(path: String): SaveStore.Entry? = current().stat(path)
    override fun setMtime(path: String, mtime: Long): Boolean = current().setMtime(path, mtime)
}

// ---------------------------------------------------------------------------------------------
// Where a game's saves are now (a straight extraction of loadGameFromSaf's resolution)
// ---------------------------------------------------------------------------------------------

/**
 * @param copiesOf every ROM of the library with a save name, in a core's save family, hidden copies too.
 * @param romRoots the ROM folders in their order.
 */
internal class AndroidSaveLocator(
    private val context: Context,
    private val copiesOf: (core: String, saveStem: String) -> List<LibraryGame>,
    private val romRoots: () -> List<String>,
) : SaveLocator {
    private val stores = ConcurrentHashMap<String, SafSaveStore>()

    @Volatile private var permissionsAt = 0L
    @Volatile private var permissions: List<Pair<Uri, Boolean>> = emptyList()

    private fun prefs() = context.getSharedPreferences(AndroidSaves.PREFS, Context.MODE_PRIVATE)

    fun store(root: String): SafSaveStore =
        stores.getOrPut(root) { SafSaveStore(context.contentResolver, Uri.parse(root)) }

    /** (uri, write?) of the persisted grants, cached for a few seconds (an export asks per game). */
    private fun grants(): List<Pair<Uri, Boolean>> {
        val now = SystemClock.elapsedRealtime()
        if (now - permissionsAt > GRANTS_TTL_MS) {
            permissions = context.contentResolver.persistedUriPermissions.map { it.uri to it.isWritePermission }
            permissionsAt = now
        }
        return permissions
    }

    /** True when slot. holds a persisted write grant on the tree that contains [uri]. */
    fun canWrite(uri: Uri): Boolean = try {
        val tree = DocumentsContract.buildTreeDocumentUri(uri.authority, DocumentsContract.getTreeDocumentId(uri))
        grants().any { it.first == tree && it.second }
    } catch (e: IllegalArgumentException) {
        false
    }

    /** H1: slot. has no access at all any more to the folder tree that holds [gameUri] (the grant was revoked or lost). */
    private fun accessLost(gameUri: String): Boolean = try {
        val game = Uri.parse(gameUri)
        val tree = DocumentsContract.buildTreeDocumentUri(game.authority, DocumentsContract.getTreeDocumentId(game))
        grants().none { it.first == tree }
    } catch (e: IllegalArgumentException) {
        false // not in a folder tree
    }

    /**
     * The folder of [gameUri]'s system in the ROM folder it came from (gba/ in ROMs/, or a system's own ROM folder).
     * Null when slot. may not write there, or its provider doesn't name documents by path. One copy's folder: the
     * saves are in the [home] of the name.
     */
    fun romFolderRoot(gameUri: String): String? = try {
        val game = Uri.parse(gameUri)
        val treeId = DocumentsContract.getTreeDocumentId(game)
        val tree = DocumentsContract.buildTreeDocumentUri(game.authority, treeId)
        if (grants().none { it.first == tree && it.second }) null
        else {
            val prefs = prefs()
            val systemTree = RomFolders.System.entries.any {
                prefs.getString(RomFolders.key(it), null)?.let(Uri::parse) == tree
            }
            SaveFolders.romFolderId(treeId, DocumentsContract.getDocumentId(game), systemTree)
                ?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it).toString() }
        }
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Every ROM with [game]'s save name, itself too, the first ROM folder's first. */
    private fun copies(game: LibraryGame): List<LibraryGame> =
        (copiesOf(game.core, game.saveStem) + game).distinctBy { it.uri }.sortedWith(compareBy(RomCopies.order(romRoots())) { it.uri })

    /**
     * Where the saves and states of [game]'s name go "with the ROMs", or null: one folder for all copies of a game,
     * that of the first copy whose folder slot. may write to. With a folder each, slot. could not tell its own older
     * copy from a changed one.
     */
    fun home(game: LibraryGame): String? = copies(game).firstNotNullOfOrNull { romFolderRoot(it.uri) }

    /** [home], with folder access as it is this moment. */
    fun homeAtLaunch(game: LibraryGame): String? {
        permissionsAt = 0L
        return home(game)
    }

    /** The folders of [game]'s copies that are not its [home]. */
    fun otherRoots(game: LibraryGame): List<String> =
        SaveNameCleanup.otherRoots(home(game), copies(game).mapNotNull { romFolderRoot(it.uri) }, ::folderOf)

    /**
     * The folder URI string a game's saves go to (null: slot.'s own storage), and whether it is the ROM folder.
     * [own]: as if the game had no other copy.
     */
    private fun resolveRoot(game: LibraryGame, states: Boolean, own: Boolean = false): Pair<String?, Boolean> {
        val prefs = prefs()
        val read = { key: String -> prefs.getString(key, null) }
        val base = if (states) SaveFolders.STATE_ROOT else SaveFolders.SAVE_ROOT
        val setting = SaveFolders.resolve(read, base, game.romExt, game.core)
        val withRoms = setting == SaveFolders.WITH_ROMS
        val chosen = if (!withRoms) setting else if (own) romFolderRoot(game.uri) else home(game)
        // H1: "with the ROMs" and the folder can't be reached: its saves are there, not in slot.'s own storage.
        if (withRoms && chosen == null && accessLost(game.uri)) throw IOException("no access to the ROM folder any more")
        val policy = SlotBuildBehavior.storagePolicy(
            context.packageName,
            if (states) null else chosen,
            if (states) chosen else null,
            false,
        )
        return (if (states) policy.statesRoot else policy.savesRoot) to withRoms
    }

    /** 5a: the folder (URI string) for this ROM's saves or states, not its name's [home]; null for slot.'s own storage. Throws. */
    fun ownRoot(game: LibraryGame, states: Boolean): String? = resolveRoot(game, states, own = true).first

    /** Saves or states of [game] go with the ROMs. */
    fun withRoms(game: LibraryGame, states: Boolean): Boolean = resolveRoot(game, states, own = true).second

    /** 5a: which real folder a root URI names (authority and document id). */
    fun folderOf(root: String): String {
        val uri = Uri.parse(root)
        return try {
            "${uri.authority}|${RetroArchStorage.rootId(uri)}"
        } catch (e: Exception) {
            root
        }
    }

    /** The folder URI string [game]'s saves go to now (the tree its sync records name), or null. */
    fun saveRootOf(game: LibraryGame): String? = try {
        resolveRoot(game, states = false).first
    } catch (e: Exception) {
        null
    }

    /** Like [location] but throws when the save folder cannot be resolved or opened (Clean Up must not guess). */
    fun locationStrict(game: LibraryGame): SaveLocation {
        val (root, withRoms) = resolveRoot(game, states = false)
        val privateDir = File(context.filesDir, "Saves/${game.core}")
        return if (root == null) {
            SaveLocation(
                FileSaveStore(File(context.filesDir, "Saves").apply { mkdirs() }),
                game.core, privateDir, SaveLocationKind.PRIVATE_ONLY,
            )
        } else {
            SaveLocation(
                store(root), game.core, privateDir,
                if (withRoms) SaveLocationKind.WITH_ROMS else SaveLocationKind.FOLDER, folderOf(root),
            )
        }
    }

    override fun location(game: LibraryGame): SaveLocation? {
        return try {
            locationStrict(game)
        } catch (e: Exception) {
            Log.w(TAG, "No save location for ${game.title}", e)
            null
        }
    }

    /** Like [statesStore] but throws when a chosen states folder cannot be opened; null only when none is chosen. */
    fun statesStoreStrict(game: LibraryGame): SaveStore? = resolveRoot(game, states = true).first?.let { store(it) }

    /** The chosen save-state folder for [game] (not slot.'s private States/), or null. */
    fun statesStore(game: LibraryGame): SaveStore? = try {
        resolveRoot(game, states = true).first?.let { store(it) }
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val TAG = "SlotSaves"
        const val GRANTS_TTL_MS = 5_000L
    }
}

// ---------------------------------------------------------------------------------------------
// Everything the save features need, built once per activity
// ---------------------------------------------------------------------------------------------

/**
 * The Android side of the save features: the locator, the stores, the library index, and the
 * WP2/WP3 objects wired together the way WP3 recommended (events `[MirrorEvents, ExitSnapshotEvents,
 * LaunchRestoreEvents]`, sources `[MirrorSource, BackupSource]`).
 *
 * @param coreForUri `nativeCoreForUri`: the libretro key of the core chosen for a ROM.
 * @param saveStem `nativeSaveStemPeek(filesDir, coreFolder, system, uri, plainStem)`: null keeps the plain stem.
 *   Read-only: building the library must never register a game (only a launch does).
 */
internal class AndroidSaves(
    private val context: Context,
    private val coreForUri: (String) -> String,
    private val saveStem: (filesDir: String, core: String, system: String, uri: String, stem: String) -> String?,
) {
    val locator: AndroidSaveLocator = AndroidSaveLocator(context,
        { core, stem -> library(anyAge = true).copiesOf(core, stem) }, { romRootUris() })

    init {
        AtomicText.warn = { Log.w(TAG, it) }
    }

    private val filesDir: File get() = context.filesDir

    // The disk parts (the index file, the private folders) open on first use, which is on the
    // game loader (SaveUi's work, the launch and exit hooks), so building this on the UI thread
    // costs nothing.

    val index: SaveIndex by lazy { SaveIndex.open(File(File(filesDir, "SaveIndex").apply { mkdirs() }, "index.tsv")) { key ->
        // What 3.2.0 synced was in the folder where a launch or an eject last saw the file.
        RetroArchStorage.lastTree(filesDir, key.core, key.fileName)?.let { locator.folderOf(it) }
    } }

    val mirror: SaveMirror by lazy { SaveMirror(FileSaveStore(File(filesDir, "SaveMirror").apply { mkdirs() }), index) }

    private val privateBackups: FileSaveStore by lazy { FileSaveStore(File(filesDir, "SaveBackups").apply { mkdirs() }) }

    /** Backups live in `<save folder>/_backups/` when an all-systems save folder is chosen and writable, else here. */
    private fun backupsStore(): SaveStore {
        val setting = prefs().getString(SaveFolders.SAVE_ROOT, null)
        if (setting == null || setting == SaveFolders.WITH_ROMS) return privateBackups
        return try {
            val root = SlotBuildBehavior.storagePolicy(context.packageName, setting, null, false).savesRoot
            if (root != null && locator.canWrite(Uri.parse(root))) locator.store(root) else privateBackups
        } catch (e: Exception) {
            privateBackups
        }
    }

    /** False when backups are in slot.'s own storage (they are lost if slot. is uninstalled without keeping data). */
    fun backupsInSaveFolder(): Boolean = backupsStore() !== privateBackups

    val backups = SaveBackups(DynamicSaveStore { backupsStore() }, locator, onWarning = { Log.w(TAG, "Save backup: $it") })

    val backupSource = BackupSource(backups)

    /** Precedence for a missing local save: the mirror, then the newest backup (cloud joins later). */
    val sources: List<SaveSource> by lazy { listOf(MirrorSource(mirror), backupSource) }

    val events: CompositeSaveEvents by lazy {
        CompositeSaveEvents(
            listOf(
                MirrorEvents(mirror, locator),
                ExitSnapshotEvents(backups) { exitSnapshotEnabled() },
                LaunchRestoreEvents(locator, sources),
            ),
        )
    }

    /** WP5's launch marker: the next launch uses the save that was just written. It holds the
     *  SHA-256 of the .srm now in the folder, so it only counts while the folder still has it,
     *  and the extensions of the extras that were actually written (only those are adopted). */
    val adoptMarker = AdoptMarker { game, location, written ->
        val id = PrivateId.of(game.core, game.saveStem)
        when (location.kind) {
            SaveLocationKind.FOLDER, SaveLocationKind.WITH_ROMS -> {
                val srm = location.store.read(location.path(game.primaryKey))
                RetroArchStorage.stage(
                    RetroArchStorage.adoptMarker(filesDir, id, game.core),
                    RetroArchStorage.adoptMarkerContent(srm, written.map { it.ext }),
                )
            }
            // D1: the resume point is older than another save, not than another clock.
            SaveLocationKind.PRIVATE_ONLY -> if (written.any { it.ext in SaveKinds.mainExts(game.core) }) {
                RetroArchStorage.markStateStale(filesDir, id, game.core)
            }
        }
    }

    val restore: SaveRestore by lazy { SaveRestore(backups, locator, events) { game, location, written -> adoptMarker.mark(game, location, written) } }

    val importer: SaveImporter by lazy { SaveImporter(locator, backups, adoptMarker, events) }

    private fun prefs() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun exitSnapshotEnabled(): Boolean = prefs().getBoolean(KEY_EXIT_SNAPSHOT, false)

    fun setExitSnapshot(on: Boolean) {
        prefs().edit().putBoolean(KEY_EXIT_SNAPSHOT, on).apply()
    }

    /**
     * A1: slot.'s own save of the game [core], [stem] is newer than the save folder's: it was played on and that never
     * reached the folder (a crash or an empty battery in the middle of a game). Almost always answered from slot.'s own
     * files; the folder is read, through [io], only when they say so.
     */
    fun ownNewer(core: String, stem: String, io: (() -> Boolean) -> Boolean): Boolean {
        val root = File(filesDir, "Saves/$core")
        val names = SaveKinds.mainExts(core).map { "$stem.$it" }.filter { File(root, it).isFile }
        if (names.isEmpty()) return false
        val game = library(anyAge = true).copiesOf(core, stem).firstOrNull()?.copy(core = core, saveStem = stem) ?: return false
        // Share GBA Saves leaves a core's own copy behind on purpose; its launches sort that out.
        if (LaunchRestore.skipForSharedGba(game.romExt, prefs().getBoolean(KEY_SHARE_GBA, false))) return false
        val newer = names.filter { name ->
            RetroArchStorage.lastTree(filesDir, core, name)?.let { RetroArchStorage.ownNewer(filesDir, it, core, name) } == true
        }
        if (newer.isEmpty()) return false
        return io {
            val tree = locator.saveRootOf(game)
            tree != null && newer.any { name ->
                RetroArchStorage.ownNewer(filesDir, tree, core, name) &&
                    locator.store(tree).read("$core/$name", SaveKinds.MAX_SAVE)?.let { there ->
                        there.isNotEmpty() && !there.contentEquals(File(root, name).readBytes())
                    } == true
            }
        }
    }

    // --- the library --------------------------------------------------------------------------

    private var cachedLibrary: LibraryIndex? = null
    /** The disc-set titles of [cachedLibrary]'s cache, for [makeGame]. */
    private var cachedDiscTitles: Map<String, String> = emptyMap()
    private var cachedKey = ""
    private var cachedAt = 0L

    /** The library as the save code sees it; rebuilt when the ROM cache or a save name table changed (or after a minute, not with [anyAge]). */
    @Synchronized
    fun library(anyAge: Boolean = false): LibraryIndex {
        val cache = File(filesDir, ROM_CACHE_NAME)
        val key = listOf(cache, File(filesDir, "Saves/SaveNames.tsv"), File(filesDir, "Saves/SaveSystems.tsv"))
            .joinToString(":") { "${it.lastModified()}:${it.length()}" }
        val now = SystemClock.elapsedRealtime()
        val have = cachedLibrary
        if (have != null && key == cachedKey && (anyAge || now - cachedAt < LIBRARY_TTL_MS)) return have
        val built = LibraryIndex(readLibrary(cache))
        cachedLibrary = built
        cachedKey = key
        cachedAt = now
        return built
    }

    private fun readLibrary(cache: File): List<LibraryGame> {
        cachedDiscTitles = emptyMap()
        if (!cache.isFile || cache.length() !in 1L..RomLibrary.CACHE_MAX_BYTES.toLong()) return emptyList()
        return try {
            val stored = JSONObject(cache.readText(Charsets.UTF_8))
            val games = stored.optJSONArray("games") ?: return emptyList()
            // A copy that doesn't show can have been the one that was played, and its folder can have a save.
            stored.optJSONArray("hidden")?.let { hidden -> for (i in 0 until hidden.length()) games.put(hidden.get(i)) }
            cachedDiscTitles = LibraryCache.discTitles(games)
            parse(games) { core, system, uri, stem -> saveStem(filesDir.absolutePath, core, system, uri, stem) ?: stem }
                // The first copy stands for the save.
                .sortedWith(compareBy(RomCopies.order(romRootUris())) { it.uri })
        } catch (e: Exception) {
            Log.w(TAG, "No library for saves", e)
            emptyList()
        }
    }

    private fun parse(games: JSONArray, saveStem: (String, String, String, String) -> String): List<LibraryGame> =
        LibraryCache.parse(games, { uri, ext -> Systems.coreFolder(coreForUri(uri), ext) }, saveStem)

    /** The library of a scan ([gamesJson]) as save_names.rs takes it. */
    fun namesJson(gamesJson: String): String {
        val games = JSONArray(gamesJson)
        val all = (0 until games.length()).mapNotNull { games.optJSONObject(it) }
        val copyOf = all.filter(RomCopies::isHidden).associate { it.optString("uri") to it.optString(RomCopies.COPY_OF) }
        val uncompared = all.filter { it.optBoolean(RomCopies.UNCOMPARED) }.mapTo(HashSet()) { it.optString("uri") }
        return SaveNameCleanup.libraryJson(parse(games) { _, _, _, stem -> stem }, copyOf, uncompared)
    }

    /** After save_names.rs brought games of 3.2.0 along: their other saves go to Save Backups. How many did. */
    @Synchronized
    fun settleTakenOver(forgetState: (core: String, name: String) -> Unit): Int =
        TakenOver(filesDir,
            keep = { core, name, files, label ->
                val game = library().copiesOf(core, name).firstOrNull()?.copy(core = core)
                    ?: LibraryGame("", name, "", "", core, name)
                backups.keep(game, files, BackupReason.IMPORT, label) is BackupOutcome.Created
            },
            stateStores = { core, name ->
                library().copiesOf(core, name).firstOrNull()?.copy(core = core)?.let { game ->
                    listOf(FileSaveStore(File(filesDir, "States").apply { mkdirs() })) + listOfNotNull(locator.statesStoreStrict(game))
                }
            },
            forgetSynced = { core, name, all ->
                for (entry in index.all()) {
                    if (entry.key.core == core && entry.key.stem.equals(name, ignoreCase = true)) {
                        index.update(entry.key) { it.copy(cloudBaseSha = null, cloudEtag = null, cloudSyncedAt = 0L) }
                    }
                }
                if (all) forgetState(core, name)
            },
            log = { Log.w(TAG, it) }).settle()

    /** All the core folder names, for the importer's zip checks. */
    val knownCores: Set<String> get() = Systems.CORE_FOLDERS

    /** The game a Save Backups request is for, with the core the player selected. Null when slot. keeps no saves for it. */
    fun gameFromMenu(request: SaveMenuRequest): LibraryGame? {
        val known = library().byUri(request.uri)
        val filename = known?.filename ?: request.file
        val shelf = known?.platform ?: Systems.shelfCode(request.platform)
        var ext = known?.romExt ?: filename.substringAfterLast('.', "").lowercase()
        // An unknown shelf: no guess at what the ZIP holds, or another game's save could be shown.
        if (known == null && ext == "zip") ext = Systems.zippedExtension(shelf ?: return null)
        val core = try {
            Systems.coreFolder(request.core, ext)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return makeGame(request.uri, filename, ext, shelf ?: request.platform, core)
    }

    /**
     * The game being launched (ext = the cart's own extension, core = its save folder name), with
     * the save stem the launch itself uses ([saveStem], from `RetroArchStorage.target`): not derived
     * again from the document name, which differs for zips and disc sets.
     */
    fun gameForLaunch(rawUri: String, romName: String, romExt: String, coreFolder: String, saveStem: String): LibraryGame? {
        if (!LibraryCache.validStem(saveStem)) return null
        return LibraryGame(rawUri, romName, romExt.lowercase(), Systems.platformFor(romExt) ?: "", coreFolder, saveStem)
    }

    /** The game that was just ejected ([coreKey] is the libretro key from the save-flush payload). */
    fun gameForExit(rawUri: String, coreKey: String): LibraryGame? {
        val known = library().byUri(rawUri) ?: return null
        val core = Systems.folderForKey(coreKey)
        if (core == known.core) return known
        return makeGame(known.uri, known.filename, known.romExt, known.platform, core)
    }

    /** [game] as the library has it now (its save stem may have changed since it was queued); null when it is gone. */
    fun refreshed(game: LibraryGame): LibraryGame? {
        val known = library().byUri(game.uri) ?: return null
        return if (known.core == game.core) known else makeGame(known.uri, known.filename, known.romExt, known.platform, game.core)
    }

    @Synchronized
    private fun discTitle(uri: String): String? = cachedDiscTitles[uri]

    private fun makeGame(uri: String, filename: String, ext: String, platform: String, core: String): LibraryGame? {
        val base = LibraryCache.plainStem(filename, discTitle(uri))
        if (!LibraryCache.validStem(base)) return null
        val stem = try {
            saveStem(filesDir.absolutePath, core, Systems.saveSystem(ext, platform), uri, base) ?: base
        } catch (e: Exception) {
            base
        }
        if (!LibraryCache.validStem(stem)) return null
        return LibraryGame(uri, filename, ext, platform, core, stem, base)
    }

    // --- ROM folders, loose saves, states ------------------------------------------------------

    /** Every chosen ROM folder (tree URI strings): each system's own, All Systems, and the more folders. */
    fun romRootUris(): List<String> {
        val prefs = prefs()
        val own = RomFolders.System.entries.mapNotNull { prefs.getString(RomFolders.key(it), null) }
        val all = listOfNotNull(prefs.getString(RomFolders.ALL, null)) +
            RomFolders.parseMore(prefs.getString(RomFolders.MORE, null))
        return (own + all).distinct()
    }

    /** The tree document id of a ROM folder or of a game document, or null when it has none. */
    fun treeIdOf(uri: String): String? = try {
        DocumentsContract.getTreeDocumentId(Uri.parse(uri))
    } catch (e: IllegalArgumentException) {
        null
    }

    /**
     * Folders that may hold RetroArch-style saves beside the ROMs: the folder of every library ROM
     * (only where document ids are paths, as on internal storage and SD cards).
     */
    fun looseFolders(): List<LooseFolder> {
        // authority|treeId|dir -> (tree URI, dir, URIs of the library ROMs in that very folder)
        val folders = LinkedHashMap<String, Triple<String, String, MutableSet<String>>>()
        for (game in library().copies) {
            try {
                val uri = Uri.parse(game.uri)
                val treeId = DocumentsContract.getTreeDocumentId(uri)
                val docId = DocumentsContract.getDocumentId(uri)
                val prefix = if (treeId.endsWith(":")) treeId else "$treeId/"
                if (!docId.startsWith(prefix)) continue
                val dir = docId.removePrefix(prefix).substringBeforeLast('/', "")
                val folder = folders.getOrPut("${uri.authority}|$treeId|$dir") {
                    Triple(DocumentsContract.buildTreeDocumentUri(uri.authority, treeId).toString(), dir, HashSet())
                }
                folder.third.add(game.uri)
            } catch (e: Exception) {
                // a game without a path-like id has no loose saves to find
            }
        }
        val out = ArrayList<LooseFolder>()
        for ((tree, dir, uris) in folders.values) {
            try {
                out.add(LooseFolder(locator.store(tree), dir, uris))
            } catch (e: Exception) {
                // a tree that cannot be opened has no loose saves to find
            }
        }
        return out
    }

    /**
     * Every folder that can hold [game]'s saves, states or state pictures under the plain name, for Clean Up Save
     * Names: the game's core AND each sibling core of its save family (they share saves), in slot.'s private
     * Saves/ and States/ and in the chosen save and states folders. A folder that cannot be resolved or opened is
     * returned as an unreadable place, so the game is blocked instead of treated as free.
     */
    private fun cleanupPlaces(game: LibraryGame): List<SaveNameCleanup.Place> {
        val out = ArrayList<SaveNameCleanup.Place>()
        val cores = SaveNameCleanup.familyFolders(game.core).let { if (game.core in it) it else it + game.core }
        val location = try { locator.locationStrict(game) } catch (e: Exception) { out.add(unreadable(game.core, false)); null }
        val states = try { locator.statesStoreStrict(game) } catch (e: Exception) { out.add(unreadable(game.core, true)); null }
        for (core in cores) {
            if (location != null) out.add(SaveNameCleanup.Place(location.store, core, false, core, "saves-chosen"))
            if (location == null || location.kind != SaveLocationKind.PRIVATE_ONLY) {
                out.add(SaveNameCleanup.Place(FileSaveStore(File(filesDir, "Saves")), core, false, core, "saves-private"))
            }
            out.add(SaveNameCleanup.Place(FileSaveStore(File(filesDir, "States")), core, true, core, "states-private"))
            if (states != null) out.add(SaveNameCleanup.Place(states, core, true, core, "states-chosen"))
        }
        return out
    }

    /**
     * 5a: with saves "with the ROMs", GB, GBC and GBA each have their own system folder holding the same core
     * folders. The family's other system folders are check-only places (no copy is ever made there).
     */
    private fun siblingPlaces(game: LibraryGame): List<SaveNameCleanup.Place> {
        val cores = SaveNameCleanup.familyFolders(game.core).let { if (game.core in it) it else it + game.core }
        val prefs = prefs()
        val systemDocs = RomFolders.System.entries
            .filter { system -> Systems.coreFoldersFor(system.platform).any { it in cores } }
            .mapNotNull { system ->
                try {
                    val tree = Uri.parse(prefs.getString(RomFolders.key(system), null) ?: return@mapNotNull null)
                    val id = DocumentsContract.getTreeDocumentId(tree)
                    // Any document inside the tree: romFolderRoot then answers with the system folder itself.
                    val inside = if (id.endsWith(":")) "${id}x" else "$id/x"
                    DocumentsContract.buildDocumentUriUsingTree(tree, inside).toString() to system.platform.lowercase()
                } catch (e: Exception) {
                    null
                }
            }
        val probes = SaveNameCleanup.familyProbes(game, library().copies, systemDocs)
        val out = ArrayList<SaveNameCleanup.Place>()
        for (states in booleanArrayOf(false, true)) {
            val roots = ArrayList<String>()
            var failed = false
            var own: String? = null
            try {
                own = locator.ownRoot(game, states)
                for (probe in probes) locator.ownRoot(probe, states)?.let { roots.add(it) }
            } catch (e: Exception) {
                failed = true
            }
            for (root in SaveNameCleanup.otherRoots(own, roots, locator::folderOf)) {
                for (core in cores) {
                    val label = (if (states) "states" else "saves") + "-" + locator.folderOf(root).substringAfterLast(':')
                    out.add(try {
                        SaveNameCleanup.Place(locator.store(root), core, states, core, label, checkOnly = true)
                    } catch (e: Exception) {
                        unreadable(core, states)
                    })
                }
            }
            if (failed) out.add(unreadable(game.core, states))
        }
        return out
    }

    /** A place whose listing always fails: Clean Up treats the game as "needs your choice". */
    private fun unreadable(core: String, states: Boolean) = SaveNameCleanup.Place(UnreadableStore, core, states, core)

    private object UnreadableStore : SaveStore {
        override val identity: String = "unreadable"
        override fun list(dir: String): List<SaveStore.Entry> = throw IOException("folder not available")
        override fun read(path: String, limit: Int): ByteArray? = throw IOException("folder not available")
        override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean = throw IOException("folder not available")
        override fun mkdirs(dir: String): Boolean = false
        override fun exists(path: String): Boolean = false
        override fun deleteTree(path: String): Boolean = false
    }

    fun nameCleanup(plan: (String) -> String, apply: (String) -> String, isPlaying: () -> Boolean = { false }, onRenamed: (LibraryGame, SaveNameCleanup.Fix) -> Unit = { _, _ -> }) =
        SaveNameCleanup(::cleanupPlaces, plan, apply, isPlaying, onRenamed, FileCleanupJournal(File(filesDir, "Saves/CleanupJournal.txt")),
            log = { Log.i(TAG, it) }, siblings = ::siblingPlaces, homes = object : SaveNameCleanup.Homes {
                override fun apart(game: LibraryGame, fix: SaveNameCleanup.Fix): Boolean =
                    withRoms(game) && plainHome(game, fix)?.let(locator::folderOf) != locator.romFolderRoot(game.uri)?.let(locator::folderOf)

                override fun settle(game: LibraryGame, fix: SaveNameCleanup.Fix, codedWins: Boolean) {
                    if (!codedWins) return
                    val home = if (apart(game, fix)) plainHome(game, fix) else null
                    val folder = home == null && locator.saveRootOf(game) != null
                    for (core in SaveNameCleanup.familyFolders(game.core)) {
                        if (folder) RetroArchStorage.nameTaken(filesDir, core, fix.plain)
                        else RetroArchStorage.forgetSynced(filesDir, core, fix.plain)
                        // The coded save was copied to slot.'s own storage, not to the folder the name saves in. What is
                        // there is kept aside, and the next launch puts slot.'s in its place.
                        if (home != null) setAside(home, core, fix.plain, fix.hashed)
                    }
                }
            })

    private fun withRoms(game: LibraryGame) = locator.withRoms(game, states = false) || locator.withRoms(game, states = true)

    /** The folder the saves under [fix]'s plain name go to. */
    private fun plainHome(game: LibraryGame, fix: SaveNameCleanup.Fix): String? = locator.home(game.copy(saveStem = fix.plain))

    private fun setAside(root: String, core: String, stem: String, coded: String) {
        val store = locator.store(root)
        for (name in SaveKinds.extsFor(core).map { "$stem.$it" } + "$stem.state.auto") {
            val state = name.endsWith(".state.auto")
            val bytes = store.read("$core/$name", if (state) SaveArchiveReader.MAX_STATE else SaveKinds.MAX_SAVE)?.takeIf { it.isNotEmpty() } ?: continue
            if (!store.write("$core/$name.kept-${System.currentTimeMillis()}", bytes, createOnly = true)) throw IOException("$name could not be kept aside")
            RetroArchStorage.keepOwn(filesDir, root, core, name, bytes)
            // Without a state of its own the coded save must not go on from this one.
            if (state && !RetroArchStorage.hasOwnAutoState(filesDir, PrivateId.of(core, coded), core)) {
                RetroArchStorage.markStateStale(filesDir, PrivateId.of(core, coded), core)
            }
        }
    }

    /** Before the import of a launch, with saves in the ROM folders: see [DownloadedSave]. */
    fun bringDownloaded(game: LibraryGame) {
        try {
            index // opened before the import notes this folder as the last one seen ([SaveIndex.open])
            val file = RetroArchStorage.adoptMarker(filesDir, PrivateId.of(game.core, game.saveStem), game.core)
            val marker = file.takeIf { it.isFile && it.length() <= 256 }?.readBytes() ?: return
            fun at(root: String): (String) -> ByteArray? = { ext -> locator.store(root).read("${game.core}/${game.key(ext).fileName}", SaveKinds.MAX_SAVE) }
            val home = locator.home(game) ?: return
            val sources = locator.otherRoots(game).map(::at) + { ext: String -> mirror.read(game.key(ext)) }
            if (DownloadedSave.bring(SaveKinds.extsFor(game.core), RetroArchStorage.adoptMarkerExtras(marker),
                    { RetroArchStorage.adoptMarkerMatches(marker, it) }, at(home), sources) { ext, bytes ->
                    locator.store(home).write("${game.core}/${game.key(ext).fileName}", bytes, createOnly = true)
                }) Log.i(TAG, "The save that was put here for ${game.title} came along to its folder")
        } catch (e: Exception) {
            Log.w(TAG, "The save put here for ${game.title} was not looked for", e)
        }
    }

    /**
     * Before the import of a launch: a save of [game] in the folder of another copy that is not slot.'s own, and not the
     * one in use, goes to Save Backups, with its clock (.rtc). Once for each such save; the file itself stays. A clock alone
     * is none: it changes whenever the game runs. The folder's name when there was one, else null.
     */
    fun keepOtherSaves(game: LibraryGame): String? {
        var kept: String? = null
        try {
            val exts = SaveKinds.extsFor(game.core).filter { it != "rtc" }
            fun name(ext: String) = game.key(ext).fileName
            val others = locator.otherRoots(game)
            if (others.isEmpty()) return null
            val home = locator.home(game)?.let(locator::store)
            val own = exts.flatMap { listOf(File(filesDir, "Saves/${game.core}/${name(it)}").takeIf(File::isFile)?.readBytes(),
                home?.read("${game.core}/${name(it)}", SaveKinds.MAX_SAVE)) }.filterNotNull().mapTo(HashSet()) { sha256Hex(it) }
            for (root in others) {
                val store = locator.store(root)
                val files = exts.mapNotNull { ext -> store.read("${game.core}/${name(ext)}", SaveKinds.MAX_SAVE)?.takeIf { it.isNotEmpty() }?.let { ext to it } }.toMap()
                val new = files.filter { (ext, bytes) ->
                    val sha = sha256Hex(bytes)
                    sha !in own && RetroArchStorage.lastSynced(filesDir, root, game.core, name(ext)) != sha &&
                        RetroArchStorage.lastSynced(filesDir, root, game.core, otherPrint(name(ext), root)) != sha
                }
                if (new.isEmpty()) continue
                val clock = store.read("${game.core}/${name("rtc")}", MAX_CLOCK)?.takeIf { it.isNotEmpty() }
                val label = SaveFolders.shortName(RetroArchStorage.rootId(Uri.parse(root)))
                if (backups.keep(game, files + listOfNotNull(clock?.let { "rtc" to it }), BackupReason.IMPORT, "from the copy in $label") !is BackupOutcome.Created) continue
                for ((ext, bytes) in new) RetroArchStorage.rememberSynced(filesDir, root, game.core, otherPrint(name(ext), root), bytes)
                Log.i(TAG, "Another save of ${game.title} in $label is in Save Backups")
                kept = label
            }
        } catch (e: Exception) {
            Log.w(TAG, "The other copies' folders were not looked at", e) // the next launch
        }
        return kept
    }

    private fun otherPrint(name: String, root: String) = "$name.${sha256Hex(root.toByteArray()).take(8)}"

    /** Save states of a game: slot.'s private States/<Core>/ first, then a chosen states folder. */
    fun stateProvider(): StateProvider = StateProvider { game ->
        val out = ArrayList<StateData>()
        val seen = HashSet<String>()
        File(filesDir, "States/${game.core}").listFiles()?.sortedBy { it.name }?.forEach { file ->
            if (file.isFile && StateNames.matches(game.saveStem, file.name) &&
                file.length() in 1L..SaveArchiveReader.MAX_STATE.toLong() && seen.add(file.name)
            ) {
                out.add(StateData(file.name, file.readBytes(), file.lastModified()))
            }
        }
        val store = locator.statesStore(game)
        if (store != null) {
            try {
                for (entry in store.list(game.core)) {
                    if (entry.isDir || !StateNames.matches(game.saveStem, entry.name) || !seen.add(entry.name)) continue
                    val path = SaveStorePaths.join(game.core, entry.name)
                    val bytes = store.read(path, SaveArchiveReader.MAX_STATE) ?: continue
                    if (bytes.isNotEmpty()) out.add(StateData(entry.name, bytes, entry.mtime))
                }
            } catch (e: IOException) {
                Log.w(TAG, "States of ${game.title} could not be read", e)
            }
        }
        out
    }

    private fun readSaveNames(): String? = try {
        val file = File(filesDir, "Saves/SaveNames.tsv")
        if (file.isFile && file.length() < 8L * 1024 * 1024) file.readText(Charsets.UTF_8) else null
    } catch (e: IOException) {
        null
    }

    private fun versionName(): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    } catch (e: Exception) {
        ""
    }

    /** A fresh exporter over the library as it is now. */
    fun exporter(): SaveExporter = SaveExporter(
        index = library(),
        locator = locator,
        clock = System::currentTimeMillis,
        appVersion = versionName(),
        deviceName = Build.MODEL ?: "Android",
        saveNamesTsv = { readSaveNames() },
        loose = looseFolders(),
        states = stateProvider(),
    )

    companion object {
        const val TAG = "SlotSaves"

        /** MainActivity's PREFS (private there, repeated here). */
        const val PREFS = "slot_konkr_library"

        /** MainActivity's ROM_CACHE_NAME (private there, repeated here). */
        const val ROM_CACHE_NAME = "rom-library-cache-v1.json"

        /** MainActivity's SHARE_GBA_SAVES (private there, repeated here). */
        const val KEY_SHARE_GBA = "share_gba_saves"

        const val KEY_EXIT_SNAPSHOT = "save_backup_on_exit"
        /** The biggest .rtc a launch or an eject takes. */
        private const val MAX_CLOCK = 4096
        private const val LIBRARY_TTL_MS = 60_000L
    }
}
