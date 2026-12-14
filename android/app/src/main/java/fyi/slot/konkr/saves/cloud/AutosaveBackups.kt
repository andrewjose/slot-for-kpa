package fyi.slot.konkr.saves.cloud

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/*
 * 3.0.20 (J): local backups of the automatic resume state ("<stem>.state.auto"), so a
 * replaced autosave can be put back (RESTORE AUTOSAVE in the game's Save Backups menu).
 *
 * Layout under [root] (slot.'s private storage, e.g. filesDir/States/_autosave-backups):
 *   <core>/<stem>.<n>.state.auto       n = 1..[KEEP], a rolling set per game
 *   <core>/<stem>.<n>.meta             "slot-autosave 1", made, origin, why, sha256, size, srcSize, srcMtime
 *   <core>/<stem>.<n>.png              the picture, when the state had one
 *
 * Rules: before the autosave is replaced (the next eject, a cloud pull, a restore) its content
 * is copied into the slot of the OLDEST backup (or a free one) unless it equals the newest
 * backup (size + mtime first, then the sha-256 of the copy). Only this folder's own slots are
 * ever overwritten; nothing else is deleted. Every write goes to a temp file and is renamed into
 * place, the meta last, so a stop half way leaves the old backup or the new one, never a mix.
 * Not synced to the cloud and not exported. Pure Kotlin/JDK; the device side is behind lambdas.
 */
internal class AutosaveBackups(private val root: File, private val clock: () -> Long = System::currentTimeMillis) {
    data class Entry(
        val slot: Int,
        val file: File,
        val picture: File?,
        val madeMs: Long,
        /** "local" (this device's own autosave) or "cloud" (one put in place from the cloud). */
        val origin: String,
        /** Why it was kept ("launch", "before-cloud", "before-restore", ...). */
        val why: String,
        val sha: String,
        val size: Long,
        val srcSize: Long,
        val srcMtime: Long,
    )

    sealed class Result {
        /** There is no autosave to keep. */
        object NoState : Result()

        /** The autosave equals the newest backup: nothing was written. */
        object Identical : Result()

        data class Kept(val entry: Entry) : Result()

        data class Failed(val message: String) : Result()
    }

    private fun dir(core: String) = File(root, core)

    private fun stateFile(core: String, stem: String, n: Int) = File(dir(core), "$stem.$n.${StateLayout.EXT}")
    private fun metaFile(core: String, stem: String, n: Int) = File(dir(core), "$stem.$n.meta")
    private fun pngFile(core: String, stem: String, n: Int) = File(dir(core), "$stem.$n.png")

    /** The backups of one game, newest first. */
    fun list(core: String, stem: String): List<Entry> = (1..KEEP).mapNotNull { read(core, stem, it) }.sortedByDescending { it.madeMs }

    private fun read(core: String, stem: String, n: Int): Entry? {
        val f = stateFile(core, stem, n)
        val m = metaFile(core, stem, n)
        if (!f.isFile || !m.isFile) return null
        val map = try {
            m.readText(Charsets.UTF_8).lines().drop(1).mapNotNull { line ->
                val eq = line.indexOf('=')
                if (eq <= 0) null else line.substring(0, eq) to line.substring(eq + 1)
            }.toMap()
        } catch (e: IOException) {
            return null
        }
        val sha = map["sha256"]?.takeIf { StateMeta.isSha(it) } ?: return null
        val size = map["size"]?.toLongOrNull() ?: return null
        if (f.length() != size) return null // a damaged copy is never offered
        return Entry(
            n, f, pngFile(core, stem, n).takeIf { it.isFile },
            map["made"]?.toLongOrNull() ?: 0L, map["origin"].orEmpty(), map["why"].orEmpty(), sha, size,
            map["srcSize"]?.toLongOrNull() ?: -1L, map["srcMtime"]?.toLongOrNull() ?: 0L,
        )
    }

