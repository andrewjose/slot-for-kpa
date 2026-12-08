package fyi.slot.konkr

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import fyi.slot.konkr.SlotLog as Log
import java.io.File
import java.security.MessageDigest

/**
 * Best-effort cartridge ROM warming on an independent, low-priority executor.
 *
 * The real launcher retains sole ownership of core setup, RetroArch imports,
 * save conflict arbitration and all emulation state. This cache ONLY primes
 * the exact private file the original launch path already consumes.
 */
internal object RomWarmCache {
    private const val TAG = "SlotRomWarm"
    private const val MAX_ROM = 64L * 1024 * 1024
    private const val MAX_TOTAL = 256L * 1024 * 1024
    /** A .neo warmed: up to half the budget. */
    private const val MAX_NEOGEO = MAX_TOTAL / 2
    // Home-console ROMs share the same 256 MiB eviction budget as GB/GBA.
    private val CACHE_NAME = Regex("[a-f0-9]{64}\\.(${Systems.ROM_EXTENSIONS.joinToString("|")})")

    fun prepare(context: Context, rawUri: String, shouldContinue: () -> Boolean) {
        if (!rawUri.startsWith("content://") || !shouldContinue()) return
        val uri = Uri.parse(rawUri)
        val name = uri.lastPathSegment.orEmpty()
        if (!RomSource.isAcceptedFile(name)) return
        val ext = if (RomSource.isContainer(name)) {
            try {
                context.contentResolver.openInputStream(uri)?.use {
                    RomSource.inspect(it, name).extension
                } ?: return
            } catch (_: Exception) { return }
        } else name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        // A disc is played where it is (DiscSource): nothing to warm.
        if (Systems.isDisc(ext)) return
        val limit = if (Systems.platformFor(ext) == Systems.NEOGEO) MAX_NEOGEO else MAX_ROM
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawUri.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val dir = File(context.cacheDir, "rom-cache").apply { mkdirs() }
        val target = File(dir, "$digest.$ext")
        val fingerprint = sourceStamp(context, uri)
        if (isFresh(target, fingerprint)) return

        val temporary = File(dir, "$digest.warm.tmp")
        try {
            if (!shouldContinue()) return
            val source = context.contentResolver.openInputStream(uri) ?: return
            var count = 0L
            source.use { input ->
                RomSource.useRom(input, name) { raw, embeddedExt ->
                    require(embeddedExt == ext) { "Cartridge archive entry changed" }
                    temporary.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (!shouldContinue() || Thread.currentThread().isInterrupted)
                                throw InterruptedException()
                            val n = raw.read(buffer)
                            if (n < 0) break
                            count += n
                            require(count <= limit) { "ROM exceeds cache size limit" }
                            output.write(buffer, 0, n)
                            // Yield gently to core, audio, UI and cartridge artwork.
                            if ((count and 0x7ffffL) == 0L) Thread.sleep(1L)
                        }
                    }
                }
            }
            if (count < 0x150 || !shouldContinue()) return
            // Do not replace a file materialized concurrently by the real
            // launcher; all writes are atomic from the perspective of readers.
            if (!isFresh(target, fingerprint)) {
                if (!temporary.renameTo(target)) return
                markFresh(target, fingerprint)
                Log.i(TAG, "Warmed selected ROM ($count bytes)")
            }
            // Cache-only files. No saves, screenshots, labels or states touched.
            trim(dir, target)
        } catch (error: Exception) {
            Log.w(TAG, "Optional ROM warming skipped", error)
        } finally {
            temporary.delete()
        }
    }

    /** Keep the cache within its budget, newest first; [selected] stays. */
    fun trim(dir: File, selected: File) {
        val files = dir.listFiles()?.filter {
            it.isFile && CACHE_NAME.matches(it.name)
        }?.sortedByDescending { it.lastModified() } ?: return
        var kept = 0L
        for (file in files) {
            if (file == selected) { kept += file.length(); continue }
            if (kept + file.length() > MAX_TOTAL) {
                file.delete()
                stampFile(file).delete()
            } else kept += file.length()
        }
    }

    /**
     * The ROM document's size and modified time, as the provider reports
     * them; null when it reports neither (review 2026-11-29: a ROM replaced
     * under the same name used to keep playing the old cached copy).
     */
    fun sourceStamp(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        ), null, null, null)?.use { c ->
            if (!c.moveToFirst()) null
            else stamp(if (c.isNull(0)) -1L else c.getLong(0), if (c.isNull(1)) 0L else c.getLong(1))
        }
    } catch (_: Exception) { null }

    internal fun stamp(size: Long, modified: Long): String? =
        if (size > 0 && modified > 0) "$size:$modified" else null

    /** A cached copy is reused only when the source still has the size and
     * modified time it was copied at (as RaSmartCache.canReuse). */
    internal fun canReuse(saved: String?, current: String?): Boolean =
        current != null && saved == current

    fun isFresh(target: File, current: String?): Boolean =
        target.isFile && target.length() >= 0x150L &&
            canReuse(try { stampFile(target).readText() } catch (_: Exception) { null }, current)

    fun markFresh(target: File, current: String?) {
        val file = stampFile(target)
        try { if (current != null) file.writeText(current) else file.delete() } catch (_: Exception) { file.delete() }
    }

    private fun stampFile(target: File) = File(target.path + ".src")
}
