package fyi.slot.konkr

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import fyi.slot.konkr.SlotLog as Log
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.Locale

/**
 * RetroArch shared saves for "Sort Saves/States Into Folders By Core Name".
 * Operates only on user-approved READ+WRITE SAF tree roots, on a worker thread.
 * No direct /storage/emulated/0 or /Android/data paths are assumed.
 *
 * Layout: <chosen saves root>/mGBA/Game Name.srm, /gpSP/ or /Gambatte/
 *         <chosen states root>/mGBA/Game Name.state.auto (or gpSP).
 *
 * Never silently overwrite an external compressed state. Before replacing
 * existing saves, retain a separate untouched copy in SlotBackup/ as rollback.
 */
internal object RetroArchStorage {
    private const val TAG = "SlotKonkr"
    private const val MAX_SAVE = 2 * 1024 * 1024
    class SaveConflict(message: String) : IllegalStateException(message)
    private const val MAX_STATE = 65 * 1024 * 1024
    /** RetroArch's per-core folder names: mGBA and gpSP for GBA, mGBA and
     *  Gambatte for GB/GBC, then the NES, SNES and Mega Drive pairs. */
    internal val CORES = Systems.CORE_FOLDERS
    /** Slot's private file prefix for a core: its libretro key (mgba, gpsp,
     *  gambatte, genesis_plus_gx...), as the native side writes it. */
    internal fun coreLower(core: String) = Systems.keyForFolder(core)

    data class Target(
        val stem: String,
        val core: String,
        val saveLocal: File,
        val rtcLocal: File,
        /** Files a core keeps beside the SRAM: Geolith's MVS NVRAM and
         *  memory card (Game.nv, Game.mcr), the Neo Geo Pocket cores' flash
         *  (Beetle NeoPop Game.flash, RACE Game.ngf), Nestopia's Disk
         *  System writes (Game.sav). */
        val extraLocals: List<File>,
        val stateDefaultLocal: File,
        val manualExportPrefix: File,
        val stateImportLocal: File,
        val stateExportLocal: File,
        val savesTree: Uri?,
        val statesTree: Uri?,
        val isGba: Boolean,
        /** [PrivateId] of the core and stem: names slot.'s own files. */
        val privateId: String,
        val shareGbaSaves: Boolean = false
    )

    /** The extensions of the files a core writes beside its SRAM. */
    internal fun extraSaveNames(core: String): List<String> = when (core) {
        "Geolith" -> listOf("nv", "mcr")
        "Beetle NeoPop" -> listOf("flash")
        "RACE" -> listOf("ngf")
        "Nestopia" -> listOf("sav")
        else -> emptyList()
    }

    /** The biggest NVRAM, memory card or flash save taken from a folder. It
     *  stays at MAX_SAVE (2 MiB) and not more: writeSaf and the folder
     *  transfers read what is already in the folder with that cap, so a
     *  bigger extra would write once and then fail to read back. */
    private const val MAX_EXTRA_SAVE = MAX_SAVE

    fun target(context: Context, rawUri: String, core: String, savesTree: Uri?, statesTree: Uri?,
               scannedFileName: String? = null,
               shareGbaSaves: Boolean = false,
               saveStem: ((String) -> String)? = null): Target {
        require(core in CORES)
        // ROM discovery (or restored shelf cache) already queried the SAF
        // display name. Reuse only that exact URI's name; older caches and
        // direct launches still query ContentResolver as a safe fallback.
        val name = scannedFileName?.takeIf { candidate ->
            candidate.substringAfterLast('.', "").lowercase(Locale.ROOT) in Systems.ROM_EXTENSIONS
        } ?: queryRomName(context, Uri.parse(rawUri))
        // The save name (save_names.rs), the same one the native side uses.
        val stem = name.substringBeforeLast('.', name)
            .trim().take(200).let { base ->
                if (base.isEmpty() || saveStem == null) base else saveStem(base)
            }
        require(stem.isNotEmpty() && stem !in setOf(".", "..") &&
            stem.none { it == '/' || it == '\\' || it.code < 32 })
        val digest = PrivateId.of(core, stem)
        val prefix = File(context.filesDir, "Saves").apply { mkdirs() }
        val coreFolder = File(prefix, core).apply { mkdirs() }
        val defaultStates = File(File(context.filesDir, "States"), core).apply { mkdirs() }
        val coreLower = coreLower(core)
        return Target(stem, core,
            File(coreFolder, "$stem.srm"),
            File(coreFolder, "$stem.rtc"),
            extraSaveNames(core).map { File(coreFolder, "$stem.$it") },
            File(defaultStates, "$stem.state.auto"),
            File(File(prefix, "ManualExports").apply { mkdirs() }, "$digest.$coreLower"),
            File(prefix, "$digest.$coreLower.retroarch-import.state.auto"),
            File(prefix, "$digest.$coreLower.retroarch-export.state.auto"),
            savesTree, statesTree,
            name.endsWith(".gba", ignoreCase = true), digest, shareGbaSaves)
    }

    /** The choice only exists on an actual mGBA<->gpSP switch with
     * Share Saves enabled and an existing auto-state for the destination
     * core. A same-core launch must never show this dialog.
     */
    internal fun shouldOfferCoreResume(
        sharing: Boolean, previousCore: String?, incomingCore: String,
        hasDestinationState: Boolean
    ): Boolean = sharing && hasDestinationState &&
        previousCore in setOf("mGBA", "gpSP") && previousCore != incomingCore &&
        incomingCore in setOf("mGBA", "gpSP")

    /** Only auto-states count; manual Polaroids do not implicitly resume. */
    fun hasCoreAutoState(context: Context, target: Target): Boolean {
        val lower = coreLower(target.core)
        val local = File(context.filesDir,
            "Saves/${target.privateId}.$lower.state")
        if ((local.isFile && local.length() > 0) ||
            (target.stateImportLocal.isFile && target.stateImportLocal.length() > 0) ||
            (target.stateDefaultLocal.isFile && target.stateDefaultLocal.length() > 0)) {
            return true
        }
        val index = File(context.filesDir,
            "Saves/${target.privateId}.$lower.state-generation.active")
        if (index.isFile) {
            val key = index.readText()
            if (key.startsWith("${target.privateId}.$lower.gen-") &&
                key.matches(Regex("[a-zA-Z0-9.-]{1,180}")) &&
                File(context.filesDir, "Saves/$key.state").isFile) return true
        }
        return target.statesTree?.let { root ->
            readNamed(context, root, target.core,
                target.stem + ".state.auto", MAX_STATE) != null
        } ?: false
    }

    /** User explicitly selected the destination core's existing auto-state.
     * Re-stage it from RetroArch, even when the normal automatic importer was
     * deferred to protect that old state while offering the choice.
     * Never delete the source or another emulator core's state.
     */
    fun importExplicitExistingState(context: Context, target: Target) {
        val bytes = if (target.statesTree != null) {
            readNamed(context, target.statesTree, target.core,
                target.stem + ".state.auto", MAX_STATE)
        } else {
            target.stateDefaultLocal.takeIf { it.isFile }?.readBytes()
        }
        if (bytes != null) {
            require(bytes.isNotEmpty() && bytes.size <= MAX_STATE) { "Existing state is invalid" }
            stageImport(context, target, RetroArchCompression.decode(bytes))
        }
    }

    /** The folder's save was changed outside slot. while slot. has its own
     *  place to resume from: the player chooses (issue #116). */
    class FolderSaveChanged : IllegalStateException("The save folder has a different save")

    enum class FolderSaveChoice { USE_FOLDER, RESUME }

    internal enum class FolderSaveAction { NONE, ASK, KEEP_SLOT_SAVE }

    /** What slot. last read from or wrote to the folder for one file, in
     *  that folder: a file that differs was changed outside slot. */
    internal fun syncPrint(files: File, core: String, name: String): File =
        File(files, "FolderSync/$core/$name.seen")

    /**
     * Written when a save from before 3.3.0 took this name (save_names/takeover.rs): slot.'s own save did not come from
     * the save folder, so another one there is asked about, unless it is the one slot. last saw. "ask": that one too,
     * it is newer. Gone after the first launch that found a save in the folder.
     */
    internal fun takenOver(files: File, core: String, stem: String): File =
        File(files, "FolderSync/$core/$stem.taken-over")

    internal fun digestOf(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }

    /** Written by Restore or Import (saves/) after they put a save in the
     *  game's save location: the next launch uses that save without asking
     *  and sets slot.'s resume point aside. One launch only. [id] is the
     *  game's [PrivateId], [core] the core's folder name (mGBA, gpSP...). */
    internal fun adoptMarker(files: File, id: String, core: String): File =
        File(files, "Saves/$id.${coreLower(core)}.adopt-folder.once")

    /** The adopt marker's first line when no .srm was in the folder (an import of extras only). */
    internal const val ADOPT_NO_SRM = "none"

    /** What the adopt marker holds. Line 1: the SHA-256 hex of the .srm Restore or Import left
     *  in the folder, or [ADOPT_NO_SRM]; the next launch adopts only while the folder still has
     *  it. Line 2 (only when there are any): `exts=nv,mcr`, the extra save files (.nv, .mcr,
     *  .flash, .ngf...) Restore or Import actually wrote; only those replace slot.'s private
     *  copies at that launch (review N2). A one-line marker (earlier builds) adopts no extras. */
    internal fun adoptMarkerContent(folderSrm: ByteArray?, extras: Collection<String> = emptyList()): ByteArray {
        val sha = folderSrm?.takeIf { it.isNotEmpty() }?.let { digestOf(it) } ?: ADOPT_NO_SRM
        val exts = extras.map { it.lowercase(Locale.ROOT) }
            .filter { it != "srm" && isMarkerExt(it) }.distinct().sorted()
        val text = if (exts.isEmpty()) sha else "$sha\n$ADOPT_EXTS_PREFIX${exts.joinToString(",")}"
        return text.toByteArray(Charsets.UTF_8)
    }

    private const val ADOPT_EXTS_PREFIX = "exts="

    private fun isMarkerExt(ext: String): Boolean =
        ext.length in 1..10 && ext.all { it in 'a'..'z' || it in '0'..'9' }

    /** The marker's lines, or null when it is missing or too big to be one. */
    private fun adoptMarkerLines(marker: ByteArray?): List<String>? =
        marker?.takeIf { it.size <= 256 }?.toString(Charsets.UTF_8)
            ?.lines()?.map { it.trim() }

