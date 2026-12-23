package fyi.slot.konkr.saves

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * A folder tree of save files, with "/"-joined relative paths ("mGBA/Game.srm",
 * "" is the root). One interface for the app's private folders, a SAF tree
 * and the in-memory fake the tests use. Implementations must:
 *  - reject unsafe paths with [IllegalArgumentException] (see [SaveStorePaths.normalize]);
 *  - throw [IOException] when a read or write fails (a missing file is not a failure);
 *  - never delete anything except through [deleteTree], which only accepts
 *    paths under "_backups/" (see [SaveStorePaths.requireBackupsPath]).
 *
 * Calls are blocking; callers run them on MainActivity.gameLoader.
 */
internal interface SaveStore {
    /** One directory entry. [mtime] is milliseconds, 0 when unknown; [size] is 0 for directories. */
    data class Entry(val name: String, val isDir: Boolean, val size: Long, val mtime: Long)

    /** The real identity of the folder this store is rooted in (an absolute path or a tree URI); "" when unknown. */
    val identity: String get() = ""

    /** The entries of [dir] sorted by name; empty when [dir] does not exist. */
    fun list(dir: String): List<Entry>

    /** The file's bytes, or null when it does not exist, is a directory or is larger than [limit]. */
    fun read(path: String, limit: Int = SaveKinds.MAX_SAVE): ByteArray?

    /**
     * Writes [bytes] to [path], creating parent folders. The file is replaced as a whole.
     * With [createOnly] an existing file is left alone and false is returned.
     * Returns true when the file was written.
     */
    fun write(path: String, bytes: ByteArray, createOnly: Boolean = false): Boolean

    /** Creates [dir] and its parents (true when it exists afterwards). */
    fun mkdirs(dir: String): Boolean

    fun exists(path: String): Boolean

    /**
     * Removes [path] and everything below it. ONLY paths under "_backups/" (at least one
     * segment after it) are accepted: anything else throws [IllegalArgumentException] and
     * deletes nothing. Returns true when something was removed.
     */
    fun deleteTree(path: String): Boolean

    /** The entry for [path] (file or directory), or null when missing. */
    fun stat(path: String): Entry? {
        if (path.isEmpty()) return Entry("", true, 0, 0)
        val slash = path.lastIndexOf('/')
        val parent = if (slash < 0) "" else path.substring(0, slash)
        val name = path.substring(slash + 1)
        return list(parent).firstOrNull { it.name == name }
    }

    /** Best effort: sets the file's modification time. Stores that cannot (SAF) return false. */
    fun setMtime(path: String, mtime: Long): Boolean = false
}

/** Path rules shared by every [SaveStore]. */
internal object SaveStorePaths {
    const val BACKUPS_DIR = "_backups"

    /**
     * Returns [path] unchanged when it is "" (the root) or a "/"-joined list of segments with no
     * empty segment, ".", "..", backslash or NUL; throws [IllegalArgumentException] otherwise.
     */
    fun normalize(path: String): String {
        if (path.isEmpty()) return path
        require(path.none { it == '\\' || it == '\u0000' }) { "unsafe path: $path" }
        for (segment in path.split('/')) {
            require(segment.isNotEmpty() && segment != "." && segment != "..") { "unsafe path: $path" }
        }
        return path
    }

    /** [path] must be "_backups/<something>"; the "_backups" folder itself is refused. */
    fun requireBackupsPath(path: String): String {
        normalize(path)
        require(path.startsWith("$BACKUPS_DIR/") && path.length > BACKUPS_DIR.length + 1) {
            "deleteTree only accepts paths under $BACKUPS_DIR/: $path"
        }
        return path
    }

    fun join(dir: String, name: String): String = if (dir.isEmpty()) name else "$dir/$name"
}

/**
 * A [SaveStore] over a real folder ([root]): the app's private folders and the JVM tests.
 * Writes go to a temporary sibling first and are renamed over the target, so a crash leaves
 * the old file or the new one.
 */
internal class FileSaveStore(private val root: File) : SaveStore {
    private val rootPath = root.canonicalFile.toPath()
    override val identity: String = rootPath.toString()

    private fun resolve(path: String): File {
        SaveStorePaths.normalize(path)
        val file = if (path.isEmpty()) root else File(root, path)
        // A symlink inside the tree must not lead out of it.
        require(file.canonicalFile.toPath().startsWith(rootPath)) { "path escapes the store: $path" }
        return file
    }

    override fun list(dir: String): List<SaveStore.Entry> {
        val folder = resolve(dir)
        // 3.0.20 (F): a folder that exists but cannot be listed (permission lost, storage gone) is an
        // error, not "empty": the cloud sync must report it unreadable instead of quietly using
        // slot.'s private copy. A folder that does not exist yet is simply empty.
        val children = folder.listFiles() ?: if (folder.isDirectory) throw IOException("cannot list $dir") else return emptyList()
        return children
            .filter { !it.name.endsWith(TMP_SUFFIX) }
            .map { SaveStore.Entry(it.name, it.isDirectory, if (it.isDirectory) 0L else it.length(), it.lastModified()) }
            .sortedBy { it.name }
    }

    override fun read(path: String, limit: Int): ByteArray? {
        val file = resolve(path)
        if (!file.isFile || file.length() > limit) return null
        val bytes = file.readBytes()
        return if (bytes.size > limit) null else bytes
    }

    override fun write(path: String, bytes: ByteArray, createOnly: Boolean): Boolean {
        require(path.isNotEmpty()) { "empty path" }
        val file = resolve(path)
        if (createOnly && file.exists()) return false
        if (file.isDirectory) throw IOException("is a directory: $path")
        val parent = file.parentFile ?: throw IOException("no parent: $path")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("cannot create folder for $path")
        }
        val tmp = File(parent, file.name + TMP_SUFFIX)
        FileOutputStream(tmp).use {
            it.write(bytes)
            it.fd.sync() // H7: on the storage before anybody records that it is
        }
        try {
            if (createOnly) {
                try {
                    Files.move(tmp.toPath(), file.toPath())
                } catch (e: FileAlreadyExistsException) {
                    tmp.delete()
                    return false
                }
            } else {
                try {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (e: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
        return true
    }

    override fun mkdirs(dir: String): Boolean {
        val folder = resolve(dir)
        return folder.isDirectory || folder.mkdirs() || folder.isDirectory
    }

    override fun exists(path: String): Boolean = resolve(path).exists()

    override fun deleteTree(path: String): Boolean {
        SaveStorePaths.requireBackupsPath(path)
        val target = resolve(path)
        if (!target.exists()) return false
        return target.deleteRecursively()
    }

    override fun setMtime(path: String, mtime: Long): Boolean {
        val file = resolve(path)
        return file.exists() && file.setLastModified(mtime)
    }

    private companion object {
        const val TMP_SUFFIX = ".slot-tmp"
    }
}
