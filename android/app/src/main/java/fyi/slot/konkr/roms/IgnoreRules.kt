package fyi.slot.konkr.roms

import java.util.Locale
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * ROM Sync ignore engine (docs/rom-sync-spec/20-ignore.md). Pure Kotlin, no Android types.
 * Port of the reference `parse_rules` / `check` in reference/romsync_ref.py; the shared vectors
 * (vectors/ignore.json) pin the behaviour. Matching is case-insensitive (D8).
 */
class IgnoreRule(
    val source: String,
    val line: Int,
    val text: String,
    val negate: Boolean,
    val dirOnly: Boolean,
    val anchored: Boolean,
) {
    /** `<source>:<line> <text>`, the form the vectors and the status lines use. */
    fun label(): String = "$source:$line $text"

    internal val matcher: GlobMatcher by lazy(LazyThreadSafetyMode.PUBLICATION) {
        GlobMatcher.of(IgnoreRules.coreOf(text))
    }

    override fun toString(): String = label()
}

class IgnoreParse(val rules: List<IgnoreRule>, val errors: List<String>)

/** `rule` is the deciding rule: an ignoring rule when [ignored], the `!` rule that re-included
 *  the path when one did, else null. [via] is the ignored ancestor folder when one decided. */
data class IgnoreResult(val ignored: Boolean, val rule: IgnoreRule?, val via: String?, val reserved: Boolean)

/** One compiled glob. Literals and `*.ext` take a fast path; everything else is a regex. */
internal class GlobMatcher private constructor(
    private val literal: String?,      // folded literal, no wildcards
    private val suffix: String?,       // `*<suffix>` with a wildcard-free suffix
    private val regex: Pattern?,
) {
    val literalKey: String? get() = literal
    val usable: Boolean get() = literal != null || suffix != null || regex != null

    fun matches(subject: String): Boolean {
        if (literal != null) return IgnoreRules.fold(subject) == literal
        if (suffix != null) {
            if (subject.length < suffix.length) return false
            val cut = subject.length - suffix.length
            if (!subject.regionMatches(cut, suffix, 0, suffix.length, ignoreCase = true)) return false
            return subject.indexOf('/') < 0 || subject.indexOf('/') >= cut
        }
        return regex != null && regex.matcher(subject).matches()
    }

    companion object {
        private const val SPECIALS = "*?[\\"
        private val NEVER = GlobMatcher(null, null, null)

        fun of(core: String?): GlobMatcher {
            if (core == null) return NEVER
            if (core.none { SPECIALS.indexOf(it) >= 0 }) return GlobMatcher(IgnoreRules.fold(core), null, null)
            if (core[0] == '*' && core.length > 1 && core.substring(1).none { SPECIALS.indexOf(it) >= 0 }) {
                return GlobMatcher(null, core.substring(1), null)
            }
            return try {
                GlobMatcher(
                    null, null,
                    Pattern.compile(
                        IgnoreRules.globToRegex(core),
                        Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or Pattern.DOTALL,
                    ),
                )
            } catch (e: PatternSyntaxException) {
                NEVER
            }
        }
    }
}

object IgnoreRules {
    /** Built-in rules, always loaded first. The comment on line 1 is counted: `built-in:2 Thumbs.db`. */
    val BUILT_IN: String = listOf(
        "# slot ROM Sync built-in rules (always first; a later rule may override with !)",
        "Thumbs.db",
        "ehthumbs.db",
        "desktop.ini",
        ".DS_Store",
        "._*",
        "~\$*",
        "*.tmp",
        "*.temp",
        "*.part",
        "*.partial",
        "*.crdownload",
        "*.!qB",
        "*.slot-part",
        ".slot-*",
        ".upload-*",
        "\$RECYCLE.BIN/",
        "System Volume Information/",
        ".Trashes/",
        ".Spotlight-V100/",
        ".fseventsd/",
        "@eaDir/",
        "\\#recycle/",
        "_to_delete/",
    ).joinToString("\n") + "\n"

