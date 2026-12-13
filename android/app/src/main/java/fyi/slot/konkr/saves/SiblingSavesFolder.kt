package fyi.slot.konkr.saves

import java.io.IOException

/*
 * "Use a saves folder next to my games" (Library > Save Folder > NEXT TO MY GAMES).
 *
 * Pure Kotlin, no android.*: the glue turns the chosen ROM tree URIs into document ids, calls
 * [SiblingSavesFolder.propose], creates/picks the folder, switches the save folder setting to it,
 * then runs [SiblingSavesFolder.buildPlan] and [SiblingSavesFolder.apply].
 *
 * Rules (Andrew's decisions): the new folder is a sibling "saves" folder of the ROM folder; saves
 * already sitting in `<system>/<Core>/` are COPIED to `saves/<Core>/`; nothing is ever deleted;
 * slot.'s own current saves (the private working copies in `filesDir/Saves/<Core>/`, see
 * [SiblingSavesFolder.privateSources]) are copied too and WIN over a different copy beside the
 * ROMs that slot. already knew (it still has what slot. last synced), which is then left where
 * it is (otherwise the next launch could load the older ROM-folder copy over the save the player
 * last used); a different copy beside the ROMs that CHANGED outside slot. since its last sync
 * (Syncthing, another emulator) is a conflict and both are kept: it is copied into the new
 * folder when nothing is there yet, else kept as a labelled backup, and never touched;
 * this is a one-tap choice and is NEVER the default for a fresh install (nothing here selects it by
 * itself); the result is reported as counts.
 */

/** A document id split into volume and path segments ("primary:ROMs/games" -> primary, [ROMs, games]). */
internal data class DocPath(val volume: String, val segments: List<String>) {
    /** The id again: "primary:ROMs/games", or "1234-ABCD:" for a volume root. */
    val id: String get() = "$volume:${segments.joinToString("/")}"
}

/** One proposed sibling folder. */
internal data class SiblingProposal(
    /** Volume the folder lives on ("primary", "1234-ABCD"). */
    val volume: String,
    /** Document id of the folder the new one goes into (the ROM roots' parent). */
    val parentDocId: String,
    /** Name of the folder to create or reuse: "saves", or "_saves" when a ROM root is itself called saves. */
    val name: String,
    /** Document id of the proposed folder (parent + name). */
    val docId: String,
    /** The ROM roots (document ids) this proposal sits beside. */
    val romRoots: List<String>,
    /** Number of library games under [romRoots] (0 when the caller gave no counts). */
    val games: Int,
    /** Something the dialog should say, or null: the folder is inside another ROM root. */
    val warning: String?,
)

/** A ROM root that cannot get a sibling folder, with the text for the dialog. */
internal data class SiblingRefusal(val rootDocId: String, val message: String)

/**
 * What [SiblingSavesFolder.propose] found. [proposals] has one entry per volume, the volume with
 * the most games first. [leftOut] lists ROM roots that are on a proposal's volume but under another
 * parent (only the parent with the most games gets the proposal).
 */
internal data class SiblingProposals(
    val proposals: List<SiblingProposal>,
    val refused: List<SiblingRefusal>,
    val leftOut: List<String>,
) {
    /** The proposal the dialog offers first: the one that holds the most games. Null when none. */
    val best: SiblingProposal? get() = proposals.firstOrNull()
}

/**
 * One folder of existing saves to copy from: [dir] inside [store] holds `<stem>.<ext>` of [core].
 * [isPrivate] marks slot.'s own working copies (`filesDir/Saves/<Core>/`): they are planned first
 * and win over a different file of the same name in a ROM folder.
 */
internal class SiblingSource(val store: SaveStore, val dir: String, val core: String, val isPrivate: Boolean = false) {
    override fun toString(): String = "SiblingSource($dir -> $core${if (isPrivate) ", private" else ""})"
}

/** What the plan does with one existing save file. */
internal enum class SiblingAction {
    /** Not in the saves folder yet: copied. */
    COPY_NEW,

    /** The saves folder already has identical content (same SHA-256): left alone. */
    SAME,

