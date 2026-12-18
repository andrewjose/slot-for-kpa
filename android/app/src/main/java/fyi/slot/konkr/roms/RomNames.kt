package fyi.slot.konkr.roms

import java.text.Normalizer

/**
 * Name normalisation and matching for `get`, the Server Library search and
 * `/roms/index.json?q=` (docs/rom-sync-spec/30-operations.md section 3).
 * A port of `romsync_ref.py` (`_fold`, `move_article`, `stem_of`, `full_key`,
 * `title_key`, `match_units`); the vectors in vectors/match.json bind both.
 */
internal object RomNames {
    /** One game as the matcher sees it: a unit's id, system folder, title and member paths. */
    data class Candidate(val id: String, val system: String, val title: String, val files: List<String>)

    /** [tier] 1 (exact path) to 6 (fuzzy); 0 and no ids when nothing matches. [ids] sorted. */
    data class Match(val tier: Int, val ids: List<String>)

    // Python's \s is Unicode whitespace; the JVM's is ASCII only, so spell it out.
    internal const val WS = "\\s\\u001c-\\u001f\\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000"

    private val ARTICLE = Regex(
        "^(.*?),[$WS]*(the|a|an)(?![\\p{L}\\p{N}_])(.*)$",
        setOf(RegexOption.IGNORE_CASE, RegexOption.UNICODE_CASE))
    private val ARTICLE_REST = Regex("^[$WS]*(?:[-:(\\[]|$)")
    private val TAGS = Regex("[$WS]*[(\\[][^)\\]]*[)\\]]")

    /** `Legend of Zelda, The - X (USA)` -> `The Legend of Zelda - X (USA)`. */
    fun moveArticle(stem: String): String {
        val m = ARTICLE.find(stem) ?: return stem
        val head = m.groupValues[1]
        val art = m.groupValues[2]
        val rest = m.groupValues[3]
        // only when the article ends the title part (followed by nothing, ' -', ':' or a tag)
        if (rest.isNotEmpty() && !ARTICLE_REST.containsMatchIn(rest)) return stem
        return "$art $head$rest"
    }

    /** File name without folders and without its last extension (a leading dot is not one). */
    fun stemOf(name: String): String {
        val base = name.substringAfterLast('/')
        return if (base.indexOf('.', 1) >= 0) base.substring(0, base.lastIndexOf('.')) else base
    }

