package fyi.slot.konkr.roms

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale

/**
 * A small JSON reader and writer for the ROM Sync state files, so the state code is plain
 * Kotlin/JVM (no org.json, which the local JVM test classpath may not have). Values come out as
 * `LinkedHashMap<String, Any?>`, `ArrayList<Any?>`, `String`, `Long`, `Double`, `Boolean` or null.
 */
internal object RomJson {
    class ParseException(message: String) : Exception(message)

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipWs()
        val v = p.value(0)
        p.skipWs()
        if (p.pos != text.length) throw ParseException("trailing text at ${p.pos}")
        return v
    }

    private class Parser(val s: String) {
        var pos = 0

        fun skipWs() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\n' || s[pos] == '\r' || s[pos] == '\t' || s[pos] == '\uFEFF')) pos++
        }

        fun value(depth: Int): Any? {
            if (depth > 64) throw ParseException("nesting too deep")
            if (pos >= s.length) throw ParseException("unexpected end")
            return when (val c = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else throw ParseException("unexpected '$c' at $pos")
            }
        }

        fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) throw ParseException("bad literal at $pos")
            pos += word.length
            return v
        }

        fun num(): Any {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && (s[pos] in '0'..'9' || s[pos] == '.' || s[pos] == 'e' || s[pos] == 'E' || s[pos] == '+' || s[pos] == '-')) pos++
            val t = s.substring(start, pos)
            val asLong = t.toLongOrNull()
            if (asLong != null) return asLong
            return t.toDoubleOrNull() ?: throw ParseException("bad number '$t'")
        }

        fun str(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) throw ParseException("unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= s.length) throw ParseException("unterminated escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw ParseException("short \\u escape")
                                val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: throw ParseException("bad \\u escape")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw ParseException("bad escape '\\$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun arr(depth: Int): ArrayList<Any?> {
            pos++
            val out = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return out }
            while (true) {
                skipWs()
                out.add(value(depth + 1))
                skipWs()
                if (pos >= s.length) throw ParseException("unterminated array")
                val c = s[pos++]
                if (c == ']') return out
                if (c != ',') throw ParseException("expected ',' or ']' at ${pos - 1}")
            }
        }

        fun obj(depth: Int): LinkedHashMap<String, Any?> {
            pos++
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return out }
            while (true) {
                skipWs()
                if (pos >= s.length || s[pos] != '"') throw ParseException("expected a key at $pos")
                val k = str()
                skipWs()
                if (pos >= s.length || s[pos] != ':') throw ParseException("expected ':' at $pos")
                pos++
                skipWs()
                out[k] = value(depth + 1)
                skipWs()
                if (pos >= s.length) throw ParseException("unterminated object")
                val c = s[pos++]
                if (c == '}') return out
                if (c != ',') throw ParseException("expected ',' or '}' at ${pos - 1}")
            }
        }
    }

    fun write(v: Any?): String {
        val sb = StringBuilder()
        put(sb, v, 0)
        return sb.toString()
    }

    private fun indent(sb: StringBuilder, n: Int) {
        sb.append('\n')
        for (i in 0 until n) sb.append("  ")
    }

    private fun put(sb: StringBuilder, v: Any?, depth: Int) {
        when (v) {
            null -> sb.append("null")
            is String -> quote(sb, v)
            is Boolean -> sb.append(if (v) "true" else "false")
            is Int, is Long -> sb.append(v.toString())
            is Double -> sb.append(if (v == Math.rint(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString())
            is Map<*, *> -> {
                if (v.isEmpty()) { sb.append("{}"); return }
                sb.append('{')
                var first = true
                for ((k, x) in v) {
                    if (!first) sb.append(',')
                    first = false
                    indent(sb, depth + 1)
                    quote(sb, k.toString())
                    sb.append(": ")
                    put(sb, x, depth + 1)
                }
                indent(sb, depth)
                sb.append('}')
            }
            is List<*> -> {
                if (v.isEmpty()) { sb.append("[]"); return }
                sb.append('[')
                var first = true
                for (x in v) {
                    if (!first) sb.append(',')
                    first = false
                    indent(sb, depth + 1)
                    put(sb, x, depth + 1)
                }
                indent(sb, depth)
                sb.append(']')
            }
            else -> throw IllegalArgumentException("cannot write ${v.javaClass.name}")
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append(String.format(Locale.ROOT, "\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }

    // Typed readers used by the state loaders; a wrong shape throws IllegalArgumentException.
    @Suppress("UNCHECKED_CAST")
    fun obj(v: Any?, what: String): Map<String, Any?> =
        v as? Map<String, Any?> ?: throw IllegalArgumentException("$what: not an object")

    fun list(v: Any?, what: String): List<Any?> = v as? List<Any?> ?: throw IllegalArgumentException("$what: not a list")
    fun str(v: Any?, what: String): String = v as? String ?: throw IllegalArgumentException("$what: not a string")
    fun strOrNull(v: Any?): String? = v as? String
    fun long(v: Any?, what: String): Long = when (v) {
        is Long -> v
        is Int -> v.toLong()
        is Double -> v.toLong()
        else -> throw IllegalArgumentException("$what: not a number")
    }
}

/** Lower-cased server path: the key every state map uses (30-operations.md 5, D7). */
internal fun romKey(path: String): String = path.lowercase(Locale.ROOT)

/** [path] (`<system>/<rest>`) as it would be under each of [dirs]. */
private fun romUnderDirs(path: String, dirs: List<String>): List<String> =
    if (!path.contains('/')) emptyList() else dirs.map { it + "/" + path.substringAfter('/') }

/** One file of the local sync index (30-operations.md 5). [base] is the hash at the last sync here. */
internal data class RomIndexEntry(
    val path: String,
    val local: String?,
    val size: Long,
    val mtime: Long,
    /** Cached local hash for (size, mtime). */
    val hash: String?,
    val base: String?,
    /** `downloaded`, `uploaded` or `matched`. */
    val origin: String,
    val synced: String?,
    /** The server copy's ETag at the last sync here; null for an entry of 3.2.0 or older (recorded at the next pass). */
    val etag: String? = null,
)

/**
 * The local sync index (`files/rom-sync/index.json`). A change of [server] clears every base
 * ([useServer]) so nothing is read as GONE_FROM_SERVER by mistake, like Cloud Saves on an account change.
 */
internal class RomSyncIndex(var server: String = "", val entries: LinkedHashMap<String, RomIndexEntry> = LinkedHashMap()) {
    fun get(path: String): RomIndexEntry? = entries[romKey(path)]

    fun put(e: RomIndexEntry) { entries[romKey(e.path)] = e }

    fun remove(path: String): RomIndexEntry? = entries.remove(romKey(path))

    /** Entries of one system folder (case-insensitive). */
    fun ofSystem(system: String): List<RomIndexEntry> {
        val prefix = romKey(system) + "/"
        return entries.values.filter { romKey(it.path).startsWith(prefix) }
    }

    /** Clears every base. */
    fun clearBases() {
        for ((k, e) in entries.entries.toList()) if (e.base != null) entries[k] = e.copy(base = null, etag = null)
    }

    /**
     * Records the server this index belongs to. When it differs from the recorded one (and one was
     * recorded) every base is cleared. Returns true when bases were cleared.
     */
    fun useServer(current: String): Boolean {
        val changed = server.isNotEmpty() && server != current
        if (changed) clearBases()
        server = current
        return changed
    }

    fun toJson(): Map<String, Any?> {
        val es = LinkedHashMap<String, Any?>()
        for ((k, e) in entries) {
            val m = LinkedHashMap<String, Any?>()
            m["path"] = e.path
            m["local"] = e.local
            m["size"] = e.size
            m["mtime"] = e.mtime
            m["hash"] = e.hash
            m["base"] = e.base
            m["origin"] = e.origin
            m["synced"] = e.synced
            if (e.etag != null) m["etag"] = e.etag
            es[k] = m
        }
        return linkedMapOf("version" to 1L, "server" to server, "entries" to es)
    }

    companion object {
        fun fromJson(v: Any?): RomSyncIndex {
            val o = RomJson.obj(v, "index")
            if (RomJson.long(o["version"], "version") != 1L) throw IllegalArgumentException("index: unknown version")
            val idx = RomSyncIndex(RomJson.str(o["server"], "server"))
            val es = RomJson.obj(o["entries"], "entries")
            for ((_, ev) in es) {
                val e = RomJson.obj(ev, "entry")
                idx.put(RomIndexEntry(
                    path = RomJson.str(e["path"], "path"),
                    local = RomJson.strOrNull(e["local"]),
                    size = RomJson.long(e["size"], "size"),
                    mtime = RomJson.long(e["mtime"], "mtime"),
                    hash = RomJson.strOrNull(e["hash"]),
                    base = RomJson.strOrNull(e["base"]),
                    origin = RomJson.str(e["origin"], "origin"),
                    synced = RomJson.strOrNull(e["synced"]),
                    etag = RomJson.strOrNull(e["etag"]),
                ))
            }
            return idx
        }
    }
}

/** A path Andrew removed on this device ([how]: `app` or `detected`). */
internal data class RomRemovedEntry(val path: String, val size: Long, val hash: String?, val removed: String, val how: String)

/** `removed-here.json` (30-operations.md 8.1): matched by path, case-insensitive (D7). */
internal class RomRemovedHere(val paths: LinkedHashMap<String, RomRemovedEntry> = LinkedHashMap()) {
    fun has(path: String): Boolean = paths.containsKey(romKey(path))

    /** [has], also under the folder names in [formerDirs] that [path]'s folder took over from. Read-only. */
    fun hasFor(path: String, formerDirs: List<String>): Boolean = has(path) || formerPaths(path, formerDirs).isNotEmpty()

    /** The listed paths that are [path] under a folder of [formerDirs]. */
    fun formerPaths(path: String, formerDirs: List<String>): List<String> =
        romUnderDirs(path, formerDirs).filter { has(it) }

    fun record(e: RomRemovedEntry) { paths[romKey(e.path)] = e }

    /** Forgets [path]; true when it was listed. */
    fun forget(path: String): Boolean = paths.remove(romKey(path)) != null

    fun toJson(): Map<String, Any?> {
        val ps = LinkedHashMap<String, Any?>()
        for ((k, e) in paths) {
            ps[k] = linkedMapOf<String, Any?>("path" to e.path, "size" to e.size, "hash" to e.hash, "removed" to e.removed, "how" to e.how)
        }
        return linkedMapOf("version" to 1L, "paths" to ps)
    }

    companion object {
        fun fromJson(v: Any?): RomRemovedHere {
            val o = RomJson.obj(v, "removed-here")
            if (RomJson.long(o["version"], "version") != 1L) throw IllegalArgumentException("removed-here: unknown version")
            val out = RomRemovedHere()
            for ((_, ev) in RomJson.obj(o["paths"], "paths")) {
                val e = RomJson.obj(ev, "removed entry")
                out.record(RomRemovedEntry(
                    RomJson.str(e["path"], "path"), RomJson.long(e["size"], "size"), RomJson.strOrNull(e["hash"]),
                    RomJson.str(e["removed"], "removed"), RomJson.str(e["how"], "how")))
            }
            return out
        }
    }
}

/** `local-only.json` (30-operations.md 7.3): server paths never pushed, case-insensitive. */
internal class RomLocalOnly(val paths: LinkedHashMap<String, String> = LinkedHashMap()) {
    fun has(path: String): Boolean = paths.containsKey(romKey(path))

    /** [has], also under the folder names in [formerDirs] that [path]'s folder took over from. Read-only. */
    fun hasFor(path: String, formerDirs: List<String>): Boolean =
        has(path) || romUnderDirs(path, formerDirs).any { has(it) }

    fun add(path: String) { paths[romKey(path)] = path }

    fun remove(path: String): Boolean = paths.remove(romKey(path)) != null

    fun toJson(): Map<String, Any?> = linkedMapOf("version" to 1L, "paths" to ArrayList<Any?>(paths.values))

    companion object {
        fun fromJson(v: Any?): RomLocalOnly {
            val o = RomJson.obj(v, "local-only")
            if (RomJson.long(o["version"], "version") != 1L) throw IllegalArgumentException("local-only: unknown version")
            val out = RomLocalOnly()
            for (p in RomJson.list(o["paths"], "paths")) out.add(RomJson.str(p, "path"))
            return out
        }
    }
}

/** `server-index.json`: the last fetched `/roms/index.json` with its ETag, for offline browsing and 304s. */
internal class RomServerIndexCache(val etag: String?, val fetched: String, val body: Map<String, Any?>) {
    fun toJson(): Map<String, Any?> = linkedMapOf("version" to 1L, "etag" to etag, "fetched" to fetched, "index" to body)

    /** The cached listing as plan input. */
    fun data(): RomIndexData = RomIndexData.fromJson(body)

    companion object {
        fun fromJson(v: Any?): RomServerIndexCache {
            val o = RomJson.obj(v, "server-index")
            if (RomJson.long(o["version"], "version") != 1L) throw IllegalArgumentException("server-index: unknown version")
            val body = RomJson.obj(o["index"], "index")
            RomIndexData.fromJson(body) // validates the shape
            return RomServerIndexCache(RomJson.strOrNull(o["etag"]), RomJson.str(o["fetched"], "fetched"), body)
        }

        fun fromBody(etag: String?, fetched: String, bodyText: String): RomServerIndexCache =
            RomServerIndexCache(etag, fetched, RomJson.obj(RomJson.parse(bodyText), "index"))
    }
}

/** What loading a state file gave: the [value] and, when the file was unreadable, where it was moved. */
internal class RomLoaded<T>(val value: T, val movedAside: File?)

/**
 * The state folder `files/rom-sync/` (40-app.md 2). Files are written atomically (temp file and
 * rename). A file that does not parse (or has an unknown shape) is renamed to
 * `<name>.corrupt-<n>` and a fresh empty state is returned, so a bad file never blocks a sync.
 */
internal class RomSyncStore(private val dir: File) {
    companion object {
        const val INDEX = "index.json"
        const val REMOVED = "removed-here.json"
        const val LOCAL_ONLY = "local-only.json"
        const val SERVER_INDEX = "server-index.json"

        /** One lock per state folder for the whole process: every RomSyncStore of the same folder shares it. */
        private val LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()
    }

    /**
     * Serialises every read-modify-write of index.json, removed-here.json and local-only.json (test4, review 7a): the
     * transfer thread, the planner, the Server Library and the pages each build their own RomSyncStore, so the lock
     * is per folder, not per object.
     */
    private val lock: Any = LOCKS.computeIfAbsent(dir.absoluteFile.path) { Any() }

    private fun <T> load(name: String, empty: () -> T, parse: (Any?) -> T): RomLoaded<T> {
        val f = File(dir, name)
        if (!f.isFile) return RomLoaded(empty(), null)
        return try {
            RomLoaded(parse(RomJson.parse(f.readText(Charsets.UTF_8))), null)
        } catch (e: Exception) {
            RomLoaded(empty(), moveAside(f))
        }
    }

    private fun moveAside(f: File): File? {
        var n = 1
        var target = File(f.parentFile, f.name + ".corrupt-" + n)
        while (target.exists()) { n++; target = File(f.parentFile, f.name + ".corrupt-" + n) }
        return try {
            Files.move(f.toPath(), target.toPath())
            target
        } catch (e: IOException) {
            try { f.delete() } catch (_: Exception) {}
            null
        }
    }

    private fun save(name: String, json: Map<String, Any?>) {
        RomAtomicFile.write(File(dir, name), RomJson.write(json) + "\n")
    }

    /** Loads the index for [server]; a different recorded server clears every base (and is saved). */
    fun loadIndex(server: String): RomLoaded<RomSyncIndex> = synchronized(lock) {
        val r = load(INDEX, { RomSyncIndex(server) }, { RomSyncIndex.fromJson(it) })
        if (r.value.useServer(server)) saveIndex(r.value)
        r
    }

    fun saveIndex(i: RomSyncIndex) = synchronized(lock) { save(INDEX, i.toJson()) }
    fun loadRemoved(): RomLoaded<RomRemovedHere> = load(REMOVED, { RomRemovedHere() }, { RomRemovedHere.fromJson(it) })
    fun saveRemoved(r: RomRemovedHere) = synchronized(lock) { save(REMOVED, r.toJson()) }
    fun loadLocalOnly(): RomLoaded<RomLocalOnly> = load(LOCAL_ONLY, { RomLocalOnly() }, { RomLocalOnly.fromJson(it) })
    fun saveLocalOnly(l: RomLocalOnly) = synchronized(lock) { save(LOCAL_ONLY, l.toJson()) }

    /**
     * Read-modify-write of the index under the folder's lock: loads the current file, applies [change] (true when it
     * changed something) and saves only then. Callers change just their own entries on the fresh copy, so a writer
     * never puts back a stale copy over another writer's entries. [server] null keeps the recorded server (no base
     * is cleared). Returns whether it saved.
     */
    fun editIndex(server: String?, change: (RomSyncIndex) -> Boolean): Boolean = synchronized(lock) {
        val idx = if (server != null) loadIndex(server).value
            else load(INDEX, { RomSyncIndex("") }, { RomSyncIndex.fromJson(it) }).value
        if (change(idx)) { save(INDEX, idx.toJson()); true } else false
    }

    /** [editIndex] for removed-here.json. */
    fun editRemoved(change: (RomRemovedHere) -> Boolean): Boolean = synchronized(lock) {
        val r = loadRemoved().value
        if (change(r)) { save(REMOVED, r.toJson()); true } else false
    }

    /** [editIndex] for local-only.json. */
    fun editLocalOnly(change: (RomLocalOnly) -> Boolean): Boolean = synchronized(lock) {
        val l = loadLocalOnly().value
        if (change(l)) { save(LOCAL_ONLY, l.toJson()); true } else false
    }
    fun loadServerIndex(): RomLoaded<RomServerIndexCache?> = load(SERVER_INDEX, { null }, { RomServerIndexCache.fromJson(it) })
    fun saveServerIndex(c: RomServerIndexCache) = save(SERVER_INDEX, c.toJson())
}