    /** The saves folder has a different file; its game is backed up through BackupsApi, then it is replaced. */
    REPLACE_AFTER_BACKUP,

    /** The saves folder has a different, newer file: left alone (the original stays where it is). */
    KEEP_EXISTING_NEWER,

    /** A different file exists and the game is not in the library, so it cannot be backed up: left alone. */
    CONFLICT_NO_GAME,

    /** Another source folder already planned a different file for the same name: left alone. */
    DUPLICATE_SOURCE,

    /** A file that could not be read (too big, unreadable): left alone. */
    UNREADABLE,

    /**
     * A ROM folder's file that differs from slot.'s own current save of the same name but is
     * still what slot. last synced there: slot.'s copy is newer and is copied instead; the ROM
     * folder's file is left where it is and nothing is written over it.
     */
    SLOT_COPY_WINS,

    /**
     * A ROM folder's file that differs from slot.'s own current save AND changed outside slot.
     * since slot.'s last sync (or slot. never synced it): a conflict, both are kept. It goes into
     * the saves folder only when no file is there yet; otherwise slot.'s copy stays there and
     * this one is kept as a backup ([SiblingSavesFolder.OUTSIDE_LABEL]). Never deleted or
     * overwritten in the ROM folder.
     */
    CHANGED_OUTSIDE,
}

/**
 * What slot. last synced: the SHA-256 hex the sync record (RetroArchStorage.lastSynced) holds for
 * [fileName] of [key]'s core in the game's CURRENT (old) save location, or null when there is
 * none. [game] is null when the file belongs to no library game.
 */
internal fun interface SyncRecords {
    fun lastSynced(game: LibraryGame?, key: SaveKey, fileName: String): String?

    companion object {
        val NONE = SyncRecords { _, _, _ -> null }
    }
}

/** One planned file. [game] is set only when it is known. [destMtime] is null when there is no file there yet. */
internal class SiblingItem(
    val source: SiblingSource,
    val fileName: String,
    val key: SaveKey,
    val size: Long,
    val mtime: Long,
    val sha256: String,
    val destMtime: Long?,
    val action: SiblingAction,
    val game: LibraryGame?,
) {
    val sourcePath: String get() = SaveStorePaths.join(source.dir, fileName)

    /** Path in the saves folder: `<Core>/<file>`. */
    val destPath: String get() = SaveStorePaths.join(key.core, fileName)
}

/** Everything the copy would do. Building it changes nothing. */
internal class SiblingPlan(val items: List<SiblingItem>) {
    fun count(action: SiblingAction): Int = items.count { it.action == action }

    /** Files that will be written (new or replaced). */
    val toWrite: Int get() = count(SiblingAction.COPY_NEW) + count(SiblingAction.REPLACE_AFTER_BACKUP)

    val isEmpty: Boolean get() = items.isEmpty()
}

/** The counts shown to the player after [SiblingSavesFolder.apply]. */
internal data class SiblingReport(
    val copied: Int,
    val alreadyThere: Int,
    val replacedAfterBackup: Int,
    val keptExistingNewer: Int,
    val leftConflicting: Int,
    val duplicateSources: Int,
    val unreadable: Int,
    val failed: Int,
    /** ROM-folder files left where they are because slot.'s own, different save was used. */
    val slotCopyWon: Int = 0,
    /** ROM-folder files changed outside slot. that went into the empty saves folder spot. */
    val outsideCopied: Int = 0,
    /** ROM-folder files changed outside slot. kept as backups beside slot.'s own save. */
    val outsideBackedUp: Int = 0,
) {
    /** One short line for a toast or dialog. Nothing was deleted, so it does not say so per file. */
    fun summary(): String {
        if (copied + alreadyThere + replacedAfterBackup + keptExistingNewer + leftConflicting +
            duplicateSources + unreadable + failed + slotCopyWon + outsideCopied + outsideBackedUp == 0
        ) {
            return "No saves found next to the ROMs to copy."
        }
        val parts = ArrayList<String>()
        parts.add("$copied copied")
        if (replacedAfterBackup > 0) parts.add("$replacedAfterBackup replaced after a backup")
        if (alreadyThere > 0) parts.add("$alreadyThere already there")
        if (keptExistingNewer > 0) parts.add("$keptExistingNewer kept (newer in the saves folder)")
        if (leftConflicting > 0) parts.add("$leftConflicting left (different, no backup possible)")
        if (duplicateSources > 0) parts.add("$duplicateSources skipped (same name in two folders)")
        if (slotCopyWon > 0) parts.add("$slotCopyWon left beside the ROMs (slot.'s own save was used)")
        if (outsideCopied > 0) parts.add("$outsideCopied changed outside slot. copied in (slot.'s own copy differs)")
        if (outsideBackedUp > 0) parts.add("$outsideBackedUp changed outside slot. kept as backups (slot.'s own save is used)")
        if (unreadable > 0) parts.add("$unreadable unreadable")
        if (failed > 0) parts.add("$failed failed")
        return parts.joinToString(", ") + ". Originals were not touched."
    }
}