    /**
     * Keeps the current autosave of (core, stem) before it is replaced.
     * @param stat the current autosave's size and mtime, null when there is none.
     * @param copyTo copies the current autosave into the given file; false when there is none.
     * @param copyPicture copies its picture into the given file; false when there is none.
     */
    fun backUp(
        core: String,
        stem: String,
        origin: String,
        why: String,
        stat: LocalStateStat?,
        copyTo: (File) -> Boolean,
        copyPicture: (File) -> Boolean = { false },
    ): Result {
        if (stat == null || stat.size <= 0L) return Result.NoState
        val newest = list(core, stem).firstOrNull()
        // Cheap: the same file as last time (size and mtime) is not even read.
        if (newest != null && stat.mtime > 0L && newest.srcSize == stat.size && newest.srcMtime == stat.mtime) return Result.Identical
        val d = dir(core).apply { mkdirs() }
        if (!d.isDirectory) return Result.Failed("no backup folder")
        val tmp = File(d, ".$stem.${System.nanoTime()}.part")
        val tmpPng = File(d, ".$stem.${System.nanoTime()}.png.part")
        try {
            if (!copyTo(tmp) || tmp.length() <= 0L) return Result.NoState
            val sha = CloudStates.sha256Of(tmp)
            if (newest != null && newest.sha == sha) return Result.Identical
            // The slot to use: a free one, else the oldest backup's.
            val used = list(core, stem)
            val n = (1..KEEP).firstOrNull { k -> used.none { it.slot == k } } ?: used.minByOrNull { it.madeMs }!!.slot
            val hasPng = try {
                copyPicture(tmpPng) && tmpPng.length() > 0L
            } catch (e: IOException) {
                false
            }
            // The meta goes first OUT (so a half-replaced slot is never listed), last IN.
            metaFile(core, stem, n).delete()
            move(tmp, stateFile(core, stem, n))
            if (hasPng) move(tmpPng, pngFile(core, stem, n)) else pngFile(core, stem, n).delete()
            val made = clock()
            val meta = buildString {
                append(HEADER).append('\n')
                append("made=").append(made).append('\n')
                append("origin=").append(clean(origin)).append('\n')
                append("why=").append(clean(why)).append('\n')
                append("sha256=").append(sha).append('\n')
                append("size=").append(stateFile(core, stem, n).length()).append('\n')
                append("srcSize=").append(stat.size).append('\n')
                append("srcMtime=").append(stat.mtime).append('\n')
            }
            val metaTmp = File(d, ".$stem.$n.meta.part")
            metaTmp.writeText(meta, Charsets.UTF_8)
            move(metaTmp, metaFile(core, stem, n))
            return read(core, stem, n)?.let { Result.Kept(it) } ?: Result.Failed("the backup did not read back")
        } catch (e: IOException) {
            return Result.Failed(e.message ?: "copy failed")
        } finally {
            tmp.delete()
            tmpPng.delete()
        }
    }

    /**
     * Puts backup [entry] back as the autosave: the current one is kept first ([backUpCurrent],
     * whose failure aborts, like every state replace), then [write] gets a private copy of it.
     * Throws [IOException] when it could not be done (nothing replaced then).
     */
    fun restore(entry: Entry, backUpCurrent: () -> Result, write: (File) -> Unit) {
        if (!entry.file.isFile || entry.file.length() != entry.size) throw IOException("the backup is gone or damaged")
        val copy = File(entry.file.parentFile, ".restore.${System.nanoTime()}.part")
        try {
            entry.file.copyTo(copy, overwrite = true)
            if (CloudStates.sha256Of(copy) != entry.sha) throw IOException("the backup does not match its checksum")
            when (val r = backUpCurrent()) {
                is Result.Failed -> throw IOException("the current autosave could not be kept first (${r.message}); nothing replaced")
                else -> {}
            }
            write(copy)
        } finally {
            copy.delete()
        }
    }

    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun clean(s: String) = s.filter { it.code in 0x20..0x7e }.take(40)

    companion object {
        /** Backups kept per game. */
        const val KEEP = 3
        const val HEADER = "slot-autosave 1"
    }
}
