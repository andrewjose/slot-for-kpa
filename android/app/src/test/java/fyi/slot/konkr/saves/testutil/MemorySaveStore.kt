package fyi.slot.konkr.saves.testutil

import fyi.slot.konkr.saves.SaveStore
import fyi.slot.konkr.saves.SaveStorePaths
import java.io.IOException
import java.util.TreeMap
import java.util.TreeSet

/**
 * An in-memory [SaveStore] for tests. Records every write and every deleteTree call so tests can
 * assert "never deletes" and write order. [now] is the mtime given to new writes.
 */
internal class MemorySaveStore(var now: Long = 1_000L) : SaveStore {
    private class F(var bytes: ByteArray, var mtime: Long)

    /** A distinct identity per store (a test may set it to model "the same folder"). */
    override var identity: String = "mem:" + java.util.UUID.randomUUID()

    private val files = TreeMap<String, F>()
    private val dirs = TreeSet<String>()

    /** Paths passed to [write] that succeeded, in order. */
    val writes = ArrayList<String>()

    /** Paths passed to [deleteTree] (even refused ones that did not throw). */
    val deleted = ArrayList<String>()

    /** Makes [write] throw an IOException for the paths this returns true for. */
    var failWrites: (String) -> Boolean = { false }

    /**
     * Makes [write] behave like a SAF "wt" write that fails half-way for the paths this returns
     * true for: the file is truncated to the first half of the new bytes, then IOException.
     * Called once per write, so a test can let a later write (the put-back) through.
     */
    var cutWrites: (String) -> Boolean = { false }

    /** Makes [read] throw an IOException for the paths this returns true for. */
    var failReads: (String) -> Boolean = { false }

    /** Seeds a file without recording a write. */
    fun put(path: String, bytes: ByteArray, mtime: Long = now) {
        SaveStorePaths.normalize(path)
        files[path] = F(bytes.copyOf(), mtime)
        addParents(path)
    }

    fun bytes(path: String): ByteArray? = files[path]?.bytes?.copyOf()

    /** Test only: the file is gone (a new device, a wiped folder). */
    fun remove(path: String) {
        files.remove(path)
    }

    fun mtime(path: String): Long? = files[path]?.mtime

    fun paths(): List<String> = files.keys.toList()

    private fun addParents(path: String) {
        var slash = path.lastIndexOf('/')
        while (slash > 0) {
            dirs.add(path.substring(0, slash))
            slash = path.lastIndexOf('/', slash - 1)
        }
    }

    override fun list(dir: String): List<SaveStore.Entry> {
        SaveStorePaths.normalize(dir)
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        val out = TreeMap<String, SaveStore.Entry>()
        for ((path, f) in files) {
            if (!path.startsWith(prefix)) continue
            val rest = path.substring(prefix.length)
            val name = rest.substringBefore('/')
            out[name] = if (rest.contains('/')) SaveStore.Entry(name, true, 0, 0)
            else SaveStore.Entry(name, false, f.bytes.size.toLong(), f.mtime)
        }
        for (d in dirs) {
            if (!d.startsWith(prefix) || d == dir) continue
            val name = d.substring(prefix.length).substringBefore('/')
            if (name !in out) out[name] = SaveStore.Entry(name, true, 0, 0)
        }
        return out.values.toList()
    }

    override fun read(path: String, limit: Int): ByteArray? {
        SaveStorePaths.normalize(path)
        if (failReads(path)) throw IOException("injected read failure for $path")
        val f = files[path] ?: return null
        return if (f.bytes.size > limit) null else f.bytes.copyOf()
    }

    override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean {
        require(path.isNotEmpty()) { "empty path" }
        SaveStorePaths.normalize(path)
        if (failWrites(path)) throw IOException("injected failure for $path")
        if (createOnly && files.containsKey(path)) return false
        if (cutWrites(path)) {
            files[path] = F(bytes.copyOf(bytes.size / 2), now)
            addParents(path)
            throw IOException("injected cut-off write for $path")
        }
        files[path] = F(bytes.copyOf(), now)
        addParents(path)
        writes.add(path)
        return true
    }

    override fun mkdirs(dir: String): Boolean {
        SaveStorePaths.normalize(dir)
        if (dir.isNotEmpty()) {
            dirs.add(dir)
            addParents(dir)
        }
        return true
    }

    override fun exists(path: String): Boolean {
        SaveStorePaths.normalize(path)
        return path.isEmpty() || files.containsKey(path) || dirs.contains(path)
    }

    override fun deleteTree(path: String): Boolean {
        SaveStorePaths.requireBackupsPath(path)
        deleted.add(path)
        val doomed = files.keys.filter { it == path || it.startsWith("$path/") }
        doomed.forEach { files.remove(it) }
        dirs.removeAll { it == path || it.startsWith("$path/") }
        return doomed.isNotEmpty()
    }

    override fun setMtime(path: String, mtime: Long): Boolean {
        val f = files[path] ?: return false
        f.mtime = mtime
        return true
    }
}