internal object SiblingSavesFolder {
    const val NAME = "saves"
    const val NAME_WHEN_TAKEN = "_saves"

    /** The label of the backup a ROM-folder copy changed outside slot. is kept in. */
    const val OUTSIDE_LABEL = "from your games folder, changed outside slot."

    /** Splits a document id; null when it has no volume, or has "." / ".." segments. */
    fun parseDocId(id: String): DocPath? {
        val colon = id.indexOf(':')
        if (colon <= 0) return null
        val volume = id.substring(0, colon)
        val segments = id.substring(colon + 1).split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." || it.contains('\\') || it.contains('\u0000') }) return null
        return DocPath(volume, segments)
    }

    /** True when [child] is [parent] or lies below it (same volume, segments compared without case). */
    fun isInside(child: String, parent: String): Boolean {
        val c = parseDocId(child) ?: return false
        val p = parseDocId(parent) ?: return false
        if (c.volume != p.volume || c.segments.size < p.segments.size) return false
        for (i in p.segments.indices) {
            if (!c.segments[i].equals(p.segments[i], ignoreCase = true)) return false
        }
        return true
    }

    /**
     * Proposes the sibling folder for [romRootDocIds] (the document ids of the chosen ROM trees).
     * [gamesPerRoot] maps a root's id to its game count; it only decides which volume or parent
     * is offered first. One proposal per volume. A root with no parent folder (a volume root) or an
     * unreadable id is refused with a message and gets no proposal.
     */
    fun propose(romRootDocIds: List<String>, gamesPerRoot: Map<String, Int> = emptyMap()): SiblingProposals {
        val refused = ArrayList<SiblingRefusal>()
        val parsed = ArrayList<Pair<String, DocPath>>()
        for (id in romRootDocIds.distinct()) {
            val path = parseDocId(id)
            when {
                path == null ->
                    refused.add(SiblingRefusal(id, "This ROM folder's location is not understood, so no folder next to it can be proposed."))
                path.segments.isEmpty() ->
                    refused.add(SiblingRefusal(id, "The ROM folder is the whole storage volume, so there is no place next to it. Pick a saves folder yourself instead."))
                else -> parsed.add(id to path)
            }
        }

        // volume -> parent id -> roots
        val byVolume = LinkedHashMap<String, LinkedHashMap<String, MutableList<Pair<String, DocPath>>>>()
        for (entry in parsed) {
            val path = entry.second
            val parent = DocPath(path.volume, path.segments.dropLast(1))
            byVolume.getOrPut(path.volume) { LinkedHashMap() }.getOrPut(parent.id) { ArrayList() }.add(entry)
        }

        val proposals = ArrayList<SiblingProposal>()
        val leftOut = ArrayList<String>()
        for ((volume, parents) in byVolume) {
            var bestParent: String? = null
            var bestGames = -1
            for ((parentId, roots) in parents) {
                val games = roots.sumOf { gamesPerRoot[it.first] ?: 0 }
                if (games > bestGames) {
                    bestGames = games
                    bestParent = parentId
                }
            }
            val parentId = bestParent ?: continue
            val roots = parents.getValue(parentId)
            for ((otherParent, otherRoots) in parents) {
                if (otherParent != parentId) otherRoots.forEach { leftOut.add(it.first) }
            }
            val taken = roots.any { it.second.segments.last().equals(NAME, ignoreCase = true) }
            val name = if (taken) NAME_WHEN_TAKEN else NAME
            val parentPath = parseDocId(parentId)!!
            val docId = DocPath(volume, parentPath.segments + name).id
            val inside = parsed.firstOrNull { (id, _) -> id !in roots.map { it.first } && isInside(docId, id) }
            proposals.add(
                SiblingProposal(
                    volume = volume,
                    parentDocId = parentPath.id,
                    name = name,
                    docId = docId,
                    romRoots = roots.map { it.first },
                    games = bestGames,
                    warning = inside?.let { "The folder would sit inside another ROM folder (${it.first}), so that folder's scan would see it." },
                ),
            )
        }
        // Most games first; the sort is stable, so ties keep the order the roots were given in.
        return SiblingProposals(proposals.sortedByDescending { it.games }, refused, leftOut)
    }

