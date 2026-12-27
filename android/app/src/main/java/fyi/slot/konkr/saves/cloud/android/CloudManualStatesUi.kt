package fyi.slot.konkr.saves.cloud.android

import android.content.Context
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import fyi.slot.konkr.PrivateId
import fyi.slot.konkr.RetroArchCompression
import fyi.slot.konkr.RetroArchStorage
import fyi.slot.konkr.ManualStateLinks
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.saves.AtomicText
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.android.AndroidSaves
import fyi.slot.konkr.saves.android.SafSaveStore
import fyi.slot.konkr.saves.cloud.CloudStates
import fyi.slot.konkr.saves.cloud.LocalSlot
import fyi.slot.konkr.saves.cloud.LocalSlotStates
import fyi.slot.konkr.saves.cloud.RomIdentity
import fyi.slot.konkr.saves.cloud.RomIdentityCache
import fyi.slot.konkr.saves.cloud.ManualSlotPick
import fyi.slot.konkr.saves.cloud.SlotFile
import fyi.slot.konkr.saves.cloud.SlotFiles
import fyi.slot.konkr.saves.cloud.SlotMove
import fyi.slot.konkr.saves.cloud.SlotMover
import fyi.slot.konkr.saves.cloud.SlotsHere
import fyi.slot.konkr.saves.cloud.StateLimits
import fyi.slot.konkr.saves.sha256Hex
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * The device side of cloud manual save states (3.0.19): the RetroArch manual slot files
 * `<stem>.state`, `<stem>.state1` .. `<stem>.state9` (each with `<name>.png`) in the chosen
 * states folder (SAF), else slot.'s private `States/<Core>/`. Runs on the game loader.
 *
 * A pulled state is only written into a slot file; the next launch's `importManualStates`
 * turns it into a Polaroid (that code is unchanged). It never touches a slot that holds
 * something slot. has not imported yet, or that RetroArch changed after the last link.
 *
 * Round B: every change of a slot goes through [SlotMover] (copies and a journal in private storage first). A chosen
 * states folder that cannot be opened is an error here, never slot.'s private folder instead: other files are in there.
 */
