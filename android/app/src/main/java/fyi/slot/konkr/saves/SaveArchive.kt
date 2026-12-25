package fyi.slot.konkr.saves

import fyi.slot.konkr.saves.cloud.BlankGuard
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** The zip cannot be used (not a slot. saves archive, too big, damaged). The message is for the player. */
internal class ArchiveException(message: String) : IOException(message)

internal enum class EntryKind(val tag: String) {
    SAVE("save"),
    STATE("state");

    companion object {
        fun fromTag(tag: String): EntryKind? = values().firstOrNull { it.tag == tag }
    }
}

/**
 * One file of an archive, as the manifest lists it.
 * [path] is "<Core>/<file>" for a save and "states/<Core>/<file>" for a state. [source] says where the
 * exporter found it: "folder", "loose" (beside the ROMs) or "private" (the app's working copy).
 * For a state, [stem] is the game stem and [ext] is "state.auto", "state", "state1"...
 */
internal data class ArchiveEntry(
    val path: String,
    val kind: EntryKind,
    val core: String,
    val stem: String,
    val ext: String,
    val size: Long,
    val sha256: String,
    val mtime: Long,
    val source: String,
    val platform: String,
    val rom: String,
) {
    val key: SaveKey get() = SaveKey(core, stem, ext)
}

/** manifest.json, version 1. */
internal data class ArchiveManifest(
    val created: String,
    val app: String,
    val device: String,
    val states: Boolean,
    val entries: List<ArchiveEntry>,
) {
    fun toJson(): String {
        val array = JSONArray()
        for (e in entries) {
            array.put(
                JSONObject()
                    .put("path", e.path)
                    .put("kind", e.kind.tag)
                    .put("core", e.core)
                    .put("stem", e.stem)
                    .put("ext", e.ext)
                    .put("size", e.size)
                    .put("sha256", e.sha256)
                    .put("mtime", e.mtime)
                    .put("source", e.source)
                    .put("platform", e.platform)
                    .put("rom", e.rom),
            )
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("created", created)
            .put("app", app)
            .put("device", device)
            .put("states", states)
            .put("entries", array)
            .toString(2)
    }

    companion object {
        const val FORMAT = "slot-saves"
        const val VERSION = 1

        /** Throws [ArchiveException] when [text] is not a version 1 slot. manifest. */
        fun parse(text: String): ArchiveManifest {
            val root = try {
                JSONObject(text)
            } catch (e: JSONException) {
                throw ArchiveException("manifest.json is not valid JSON")
            }
            if (root.optString("format", "") != FORMAT) {
                throw ArchiveException("This is not a slot. saves archive (manifest format is not \"$FORMAT\")")
            }
            val version = root.optInt("version", 0)
            if (version != VERSION) {
                throw ArchiveException("Unsupported saves archive version $version (this app reads version $VERSION)")
            }
            val array = root.optJSONArray("entries") ?: throw ArchiveException("manifest.json has no entries list")
            val entries = ArrayList<ArchiveEntry>(array.length())
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: throw ArchiveException("manifest entry $i is not an object")
                val kind = EntryKind.fromTag(o.optString("kind", EntryKind.SAVE.tag))
                    ?: throw ArchiveException("manifest entry $i has an unknown kind")
                val entry = ArchiveEntry(
                    path = o.optString("path", ""),
                    kind = kind,
                    core = o.optString("core", ""),
                    stem = o.optString("stem", ""),
                    ext = o.optString("ext", ""),
                    size = o.optLong("size", -1),
                    sha256 = o.optString("sha256", "").lowercase(Locale.ROOT),
                    mtime = o.optLong("mtime", 0),
                    source = o.optString("source", ""),
                    platform = o.optString("platform", ""),
                    rom = o.optString("rom", ""),
                )
                if (entry.path.isEmpty() || entry.core.isEmpty() || entry.stem.isEmpty() ||
                    entry.ext.isEmpty() || entry.sha256.isEmpty()
                ) {
                    throw ArchiveException("manifest entry $i is incomplete")
                }
                entries.add(entry)
            }
            return ArchiveManifest(
                created = root.optString("created", ""),
                app = root.optString("app", ""),
                device = root.optString("device", ""),
                states = root.optBoolean("states", false),
                entries = entries,
            )
        }
    }
}

/** Entry names, and the zip-slip rules. */
internal object ArchiveNames {
    const val MANIFEST = "manifest.json"
    const val SAVE_NAMES = "SaveNames.tsv"
    const val STATES_DIR = "states"

    private val STATE_FILE = Regex("^(.+)\\.(state(?:\\.auto|\\d*))$")