    /**
     * Finds the folders `<system>/<Core>/` (and `<Core>/` straight under the root) of [romStore]
     * whose name is one of [coreNames] (compared without case; the canonical spelling from
     * [coreNames] is used). Excluded folders (backups, logs, states ...) are not entered.
     */
    fun discoverSources(romStore: SaveStore, coreNames: Collection<String>): List<SiblingSource> {
        val canonical = HashMap<String, String>()
        for (name in coreNames) if (name.isNotEmpty()) canonical.putIfAbsent(name.lowercase(), name)
        val found = ArrayList<SiblingSource>()
        fun scan(dir: String) {
            for (entry in romStore.list(dir)) {
                if (!entry.isDir || SaveKinds.isExcludedDir(entry.name)) continue
                val core = canonical[entry.name.lowercase()] ?: continue
                found.add(SiblingSource(romStore, SaveStorePaths.join(dir, entry.name), core))
            }
        }
        scan("")
        for (system in romStore.list("")) {
            if (!system.isDir || SaveKinds.isExcludedDir(system.name)) continue
            if (canonical.containsKey(system.name.lowercase())) continue
            scan(system.name)
        }
        return found
    }

    /**
     * slot.'s private working copies as sources: `<Core>/` folders of [privateRoot] (a store over
     * `filesDir/Saves`) whose name is exactly one of [coreNames]. Only save file names are taken
     * from them later, so markers, `.partial` and `.before-<core>` files are never copied.
     */
    fun privateSources(privateRoot: SaveStore, coreNames: Collection<String>): List<SiblingSource> {
        val found = ArrayList<SiblingSource>()
        val dirs = try {
            privateRoot.list("").filter { it.isDir }.map { it.name }.toSet()
        } catch (e: IOException) {
            return emptyList()
        }
        for (core in coreNames.distinct()) {
            if (core.isNotEmpty() && core in dirs) found.add(SiblingSource(privateRoot, core, core, isPrivate = true))
        }
        return found
    }

