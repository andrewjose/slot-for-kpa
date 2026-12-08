package fyi.slot.konkr

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import fyi.slot.konkr.SlotLog as Log
import java.io.File

/**
 * Safely stages user-owned BIOS into the cores' private libretro system directory.
 * The selected SAF tree is read-only; only known original Slot BIOS names
 * are considered. Called from the same single-thread executor as ROM staging.
 */
internal object BiosLibrary {
    private const val PS1_BIOS = 524_288
    private const val SYSTEM_CARD = 262_144

    /** Each known BIOS and the sizes a good dump has. */
    private val lengths: Map<String, Set<Int>> = mapOf(
        "gba_bios.bin" to setOf(16_384),
        "gbc_bios.bin" to setOf(2_304),
        "gb_bios.bin" to setOf(256),
        // Famicom Disk System BIOS (FCEUmm and Nestopia read it by name).
        "disksys.rom" to setOf(8_192)
    ) +
        // PlayStation (PCSX ReARMed finds these by name; optional, it has
        // its own BIOS otherwise).
        listOf("scph5500.bin", "scph5501.bin", "scph5502.bin", "scph1001.bin",
            "scph7001.bin", "scph7502.bin", "scph101.bin", "scph1000.bin",
            "scph3000.bin", "scph3500.bin", "psxonpsp660.bin")
            .associateWith { setOf(PS1_BIOS) } +
        // TurboGrafx-CD System Cards (Beetle PCE Fast needs syscard3.pce),
        // with or without a 512-byte copier header.
        listOf("syscard3.pce", "syscard2.pce", "syscard1.pce", "gexpress.pce")
            .associateWith { setOf(SYSTEM_CARD, SYSTEM_CARD + 512) }

    /** A Neo Geo BIOS set is a few MB (neogeo.zip with every Universe BIOS). */
    private const val NEOGEO_BIOS_MAX = 16 * 1024 * 1024

    /** BIOS that are ZIP archives of no fixed size, and the largest accepted.
     *  Geolith reads neogeo.zip (MVS, Universe) and aes.zip (AES) by name from
     *  the system folder; the player brings them from a MAME set. Same names,
     *  limit and ZIP check as slot. upstream's BiosLibrary. */
    private val archives: Map<String, Int> =
        mapOf("neogeo.zip" to NEOGEO_BIOS_MAX, "aes.zip" to NEOGEO_BIOS_MAX)

    /** Every BIOS name slot. knows. */
    private val known: Set<String> = lengths.keys + archives.keys

    /** A ZIP archive: "PK" 03 04 (local file header) and at least an end record's size. */
    internal fun isZip(bytes: ByteArray): Boolean = bytes.size > 22 &&
        bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() &&
        bytes[2] == 3.toByte() && bytes[3] == 4.toByte()

    /** The most bytes a known BIOS may have (its read limit), or null for an unknown name. */
    private fun limit(name: String): Int? = lengths[name]?.max() ?: archives[name]

    /** Whether these bytes are a good copy of the named BIOS. */
    internal fun valid(name: String, bytes: ByteArray): Boolean {
        lengths[name]?.let { return bytes.size in it }
        val max = archives[name] ?: return false
        return bytes.size <= max && isZip(bytes)
    }

    /** Whether an installed file of this length can be a good copy (the
     *  bundled seed leaves it alone then). */
    private fun lengthFits(name: String, length: Long): Boolean {
        lengths[name]?.let { return length in it.map(Int::toLong) }
        val max = archives[name] ?: return false
        return length in 23L..max.toLong()
    }

    fun importFrom(context: Context, folder: Uri): List<String> {
        val resolver = context.contentResolver
        val found = linkedMapOf<String, ByteArray>()
        // Every known BIOS name the folder lists, read or not.
        val listed = mutableSetOf<String>()
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            folder, DocumentsContract.getTreeDocumentId(folder)
        )
        resolver.query(children, columns, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(columns[0])
            val nameCol = cursor.getColumnIndexOrThrow(columns[1])
            val mimeCol = cursor.getColumnIndexOrThrow(columns[2])
            val sizeCol = cursor.getColumnIndexOrThrow(columns[3])
            while (cursor.moveToNext()) {
                if (cursor.getString(mimeCol) ==
                    DocumentsContract.Document.MIME_TYPE_DIR) continue
                val name = cursor.getString(nameCol)?.lowercase() ?: continue
                val expected = limit(name) ?: continue
                listed += name
                if (cursor.isNull(sizeCol).not() &&
                    cursor.getLong(sizeCol) > expected.toLong()) {
                    continue
                }
                val uri = DocumentsContract.buildDocumentUriUsingTree(
                    folder, cursor.getString(idCol)
                )
                val bytes = try { resolver.openInputStream(uri)?.use { stream ->
                    // Android 12 compatibility: bounded read, no Java 9
                    // InputStream.readNBytes API dependency.
                    val data = ByteArray(expected + 1)
                    var count = 0
                    while (count < data.size) {
                        val n = stream.read(data, count, data.size - count)
                        if (n < 0) break
                        if (n == 0) continue
                        count += n
                    }
                    data.copyOf(count)
                } } catch (error: Exception) {
                    Log.w("SlotBios", "Couldn't read $name; keeping the one installed", error)
                    null
                } ?: continue
                if (!valid(name, bytes)) continue
                // Original Slot also recognizes the standard GBA BIOS prefix.
                if (name == "gba_bios.bin" && bytes[0] != 0x18.toByte()) continue
                found[name] = bytes
            }
        } ?: error("Cannot read selected BIOS folder")