    /**
     * NFKD, combining marks dropped, lower case, `&` -> ` and `, apostrophes
     * dropped, every other run outside 0-9a-z one space, trimmed.
     * (The reference drops marks with a non-zero combining class; this drops
     * Mn/Me, which differs only for scripts whose letters fold to spaces anyway.)
     */
    fun fold(s: String): String {
        val nfkd = Normalizer.normalize(s, Normalizer.Form.NFKD)
        val sb = StringBuilder(nfkd.length)
        var i = 0
        while (i < nfkd.length) {
            val cp = nfkd.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            if (type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt()) continue
            sb.appendCodePoint(cp)
        }
        var t = sb.toString().lowercase().replace("&", " and ")
        t = t.replace("'", "").replace("\u2019", "").replace("`", "")
        t = t.replace(Regex("[^0-9a-z]+"), " ")
        return t.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** fold(article-moved stem). [name] is a file name (its extension is dropped). */
    fun fullKey(name: String): String = fold(moveArticle(stemOf(name)))

    /** fold(article-moved stem with every (...) and [...] group removed). */
    fun titleKey(name: String): String = fold(TAGS.replace(moveArticle(stemOf(name)), " "))

    /** Damerau-Levenshtein (optimal string alignment); returns limit+1 early when it must exceed [limit]. */
    internal fun editDistance(a: String, b: String, limit: Int): Int {
        if (Math.abs(a.length - b.length) > limit) return limit + 1
        var prev2: IntArray? = null
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (prev2 != null && i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    cur[j] = minOf(cur[j], prev2[j - 2] + 1)
                }
            }
            prev2 = prev
            prev = cur
        }
        return prev[b.length]
    }

    private fun fuzzyToken(q: String, tokens: List<String>): Boolean {
        if (q.length < 4) return tokens.any { it.startsWith(q) }
        val limit = if (q.length < 8) 1 else 2
        return tokens.any { it.startsWith(q) || editDistance(q, it, limit) <= limit }
    }

    /** Each query token is a prefix of a distinct title token (any order, first free token wins). */
    private fun prefixTokens(qt: List<String>, tt: List<String>): Boolean {
        val used = HashSet<Int>()
        for (q in qt) {
            val hit = tt.indices.firstOrNull { it !in used && tt[it].startsWith(q) } ?: return false
            used.add(hit)
        }
        return true
    }

    private fun tokens(key: String): List<String> = key.split(' ').filter { it.isNotEmpty() }

    private fun tierOf(u: Candidate, qf: String, qt: String, qtok: List<String>): Int {
        val names = listOf(u.title) + u.files.map { stemOf(it) }
        val fk = names.map { fullKey("$it.x") }
        val tk = names.map { titleKey("$it.x") }
        if (qf.isNotEmpty() && qf in fk) return 2
        if (qt.isNotEmpty() && qt in tk) return 3
        if (qt.isNotEmpty() && tk.any { it == qt || it.startsWith("$qt ") }) return 4
        if (qtok.isNotEmpty() && tk.any { prefixTokens(qtok, tokens(it)) }) return 5
        val qc = qt.replace(" ", "")
        if (qc.length >= 4 && tk.any { qc in it.replace(" ", "") }) return 5
        if (qtok.isNotEmpty() && tk.any { t -> val tt = tokens(t); qtok.all { fuzzyToken(it, tt) } }) return 6
        return 0
    }

    /**
     * The best non-empty tier for [query] over [units]; [systems] are the
     * system folder names on the server (to recognise a `system/` prefix).
     * Several ids at one tier means ambiguous: the caller lists them.
     */
    fun match(units: List<Candidate>, query: String, systems: Collection<String>): Match {
        var q = query.trim().replace('\\', '/').trim('/')
        var scope: String? = null
        if (q.contains('/')) {
            val first = q.substringBefore('/')
            val rest = q.substringAfter('/')
            if (systems.any { it.lowercase() == first.lowercase() }) {
                scope = first.lowercase()
                val ql = q.lowercase()
                val exact = units.filter { u ->
                    u.files.any { f ->
                        val fl = f.lowercase()
                        fl == ql || (if (fl.contains('.')) fl.substringBeforeLast('.') else fl) == ql
                    }
                }.map { it.id }.toSortedSet(CP_ORDER)
                if (exact.isNotEmpty()) return Match(1, exact.toList())
                q = rest
            }
        }
        val cands = units.filter { scope == null || it.system.lowercase() == scope }
        if (q.isEmpty()) return Match(0, emptyList())
        val qf = fullKey("$q.x")
        val qt = titleKey("$q.x")
        val qtok = tokens(qt)
        var best = 0
        var ids = ArrayList<String>()
        for (u in cands) {
            val t = tierOf(u, qf, qt, qtok)
            if (t == 0) continue
            if (best == 0 || t < best) {
                best = t
                ids = arrayListOf(u.id)
            } else if (t == best) {
                ids.add(u.id)
            }
        }
        return Match(best, ids.sortedWith(CP_ORDER))
    }

    /** Python's string order (by code point), so ids sort the same as in the reference. */
    internal val CP_ORDER = Comparator<String> { a, b ->
        var i = 0
        var j = 0
        var r = 0
        while (r == 0 && i < a.length && j < b.length) {
            val ca = a.codePointAt(i)
            val cb = b.codePointAt(j)
            r = ca.compareTo(cb)
            i += Character.charCount(ca)
            j += Character.charCount(cb)
        }
        if (r != 0) r else (a.length - i).compareTo(b.length - j)
    }
}
