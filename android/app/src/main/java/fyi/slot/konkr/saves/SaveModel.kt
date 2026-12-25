package fyi.slot.konkr.saves

import java.security.MessageDigest

/**
 * One save file of one game, identified without a location: the core's save
 * folder name ("mGBA", "Geolith"; "" for a loose save beside a ROM), the save
 * stem ("Game" or "Game [1a2b3c4d]") and the lower-case extension without a
 * dot ("srm", "rtc", "nv", "mcr", "flash", "ngf", "sav").
 *
 * Equality is exact (case-sensitive): the same key always names the same
 * mirror/backup/index entry.
 */
internal data class SaveKey(val core: String, val stem: String, val ext: String) {
    /** "Game.srm". */
    val fileName: String get() = "$stem.$ext"

    /** "mGBA/Game.srm", or "Game.srm" when [core] is empty. */
    val path: String get() = if (core.isEmpty()) fileName else "$core/$fileName"

    /** The same game's save with another extension. */
    fun withExt(other: String): SaveKey = SaveKey(core, stem, other)

    /** True when every part is safe to turn into a file or zip entry name:
     *  no separators, no NUL, no part that is "." or ".." (two dots inside a longer name are
     *  an ordinary name: "... de... (English v1.1)"), a non-blank stem and extension. */
    val isSafe: Boolean
        get() = isSafePart(stem, allowEmpty = false) && isSafePart(ext, allowEmpty = false) &&
            isSafePart(core, allowEmpty = true)

    companion object {
        /** The game's primary save (the SRAM): extension "srm". */
        fun primary(core: String, stem: String): SaveKey =
            SaveKey(core, stem, SaveKinds.PRIMARY_EXT)

        private fun isSafePart(part: String, allowEmpty: Boolean): Boolean {
            if (part.isEmpty()) return allowEmpty
            if (part.isBlank() || part == "." || part == "..") return false
            return part.none { it == '/' || it == '\\' || it == '\u0000' || it == '\n' ||
                it == '\r' || it == '\t' }
        }
    }
}

/**
 * What is known about one save file's content. No bytes are kept here (a
 * data class holding an array compares badly); fetch them from a [SaveStore]
 * or a [SaveSource]. [mtime] is milliseconds since the epoch, 0 when unknown.
 */
internal data class SaveFile(val key: SaveKey, val size: Long, val sha256: String, val mtime: Long) {
    companion object {
        fun of(key: SaveKey, bytes: ByteArray, mtime: Long): SaveFile =
            SaveFile(key, bytes.size.toLong(), sha256Hex(bytes), mtime)
    }
}

/** A file name split into stem and lower-case extension. */
internal data class SaveName(val stem: String, val ext: String)

/**
 * Which file names are saves. The classification is by the LAST extension
 * only, so every derived file slot. and the sync tools leave beside a save
 * (".folder-<stamp>", ".before-transfer-<stamp>", ".slot-<stamp>", ".state",
 * ".state.auto", ".state1", "(1)" SAF duplicates, ".sync-conflict-") is not
 * a save.
 */
internal object SaveKinds {
    /** Same cap as RetroArchStorage.MAX_SAVE: nothing bigger is read or written. */
    const val MAX_SAVE: Int = 2 * 1024 * 1024

    /** The SRAM extension; the file a game's candidate sha256 is taken from. */
    const val PRIMARY_EXT: String = "srm"

    /** Every extension that is a save file for some core ("sav" for Nestopia's Disk System games only). */
    val SAVE_EXTS: Set<String> = linkedSetOf("srm", "rtc", "nv", "mcr", "flash", "ngf", "sav")

    /** Directory names (any case) that hold slot.'s or the user's own copies
     *  and are never scanned for saves. */
    private val EXCLUDED_DIRS: Set<String> = setOf(
        "_backups", "_replaced", "_versions", "backups", "logs", "states",
    )

    private val SAF_DUPLICATE = Regex(" \\(\\d+\\)$")

    /** Files a core keeps beside the SRAM. Mirrors RetroArchStorage.extraSaveNames
     *  (kept as a copy because that object needs an Android Context to load). */
    fun extraSaveExts(core: String): List<String> = when (core) {
        "Geolith" -> listOf("nv", "mcr")
        "Beetle NeoPop" -> listOf("flash")
        "RACE" -> listOf("ngf")
        "Nestopia" -> listOf("sav") // a Disk System game's disk writes (NES carts have the .srm)
        else -> emptyList()
    }

    /**
     * The files that ARE a game's save, the first one it has being its main one: the SRAM, then the core's extras. The
     * Neo Geo and Neo Geo Pocket cores, and Nestopia for a Disk System game, write their extras only and no .srm. The clock (.rtc) is never one.
     */
    fun mainExts(core: String): List<String> = listOf(PRIMARY_EXT) + extraSaveExts(core)

    /** All extensions a game of [core] can have: srm, rtc, then the extras. */
    fun extsFor(core: String): List<String> = listOf("srm", "rtc") + extraSaveExts(core)

    /** Equal, or only longer by erased memory: cores keep a cartridge's save in different sizes. */
    fun sameSave(a: ByteArray, b: ByteArray): Boolean {
        val (small, large) = if (a.size <= b.size) a to b else b to a
        return large.indices.all { if (it < small.size) large[it] == small[it] else large[it] == 0xFF.toByte() }
    }

    /** Splits [fileName] when (and only when) it is a save file name. */
    fun parseName(fileName: String): SaveName? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.length - 1) return null
        val ext = fileName.substring(dot + 1).lowercase()
        if (ext !in SAVE_EXTS) return null
        val stem = fileName.substring(0, dot)
        if (stem.isBlank()) return null
        if (stem.contains('/') || stem.contains('\\') || stem.contains('\u0000')) return null
        if (SAF_DUPLICATE.containsMatchIn(stem)) return null
        if (stem.contains(".sync-conflict")) return null
        return SaveName(stem, ext)
    }

    fun isSaveFileName(fileName: String): Boolean = parseName(fileName) != null

    /** The key of [fileName] inside the core folder [core], or null if it is not a save. */
    fun keyOf(core: String, fileName: String): SaveKey? =
        parseName(fileName)?.let { SaveKey(core, it.stem, it.ext) }

    /** True for directories that are never scanned for saves. */
    fun isExcludedDir(name: String): Boolean = name.lowercase() in EXCLUDED_DIRS
}

/** Lower-case hex SHA-256 of [bytes]. */
internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val hex = "0123456789abcdef"
    val out = StringBuilder(digest.size * 2)
    for (b in digest) {
        val v = b.toInt() and 0xff
        out.append(hex[v ushr 4]).append(hex[v and 0x0f])
    }
    return out.toString()
}