    /**
     * Compares the saves found in [sources] with [dest] (the new saves folder, `<Core>/<file>`).
     * Reads files, writes nothing. Files with the same SHA-256 are SAME; a different file in [dest]
     * is a conflict that [apply] resolves by backing up first. Private sources are planned first
     * whatever their place in [sources]: a ROM folder's file identical to slot.'s own copy of the
     * same name is SAME; a different one is [SiblingAction.SLOT_COPY_WINS] (left alone) when it
     * still has what [records] says slot. last synced, else [SiblingAction.CHANGED_OUTSIDE].
     */
    fun buildPlan(
        sources: List<SiblingSource>,
        dest: SaveStore,
        index: LibraryIndex,
        records: SyncRecords = SyncRecords.NONE,
    ): SiblingPlan {
        val items = ArrayList<SiblingItem>()
        val destListing = HashMap<String, Map<String, SaveStore.Entry>>()
        val planned = HashMap<String, String>() // dest path -> sha256 of the file planned for it
        val privateSha = HashMap<String, String>() // dest path -> sha256 of slot.'s own copy
        for (source in sources.sortedBy { if (it.isPrivate) 0 else 1 }) {
            val entries = try {
                source.store.list(source.dir)
            } catch (e: IOException) {
                emptyList()
            }
            for (entry in entries) {
                if (entry.isDir) continue
                val name = SaveKinds.parseName(entry.name) ?: continue
                val key = SaveKey(source.core, name.stem, name.ext)
                if (!key.isSafe) continue
                val sourcePath = SaveStorePaths.join(source.dir, entry.name)
                val bytes = try {
                    source.store.read(sourcePath)
                } catch (e: IOException) {
                    null
                }
                val game = index.byCoreStem(source.core, name.stem)
                if (bytes == null) {
                    items.add(SiblingItem(source, entry.name, key, entry.size, entry.mtime, "", null, SiblingAction.UNREADABLE, game))
                    continue
                }
                val sha = sha256Hex(bytes)
                val destPath = SaveStorePaths.join(source.core, entry.name)
                val destEntry = destListing.getOrPut(source.core) {
                    try {
                        dest.list(source.core).filter { !it.isDir }.associateBy { it.name }
                    } catch (e: IOException) {
                        emptyMap()
                    }
                }[entry.name]
                fun item(action: SiblingAction) =
                    SiblingItem(source, entry.name, key, bytes.size.toLong(), entry.mtime, sha, destEntry?.mtime, action, game)

                if (!source.isPrivate) {
                    val own = privateSha[destPath.lowercase()]
                    if (own != null) {
                        val action = when {
                            own == sha -> SiblingAction.SAME
                            recordOf(records, game, key, entry.name) == sha -> SiblingAction.SLOT_COPY_WINS
                            else -> SiblingAction.CHANGED_OUTSIDE
                        }
                        items.add(item(action))
                        continue
                    }
                }
                if (source.isPrivate) privateSha[destPath.lowercase()] = sha
                val earlier = planned[destPath]
                if (earlier != null) {
                    items.add(item(if (earlier == sha) SiblingAction.SAME else SiblingAction.DUPLICATE_SOURCE))
                    continue
                }
                if (destEntry == null) {
                    planned[destPath] = sha
                    items.add(item(SiblingAction.COPY_NEW))
                    continue
                }
                val existing = try {
                    dest.read(destPath)
                } catch (e: IOException) {
                    null
                }
                planned[destPath] = existing?.let { sha256Hex(it) } ?: sha
                items.add(
                    when {
                        existing == null -> item(SiblingAction.UNREADABLE)
                        sha256Hex(existing) == sha -> item(SiblingAction.SAME)
                        game == null -> item(SiblingAction.CONFLICT_NO_GAME)
                        destEntry.mtime > 0 && entry.mtime > 0 && destEntry.mtime > entry.mtime ->
                            item(SiblingAction.KEEP_EXISTING_NEWER)
                        else -> item(SiblingAction.REPLACE_AFTER_BACKUP)
                    },
                )
            }
        }
        return SiblingPlan(items)
    }

    private fun recordOf(records: SyncRecords, game: LibraryGame?, key: SaveKey, fileName: String): String? = try {
        records.lastSynced(game, key, fileName)?.trim()?.lowercase()
    } catch (e: Exception) {
        null
    }