    /**
     * Device-side default rules (test4): save files, save states, cheats and patches (slot's and those of other
     * emulators) and slot's own backup copies never sync as ROMs. No rule may match a ROM extension of a shelf.
     * Only the app uses them ([deviceLayered]); the server, the CLI and the shared vectors do not. A server or device
     * `!` rule can still bring a file back.
     */
    val DEVICE_DEFAULTS: String = listOf(
        "# slot ROM Sync device defaults (saves, states, cheats and patches are not ROMs)",
        // every save extension the save sync knows (SaveKinds.SAVE_EXTS): saves sit beside the ROMs in <system>/<Core>/
        "*.srm",
        "*.rtc",
        "*.nv",
        "*.mcr",
        "*.flash",
        "*.ngf",
        "*.state*",
        "*.before-slot",
        // the copies slot. keeps of saves (kept-aside, replaced, backed up, versions, conflicts)
        "*.kept-*",
        "*.folder-*",
        "*.before-transfer-*",
        "*.slot-*",
        "*.sync-conflict*",
        "_replaced/",
        "_backups/",
        "_versions/",
        // other emulators that keep their files beside the ROMs: saves and memory cards
        "*.sav", "*.sa[0-9]", "*.sra", "*.eep", "*.eeprom", "*.fla", "*.mpk", "*.nvram", "*.brm", "*.dsv",
        "*.mcd", "*.mc", "*.mc[0-9]", "*.mcs", "*.gme", "*.vmp", "*.psv", "*.ps2", "*.bkr", "*.bcr", "*.smpc",
        "vmu_save_*.bin",
        "SAVEDATA/",
        // their save states
        "*.ss[0-9]", "*.ss[0-9][0-9]", "*.st[0-9]", "*.sgm", "*.frz", "*.00[0-9]", "*.zs[0-9]", "*.pj", "*.pj[0-9]",
        "*.p2s", "*.ppst",
        "PPSSPP_STATE/",
        // cheats and patches
        "*.cht", "*.pnach",
        "*.ips", "*.bps", "*.ups", "*.ppf", "*.aps", "*.xdelta", "*.xdelta3", "*.vcdiff",
    ).joinToString("\n") + "\n"

    /** Top-level folders of slot-roms/ that are never content and cannot be overridden. */
    internal val RESERVED_TOP = setOf("_requests", "_devices")

    private val LINE_BREAK = Regex("\r\n|[\n\r\u000b\u000c\u001c\u001d\u001e\u0085\u2028\u2029]")

    internal fun fold(s: String): String = s.uppercase(Locale.ROOT).lowercase(Locale.ROOT)

    /** Trailing whitespace is dropped unless the first of the run is escaped with a backslash. */
    private fun stripTrailing(line: String): String {
        var s = line.length
        while (s > 0 && line[s - 1].isWhitespace()) s--
        if (s == line.length) return line
        val from = if (s > 0 && line[s - 1] == '\\') s + 1 else s
        return line.substring(0, from)
    }

    private class Split(val negate: Boolean, val dirOnly: Boolean, val anchored: Boolean, val core: String, val empty: Boolean, val afterBang: Boolean)

    private fun split(stripped: String): Split {
        var pat = stripped
        var negate = false
        if (pat.startsWith("!")) {
            negate = true
            pat = pat.substring(1)
        } else if (pat.startsWith("\\!") || pat.startsWith("\\#")) {
            pat = pat.substring(1)
        }
        val dirOnly = pat.endsWith("/")
        pat = pat.trimEnd('/')
        if (pat.isEmpty()) return Split(negate, dirOnly, false, "", true, negate)
        val anchored = pat.indexOf('/') >= 0
        pat = pat.trimStart('/')
        if (pat.isEmpty()) return Split(negate, dirOnly, anchored, "", true, negate)
        return Split(negate, dirOnly, anchored, pat, false, negate)
    }

    /** The glob of a rule text (without `!`, escape of `!`/`#`, slashes), or null when empty. */
    internal fun coreOf(text: String): String? {
        val s = split(text)
        return if (s.empty) null else s.core
    }

    fun parse(text: String, source: String): IgnoreParse {
        val body = if (text.startsWith("\uFEFF")) text.substring(1) else text
        val rules = ArrayList<IgnoreRule>()
        val errors = ArrayList<String>()
        var lineNo = 0
        for (raw in LINE_BREAK.split(body)) {
            lineNo++
            val stripped = stripTrailing(raw)
            if (stripped.isEmpty() || stripped.startsWith("#")) continue
            val sp = split(stripped)
            if (sp.empty) {
                errors.add(if (sp.afterBang) "line $lineNo: empty pattern after '!'" else "line $lineNo: empty pattern")
                continue
            }
            val rule = IgnoreRule(source, lineNo, stripped, sp.negate, sp.dirOnly, sp.anchored)
            if (!rule.matcher.usable) {
                errors.add("line $lineNo: invalid pattern '$stripped'")
                continue
            }
            rules.add(rule)
        }
        return IgnoreParse(rules, errors)
    }

    /** Built-in rules (unless [builtIn] is false), then server rules, then device rules. */
    fun layered(server: String, device: String, builtIn: Boolean = true): IgnoreSet {
        val all = ArrayList<IgnoreRule>()
        if (builtIn) all.addAll(parse(BUILT_IN, "built-in").rules)
        all.addAll(parse(server, "server").rules)
        all.addAll(parse(device, "device").rules)
        return IgnoreSet(all)
    }

