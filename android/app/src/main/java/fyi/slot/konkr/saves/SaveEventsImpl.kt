package fyi.slot.konkr.saves

import java.io.File

/**
 * Fans every event out to [listeners] in order. A listener that throws is skipped (the others
 * still run and the caller never sees it). [beforeLaunch] returns the first listener's
 * [LaunchDecision.Offer], else [LaunchDecision.Proceed].
 */
internal class CompositeSaveEvents(private val listeners: List<SaveEvents>) : SaveEvents {
    override fun gameExited(game: LibraryGame) {
        for (l in listeners) try { l.gameExited(game) } catch (e: Exception) { }
    }

    override fun restoreDone(game: LibraryGame, keys: List<SaveKey>) {
        for (l in listeners) try { l.restoreDone(game, keys) } catch (e: Exception) { }
    }

    override fun importDone(game: LibraryGame, keys: List<SaveKey>) {
        for (l in listeners) try { l.importDone(game, keys) } catch (e: Exception) { }
    }

    override fun beforeLaunch(game: LibraryGame): LaunchDecision {
        for (l in listeners) {
            val decision = try { l.beforeLaunch(game) } catch (e: Exception) { LaunchDecision.Proceed }
            if (decision is LaunchDecision.Offer) return decision
        }
        return LaunchDecision.Proceed
    }
}

/**
 * Keeps the private mirror current: after an eject from the private working copy (the
 * authoritative bytes), after a restore and after an import from what is now in the game's
 * location (just the files of the event's keys).
 */
internal class MirrorEvents(
    private val mirror: SaveMirror,
    private val locator: SaveLocator,
) : SaveEvents {
    override fun gameExited(game: LibraryGame) {
        refresh(game, preferPrivate = true, only = null)
        shared(game)
    }

    /**
     * Share Core Saves: the eject may have put its save into another core's private copy as well. That one is then the
     * latest there too, and the cloud sync must know it, or it takes it for an old copy after a core switch.
     */
    private fun shared(game: LibraryGame) {
        val name = game.primaryKey.fileName
        val mine = locator.location(game)?.privateDir ?: return
        val saved = File(mine, name).takeIf { it.isFile && it.length() in 1..SaveKinds.MAX_SAVE.toLong() }?.readBytes() ?: return
        for (dir in mine.parentFile?.listFiles { f: File -> f.isDirectory && f.name != mine.name }.orEmpty()) {
            val copy = File(dir, name).takeIf { it.isFile && it.length() in 1..SaveKinds.MAX_SAVE.toLong() }?.readBytes() ?: continue
            if (sameSave(saved, copy)) mirror.update(game.copy(core = dir.name), mapOf(SaveKinds.PRIMARY_EXT to copy))
        }
    }

    /** Equal, or only longer by erased memory: cores keep a cartridge's save in different sizes. */
    private fun sameSave(a: ByteArray, b: ByteArray): Boolean {
        val (small, large) = if (a.size <= b.size) a to b else b to a
        return large.indices.all { if (it < small.size) large[it] == small[it] else large[it] == 0xFF.toByte() }
    }

    override fun restoreDone(game: LibraryGame, keys: List<SaveKey>) =
        refresh(game, preferPrivate = false, only = keys.map { it.ext }.toSet())

    override fun importDone(game: LibraryGame, keys: List<SaveKey>) =
        refresh(game, preferPrivate = false, only = keys.map { it.ext }.toSet())

    private fun refresh(game: LibraryGame, preferPrivate: Boolean, only: Set<String>?) {
        val location = locator.location(game) ?: return
        val files = try {
            CurrentSave.read(game, location, preferPrivate, only)
        } catch (e: java.io.IOException) {
            return
        }
        mirror.update(game, files)
    }
}

/** The optional exit snapshot: a backup with reason "exit" when [enabled] (default off in settings). */
internal class ExitSnapshotEvents(
    private val backups: BackupsApi,
    private val enabled: () -> Boolean,
) : SaveEvents {
    override fun gameExited(game: LibraryGame) {
        if (!enabled()) return
        backups.before(game, BackupReason.EXIT)
    }
}

/**
 * Restore-on-launch for [SaveEvents.beforeLaunch]: works out by itself whether the game has a
 * local save (in its location or as the private working copy) and asks [LaunchRestore].
 * [sources] is the precedence list (mirror, backup, later cloud). Callers that know better
 * (shared GBA saves) call [LaunchRestore.decide] directly.
 */
internal class LaunchRestoreEvents(
    private val locator: SaveLocator,
    private val sources: List<SaveSource>,
) : SaveEvents {
    override fun beforeLaunch(game: LibraryGame): LaunchDecision {
        val location = locator.location(game) ?: return LaunchDecision.Proceed
        val names = SaveKinds.mainExts(game.core).map { game.key(it).fileName }
        val hasFolder = names.any { name -> location.store.stat(location.path(name))?.let { !it.isDir && it.size > 0 } ?: false }
        val hasPrivate = names.any { File(location.privateDir, it).run { isFile && length() > 0 } }
        return LaunchRestore.decide(game, hasFolder, hasPrivate, sources)
    }
}