    /**
     * Carries out [plan] into [dest]. Never deletes. A file that exists in [dest] with different
     * content is replaced only after [backups] took a backup of its game ([BackupReason.IMPORT],
     * once per game) and said it is safe to go on; if the backup fails the file is left alone and
     * counted as failed.
     *
     * Call this AFTER the save folder setting points at [dest]: [BackupsApi.before] backs up the
     * game's CURRENT location, which must be the file that is about to be replaced.
     *
     * [SiblingAction.CHANGED_OUTSIDE]: copied only when [dest] has no such file (create-only;
     * slot.'s own copy, planned first, normally is there already); otherwise kept with
     * [BackupsApi.keep] under [OUTSIDE_LABEL]. The ROM folder's file is only read.
     */
    fun apply(plan: SiblingPlan, dest: SaveStore, backups: BackupsApi): SiblingReport {
        var copied = 0
        var same = 0
        var replaced = 0
        var keptNewer = 0
        var leftConflicting = 0
        var duplicates = 0
        var unreadable = 0
        var failed = 0
        var slotWins = 0
        var outsideCopied = 0
        var outsideBackedUp = 0

        // One backup per game that has a file to replace.
        val backupOk = HashMap<String, Boolean>()
        for (item in plan.items) {
            if (item.action != SiblingAction.REPLACE_AFTER_BACKUP) continue
            val game = item.game ?: continue
            if (backupOk.containsKey(game.uri)) continue
            backupOk[game.uri] = try {
                backups.before(game, BackupReason.IMPORT, "before using the saves folder next to my games").safeToContinue
            } catch (e: Exception) {
                false
            }
        }

        for (item in plan.items) {
            when (item.action) {
                SiblingAction.SAME -> same++
                SiblingAction.KEEP_EXISTING_NEWER -> keptNewer++
                SiblingAction.CONFLICT_NO_GAME -> leftConflicting++
                SiblingAction.DUPLICATE_SOURCE -> duplicates++
                SiblingAction.UNREADABLE -> unreadable++
                SiblingAction.SLOT_COPY_WINS -> slotWins++
                SiblingAction.CHANGED_OUTSIDE -> when (copyOne(item, dest, overwrite = false)) {
                    CopyResult.WRITTEN -> outsideCopied++
                    CopyResult.FAILED -> failed++
                    CopyResult.EXISTS -> {
                        val game = item.game
                        when {
                            game == null -> leftConflicting++ // no game to keep it for; it stays beside the ROMs
                            keepOutside(item, game, backups) -> outsideBackedUp++
                            else -> failed++
                        }
                    }
                }
                SiblingAction.COPY_NEW, SiblingAction.REPLACE_AFTER_BACKUP -> {
                    val replacing = item.action == SiblingAction.REPLACE_AFTER_BACKUP
                    val gameUri = item.game?.uri
                    if (replacing && (gameUri == null || backupOk[gameUri] != true)) {
                        failed++
                        continue
                    }
                    when (copyOne(item, dest, replacing)) {
                        CopyResult.WRITTEN -> if (replacing) replaced++ else copied++
                        CopyResult.EXISTS -> same++ // appeared meanwhile and createOnly kept it
                        CopyResult.FAILED -> failed++
                    }
                }
            }
        }
        return SiblingReport(
            copied, same, replaced, keptNewer, leftConflicting, duplicates, unreadable, failed, slotWins,
            outsideCopied, outsideBackedUp,
        )
    }

    /** Keeps a ROM-folder copy changed outside slot. as a backup of [game]. True when it is kept. */
    private fun keepOutside(item: SiblingItem, game: LibraryGame, backups: BackupsApi): Boolean = try {
        val bytes = item.source.store.read(item.sourcePath)
        if (bytes == null || sha256Hex(bytes) != item.sha256) false // changed since the plan
        else backups.keep(game, mapOf(item.key.ext to bytes), BackupReason.IMPORT, OUTSIDE_LABEL) is BackupOutcome.Created
    } catch (e: Exception) {
        false
    }

    private enum class CopyResult { WRITTEN, EXISTS, FAILED }

    private fun copyOne(item: SiblingItem, dest: SaveStore, overwrite: Boolean): CopyResult {
        return try {
            val bytes = item.source.store.read(item.sourcePath) ?: return CopyResult.FAILED
            if (sha256Hex(bytes) != item.sha256) return CopyResult.FAILED // changed since the plan
            val written = dest.write(item.destPath, bytes, createOnly = !overwrite)
            if (!written) return CopyResult.EXISTS
            val back = dest.read(item.destPath)
            if (back == null || sha256Hex(back) != item.sha256) return CopyResult.FAILED
            if (item.mtime > 0) dest.setMtime(item.destPath, item.mtime)
            CopyResult.WRITTEN
        } catch (e: IOException) {
            CopyResult.FAILED
        } catch (e: IllegalArgumentException) {
            CopyResult.FAILED
        }
    }
}