    /**
     * The app's rule set: built-in, then [DEVICE_DEFAULTS], then server, then this device's list on the PC
     * ([RomPcRules]), then the rules typed on the device.
     */
    fun deviceLayered(server: String, device: String, pc: String = ""): IgnoreSet {
        val all = ArrayList<IgnoreRule>()
        all.addAll(parse(BUILT_IN, "built-in").rules)
        all.addAll(parse(DEVICE_DEFAULTS, "device-default").rules)
        all.addAll(parse(server, "server").rules)
        all.addAll(parse(pc, RomPcRules.SOURCE).rules)
        all.addAll(parse(device, "device").rules)
        return IgnoreSet(all)
    }

    /** Glob (no leading or trailing slash) to a Java regex body; case is handled by the flags. */
    internal fun globToRegex(pat: String): String {
        val out = StringBuilder()
        var i = 0
        val n = pat.length
        while (i < n) {
            val c = pat[i]
            if (c == '*') {
                if (pat.startsWith("**", i)) {
                    val beforeOk = i == 0 || pat[i - 1] == '/'
                    val after = if (i + 2 < n) pat[i + 2] else '\u0000'
                    if (beforeOk && i + 2 < n && after == '/') {      // '**/' zero or more folders
                        out.append("(?:.*/)?")
                        i += 3
                        continue
                    }
                    if (beforeOk && i + 2 == n) {                     // trailing '/**' everything inside
                        out.append(".*")
                        i += 2
                        continue
                    }
                    out.append("[^/]*")                                // any other '**' acts as '*'
                    i += 2
                    continue
                }
                out.append("[^/]*")
            } else if (c == '?') {
                out.append("[^/]")
            } else if (c == '[') {
                var j = i + 1
                if (j < n && (pat[j] == '!' || pat[j] == '^')) j++
                if (j < n && pat[j] == ']') j++
                while (j < n && pat[j] != ']') j++
                if (j >= n) {                                          // no closing ']': literal '['
                    out.append("\\[")
                } else {
                    var body = pat.substring(i + 1, j)
                    var neg = false
                    if (body.isNotEmpty() && (body[0] == '!' || body[0] == '^')) {
                        neg = true
                        body = body.substring(1)
                    }
                    out.append(if (neg) "[^" else "[")
                    for (ch in body) {
                        when (ch) {
                            '\\' -> out.append("\\\\")
                            '[' -> out.append("\\[")
                            ']' -> out.append("\\]")
                            '&' -> out.append("\\&")
                            else -> out.append(ch)
                        }
                    }
                    out.append(']')
                    i = j + 1
                    continue
                }
            } else if (c == '\\' && i + 1 < n) {
                appendLiteral(out, pat[i + 1])
                i += 2
                continue
            } else {
                appendLiteral(out, c)
            }
            i++
        }
        return out.toString()
    }

    private fun appendLiteral(out: StringBuilder, c: Char) {
        if (c.code < 128 && !c.isLetterOrDigit()) out.append('\\')
        out.append(c)
    }

    /**
     * A device rule that matches exactly the file [path] (relative to slot-roms/, any case) and nothing else: anchored
     * with a leading `/`, glob characters and a trailing space escaped (test4, Server Library Ignore).
     */
    fun exactRule(path: String): String {
        val p = path.trim('/')
        val sb = StringBuilder("/")
        for (c in p) {
            if (c == '*' || c == '?' || c == '[' || c == ']' || c == '\\') sb.append('\\')
            sb.append(c)
        }
        if (sb.isNotEmpty() && sb.last().isWhitespace()) sb.insert(sb.length - 1, '\\')
        return sb.toString()
    }

    /** Turns text typed in the pattern-test row into a path relative to slot-roms/ and a folder flag. */
    fun normalizeTestPath(input: String, isDir: Boolean = false): Pair<String, Boolean> {
        var p = input.trim().replace('\\', '/')
        val dir = isDir || p.endsWith("/")
        p = p.trim('/')
        if (p.regionMatches(0, "slot-roms/", 0, 10, ignoreCase = true)) p = p.substring(10)
        return Pair(p.split('/').filter { it.isNotEmpty() }.joinToString("/"), dir)
    }
}

/** Rules in layer order (built-in, server, device; file order inside a layer). */
class IgnoreSet(val rules: List<IgnoreRule>) {
    // Fast lookup of literal rules by folded name (basename rules and anchored rules apart).
    private val litBase = HashMap<String, MutableList<Int>>()
    private val litPath = HashMap<String, MutableList<Int>>()
    private val others: IntArray

