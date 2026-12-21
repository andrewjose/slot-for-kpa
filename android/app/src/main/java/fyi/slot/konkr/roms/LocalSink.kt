package fyi.slot.konkr.roms

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Where a queue item's file lives (the `target` field). Two forms:
 *  - a plain absolute path (`/storage/emulated/0/Roms/PSX/Game.chd`): the File backend;
 *  - `content://<tree uri>` + newline + `<relative/path>`: a SAF tree and the file's path under it (the SAF backend).
 * A newline cannot occur in a tree uri and does not occur in ROM file names, so it separates the two safely.
 */
internal class RomTarget(val saf: Boolean, val root: String, val rel: String) {
    /** The file name (last segment). */
    val name: String get() = rel.substringAfterLast('/')

    /** Folders between [root] and the file ("" when directly inside). Plain paths: root is the folder, rel the name. */
    val dir: String get() = if (rel.contains('/')) rel.substringBeforeLast('/') else ""
}

internal object RomTargets {
    private const val SEP = "\n"

    fun file(absolutePath: String): String = absolutePath

    fun saf(treeUri: String, relativePath: String): String = treeUri + SEP + relativePath.trim('/')

    /** Throws [IllegalArgumentException] for a target that could leave its folder (`..`, `.`, empty segments). */
    fun parse(target: String): RomTarget {
        if (target.startsWith("content://")) {
            val i = target.indexOf(SEP)
            require(i > 0) { "bad SAF target" }
            val rel = target.substring(i + 1)
            require(RomSyncPlan.safePath(rel)) { "unsafe SAF target path" }
            return RomTarget(true, target.substring(0, i), rel)
        }
        require(target.startsWith("/") && target.split('/').drop(1).none { it.isEmpty() || it == "." || it == ".." }) { "unsafe target path" }
        val f = File(target)
        val parent = f.parent ?: throw IllegalArgumentException("target has no folder")
        return RomTarget(false, parent, f.name)
    }

    fun partName(finalName: String): String = ".$finalName.slot-part"
    fun oldName(finalName: String): String = ".$finalName.slot-old"

    /**
     * test5: the record beside a part file of the server copy (its ETag) the part's bytes came from. A part is
     * continued only when this record matches the queue item's ETag (sent as `If-Range`). Its name ends in
     * `.slot-part`, so every scan, ignore rule and the 7-day sweep treat it like the part itself.
     */
    fun partTagName(finalName: String): String = ".$finalName.slot-etag.slot-part"
}

/** A read handle: size plus positioned reads, closed when done. */
internal interface RomReadHandle : RomSource, Closeable

/**
 * One target folder for downloads (40-app.md 6.5). Names are plain file names inside that folder (hidden part and
 * old files included). The folder (and its parents) are created on demand by the first write.
 */
internal interface LocalSink {
    fun exists(name: String): Boolean

    /** Size in bytes, or -1 when there is no such file. */
    fun size(name: String): Long

    /** Opens [name] for appending (creates it). Close it when done. */
    fun openAppend(name: String): OutputStream

    /** A read handle on [name], or null when it does not exist. */
    fun openRead(name: String): RomReadHandle?

    /**
     * Makes [partName] visible as [finalName] (30-operations.md 10): no target yet: rename part to target. [replace]:
     * rename the target to its `.slot-old`, rename the part to the target, delete the old one. Without [replace] an
     * existing target is an [IOException].
     */
    fun finish(partName: String, finalName: String, replace: Boolean)

    fun delete(name: String)

    /** Free bytes on the volume, or -1 when unknown. */
    fun freeBytes(): Long

    /**
     * Crash repair (30-operations.md 10): a `.slot-old` with no target is renamed back; a `.slot-old` beside a target
     * is deleted. Returns true when something was repaired.
     */
    fun repair(finalName: String): Boolean
}

/** Hands out the sink for a target folder and read access to a source file for uploads. */
internal interface RomFiles {
    fun sinkFor(target: String): LocalSink

    /** The file's last-modified time in ms for the sync index, or 0 when unknown. */
    fun mtimeOf(target: String): Long = 0L
}

/**
 * The File backend: plain paths (the app holds All files access). Names match case-insensitively like the planner
 * (romKey): an exact name wins, else the first name that differs only in case, so an UPDATE of `Game.chd` replaces a
 * local `game.chd` instead of creating a second file beside it.
 */
internal class FileLocalSink(private val dir: File) : LocalSink {
    private fun f(name: String): File {
        val exact = File(dir, name)
        if (exact.exists()) return exact
        val hit = dir.listFiles()?.firstOrNull { it.name.equals(name, ignoreCase = true) }
        return hit ?: exact
    }

    override fun exists(name: String): Boolean = f(name).exists()

    override fun size(name: String): Long = f(name).let { if (it.isFile) it.length() else -1L }

