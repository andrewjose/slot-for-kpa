package fyi.slot.konkr.roms

import java.security.MessageDigest

/** A game as a set of files (docs/rom-sync-spec/30-operations.md section 4). */
internal data class RomUnit(
    val id: String,
    val system: String,
    val title: String,
    /** `m3u`, `cue`, `gdi`, `ccd`, `mds`, `discs` or `single`. */
    val kind: String,
    val primary: String,
    /** Member paths, sorted (the primary included). */
    val files: List<String>,
    /** Members a sheet names that are not in the tree. */
    val missing: List<String>,
) {
    fun toCandidate() = RomNames.Candidate(id, system, title, files)
}

/**
 * Groups a tree of server (or device) paths into units: `.m3u` first, then the
 * other sheets, then `(Disc N)` siblings, then single files; a file belongs to
 * exactly one unit. Same rules as the library scan's [fyi.slot.konkr.DiscGroups]
 * plus sheets. A port of `romsync_ref.py` `group_units`; vectors/units.json binds both.
 */
internal object RomUnits {
    private val WS = RomNames.WS
    private val DISC_TAG = Regex("[$WS]*[(\\[][$WS]*(?:Disc|Disk|CD)[$WS]*([0-9]+)(?:[$WS]*of[$WS]*[0-9]+)?[$WS]*[)\\]]",
        setOf(RegexOption.IGNORE_CASE, RegexOption.UNICODE_CASE))
    private val CUE_QUOTED = Regex("^[$WS]*FILE[$WS]+\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val CUE_BARE = Regex("^[$WS]*FILE[$WS]+([^$WS]+)", RegexOption.IGNORE_CASE)
    private val GDI_TRACK = Regex("^[$WS]*[0-9]+[$WS]+[0-9]+[$WS]+[0-9]+[$WS]+[0-9]+[$WS]+(?:\"([^\"]+)\"|([^$WS]+))")
    private val MULTI_WS = Regex("[$WS]{2,}")
    private val SHEET_EXTS = setOf("m3u", "cue", "gdi", "ccd", "mds")
    private const val M3U_MAX_ENTRIES = 16

    /** First 12 hex of sha256(lower(system) + "\n" + lower(primary path)). */
    fun unitId(system: String, primary: String): String {
        val d = MessageDigest.getInstance("SHA-256")
            .digest((system.lowercase() + "\n" + primary.lowercase()).toByteArray(Charsets.UTF_8))
        return RomHash.hex(d).substring(0, 12)
    }

    fun discNumber(name: String): Int? = DISC_TAG.find(name)?.groupValues?.get(1)?.toIntOrNull()

    fun discGameName(name: String): String {
        val s = DISC_TAG.replace(RomNames.stemOf(name), " ")
        return MULTI_WS.replace(s, " ").trim()
    }

    private fun ext(p: String): String {
        val b = p.substringAfterLast('/')
        return if (b.indexOf('.', 1) >= 0) b.substring(b.lastIndexOf('.') + 1).lowercase() else ""
    }

    private fun dir(p: String): String = if (p.contains('/')) p.substringBeforeLast('/') else ""

    /** [rel] joined to folder [d]; null for an empty path, `..` or an absolute path. */
    private fun join(d: String, rel0: String): String? {
        val rel = rel0.replace('\\', '/')
        val parts = rel.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.contains("..") || rel.startsWith("/")) return null
        return (if (d.isNotEmpty()) listOf(d) + parts else parts).joinToString("/")
    }

