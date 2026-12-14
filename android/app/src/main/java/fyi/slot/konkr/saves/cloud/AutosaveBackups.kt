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
        /** C4: taken while a "did not load" / "older than the save" marker was set: never the pinned good copy. */
        val suspect: Boolean = false,
        /** C6: the core and ROM file name the state was taken with ("" for backups made before this field). */
        val core: String = "",
        val rom: String = "",
        /** C6: the save stem the set belonged to (differs after a Clean Up rename was listed under the plain name). */
        val stem: String = "",
    ) {
        /** C4: the "last good local" candidate. */
        val good: Boolean get() = origin == "local" && why == "launch" && !suspect
    }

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

    /** The backups of one game, newest first (C6: plus the sets of the code names it was renamed from). */
    fun list(core: String, stem: String): List<Entry> =
        (own(core, stem) + aliases(core, stem).flatMap { own(core, it) }).sortedByDescending { it.madeMs }

    private fun own(core: String, stem: String): List<Entry> = (1..KEEP).mapNotNull { read(core, stem, it) }.sortedByDescending { it.madeMs }

    private fun aliasFile(core: String, stem: String) = File(dir(core), "$stem.aliases")

    private fun aliases(core: String, stem: String): List<String> = try {
        aliasFile(core, stem).takeIf { it.isFile }?.readLines(Charsets.UTF_8)?.filter { it.isNotBlank() && it != stem }.orEmpty()
    } catch (e: IOException) {
        emptyList()
    }

    /**
     * C6: Clean Up gave the game the plain stem [to]: its backups under [from] follow it. When [to] has no
     * backups yet the files are renamed; otherwise both sets are kept and [from] is listed as an alias of [to]
     * (never merged, nothing overwritten). Private storage only. Never throws.
     */
    fun rename(core: String, from: String, to: String) {
        try {
            if (from == to || own(core, from).isEmpty()) return
            if (own(core, to).isEmpty() && aliases(core, to).isEmpty()) {
                for (n in 1..KEEP) {
                    for ((a, b) in listOf(stateFile(core, from, n) to stateFile(core, to, n), pngFile(core, from, n) to pngFile(core, to, n),
                        metaFile(core, from, n) to metaFile(core, to, n))) {
                        if (a.isFile && !b.exists()) move(a, b)
                    }
                }
            } else {
                val list = (aliases(core, to) + from).distinct()
                val tmp = File(dir(core), ".${to}.aliases.part")
                tmp.writeText(list.joinToString("\n"), Charsets.UTF_8)
                move(tmp, aliasFile(core, to))
            }
        } catch (e: Exception) {
            // backups stay under the old name: still on disk, only not listed for the new one
        }
    }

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
            suspect = map["suspect"] == "1", core = map["core"].orEmpty(), rom = map["rom"].orEmpty(),
            stem = map["stem"] ?: stem,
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
        /** C5: the source's size and mtime again AFTER the copy: a change means a torn copy (dropped). */
        restat: () -> LocalStateStat? = { stat },
        /** C4: a "did not load" / "older than the save" marker is set for this game. */
        suspect: Boolean = false,
        /** C6: the ROM file the state was taken with. */
        rom: String = "",
    ): Result {
        if (stat == null || stat.size <= 0L) return Result.NoState
        val all = own(core, stem)
        val newest = all.firstOrNull()
        // Cheap: the same file as last time (size and mtime) is not even read.
        if (newest != null && stat.mtime > 0L && newest.srcSize == stat.size && newest.srcMtime == stat.mtime) return Result.Identical
        val d = dir(core).apply { mkdirs() }
        if (!d.isDirectory) return Result.Failed("no backup folder")
        val tmp = File(d, ".$stem.${System.nanoTime()}.part")
        val tmpPng = File(d, ".$stem.${System.nanoTime()}.png.part")
        try {
            if (!copyTo(tmp) || tmp.length() <= 0L) return Result.NoState
            // C5: the file changed while it was copied (the core wrote it): the copy may be torn, so it is not kept.
            val again = restat()
            if (again == null || again.size != stat.size || again.mtime != stat.mtime || tmp.length() != stat.size) {
                return Result.Failed("the autosave changed while it was copied; not kept")
            }
            val sha = CloudStates.sha256Of(tmp)
            // C4: the same content as ANY kept backup is not kept twice.
            if (all.any { it.sha == sha }) return Result.Identical
            // The slot to use: a free one, else the oldest backup's, but never the pinned "last good local" one
            // (the newest local launch backup taken without a failure marker).
            val pinned = all.firstOrNull { it.good }
            val n = (1..KEEP).firstOrNull { k -> all.none { it.slot == k } }
                ?: all.filter { it !== pinned }.minByOrNull { it.madeMs }!!.slot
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
                append("suspect=").append(if (suspect) 1 else 0).append('\n')
                append("core=").append(clean(core)).append('\n')
                append("rom=").append(clean(rom)).append('\n')
                append("stem=").append(stem.filter { it.code >= 0x20 }.take(200)).append('\n')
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

    /**
     * C4: keeps the whole folder under [maxBytes]: the oldest backups that are not their game's pinned good copy go
     * first, across games. Also drops the sets of games for which [inLibrary] is false and whose newest backup is
     * older than [staleMs] (a card that is only unmounted for a while keeps its games' backups). Never throws.
     */
    fun enforceLimits(maxBytes: Long = MAX_TOTAL_BYTES, inLibrary: ((core: String, stem: String) -> Boolean)? = null, staleMs: Long = STALE_MS) {
        try {
            val sets = HashMap<kotlin.Pair<String, String>, List<Entry>>()
            for (coreDir in root.listFiles().orEmpty()) {
                if (!coreDir.isDirectory) continue
                val stems = coreDir.listFiles().orEmpty().mapNotNull { f ->
                    Regex("^(.+)\\.[1-9]\\.meta$").matchEntire(f.name)?.groupValues?.get(1)
                }.toSet()
                for (stem in stems) sets[coreDir.name to stem] = own(coreDir.name, stem)
            }
            val now = clock()
            if (inLibrary != null) {
                for ((key, entries) in sets.entries.toList()) {
                    val newest = entries.maxOfOrNull { it.madeMs } ?: 0L
                    if (!inLibrary(key.first, key.second) && now - newest > staleMs) {
                        entries.forEach { drop(key.first, key.second, it.slot) }
                        sets.remove(key)
                    }
                }
            }
            var total = sets.values.flatten().sumOf { it.size + (it.picture?.length() ?: 0L) }
            if (total <= maxBytes) return
            val pinned = sets.values.mapNotNull { list -> list.firstOrNull { it.good } }.toSet()
            val victims = sets.flatMap { (k, list) -> list.filter { it !in pinned }.map { k to it } }.sortedBy { it.second.madeMs }
            for ((k, e) in victims) {
                if (total <= maxBytes) break
                total -= e.size + (e.picture?.length() ?: 0L)
                drop(k.first, k.second, e.slot)
            }
        } catch (e: Exception) {
            // best effort
        }
    }

    private fun drop(core: String, stem: String, n: Int) {
        metaFile(core, stem, n).delete() // meta first: a half-dropped slot is never listed
        stateFile(core, stem, n).delete()
        pngFile(core, stem, n).delete()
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

        /** C4: all games' backups together stay under this (256 MiB). */
        const val MAX_TOTAL_BYTES = 256L shl 20

        /** C4: a game gone from the library keeps its backups this long after its newest one (30 days). */
        const val STALE_MS = 30L * 24 * 3600 * 1000
        const val HEADER = "slot-autosave 1"
    }
}