    /** The extra save extensions (lower case, no dot) the marker says were written; empty for
     *  a one-line marker, a missing one or garbage. */
    internal fun adoptMarkerExtras(marker: ByteArray?): Set<String> {
        val line = adoptMarkerLines(marker)?.drop(1)?.firstOrNull { it.startsWith(ADOPT_EXTS_PREFIX) }
            ?: return emptySet()
        return line.removePrefix(ADOPT_EXTS_PREFIX).split(',')
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it != "srm" && isMarkerExt(it) }.toSet()
    }

    /** True when the marker still describes the folder's save: [folderSave] has the hash the
     *  marker recorded (line 1). A marker without a hash (an earlier test build) or a folder save
     *  that changed since (a sync, a paste, another device) does not count: the launch then goes
     *  on as if there were no marker, and the "folder save changed" question can still be asked. */
    internal fun adoptMarkerMatches(marker: ByteArray?, folderSave: ByteArray?): Boolean {
        val recorded = adoptMarkerLines(marker)?.firstOrNull() ?: return false
        val save = folderSave?.takeIf { it.isNotEmpty() }
        return when {
            recorded == ADOPT_NO_SRM -> save == null
            recorded.length == 64 && recorded.all { it in '0'..'9' || it in 'a'..'f' } ->
                save != null && digestOf(save) == recorded
            else -> false
        }
    }

    /** Reads the marker, or null when it is missing, unreadable or too big to be one. */
    private fun readAdoptMarker(marker: File): ByteArray? = try {
        if (marker.isFile && marker.length() <= 256) marker.readBytes() else null
    } catch (_: Exception) {
        null
    }

    /**
     * One file a core keeps beside the SRAM (Geolith .nv/.mcr, NeoPop .flash, RACE .ngf) at
     * launch. [folder] is the folder's copy (null or empty: none). Without a private copy the
     * folder's is brought in. With one, the private copy is the live save and stays, unless
     * [adopt] (Restore or Import just put the folder's copy there): then the private copy is
     * kept in [backups] as `<stem>.<stamp>.<ext>` and the folder's replaces it.
     * True when [local] was written.
     */
    internal fun bringInFolderExtra(local: File, folder: ByteArray?, adopt: Boolean,
                                    backups: File, stem: String, stamp: Long): Boolean {
        val incoming = folder?.takeIf { it.isNotEmpty() } ?: return false
        if (!local.isFile) {
            stage(local, incoming)
            return true
        }
        if (!adopt) return false
        val own = local.readBytes()
        if (own.contentEquals(incoming)) return false
        if (own.isNotEmpty()) {
            stage(File(backups, "$stem.$stamp.${local.name.substringAfterLast('.')}"), own)
        }
        stage(local, incoming)
        return true
    }

    /**
     * Which copy of an extra save file (.nv, .mcr, .flash, .ngf) a launch uses, by content as for the .srm.
     * [last]: the hash of what slot. last saw in this folder ([lastSynced]). [resumes]: slot. would resume its own
     * state, which has the old file's content in its memory; only looked up when it matters.
     */
    internal fun extraUse(folder: ByteArray?, own: ByteArray?, last: String?,
                          resumes: () -> Boolean): FolderCopies.StateUse = when {
        folder == null || folder.isEmpty() -> FolderCopies.StateUse.OWN
        own == null || own.isEmpty() -> FolderCopies.StateUse.FOLDER
        own.contentEquals(folder) || FolderCopies.cutOff(folder, own) -> FolderCopies.StateUse.OWN
        digestOf(folder) == last -> FolderCopies.StateUse.OWN
        // Never seen here, or both changed, or slot.'s state would cover it: the player chooses.
        last == null || digestOf(own) != last || resumes() -> FolderCopies.StateUse.ASK
        else -> FolderCopies.StateUse.FOLDER
    }

    /** One extra save file at launch: the [folder]'s bytes and what to do with them. */
    private class ExtraFile(val file: File, val folder: ByteArray?, val use: FolderCopies.StateUse) {
        val ext: String get() = file.name.substringAfterLast('.').lowercase(Locale.ROOT)
    }

    /** Under which name writeSaf keeps the folder's [old] save file (.srm or an extra one) before [new] replaces it:
     *  a dated one when it is not what slot. last saw there ([last]), so it changed while the game ran or could not be
     *  read at launch. Else null (the usual .before-slot, once), also for a copy of [new] that was cut off. */
    internal fun changedSaveBackup(name: String, old: ByteArray, new: ByteArray, last: String?): String? =
        if (!(name.endsWith(".srm") || isExtraSave(name)) || digestOf(old) == last || FolderCopies.cutOff(old, new)) null
        else "$name.folder-${folderStamp()}"

    private fun isExtraSave(name: String) =
        name.endsWith(".nv") || name.endsWith(".mcr") || name.endsWith(".flash") || name.endsWith(".ngf") || name.endsWith(".sav")

    private fun folderStamp(): String = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
        .format(java.util.Date())

    /** slot.'s resume point is older than the battery save: the next launch
     *  starts a new state generation (game.rs). For a save written straight
     *  into the private working copy (no save folder). */
    internal fun markStateStale(files: File, id: String, core: String) =
        stage(File(files, "Saves/$id.${coreLower(core)}.state-stale.once"),
            byteArrayOf(1))

    /** With the adopt marker, a folder save slot. would keep back is used. */
    internal fun adoptAction(action: FolderSaveAction, markerPresent: Boolean): FolderSaveAction =
        if (markerPresent && action == FolderSaveAction.KEEP_SLOT_SAVE) FolderSaveAction.ASK else action

    /** With the adopt marker, the question is answered "use the folder's save". */
    internal fun adoptChoice(action: FolderSaveAction, markerPresent: Boolean,
                             asked: FolderSaveChoice?): FolderSaveChoice? =
        if (markerPresent && action == FolderSaveAction.ASK) FolderSaveChoice.USE_FOLDER else asked

    /** [own]: the [FolderCopies.mark] of slot.'s private file that is now in the folder, or that the folder's replaced;
     *  null when the caller does not know it: then the time counts. */
    internal fun rememberSynced(files: File, tree: String, core: String, name: String,
                                bytes: ByteArray, own: String? = null) {
        try {
            val print = syncPrint(files, core, name)
            stage(print, FolderCopies.print(tree, digestOf(bytes), own).toByteArray())
            // Seen now, also when it says the same as before ([FolderCopies]).
            print.setLastModified(System.currentTimeMillis())
        } catch (error: Exception) {
            Log.w(TAG, "Folder sync print not kept for $core/$name", error)
        }
    }

    /** Another save took this name (Clean Up): what was seen under it says nothing about that one. */
    internal fun forgetSynced(files: File, core: String, stem: String) {
        for (kind in listOf("srm", "rtc", "state.auto") + extraSaveNames(core)) for (end in listOf("", DEFAULT_PRINT, CHOSEN_PRINT)) {
            syncPrint(files, core, "$stem.$kind$end").delete()
        }
        takenOver(files, core, stem).delete()
    }

    /**
     * Clean Up gave a coded save the name [stem]. What it copied to the save folder and to slot.'s own storage can differ (an
     * eject that did not reach the folder, a folder that only has the other save): with no print left, the next launch would
     * take the folder's. So it asks, as after a takeover, when the two are not the same.
     */
    internal fun nameTaken(files: File, core: String, stem: String) {
        forgetSynced(files, core, stem)
        if ((listOf("srm") + extraSaveNames(core)).any { File(files, "Saves/$core/$stem.$it").isFile }) {
            stage(takenOver(files, core, stem), "ask".toByteArray())
        }
    }

    /** slot. wrote an auto-state of its own for the game [id]. */
    internal fun hasOwnAutoState(files: File, id: String, core: String): Boolean =
        File(files, "Saves").list().orEmpty().any { it.startsWith("$id.${coreLower(core)}.") && it.endsWith(".retroarch-export.state.auto") }

    /** slot.'s own file is to replace [folder], what [tree] has now, at the next launch. */
    internal fun keepOwn(files: File, tree: String, core: String, name: String, folder: ByteArray) =
        rememberSynced(files, tree, core, name, folder, FolderCopies.KEPT)

    /** The print of the auto-state in slot.'s own states folder, and of the state imported for the native side. */
    private fun defaultStatePrint(files: File, target: Target) =
        syncPrint(files, target.core, target.stem + ".state.auto" + DEFAULT_PRINT)
    private const val DEFAULT_PRINT = ".slot"
    /** The print of a folder's save or auto-state that the player chose over slot.'s when choosing the folder ([applyTransfer]). */
    private const val CHOSEN_PRINT = ".chosen"
    private fun importPrintName(target: Target) = "${target.privateId}.import"

    /** Import [state] for the native side, and note which of slot.'s own states it goes before. */
    private fun stageImport(context: Context, target: Target, state: ByteArray) {
        val own = FolderCopies.mark(activeExport(context, target))
        stage(target.stateImportLocal, state)
        rememberSynced(context.filesDir, "", target.core, importPrintName(target), state, own)
    }

    internal fun lastSynced(files: File, tree: String, core: String, name: String): String? = try {
        val lines = syncPrint(files, core, name).takeIf { it.isFile }?.readLines()
        if (lines != null && lines.size >= 2 && lines[0] == tree) lines[1].trim() else null
    } catch (_: Exception) {
        null
    }

    /** The folder (tree URI) where slot. last saw this file, or null. */
    internal fun lastTree(files: File, core: String, name: String): String? = try {
        syncPrint(files, core, name).takeIf { it.isFile }?.readLines()?.takeIf { it.size >= 2 }?.first()?.ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    /** [lastSynced], whichever folder that was in. */
    private fun lastSyncedAnywhere(files: File, core: String, name: String): String? = try {
        syncPrint(files, core, name).takeIf { it.isFile }?.readLines()?.getOrNull(1)?.trim()
    } catch (_: Exception) {
        null
    }

    /** The folder's auto-state will not be resumed at this launch anyway (the same guards as at the end of the import). */
    private fun stateSetAside(context: Context, target: Target): Boolean {
        val key = File(context.filesDir, "Saves/${target.privateId}.${coreLower(target.core)}").path
        return File("$key.skip-resume.once").isFile || File("$key.state-stale.once").isFile ||
            (File("$key.state-export-protected").isFile && !retroArchAutoIsNewer(context, target))
    }

    /** Did the folder's .state.auto change outside slot.? Without a print
     *  (before 2.4.2), slot.'s own export says whether it is slot.'s. */
    internal fun stateChangedOutside(folderState: ByteArray?, last: String?,
                                     matchesSlotExport: Boolean?): Boolean = when {
        folderState == null -> false
        last != null -> digestOf(folderState) != last
        else -> matchesSlotExport != true
    }

    /** Issue #116: a save put in the folder (pasted, or played in RetroArch
     *  without its auto-state) while slot. would resume its own state.
     *  NONE: as before. ASK: the player chooses. KEEP_SLOT_SAVE: the folder
     *  still has what slot. last synced, so slot.'s own save is the newer one
     *  (an export that failed, after a Link trade for example).
     *  [uncopied]: [own] was written after slot. last saw the folder's and
     *  never reached it ([FolderCopies]): never replaced without asking.
     *  [elsewhere]: slot. last saw this save in another folder, so it cannot
     *  tell which of two different ones is the newer: asked, state or not. */
    internal fun folderSaveAction(
        folder: ByteArray?, own: ByteArray?, last: String?, resumable: Boolean,
        stateOutside: Boolean, shared: Boolean = false, journal: ByteArray? = null,
        uncopied: Boolean = false, elsewhere: Boolean = false
    ): FolderSaveAction {
        if (folder == null) return FolderSaveAction.NONE
        if (last != null) {
            if (digestOf(folder) == last) {
                // Share Core Saves mirrors leave a core's private copy behind
                // on purpose: never prefer it there, unless it is this core's
                // own newer save.
                return if ((!shared || uncopied) && own != null && !own.contentEquals(folder))
                    FolderSaveAction.KEEP_SLOT_SAVE else FolderSaveAction.NONE
            }
            if (uncopied && own != null && !own.contentEquals(folder)) return FolderSaveAction.ASK
        } else if (own != null && (own.contentEquals(folder) || (shared && sameGbaRam(own, folder)))) {
            return FolderSaveAction.NONE
        } else if (shared && journal != null && sameGbaRam(folder, journal)) {
            return FolderSaveAction.NONE
        } else if (elsewhere && own != null) {
            return FolderSaveAction.ASK
        }
        return if (resumable && !stateOutside) FolderSaveAction.ASK else FolderSaveAction.NONE
    }

    /** A state slot. would resume at this launch. */
    private fun hasResumePoint(context: Context, target: Target, folderState: () -> ByteArray?): Boolean {
        val saves = File(context.filesDir, "Saves")
        val lower = coreLower(target.core)
        val id = target.privateId
        if (File(saves, "$id.$lower.skip-resume.once").isFile ||
            File(saves, "$id.$lower.state-stale.once").isFile) return false
        if (target.statesTree == null && target.stateDefaultLocal.isFile) return true
        val generation = File(saves, "$id.$lower.state-generation.active")
            .takeIf(File::isFile)?.readText()?.trim()
            ?.takeIf { it.startsWith("$id.$lower.gen-") && it.matches(Regex("[a-zA-Z0-9.-]{1,180}")) }
        return File(saves, "$id.$lower.state").isFile ||
            (generation != null && File(saves, "$generation.state").isFile) ||
            (target.core == "mGBA" && File(saves, "$id.state").isFile) ||
            folderState() != null
    }

    /** The save files of a game: the .srm and what its core writes beside it, not the clock. */
    private fun saveFiles(target: Target): List<File> = listOf(target.saveLocal) + target.extraLocals

    /**
     * [FolderCopies.ownNewer] for one save file of slot.'s own; the folder [tree] itself is not looked at. Never for a
     * save that took its name from before 3.3.0 ([takenOver]): it was not played on, and the next launch looks at both.
     */
    internal fun ownNewer(files: File, tree: String, core: String, name: String): Boolean =
        !takenOver(files, core, name.substringBeforeLast('.')).isFile &&
            FolderCopies.ownNewer(File(files, "Saves/$core/$name"), syncPrint(files, core, name), tree)

    /**
     * Before the cloud is looked at for a launch: a save of slot.'s own that never reached the save folder (a crash or an
     * empty battery in the middle of a game, a copy that failed) goes there now, with its clock. [importBeforeLaunch]
     * would do the same a moment later; but the cloud sync takes the folder's for this device's save, and could not see
     * that both sides have something new. Only while the folder still has what slot. last saw there.
     *
     * [before] runs once, just before the first file is written, so that what it notes is there even when slot. ends or a
     * copy fails half way. It gets the files the player chose to keep over the folder's ("Resume where you left off", Clean
     * Up; [FolderCopies.KEPT]) with the folder's content that is about to go: slot.'s were not made from that.
     *
     * True: every save file is in the folder now. A copy that fails throws nothing: it is tried again at the next launch or
     * eject. The clock alone does not count.
     */
    fun copyOwnBack(context: Context, target: Target, before: (List<fyi.slot.konkr.saves.StartedFile>) -> Unit = {}): Boolean {
        val root = target.savesTree ?: return false
        val files = context.filesDir
        val tree = root.toString()
        if ((target.isGba && target.shareGbaSaves) || adoptMarker(files, target.privateId, target.core).isFile) return false
        val newer = saveFiles(target).filter { ownNewer(files, tree, target.core, it.name) }
        if (newer.isEmpty()) return false
        /** What the folder has, when that is still what slot. last saw there. */
        fun unchanged(file: File, limit: Int): ByteArray? = readNamed(context, root, target.core, file.name, limit)
            ?.takeIf { digestOf(it) == lastSynced(files, tree, target.core, file.name) }
        val there = newer.map { unchanged(it, MAX_SAVE) ?: return false }
        val clock = target.rtcLocal.takeIf {
            try {
                it.length() in 1L..4096L && ownNewer(files, tree, target.core, it.name) && unchanged(it, 4096) != null
            } catch (error: Exception) {
                Log.w(TAG, "The clock in the folder can't be read: ${target.core}/${it.name}", error)
                false
            }
        }
        before(newer.zip(there).filter { (file, _) -> FolderCopies.kept(syncPrint(files, target.core, file.name)) }.map { (file, folder) ->
            fyi.slot.konkr.saves.StartedFile(file.name.substringAfterLast('.').lowercase(Locale.ROOT), null, folder, file.readBytes())
        })
        var all = true
        for (file in newer + listOfNotNull(clock)) {
            try {
                val own = FolderCopies.mark(file)
                writeSaf(context, root, target.core, file.name, file.readBytes(), isState = false, own = own)
                Log.i(TAG, "slot.'s newer save had not reached the folder; copied now: ${target.core}/${file.name}")
            } catch (error: Exception) {
                Log.w(TAG, "slot.'s newer ${target.core}/${file.name} not copied to the folder yet", error)
                if (file != clock) all = false
            }
        }
        return all
    }

    /**
     * Brings the folder's save and auto-state in for a launch, or leaves slot.'s own. Returns what the game's save files
     * are taken from; empty without a save folder.
     *
     * [keeping] runs just before a save that was kept over the folder's ([FolderCopies.KEPT]) is sent there: after that
     * nothing here says that it was not made from the folder's, and the launch can still end or be cancelled.
     */
    fun importBeforeLaunch(context: Context, target: Target, folderChoice: FolderSaveChoice? = null,
                           keeping: (List<fyi.slot.konkr.saves.StartedFile>) -> Unit = {}): List<fyi.slot.konkr.saves.StartedFile> {
        val started = SystemClock.elapsedRealtime()
        // Not for a file that was kept over the folder's at an earlier launch: the print then names the folder's, and
        // slot.'s own was not made from that one (R1).
        val seenBefore = saveFiles(target).associate {
            it.name to if (FolderCopies.kept(syncPrint(context.filesDir, target.core, it.name))) null
                else lastSyncedAnywhere(context.filesDir, target.core, it.name)
        }
        val files = context.filesDir
        val coreLower = coreLower(target.core)
        val guardRoot = File(files, "Saves")
        val saveName = target.stem + ".srm"
        val stateName = target.stem + ".state.auto"
        val saveTree = target.savesTree?.toString()
        val stateTree = target.statesTree?.toString()
        // The folder's auto-state, read at most once and only when needed:
        // to decide the save below, and to import it at the end. Never when
        // slot. sets it aside anyway.
        val stateRead = lazy {
            // An empty file is a copy that was cut off, never a state.
            target.statesTree?.let { root -> readNamed(context, root, target.core, stateName, MAX_STATE) }
                ?.takeIf { it.isNotEmpty() }
        }
        // The folder's auto-state unpacked, or null when it is none that could resume.
        val folderState = lazy { stateRead.value?.let(::wholeState) }
        val statePrint = stateTree?.let { lastSynced(files, it, target.core, stateName) }
        // Cloud Saves (3.0.18): a resume state slot. took from the cloud leaves a one-shot
        // marker naming that state and the save it was taken with. PAIRED: the save in use is
        // that save, so the state resumes even though the save was just restored; UNPAIRED: the
        // save in use is another one, so the state is set aside and the game boots from its save.
        val cloudMarker = File(guardRoot, "${target.privateId}.$coreLower.cloud-state.once")
        val cloudMarkerBytes = if (cloudMarker.isFile) try { cloudMarker.readBytes() } catch (_: Exception) { null } else null
        fun dropCloudMarker() {
            if (cloudMarker.isFile && !cloudMarker.delete()) Log.w(TAG, "Cloud state marker not cleared")
        }
        val stateOutside = lazy {
            val folderState = stateRead.value
            stateChangedOutside(folderState, statePrint,
                matchesSlotExport = if (folderState == null || statePrint != null) null else try {
                    activeExport(context, target).takeIf(File::isFile)?.readBytes()
                        ?.contentEquals(RetroArchCompression.decode(folderState))
                } catch (_: Exception) {
                    false
                })
        }
        // The original implementation enumerated the entire save/state
        // directory SIX times per game launch. Large ROM collections with
        // Syncthing conflict files make SAF queries very expensive.
        // For Android's own ExternalStorageProvider, document IDs are
        // hierarchical. Use the user-granted tree to open the exact document
        // directly, without listing its siblings. Other providers retain the
        // existing safe directory-enumeration fallback.
        val shared = target.isGba && target.shareGbaSaves
        val takenOverNote = takenOver(files, target.core, target.stem)
        val takenOver = saveTree != null && takenOverNote.isFile
        val askTakenOver = takenOver && takenOverNote.readText() == "ask"
        fun lastSave(tree: String, name: String) = if (askTakenOver) null else lastSynced(files, tree, target.core, name)
        // slot.'s older copy in the folder is replaced by the save that took the name: kept beside it.
        fun besideIt(name: String) = if (takenOver) "$name.folder-${folderStamp()}" else null
        val ownMark = FolderCopies.mark(target.saveLocal)
        val ownPrivate = target.saveLocal.takeIf { it.isFile }?.readBytes()
        // Restore or Import put this save there: use it, without asking, but only while the
        // folder still holds the save they wrote (its hash is in the marker).
        val adoptFile = adoptMarker(files, target.privateId, target.core)
        val adoptBytes = if (adoptFile.isFile) readAdoptMarker(adoptFile) else null
        val folderSave = target.savesTree?.let { root ->
            val there = readNamed(context, root, target.core, saveName, MAX_SAVE)
            // A copy that was cut off is no save: slot.'s own has all of it, and goes back there. Not one that Restore
            // or a download put there whole: it can be shorter than slot.'s.
            val cutOff = there != null && !adoptMarkerMatches(adoptBytes, there) && digestOf(there) != lastSynced(files, saveTree!!, target.core, saveName) &&
                FolderCopies.cutOff(there, ownPrivate, if (shared) otherPrivate(context, target)
                    .takeIf { it.isFile }?.readBytes() else null)
            if (cutOff && ownPrivate != null && FolderCopies.cutOff(there!!, ownPrivate)) {
                Log.w(TAG, "The folder has only a part of slot.'s save (${there.size} bytes); copied again: $saveName")
                try {
                    writeSaf(context, root, target.core, saveName, ownPrivate, isState = false,
                        backup = false, own = ownMark)
                } catch (error: Exception) {
                    Log.w(TAG, "slot.'s save not sent back to the folder yet", error)
                }
            }
            there?.takeUnless { cutOff }
        }
        val adopt = adoptFile.isFile && run {
            val matches = adoptMarkerMatches(adoptBytes, folderSave)
            if (!matches) {
                Log.w(TAG, "Adopt marker for ${target.core}/${target.stem} no longer matches the folder save; ignored")
                if (!adoptFile.delete() && adoptFile.exists()) {
                    Log.w(TAG, "Adopt marker not cleared: ${adoptFile.name}")
                }
            }
            matches
        }
        // The marker's save is the StatePairing hash of ALL the game's save files: the SRAM in
        // use, plus (Geolith, Beetle NeoPop, RACE) the extra files this launch will use, which are
        // the private copies unless there is none yet or the folder's is used
        // (the same rule as the bring-in below). A file that cannot be read: UNREADABLE, never PAIRED.
        var folderExtras = if (adopt) adoptMarkerExtras(adoptBytes) else emptySet()
        fun cloudState(usedSave: ByteArray?): fyi.slot.konkr.saves.cloud.StateMarker.Verdict {
            if (cloudMarkerBytes == null) return fyi.slot.konkr.saves.cloud.StateMarker.Verdict.NONE
            val state = try {
                if (target.statesTree != null) stateRead.value
                else target.stateDefaultLocal.takeIf { it.isFile }?.readBytes()
            } catch (_: Exception) { null }
            val pairing = try {
                val files = HashMap<String, ByteArray?>()
                files[fyi.slot.konkr.saves.SaveKinds.PRIMARY_EXT] = usedSave
                for (file in target.extraLocals) {
                    val ext = file.name.substringAfterLast('.').lowercase(Locale.ROOT)
                    val usePrivate = file.isFile && ext !in folderExtras
                    files[ext] = if (usePrivate) file.readBytes() else target.savesTree?.let { root ->
                        readNamed(context, root, target.core, file.name, MAX_EXTRA_SAVE)
                    } ?: file.takeIf { it.isFile }?.readBytes()
                }
                fyi.slot.konkr.saves.cloud.StatePairing.combine(target.core, files)
            } catch (error: Exception) {
                Log.w(TAG, "Save files not readable for the cloud state check", error)
                fyi.slot.konkr.saves.cloud.StatePairing.UNREADABLE
            }
            return fyi.slot.konkr.saves.cloud.StateMarker.verdict(cloudMarkerBytes,
                state?.let { digestOf(it) }, pairing)
        }
        // slot.'s own auto-state that never reached the folder ([FolderCopies]).
        val ownExport = activeExport(context, target)
        val ownStateMark = FolderCopies.mark(ownExport)
        // slot.'s own states folder: its print counts while the file is the one it was written for. After a cloud
        // state was put there the times decide, as before.
        val stateSeen = if (stateTree == null) defaultStatePrint(files, target).takeIf {
                val last = lastSynced(files, "", target.core, stateName + DEFAULT_PRINT)
                last != null && target.stateDefaultLocal.isFile && digestOf(target.stateDefaultLocal.readBytes()) == last
            } ?: target.stateDefaultLocal
            else syncPrint(files, target.core, stateName).takeIf { statePrint != null }
        var stateUse = FolderCopies.StateUse.FOLDER
        if (stateSeen != null && FolderCopies.writtenSince(ownExport, stateSeen)) {
            val there = if (stateTree != null) stateRead.value
                else target.stateDefaultLocal.takeIf { it.isFile }?.readBytes()
            if (there != null) {
                val whole = if (stateTree != null) folderState.value else wholeState(there)
                stateUse = FolderCopies.stateUse(
                    same = whole != null && ownExport.readBytes().contentEquals(whole),
                    unchanged = stateTree == null || digestOf(there) == statePrint,
                    readable = whole != null)
            }
        } else if (stateTree != null && statePrint == null && ownExport.isFile && !stateSetAside(context, target)) {
            // A folder slot. never saw this state in: first use, or another folder was chosen. Its state can be an old one.
            val there = stateRead.value
            if (there != null) {
                val whole = folderState.value
                val digest = digestOf(there)
                val before = syncPrint(files, target.core, stateName) // of the folder before this one, if any
                val default = defaultStatePrint(files, target)
                val prints = listOf(before, default).filter { it.isFile }
                val ownCopy = target.stateDefaultLocal
                stateUse = FolderCopies.unseenStateUse(
                    same = whole != null && ownExport.readBytes().contentEquals(whole),
                    putThere = adopt || lastSynced(files, stateTree, target.core, stateName + CHOSEN_PRINT) == digest ||
                        fyi.slot.konkr.saves.cloud.StateMarker.verdict(cloudMarkerBytes, digest, null) !=
                            fyi.slot.konkr.saves.cloud.StateMarker.Verdict.NONE,
                    neverCopied = prints.isNotEmpty() && prints.all { FolderCopies.writtenSince(ownExport, it) },
                    ownSince = when {
                        lastSyncedAnywhere(files, target.core, stateName) == digest -> FolderCopies.writtenSince(ownExport, before)
                        // Copied there from slot.'s own states folder when the folder was chosen (applyTransfer).
                        ownCopy.isFile && ownCopy.readBytes().contentEquals(there) -> FolderCopies.writtenSince(ownExport,
                            if (lastSynced(files, "", target.core, stateName + DEFAULT_PRINT) == digest) default else ownCopy)
                        else -> null
                    },
                    readable = whole != null)
            }
        }
        val asked = stateUse == FolderCopies.StateUse.ASK
        var saveUncopied = false
        // Last seen in another folder, and not one the player just took over the other when choosing this folder.
        // Or slot.'s own took this name just now.
        val elsewhere = saveTree != null && folderSave != null &&
            lastSave(saveTree, saveName) == null &&
            (takenOver || lastSyncedAnywhere(files, target.core, saveName) != null) &&
            lastSynced(files, saveTree, target.core, saveName + CHOSEN_PRINT) != digestOf(folderSave)
        val found = if (saveTree == null) FolderSaveAction.NONE else {
            val savePrint = lastSave(saveTree, saveName)
            val journal = if (shared && !takenOver) sharedFiles(context, target).first.takeIf { it.isFile }?.readBytes()
                else null
            saveUncopied = if (takenOver) ownPrivate != null && folderSave != null && !ownPrivate.contentEquals(folderSave) else
                savePrint != null && ownPrivate != null && digestOf(ownPrivate) != savePrint &&
                FolderCopies.writtenSince(target.saveLocal, syncPrint(files, target.core, saveName)) &&
                (!shared || FolderCopies.kept(syncPrint(files, target.core, saveName)) || (journal != null && !sameGbaRam(ownPrivate, journal)))
            // Whether the folder's save changed outside slot. needs no state:
            // the state is read only when it did.
            val changed = folderSaveAction(folderSave, ownPrivate, savePrint,
                resumable = true, stateOutside = false, shared = shared, journal = journal,
                uncopied = saveUncopied, elsewhere = elsewhere)
            if (changed != FolderSaveAction.ASK) changed else folderSaveAction(
                folderSave, ownPrivate, savePrint,
                asked || hasResumePoint(context, target) { stateRead.value },
                stateOutside = !adopt && FolderCopies.bringsItsSave(stateUse) {
                    stateOutside.value && folderState.value != null
                },
                shared = shared, journal = journal, uncopied = saveUncopied, elsewhere = elsewhere)
        }
        // The files beside the save (.nv, .mcr, .flash, .ngf): changed outside slot. too?
        val extras = target.savesTree?.let { root ->
            target.extraLocals.map { file ->
                try {
                    val folder = readNamed(context, root, target.core, file.name, MAX_EXTRA_SAVE)
                    val ext = file.name.substringAfterLast('.').lowercase(Locale.ROOT)
                    ExtraFile(file, folder, if (ext in folderExtras && !(takenOver && file.isFile)) {
                        // Restore or a download put it there: used unasked, but as for the .srm not over progress that
                        // is nowhere but here (slot.'s own file or state that never reached the folder).
                        val own = file.takeIf { it.isFile }?.readBytes()?.takeIf { it.isNotEmpty() }
                        val last = lastSynced(files, root.toString(), target.core, file.name)
                        val uncopied = own != null && folder != null && !own.contentEquals(folder) &&
                            (stateUse != FolderCopies.StateUse.FOLDER || (last != null && digestOf(own) != last &&
                                FolderCopies.writtenSince(file, syncPrint(files, target.core, file.name))))
                        if (uncopied) FolderCopies.StateUse.ASK else FolderCopies.StateUse.FOLDER
                    } else extraUse(
                        folder, file.takeIf { it.isFile }?.readBytes(),
                        lastSave(root.toString(), file.name)) {
                            (asked || hasResumePoint(context, target) { stateRead.value }) &&
                                !FolderCopies.bringsItsSave(stateUse) { stateOutside.value && folderState.value != null }
                        })
                } catch (error: Exception) {
                    // Whatever is there is kept under another name when the game ends (writeSaf).
                    Log.w(TAG, "${file.name} not brought in from the folder", error)
                    ExtraFile(file, null, FolderCopies.StateUse.OWN)
                }
            }
        }.orEmpty()
        val extrasAsk = extras.any { it.use == FolderCopies.StateUse.ASK }
        if (extrasAsk && folderChoice == null) throw FolderSaveChanged()
        fun startsFrom(): List<fyi.slot.konkr.saves.StartedFile> = if (saveTree == null) emptyList() else saveFiles(target).map { file ->
            fyi.slot.konkr.saves.StartedFile(file.name.substringAfterLast('.').lowercase(Locale.ROOT), seenBefore[file.name],
                if (file == target.saveLocal) folderSave else extras.firstOrNull { it.file == file }?.folder,
                file.takeIf { it.isFile }?.readBytes()?.takeIf { it.isNotEmpty() })
        }
        val action = adoptAction(found, adopt)
        // A restored or downloaded save is used without asking, but not over
        // progress that is nowhere but here.
        val choice = adoptChoice(action, adopt && !saveUncopied &&
            stateUse == FolderCopies.StateUse.FOLDER, folderChoice)
        if (stateUse == FolderCopies.StateUse.ASK && action != FolderSaveAction.ASK && folderChoice == null) {
            throw FolderSaveChanged()
        }
        if (stateUse != FolderCopies.StateUse.FOLDER) {
            when (if (action == FolderSaveAction.ASK) choice else folderChoice) {
                FolderSaveChoice.USE_FOLDER -> {
                    stage(File(guardRoot, "RetroArchBackups/${target.privateId}.$coreLower." +
                        "${System.currentTimeMillis()}.slot.state.auto"), ownExport.readBytes())
                    stateUse = FolderCopies.StateUse.FOLDER
                }
                FolderSaveChoice.RESUME -> if (stateUse == FolderCopies.StateUse.ASK) {
                    backUpAutoState(context, target)
                    // Seen, so it is not asked about again; slot.'s own stays the newer one.
                    stateRead.value?.let { seen ->
                        rememberSynced(files, stateTree!!, target.core, stateName, seen, FolderCopies.KEPT)
                    }
                    stateUse = FolderCopies.StateUse.OWN
                }
                null -> {}
            }
        }
        var keepSlotSave = false
        // One answer counts for all the game's files.
        folderExtras = extras.filter {
            when (it.use) {
                FolderCopies.StateUse.FOLDER -> folderChoice != FolderSaveChoice.RESUME || !it.file.isFile
                FolderCopies.StateUse.ASK -> folderChoice == FolderSaveChoice.USE_FOLDER
                FolderCopies.StateUse.OWN -> false
            }
        }.map { it.ext }.toSet()
        when (action) {
            FolderSaveAction.ASK -> when (choice) {
                null -> throw FolderSaveChanged()
                FolderSaveChoice.USE_FOLDER -> {
                    // slot.'s place to resume from is kept, not resumed: a new
                    // state generation starts from the folder's save, and its
                    // older states stay where they are (game.rs).
                    ownPrivate?.let {
                        val stamp = System.currentTimeMillis()
                        stage(File(guardRoot, "FolderBackups/${target.core}/${target.stem}.$stamp.srm"), it)
                    }
                    if ((saveUncopied || asked || elsewhere) && !adopt && stateOutside.value && folderState.value != null) {
                        Log.i(TAG, "Folder save and its own auto-state chosen for ${target.core}/${target.stem}")
                    } else if (cloudState(folderSave) == fyi.slot.konkr.saves.cloud.StateMarker.Verdict.PAIRED) {
                        Log.i(TAG, "Cloud save and the cloud state taken with it: resuming that state " +
                            "for ${target.core}/${target.stem}")
                    } else {
                        stage(File(guardRoot, "${target.privateId}.$coreLower.state-stale.once"),
                            byteArrayOf(1))
                        Log.i(TAG, "Folder save chosen for ${target.core}/${target.stem}; slot.'s resume point set aside")
                    }
                }
                FolderSaveChoice.RESUME -> {
                    // The folder's save stays beside slot.'s, under a dated name.
                    val stamp = folderStamp()
                    writeSaf(context, target.savesTree!!, target.core, "$saveName.folder-$stamp",
                        folderSave!!, isState = false, createOnly = true, backup = false)
                    rememberSynced(files, saveTree!!, target.core, saveName, folderSave, FolderCopies.KEPT)
                    keepSlotSave = true
                    Log.i(TAG, "Resuming slot.'s ${target.core}/${target.stem}; folder save kept as .folder-$stamp")
                }
            }
            FolderSaveAction.KEEP_SLOT_SAVE -> {
                keepSlotSave = true
                Log.i(TAG, "Folder unchanged since slot.'s last sync; its newer save goes back to it: " +
                    "${target.core}/${target.stem}")
                if (FolderCopies.kept(syncPrint(files, target.core, saveName))) {
                    keeping(listOf(fyi.slot.konkr.saves.StartedFile("srm", null, folderSave, ownPrivate)))
                }
                try {
                    writeSaf(context, target.savesTree!!, target.core, saveName, ownPrivate!!,
                        isState = false, backupAs = besideIt(saveName), own = ownMark)
                } catch (error: Exception) {
                    Log.w(TAG, "slot.'s save not sent back to the folder yet", error)
                }
            }
            // Played on outside slot. after its last copy, save and state: the folder's are used, slot.'s save is kept.
            FolderSaveAction.NONE -> if (!adopt && saveTree != null && folderSave != null && ownPrivate != null &&
                digestOf(folderSave) != lastSynced(files, saveTree, target.core, saveName) &&
                !folderSave.contentEquals(ownPrivate) && !(shared && sameGbaRam(folderSave, ownPrivate))) {
                stage(File(guardRoot, "FolderBackups/${target.core}/${target.stem}.${System.currentTimeMillis()}.srm"), ownPrivate)
            }
        }
        if (extrasAsk && folderChoice == FolderSaveChoice.USE_FOLDER &&
            !(!adopt && stateOutside.value && folderState.value != null) &&
            cloudState(if (keepSlotSave || folderSave == null) ownPrivate else folderSave) !=
                fyi.slot.konkr.saves.cloud.StateMarker.Verdict.PAIRED) {
            // As for the .srm: slot.'s state has the replaced file in its memory.
            markStateStale(files, target.privateId, target.core)
            Log.i(TAG, "Folder save files chosen for ${target.core}/${target.stem}; slot.'s resume point set aside")
        } else if (adopt && !extrasAsk && extras.any { extra ->
                extra.ext in folderExtras && extra.folder?.isNotEmpty() == true && extra.file.isFile &&
                    !extra.file.readBytes().contentEquals(extra.folder)
            } && hasResumePoint(context, target) { stateRead.value } &&
            cloudState(if (keepSlotSave || folderSave == null) ownPrivate else folderSave) !=
                fyi.slot.konkr.saves.cloud.StateMarker.Verdict.PAIRED) {
            // Also when nothing was asked: a Neo Geo or Neo Geo Pocket game has no .srm that would say so.
            markStateStale(files, target.privateId, target.core)
            Log.i(TAG, "Restored save files used for ${target.core}/${target.stem}; slot.'s resume point set aside")
        }
        if (shared) {
            importSharedGba(context, target, ownFolder = if (keepSlotSave) null else folderSave,
                adopt = adopt && !keepSlotSave)
        } else if (!keepSlotSave) {
            folderSave?.let { stage(target.saveLocal, it) }
        }
        if (folderSave != null && saveTree != null && action != FolderSaveAction.KEEP_SLOT_SAVE) {
            // After "Resume where you left off" slot.'s own is still to be copied; otherwise it is the folder's now.
            rememberSynced(files, saveTree, target.core, saveName, folderSave,
                if (keepSlotSave) FolderCopies.KEPT else FolderCopies.mark(target.saveLocal))
        }
        if (adopt) {
            // No save folder: the restored save is the private copy itself.
            if (saveTree == null && ownPrivate != null &&
                hasResumePoint(context, target) { stateRead.value } &&
                cloudState(ownPrivate) != fyi.slot.konkr.saves.cloud.StateMarker.Verdict.PAIRED) {
                markStateStale(files, target.privateId, target.core)
            }
            if (!adoptFile.delete() && adoptFile.exists()) {
                Log.w(TAG, "Adopt marker not cleared: ${adoptFile.name}")
            }
            Log.i(TAG, "Restored/imported save adopted: ${target.core}/${target.stem} (action $action)")
        }
        // A cloud state whose save is not the one this launch uses must not resume: its
        // memory would roll the save back.
        val cloudVerdict = cloudState(if (keepSlotSave || folderSave == null) ownPrivate else folderSave)
        if (stateUse != FolderCopies.StateUse.OWN &&
            cloudVerdict == fyi.slot.konkr.saves.cloud.StateMarker.Verdict.UNPAIRED) {
            markStateStale(files, target.privateId, target.core)
            Log.i(TAG, "Cloud state set aside: the save in use is not the one it was taken with")
        }
        target.savesTree?.let { root ->
            val name = target.stem + ".rtc"
            readNamed(context, root, target.core, name, 4096)?.let { bytes ->
                val mark = FolderCopies.mark(target.rtcLocal)
                val ownClock = target.rtcLocal.takeIf { it.isFile }?.readBytes()
                // slot.'s own never reached the folder, by the same test as for the save.
                val last = lastSynced(files, root.toString(), target.core, name)
                val uncopied = last != null && ownClock != null && !ownClock.contentEquals(bytes) &&
                    FolderCopies.writtenSince(target.rtcLocal, syncPrint(files, target.core, name))
                val ownSave = keepSlotSave || folderSave == null ||
                    (!adopt && target.saveLocal.takeIf { it.isFile }?.readBytes().let { it != null && it.contentEquals(ownPrivate) })
                when {
                    // An empty file, or the beginning of slot.'s own, is a copy that was cut off.
                    FolderCopies.cutOff(bytes, ownClock) -> {}
                    uncopied && ownSave && digestOf(bytes) == last -> try {
                        Log.i(TAG, "slot.'s own clock is newer than the folder's; copied again: ${target.core}/$name")
                        writeSaf(context, root, target.core, name, ownClock!!, isState = false, backupAs = besideIt(name), own = mark)
                    } catch (error: Exception) {
                        Log.w(TAG, "slot.'s clock not sent back to the folder yet", error)
                    }
                    // The clock goes with the save in use.
                    keepSlotSave && ownClock != null -> {}
                    else -> {
                        if (ownClock != null && (uncopied || (takenOver && !ownClock.contentEquals(bytes)))) {
                            stage(File(guardRoot, "FolderBackups/${target.core}/${target.stem}.${System.currentTimeMillis()}.rtc"), ownClock)
                        }
                        stage(target.rtcLocal, bytes)
                        rememberSynced(files, root.toString(), target.core, name, bytes, FolderCopies.mark(target.rtcLocal))
                    }
                }
            }
        }
        // The extra save files: the folder's when this device has none, when Restore or Import just put it there,
        // when only that one changed, or when the player chose it. slot.'s own goes to FolderBackups first. Otherwise
        // slot.'s own stays, and a folder's that changed is kept beside it under a dated name, as for the .srm.
        target.savesTree?.let { root ->
            val now = System.currentTimeMillis()
            val backups = File(guardRoot, "FolderBackups/${target.core}")
            for (extra in extras) {
                val folder = extra.folder?.takeIf { it.isNotEmpty() } ?: continue
                val name = extra.file.name
                if (extra.ext in folderExtras) {
                    if (bringInFolderExtra(extra.file, folder, true, backups, target.stem, now)) {
                        Log.i(TAG, "$name brought in from the folder")
                    }
                } else {
                    val own = extra.file.readBytes()
                    if (!own.contentEquals(folder)) {
                        // Not copied there yet, or only a part of it: the next eject writes it.
                        if (extra.use == FolderCopies.StateUse.OWN) {
                            besideIt(name)?.let { writeSaf(context, root, target.core, it, folder, isState = false, createOnly = true, backup = false) }
                            continue
                        }
                        writeSaf(context, root, target.core, "$name.folder-${folderStamp()}", folder,
                            isState = false, createOnly = true, backup = false)
                        // A state from the folder may still resume, and its memory then replaces this file.
                        stage(File(backups, "${target.stem}.$now.${extra.ext}"), own)
                        Log.i(TAG, "slot.'s $name kept; the folder's kept as .folder-<date>")
                    }
                }
                // As for the .srm: one that was kept over the folder's is still to be copied, and was not made from it.
                rememberSynced(files, root.toString(), target.core, name, folder,
                    if (extra.file.readBytes().contentEquals(folder)) FolderCopies.mark(extra.file) else FolderCopies.KEPT)
            }
        }
        // Every question about them was answered.
        if (takenOver && (folderSave != null || extras.any { it.folder?.isNotEmpty() == true })) takenOverNote.delete()
        // RetroArch's manual slots, whatever happens to its auto-state.
        val manualAt = SystemClock.elapsedRealtime()
        try {
            importManualStates(context, target)
        } catch (error: Exception) {
            Log.w(TAG, "RetroArch manual states not brought into the Polaroids", error)
        }
        Log.i(TAG, "RetroArch manual states: ${SystemClock.elapsedRealtime() - manualAt}ms " +
            "(saves/RTC ${manualAt - started}ms)")
        if (stateUse == FolderCopies.StateUse.OWN) {
            // The native side prefers an import over slot.'s own state: there is none.
            check(!target.stateImportLocal.exists() || target.stateImportLocal.delete()) {
                "Cannot set the older folder state aside"
            }
            dropCloudMarker()
            Log.i(TAG, "slot.'s own auto-state is newer than the folder's: resuming it, ${target.core}/${target.stem}")
            return startsFrom()
        }
        // When Share Saves chooses cartridge SRAM over an older same-core
        // Save State, preserve the original imported RetroArch state byte for
        // byte. Rust will resume/write only a fresh generation and the export
        // guard will keep the original external auto-state unchanged.
        // Do not even restage an existing private import during this launch.
        val skipped = File(guardRoot,
            "${target.privateId}.$coreLower.skip-resume.once").isFile ||
            // Saved in-game, then ejected without a state: the auto-state is older.
            File(guardRoot, "${target.privateId}.$coreLower.state-stale.once").isFile
        val stateProtected = File(guardRoot,
            "${target.privateId}.$coreLower.state-export-protected").isFile
        // A state put in the folder since slot. last saw it, whatever its date
        // (a copy keeps the original's): RetroArch played on, or the player
        // pasted one (issue #116). Dates only before slot. kept a print.
        val folderStateNewer = !skipped && stateProtected &&
            (if (statePrint != null) stateOutside.value else retroArchAutoIsNewer(context, target))
        if (skipped || (stateProtected && !folderStateNewer)) {
            // What slot. saw of the folder's state stays what it saw.
            stateRead.takeIf { it.isInitialized() }?.value?.let { seen ->
                if (stateTree != null) rememberSynced(files, stateTree, target.core, stateName, seen, ownStateMark)
            }
            Log.i(TAG, "Deferred stale RetroArch state import; SRAM / existing states preserved")
            dropCloudMarker()
            return startsFrom()
        }
        if (stateProtected) {
            // RetroArch played this game after slot.'s protected state: its
            // auto-state is the newest progress, so resume and sync it again.
            // slot.'s own state stays in its private generation.
            check(File(guardRoot, "${target.privateId}.$coreLower.state-export-protected").delete()) {
                "Cannot lift the RetroArch auto-state guard"
            }
            Log.i(TAG, "RetroArch auto-state is newer than the protected one; syncing it again")
        }
        val savesAt = SystemClock.elapsedRealtime()
        val incoming = if (target.statesTree != null) {
            stateRead.value?.also { seen ->
                rememberSynced(files, stateTree!!, target.core, stateName, seen, ownStateMark)
            }
        } else if (target.stateDefaultLocal.isFile) {
            target.stateDefaultLocal.readBytes().also { seen ->
                rememberSynced(files, "", target.core, stateName + DEFAULT_PRINT, seen, ownStateMark)
            }
        } else null
        val readAt = SystemClock.elapsedRealtime()
        if (incoming != null) {
            try {
                // Rust validates RASTATE before passing the memory to libretro.
                stageImport(context, target, RetroArchCompression.decode(incoming))
            } catch (error: Exception) {
                Log.w(TAG, "RetroArch state not importable; private fallback preserved", error)
                target.stateImportLocal.delete()
                // A cloud state that cannot be read: slot.'s own older state may not go with the
                // save in use either, so boot from the save (never roll it back).
                if (cloudVerdict != fyi.slot.konkr.saves.cloud.StateMarker.Verdict.NONE) {
                    markStateStale(files, target.privateId, target.core)
                }
            }
        } else {
            target.stateImportLocal.delete()
        }
        dropCloudMarker()
        val doneAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "RetroArch SAF import breakdown: saves=${savesAt - started}ms, " +
            "state read=${readAt - savesAt}ms, state decode/stage=${doneAt - readAt}ms, " +
            "total=${doneAt - started}ms")
        return startsFrom()
    }

    /**
     * The folder can't be read, so the game starts with slot.'s own files. What an earlier launch imported from the
     * folder must then not come before the state slot. wrote since.
     */
    fun dropOlderImport(context: Context, target: Target) {
        if (!target.stateImportLocal.isFile) return
        val print = syncPrint(context.filesDir, target.core, importPrintName(target))
        // Without a print (from an earlier version) the times of the two files decide.
        if (!FolderCopies.writtenSince(activeExport(context, target), if (print.isFile) print else target.stateImportLocal)) return
        if (!target.stateImportLocal.delete()) Log.w(TAG, "Older imported state not removed")
    }

    /** What [exportAfterSave] could not do. ST10: a copy that failed leaves an older file in the folder. */
    data class ExportResult(
        /** Human-readable export errors. */
        val failures: List<String> = emptyList(),
        /** The save (.srm and the core's extras) is in the save folder, or there is none. Not the .rtc. */
        val saveCopied: Boolean = true,
        /** The resume state reached the states folder, or slot.'s own one. */
        val stateCopied: Boolean = true,
    ) {
        /** Whether the state the native side wrote ([written]) may be paired with this save. */
        fun stateWritten(written: Boolean): Boolean = written && saveCopied && stateCopied
    }

    /** No silent data loss: what failed is in the result. */
    fun exportAfterSave(context: Context, target: Target, mirroredCore: String = ""): ExportResult {
        val failures = mutableListOf<String>()
        var saveFailed = false
        var stateCopied = true
        if (mirroredCore.isNotEmpty() && mirroredCore in CORES) {
            try {
                exportMirroredSave(context, target, mirroredCore)?.let { failures.add(it) }
            } catch (e: Exception) {
                Log.e(TAG, "Shared save copy for $mirroredCore deferred", e)
                failures.add("Shared save sync deferred: " + (e.message ?: "check existing saves"))
            }
        }
        if (target.isGba && target.shareGbaSaves) {
            try {
                exportSharedGba(context, target)
            } catch (e: Exception) {
                Log.e(TAG, "Shared GBA SRAM sync deferred; originals preserved", e)
                saveFailed = true
                failures.add("Shared GBA save sync deferred: " + (e.message ?: "check existing saves"))
            }
        } else if (target.savesTree != null && target.saveLocal.isFile) {
            try {
                val own = FolderCopies.mark(target.saveLocal)
                val data = target.saveLocal.readBytes()
                check(data.size <= MAX_SAVE) { "the save is too big to copy" }
                if (data.isNotEmpty()) {
                    writeSaf(context, target.savesTree, target.core,
                        target.stem + ".srm", data, isState = false, own = own)
                }
            } catch (e: Exception) {
                Log.e(TAG, "RetroArch SRAM export failed for ${target.core}/${target.stem}", e)
                saveFailed = true
                failures.add("Save sync failed (${target.core}): " + (e.message ?: "access denied"))
            }
        }
        if (target.savesTree != null && target.rtcLocal.isFile) {
            try {
                val own = FolderCopies.mark(target.rtcLocal)
                val data = target.rtcLocal.readBytes()
                require(data.size in 1..4096) { "Invalid RTC size" }
                writeSaf(context, target.savesTree, target.core,
                    target.stem + ".rtc", data, isState = false, own = own)
            } catch (e: Exception) {
                Log.e(TAG, "RetroArch RTC export failed for ${target.core}/${target.stem}", e)
                failures.add("RTC sync failed (${target.core}): " + (e.message ?: "access denied"))
            }
        }
        if (target.savesTree != null) {
            for (file in target.extraLocals.filter { it.isFile }) {
                try {
                    val own = FolderCopies.mark(file)
                    val data = file.readBytes()
                    check(data.size <= MAX_EXTRA_SAVE) { "the save is too big to copy" }
                    if (data.isNotEmpty()) {
                        writeSaf(context, target.savesTree, target.core, file.name, data,
                            isState = false, own = own)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "${file.name} export failed for ${target.core}/${target.stem}", e)
                    saveFailed = true
                    failures.add("Save sync failed (${target.core}): " + (e.message ?: "access denied"))
                }
            }
        }
        // A core switch that chose shared SRAM intentionally did NOT
        // consume the previous core-specific auto-state. Its successor is
        // written to a separate private generation by Rust. Before that
        // successor first replaces RetroArch's .state.auto, the old one is
        // kept in Saves/RetroArchBackups (F-Zero regression); from then on the
        // two sync as usual, like RetroArch itself.
        val lower = coreLower(target.core)
        val guard = File(context.filesDir,
            "Saves/${target.privateId}.$lower.state-export-protected")
        val guarded = guard.isFile
        val export = activeExport(context, target)
        if (export.isFile) {
            try {
                if (guarded) backUpAutoState(context, target)
                val own = FolderCopies.mark(export)
                val bytes = export.readBytes()
                require(bytes.size in 16..MAX_STATE && bytes.startsWithRASTATE()) {
                    "Invalid uncompressed RASTATE export"
                }
                // Keep the exact #RZIPv1# format used by this KONKR RetroArch.
                val compressed = RetroArchCompression.encode(bytes)
                if (target.statesTree != null) {
                    writeSaf(context, target.statesTree, target.core,
                        target.stem + ".state.auto", compressed, isState = true, own = own)
                } else {
                    // Private defaults use the same per-core RZIP layout as RetroArch.
                    stage(target.stateDefaultLocal, compressed)
                    check(target.stateDefaultLocal.readBytes().contentEquals(compressed)) {
                        "Default state verification failed"
                    }
                    rememberSynced(context.filesDir, "", target.core,
                        target.stem + ".state.auto" + DEFAULT_PRINT, compressed, own)
                }
                if (guarded && !guard.delete()) Log.w(TAG, "RetroArch auto-state guard not lifted yet")
            } catch (e: Exception) {
                Log.e(TAG, "RetroArch state export failed for ${target.core}/${target.stem}", e)
                stateCopied = false
                failures.add("State sync skipped (${target.core}): " + (e.message ?: "unsupported format"))
            }
        }
        // With no save folder there is no older copy to mistake for this save.
        return ExportResult(failures, target.savesTree == null || !saveFailed, stateCopied)
    }

    /** The state slot. last wrote for RetroArch: its protected generation's
     *  export after a core switch, else the plain one. */
    private fun activeExport(context: Context, target: Target): File {
        val lower = coreLower(target.core)
        val saves = File(context.filesDir, "Saves")
        val key = File(saves, "${target.privateId}.$lower.state-generation.active")
            .takeIf(File::isFile)?.readText()
            ?.takeIf { it.startsWith("${target.privateId}.$lower.gen-") &&
                it.matches(Regex("[a-zA-Z0-9.-]{1,180}")) }
        return key?.let { File(saves, "$it.retroarch-export.state.auto") } ?: target.stateExportLocal
    }

    /** Keep RetroArch's current .state.auto in Saves/RetroArchBackups before
     *  slot. writes over the auto-state a core switch set aside. */
    private fun backUpAutoState(context: Context, target: Target) {
        val name = target.stem + ".state.auto"
        val old = stateDir(context, target).read(name) ?: return
        val lower = coreLower(target.core)
        stage(File(context.filesDir, "Saves/RetroArchBackups/" +
            "${target.privateId}.$lower.${System.currentTimeMillis()}.state.auto"), old)
    }

    /** True when RetroArch saved this game's .state.auto after slot.'s
     *  protected state, i.e. the player went on in RetroArch since. */
    private fun retroArchAutoIsNewer(context: Context, target: Target): Boolean = try {
        val lower = coreLower(target.core)
        val saves = File(context.filesDir, "Saves")
        val auto = target.stem + ".state.auto"
        val retroArch = stateDir(context, target).seen(listOf(auto))[auto]
        val export = activeExport(context, target)
        val own = File(saves, export.name.removeSuffix(".retroarch-export.state.auto") + ".state")
        retroArch != null && retroArch.modified > 0 &&
            (export == target.stateExportLocal || !own.isFile || retroArch.modified > own.lastModified())
    } catch (error: Exception) {
        Log.w(TAG, "Cannot compare RetroArch and slot. auto-states", error)
        false
    }

    /** Shared GBA battery RAM only. Save states and RTC remain core-specific.
     *  A new shared journal is recorded ONLY after both RetroArch mirrors were
     *  verified. If existing mGBA/gpSP saves disagree without a reliable
     *  common ancestor, NEVER choose a winner behind the user's back.
     */
    /** Share Core Saves (not GBA): the native side just copied this game's
     *  battery into [other]'s private save. Its folder copy follows, unless
     *  that file changed outside slot. since (it isn't the copy the native
     *  side replaced, kept as .before-<core>): then it is left alone. */
    private fun exportMirroredSave(context: Context, target: Target, other: String): String? {
        val tree = target.savesTree ?: return null
        val name = target.stem + ".srm"
        val private = File(context.filesDir, "Saves/$other/$name")
        val own = FolderCopies.mark(private)
        val data = private.takeIf { it.isFile }?.readBytes() ?: return null
        if (data.isEmpty() || data.size > MAX_SAVE) return null
        val replaced = File(context.filesDir, "Saves/$other/$name.before-${coreLower(target.core)}")
            .takeIf { it.isFile }?.readBytes()
        val inFolder = readNamed(context, tree, other, name, MAX_SAVE)
        if (inFolder != null && !inFolder.contentEquals(data) &&
            (replaced == null || !inFolder.contentEquals(replaced)) &&
            !FolderCopies.cutOff(inFolder, data, replaced)) {
            return "Shared save sync deferred: $other's save in your folder changed outside slot."
        }
        if (inFolder == null || !inFolder.contentEquals(data)) {
            writeSaf(context, tree, other, name, data, isState = false, own = own)
        }
        return null
    }

    private fun sharedFiles(context: Context, target: Target): Pair<File, File> {
        val root = File(context.filesDir, "Saves/SharedGBA").apply { mkdirs() }
        val snapshot = File(root, target.privateId + ".srm")
        val loaded = File(root, target.privateId + ".loaded.srm")
        return snapshot to loaded
    }

    private fun otherCore(core: String) = if (core == "mGBA") "gpSP" else "mGBA"

    private fun otherPrivate(context: Context, target: Target) =
        File(context.filesDir, "Saves/${otherCore(target.core)}/${target.stem}.srm")

    private fun validGbaRam(data: ByteArray): Boolean {
        // GBA EEPROM 512B/8KiB, SRAM 32KiB, Flash 64KiB/128KiB.
        // Leave exotic sizes unmirrored until actually validated on both cores.
        return data.size in setOf(512, 8192, 32768, 65536, 131072)
    }

    /**
     * gpSP's pinned libretro core always exports 128 KiB, while mGBA exports
     * the cartridge's actual EEPROM/SRAM/Flash capacity. Treat only erased
     * 0xFF suffixes as equivalent: a non-erased suffix is real save data.
     * This does not compare save histories by timestamps and never chooses
     * between genuinely different prefixes.
     */
    internal fun sameGbaRam(a: ByteArray?, b: ByteArray?): Boolean {
        if (a == null || b == null) return a == null && b == null
        if (a.contentEquals(b)) return true
        if (!validGbaRam(a) || !validGbaRam(b)) return false
        val small = if (a.size < b.size) a else b
        val large = if (a.size < b.size) b else a
        for (i in small.indices) if (small[i] != large[i]) return false
        for (i in small.size until large.size) {
            if (large[i] != 0xff.toByte()) return false
        }
        return true
    }

    /** Only change capacity through erased bytes, never truncate progress. */
    internal fun gbaRamAtSize(save: ByteArray, size: Int): ByteArray? {
        if (!validGbaRam(save) || size !in setOf(512, 8192, 32768, 65536, 131072)) {
            return null
        }
        if (save.size > size && (size until save.size).any { save[it] != 0xff.toByte() }) {
            return null
        }
        if (save.size >= size) return save.copyOf(size)
        return ByteArray(size) { 0xff.toByte() }.also { save.copyInto(it) }
    }

    internal enum class SharedGbaSource { NONE, OWN, OTHER, CONFLICT }

    /** Pure migration decision: never infer recency from SAF timestamp or
     * file size, which Syncthing / document providers frequently rewrite.
     */
    internal fun chooseGbaSource(
        own: ByteArray?, other: ByteArray?, lastPublished: ByteArray?,
        /** Restore or Import put [own] there (adopt marker): it wins. */
        adoptOwn: Boolean = false
    ): SharedGbaSource = when {
        adoptOwn && own != null -> SharedGbaSource.OWN
        own == null && other == null -> SharedGbaSource.NONE
        own == null -> SharedGbaSource.OTHER
        other == null -> SharedGbaSource.OWN
        sameGbaRam(own, other) -> SharedGbaSource.OWN
        lastPublished != null && sameGbaRam(own, lastPublished) -> SharedGbaSource.OTHER
        lastPublished != null && sameGbaRam(other, lastPublished) -> SharedGbaSource.OWN
        else -> SharedGbaSource.CONFLICT
    }




    /** Pure preflight: never truncate non-erased bytes or invent a size.
     * Used before any conflict resolution writes and covered by JVM tests.
     */
    internal fun prepareSharedChoice(selected: ByteArray, sizes: List<Int>): List<ByteArray> {
        require(validGbaRam(selected)) { "Selected GBA SRAM size is not supported" }
        require(sizes.isNotEmpty() && sizes.size <= 2) { "Expected one or two core capacities" }
        return sizes.map { size ->
            gbaRamAtSize(selected, size)
                ?: error("Cannot share cartridge SRAM without losing non-erased data")
        }
    }

    /** User-approved conflict arbitration. All reads, hash/size checks and
     * immutable backups happen BEFORE any SRAM mirror is changed. SAF has no
     * multi-document atomic commit, so on a provider failure best-effort
     * rollback is attempted, with original bytes always retained in the
     * private recovery generation.
     *
     * IMPORTANT: no save state is copied between mGBA and gpSP. Only
     * cartridge battery RAM for this exact ROM identity is considered.
     */
    fun resolveSharedGbaConflict(context: Context, target: Target, chosenCore: String) {
        require(target.isGba && target.shareGbaSaves) { "Sharing disabled" }
        require(chosenCore == "mGBA" || chosenCore == "gpSP") { "Invalid core selection" }
        val root = File(context.filesDir, "Saves/SharedGBA")
        val journal = File(root, "${target.privateId}.srm")
        val privateFiles = listOf(
            File(context.filesDir, "Saves/mGBA/${target.stem}.srm"),
            File(context.filesDir, "Saves/gpSP/${target.stem}.srm")
        )
        val cores = listOf("mGBA", "gpSP")
        val oldPrivate = privateFiles.map { it.takeIf(File::isFile)?.readBytes() }
        val oldExternal = cores.map { core ->
            target.savesTree?.let { readNamed(context, it, core, "${target.stem}.srm", MAX_SAVE) }
        }
        val authoritative = cores.indices.map { oldExternal[it] ?: oldPrivate[it] }
        val chosenIndex = cores.indexOf(chosenCore)
        require(authoritative.all { it == null || validGbaRam(it) }) {
            "Unsupported SRAM size; kept both original saves"
        }
        val chosen = authoritative[chosenIndex]
            ?: error("No $chosenCore cartridge save to select")
        // Re-run conflict detection at the exact preflight snapshot.
        val prior = journal.takeIf(File::isFile)?.readBytes()
        require(chooseGbaSource(authoritative[target.core.let(cores::indexOf)],
            authoritative[1 - cores.indexOf(target.core)], prior) == SharedGbaSource.CONFLICT) {
            "Saves changed while selecting; reopen to see updated source"
        }
        val nativeSizes = cores.indices.map { index ->
            oldExternal[index]?.size ?: oldPrivate[index]?.size
                ?: if (cores[index] == "gpSP") 131072 else chosen.size
        }
        val converted = prepareSharedChoice(chosen, nativeSizes)
        val canonical = gbaRamAtSize(chosen, 131072)
            ?: error("Selected SRAM contains data beyond supported capacity")

        val backupDir = File(root, "Conflicts/${target.privateId}/" +
            "choice-${System.currentTimeMillis()}-${System.nanoTime()}")
        check(backupDir.mkdirs()) { "Cannot allocate immutable SRAM recovery generation" }
        fun record(name: String, data: ByteArray?) {
            val out = File(backupDir, name + if (data == null) ".absent" else ".before")
            stage(out, data ?: byteArrayOf())
        }
        // Save BOTH providers' originals and the previous shared journal
        // before making any changes, even if a core had no prior save.
        for (i in cores.indices) {
            record("${cores[i]}.private", oldPrivate[i])
            record("${cores[i]}.retroarch", oldExternal[i])
        }
        record("shared.journal", prior)
        stage(File(backupDir, "selected.core"), chosenCore.toByteArray(Charsets.UTF_8))
        stage(File(backupDir, "selected.srm"), chosen)
        stage(File(backupDir, "validated"), "preflight complete".toByteArray())

        val changedExternal = mutableListOf<Int>()
        try {
            val external = target.savesTree
            if (external != null) {
                // A different RetroArch/Syncthing writer wins; stop rather
                // than overwriting a change made since the dialog opened.
                for (i in cores.indices) {
                    val observed = readNamed(context, external, cores[i],
                        "${target.stem}.srm", MAX_SAVE)
                    check(sameOptionalBytes(observed, oldExternal[i])) {
                        "RetroArch/${cores[i]} SRAM changed during selection"
                    }
                }
                for (i in cores.indices) {
                    // Even a failed provider write may have truncated the
                    // document before throwing. Track it for rollback.
                    changedExternal.add(i)
                    writeSaf(context, external, cores[i],
                        "${target.stem}.srm", converted[i], isState = false)
                }
            }
            // External writes verified. Now commit private files, including
            // absent destinations; each original already has a backup.
            for (i in cores.indices) stage(privateFiles[i], converted[i])
            stage(journal, canonical)
            stage(File(journal.path + ".core"), chosenCore.toByteArray())
            File(journal.path + ".loaded.srm").delete()
            val conflict = File(journal.path + ".conflict")
            if (conflict.isFile && !conflict.delete()) {
                error("Could not clear SRAM conflict after recovery backup")
            }
            // BOTH cores' old automatic states may point to the discarded
            // timeline. Keep every old byte; launch new SRAM generations.
            for (core in cores) {
                val lower = coreLower(core)
                stage(File(context.filesDir,
                    "Saves/${target.privateId}.$lower.skip-resume.once"), byteArrayOf(1))
            }
            stage(File(backupDir, "committed"), "validated".toByteArray())
        } catch (e: Exception) {
            // A partial SAF write can be rolled back only when no external
            // writer changed the value in between. Otherwise retain the
            // immutable recovery generation for explicit repair.
            val external = target.savesTree
            if (external != null) for (i in changedExternal.asReversed()) {
                try {
                    val latest = readNamed(context, external, cores[i],
                        "${target.stem}.srm", MAX_SAVE)
                    if (sameOptionalBytes(latest, converted[i])) {
                        if (oldExternal[i] != null) {
                            writeSaf(context, external, cores[i],
                                "${target.stem}.srm", oldExternal[i]!!, isState = false)
                        } else {
                            // Revert a newly created file only if nobody
                            // else modified it after our attempted export.
                            val folder = coreFolder(context, external, cores[i], false)
                            if (folder != null) {
                                val id = DocumentsContract.getDocumentId(folder)
                                val created = children(context, external, id)
                                    .firstOrNull { it.first == "${target.stem}.srm" }?.second
                                if (created != null) check(DocumentsContract.deleteDocument(
                                    context.contentResolver, created)) {
                                    "Cannot remove newly created SRAM after failed sync"
                                }
                            }
                        }
                    }
                } catch (rollback: Exception) {
                    Log.e(TAG, "SRAM external rollback needs manual recovery", rollback)
                }
            }
            // Restore each modified private mirror iff it is still our
            // chosen image. Another writer's modification is never replaced.
            for (i in cores.indices) try {
                val now = privateFiles[i].takeIf(File::isFile)?.readBytes()
                if (sameOptionalBytes(now, converted[i])) {
                    val old = oldPrivate[i]
                    if (old != null) stage(privateFiles[i], old)
                    else if (privateFiles[i].isFile && !privateFiles[i].delete()) {
                        Log.e(TAG, "Failed to remove newly seeded private SRAM")
                    }
                }
            } catch (restore: Exception) {
                Log.e(TAG, "Private SRAM rollback needs recovery backup", restore)
            }
            // Never delete an immutable recovery snapshot on failure.
            throw SaveConflict("Sharing not changed safely: ${e.message}. Originals backed up.")
        }
    }

    private fun sameOptionalBytes(a: ByteArray?, b: ByteArray?) =
        if (a == null || b == null) a == null && b == null else a.contentEquals(b)

    /** [ownFolder]: this core's save in the folder, already read by the
     *  caller; null after "Resume where you left off" set it aside. */
    private fun importSharedGba(context: Context, target: Target, ownFolder: ByteArray?,
                                adopt: Boolean = false) {
        val (journal, loaded) = sharedFiles(context, target)
        val conflict = File(journal.path + ".conflict")
        val previous = journal.takeIf { it.isFile }?.readBytes()
        val ownPrivate = target.saveLocal.takeIf { it.isFile }?.readBytes()
        val peerPrivateFile = otherPrivate(context, target)
        val peerPrivate = peerPrivateFile.takeIf { it.isFile }?.readBytes()
        val ownExternal = ownFolder
        val peerExternal = target.savesTree?.let {
            readNamed(context, it, otherCore(target.core), target.stem + ".srm", MAX_SAVE)
        }?.takeUnless { cutOffGba(it, ownPrivate, peerPrivate, previous) }
        // External RetroArch saves are authoritative if the user edited
        // either one; private caches only fill genuine external absences.
        val own = ownExternal ?: ownPrivate
        val peer = peerExternal ?: peerPrivate
        val decision = chooseGbaSource(own, peer, previous, adoptOwn = adopt)
        if (decision == SharedGbaSource.CONFLICT) {
            // The caller MUST ask which source to keep. Do not stage one
            // source over the private or external SRAM while asking: Cancel
            // must leave BOTH cartridges and all their auto-states unchanged.
            stage(conflict, "Unresolved mGBA / gpSP SRAM conflict".toByteArray())
            throw SaveConflict("Different mGBA / gpSP SRAM. Choose a source or cancel.")
        }
        val source = if (decision == SharedGbaSource.OTHER) otherCore(target.core)
            else target.core
        val choice = when (decision) {
            SharedGbaSource.OWN -> own
            SharedGbaSource.OTHER -> peer
            SharedGbaSource.NONE -> previous
            SharedGbaSource.CONFLICT -> null
        }
        if (choice == null) {
            loaded.delete()
            return
        }
        if (!validGbaRam(choice) || (previous != null && !validGbaRam(previous))) {
            stage(conflict, "Unsupported GBA SRAM size; no shared writes".toByteArray())
            return
        }
        conflict.delete()
        if (ownPrivate != null && !ownPrivate.contentEquals(choice)) {
            // Preserve an old private slot cache before importing a newer
            // SRAM from the other core or from RetroArch's SAF folder.
            val backup = File(journal.path + ".${target.core}.before-share.srm")
            if (!backup.exists()) stage(backup, ownPrivate)
        }
        stage(target.saveLocal, choice)
        // Never overwrite the OTHER core's existing private save before the
        // launched core confirms it can deserialize the shared battery RAM.
        stage(loaded, choice)
        val lastWriter = File(journal.path + ".core").takeIf { it.isFile }?.readText()?.trim()
        if (source != target.core || (lastWriter != null && lastWriter != target.core)) {
            // A stale per-core .state.auto must NEVER roll back a newer SRAM
            // imported from the other emulator.
            val lower = coreLower(target.core)
            val marker = File(context.filesDir, "Saves/${target.privateId}.$lower.skip-resume.once")
            stage(marker, byteArrayOf(1))
        }
    }

    /** [FolderCopies.cutOff] for a mirror, whose size can be another one than that of the save it was made from. */
    private fun cutOffGba(folder: ByteArray, vararg saves: ByteArray?): Boolean = saves.none { sameGbaRam(folder, it) } &&
        FolderCopies.cutOff(folder, *saves.map { it?.let { save -> gbaRamAtSize(save, 131072) } }.toTypedArray())

    private fun exportSharedGba(context: Context, target: Target) {
        val own = FolderCopies.mark(target.saveLocal)
        val current = target.saveLocal.takeIf { it.isFile }?.readBytes() ?: return
        if (!validGbaRam(current)) error("unsupported GBA SRAM size, keeping existing mirrors")
        val (journal, loadedFile) = sharedFiles(context, target)
        if (File(journal.path + ".conflict").exists()) {
            // The currently selected core can keep its own progress; do not
            // destroy the other emulator's differing SRAM.
            target.savesTree?.let {
                writeSaf(context, it, target.core, target.stem + ".srm",
                    current, isState = false, own = own)
            }
            error("mGBA and gpSP saves conflict; both folders kept separate")
        }
        val baseline = journal.takeIf { it.isFile }?.readBytes()
        val atLaunch = loadedFile.takeIf { it.isFile }?.readBytes()
        if (baseline != null && (gbaRamAtSize(current, baseline.size) == null ||
                    gbaRamAtSize(baseline, current.size) == null)) {
            Log.w(TAG, "Shared GBA mismatch: core=${target.core} " +
                "current=${current.size} published=${baseline.size} " +
                "loaded=${atLaunch?.size ?: 0}, non-erased bytes prevent safe capacity conversion")
            error("GBA save sizes differ with non-erased data; no mirrors overwritten")
        }

        // Construct all file payloads before touching either core's mirrors.
        // A 128 KiB gpSP buffer may safely contain a 512B/8K/32K/64K mGBA
        // save followed ONLY by 0xFF. Never truncate other bytes.
        val otherLocal = otherPrivate(context, target)
        val otherOld = otherLocal.takeIf { it.isFile }?.readBytes()
        if (otherOld != null && !validGbaRam(otherOld)) {
            error("Other core private save has an unsupported SRAM size; no mirrors overwritten")
        }
        if (otherOld != null && !sameGbaRam(otherOld, current) &&
            !sameGbaRam(otherOld, baseline) && !sameGbaRam(otherOld, atLaunch)) {
            error("Other core private SRAM changed independently; no mirrors overwritten")
        }
        val peerSize = otherOld?.size ?: if (otherCore(target.core) == "gpSP") 131072 else current.size
        val peerData = gbaRamAtSize(current, peerSize)
            ?: error("Other core has a different active SRAM capacity; no mirrors overwritten")
        val canonical = gbaRamAtSize(current, 131072)
            ?: error("Cannot safely represent shared GBA SRAM; no mirrors overwritten")

        val external = target.savesTree
        val writes = mutableListOf<Pair<String, ByteArray>>()
        if (external != null) {
            // PRE-FLIGHT both destinations before writing ANY of them. A
            // concurrent RetroArch/Syncthing edit is a conflict, not a signal
            // to overwrite the other core's progress.
            for (core in arrayOf(target.core, otherCore(target.core))) {
                val old = readNamed(context, external, core, target.stem + ".srm", MAX_SAVE)
                    ?.takeUnless { cutOffGba(it, current, atLaunch, baseline, otherOld) }
                if (old != null && !validGbaRam(old)) {
                    error("$core SRAM has an unrecognized size; mirroring cancelled")
                }
                // Seen at the launch, when the player went on with slot.'s own instead: that one is to replace it.
                val name = target.stem + ".srm"
                val passedOver = old != null && FolderCopies.kept(syncPrint(context.filesDir, core, name)) &&
                    lastSynced(context.filesDir, external.toString(), core, name) == digestOf(old)
                if (old != null && !passedOver && !sameGbaRam(old, current) &&
                    !sameGbaRam(baseline, old) && !sameGbaRam(atLaunch, old)) {
                    error("$core SRAM changed outside Slot; mirroring cancelled")
                }
                val destSize = old?.size ?: if (core == target.core) current.size
                    else peerSize
                val data = gbaRamAtSize(current, destSize)
                    ?: error("$core SRAM has non-erased data beyond its capacity; mirroring cancelled")
                writes.add(core to data)
            }
        }
        Log.i(TAG, "Shared GBA export: core=${target.core}, native=${current.size}, " +
            "published=${baseline?.size ?: 0}, loaded=${atLaunch?.size ?: 0}, " +
            "peer=${otherOld?.size ?: 0}, erased-padding-only=true")
        if (external != null) {
            for ((core, data) in writes) {
                writeSaf(context, external, core, target.stem + ".srm",
                    data, isState = false, own = own.takeIf { core == target.core })
            }
        }
        if (otherOld != null && !otherOld.contentEquals(peerData)) {
            val backup = File(journal.path + ".${otherCore(target.core)}.before-share.srm")
            if (!backup.exists()) stage(backup, otherOld)
        }
        stage(otherLocal, peerData)
        // Canonical journal is always 128 KiB; private and external per-core
        // files retain their actual capacity whenever a file already exists.
        stage(journal, canonical)
        stage(File(journal.path + ".core"), target.core.toByteArray())
        loadedFile.delete()
    }

    /** One core's RetroArch states folder: the user's SAF tree, or slot.'s
     *  private default when no RetroArch folder was chosen. */
    private interface StateDir {
        /** The slot files present, by name, with their time and size. */
        fun list(): Map<String, ManualStateLinks.Seen>
        /** Only these files, by name: no listing of the whole folder where
         *  the provider lets slot. open them directly. */
        fun seen(names: Collection<String>): Map<String, ManualStateLinks.Seen> =
            list().filterKeys { it in names }
        fun read(name: String): ByteArray?
        fun write(name: String, bytes: ByteArray)
        fun delete(name: String)
    }

    private class SafStateDir(val context: Context, val root: Uri, val core: String) : StateDir {
        private var found: Map<String, Uri> = emptyMap()
        override fun list(): Map<String, ManualStateLinks.Seen> {
            val folder = coreFolder(context, root, core, create = false) ?: return emptyMap()
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(root,
                DocumentsContract.getDocumentId(folder))
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE
            )
            val seen = mutableMapOf<String, ManualStateLinks.Seen>()
            val uris = mutableMapOf<String, Uri>()
            context.contentResolver.query(uri, columns, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    seen[name] = ManualStateLinks.Seen(
                        if (c.isNull(2)) 0L else c.getLong(2),
                        if (c.isNull(3)) -1L else c.getLong(3))
                    uris[name] = DocumentsContract.buildDocumentUriUsingTree(root, id)
                }
            } ?: error("Cannot enumerate selected RetroArch folder")
            found = uris
            return seen
        }
        override fun seen(names: Collection<String>): Map<String, ManualStateLinks.Seen> {
            // A core's RetroArch states folder holds every game's states:
            // listing it on each launch made games slow to start once it
            // grew. ExternalStorageProvider opens each slot directly.
            val direct = names.map { it to directDocument(root, core, it) }
            if (direct.any { it.second == null }) return list().filterKeys { it in names }
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE
            )
            val seen = mutableMapOf<String, ManualStateLinks.Seen>()
            val uris = found.toMutableMap()
            for ((name, uri) in direct) {
                val doc = uri ?: continue
                try {
                    context.contentResolver.query(doc, columns, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            seen[name] = ManualStateLinks.Seen(
                                if (c.isNull(0)) 0L else c.getLong(0),
                                if (c.isNull(1)) -1L else c.getLong(1))
                            uris[name] = doc
                        }
                    }
                } catch (error: IllegalArgumentException) {
                    if (!isMissingDirectDocument(error, DocumentsContract.getDocumentId(doc))) {
                        return list().filterKeys { it in names }
                    }
                } catch (_: FileNotFoundException) {
                    // An empty manual slot.
                }
            }
            found = uris
            return seen
        }
        override fun read(name: String): ByteArray? = found[name]
            ?.let { RetroArchStorage.read(context, it, MAX_STATE) }
            ?: readNamed(context, root, core, name, MAX_STATE)
        override fun write(name: String, bytes: ByteArray) =
            RetroArchStorage.writeSaf(context, root, core, name, bytes, isState = false, backup = false)
        override fun delete(name: String) {
            val uri = found[name] ?: find(context, root, core, name) ?: return
            check(DocumentsContract.deleteDocument(context.contentResolver, uri)) {
                "Cannot delete RetroArch $name"
            }
        }
    }

    private class LocalStateDir(val dir: File) : StateDir {
        override fun list(): Map<String, ManualStateLinks.Seen> =
            (dir.listFiles() ?: emptyArray()).filter(File::isFile)
                .associate { it.name to ManualStateLinks.Seen(it.lastModified(), it.length()) }
        override fun read(name: String): ByteArray? =
            File(dir, name).takeIf(File::isFile)?.readBytes()
        override fun write(name: String, bytes: ByteArray) = stage(File(dir, name), bytes)
        override fun delete(name: String) {
            val file = File(dir, name)
            check(!file.exists() || file.delete()) { "Cannot delete $file" }
        }
    }

    private fun stateDir(context: Context, target: Target): StateDir =
        target.statesTree?.let { SafStateDir(context, it, target.core) }
            ?: LocalStateDir(requireNotNull(target.stateDefaultLocal.parentFile))

    private fun linksFile(context: Context, target: Target) = File(context.filesDir,
        "Saves/ManualLinks/${target.privateId}.${coreLower(target.core)}.links")

    private fun readLinks(context: Context, target: Target) = linksFile(context, target)
        .takeIf(File::isFile)?.let { ManualStateLinks.parse(it.readText()) } ?: emptyMap()

    private fun writeLinks(context: Context, target: Target, links: Map<String, ManualStateLinks.Link>) =
        stage(linksFile(context, target), ManualStateLinks.format(links).toByteArray())

    /** Where slot. finds RetroArch's manual states for the next launch:
     *  <stamp>.rastate (uncompressed) and <stamp>.png, made into Polaroids. */
    private fun manualImports(context: Context, target: Target) = File(context.filesDir,
        "Saves/ManualImports/${target.privateId}.${coreLower(target.core)}")

    /** Bring every manual state RetroArch wrote since the last sync into the
     *  Polaroids. A state RetroArch deleted leaves its Polaroid alone. */
    private fun importManualStates(context: Context, target: Target) {
        val dir = stateDir(context, target)
        val listed = dir.seen(ManualStateLinks.SUFFIXES.map { target.stem + it })
        val seen = ManualStateLinks.SUFFIXES
            .mapNotNull { s -> listed[target.stem + s]?.let { s to it } }.toMap()
        val links = readLinks(context, target).filterKeys { it in seen }.toMutableMap()
        val unchanged = ManualStateLinks.unchanged(links, seen)
        val staging = manualImports(context, target)
        val taken = links.values.map { it.stamp }.toMutableSet()
        staging.list()?.forEach { taken.add(it.substringBefore('.')) }
        for ((suffix, file) in seen) {
            if (suffix in unchanged) continue
            val name = target.stem + suffix
            try {
                val bytes = dir.read(name) ?: continue
                val hash = ManualStateLinks.hash(bytes)
                val link = links[suffix]
                if (link != null && link.hash == hash) {
                    // Same bytes, new time: a sync service touched it.
                    links[suffix] = link.copy(modified = file.modified, size = file.size)
                    continue
                }
                val state = RetroArchCompression.decode(bytes)
                val stamp = ManualStateLinks.stampFor(file.modified, taken)
                taken.add(stamp)
                dir.read("$name.png")?.let { stage(File(staging, "$stamp.png"), it) }
                stage(File(staging, "$stamp.rastate"), state)
                links[suffix] = ManualStateLinks.Link(hash, stamp, file.modified, file.size)
            } catch (e: Exception) {
                Log.w(TAG, "RetroArch $name not brought into the Polaroids", e)
            }
        }
        writeLinks(context, target, links)
    }

    /** Copy a new Polaroid to RetroArch: the first empty manual slot, else
     *  the slot of the oldest Polaroid that RetroArch has not changed since. */
    fun exportManualState(context: Context, target: Target, stamp: String): List<String> {
        val failures = mutableListOf<String>()
        try {
            require(stamp.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}_[0-9]{2}-[0-9]{2}-[0-9]{2}"))) {
                "Invalid Slot state timestamp"
            }
            val staged = File(target.manualExportPrefix.absolutePath + "." + stamp + ".rastate")
            val thumb = File(target.manualExportPrefix.absolutePath + "." + stamp + ".png")
            val bytes = staged.readBytes()
            RetroArchCompression.requireSupportedContainer(bytes)
            val compressed = RetroArchCompression.encode(bytes)
            val dir = stateDir(context, target)
            val listed = dir.seen(ManualStateLinks.SUFFIXES.map { target.stem + it })
            val present = ManualStateLinks.SUFFIXES.filter { target.stem + it in listed }.toSet()
            val links = readLinks(context, target).filterKeys { it in present }.toMutableMap()
            val suffix = ManualStateLinks.slotFor(links, present) { s ->
                dir.read(target.stem + s)?.let { ManualStateLinks.hash(it) } == links[s]?.hash
            } ?: error("RetroArch's 10 manual slots hold states slot. did not make; Polaroid kept in slot.")
            val name = target.stem + suffix
            dir.write(name, compressed)
            // RetroArch shows <state>.png as the slot's picture.
            if (thumb.isFile) dir.write("$name.png", thumb.readBytes()) else dir.delete("$name.png")
            val written = dir.seen(listOf(name))[name] ?: ManualStateLinks.Seen(0L, compressed.size.toLong())
            links[suffix] = ManualStateLinks.Link(ManualStateLinks.hash(compressed), stamp,
                written.modified, written.size)
            writeLinks(context, target, links)
            if (!staged.delete()) Log.w(TAG, "Manual staging cleanup deferred: $staged")
            thumb.delete()
        } catch (e: Exception) {
            Log.e(TAG, "RetroArch manual state export skipped", e)
            failures.add("Manual state sync skipped: " + (e.message ?: "unsupported format"))
        }
        return failures
    }

    /** A Polaroid deleted in slot. leaves RetroArch too, unless RetroArch has
     *  written over its slot since. */
    fun deleteManualState(context: Context, target: Target, stamp: String): List<String> {
        val failures = mutableListOf<String>()
        try {
            File(target.manualExportPrefix.absolutePath + "." + stamp + ".rastate").delete()
            File(target.manualExportPrefix.absolutePath + "." + stamp + ".png").delete()
            val links = readLinks(context, target).toMutableMap()
            val suffix = links.entries.firstOrNull { it.value.stamp == stamp }?.key ?: return failures
            val name = target.stem + suffix
            val dir = stateDir(context, target)
            val link = links.getValue(suffix)
            if (dir.read(name)?.let { ManualStateLinks.hash(it) } == link.hash) {
                dir.delete(name)
                dir.delete("$name.png")
            }
            links.remove(suffix)
            writeLinks(context, target, links)
        } catch (e: Exception) {
            Log.e(TAG, "RetroArch manual state delete skipped", e)
            failures.add("Manual state delete skipped: " + (e.message ?: "access denied"))
        }
        return failures
    }

    private fun queryRomName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
            null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val n = cursor.getString(0)
                if (!n.isNullOrBlank()) return n
            }
        }
        error("Cannot read ROM filename from Android document provider")
    }

    /** The unpacked state in [file], or null when it is damaged or none that slot. knows. */
    private fun wholeState(file: ByteArray): ByteArray? = try {
        if (RetroArchCompression.isDamaged(file)) null
        else RetroArchCompression.decode(file).takeIf { it.startsWithRASTATE() }
    } catch (_: Exception) {
        null
    }

    private fun ByteArray.startsWithRASTATE(): Boolean =
        size >= 8 && copyOfRange(0, 7).contentEquals("RASTATE".toByteArray()) && this[7] == 1.toByte()

    private fun children(context: Context, root: Uri, parent: String): List<Pair<String, Uri>> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(root, parent)
        val names = mutableListOf<Pair<String, Uri>>()
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        context.contentResolver.query(uri, columns, null, null, null)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(columns[0])
            val nameCol = c.getColumnIndexOrThrow(columns[1])
            while (c.moveToNext()) {
                val id = c.getString(idCol) ?: continue
                val name = c.getString(nameCol) ?: continue
                names.add(name to DocumentsContract.buildDocumentUriUsingTree(root, id))
            }
        } ?: error("Cannot enumerate selected RetroArch folder")
        return names
    }

    /** The document a root names: its tree's top, or a folder inside the
     *  tree (With the ROMs: the system folder of the ROM folder). */
    internal fun rootId(root: Uri): String {
        val segments = root.pathSegments
        return if (segments.size >= 4 && segments[2] == "document") DocumentsContract.getDocumentId(root)
        else DocumentsContract.getTreeDocumentId(root)
    }

    private fun coreFolder(context: Context, root: Uri, core: String, create: Boolean): Uri? {
        val rootId = rootId(root)
        val existing = children(context, root, rootId).firstOrNull { it.first == core }?.second
        if (existing != null) return existing
        if (!create) return null
        // ACTION_OPEN_DOCUMENT_TREE returns a tree URI without a /document/
        // segment. createDocument() requires a document URI, even when that
        // document is the selected tree root. Supplying `root` directly causes
        // ExternalStorageProvider to reject creation with "Invalid URI".
        val rootDocument = DocumentsContract.buildDocumentUriUsingTree(root, rootId)
        return DocumentsContract.createDocument(context.contentResolver, rootDocument,
            DocumentsContract.Document.MIME_TYPE_DIR, core)
            ?: error("Cannot create RetroArch core folder: $core")
    }

    /**
     * The AOSP external-storage document provider uses stable hierarchical IDs
     * such as "primary:RetroArch/states/mGBA/Game.state.auto". A tree grant
     * covers its descendants; we do not infer a file-system path or bypass SAF.
     * Never use this optimisation for downloads/cloud/third-party providers,
     * whose document identifiers need not be hierarchical.
     */
    internal fun directDocumentId(treeId: String, core: String, name: String): String? {
        if (core !in CORES) return null
        if (name.isEmpty() || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it.code < 32 }) return null
        val volume = treeId.substringBefore(':', "")
        if (volume != "primary" && !volume.matches(Regex("[0-9a-fA-F]{4}-[0-9a-fA-F]{4}"))) {
            return null
        }
        if (treeId.any { it == '\\' || it.code < 32 } ||
            treeId.split('/').any { it == "." || it == ".." }) return null
        return "$treeId/$core/$name"
    }

    /** Whether a directly addressed document exists; null when the
     *  provider does not say, and the caller lists the folder instead. */
    private fun directExists(context: Context, uri: Uri): Boolean? = try {
        context.contentResolver.query(uri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { if (it.moveToFirst()) true else null }
    } catch (error: IllegalArgumentException) {
        if (isMissingDirectDocument(error, DocumentsContract.getDocumentId(uri))) false else null
    } catch (_: FileNotFoundException) {
        false
    }

    private fun directDocument(root: Uri, core: String, name: String): Uri? {
        if (root.authority != "com.android.externalstorage.documents") return null
        val treeId = try {
            rootId(root)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val childId = directDocumentId(treeId, core, name) ?: return null
        // Only the selected SAF tree, not a raw filesystem path, is accessed.
        return DocumentsContract.buildDocumentUriUsingTree(root, childId)
    }

    /**
     * ExternalStorageProvider can wrap a *missing* child file in an
     * IllegalArgumentException during its tree ancestry check, rather than
     * throwing FileNotFoundException from openInputStream().
     *
     * Only tolerate the precise "Missing file for <requested document ID>"
     * condition. Permission errors, malformed URIs, provider failures, and
     * missing *other* paths must still surface to the caller.
     */
    internal fun isMissingDirectDocument(error: IllegalArgumentException, requestedId: String): Boolean {
        var current: Throwable? = error
        repeat(8) {
            val issue = current ?: return false
            if (issue is FileNotFoundException) {
                return issue.message?.contains("Missing file for $requestedId") == true
            }
            val message = issue.message.orEmpty()
            if (message.startsWith("Failed to determine if ") &&
                message.contains("java.io.FileNotFoundException: Missing file for $requestedId")) {
                return true
            }
            current = issue.cause
        }
        return false
    }

    private fun readNamed(context: Context, root: Uri, core: String,
                          name: String, limit: Int): ByteArray? {
        val direct = directDocument(root, core, name)
        if (direct != null) {
            return try {
                read(context, direct, limit)
            } catch (_: FileNotFoundException) {
                // An absent SRAM, RTC or auto-state is optional.
                null
            } catch (error: IllegalArgumentException) {
                val requestedId = DocumentsContract.getDocumentId(direct)
                if (!isMissingDirectDocument(error, requestedId)) throw error
                // Android's ExternalStorageProvider rejected the missing child
                // during its isChildDocument() check. Continue importing the
                // *other* files, without an expensive fallback directory scan.
                Log.d(TAG, "Optional RetroArch file absent: $core/$name")
                null
            }
        }
        return find(context, root, core, name)?.let { read(context, it, limit) }
    }

    private fun find(context: Context, root: Uri, core: String, name: String): Uri? {
        val dir = coreFolder(context, root, core, create = false) ?: return null
        val id = DocumentsContract.getDocumentId(dir)
        return children(context, root, id).firstOrNull { it.first == name }?.second
    }

    private fun read(context: Context, uri: Uri, limit: Int): ByteArray =
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(65536)
            while (true) {
                val len = input.read(buffer)
                if (len < 0) break
                out.write(buffer, 0, len)
                require(out.size() <= limit) { "RetroArch file exceeds safety limit" }
            }
            out.toByteArray()
        } ?: error("Cannot read RetroArch file")

    internal fun stage(local: File, bytes: ByteArray) {
        // Opening the same game must not rewrite and fsync an unchanged SRAM
        // or automatic state every time. Read+compare is cheap for these
        // bounded files and preserves the exact externally supplied bytes.
        if (local.isFile && local.length() == bytes.size.toLong()) {
            try {
                if (local.readBytes().contentEquals(bytes)) return
            } catch (_: java.io.IOException) {
                // Existing file cannot be read; replace it atomically below.
            }
        }
        // An untouched installation may have only the currently used core's
        // Saves directory. Create the other core's path before the SRAM mirror.
        val parent = requireNotNull(local.parentFile) { "Save has no parent directory" }
        check(parent.isDirectory || parent.mkdirs()) { "Cannot create save directory: $parent" }
        check(parent.isDirectory) { "Save path is not a directory: $parent" }
        val pending = File(local.parentFile, local.name + ".partial")
        try {
            pending.outputStream().use { it.write(bytes); it.fd.sync() }
            check(pending.renameTo(local)) { "Cannot import RetroArch file" }
        } finally {
            pending.delete()
        }
    }

    /** What a folder transfer did, file by file. */
    data class Transfer(val copied: Int, val same: Int, val replaced: Int, val kept: Int, val failed: Int)

    /** One file slot. keeps that a newly chosen folder is to get. */
    class TransferItem(val core: String, val file: File, val state: Boolean) {
        val name: String get() = file.name
        /** Taken before the file is read. A state's own file is the native side's export, not this one: the time counts. */
        internal fun mark(): String? = if (name.endsWith(".srm") || name.endsWith(".rtc") || isExtraSave(name)) FolderCopies.mark(file) else null
    }

    /** What a transfer would do: files the folder lacks, has the same, or
     *  holds a different copy of (the player chooses which one it keeps). */
    class TransferPlan(val root: Uri, val states: Boolean,
                       val missing: List<TransferItem>, val same: Int,
                       val different: List<TransferItem>)

    /** RetroArch's per-core files slot. keeps privately, by kind. States are
     *  the auto-state and the manual slots (.state, .state1-9) that mirror
     *  the Polaroids, each with the picture RetroArch shows for it. */
    internal fun transferKind(name: String, states: Boolean): Boolean =
        if (states) Regex(".+\\.state(\\.auto|[1-9])?(\\.png)?").matches(name)
        else name.endsWith(".srm") || name.endsWith(".rtc") ||
            name.endsWith(".nv") || name.endsWith(".mcr") ||
            name.endsWith(".flash") || name.endsWith(".ngf") || name.endsWith(".sav")

    /** `accept(core folder, file name)` leaves a file out of the transfer
     *  (a folder of one system's own takes only that system's files). */
    fun planTransfer(context: Context, root: Uri, states: Boolean,
                     accept: (String, String) -> Boolean = { _, _ -> true }): TransferPlan {
        val base = File(context.filesDir, if (states) "States" else "Saves")
        val missing = mutableListOf<TransferItem>()
        val different = mutableListOf<TransferItem>()
        var same = 0
        for (core in CORES.sorted()) {
            val files = File(base, core).listFiles()?.filter { it.isFile }.orEmpty()
            for (file in files.sortedBy { it.name }) {
                val name = file.name
                if (name.startsWith(".") || !transferKind(name, states)) continue
                if (!accept(core, name)) continue
                val item = TransferItem(core, file, states && !name.endsWith(".png"))
                val limit = if (item.state) MAX_STATE else MAX_SAVE
                if (file.length() !in 1L..limit.toLong()) continue
                try {
                    val existing = readNamed(context, root, core, name, limit)
                    when {
                        existing == null -> missing.add(item)
                        existing.contentEquals(file.readBytes()) -> same++
                        else -> different.add(item)
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Folder transfer cannot compare $core/$name; treated as different", error)
                    different.add(item)
                }
            }
        }
        return TransferPlan(root, states, missing, same, different)
    }

    /**
     * Copy slot.'s files into the folder in RetroArch's layout; its private
     * copies stay. Where the folder holds a different copy, `keepSlot` says
     * which one the folder keeps under the game's name; the other is written
     * beside it, untouched: the folder's as <file>.before-transfer-<date>,
     * slot.'s as <file>.slot-<date>. An unsupported RetroArch state is never
     * replaced. Runs on the game loader, so no launch syncs meanwhile.
     */
    fun applyTransfer(context: Context, plan: TransferPlan, keepSlot: Boolean): Transfer {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
            .format(java.util.Date())
        var copied = 0; var replaced = 0; var kept = 0; var failed = 0
        for (item in plan.missing) {
            try {
                writeSaf(context, plan.root, item.core, item.name, item.file.readBytes(), item.state,
                    createOnly = true, backup = false)
                copied++
            } catch (error: Exception) {
                Log.w(TAG, "Folder transfer skipped ${item.core}/${item.name}; kept in slot.", error)
                failed++
            }
        }
        for (item in plan.different) {
            try {
                val own = item.mark()
                val bytes = item.file.readBytes()
                if (keepSlot) {
                    writeSaf(context, plan.root, item.core, item.name, bytes, item.state,
                        backupAs = "${item.name}.before-transfer-$stamp", own = own)
                    replaced++
                } else {
                    writeSaf(context, plan.root, item.core, "${item.name}.slot-$stamp", bytes,
                        item.state, createOnly = true, backup = false)
                    // The next launch need not ask again which one it is.
                    if (item.name.endsWith(".state.auto") || item.name.endsWith(".srm")) {
                        readNamed(context, plan.root, item.core, item.name, MAX_STATE)?.let {
                            rememberSynced(context.filesDir, plan.root.toString(), item.core, item.name + CHOSEN_PRINT, it)
                        }
                    }
                    kept++
                }
            } catch (error: Exception) {
                Log.w(TAG, "Folder transfer skipped ${item.core}/${item.name}; both copies kept", error)
                failed++
            }
        }
        Log.i(TAG, "Folder transfer (${if (plan.states) "states" else "saves"}): copied=$copied " +
            "same=${plan.same} replaced=$replaced kept=$kept failed=$failed")
        return Transfer(copied, plan.same, replaced, kept, failed)
    }

    private fun writeSaf(context: Context, root: Uri, core: String,
                         name: String, bytes: ByteArray, isState: Boolean,
                         createOnly: Boolean = false, backup: Boolean = true,
                         backupAs: String? = null,
                         own: String? = null) { // [FolderCopies.mark] of the private file [bytes] are from
        val resolver = context.contentResolver
        // ExternalStorageProvider: open the core folder and the files
        // directly instead of listing folders that hold every game's saves
        // (each listing grew with the collection and held up the next launch
        // behind the eject's export). Other providers list as before.
        val directFile = directDocument(root, core, name)
        val directFolder = directFile?.let {
            DocumentsContract.buildDocumentUriUsingTree(root,
                DocumentsContract.getDocumentId(it).substringBeforeLast('/'))
        }
        val folderDirect = directFolder != null && directExists(context, directFolder) == true
        val folder = (if (folderDirect) directFolder else coreFolder(context, root, core, create = true))
            ?: error("Cannot access RetroArch core folder")
        val dirId = DocumentsContract.getDocumentId(folder)
        fun lookup(child: String): Uri? {
            if (folderDirect) {
                val uri = directDocument(root, core, child)
                if (uri != null) when (directExists(context, uri)) {
                    true -> return uri
                    false -> return null
                    null -> {}
                }
            }
            return children(context, root, dirId).firstOrNull { it.first == child }?.second
        }
        val existing = lookup(name)
        require(!createOnly || existing == null) {
            "Manual RetroArch slot was occupied during sync; preserved"
        }
        // What slot. leaves in the folder is what it saw last (issue #116).
        var before: ByteArray? = null
        val printed = !createOnly && (name.endsWith(".srm") || name.endsWith(".rtc") || name.endsWith(".state.auto") || isExtraSave(name))
        if (existing != null) {
            val old = read(context, existing, if (isState) MAX_STATE else MAX_SAVE)
            if (old.contentEquals(bytes)) {
                if (printed) rememberSynced(context.filesDir, root.toString(), core, name, bytes, own)
                return
            }
            before = old
            val damaged = isState && RetroArchCompression.isDamaged(old)
            if (damaged && old.isNotEmpty()) {
                // Half a state, from a copy that was cut off: nothing can resume it, and it must not stop every later
                // copy. Kept all the same.
                stage(File(context.filesDir, "Saves/RetroArchBackups/$core/" +
                    "$name.${System.currentTimeMillis()}.damaged"), old)
                Log.w(TAG, "$core/$name in the folder is damaged (${old.size} bytes); kept in RetroArchBackups, replaced")
            } else if (isState && !damaged) {
                // Never overwrite unsupported RetroArch states,
                // including legacy raw files we cannot validate.
                RetroArchCompression.requireSupportedContainer(old)
            }
            // Never destroy the pre-Slot save on first sync. A backup is
            // retained in a dedicated subdirectory of the same core folder.
            val backupName = backupAs ?: changedSaveBackup(name, old, bytes,
                lastSynced(context.filesDir, root.toString(), core, name)) ?: (name + ".before-slot")
            if (backup && (!damaged || backupAs != null) && lookup(backupName) == null) {
                val backup = DocumentsContract.createDocument(resolver, folder,
                    "application/octet-stream", backupName)
                    ?: error("Cannot back up existing RetroArch file")
                resolver.openOutputStream(backup, "wt")?.use { it.write(old) }
                    ?: error("Cannot write RetroArch backup")
                check(read(context, backup, if (isState) MAX_STATE else MAX_SAVE)
                    .contentEquals(old)) {
                    "RetroArch backup verification failed; external state preserved"
                }
            }
            // Best-effort conflict guard: abort if a sync service or RetroArch
            // modified the source while we were preparing the replacement.
            check(read(context, existing, if (isState) MAX_STATE else MAX_SAVE)
                .contentEquals(old)) {
                "RetroArch file changed during sync; refusing to overwrite"
            }
        }
        val target = existing ?: DocumentsContract.createDocument(resolver, folder,
            "application/octet-stream", name)
            ?: error("Cannot create RetroArch save")
        if (createOnly) {
            // Some SAF providers silently rename a duplicate filename. Never
            // misreport that as an available RetroArch slot.
            val actual = resolver.query(target, arrayOf(OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
            if (actual != name) {
                DocumentsContract.deleteDocument(resolver, target)
                error("Manual state slot name collision; external file preserved")
            }
        }
        // Android SAF generally has no cross-provider atomic rename guarantee.
        // Write with truncate, and verify contents. The untouched .before-slot
        // copy remains recoverable if a provider fails mid-write.
        try {
            resolver.openOutputStream(target, "wt")?.use { it.write(bytes); it.flush() }
                ?: error("Cannot write RetroArch save")
            check(read(context, target, if (isState) MAX_STATE else MAX_SAVE).contentEquals(bytes)) {
                "RetroArch sync verification failed; backup is preserved"
            }
        } catch (error: Exception) {
            // Opening it emptied the file (a full card, usually). Half a save
            // must not stay under the game's name: put back what was there.
            try {
                val old = before
                if (old != null) resolver.openOutputStream(target, "wt")?.use { it.write(old); it.flush() }
                else DocumentsContract.deleteDocument(resolver, target)
            } catch (restore: Exception) {
                Log.w(TAG, "$core/$name: the older copy could not be put back", restore)
            }
            throw error
        }
        if (printed) rememberSynced(context.filesDir, root.toString(), core, name, bytes, own)
    }
}
