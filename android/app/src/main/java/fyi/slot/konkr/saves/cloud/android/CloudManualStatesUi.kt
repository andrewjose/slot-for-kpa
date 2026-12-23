package fyi.slot.konkr.saves.cloud.android

import android.content.Context
import fyi.slot.konkr.RetroArchCompression
import fyi.slot.konkr.RetroArchStorage
import fyi.slot.konkr.ManualStateLinks
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.android.AndroidSaves
import fyi.slot.konkr.saves.android.SafSaveStore
import fyi.slot.konkr.saves.cloud.CloudStates
import fyi.slot.konkr.saves.cloud.LocalManualStates
import fyi.slot.konkr.saves.cloud.LocalSlot
import fyi.slot.konkr.saves.cloud.RomIdentity
import fyi.slot.konkr.saves.cloud.RomIdentityCache
import fyi.slot.konkr.saves.cloud.ManualSlotPick
import fyi.slot.konkr.saves.cloud.StateLimits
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
 */
internal class AndroidLocalManualStates(
    private val context: Context,
    private val saves: AndroidSaves,
) : LocalManualStates {
    private fun safStore(game: LibraryGame): SafSaveStore? = saves.locator.statesStore(game) as? SafSaveStore

    private fun slotName(game: LibraryGame, suffix: String) = game.saveStem + suffix

    private fun path(game: LibraryGame, name: String) = "${game.core}/$name"

    private fun privateFile(game: LibraryGame, name: String) = File(context.filesDir, "States/${game.core}/$name")

    private fun linksFile(game: LibraryGame) = File(
        context.filesDir,
        "Saves/ManualLinks/${RetroArchStorage.romIdentity(game.uri)}.${RetroArchStorage.coreLower(game.core)}.links",
    )

    private fun links(game: LibraryGame): Map<String, ManualStateLinks.Link> =
        linksFile(game).takeIf(File::isFile)?.let { ManualStateLinks.parse(it.readText()) } ?: emptyMap()

    private fun statOf(game: LibraryGame, name: String): LocalSlot? {
        val saf = safStore(game)
        if (saf != null) {
            val e = saf.stat(path(game, name)) ?: return null
            return if (e.isDir || e.size <= 0L) null else LocalSlot(name, e.size, e.mtime)
        }
        val f = privateFile(game, name)
        return if (f.isFile && f.length() > 0L) LocalSlot(name, f.length(), f.lastModified()) else null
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
        val name = slotName(game, suffix)
        write(game, name, src)
        // Stamp the file with when the state was really taken, so the Polaroid made from it sorts there and a
        // pull never shows as the newest. Only slot.'s own folder allows it; SAF has no way to set a time.
        if (madeMs > 0L) {
            val priv = privateFile(game, name)
            if (safStore(game) == null && priv.isFile) priv.setLastModified(madeMs)
        }
        val back = File.createTempFile("manual-verify-", ".part", File(context.filesDir, "SaveCloud/states/tmp").apply { mkdirs() })
        try {
            if (!copyTo(game, suffix, back) || CloudStates.sha256Of(back) != sha) {
                throw IOException("the manual state did not read back the same")
            }
        } finally {
            back.delete()
        }
        try {
            if (thumb != null && thumb.isFile && thumb.length() in 1L..ManualThumbCap) write(game, "$name.png", thumb)
        } catch (e: IOException) {
            Log.w(TAG, "Manual state picture not written", e) // the picture is optional
        }
        return suffix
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
            val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("cannot write $p")
            out.use { o -> FileInputStream(src).use { copy(it, o) } }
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