    init {
        val rest = ArrayList<Int>()
        for ((idx, r) in rules.withIndex()) {
            val key = r.matcher.literalKey
            if (key != null) {
                (if (r.anchored) litPath else litBase).getOrPut(key) { ArrayList() }.add(idx)
            } else {
                rest.add(idx)
            }
        }
        others = rest.toIntArray()
    }

    /** Index of the last rule matching this one path (no ancestor logic), or -1. */
    private fun lastMatch(path: String, isDir: Boolean): Int {
        val base = path.substringAfterLast('/')
        var best = -1
        val b = litBase[IgnoreRules.fold(base)]
        if (b != null) best = pickLast(b, isDir, best)
        val a = litPath[IgnoreRules.fold(path)]
        if (a != null) best = pickLast(a, isDir, best)
        var k = others.size - 1
        while (k >= 0) {
            val idx = others[k]
            if (idx <= best) break
            val r = rules[idx]
            if (!(r.dirOnly && !isDir) && r.matcher.matches(if (r.anchored) path else base)) {
                best = idx
                break
            }
            k--
        }
        return best
    }

    private fun pickLast(list: List<Int>, isDir: Boolean, best: Int): Int {
        var res = best
        var k = list.size - 1
        while (k >= 0) {
            val idx = list[k]
            if (idx <= res) break
            if (!(rules[idx].dirOnly && !isDir)) {
                res = idx
                break
            }
            k--
        }
        return res
    }

    /** One decision. Use [session] or [checkAll] for a tree walk so ancestors are not rechecked. */
    fun check(path: String, isDir: Boolean): IgnoreResult = decide(path, isDir, null)

    /** A checker that remembers its answers for folders, for one batch of paths. */
    fun session(): IgnoreSession = IgnoreSession(this)

    fun checkAll(paths: List<Pair<String, Boolean>>): List<IgnoreResult> {
        val s = session()
        return paths.map { s.check(it.first, it.second) }
    }

    /** The deciding rule (see [IgnoreResult.rule]) or null. */
    fun matchedRule(path: String, isDir: Boolean): IgnoreRule? = check(path, isDir).rule

    internal fun decide(path: String, isDir: Boolean, memo: HashMap<String, Int>?): IgnoreResult {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return IgnoreResult(false, null, null, false)
        if (parts[0].lowercase(Locale.ROOT) in IgnoreRules.RESERVED_TOP) {
            return IgnoreResult(true, null, parts[0], true)
        }
        val sb = StringBuilder()
        for (k in 0 until parts.size - 1) {
            if (k > 0) sb.append('/')
            sb.append(parts[k])
            val anc = sb.toString()
            val idx: Int
            val cached = memo?.get(anc)
            if (cached != null) {
                idx = cached
            } else {
                idx = lastMatch(anc, true)
                memo?.put(anc, idx)
            }
            if (idx >= 0 && !rules[idx].negate) return IgnoreResult(true, rules[idx], anc, false)
        }
        val joined = parts.joinToString("/")
        val hit = lastMatch(joined, isDir)
        if (hit >= 0 && !rules[hit].negate) return IgnoreResult(true, rules[hit], null, false)
        return IgnoreResult(false, if (hit >= 0) rules[hit] else null, null, false)
    }

    /** One sentence for the pattern-test row (20-ignore.md section 5). */
    fun explain(input: String, isDir: Boolean = false): String {
        val (path, dir) = IgnoreRules.normalizeTestPath(input, isDir)
        val res = check(path, dir)
        if (res.reserved) return "$path: skipped (reserved for slot)"
        val rule = res.rule
        if (res.ignored && rule != null) {
            if (res.via != null) {
                return "$path: skipped because folder ${res.via} is skipped by ${describe(rule)}. " +
                    "A ! rule cannot bring back a file inside a skipped folder; use ${res.via}/* instead."
            }
            return "$path: skipped by ${describe(rule)}"
        }
        if (rule != null) return "$path: kept: ${describe(rule)} brings it back"
        return "$path: kept (no rule matches)"
    }

    private fun describe(r: IgnoreRule): String {
        val who = when (r.source) {
            "built-in" -> "built-in rule"
            "device-default" -> "device default rule"
            else -> "${r.source} rule"
        }
        return "$who line ${r.line} (${r.text})"
    }
}

/** Memoises folder decisions across many [check] calls; answers equal [IgnoreSet.check]. */
class IgnoreSession internal constructor(private val set: IgnoreSet) {
    private val memo = HashMap<String, Int>()
    fun check(path: String, isDir: Boolean): IgnoreResult = set.decide(path, isDir, memo)
}
