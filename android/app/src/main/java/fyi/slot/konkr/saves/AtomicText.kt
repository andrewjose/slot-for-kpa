package fyi.slot.konkr.saves

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Durable replace of a small bookkeeping file: write a temp file beside it, flush and fsync it,
 * rename it over [file] (atomic where the file system can), then fsync the folder where the
 * platform allows it. A crash or power cut leaves either the old or the new file, never an empty
 * or half-written one. Throws [IOException] when the write fails; the old file is untouched then.
 */
internal object AtomicText {
    /** Where "a bookkeeping file is empty" goes; the Android glue points it at SlotLog. */
    @Volatile var warn: (String) -> Unit = {}

    fun write(file: File, text: String, tmp: File = tmpFor(file)) =
        write(file, text.toByteArray(Charsets.UTF_8), tmp)

    fun write(file: File, bytes: ByteArray, tmp: File = tmpFor(file)) {
        val dir = file.absoluteFile.parentFile
        dir?.mkdirs()
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
        // The rename itself is durable only once the folder is synced; best effort.
        if (dir != null) try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (e: Exception) {
        }
    }

    /** Call with what was read from [file]: an empty one is logged (the caller treats it as before). */
    fun noteEmpty(file: File, text: String) {
        if (text.isEmpty()) warn("${file.name} is empty; starting without it")
    }

    private fun tmpFor(file: File) = File(file.absoluteFile.parentFile, "." + file.name + ".tmp")
}