    class Parsed(val kind: EntryKind, val core: String, val stem: String, val ext: String)

    /** The entry name for a save of [key]. */
    fun savePath(key: SaveKey): String = "${key.core}/${key.fileName}"

    /** The entry name for a state file. */
    fun statePath(core: String, fileName: String): String = "$STATES_DIR/$core/$fileName"

    /** Splits a state file name ("Game.state.auto") into stem and extension; null when it is not one. */
    fun parseStateFile(fileName: String): Pair<String, String>? {
        val m = STATE_FILE.matchEntire(fileName) ?: return null
        return m.groupValues[1] to m.groupValues[2]
    }

    /** Why [name] must never be used as a path, or null when it is a plain relative name. */
    fun unsafeReason(name: String): String? {
        if (name.isEmpty()) return "empty name"
        if (name.any { it == '\\' || it == ':' || it == '\u0000' || it.code < 32 }) return "forbidden character in name"
        if (name.startsWith("/")) return "absolute path"
        if (name.split('/').any { it == ".." }) return "path traversal" // two dots inside a name are fine
        if (name.split('/').any { it.isEmpty() || it == "." }) return "empty or dot path segment"
        return null
    }

    /**
     * Checks a zip entry name against the layout. Returns the parsed name for a save or state,
     * or a problem text. [knownCores] are compared without case. manifest.json and SaveNames.tsv
     * are handled by the caller before this.
     */
    fun check(name: String, knownCores: Set<String>): Pair<Parsed?, String?> {
        unsafeReason(name)?.let { return null to it }
        val parts = name.split('/')
        if (parts[0] == STATES_DIR) {
            if (parts.size != 3) return null to "unexpected path layout"
            if (parts[1].lowercase(Locale.ROOT) !in knownCores) return null to "unknown core folder"
            val state = parseStateFile(parts[2]) ?: return null to "not a state file name"
            return Parsed(EntryKind.STATE, parts[1], state.first, state.second) to null
        }
        if (parts.size != 2) return null to "unexpected path layout"
        if (parts[0].lowercase(Locale.ROOT) !in knownCores) return null to "unknown core folder"
        val save = SaveKinds.parseName(parts[1]) ?: return null to "not a save file name"
        return Parsed(EntryKind.SAVE, parts[0], save.stem, save.ext) to null
    }
}

/**
 * Writes an archive: SaveNames.tsv, the saves, the states, and manifest.json last (the manifest
 * needs every size and hash, and the files are streamed one at a time). The underlying stream is
 * finished but not closed; the caller closes it.
 */
internal class SaveArchiveWriter(out: OutputStream) {
    private val zip = ZipOutputStream(out)
    private val entries = ArrayList<ArchiveEntry>()
    private val used = HashSet<String>()

    val entryCount: Int get() = entries.size

    /** The informational copy of SaveNames.tsv. */
    fun addSaveNames(text: String) {
        put(ArchiveNames.SAVE_NAMES, text.toByteArray(Charsets.UTF_8))
    }

    /** Adds a save. False (nothing written) when the key is unsafe or the name is already used. */
    fun addSave(key: SaveKey, bytes: ByteArray, mtime: Long, source: String, platform: String, rom: String): Boolean {
        if (!key.isSafe || key.core.isEmpty()) return false
        if (SaveKinds.parseName(key.fileName) == null) return false
        if (bytes.size > SaveKinds.MAX_SAVE) return false
        val path = ArchiveNames.savePath(key)
        if (ArchiveNames.unsafeReason(path) != null) return false
        if (!used.add(path.lowercase(Locale.ROOT))) return false
        put(path, bytes)
        entries.add(
            ArchiveEntry(path, EntryKind.SAVE, key.core, key.stem, key.ext, bytes.size.toLong(),
                sha256Hex(bytes), mtime, source, platform, rom),
        )
        return true
    }

    /** Adds a state file ("Game.state.auto", "Game.state1"). False when the name is unsafe or used. */
    fun addState(core: String, fileName: String, bytes: ByteArray, mtime: Long, platform: String, rom: String): Boolean {
        val parsed = ArchiveNames.parseStateFile(fileName) ?: return false
        val path = ArchiveNames.statePath(core, fileName)
        if (core.isEmpty() || ArchiveNames.unsafeReason(path) != null) return false
        if (bytes.size > SaveArchiveReader.MAX_STATE) return false
        if (!used.add(path.lowercase(Locale.ROOT))) return false
        put(path, bytes)
        entries.add(
            ArchiveEntry(path, EntryKind.STATE, core, parsed.first, parsed.second, bytes.size.toLong(),
                sha256Hex(bytes), mtime, "state", platform, rom),
        )
        return true
    }