    override fun openAppend(name: String): OutputStream {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("cannot create the folder")
        return FileOutputStream(f(name), true)
    }

    override fun openRead(name: String): RomReadHandle? {
        val file = f(name)
        if (!file.isFile) return null
        return object : RomReadHandle {
            private val raf = RandomAccessFile(file, "r")
            override val size: Long = raf.length()
            override fun readAt(offset: Long, length: Int): ByteArray {
                val out = ByteArray(length)
                raf.seek(offset)
                raf.readFully(out)
                return out
            }
            override fun close() = raf.close()
        }
    }

    override fun finish(partName: String, finalName: String, replace: Boolean) {
        val part = f(partName)
        val target = f(finalName)                 // the existing copy, whatever its case
        val dest = File(dir, finalName)           // the server's name
        if (!part.isFile) throw IOException("the part file is missing")
        if (!target.exists()) {
            if (!part.renameTo(dest)) throw IOException("cannot move the part file into place")
            return
        }
        if (!replace) throw IOException("the target already exists")
        val old = f(RomTargets.oldName(finalName))
        if (old.exists()) old.delete()
        if (!target.renameTo(old)) throw IOException("cannot move the old copy aside")
        if (!part.renameTo(dest)) {
            old.renameTo(target)
            throw IOException("cannot move the part file into place")
        }
        old.delete()
    }

    override fun delete(name: String) {
        val file = f(name)
        if (file.exists() && !file.delete()) throw IOException("cannot delete $name")
    }

    override fun freeBytes(): Long {
        var d: File? = dir
        while (d != null && !d.exists()) d = d.parentFile
        return d?.usableSpace ?: -1L
    }

    override fun repair(finalName: String): Boolean {
        val old = f(RomTargets.oldName(finalName))
        if (!old.exists()) return false
        val target = f(finalName)
        if (!target.exists()) return old.renameTo(target)
        return old.delete()
    }
}

/** A [RomFiles] for plain paths only (tests and the File backend); the Android glue adds SAF in roms/android. */
internal class FileRomFiles : RomFiles {
    override fun sinkFor(target: String): LocalSink {
        val t = RomTargets.parse(target)
        require(!t.saf) { "SAF target needs the Android sink" }
        return FileLocalSink(File(t.root))
    }

    override fun mtimeOf(target: String): Long = if (target.startsWith("content://")) 0L else File(target).lastModified()
}

/**
 * Part files left behind (a Cancel keeps the part so a later Get resumes; 40-app.md 6.5) are removed after 7 days,
 * like the server's own parts (D11). Parts of items still in the queue (queued, running or paused) are kept.
 */
internal object RomPartSweep {
    const val MAX_AGE_MS: Long = 7L * 24 * 60 * 60 * 1000
    private const val SUFFIX = ".slot-part"
    private const val TAG = ".slot-etag"

    /** `.Game.chd.slot-part` (and its record `.Game.chd.slot-etag.slot-part`) -> `Game.chd`, or null when [name] is not a part file. */
    fun finalNameOf(name: String): String? {
        if (!(name.length > SUFFIX.length + 1 && name.startsWith(".") && name.endsWith(SUFFIX))) return null
        val inner = name.substring(1, name.length - SUFFIX.length)
        return if (inner.endsWith(TAG) && inner.length > TAG.length) inner.substring(0, inner.length - TAG.length) else inner
    }

    /** True when the part [name] last written at [mtime] may go: old enough and its final file not in [keep] (lower-case keys). */
    fun stale(name: String, mtime: Long, nowMs: Long, finalKey: String, keep: Set<String>): Boolean {
        if (finalNameOf(name) == null) return false
        if (mtime <= 0L || nowMs - mtime <= MAX_AGE_MS) return false
        return romKey(finalKey) !in keep
    }

    /** The keep set for [items]: the targets (lower-case) of every unfinished item. */
    fun keepOf(items: List<RomQueueItem>): Set<String> =
        items.filter { it.state != RomQState.DONE && it.state != RomQState.FAILED }.map { romKey(it.target) }.toSet()

    /** The File backend: walks [root] (at most [maxDepth] folders deep) and deletes stale parts. Returns how many went. */
    fun sweepDir(root: File, nowMs: Long, keep: Set<String>, maxDepth: Int = 8): Int {
        if (maxDepth < 0) return 0
        val list = root.listFiles() ?: return 0
        var n = 0
        for (x in list) {
            if (x.isDirectory) {
                if (!x.name.startsWith(".")) n += sweepDir(x, nowMs, keep, maxDepth - 1)
                continue
            }
            val fin = finalNameOf(x.name) ?: continue
            if (stale(x.name, x.lastModified(), nowMs, File(root, fin).path, keep) && x.delete()) n++
        }
        return n
    }
}
