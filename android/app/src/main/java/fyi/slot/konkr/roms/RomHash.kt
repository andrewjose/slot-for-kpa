package fyi.slot.konkr.roms

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Where a ROM's bytes come from, as far as hashing is concerned: a size and
 * positioned reads. Kept abstract (no Android types) so the planner can hash a
 * SAF document, a File or a test double, and so tests can count the reads.
 */
internal interface RomSource {
    val size: Long

    /** Exactly [length] bytes at [offset]; throws [IOException] when the source ends early. */
    fun readAt(offset: Long, length: Int): ByteArray
}

/** A [RomSource] over a plain file. Close it when done. */
internal class FileRomSource(file: File) : RomSource, Closeable {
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

/** A [RomSource] over bytes in memory. */
internal class BytesRomSource(private val bytes: ByteArray) : RomSource {
    override val size: Long = bytes.size.toLong()

    override fun readAt(offset: Long, length: Int): ByteArray {
        if (offset < 0 || offset + length > bytes.size) throw IOException("short read")
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
    }
}

/**
 * Content identity of a ROM (docs/rom-sync-spec/10-server.md 4.1): `sha256:<hex>`
 * of the whole file up to 64 MiB, else `samp1:<hex>` over 16 blocks of 64 KiB
 * (1 MiB read per large file). Same function on the server, the CLI and here.
 */
internal object RomHash {
    const val FULL_HASH_MAX = 64L * 1024 * 1024
    const val SAMPLE_BLOCK = 65536
    const val SAMPLE_COUNT = 16
    private const val STREAM_CHUNK = 1024 * 1024
    private val SAMP1_TAG = "slot-samp1\u0000".toByteArray(Charsets.ISO_8859_1)

    /** Offsets of the 16 sampled blocks of a file of [size] bytes (size > [FULL_HASH_MAX]). */
    fun samp1Offsets(size: Long): LongArray {
        val span = size - SAMPLE_BLOCK
        return LongArray(SAMPLE_COUNT) { i -> (i.toLong() * span) / (SAMPLE_COUNT - 1) }
    }

    /** Hex sha256 of the whole source, read in 1 MiB steps. */
    fun sha256Hex(source: RomSource): String {
        val md = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        val size = source.size
        while (offset < size) {
            val n = minOf(STREAM_CHUNK.toLong(), size - offset).toInt()
            md.update(source.readAt(offset, n))
            offset += n
        }
        return hex(md.digest())
    }

    /** Hex `samp1` of the source: exactly 16 reads of 65,536 bytes. */
    fun samp1Hex(source: RomSource): String {
        val size = source.size
        require(size > SAMPLE_BLOCK) { "samp1 needs a file larger than one block" }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(SAMP1_TAG)
        md.update(ByteBuffer.allocate(8).putLong(size).array())
        for (offset in samp1Offsets(size)) {
            val block = source.readAt(offset, SAMPLE_BLOCK)
            if (block.size != SAMPLE_BLOCK) throw IOException("short read")
            md.update(block)
        }
        return hex(md.digest())
    }

    /** `sha256:<hex>` for size <= 64 MiB, else `samp1:<hex>`. */
    fun contentHash(source: RomSource): String =
        if (source.size <= FULL_HASH_MAX) "sha256:" + sha256Hex(source)
        else "samp1:" + samp1Hex(source)

    internal fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 15])
        }
        return sb.toString()
    }
}

/**
 * The server's ROM ETags (10-server.md 4.2) carry the content hash: `"sha256-<hex>"` for small files and
 * `"samp1-<hex>-<size>-<mtime_ns>"` for large ones. [hashOf] turns one back into the hash form of 4.1
 * (`sha256:<hex>` / `samp1:<hex>`), or null for any other ETag (then it proves nothing about the content).
 */
internal object RomEtag {
    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    fun hashOf(etag: String?): String? {
        if (etag == null) return null
        var t = etag.trim()
        if (t.startsWith("W/")) return null
        if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) t = t.substring(1, t.length - 1)
        val parts = t.split('-')
        return when {
            parts.size == 2 && parts[0] == "sha256" && HEX64.matches(parts[1]) -> "sha256:" + parts[1].lowercase()
            parts.size == 4 && parts[0] == "samp1" && HEX64.matches(parts[1]) -> "samp1:" + parts[1].lowercase()
            else -> null
        }
    }

    /** True only when [etag] names exactly the content [hash] (case-insensitive hex). */
    fun proves(etag: String?, hash: String?): Boolean {
        val h = hashOf(etag) ?: return false
        return hash != null && h.equals(hash.trim(), ignoreCase = true)
    }
}