    /** Writes manifest.json and ends the zip. Returns the manifest. */
    fun finish(created: String, app: String, device: String, states: Boolean): ArchiveManifest {
        val manifest = ArchiveManifest(created, app, device, states, entries.toList())
        put(ArchiveNames.MANIFEST, manifest.toJson().toByteArray(Charsets.UTF_8))
        zip.finish()
        zip.flush()
        return manifest
    }

    private fun put(name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    companion object {
        /** "2026-12-13T10:15:30Z" for [ms]. */
        fun isoTime(ms: Long): String {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            format.timeZone = TimeZone.getTimeZone("UTC")
            return format.format(Date(ms))
        }
    }
}

/** An entry the reader will not hand out, with the reason the plan dialog shows. */
internal data class RejectedEntry(val path: String, val reason: String)

/**
 * What [SaveArchiveReader.inspect] found: the manifest, the informational SaveNames.tsv, the
 * entries that passed every check ([entries], zip order of the manifest) and the ones that did not.
 */
internal class ArchiveContents(
    val manifest: ArchiveManifest,
    val saveNamesTsv: String,
    val entries: List<ArchiveEntry>,
    val rejected: List<RejectedEntry>,
    /** Paths of save entries whose content looks blank ([BlankGuard]); read in the first pass. */
    val blank: Set<String> = emptySet(),
) {
    val saves: List<ArchiveEntry> get() = entries.filter { it.kind == EntryKind.SAVE }
    val states: List<ArchiveEntry> get() = entries.filter { it.kind == EntryKind.STATE }
}

/**
 * Reads an archive in two streaming passes over [opener] (called once per pass; the first pass
 * keeps no entry bytes). Pass 1 ([inspect]) validates names, caps and hashes. Pass 2
 * ([readEntries]) hands the wanted entries to a callback, re-checking each hash.
 */
internal object SaveArchiveReader {
    const val MAX_ENTRIES = 20_000
    const val MAX_TOTAL: Long = 512L * 1024 * 1024
    const val MAX_STATE: Int = 64 * 1024 * 1024
    private const val MAX_TEXT = 8 * 1024 * 1024

    private class Seen(val size: Long, val sha256: String)

    /**
     * @param knownCores the core folder names this app (or the library) knows, compared without case.
     * @throws ArchiveException when the zip is unusable: no or bad manifest, more than [MAX_ENTRIES]
     *   entries, more than [MAX_TOTAL] bytes, a save entry over [SaveKinds.MAX_SAVE], or not a zip at all.
     */
    fun inspect(opener: () -> InputStream, knownCores: Collection<String>): ArchiveContents {
        val known = knownCores.map { it.lowercase(Locale.ROOT) }.toSet()
        val rejected = ArrayList<RejectedEntry>()
        val rejectedNames = HashSet<String>()
        val seen = LinkedHashMap<String, Seen>()
        val seenLower = HashSet<String>()
        val blank = HashSet<String>()
        var manifestText: String? = null
        var namesText = ""
        var count = 0
        var total = 0L
        try {
            ZipInputStream(opener()).use { zip ->
                while (true) {
                    val ze = zip.nextEntry ?: break
                    if (ze.isDirectory) continue
                    count++
                    if (count > MAX_ENTRIES) throw ArchiveException("The archive has more than $MAX_ENTRIES entries")
                    val name = ze.name
                    when (name) {
                        ArchiveNames.MANIFEST, ArchiveNames.SAVE_NAMES -> {
                            val bytes = readAll(zip, MAX_TEXT, "$name is too large")
                            total += bytes.size
                            if (name == ArchiveNames.MANIFEST) {
                                if (manifestText != null) throw ArchiveException("The archive has two manifest.json files")
                                manifestText = String(bytes, Charsets.UTF_8)
                            } else {
                                namesText = String(bytes, Charsets.UTF_8)
                            }
                        }
                        else -> {
                            val (parsed, problem) = ArchiveNames.check(name, known)
                            val cap = if (parsed?.kind == EntryKind.SAVE) SaveKinds.MAX_SAVE else MAX_STATE
                            val digest = MessageDigest.getInstance("SHA-256")
                            val tooBig = "$name is larger than allowed"
                            // A save is small: read whole, so the blank guard can look at it.
                            val size = if (parsed?.kind == EntryKind.SAVE) {
                                val bytes = readAll(zip, cap, tooBig)
                                digest.update(bytes)
                                if (BlankGuard.looksBlank(bytes)) blank.add(name)
                                bytes.size.toLong()
                            } else {
                                drain(zip, digest, cap.toLong(), tooBig)
                            }
                            total += size
                            if (total > MAX_TOTAL) throw ArchiveException("The archive is larger than 512 MiB")
                            if (problem != null) {
                                rejected.add(RejectedEntry(name, problem))
                                rejectedNames.add(name)
                            } else if (!seenLower.add(name.lowercase(Locale.ROOT))) {
                                rejected.add(RejectedEntry(name, "duplicate entry"))
                                rejectedNames.add(name)
                            } else {
                                seen[name] = Seen(size, hex(digest.digest()))
                            }
                        }
                    }
                }
            }
        } catch (e: ArchiveException) {
            throw e
        } catch (e: IOException) {
            throw ArchiveException("This file is not a readable zip archive")
        } catch (e: IllegalArgumentException) {
            throw ArchiveException("This file is not a readable zip archive")
        }
        val text = manifestText
            ?: throw ArchiveException("This zip has no manifest.json, so it is not a slot. saves archive")
        val manifest = ArchiveManifest.parse(text)

        val verified = ArrayList<ArchiveEntry>()
        val listed = HashSet<String>()
        for (entry in manifest.entries) {
            if (!listed.add(entry.path.lowercase(Locale.ROOT))) {
                rejected.add(RejectedEntry(entry.path, "listed twice in the manifest"))
                continue
            }
            if (entry.path in rejectedNames) continue
            val problem = manifestProblem(entry, known)
            if (problem != null) {
                rejected.add(RejectedEntry(entry.path, problem))
                continue
            }
            val actual = seen[entry.path]
            when {
                actual == null -> rejected.add(RejectedEntry(entry.path, "listed in the manifest but missing from the zip"))
                actual.sha256 != entry.sha256 || actual.size != entry.size ->
                    rejected.add(RejectedEntry(entry.path, "sha256 mismatch (damaged or changed)"))
                else -> verified.add(entry)
            }
        }
        for (name in seen.keys) {
            if (!listed.contains(name.lowercase(Locale.ROOT))) {
                rejected.add(RejectedEntry(name, "not listed in the manifest"))
            }
        }
        return ArchiveContents(manifest, namesText, verified, rejected, blank)
    }