    /** Python's str.splitlines(): \n \r \r\n \u000b \u000c \u001c-\u001e \u0085 \u2028 \u2029. */
    internal fun splitLines(text: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val brk = c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c' ||
                c in '\u001c'..'\u001e' || c == '\u0085' || c == '\u2028' || c == '\u2029'
            if (brk) {
                out.add(text.substring(start, i))
                if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                start = i + 1
            }
            i++
        }
        if (start < text.length) out.add(text.substring(start))
        return out
    }

    /** Files a sheet names, joined to the sheet's folder; refused entries (absolute, `..`) dropped. */
    fun sheetMembers(path: String, text: String): List<String> {
        val d = dir(path)
        val out = ArrayList<String?>()
        when (ext(path)) {
            "m3u" -> splitLines(text)
                .map { it.trim().trimStart('\uFEFF') }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .take(M3U_MAX_ENTRIES)
                .forEach { out.add(join(d, it)) }
            "cue" -> for (line in splitLines(text)) {
                val m = CUE_QUOTED.find(line) ?: CUE_BARE.find(line)
                if (m != null) out.add(join(d, m.groupValues[1]))
            }
            "gdi" -> for (line in splitLines(text).drop(1)) {
                val m = GDI_TRACK.find(line)
                if (m != null) out.add(join(d, m.groups[1]?.value ?: m.groups[2]!!.value))
            }
            "ccd" -> { val stem = path.substringBeforeLast('.'); out.add("$stem.img"); out.add("$stem.sub") }
            "mds" -> out.add(path.substringBeforeLast('.') + ".mdf")
        }
        return out.filterNotNull()
    }

    /**
     * [files]: every path of the tree; [sheets]: path -> text for each sheet file
     * (a missing text counts as empty). Units come out in claim order.
     */
    fun group(files: Collection<String>, sheets: Map<String, String>): List<RomUnit> {
        val sorted = files.distinct().sortedWith(RomNames.CP_ORDER)
        val lower = HashMap<String, String>()
        for (f in sorted) lower[f.lowercase()] = f
        val claimed = HashSet<String>()
        val units = ArrayList<RomUnit>()

        fun take(primary: String, kind: String, title: String, members: List<String>) {
            val present = LinkedHashSet<String>()
            val missing = LinkedHashSet<String>()
            for (m in members) {
                val real = lower[m.lowercase()]
                if (real == null) missing.add(m)
                else if (real !in claimed && real != primary) present.add(real)
            }
            val all = (listOf(primary) + present).distinct().sortedWith(RomNames.CP_ORDER)
            claimed.addAll(all)
            val system = primary.substringBefore('/')
            units.add(RomUnit(unitId(system, primary), system, title, kind, primary, all, missing.toList()))
        }

        for (p in sorted) {
            if (ext(p) == "m3u" && p !in claimed) {
                val members = ArrayList<String>()
                for (m in sheetMembers(p, sheets[p] ?: "")) {
                    members.add(m)
                    val real = lower[m.lowercase()]
                    if (real != null && ext(real) in SHEET_EXTS) members.addAll(sheetMembers(real, sheets[real] ?: ""))
                }
                take(p, "m3u", RomNames.stemOf(p), members)
            }
        }
        for (p in sorted) {
            val e = ext(p)
            if ((e == "cue" || e == "gdi" || e == "ccd" || e == "mds") && p !in claimed) {
                take(p, e, RomNames.stemOf(p), sheetMembers(p, sheets[p] ?: ""))
            }
        }
        val groups = java.util.TreeMap<Pair<String, String>, MutableList<String>>(
            Comparator<Pair<String, String>> { a, b ->
                val r = RomNames.CP_ORDER.compare(a.first, b.first)
                if (r != 0) r else RomNames.CP_ORDER.compare(a.second, b.second)
            })
        for (p in sorted) {
            if (p in claimed || discNumber(p) == null) continue
            groups.getOrPut(dir(p).lowercase() to discGameName(p).lowercase()) { ArrayList() }.add(p)
        }
        for ((_, ps) in groups) {
            if (ps.size < 2) continue
            ps.sortWith(compareBy<String> { discNumber(it) ?: 0 }.thenComparator { a, b -> RomNames.CP_ORDER.compare(a, b) })
            take(ps[0], "discs", discGameName(ps[0]), ps.drop(1))
        }
        for (p in sorted) {
            if (p !in claimed) take(p, "single", RomNames.stemOf(p), emptyList())
        }
        return units
    }
}