internal class AndroidLocalManualStates(
    private val context: Context,
    private val saves: AndroidSaves,
) : LocalSlotStates {
    /** Null: no states folder is chosen. */
    private fun safStore(game: LibraryGame): SafSaveStore? = try {
        saves.locator.statesStoreStrict(game) as? SafSaveStore
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw IOException("the states folder can't be opened", e)
    }

    private fun slotName(game: LibraryGame, suffix: String) = game.saveStem + suffix

    private fun path(game: LibraryGame, name: String) = "${game.core}/$name"

    private fun privateFile(game: LibraryGame, name: String) = File(context.filesDir, "States/${game.core}/$name")

    private fun linksFile(game: LibraryGame) = File(
        context.filesDir,
        "Saves/ManualLinks/${PrivateId.of(game.core, game.saveStem)}.${RetroArchStorage.coreLower(game.core)}.links",
    )

    private fun links(game: LibraryGame): Map<String, ManualStateLinks.Link> =
        linksFile(game).takeIf(File::isFile)?.let { ManualStateLinks.parse(it.readText()) } ?: emptyMap()

    private fun statOf(game: LibraryGame, name: String): LocalSlot? {
        val saf = safStore(game)
        if (saf != null) {
            val e = saf.stat(path(game, name)) ?: return null
            if (e.isDir) throw IOException("$name is a folder")
            if (e.size > 0L) return LocalSlot(name, e.size, e.mtime)
            // Empty, or a provider that names no sizes: only an empty file is an empty slot. Without a time it never counts as unchanged.
            val size = open(game, name)?.use { counted(it) } ?: throw IOException("$name can't be opened")
            return if (size == 0L) null else LocalSlot(name, size, 0L)
        }
        val f = privateFile(game, name)
        return if (f.isFile && f.length() > 0L) LocalSlot(name, f.length(), f.lastModified()) else null
    }

    /** The size of [input], up to one byte over the cap. */
    private fun counted(input: InputStream): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (total <= StateLimits.MAX_STATE_BYTES) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun open(game: LibraryGame, name: String): InputStream? {
        val saf = safStore(game)
        if (saf != null) {
            val uri = saf.documentUri(path(game, name)) ?: return null
            return context.contentResolver.openInputStream(uri)
        }
        val f = privateFile(game, name)
        return if (f.isFile) FileInputStream(f) else null
    }

    override fun list(game: LibraryGame): List<LocalSlot> =
        ManualSlotPick.SUFFIXES.mapNotNull { s ->
            statOf(game, slotName(game, s))?.let { LocalSlot(s, it.size, it.mtime) }
        }

    override fun copyTo(game: LibraryGame, suffix: String, dest: File): Boolean {
        val input = open(game, slotName(game, suffix)) ?: return false
        input.use { copyCapped(it, dest) }
        return true
    }

    override fun thumbTo(game: LibraryGame, suffix: String, dest: File): Boolean {
        val name = slotName(game, suffix) + ".png"
        if (statOf(game, name) == null) return false
        val input = open(game, name) ?: return false
        input.use { copyCapped(it, dest, ManualThumbCap) }
        return true
    }

    override fun install(game: LibraryGame, src: File, thumb: File?, sha: String, onServer: (String) -> Boolean, madeMs: Long): String? {
        if (src.length() !in 1L..StateLimits.MAX_STATE_BYTES) throw IOException("bad state size")
        // Only what the launch import can read (the same decode it will run).
        try {
            RetroArchCompression.decode(src.readBytes())
        } catch (e: RuntimeException) {
            throw IOException("not a usable state: ${e.message}")
        }
        requireFolder(game)
        mover(game).recover()
        val present = list(game).map { it.suffix }.toSet()
        val linkMap = links(game)
        val seen = list(game).associate { it.suffix to ManualStateLinks.Seen(it.mtime, it.size) }
        val unchanged = ManualStateLinks.unchanged(linkMap.filterKeys { it in present }, seen)
        val suffix = ManualSlotPick.pick(
            present = present,
            linkStamp = linkMap.filterKeys { it in present }.mapValues { it.value.stamp },
            unchangedSinceLink = { it in unchanged },
            isOnServer = { s -> slotSha(game, s)?.let(onServer) == true },
        ) ?: return null
        val replaces = if (suffix in present) slotSha(game, suffix) ?: return null else null
        return suffix.takeIf { mover(game).replace(suffix, src, thumb.usable(), sha, replaces, onServer, madeMs) }
    }

    private fun File?.usable(): File? = this?.takeIf { it.isFile && it.length() in 1L..ManualThumbCap }

    // -- round B ------------------------------------------------------------------------------------

    fun place(game: LibraryGame): String =
        sha256Hex((safStore(game)?.identity ?: "private").toByteArray(Charsets.UTF_8)).take(16)

    /** One journal per game and folder: what was cut off in one folder is put right in that one only. */
    private fun mover(game: LibraryGame): SlotMover = SlotMover(Files(game), changeDir(game))

    private fun changeDir(game: LibraryGame): File {
        val id = sha256Hex("${game.core}\t${game.saveStem}".toByteArray(Charsets.UTF_8)).take(24)
        return File(context.filesDir, "SaveCloud/states/slot-changes/$id-${place(game)}")
    }

    private inner class Files(private val game: LibraryGame) : SlotFiles {
        private fun full(name: String) = slotName(game, name)

        override fun requireFolder() = this@AndroidLocalManualStates.requireFolder(game)

        override fun stat(name: String): ManualStateLinks.Seen? = statOf(game, full(name))?.let { ManualStateLinks.Seen(it.mtime, it.size) }

        override fun copyTo(name: String, dest: File): Boolean {
            val input = open(game, full(name)) ?: return false
            input.use { copyCapped(it, dest) }
            return true
        }

        override fun write(name: String, src: File, mtime: Long) {
            this@AndroidLocalManualStates.write(game, full(name), src)
            // Stamp the file with when the state was really taken, so the Polaroid made from it sorts there and a
            // pull never shows as the newest. Only slot.'s own folder allows it; SAF has no way to set a time.
            if (mtime > 0L && safStore(game) == null) privateFile(game, full(name)).setLastModified(mtime)
        }

        override fun delete(name: String) {
            val saf = safStore(game)
            if (saf == null) {
                val f = privateFile(game, full(name))
                if (f.exists() && !f.delete()) throw IOException("cannot remove ${f.name}")
                return
            }
            if (saf.stat(path(game, full(name))) == null) return
            val uri = saf.documentUri(path(game, full(name))) ?: throw IOException("cannot open ${full(name)}")
            val gone = try {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            } catch (e: Exception) {
                throw IOException("cannot remove ${full(name)}", e)
            }
            if (!gone) throw IOException("cannot remove ${full(name)}")
        }

        override fun links() = this@AndroidLocalManualStates.links(game)

        override fun setLinks(links: Map<String, ManualStateLinks.Link>) = AtomicText.write(linksFile(game), ManualStateLinks.format(links))
    }

    /**
     * An SD card that is out answers "no such file" for every slot. Ten empty slots would be filled, or taken for deleted
     * states, so the folder itself is asked first.
     */
    private fun requireFolder(game: LibraryGame) {
        val saf = safStore(game) ?: return
        val there = try {
            queryRoot(saf)
        } catch (e: Exception) {
            throw IOException("the states folder can't be opened", e)
        }
        if (!there) throw IOException("the states folder can't be opened")
    }

    private fun queryRoot(saf: SafSaveStore): Boolean {
        val uri = saf.documentUri("") ?: return false
        return context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
    }

    // -- for the survey of the folders ([AndroidStatesSurvey]) ---------------------------------------

    /** [requireFolder]'s question for a survey: false also when it can't be asked. */
    fun rootThere(store: SafSaveStore): Boolean = try {
        queryRoot(store)
    } catch (e: Exception) {
        false
    }

    /** The states folder of [game] for a survey; null: none, private storage, or it can't be opened. */
    fun surveyStore(game: LibraryGame): SafSaveStore? = try {
        safStore(game)
    } catch (e: Exception) {
        null
    }

    /** A slot change of [game] in this folder that was cut off and is not put right yet. */
    fun changeOpen(game: LibraryGame): Boolean = changeDir(game).exists()

    override fun slots(game: LibraryGame): SlotsHere {
        requireFolder(game)
        if (mover(game).recover()) Log.i(TAG, "Manual states of ${game.title}: a change of slots that was cut off was cleaned up")
        val linkMap = links(game)
        val files = list(game).map { s ->
            val link = linkMap[s.suffix]?.takeIf { it.modified == s.mtime && it.size == s.size }
            SlotFile(s.suffix, s.size, s.mtime, link?.hash, link?.let { ManualStateLinks.millisOf(it.stamp) })
        }
        return SlotsHere(place(game), files)
    }

    override fun move(game: LibraryGame, m: SlotMove): Boolean =
        mover(game).move(ManualSlotPick.SUFFIXES[m.from], ManualSlotPick.SUFFIXES[m.to], m.sha, m.other)

    override fun replace(
        game: LibraryGame, suffix: String, src: File, thumb: File?, sha: String, replaces: String?, onServer: (String) -> Boolean, madeMs: Long,
    ): Boolean {
        if (!isUsable(src)) throw IOException("not a usable state")
        return mover(game).replace(suffix, src, thumb.usable(), sha, replaces, onServer, madeMs)
    }

    override fun isUsable(src: File): Boolean {
        if (src.length() !in 1L..StateLimits.MAX_STATE_BYTES) return false
        return try {
            RetroArchCompression.decode(src.readBytes())
            true
        } catch (e: RuntimeException) {
            false
        } catch (e: IOException) {
            false
        }
    }

    private val romCache by lazy { RomIdentityCache(File(context.filesDir, "SaveCloud/states/rom-identity.tsv")) }

    /** Size (-1: unknown) and time (0: unknown) of the ROM document. */
    private fun romStat(uri: android.net.Uri): Pair<Long, Long> {
        var size = -1L
        var mtime = 0L
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.SIZE, android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) {
                if (!c.isNull(0)) size = c.getLong(0)
                if (c.columnCount > 1 && !c.isNull(1)) mtime = c.getLong(1)
            }
        }
        return size to mtime
    }

    /** ST8: [romIdentity] when it is known without reading the ROM, else null. */
    fun knownRomIdentity(game: LibraryGame): String? = try {
        val (size, mtime) = romStat(android.net.Uri.parse(game.uri))
        if (size <= 0L || mtime <= 0L || RomIdentity.isDescriptor(game.romExt)) null else romCache.get(game.uri, size, mtime)
    } catch (e: Exception) {
        null
    }

    override fun romIdentity(game: LibraryGame): String? {
        return try {
            val uri = android.net.Uri.parse(game.uri)
            var (size, mtime) = romStat(uri)
            if (size <= 0L) {
                size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: return null
            }
            RomIdentity.identify(
                game.uri, game.romExt, size, mtime, romCache,
                open = { context.contentResolver.openInputStream(uri) ?: throw IOException("cannot open the ROM") },
                readAt = { offset, len -> readChunk(uri, offset, len) },
            )
        } catch (e: Exception) {
            Log.w(TAG, "ROM identity not read for ${game.title}", e)
            null
        }
    }

    private fun readChunk(uri: android.net.Uri, offset: Long, len: Int): ByteArray {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("cannot open the ROM")
        pfd.use {
            FileInputStream(it.fileDescriptor).use { input ->
                val channel = input.channel
                val want = minOf(len.toLong(), channel.size() - offset).toInt().coerceAtLeast(0)
                val buf = ByteArray(want)
                readFully(channel, buf, offset)
                return buf
            }
        }
    }

    private fun readFully(channel: java.nio.channels.FileChannel, buf: ByteArray, position: Long) {
        val bb = java.nio.ByteBuffer.wrap(buf)
        var at = position
        while (bb.hasRemaining()) {
            val n = channel.read(bb, at)
            if (n < 0) throw IOException("short read")
            at += n
        }
    }

    private fun slotSha(game: LibraryGame, suffix: String): String? {
        val tmp = File.createTempFile("manual-slot-", ".part", File(context.filesDir, "SaveCloud/states/tmp").apply { mkdirs() })
        return try {
            if (copyTo(game, suffix, tmp)) CloudStates.sha256Of(tmp) else null
        } catch (e: IOException) {
            null
        } finally {
            tmp.delete()
        }
    }

    private fun write(game: LibraryGame, name: String, src: File) {
        val saf = safStore(game)
        if (saf != null) {
            val p = path(game, name)
            if (saf.stat(p) == null) saf.write(p, ByteArray(0), createOnly = true)
            val uri = saf.documentUri(p) ?: throw IOException("cannot open $p")
            val file = context.contentResolver.openFileDescriptor(uri, "wt") ?: throw IOException("cannot write $p")
            file.use {
                // Not closed by itself: [file] closes the descriptor. Synced, because the copies of what was here go next.
                val out = FileOutputStream(it.fileDescriptor)
                FileInputStream(src).use { i -> copy(i, out) }
                try {
                    Os.fsync(it.fileDescriptor)
                } catch (e: ErrnoException) {
                    // As in SafSaveStore: a provider that hands out a pipe has nothing to sync.
                    if (e.errno != OsConstants.EINVAL && e.errno != OsConstants.ENOTSUP && e.errno != OsConstants.EROFS) {
                        throw IOException("$p could not be stored", e)
                    }
                }
            }
            return
        }
        val f = privateFile(game, name)
        f.parentFile?.mkdirs()
        val part = File(f.parentFile, f.name + ".partial")
        try {
            FileOutputStream(part).use { o ->
                FileInputStream(src).use { copy(it, o) }
                o.fd.sync()
            }
            if (!part.renameTo(f)) throw IOException("cannot replace ${f.name}")
        } finally {
            part.delete()
        }
    }

    private fun copyCapped(input: InputStream, dest: File, cap: Long = StateLimits.MAX_STATE_BYTES) {
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > cap) throw IOException("file over the size cap")
                out.write(buf, 0, n)
            }
        }
    }

    private fun copy(input: InputStream, out: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        out.flush()
    }

    companion object {
        private const val TAG = "SlotCloud"
        private const val ManualThumbCap = 512L * 1024
    }
}