    /** Pass 2: calls [sink] with each verified entry whose path is in [wanted]. */
    fun readEntries(
        opener: () -> InputStream,
        contents: ArchiveContents,
        wanted: Set<String>,
        sink: (ArchiveEntry, ByteArray) -> Unit,
    ) {
        val byPath = contents.entries.associateBy { it.path }
        val remaining = wanted.filter { it in byPath }.toMutableSet()
        if (remaining.isEmpty()) return
        try {
            ZipInputStream(opener()).use { zip ->
                while (remaining.isNotEmpty()) {
                    val ze = zip.nextEntry ?: break
                    if (ze.isDirectory) continue
                    val entry = byPath[ze.name]
                    if (entry == null || ze.name !in remaining) continue
                    val cap = if (entry.kind == EntryKind.SAVE) SaveKinds.MAX_SAVE else MAX_STATE
                    val bytes = readAll(zip, cap, "${ze.name} is larger than allowed")
                    if (sha256Hex(bytes) != entry.sha256) {
                        throw ArchiveException("${ze.name} changed while it was being read")
                    }
                    remaining.remove(ze.name)
                    sink(entry, bytes)
                }
            }
        } catch (e: ArchiveException) {
            throw e
        } catch (e: IOException) {
            throw ArchiveException("The archive could not be read")
        }
        if (remaining.isNotEmpty()) throw ArchiveException("The archive changed while it was being read")
    }

    private fun manifestProblem(entry: ArchiveEntry, known: Set<String>): String? {
        val (parsed, problem) = ArchiveNames.check(entry.path, known)
        if (problem != null) return problem
        if (parsed == null || parsed.kind != entry.kind || parsed.core != entry.core ||
            parsed.stem != entry.stem || parsed.ext != entry.ext
        ) {
            return "manifest entry does not match its path"
        }
        return null
    }

    private fun readAll(input: InputStream, limit: Int, tooBig: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw ArchiveException(tooBig)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun drain(input: InputStream, digest: MessageDigest, limit: Long, tooBig: String): Long {
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw ArchiveException(tooBig)
            digest.update(buffer, 0, n)
        }
        return total
    }

    private fun hex(bytes: ByteArray): String {
        val chars = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(chars[v ushr 4]).append(chars[v and 0x0f])
        }
        return sb.toString()
    }
}