        require(found.isNotEmpty()) {
            "No known BIOS found (gba_bios.bin, gb_bios.bin, gbc_bios.bin, " +
                "a PlayStation scph*.bin, a TurboGrafx-CD syscard3.pce, a Famicom Disk System disksys.rom or a Neo Geo " +
                "neogeo.zip / aes.zip)"
        }
        val dest = File(context.filesDir, "BIOS").apply { mkdirs() }
        check(dest.isDirectory) { "BIOS destination unavailable" }

        // Stage every available BIOS first; only publish complete validated
        // files. Never write to the user-owned folder or erase the ROM library.
        val pending = linkedMapOf<String, File>()
        try {
            for ((name, bytes) in found) {
                val temp = File(dest, ".$name.tmp")
                temp.outputStream().use { out -> out.write(bytes) }
                pending[name] = temp
            }
            for ((name, temp) in pending) {
                val target = File(dest, name)
                check(temp.renameTo(target)) { "Could not install $name" }
            }
            // Switching folders should not silently retain a BIOS that no
            // longer exists in the newly selected folder; one it still
            // lists but couldn't be read stays (review 2026-11-29).
            for (name in removable(known, listed)) {
                if (File(dest, name).delete()) Log.i("SlotBios", "$name removed: the BIOS folder no longer has it")
            }
        } finally {
            pending.values.forEach { it.delete() }
        }
        Log.i("SlotBios", "BIOS folder import: " + found.keys.joinToString())
        // A personal build's bundled BIOS fills in whatever the folder lacks.
        seedBundled(context)
        return found.keys.toList()
    }

    /** The installed BIOS names a folder import may delete: only those the
     *  folder no longer lists at all. */
    internal fun removable(known: Set<String>, listed: Set<String>): Set<String> = known - listed

    /** Whether this APK carries any bundled BIOS (assets/bios/, personal builds). */
    fun hasBundled(context: Context): Boolean =
        try { context.assets.list("bios")?.isNotEmpty() == true } catch (e: Exception) { false }

    /**
     * Personal builds only: BIOS files packed into the APK under assets/bios/
     * (never in the public builds or the repository) are copied into the
     * cores' BIOS folder when it lacks them. A BIOS the player imported
     * stays. Same names and sizes as a folder import. Returns what it added.
     */
    fun seedBundled(context: Context): List<String> {
        val assets = context.assets
        val names = try { assets.list("bios")?.toList().orEmpty() } catch (e: Exception) {
            Log.w("SlotBios", "Bundled BIOS list unreadable", e)
            emptyList()
        }
        Log.i("SlotBios", "Bundled BIOS in the APK: " + names.ifEmpty { listOf("none") }.joinToString())
        if (names.isEmpty()) return emptyList()
        val dest = File(context.filesDir, "BIOS").apply { mkdirs() }
        if (!dest.isDirectory) return emptyList()
        val added = mutableListOf<String>()
        for (asset in names) {
            val name = asset.lowercase()
            if (name !in known) { Log.w("SlotBios", "Bundled $asset: not a BIOS name slot. knows"); continue }
            val target = File(dest, name)
            if (target.isFile && lengthFits(name, target.length())) continue
            val bytes = try {
                assets.open("bios/$asset").use { it.readBytes() }
            } catch (e: Exception) { Log.w("SlotBios", "Bundled $asset unreadable", e); continue }
            if (!valid(name, bytes)) { Log.w("SlotBios", "Bundled $asset refused: ${bytes.size} bytes"); continue }
            if (name == "gba_bios.bin" && bytes[0] != 0x18.toByte()) continue
            val temp = File(dest, ".$name.tmp")
            try {
                temp.outputStream().use { it.write(bytes) }
                if (temp.renameTo(target)) added += name
                else Log.w("SlotBios", "Bundled $name couldn't be installed")
            } finally {
                temp.delete()
            }
        }
        return added
    }
}
